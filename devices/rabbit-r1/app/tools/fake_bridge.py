#!/usr/bin/env python3
"""A stand-in for the bridge that follows docs/protocol.md v1 (at the repository root), for testing the R1 app.

Standard library only. Run it with:  python3 -I tools/fake_bridge.py --port 4311 --token test-token
The emulator reaches it at http://10.0.2.2:4311.

It stores uploads under --data, walks every stored item through the state ladder of section 3.4,
answers as the bot, and has a few test-only switches under /_test/ (loopback only, no token):
  POST /_test/faults  {"drop_puts":1, "offline":true, "delay_put_s":0.5, "reject_auth":false,
                       "features":true, "video_max_ms":120000, "speech_working":2, "speech_unavailable":false}
  POST /_test/reply   {"text":"...", "bot_id":"agent", "style":"voice", "reply_to":null}  the bot says something now
                      ({"role":"me", "text":"..."}: the owner's side, for screenshots)
  GET  /_test/state   items, messages, crops, speech requests, recent requests

0.4.0: `features` in the config (speech, crop; switched off with
"features":false, as an older bridge has none), GET /v1/messages/{id}/speech (202 "working" a set
number of times, then the --speech-file as audio/mp4), PUT /v1/items/{id}/crop (checked as the
bridge does, kept for /_test/state).

0.5.0 (protocol.md 3.1, 3.6, 4, 5): features store_only, attach and transcript
(each switched with the fault of the same name; --v4 acts as a 0.4 bridge without them). A photo
or clip registered with "to_bot": false stops at stored (photo) or transcribed (clip) and gets no
answer; its key frames follow the clip. Messages take "attachments": photos and clips of any bot,
a clip by its first part; 422 bad_attachment, or 409 incomplete with Retry-After and item_id until
every part and key frame is stored and "keyframe_grace_s" (45) has passed since the clip's last
part was stored. Refusals are not remembered. Only a spoken question gets a role "me" event (with
its attachments). GET /v1/items/{id}/transcript answers with made-up sentences spread over the
recording, the first a little after 0: "transcript_mode" is "timed", "untimed", "empty" or "hold"
(always 202 "transcribing"); "transcript_lang" is "en" (default) or "zh" (Chinese sample sentences, to
check the Chinese interface).
"""
import argparse
import hashlib
import json
import os
import re
import threading
import time
import uuid
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

LADDER = ["receiving", "stored", "transcribing", "transcribed", "forwarded", "replied"]
KINDS = {"recording", "photo", "video", "keyframe", "voice"}
UUID_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")


def now():
    return datetime.now(timezone.utc).astimezone().isoformat(timespec="milliseconds")


