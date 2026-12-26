"""Restart-safe workers: transcribe -> group/attach -> webhook to the bot.

Every step reads its work from SQLite and records each side effect right after
it happens, so a restart at any point resumes where it stopped. Work units:

  asr_step(lane)      one item through the local ASR (lanes: voice / bulk)
  orchestrate_step()  turn finished items/messages into deliveries
  delivery_step()     one delivery: POST to the bot's routine webhook (protocol 6.1)
  mock_step()         mock mode only: the fake bot answers through BotLink.reply

The bot's answers come back over MCP (mcp.py -> BotLink.reply), not through here.
"""
from __future__ import annotations

import json
import logging
import threading
import time
from typing import Any, Callable, Dict, List, Optional, Sequence, Tuple

from . import asr as asr_mod
from . import attach as attach_mod
from . import egress
from .botlink import BotLink, build_payload
from .config import Bot, Config
from .db import DB
from .storage import Storage, StorageError
from .transcript import place_markers
from .util import fmt_offset, iso_from_epoch, iso_now
from .webhook import WebhookError, mock_reply_text

LOG = logging.getLogger("r1-bridge.pipeline")

LANES = {"voice": ("voice",), "bulk": ("video", "recording")}
TRANSCRIBED_OR_LATER = ("transcribed", "forwarded", "replied")
LENS = {"out": "rear", "self": "selfie"}


def _photo(n: int, item_id: str, title: str, offset_ms: Optional[int]) -> Dict[str, Any]:
    return {"n": n, "item_id": item_id, "title": title, "offset_ms": offset_ms}


