"""What the bot sees and how it answers (protocol 6.1 payload, 6.2 tools).

`build_payload` makes the webhook body and the `get_r1_event` result from the same
stored delivery. `BotLink.reply` is the one way a bot answer reaches the R1: the
MCP tool `reply_to_r1` calls it, and so does the fake bot in mock mode.
"""
from __future__ import annotations

import hashlib
import json
import logging
import re
import time
from typing import Any, Dict, List, Optional, Tuple

from . import attach, egress
from .config import Config
from .db import DB
from .storage import Storage, StorageError
from .util import is_int, is_uuid4, is_uuid_prefix, iso_from_epoch, iso_now, new_uuid

LOG = logging.getLogger("r1-bridge.bot")

TEXT_MAX = 20000
REPLY_MAX = 4000
SPEECH_MAX = 600
STYLES = ("voice", "text")
REPLIES_PER_EVENT = 5
RECENT_S, RECENT_N, RECENT_CHARS = 30 * 60, 6, 500
EXTRA_KEYS = ("group_id", "parts", "lens", "late", "parent_event_id")
SHORT_ID_MIN = 8


def not_found(days: float) -> str:
    return (f"event not found. Only events that this bridge sent to you in the last {days:g} days can be used; "
            "copy event_id exactly from the R1 JSON in the webhook body. get_r1_event and get_r1_photo also take "
            f"the first {SHORT_ID_MIN} or more characters of an event_id when exactly one such event starts with "
            "them; reply_to_r1 needs the full event_id.")

_CTRL = re.compile(r"[\x00-\x08\x0b-\x1f\x7f]")


class ToolError(Exception):
    """A problem the bot can act on; returned as an MCP tool result with isError."""


def reply_style(d: Dict[str, Any]) -> str:
    """How the bot should write (protocol 6.1): `voice` for a question the owner spoke (a message with its voice
    item), `text` for everything else. Worked out from the delivery, so it holds for old deliveries too."""
    if d["type"] == "message":
        try:
            return "voice" if json.loads(d["item_ids"] or "[]") else "text"
        except ValueError:
            return "text"
    return "text"


def build_payload(d: Dict[str, Any], spec: Dict[str, Any], text_offset: int = 0) -> Tuple[Dict[str, Any], Optional[int]]:
    """Protocol 6.1 fields for a delivery. Returns (payload, next_text_offset or None)."""
    text = spec.get("text") or ""
    end = text_offset + TEXT_MAX
    more = end < len(text)
    p: Dict[str, Any] = {
        "source": "r1", "type": d["type"], "bot": d["bot_id"], "event_id": d["id"], "reply_style": reply_style(d),
        "created_at": spec.get("created_at"), "received_at": spec.get("received_at"), "is_owner": True,
        "text": text[text_offset:end], "text_truncated": more, "duration_ms": spec.get("duration_ms"),
        "photos": [{"n": f["n"], "title": f.get("title"), "offset_ms": f.get("offset_ms")}
                   for f in spec.get("photos") or []],
    }
    if d["type"] == "message":
        p["recent"] = spec.get("recent") or []
    extra = spec.get("extra") or {}
    for k in EXTRA_KEYS:
        if extra.get(k) is not None:
            p[k] = extra[k]
    return p, (end if more else None)