class Store:
    def __init__(self, data_dir, max_chunk, step_s):
        self.dir = data_dir
        os.makedirs(self.dir, exist_ok=True)
        self.max_chunk = max_chunk
        self.step_s = step_s
        self.lock = threading.Condition()
        self.items = {}
        self.messages = {}
        self.events = []
        # From the clock, so an app that saw an earlier run's events still gets this run's (a real
        # bridge keeps its sequence in its database).
        self.seq = int(time.time())
        self.log = []
        self.faults = {"drop_puts": 0, "offline": False, "delay_put_s": 0.0, "reject_auth": False,
                       "features": True, "video_max_ms": 120000, "speech_working": 1, "speech_unavailable": False,
                       "reply_style": "text", "reply_text": "",
                       "store_only": True, "attach": True, "transcript": True,
                       "transcript_mode": "timed", "transcript_lang": "en", "keyframe_grace_s": 45}
        self.bot_ids = set()
        self.crops = {}
        self.speech_polls = {}
        self.speech_file = None

    # ---------- events ----------
    def emit(self, kind, body):
        with self.lock:
            self.seq += 1
            self.events.append({"seq": self.seq, "type": kind, kind: body})
            self.lock.notify_all()

    def events_after(self, after, wait):
        deadline = time.time() + wait
        with self.lock:
            while True:
                out = [e for e in self.events if e["seq"] > after]
                left = deadline - time.time()
                if out or left <= 0:
                    cursor = out[-1]["seq"] if out else min(after, self.seq)
                    return {"cursor": cursor, "events": out}
                self.lock.wait(left)

    # ---------- items ----------
    def path(self, item_id):
        return os.path.join(self.dir, item_id + ".part")

    def status(self, it):
        return {"id": it["id"], "kind": it["kind"], "state": it["state"], "stored": it["stored"],
                "received_bytes": it["received"], "transcript": it.get("transcript"), "error": None,
                "updated_at": it["updated_at"]}

    def set_state(self, it, state, **extra):
        with self.lock:
            it["state"] = state
            it["updated_at"] = now()
            it.update(extra)
            st = self.status(it)
        self.emit("item", st)

    def kept_only(self, it):
        """Stored without going to the bot (0.5.0): to_bot false on a top-level photo or clip, and that clip's key frames."""
        if it["kind"] in ("photo", "video") and it.get("parent_id") is None:
            return it.get("to_bot") is False
        if it["kind"] == "keyframe":
            # It follows its clip once the clip is registered; before, its own value counts.
            parent = self.items.get(it.get("parent_id") or "")
            return (parent.get("to_bot") if parent else it.get("to_bot")) is False
        return False

    def progress(self, it):
        """stored -> (transcribing -> transcribed) -> forwarded -> replied, plus the bot's answer."""
        def run():
            k = it["kind"]
            kept = self.kept_only(it)
            if kept and k != "video":
                return
            if k in ("recording", "video", "voice"):
                time.sleep(self.step_s)
                self.set_state(it, "transcribing")
                time.sleep(self.step_s)
                text = {"recording": "(fake transcript) This is a test recording.",
                        "video": "(fake transcript) The sound of the clip.",
                        "voice": "(fake transcript) What did we just decide in the meeting?"}[k]
                self.set_state(it, "transcribed", transcript=text)
                if kept:
                    return
                if k == "voice":
                    for m in list(self.messages.values()):
                        if m.get("item_id") == it["id"]:
                            mine = {"id": m["id"], "role": "me", "bot_id": m["bot_id"], "text": text,
                                    "created_at": m["created_at"], "reply_to": None}
                            if m.get("attachments"):
                                mine["attachments"] = m["attachments"]
                            self.emit("message", mine)
                            self.bot_reply(m["bot_id"], m["id"], "Got your voice message: " + text + self.seen(m), style="voice")
            time.sleep(self.step_s)
            self.set_state(it, "forwarded")
            time.sleep(self.step_s)
            self.set_state(it, "replied")
            top = it.get("parent_id") is None and (it.get("group_id") is None or it.get("part") == 1)
            if top and k != "voice":
                name = {"recording": "recording", "photo": "photo", "video": "clip", "keyframe": "key frame"}.get(k, k)
                self.bot_reply(it["bot_id"], it["id"], self.faults["reply_text"] or "Filed this %s." % name,
                               style=self.faults["reply_style"])
        threading.Thread(target=run, daemon=True).start()

    def seen(self, m):
        n = len(m.get("attachments") or [])
        return " (looked at %d attachments)" % n if n else ""

    def attachment_problem(self, b):
        """None, or (code, error, message, extra) as the bridge answers a message's attachments (protocol section 4)."""
        a = b.get("attachments")
        if not a:
            return None
        if not isinstance(a, list) or not 1 <= len(a) <= 4 or len(set(a)) != len(a):
            return 422, "bad_attachment", "1 to 4 different item ids", {}
        groups = set()
        for iid in a:
            it = self.items.get(iid) if isinstance(iid, str) else None
            # Any bot's photo or clip; a clip by its first part, and only once.
            if not it or it["kind"] not in ("photo", "video") or it.get("parent_id") is not None \
                    or (it.get("part") or 1) > 1 or (it.get("group_id") and it["group_id"] in groups):
                return 422, "bad_attachment", "unknown id, wrong kind, or not a clip's first part", {}
            if it.get("group_id"):
                groups.add(it["group_id"])
        for iid in a:
            it = self.items[iid]
            parts = [it] if not it.get("group_id") else \
                [p for p in self.items.values() if p["kind"] == "video" and p.get("group_id") == it["group_id"]]
            ids = {p["id"] for p in parts}
            frames = [k for k in self.items.values() if k["kind"] == "keyframe" and k.get("parent_id") in ids]
            wait = None
            if not all(p["stored"] for p in parts) or not all(k["stored"] for k in frames):
                wait = 5
            elif it["kind"] == "video":
                last = max(p.get("stored_at", 0) for p in parts)
                left = last + self.faults["keyframe_grace_s"] - time.time()
                if left > 0:
                    wait = int(min(left, 10)) + 1
            if wait is not None:
                return 409, "incomplete", "an attachment is not complete yet", {"item_id": iid, "retry_after": wait}
        return None

    def transcript(self, it):
        """Made-up sentences spread over the recording (never real speech). The Chinese list is a fixture for
        the Chinese interface ("transcript_lang": "zh")."""
        zh = ["今天先说三件事。", "第一件是下周的发布，时间不变。", "第二件，测试机再借两台。", "第三件是周五的复盘，大家准备一页纸。",
              "还有一个小问题：样品什么时候到？", "我问一下供应商，明天回复。", "好，那就这样。", "最后提醒一下，周四下午停电一小时。",
              "会议室换到三楼。", "谢谢大家。"]
        en = ["Three things today.", "First, next week's launch: the date stays.", "Second, we borrow two more test units.",
              "Third, Friday's review, one page each.", "One small question: when do the samples arrive?",
              "I'll ask the supplier and reply tomorrow.", "Good, that's it then.", "A reminder: power is off Thursday afternoon for an hour.",
              "The meeting room moves to the third floor.", "Thanks, everyone."]
        words = en if self.faults["transcript_lang"] == "en" else zh
        dur = int(it.get("duration_ms") or 0)
        mode = self.faults["transcript_mode"]
        segs = []
        if mode != "empty" and dur > 0:
            step = 4200
            # The first word rarely starts at 0 (protocol 3.6).
            t = 600
            i = 0
            while t < dur:
                segs.append({"t": t if mode != "untimed" else None, "text": words[i % len(words)]})
                i += 1
                t += step + (i % 3) * 900
        return {"id": it["id"], "duration_ms": dur, "timed": mode != "untimed", "segments": segs}

    def bot_reply(self, bot_id, reply_to, text, delay=None, style="text"):
        """A question asked by holding to talk gets a "voice" reply (0.4.0)."""
        def run():
            time.sleep(self.step_s if delay is None else delay)
            mid = str(uuid.uuid4())
            with self.lock:
                self.bot_ids.add(mid)
            m = {"id": mid, "role": "bot", "bot_id": bot_id or "agent", "text": text, "created_at": now(), "reply_to": reply_to}
            if self.faults["features"]:
                m["style"] = style
            self.emit("message", m)
        threading.Thread(target=run, daemon=True).start()


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    store = None
    token = None

    def log_message(self, fmt, *args):
        pass

    # ---------- helpers ----------
    def send(self, code, obj, headers=None):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def error(self, code, err, message, headers=None, **extra):
        e = {"code": err, "message": message}
        e.update(extra)
        self.send(code, {"error": e}, headers)

    def body(self):
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(n) if n else b""

    def json_body(self):
        try:
            return json.loads(self.body() or b"{}")
        except ValueError:
            return None

    def record(self, extra=""):
        with self.store.lock:
            self.store.log.append("%s %s %s %s" % (time.strftime("%H:%M:%S"), self.command, self.path.split("?")[0], extra))
            del self.store.log[:-400]

    def gate(self):
        """False if the request was answered (or dropped) here."""
        u = urlparse(self.path)
        if u.path.startswith("/_test/"):
            return True
        if self.store.faults["offline"]:
            self.record("dropped(offline)")
            self.close_connection = True
            try:
                self.connection.shutdown(2)
            except OSError:
                pass
            return False
        if u.path == "/healthz":
            return True
        auth = self.headers.get("Authorization") or ""
        if self.store.faults["reject_auth"] or auth != "Bearer " + self.token:
            self.record("401 (auth header %s, %d chars, agent %r, from %s)" % (
                "present" if auth else "missing", len(auth), self.headers.get("User-Agent"), self.client_address[0]))
            self.error(401, "unauthorized", "bad or missing token")
            return False
        return True

    # ---------- routes ----------
    def do_GET(self):
        if not self.gate():
            return
        u = urlparse(self.path)
        s = self.store
        if u.path == "/healthz":
            return self.send(200, {"ok": True})
        if u.path == "/v1/config":
            self.record()
            cfg = {"protocol": 1, "server_time": now(), "motd": "fake bridge",
                   "bots": [{"id": "agent", "name": "Agent", "default": True, "ready": True},
                            {"id": "work", "name": "Work assistant", "default": False, "ready": False}],
                   "limits": {"max_chunk_bytes": s.max_chunk, "video_max_ms": s.faults["video_max_ms"],
                              "max_item_bytes": 2147483648}}
            if s.faults["features"]:
                cfg["features"] = {"speech": True, "crop": True}
                for k in ("store_only", "attach", "transcript"):
                    if s.faults[k]:
                        cfg["features"][k] = True
            return self.send(200, cfg)
        m = re.match(r"^/v1/items/([^/]+)/transcript$", u.path)
        if m:
            it = s.items.get(m.group(1))
            if not (s.faults["features"] and s.faults["transcript"]):
                self.record("404 transcript (no such route)")
                return self.error(404, "not_found", "no such route on an older bridge")
            if not it or it["kind"] != "recording":
                self.record("404 transcript %s" % m.group(1)[:8])
                return self.error(404, "not_found", "no such recording")
            if s.faults["transcript_mode"] == "hold" or LADDER.index(it["state"]) < LADDER.index("transcribed"):
                self.record("202 transcript %s" % it["id"][:8])
                return self.send(202, {"state": "transcribing"})
            t = s.transcript(it)
            self.record("200 transcript %s %d segments" % (it["id"][:8], len(t["segments"])))
            return self.send(200, t)
        m = re.match(r"^/v1/messages/([^/]+)/speech$", u.path)
        if m:
            return self.speech(m.group(1), parse_qs(u.query))
        if u.path == "/v1/events":
            q = parse_qs(u.query)
            try:
                after = int(q.get("after", ["0"])[0])
                wait = max(0, min(25, int(q.get("wait", ["0"])[0])))
            except ValueError:
                return self.error(400, "bad_request", "after/wait")
            res = s.events_after(after, wait)
            # An unknown event type, which the app must skip safely.
            if res["events"] and res["events"][-1]["seq"] % 7 == 0:
                res["events"].append({"seq": res["events"][-1]["seq"], "type": "typing", "who": "bot"})
            self.record("after=%d -> %d events" % (after, len(res["events"])))
            return self.send(200, res)
        m = re.match(r"^/v1/items/([^/]+)$", u.path)
        if m:
            it = s.items.get(m.group(1))
            self.record(m.group(1)[:8])
            if not it:
                return self.error(404, "not_found", "no such item")
            return self.send(200, s.status(it))
        if u.path == "/_test/state":
            with s.lock:
                return self.send(200, {"items": [dict(s.status(i), size_bytes=i["size_bytes"], parent_id=i.get("parent_id"),
                                                       to_bot=i.get("to_bot"),
                                                       offset_ms=i.get("offset_ms"), group_id=i.get("group_id"),
                                                       part=i.get("part"), parts=i.get("parts"), lens=i.get("lens"),
                                                       duration_ms=i.get("duration_ms"), mime=i.get("mime"),
                                                       created_at=i.get("created_at"))
                                                  for i in s.items.values()],
                                       "messages": list(s.messages.values()), "events": s.seq,
                                       "crops": s.crops, "speech_polls": s.speech_polls,
                                       "faults": s.faults, "log": s.log[-120:]})
        self.error(404, "not_found", u.path)

    def speech(self, mid, q):
        s = self.store
        try:
            wait = max(0, min(25, int(q.get("wait", ["0"])[0])))
        except ValueError:
            return self.error(400, "bad_request", "wait")
        if not s.faults["features"]:
            return self.error(404, "not_found", "no such route on an older bridge")
        if s.faults["speech_unavailable"] or not s.speech_file:
            self.record("503 speech %s" % mid[:8])
            return self.error(503, "speech_unavailable", "no speech service")
        with s.lock:
            known = mid in s.bot_ids
            polls = s.speech_polls.get(mid, 0)
            s.speech_polls[mid] = polls + 1
        if not known:
            self.record("404 speech %s" % mid[:8])
            return self.error(404, "not_found", "no such bot message")
        if polls < s.faults["speech_working"]:
            time.sleep(min(wait, 1))
            self.record("202 speech %s (wait=%d)" % (mid[:8], wait))
            return self.send(202, {"state": "working"})
        with open(s.speech_file, "rb") as f:
            data = f.read()
        self.record("200 speech %s %d bytes" % (mid[:8], len(data)))
        self.send_response(200)
        self.send_header("Content-Type", "audio/mp4")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def crop(self, item_id):
        s = self.store
        c = self.json_body()
        it = s.items.get(item_id)
        self.record("crop %s body %s" % (item_id[:8], json.dumps(c)))
        if not it:
            return self.error(404, "not_found", "no such item")
        if not it["stored"]:
            return self.error(409, "incomplete", "not stored yet")
        if it["kind"] not in ("photo", "video"):
            return self.error(422, "bad_crop", "photos and clips only")
        ratios = {"1:1": 1.0, "9:16": 9 / 16, "16:9": 16 / 9}
        if not isinstance(c, dict) or c.get("ratio") not in list(ratios) + ["original"]:
            return self.error(422, "bad_crop", "ratio")
        if c["ratio"] != "original":
            try:
                x, y, w, h = (float(c[k]) for k in ("x", "y", "w", "h"))
            except (KeyError, TypeError, ValueError):
                return self.error(422, "bad_crop", "x y w h")
            if min(x, y) < -0.01 or w <= 0 or h <= 0 or x + w > 1.01 or y + h > 1.01:
                return self.error(422, "bad_crop", "outside the picture")
            # The upright shape is not known here (no decoder in the fake): the frame's own shape is
            # checked against the 3:4 photos and clips of 0.4.0 and the 9:16 clips of 0.3.
            ok = any(abs((w * pw) / (h * ph) / ratios[c["ratio"]] - 1) <= 0.01 for pw, ph in ((3, 4), (9, 16), (4, 3), (16, 9)))
            if not ok:
                return self.error(422, "bad_crop", "frame does not match the ratio")
        with s.lock:
            s.crops[item_id] = c
        self.record("200 crop %s %s" % (item_id[:8], json.dumps(c)))
        return self.send(200, {"accepted": True})

    def do_POST(self):
        if not self.gate():
            return
        u = urlparse(self.path)
        s = self.store
        if u.path == "/_test/reply":
            b = self.json_body() or {}
            if b.get("role") == "me":
                mine = {"id": str(uuid.uuid4()), "role": "me", "bot_id": b.get("bot_id") or "agent",
                        "text": b.get("text") or "", "created_at": now(), "reply_to": None}
                if b.get("attachments"):
                    mine["attachments"] = b["attachments"]
                s.emit("message", mine)
            else:
                s.bot_reply(b.get("bot_id") or "agent", b.get("reply_to"), b.get("text") or "Test reply.", delay=0,
                            style=b.get("style") or "text")
            return self.send(200, {"ok": True})
        if u.path == "/_test/faults":
            f = self.json_body() or {}
            with s.lock:
                for k in s.faults:
                    if k in f:
                        s.faults[k] = f[k]
            return self.send(200, s.faults)
        if u.path == "/v1/items":
            b = self.json_body()
            if not isinstance(b, dict):
                return self.error(400, "bad_request", "json")
            iid = b.get("id") or ""
            if not UUID_RE.match(iid):
                return self.error(400, "bad_id", "lowercase uuid v4 expected")
            for k in ("kind", "bot_id", "created_at", "mime", "size_bytes", "sha256"):
                if b.get(k) is None:
                    return self.error(400, "bad_request", "missing " + k)
            for k in ("duration_ms", "parent_id", "offset_ms", "group_id", "part", "parts", "lens"):
                if k not in b:
                    return self.error(400, "bad_request", "field must be present (null allowed): " + k)
            if b["kind"] not in KINDS:
                return self.error(400, "bad_kind", b["kind"])
            if "to_bot" in b and not isinstance(b["to_bot"], bool):
                return self.error(400, "bad_request", "to_bot must be true or false")
            with s.lock:
                old = s.items.get(iid)
                if old:
                    if old["sha256"] != b["sha256"]:
                        self.record("409 id_conflict")
                        return self.error(409, "id_conflict", "same id, different sha256")
                    self.record("200 existing %s" % iid[:8])
                    return self.send(200, s.status(old))
                it = dict(b)
                it.update({"state": "receiving", "stored": False, "received": 0, "updated_at": now()})
                s.items[iid] = it
                open(s.path(iid), "wb").close()
            self.record("201 %s %s %d%s" % (b["kind"], iid[:8], b["size_bytes"], " to_bot=false" if b.get("to_bot") is False else ""))
            return self.send(201, s.status(it))
        m = re.match(r"^/v1/items/([^/]+)/complete$", u.path)
        if m:
            self.body()
            it = s.items.get(m.group(1))
            if not it:
                return self.error(404, "not_found", "no such item")
            if it["stored"]:
                self.record("200 again %s" % it["id"][:8])
                return self.send(200, s.status(it))
            if it["received"] < it["size_bytes"]:
                self.record("409 incomplete %d" % it["received"])
                return self.error(409, "incomplete", "short", received_bytes=it["received"])
            h = hashlib.sha256()
            with open(s.path(it["id"]), "rb") as f:
                for blk in iter(lambda: f.read(1 << 20), b""):
                    h.update(blk)
            if h.hexdigest() != it["sha256"].lower():
                with s.lock:
                    open(s.path(it["id"]), "wb").close()
                    it["received"] = 0
                self.record("422 hash_mismatch")
                return self.error(422, "hash_mismatch", "cleared, send again from 0")
            ext = {"recording": ".aac", "voice": ".aac", "photo": ".jpg", "keyframe": ".jpg", "video": ".mp4"}.get(it["kind"], "")
            final = os.path.join(s.dir, it["kind"] + "-" + it["id"] + ext)
            os.replace(s.path(it["id"]), final)
            open(s.path(it["id"]), "wb").close()
            it["file"] = final
            it["stored"] = True
            it["stored_at"] = time.time()
            s.set_state(it, "stored")
            self.record("200 stored %s %s" % (it["kind"], it["id"][:8]))
            self.send(200, s.status(it))
            s.progress(it)
            return
        if u.path == "/v1/messages":
            b = self.json_body()
            if not isinstance(b, dict) or not b.get("id") or not b.get("bot_id") or "text" not in b or "item_id" not in b:
                return self.error(400, "bad_request", "id, bot_id, created_at, text, item_id")
            with s.lock:
                again = b["id"] in s.messages
                if again:
                    # The same id again: the first answer, the first attachments.
                    self.record("202 again %s" % b["id"][:8])
                    return self.send(202, {"id": b["id"], "accepted": True})
                if "attachments" in b and not (s.faults["features"] and s.faults["attach"]):
                    b = dict(b)
                    b.pop("attachments")
                problem = s.attachment_problem(b)
                if problem is None and not b.get("text") and not b.get("item_id") and not b.get("attachments"):
                    problem = 400, "invalid_message", "text, item_id or attachments", {}
                if problem is None:
                    s.messages[b["id"]] = b
            if problem is not None:
                code, err, msg, extra = problem
                self.record("%d %s %s attachments=%s %s" % (code, err, b["id"][:8], [x[:8] for x in b.get("attachments") or []], extra))
                headers = {"Retry-After": str(extra.pop("retry_after"))} if "retry_after" in extra else None
                return self.error(code, err, msg, headers, **extra)
            self.record("202 %s text=%r item=%s attachments=%d" % (b["id"][:8], b.get("text"), (b.get("item_id") or "")[:8],
                                                                    len(b.get("attachments") or [])))
            self.send(202, {"id": b["id"], "accepted": True})
            extra = {"attachments": b["attachments"]} if b.get("attachments") else {}
            if b.get("text") or (not b.get("item_id") and b.get("attachments")):
                # Typed and picture-only messages get no "me" event (protocol section 5): the app has its own.
                said = ("Got it: " + b["text"]) if b.get("text") else "Got the pictures."
                s.bot_reply(b["bot_id"], b["id"], said + s.seen(b))
            else:
                voice = s.items.get(b.get("item_id") or "")
                if voice and voice.get("transcript"):
                    mine = {"id": b["id"], "role": "me", "bot_id": b["bot_id"], "text": voice["transcript"],
                            "created_at": b.get("created_at"), "reply_to": None}
                    mine.update(extra)
                    s.emit("message", mine)
                    s.bot_reply(b["bot_id"], b["id"], "Got your voice message: " + voice["transcript"] + s.seen(b), style="voice")
            return
        self.error(404, "not_found", u.path)

    def do_PUT(self):
        if not self.gate():
            return
        u = urlparse(self.path)
        s = self.store
        m = re.match(r"^/v1/items/([^/]+)/crop$", u.path)
        if m:
            if not s.faults["features"]:
                self.body()
                return self.error(404, "not_found", "no such route on an older bridge")
            return self.crop(m.group(1))
        m = re.match(r"^/v1/items/([^/]+)/content$", u.path)
        if not m:
            return self.error(404, "not_found", u.path)
        it = s.items.get(m.group(1))
        n = int(self.headers.get("Content-Length") or 0)
        cr = re.match(r"^bytes (\d+)-(\d+)/(\d+)$", self.headers.get("Content-Range") or "")
        if not it:
            self.rfile.read(n)
            return self.error(404, "not_found", "register first")
        if not cr:
            self.rfile.read(n)
            return self.error(400, "bad_range", "Content-Range: bytes first-last/total")
        first, last, total = int(cr.group(1)), int(cr.group(2)), int(cr.group(3))
        if total != it["size_bytes"] or last - first + 1 != n or n > s.max_chunk:
            self.rfile.read(n)
            return self.error(400, "bad_range", "range/length/total do not match")
        if it["stored"]:
            self.rfile.read(n)
            return self.send(200, {"received_bytes": it["received"]})
        if first != it["received"]:
            self.rfile.read(n)
            self.record("409 offset_mismatch first=%d have=%d" % (first, it["received"]))
            return self.error(409, "offset_mismatch", "expected %d" % it["received"], received_bytes=it["received"])
        data = b""
        while len(data) < n:
            blk = self.rfile.read(min(1 << 16, n - len(data)))
            if not blk:
                break
            data += blk
            if s.faults["delay_put_s"]:
                time.sleep(s.faults["delay_put_s"] * len(blk) / max(n, 1))
        if len(data) < n:
            self.record("short body %d/%d: not counted" % (len(data), n))
            self.close_connection = True
            return
        with s.lock:
            if s.faults["drop_puts"] > 0:
                s.faults["drop_puts"] -= 1
                self.record("dropped put at %d: not counted" % first)
                self.close_connection = True
                try:
                    self.connection.shutdown(2)
                except OSError:
                    pass
                return
            with open(s.path(it["id"]), "ab") as f:
                f.write(data)
                f.flush()
                os.fsync(f.fileno())
            it["received"] += n
            got = it["received"]
        self.record("200 put %s %d-%d/%d" % (it["id"][:8], first, last, total))
        self.send(200, {"received_bytes": got})


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=4311)
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--token", default="test-token")
    ap.add_argument("--data", default="./fake-bridge-data")
    ap.add_argument("--max-chunk", type=int, default=4194304)
    ap.add_argument("--step-s", type=float, default=1.5, help="seconds between state changes")
    ap.add_argument("--speech-file", default=None, help="an AAC .m4a served as every reply's speech")
    ap.add_argument("--old", action="store_true", help="act as a bridge before 0.4.0: no features, clips up to 30 s")
    ap.add_argument("--v4", action="store_true", help="act as a 0.4 bridge: speech and crop, none of the 0.5.0 features")
    a = ap.parse_args()
    Handler.store = Store(os.path.abspath(a.data), a.max_chunk, a.step_s)
    Handler.store.speech_file = a.speech_file
    if a.old:
        Handler.store.faults.update({"features": False, "video_max_ms": 30000})
    if a.v4:
        Handler.store.faults.update({"store_only": False, "attach": False, "transcript": False})
    Handler.token = a.token
    srv = ThreadingHTTPServer((a.host, a.port), Handler)
    srv.daemon_threads = True
    print("fake r1-bridge on http://%s:%d (data %s)" % (a.host, a.port, Handler.store.dir), flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