class Pipeline:
    def __init__(self, cfg: Config, db: DB, storage: Storage, webhook: Any, link: BotLink,
                 transcribe: Callable[..., Dict[str, Any]] = asr_mod.transcribe):
        self.cfg, self.db, self.storage = cfg, db, storage
        self.webhook, self.link = webhook, link
        self.transcribe = transcribe
        self.stop_event = threading.Event()
        self.wake = {n: threading.Event() for n in ("asr_voice", "asr_bulk", "orch", "deliver", "mock", "house")}
        self.threads: List[threading.Thread] = []

    # ------------------------------------------------------------------ util
    def now(self) -> float:
        return time.time()

    def notify(self, *names: str) -> None:
        for n in names or tuple(self.wake):
            self.wake[n].set()

    def _backoff(self, attempts: int, base: float, cap: float) -> float:
        return min(cap, base * (2 ** max(0, min(attempts - 1, 12))))

    # ------------------------------------------------------------------ recovery
    def recover(self) -> None:
        """Bring files and DB back in line after a crash or restart."""
        rows = self.db.all("SELECT * FROM items WHERE stored=0")
        fixed = 0
        for it in rows:
            try:
                if self.storage.final_exists(it["rel_path"]):
                    # crashed between rename and DB commit: verify before trusting it
                    p = self.storage.path(it["rel_path"])
                    if p.stat().st_size == it["size_bytes"] and self.storage.sha256_of(p) == it["sha256"]:
                        with self.db.tx() as c:
                            self.db.set_item(c, it["id"], stored=1, state="stored", stored_at=self.now(),
                                             received_bytes=it["size_bytes"], error=None)
                        fixed += 1
                        continue
                    p.unlink()
                on_disk = self.storage.size_on_disk(it["rel_path"])
                if on_disk > it["received_bytes"]:
                    self.storage.truncate_part(it["rel_path"], it["received_bytes"])
                elif on_disk < it["received_bytes"]:
                    with self.db.tx() as c:
                        self.db.set_item(c, it["id"], received_bytes=on_disk, emit=False)
                    fixed += 1
            except (OSError, StorageError) as e:
                LOG.warning("recover item=%s failed type=%s", it["id"], type(e).__name__)
        with self.db.tx() as c:
            c.execute("UPDATE items SET asr_next=0 WHERE state IN ('stored','transcribing') AND stored=1")
            c.execute("UPDATE deliveries SET next_at=0 WHERE status='pending'")
        if fixed:
            LOG.info("recovery fixed %d item(s)", fixed)

    # ------------------------------------------------------------------ ASR
    def asr_step(self, lane: str) -> bool:
        kinds = LANES[lane]
        q = ",".join("?" * len(kinds))
        it = self.db.one(
            f"SELECT * FROM items WHERE stored=1 AND state IN ('stored','transcribing') AND kind IN ({q}) "
            "AND asr_next<=? ORDER BY CASE kind WHEN 'voice' THEN 0 WHEN 'video' THEN 1 ELSE 2 END, stored_at LIMIT 1",
            (*kinds, self.now()))
        if not it:
            return False
        if it["state"] != "transcribing":
            with self.db.tx() as c:
                it = self.db.set_item(c, it["id"], state="transcribing")
        try:
            path = self.storage.path(it["rel_path"])
            if not path.exists():
                raise FileNotFoundError
        except (StorageError, FileNotFoundError):
            self._asr_give_up(it, "the original file is missing")
            return True
        fmt = "json" if it["asr_perm_fail"] % 2 == 1 else "verbose_json"
        started = time.monotonic()
        LOG.info("asr start item=%s kind=%s bytes=%s fmt=%s attempt=%d", it["id"], it["kind"], it["size_bytes"], fmt,
                 it["asr_attempts"] + 1)
        try:
            data = self.transcribe(self.cfg.asr_url, it, path, language=self.cfg.asr_language,
                                   timeout=self.cfg.asr_timeout_s, fmt=fmt,
                                   allow_partial=it["kind"] in ("recording", "video"))
        except asr_mod.ASRError as e:
            self._asr_failed(it, e)
            return True
        except egress.RawMediaBlocked as e:
            LOG.error("asr refused item=%s reason=%s", it["id"], e)
            self._asr_give_up(it, "the transcription server is not on this machine; refused to send")
            return True
        text = (data.get("text") or "").strip()
        words = asr_mod.compact_words(data)
        with self.db.tx() as c:
            self.db.set_item(c, it["id"], state="transcribed", transcript=text, asr_text=text,
                             asr_words=json.dumps(words, ensure_ascii=False), error=None,
                             asr_attempts=it["asr_attempts"] + 1)
        LOG.info("asr done item=%s chars=%d words=%d secs=%.1f", it["id"], len(text), len(words),
                 time.monotonic() - started)
        self.notify("orch")
        return True

    def _asr_failed(self, it: Dict[str, Any], e: asr_mod.ASRError) -> None:
        attempts = it["asr_attempts"] + 1
        if e.kind == "permanent":
            perm = it["asr_perm_fail"] + 1
            LOG.warning("asr permanent failure item=%s %s (%d/%d)", it["id"], e.short(), perm,
                        self.cfg.asr_permanent_attempts)
            if perm >= self.cfg.asr_permanent_attempts:
                self._asr_give_up(it, f"the transcription server refused this file (HTTP {e.status})", attempts=attempts)
                return
            with self.db.tx() as c:
                self.db.set_item(c, it["id"], asr_attempts=attempts, asr_perm_fail=perm,
                                 asr_next=self.now() + (0 if perm % 2 == 1 else 30),
                                 error="transcription failed; retrying another way")
            return
        delay = self._backoff(attempts, 10, self.cfg.asr_max_backoff_s)
        if e.retry_after:
            delay = max(delay if attempts > 3 else 0, e.retry_after)
        LOG.warning("asr transient failure item=%s %s retry_in=%.0fs", it["id"], e.short(), delay)
        msg = ("the transcription queue is full; retrying later" if e.status == 503 else
               "the transcription server is not reachable; retrying later")
        with self.db.tx() as c:
            self.db.set_item(c, it["id"], asr_attempts=attempts, asr_next=self.now() + delay, error=msg)

    def _asr_give_up(self, it: Dict[str, Any], note: str, attempts: Optional[int] = None) -> None:
        """Never lose the item: continue without a transcript so photos/key frames still go out."""
        with self.db.tx() as c:
            self.db.set_item(c, it["id"], state="transcribed", transcript="", asr_text="", asr_words="[]",
                             asr_note=note, error=None, asr_attempts=attempts or it["asr_attempts"])
        LOG.warning("asr gave up item=%s note=%s (continuing without transcript)", it["id"], note)
        self.notify("orch")

    # ------------------------------------------------------------------ orchestration
    def orchestrate_step(self) -> bool:
        did = False
        did |= self._messages()
        did |= self._recordings()
        did |= self._videos()
        did |= self._photos()
        if did:
            self.notify("deliver")
        return did

    def _effective_bot(self, bot_id: str) -> Bot:
        b = self.cfg.effective_bot(bot_id)
        if b.id != bot_id:
            LOG.info("bot %s unknown, using default %s", bot_id, b.id)
        return b

    def _create_delivery(self, c: Any, *, dtype: str, event_id: str, bot: Bot, items: Sequence[str],
                         spec: Dict[str, Any]) -> None:
        c.execute("INSERT OR IGNORE INTO deliveries(id, type, bot_id, ref_id, status, item_ids, spec, created, next_at) "
                  "VALUES(?,?,?,?,?,?,?,?,0)", (event_id, dtype, bot.id, event_id, "pending", json.dumps(list(items)),
                                                json.dumps(spec, ensure_ascii=False), self.now()))
        LOG.info("delivery created id=%s type=%s bot=%s items=%d", event_id, dtype, bot.id, len(items))

    @staticmethod
    def _spec(text: str, it: Dict[str, Any], photos: List[Dict[str, Any]], duration_ms: Optional[int] = None,
              **extra: Any) -> Dict[str, Any]:
        return {"text": text, "created_at": it["created_at"], "received_at": it["received_at"],
                "duration_ms": duration_ms, "photos": photos, "extra": {k: v for k, v in extra.items() if v is not None}}

    # ----- messages -----
    def _messages(self) -> bool:
        did = False
        for m in self.db.all("SELECT * FROM messages WHERE status='waiting_voice' ORDER BY received"):
            v = self.db.item(m["item_id"]) if m["item_id"] else None
            if v and v["kind"] == "voice" and v["state"] in TRANSCRIBED_OR_LATER:
                text = (v["asr_text"] or "").strip() if not v["asr_note"] else ""
                shown = text or ("(no speech recognised)" if not v["asr_note"] else f"(voice not transcribed: {v['asr_note']})")
                status = "ready" if text else "empty"
            elif self.now() - m["received"] > self.cfg.voice_wait_max_s:
                text, shown, status = "", "(this voice message never reached the bridge)", "failed"
            else:
                continue
            with self.db.tx() as c:
                c.execute("UPDATE messages SET text=?, status=? WHERE id=?", (text, status, m["id"]))
                self.db.add_event(c, "message", {"message": {
                    "id": m["id"], "role": "me", "bot_id": m["bot_id"], "text": shown,
                    "created_at": m["created_at"], "reply_to": None}})
            did = True
        for m in self.db.all("SELECT * FROM messages WHERE status='ready' ORDER BY received"):
            bot = self._effective_bot(m["bot_id"])
            voice = self.db.item(m["item_id"]) if m["item_id"] else None
            is_voice = bool(voice and voice["kind"] == "voice")
            spec = {"text": m["text"], "created_at": m["created_at"], "received_at": iso_from_epoch(m["received"]),
                    "duration_ms": voice["duration_ms"] if is_voice else None, "photos": [], "extra": {},
                    "recent": self.link.recent_for(bot.id, m["id"])}
            with self.db.tx() as c:
                self._create_delivery(c, dtype="message", event_id=m["id"], bot=bot,
                                      items=[voice["id"]] if is_voice else [], spec=spec)
                c.execute("UPDATE messages SET status='queued', delivery_id=? WHERE id=?", (m["id"], m["id"]))
            did = True
        for m in self.db.all("SELECT * FROM messages WHERE status='waiting_attach' ORDER BY received"):
            did |= self._attach_message(m)
        return did

    def _attach_message(self, m: Dict[str, Any]) -> bool:
        """A message with photos or clips (protocol 4): wait for its spoken question, then (at most
        attach_asr_wait_s) for its clips' transcripts, then queue one message event. The attachments' own
        states never change here: a store-only photo stays `stored`, a clip `transcribed`."""
        now = self.now()
        atts = [it["id"] for _, it in attach_mod.attached(self.db, m["id"])]
        voice = self.db.item(m["item_id"]) if m["item_id"] else None
        is_voice = bool(voice and voice["kind"] == "voice")
        if m["text"] is None and m["item_id"]:  # a spoken question that is not transcribed yet
            if is_voice and voice["state"] in TRANSCRIBED_OR_LATER:
                said = (voice["asr_text"] or "").strip() if not voice["asr_note"] else ""
                shown = said or ("(no speech recognised)" if not voice["asr_note"] else f"(voice not transcribed: {voice['asr_note']})")
            elif now - m["received"] > self.cfg.voice_wait_max_s:
                said, shown = "", "(this voice message never reached the bridge)"
            else:
                return False
            with self.db.tx() as c:
                c.execute("UPDATE messages SET text=? WHERE id=?", (said, m["id"]))
                self.db.add_event(c, "message", {"message": {
                    "id": m["id"], "role": "me", "bot_id": m["bot_id"], "text": shown,
                    "created_at": m["created_at"], "reply_to": None, "attachments": atts}})
            return True
        photos, lines, pending = attach_mod.plan(self.db, attach_mod.attached(self.db, m["id"]))
        if pending and now - m["received"] < self.cfg.attach_asr_wait_s:
            return False
        question = (m["text"] or "").strip()
        bot = self._effective_bot(m["bot_id"])
        spec = {"text": "\n".join(([question] if question else []) + lines), "created_at": m["created_at"],
                "received_at": iso_from_epoch(m["received"]), "duration_ms": voice["duration_ms"] if is_voice else None,
                "photos": photos, "extra": {}, "recent": self.link.recent_for(bot.id, m["id"])}
        with self.db.tx() as c:
            self._create_delivery(c, dtype="message", event_id=m["id"], bot=bot,
                                  items=[voice["id"]] if is_voice else [], spec=spec)
            c.execute("UPDATE messages SET status='queued', delivery_id=?, text=? WHERE id=?",
                      (m["id"], question, m["id"]))
        LOG.info("message with attachments queued id=%s attachments=%d pictures=%d", m["id"], len(atts), len(photos))
        return True

    # ----- recordings -----
    def _attachments(self, parent_ids: Sequence[str]) -> List[Dict[str, Any]]:
        if not parent_ids:
            return []
        q = ",".join("?" * len(parent_ids))
        return self.db.all(f"SELECT * FROM items WHERE parent_id IN ({q}) AND kind IN ('photo','keyframe') "
                           "ORDER BY registered", tuple(parent_ids))

    def _waiting_on_uploads(self, atts: Sequence[Dict[str, Any]], since: float) -> bool:
        now = self.now()
        active = [a for a in atts if not a["stored"] and now - a["last_activity"] < 600]
        return bool(active) and now - since < self.cfg.attach_wait_max_s

    def _recordings(self) -> bool:
        did = False
        for rec in self.db.all("SELECT * FROM items WHERE kind='recording' AND state='transcribed' "
                               "AND delivery_id IS NULL ORDER BY stored_at"):
            if self.now() < (rec["stored_at"] or 0) + self.cfg.photo_grace_s:
                continue
            atts = self._attachments([rec["id"]])
            if self._waiting_on_uploads(atts, rec["stored_at"] or 0):
                continue
            pics = [a for a in atts if a["stored"] and not a["delivery_id"]]
            pics.sort(key=lambda a: (a["offset_ms"] is None, a["offset_ms"] or 0, a["registered"]))
            photos, markers = [], []
            for n, p in enumerate(pics, 1):
                label = f"photo {n} @ {fmt_offset(p['offset_ms'])}" if p["offset_ms"] is not None else f"photo {n}"
                markers.append((p["offset_ms"], label))
                photos.append(_photo(n, p["id"], label, p["offset_ms"]))
            text = self._recording_text(rec, markers)
            with self.db.tx() as c:
                self.db.set_item(c, rec["id"], transcript=text, delivery_id=rec["id"])
                for f in photos:
                    self.db.set_item(c, f["item_id"], delivery_id=rec["id"], photo_no=f["n"], emit=False)
                self._create_delivery(c, dtype="recording", event_id=rec["id"], bot=self._effective_bot(rec["bot_id"]),
                                      items=[rec["id"]] + [f["item_id"] for f in photos],
                                      spec=self._spec(text, rec, photos, rec["duration_ms"]))
            did = True
        return did

    def _recording_text(self, rec: Dict[str, Any], markers: List[Tuple[Optional[int], str]]) -> str:
        if rec["asr_note"]:
            base = f"(this recording could not be transcribed: {rec['asr_note']}. The original stays on the bridge computer.)"
            return base + ("\n" + " ".join(f"[{m[1]}]" for m in markers) if markers else "")
        text = rec["asr_text"] or ""
        if not text.strip():
            text = "(no speech recognised)"
            words: List[Any] = []
        else:
            words = json.loads(rec["asr_words"] or "[]")
        return place_markers(text, words, markers)

    # ----- videos -----
    def _videos(self) -> bool:
        did = False
        rows = self.db.all("SELECT * FROM items WHERE kind='video' AND stored=1 AND delivery_id IS NULL")
        groups: Dict[str, List[Dict[str, Any]]] = {}
        for r in rows:
            groups.setdefault(r["group_id"] or r["id"], []).append(r)
        for gkey in groups:
            members = self.db.all("SELECT * FROM items WHERE kind='video' AND (group_id=? OR id=?)", (gkey, gkey))
            delivered = [m for m in members if m["delivery_id"]]
            stored = [m for m in members if m["stored"]]
            undelivered = [m for m in stored if not m["delivery_id"]]
            if delivered:
                did |= self._late_video_parts(delivered, undelivered)
                continue
            if any(m["state"] not in TRANSCRIBED_OR_LATER for m in stored):
                continue  # a stored part is still being transcribed
            expected = max([m["parts"] or 1 for m in members] + [1])
            have = {m["part"] or 1 for m in stored}
            complete = all(p in have for p in range(1, expected + 1))
            first = min(m["stored_at"] or 0 for m in stored)
            last = max(m["stored_at"] or 0 for m in stored)
            if not complete and self.now() - first < self.cfg.video_group_timeout_s:
                continue
            if self.now() < last + self.cfg.keyframe_grace_s:
                continue
            parts = sorted(stored, key=lambda m: (m["part"] or 1, m["registered"]))
            atts = self._attachments([m["id"] for m in parts])
            if self._waiting_on_uploads(atts, last):
                continue
            self._deliver_video_group(parts, atts, expected, complete)
            did = True
        return did

    @staticmethod
    def _part_text(p: Dict[str, Any]) -> str:
        if p["asr_note"]:
            return f"(this part could not be transcribed: {p['asr_note']})"
        return (p["asr_text"] or "").strip() or "(no speech recognised)"

    def _deliver_video_group(self, parts: List[Dict[str, Any]], atts: List[Dict[str, Any]],
                             expected: int, complete: bool) -> None:
        primary = parts[0]
        starts: Dict[str, int] = {}
        acc = 0
        for p in parts:
            starts[p["id"]] = acc
            acc += p["duration_ms"] or 0
        multi = len(parts) > 1 or expected > 1
        texts = []
        for p in parts:
            if multi:
                lens = LENS.get(p["lens"] or "", "")
                texts.append(f"[part {p['part'] or 1}{' · ' + lens if lens else ''}]\n{self._part_text(p)}")
            else:
                texts.append(self._part_text(p))
        if not complete:
            have = {p["part"] or 1 for p in parts}
            missing = [str(i) for i in range(1, expected + 1) if i not in have]
            texts.append(f"(part {', '.join(missing)} not received)")
        kfs = [a for a in atts if a["stored"] and not a["delivery_id"]]
        kfs.sort(key=lambda a: (starts.get(a["parent_id"], 0) + (a["offset_ms"] or 0), a["registered"]))
        photos = []
        for n, k in enumerate(kfs, 1):
            off = starts.get(k["parent_id"], 0) + (k["offset_ms"] or 0) if k["offset_ms"] is not None else None
            photos.append(_photo(n, k["id"], f"key frame {n}" + (f" @ {fmt_offset(off)}" if off is not None else ""), off))
        spec = self._spec("\n".join(texts), primary, photos, acc or None, group_id=primary["group_id"],
                          parts=expected if multi else None, lens=None if multi else primary["lens"])
        with self.db.tx() as c:
            for p in parts:
                self.db.set_item(c, p["id"], delivery_id=primary["id"], emit=False)
            for f in photos:
                self.db.set_item(c, f["item_id"], delivery_id=primary["id"], photo_no=f["n"], emit=False)
            self._create_delivery(c, dtype="video", event_id=primary["id"], bot=self._effective_bot(primary["bot_id"]),
                                  items=[p["id"] for p in parts] + [f["item_id"] for f in photos], spec=spec)

    def _late_video_parts(self, delivered: List[Dict[str, Any]], late: List[Dict[str, Any]]) -> bool:
        did = False
        parent_event = delivered[0]["delivery_id"]
        for p in late:
            if p["state"] not in TRANSCRIBED_OR_LATER:
                continue
            text = f"[late: part {p['part'] or 1}]\n{self._part_text(p)}"
            kfs = [a for a in self._attachments([p["id"]]) if a["stored"] and not a["delivery_id"]]
            photos = [_photo(n, k["id"], f"late key frame {n}", k["offset_ms"]) for n, k in enumerate(kfs, 1)]
            spec = self._spec(text, p, photos, p["duration_ms"], late=True, group_id=p["group_id"],
                              parent_event_id=parent_event)
            with self.db.tx() as c:
                self.db.set_item(c, p["id"], delivery_id=p["id"], emit=False)
                for f in photos:
                    self.db.set_item(c, f["item_id"], delivery_id=p["id"], photo_no=f["n"], emit=False)
                self._create_delivery(c, dtype="video", event_id=p["id"], bot=self._effective_bot(p["bot_id"]),
                                      items=[p["id"]] + [f["item_id"] for f in photos], spec=spec)
            did = True
        return did

    # ----- photos / key frames -----
    def _photos(self) -> bool:
        did = False
        for p in self.db.all("SELECT * FROM items WHERE kind IN ('photo','keyframe') AND stored=1 "
                             "AND delivery_id IS NULL ORDER BY stored_at"):
            parent = self.db.item(p["parent_id"]) if p["parent_id"] else None
            if parent and parent["store_only"]:  # a key frame of a clip that stays on the Mac (protocol 3.1)
                with self.db.tx() as c:
                    self.db.set_item(c, p["id"], store_only=1, delivery_id=p["id"], emit=False)
                continue
            if p["parent_id"] and parent is None:
                if self.now() - (p["stored_at"] or 0) < self.cfg.orphan_timeout_s:
                    continue  # its recording/video may still be on the way
                self._standalone_photo(p, note="(its recording or video never arrived, so it is sent on its own)")
            elif parent is None or parent["kind"] not in ("recording", "video"):
                self._standalone_photo(p)
            elif parent["delivery_id"]:
                self._late_photo(p, parent)
            else:
                continue  # will travel with its recording/video
            did = True
        return did

    def _standalone_photo(self, p: Dict[str, Any], note: str = "") -> None:
        spec = self._spec(note, p, [_photo(1, p["id"], "photo", None)], lens=p["lens"])
        with self.db.tx() as c:
            self.db.set_item(c, p["id"], delivery_id=p["id"], photo_no=1, emit=False)
            self._create_delivery(c, dtype="photo", event_id=p["id"], bot=self._effective_bot(p["bot_id"]),
                                  items=[p["id"]], spec=spec)

    def _late_photo(self, p: Dict[str, Any], parent: Dict[str, Any]) -> None:
        r = self.db.one("SELECT MAX(photo_no) AS n FROM items WHERE parent_id=? AND photo_no IS NOT NULL", (parent["id"],))
        n = ((r or {}).get("n") or 0) + 1
        noun = "photo" if p["kind"] == "photo" else "key frame"
        label = f"{noun} {n} @ {fmt_offset(p['offset_ms'])}" if p["offset_ms"] is not None else f"{noun} {n}"
        what = "recording" if parent["kind"] == "recording" else "video"
        spec = self._spec(f"A {noun} of the {what}, sent late: [{label}]", p, [_photo(n, p["id"], label, p["offset_ms"])],
                          late=True, parent_event_id=parent["delivery_id"])
        with self.db.tx() as c:
            self.db.set_item(c, p["id"], delivery_id=p["id"], photo_no=n, emit=False)
            self._create_delivery(c, dtype="photo", event_id=p["id"], bot=self._effective_bot(p["bot_id"]),
                                  items=[p["id"]], spec=spec)

    # ------------------------------------------------------------------ delivery
    def delivery_step(self) -> bool:
        rows = self.db.all("SELECT * FROM deliveries WHERE status='pending' AND next_at<=? ORDER BY created LIMIT 50",
                           (self.now(),))
        for d in rows:
            bot = self.cfg.bot(d["bot_id"]) or self.cfg.default_bot()
            if not self.cfg.ready(bot):
                continue
            spec = json.loads(d["spec"])
            parent = (spec.get("extra") or {}).get("parent_event_id")
            if parent:  # a late photo/part goes out after the event it belongs to
                pd = self.db.one("SELECT status FROM deliveries WHERE id=?", (parent,))
                if pd and pd["status"] != "delivered":
                    continue
            self._deliver(d, bot, spec)
            return True
        return False

    def _deliver(self, d: Dict[str, Any], bot: Bot, spec: Dict[str, Any]) -> None:
        try:
            payload, _ = build_payload(d, spec)
            self.webhook.send(bot, payload)
        except WebhookError as e:
            return self._delivery_failed(d, f"webhook:{e.short()}", f"sending to {bot.name} failed ({e.short()}); retrying later")
        except egress.RawMediaBlocked as e:
            LOG.error("BLOCKED outbound raw media delivery=%s reason=%s", d["id"], e)
            return self._delivery_failed(d, "blocked", "internal error: blocked content that must not leave", min_delay=86400)
        except (OSError, StorageError, ValueError) as e:
            return self._delivery_failed(d, f"local:{type(e).__name__}", "local processing error; retrying later")
        LOG.info("delivered id=%s type=%s bot=%s photos=%d chars=%d", d["id"], d["type"], bot.id,
                 len(payload["photos"]), len(spec.get("text") or ""))
        with self.db.tx() as c:
            c.execute("UPDATE deliveries SET status='delivered', delivered=?, last_error=NULL WHERE id=?",
                      (self.now(), d["id"]))
            for iid in json.loads(d["item_ids"]):
                it = c.execute("SELECT state FROM items WHERE id=?", (iid,)).fetchone()
                if it and it["state"] in ("stored", "transcribing", "transcribed"):
                    self.db.set_item(c, iid, state="forwarded", error=None)
                elif it:
                    self.db.set_item(c, iid, error=None)
            if d["type"] == "message":
                c.execute("UPDATE messages SET status='done' WHERE id=?", (d["id"],))
            if self.webhook.mock:
                self.link.schedule_mock_reply(c, d["id"], mock_reply_text(payload, bot.name))
        self.notify("mock")

    def _delivery_failed(self, d: Dict[str, Any], code: str, human: str, min_delay: float = 0) -> None:
        attempts = d["attempts"] + 1
        delay = max(min_delay, self._backoff(attempts, 10, self.cfg.delivery_max_backoff_s))
        LOG.warning("delivery failed id=%s type=%s err=%s attempt=%d retry_in=%.0fs", d["id"], d["type"], code,
                    attempts, delay)
        with self.db.tx() as c:
            c.execute("UPDATE deliveries SET attempts=?, next_at=?, last_error=? WHERE id=?",
                      (attempts, self.now() + delay, code, d["id"]))
            for iid in json.loads(d["item_ids"]):
                it = c.execute("SELECT state FROM items WHERE id=?", (iid,)).fetchone()
                if it and it["state"] not in ("forwarded", "replied"):
                    self.db.set_item(c, iid, error=human)

    def mock_step(self) -> bool:
        return self.link.fire_mock_replies() if self.webhook.mock else False

    # ------------------------------------------------------------------ housekeeping
    def house_step(self) -> bool:
        try:
            n = self.db.prune_events(self.cfg.events_keep)
            if n:
                LOG.info("pruned %d old events", n)
        except Exception as e:
            LOG.warning("prune failed type=%s", type(e).__name__)
        try:
            (self.cfg.data_dir / "health").write_text(iso_now())
        except OSError:
            pass
        return False

    # ------------------------------------------------------------------ threads
    def _loop(self, name: str, step: Callable[[], bool], idle: float) -> None:
        while not self.stop_event.is_set():
            try:
                did = step()
            except Exception as e:  # never let a worker die
                LOG.warning("worker %s error type=%s", name, type(e).__name__)
                did = False
                self.stop_event.wait(2)
            if not did:
                self.wake[name].wait(idle)
                self.wake[name].clear()

    def start(self) -> None:
        specs = [("asr_voice", lambda: self.asr_step("voice"), 5), ("asr_bulk", lambda: self.asr_step("bulk"), 5),
                 ("orch", self.orchestrate_step, 2), ("deliver", self.delivery_step, 2),
                 ("mock", self.mock_step, 1), ("house", self.house_step, 30)]
        for name, fn, idle in specs:
            th = threading.Thread(target=self._loop, args=(name, fn, idle), name=name, daemon=True)
            th.start()
            self.threads.append(th)

    def alive(self) -> bool:
        return all(t.is_alive() for t in self.threads) if self.threads else False

    def stop(self) -> None:
        self.stop_event.set()
        self.notify()