def _hash(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()[:32]


class BotLink:
    def __init__(self, cfg: Config, db: DB, storage: Storage):
        self.cfg, self.db, self.storage = cfg, db, storage

    # ----- lookup -----
    def find_event(self, event_id: Any, short_ok: bool = False) -> Dict[str, Any]:
        """A delivered event of at most R1_HISTORY_DAYS; anything else is 'not found' (protocol 6.2).

        With short_ok (the two read tools), the first 8 or more characters of an event_id are enough when
        exactly one such event starts with them. The prefix is checked character by character against the
        UUID v4 shape first and compared with substr(), never LIKE, so no wildcard can come from the bot."""
        since = time.time() - self.cfg.event_ttl_s
        if is_uuid4(event_id):
            d = self.db.one("SELECT * FROM deliveries WHERE id=? AND status='delivered' AND delivered>=?",
                            (event_id, since))
        elif short_ok and is_uuid_prefix(event_id) and len(event_id) >= SHORT_ID_MIN:
            rows = self.db.all("SELECT * FROM deliveries WHERE id>=? AND id<? AND substr(id, 1, ?)=? "
                               "AND status='delivered' AND delivered>=? LIMIT 2",
                               (event_id, event_id + "~", len(event_id), event_id, since))
            d = rows[0] if len(rows) == 1 else None
        else:
            d = None
        if not d:
            raise ToolError(not_found(self.cfg.history_days))
        return d

    def get_event(self, event_id: Any, text_offset: Any = None) -> Dict[str, Any]:
        d = self.find_event(event_id, short_ok=True)
        off = 0 if text_offset is None else text_offset
        spec = json.loads(d["spec"])
        length = len(spec.get("text") or "")
        if not is_int(off) or off < 0 or off > length:
            raise ToolError(f"text_offset must be a whole number from 0 to {length} (the text length).")
        payload, nxt = build_payload(d, spec, off)
        if nxt is not None:
            payload["next_text_offset"] = nxt
        payload["replies"] = [r["text"] for r in self.db.all(
            "SELECT text FROM replies WHERE event_id=? ORDER BY created", (d["id"],))]
        return payload

    def get_photo(self, event_id: Any, n: Any) -> Tuple[bytes, str]:
        d = self.find_event(event_id, short_ok=True)
        photos = json.loads(d["spec"]).get("photos") or []
        have = [f["n"] for f in photos]
        f = next((f for f in photos if is_int(n) and f["n"] == n), None)
        if f is None:
            hint = f"it has photos n = {', '.join(map(str, have))}" if have else "it has no photos"
            raise ToolError(f"no photo n={n!r} in this event; {hint}.")
        box = None
        if d["type"] == "message":  # protocol 4: the photos and key frames of the clips attached to this message
            ok = f["item_id"] in attach.allowed(self.db, d["id"])
            it = self.db.item(f["item_id"]) if ok else None
            box = attach.crop_box(self.db, it) if it else None  # cropped on the R1: shown cropped
        else:
            it = self.db.item(f["item_id"]) if f["item_id"] in json.loads(d["item_ids"]) else None
        gone = ToolError(f"photo {n} is no longer on the Mac; answer without it.")
        if not it or not it["stored"] or it.get("local_gone"):
            raise gone
        try:
            path = self.storage.path(it["rel_path"])
            if not path.exists():
                raise gone
            data = egress.shareable_jpeg(it, path, box)
        except egress.RawMediaBlocked as e:
            LOG.error("photo refused event=%s n=%s reason=%s", d["id"], n, e)
            raise ToolError(f"photo {n} cannot be shared; answer without it.") from None
        except (egress.PhotoUnavailable, StorageError, OSError) as e:
            LOG.warning("photo unavailable event=%s n=%s why=%s", d["id"], n, e)
            raise ToolError(f"photo {n} cannot be prepared right now; try once more later or answer without it.") \
                from None
        return data, f.get("title") or f"photo {n}"

    # ----- answer -----
    def reply(self, event_id: Any, text: Any, speech: Any = None, style: Any = None) -> Dict[str, Any]:
        """`speech` and `style` are optional (protocol 6.2). A bad value never costs the reply: the text is shown
        anyway and the result says what was not used."""
        d = self.find_event(event_id)
        if not isinstance(text, str):
            raise ToolError("text must be a string.")
        text = _CTRL.sub("", text.replace("\r\n", "\n").replace("\r", "\n")).strip()
        if not 1 <= len(text) <= REPLY_MAX:
            raise ToolError(f"text must be 1 to {REPLY_MAX} characters (got {len(text)}); "
                            f"split a long answer into several replies, at most {REPLIES_PER_EVENT} per event.")
        notes: List[str] = []
        default = reply_style(d)
        if style is None or style == "":
            style = default
        elif isinstance(style, str) and style.strip().lower() in STYLES:
            style = style.strip().lower()
        else:
            notes.append(f"style must be voice or text; shown as {default} (this event's reply_style).")
            style = default
        if speech is not None and speech != "":
            if not isinstance(speech, str):
                notes.append("speech must be a string; not used, the text will be read aloud instead.")
                speech = None
            else:
                speech = _CTRL.sub(" ", speech.replace("\r\n", "\n").replace("\r", "\n")).strip()
                if not speech:
                    speech = None
                elif len(speech) > SPEECH_MAX:
                    notes.append(f"speech must be 1 to {SPEECH_MAX} characters (got {len(speech)}); not used, "
                                 "the text will be read aloud instead.")
                    speech = None
        else:
            speech = None
        h, shown = _hash(text), d["type"] != "bridge_test"
        with self.db.tx() as c:
            n = c.execute("SELECT COUNT(*) FROM replies WHERE event_id=?", (d["id"],)).fetchone()[0]
            if c.execute("SELECT 1 FROM replies WHERE event_id=? AND text_hash=?", (d["id"], h)).fetchone():
                return {"ok": True, "duplicate": True, "replies_used": n, "replies_left": REPLIES_PER_EVENT - n}
            # (a repeated text keeps what was stored with it the first time, speech and style included)
            if n >= REPLIES_PER_EVENT:
                raise ToolError(f"this event already has {REPLIES_PER_EVENT} replies, the maximum; nothing was sent.")
            msg_id, now = new_uuid(), time.time()
            c.execute("INSERT INTO replies(msg_id, event_id, bot_id, text, text_hash, created, speech, style) "
                      "VALUES(?,?,?,?,?,?,?,?)", (msg_id, d["id"], d["bot_id"], text, h, now, speech, style))
            if shown:
                self.db.add_event(c, "message", {"message": {
                    "id": msg_id, "role": "bot", "bot_id": d["bot_id"], "text": text, "created_at": iso_now(),
                    "reply_to": d["id"], "style": style}})
                for iid in json.loads(d["item_ids"]):
                    it = c.execute("SELECT state FROM items WHERE id=?", (iid,)).fetchone()
                    if it and it["state"] == "forwarded":
                        self.db.set_item(c, iid, state="replied")
        LOG.info("reply event=%s type=%s n=%d chars=%d style=%s speech_chars=%d notes=%d", d["id"], d["type"], n + 1,
                 len(text), style, len(speech or ""), len(notes))
        out: Dict[str, Any] = {"ok": True, "duplicate": False, "replies_used": n + 1,
                               "replies_left": REPLIES_PER_EVENT - n - 1, "style": style,
                               "speech": "yours" if speech else "the text"}
        if notes:
            out["note"] = " ".join(notes)
        return out

    def recent_for(self, bot_id: str, exclude_id: str) -> List[Dict[str, Any]]:
        """The same bot's conversation of the last 30 minutes (protocol 6.1 `recent`)."""
        since = time.time() - RECENT_S
        rows = [(m["received"], "me", m["text"], m["created_at"]) for m in self.db.all(
            "SELECT m.received, m.text, m.created_at FROM messages m JOIN deliveries d ON d.id=m.id "
            "WHERE d.bot_id=? AND m.received>=? AND m.id<>? AND COALESCE(m.text,'')<>''", (bot_id, since, exclude_id))]
        rows += [(r["created"], "bot", r["text"], None) for r in self.db.all(
            "SELECT r.created, r.text FROM replies r JOIN deliveries d ON d.id=r.event_id "
            "WHERE r.bot_id=? AND r.created>=? AND d.type<>'bridge_test'", (bot_id, since))]
        rows.sort(key=lambda r: r[0])
        return [{"role": role, "text": text[:RECENT_CHARS], "at": at or iso_from_epoch(t)}
                for t, role, text, at in rows[-RECENT_N:]]

    # ----- mock mode: the fake bot answers through reply() -----
    def schedule_mock_reply(self, c: Any, event_id: str, text: str) -> None:
        c.execute("INSERT OR IGNORE INTO mock_replies(event_id, text, due) VALUES(?,?,?)",
                  (event_id, text, time.time() + self.cfg.mock_reply_delay_s))

    def fire_mock_replies(self) -> bool:
        rows = self.db.all("SELECT * FROM mock_replies WHERE due<=? ORDER BY due LIMIT 20", (time.time(),))
        for r in rows:
            try:
                self.reply(r["event_id"], r["text"])
            except ToolError as e:
                LOG.warning("mock reply dropped event=%s: %s", r["event_id"], e)
            self.db.exec("DELETE FROM mock_replies WHERE event_id=?", (r["event_id"],))
        return bool(rows)
