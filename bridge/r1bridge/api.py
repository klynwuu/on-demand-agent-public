"""HTTP API for the R1 app (docs/protocol.md sections 1-5) on R1_PORT. Standard library only. No /mcp here."""
from __future__ import annotations

import hashlib
import hmac
import json
import logging
import re
import shutil
import sqlite3
import sys
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Dict, Optional, Tuple

from . import PROTOCOL
from . import attach as attach_mod
from . import crop as crop_mod
from .transcript import recording_transcript
from .db import item_public
from .storage import ClientGone, DiskFull, StorageError
from .util import (BOT_ID_RE, KIND_RE, SHA256_RE, is_int, is_uuid4, iso_now, parse_rfc3339)

LOG = logging.getLogger("r1-bridge.api")

MAX_JSON_BYTES = 64 * 1024
MAX_TEXT_CHARS = 8000
MAX_MS = 24 * 3600 * 1000
LOCK_WAIT_S = 15
RANGE_RE = re.compile(r"^bytes (\d{1,19})-(\d{1,19})/(\d{1,19})$")
MIME_RE = re.compile(r"^[a-z]+/[a-z0-9.+-]{1,60}$")
AUDIO = frozenset({"audio/aac", "audio/aacp", "audio/x-aac", "audio/mp4", "audio/m4a", "audio/x-m4a", "audio/mpeg",
                   "audio/ogg", "audio/opus", "audio/wav", "audio/x-wav", "audio/webm", "audio/3gpp", "audio/amr"})
IMAGE = frozenset({"image/jpeg", "image/png"})
MIME_OK = {"recording": AUDIO, "voice": AUDIO, "video": frozenset({"video/mp4", "video/quicktime", "video/3gpp"}),
           "photo": IMAGE, "keyframe": IMAGE}
MIME_DEFAULT = {"recording": "audio/aac", "voice": "audio/aac", "video": "video/mp4", "photo": "image/jpeg",
                "keyframe": "image/jpeg"}

ROUTES = [
    ("GET", re.compile(r"^/healthz$"), "healthz"),
    ("GET", re.compile(r"^/v1/config$"), "config"),
    ("POST", re.compile(r"^/v1/items$"), "register"),
    ("PUT", re.compile(r"^/v1/items/([^/]+)/content$"), "upload"),
    ("POST", re.compile(r"^/v1/items/([^/]+)/complete$"), "complete"),
    ("PUT", re.compile(r"^/v1/items/([^/]+)/crop$"), "crop"),
    ("GET", re.compile(r"^/v1/items/([^/]+)/transcript$"), "transcript"),
    ("GET", re.compile(r"^/v1/items/([^/]+)$"), "item"),
    ("POST", re.compile(r"^/v1/messages$"), "message"),
    ("GET", re.compile(r"^/v1/messages/([^/]+)/speech$"), "speech"),
    ("GET", re.compile(r"^/v1/events$"), "events"),
]
QUIET = {"healthz", "events"}


class APIError(Exception):
    def __init__(self, status: int, code: str, message: str, close: bool = False, headers: Optional[Dict[str, str]] = None,
                 **extra: Any):
        super().__init__(code)
        self.status, self.code, self.message, self.close = status, code, message, close
        self.headers = headers or {}
        self.extra = extra


class APIServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True
    request_queue_size = 64

    def __init__(self, addr: Tuple[str, int], app: Any):
        self.app = app
        self.slots = threading.BoundedSemaphore(app.cfg.max_connections)
        self.long_polls = threading.BoundedSemaphore(app.cfg.max_long_polls)
        self.item_locks: Dict[str, threading.Lock] = {}
        self.item_locks_guard = threading.Lock()
        self.token_digest = hashlib.sha256(app.cfg.device_token.encode()).digest()
        super().__init__(addr, Handler)

    def process_request(self, request, client_address):  # bounded number of handler threads
        if not self.slots.acquire(blocking=False):
            body = b'{"error":{"code":"busy","message":"too many connections"}}'
            try:
                request.sendall(b"HTTP/1.1 503 Service Unavailable\r\nContent-Type: application/json\r\n"
                                b"Retry-After: 5\r\nConnection: close\r\nContent-Length: " + str(len(body)).encode()
                                + b"\r\n\r\n" + body)
            except OSError:
                pass
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, client_address)
        except Exception:
            self.slots.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self.slots.release()

    def handle_error(self, request, client_address):  # no tracebacks: they may carry request data
        LOG.warning("http handler error type=%s", getattr(sys.exc_info()[0], "__name__", "?"))

    def item_lock(self, item_id: str) -> threading.Lock:
        with self.item_locks_guard:
            lk = self.item_locks.get(item_id)
            if lk is None:
                lk = self.item_locks[item_id] = threading.Lock()
            return lk

    def authorized(self, header: Optional[str]) -> bool:
        if not header or not header.startswith("Bearer "):
            return False
        given = hashlib.sha256(header[7:].strip().encode("utf-8", "replace")).digest()
        return hmac.compare_digest(given, self.token_digest)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    timeout = 60  # socket read timeout; a stalled upload is cut and only complete chunks count
    server: APIServer

    # ----- plumbing -----
    def log_message(self, fmt: str, *args: Any) -> None:  # silence default stderr logging
        pass

    def send_response(self, code: int, message: Optional[str] = None) -> None:  # no Server header
        self.log_request(code)
        self.send_response_only(code, message)
        self.send_header("Date", self.date_time_string())

    def handle_expect_100(self) -> bool:
        path = urllib.parse.urlsplit(self.path).path
        if path != "/healthz" and not self.server.authorized(self.headers.get("Authorization")):
            self._send_error(APIError(401, "unauthorized", "missing or wrong device token", close=True))
            return False
        return super().handle_expect_100()

    def _send(self, status: int, obj: Any, headers: Optional[Dict[str, str]] = None, close: bool = False) -> None:
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        try:
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            for k, v in (headers or {}).items():
                self.send_header(k, v)
            if close:
                self.send_header("Connection", "close")
                self.close_connection = True
            self.end_headers()
            self.wfile.write(body)
            self.wfile.flush()
        except OSError:
            self.close_connection = True

    def _send_error(self, e: APIError) -> None:
        err = {"code": e.code, "message": e.message}
        err.update(e.extra)
        body: Dict[str, Any] = {"error": err}
        body.update(e.extra)  # extra fields also at top level, e.g. received_bytes
        self._send(e.status, body, e.headers, close=e.close)

    def _dispatch(self, method: str) -> None:
        started = time.monotonic()
        path = urllib.parse.urlsplit(self.path).path
        route, args = None, ()
        status_note = ""
        try:
            if path != "/healthz" and not self.server.authorized(self.headers.get("Authorization")):
                LOG.warning("auth failed method=%s route=%s", method, _route_name(path))
                raise APIError(401, "unauthorized", "missing or wrong device token",
                               close=method in ("POST", "PUT"))
            allowed = []
            for m, rx, name in ROUTES:
                mt = rx.fullmatch(path)
                if mt:
                    allowed.append(m)
                    if m == method:
                        route, args = name, mt.groups()
                        break
            if route is None:
                if allowed:
                    raise APIError(405, "method_not_allowed", "method not allowed", close=True,
                                   headers={"Allow": ", ".join(sorted(set(allowed)))})
                raise APIError(404, "not_found", "no such endpoint", close=method in ("POST", "PUT"))
            getattr(self, "h_" + route)(*args)
            status_note = "ok"
        except APIError as e:
            status_note = f"{e.status} {e.code}"
            self._send_error(e)
        except Exception as e:
            status_note = f"500 {type(e).__name__}"
            LOG.warning("handler error route=%s type=%s", route, type(e).__name__)
            self._send_error(APIError(500, "internal", "internal error", close=True))
        if route not in QUIET or status_note != "ok":
            LOG.info("%s %s -> %s (%.0f ms)", method, route or _route_name(path), status_note,
                     (time.monotonic() - started) * 1000)

    def do_GET(self) -> None:
        self._dispatch("GET")

    def do_POST(self) -> None:
        self._dispatch("POST")

    def do_PUT(self) -> None:
        self._dispatch("PUT")

    def do_DELETE(self) -> None:
        self._dispatch("DELETE")

    def do_PATCH(self) -> None:
        self._dispatch("PATCH")

    # ----- helpers -----
    @property
    def app(self) -> Any:
        return self.server.app

    def _content_length(self) -> Optional[int]:
        if "chunked" in (self.headers.get("Transfer-Encoding") or "").lower():
            raise APIError(411, "length_required", "chunked bodies are not accepted; send Content-Length", close=True)
        v = self.headers.get("Content-Length")
        if v is None:
            return None
        if not v.isdigit() or len(v) > 19:
            raise APIError(400, "bad_request", "bad Content-Length", close=True)
        return int(v)

    def _json_body(self, required: bool = True) -> Dict[str, Any]:
        n = self._content_length()
        if n is None or n == 0:
            if required:
                raise APIError(400, "invalid_json", "JSON body required")
            return {}
        if n > MAX_JSON_BYTES:
            raise APIError(413, "too_large", "JSON body too large", close=True)
        raw = self.rfile.read(n)
        if len(raw) != n:
            raise APIError(400, "invalid_json", "body truncated", close=True)
        try:
            obj = json.loads(raw.decode("utf-8"))
        except (UnicodeDecodeError, ValueError):
            raise APIError(400, "invalid_json", "body is not valid UTF-8 JSON") from None
        if not isinstance(obj, dict):
            if required:
                raise APIError(400, "invalid_json", "body must be a JSON object")
            return {}
        return obj

    def _item_id(self, raw: str) -> str:
        if not is_uuid4(raw):
            raise APIError(400, "invalid_id", "id must be a lowercase UUID v4", close=True)
        return raw

    # ----- endpoints -----
    def h_healthz(self) -> None:
        ok = self.app.healthy()
        self._send(200 if ok else 503, {"ok": ok})

    def h_config(self) -> None:
        cfg = self.app.cfg
        self._send(200, {
            "protocol": PROTOCOL, "server_time": iso_now(),
            "bots": [{"id": b.id, "name": b.name, "default": b.default, "ready": cfg.ready(b)} for b in cfg.bots],
            "limits": {"max_chunk_bytes": cfg.max_chunk_bytes, "video_max_ms": cfg.video_max_ms,
                       "max_item_bytes": cfg.max_item_bytes},
            "features": {"speech": self.app.speech.enabled, "crop": self.app.cropper.enabled,
                         "store_only": True, "attach": True, "transcript": True},
            "mode": cfg.mode,
        })

    def h_register(self) -> None:
        cfg, db = self.app.cfg, self.app.db
        b = self._json_body()
        iid = b.get("id")
        if not is_uuid4(iid):
            raise APIError(400, "invalid_id", "id must be a lowercase UUID v4")
        kind = b.get("kind")
        if not isinstance(kind, str) or not KIND_RE.fullmatch(kind):
            raise APIError(400, "invalid_kind", "kind is missing or malformed")
        bot_id = b.get("bot_id") or cfg.default_bot().id
        if not isinstance(bot_id, str) or not BOT_ID_RE.fullmatch(bot_id):
            raise APIError(400, "invalid_bot", "bot_id is malformed")
        created = b.get("created_at")
        if created is None:
            created = iso_now()
        elif parse_rfc3339(created) is None:
            raise APIError(400, "invalid_time", "created_at must be RFC 3339 with an offset")
        mime = b.get("mime")
        if mime is None:
            mime = MIME_DEFAULT.get(kind, "application/octet-stream")
        if not isinstance(mime, str) or not MIME_RE.fullmatch(mime.lower()):
            raise APIError(400, "invalid_mime", "mime is malformed")
        mime = mime.lower().replace("image/jpg", "image/jpeg")
        if kind in MIME_OK and mime not in MIME_OK[kind]:
            raise APIError(400, "invalid_mime", f"mime {mime} does not fit kind {kind}")
        size = b.get("size_bytes")
        if not is_int(size) or size < 1:
            raise APIError(400, "invalid_size", "size_bytes must be a positive integer")
        if size > cfg.max_item_bytes:
            raise APIError(413, "too_large", "item exceeds max_item_bytes", max_item_bytes=cfg.max_item_bytes)
        sha = b.get("sha256")
        sha = sha.lower() if isinstance(sha, str) else sha
        if not isinstance(sha, str) or not SHA256_RE.fullmatch(sha):
            raise APIError(400, "invalid_sha256", "sha256 must be 64 hex characters")
        dur = _opt_ms(b, "duration_ms")
        if kind == "video" and dur is not None and dur > cfg.video_max_ms + cfg.video_tolerance_ms:
            raise APIError(400, "limit_exceeded", "video part is longer than video_max_ms",
                           video_max_ms=cfg.video_max_ms)
        parent = b.get("parent_id")
        if parent is not None and (not is_uuid4(parent) or parent == iid):
            raise APIError(400, "invalid_parent", "parent_id must be another item's UUID v4 or null")
        offset = _opt_ms(b, "offset_ms")
        group = b.get("group_id")
        if group is not None and not is_uuid4(group):
            raise APIError(400, "invalid_group", "group_id must be a UUID v4 or null")
        part, parts = b.get("part"), b.get("parts")
        if part is not None or parts is not None:
            if not (is_int(part) and is_int(parts) and 1 <= part <= parts <= cfg.max_parts):
                raise APIError(400, "invalid_part", f"part/parts must satisfy 1 <= part <= parts <= {cfg.max_parts}")
        lens = b.get("lens") if b.get("lens") in ("out", "self") else None
        to_bot = b.get("to_bot")  # protocol 3.1: only a JSON false means "store only"; the first registration counts

        existing = db.item(iid)
        if existing:
            if existing["sha256"] != sha:
                raise APIError(409, "id_conflict", "this id was registered with a different sha256")
            self._send(200, item_public(existing))
            return
        free = self.app.storage.free_bytes()
        if free < size + cfg.min_free_bytes:
            LOG.warning("refusing item: low disk free=%d need=%d", free, size + cfg.min_free_bytes)
            raise APIError(507, "insufficient_storage", "the bridge computer is low on disk space; retry later",
                           headers={"Retry-After": "600"})
        now = time.time()
        stamp = iso_now()
        rel = self.app.storage.new_rel_path(kind, mime)
        try:
            with db.tx() as c:
                only = attach_mod.store_only_for(c, kind, parent, group, to_bot)
                c.execute(
                    "INSERT INTO items(id, kind, bot_id, created_at, received_at, mime, size_bytes, sha256, duration_ms,"
                    " parent_id, offset_ms, group_id, part, parts, lens, rel_path, received_bytes, stored, registered,"
                    " last_activity, state, updated_at, store_only, delivery_id)"
                    " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0,0,?,?,?,?,?,?)",
                    (iid, kind, bot_id, created, stamp, mime, size, sha, dur, parent, offset, group, part, parts, lens,
                     rel, now, now, "receiving", stamp, only or None, iid if only else None))
                if kind == "video":
                    attach_mod.follow_clip(c, iid, only)
                row = dict(c.execute("SELECT * FROM items WHERE id=?", (iid,)).fetchone())
                db.add_event(c, "item", {"item": item_public(row)})
        except sqlite3.IntegrityError:
            existing = db.item(iid)
            if existing and existing["sha256"] != sha:
                raise APIError(409, "id_conflict", "this id was registered with a different sha256") from None
            self._send(200, item_public(existing or {}))
            return
        LOG.info("item registered id=%s kind=%s bytes=%d bot=%s parent=%s group=%s part=%s/%s%s", iid, kind, size,
                 bot_id, parent or "-", group or "-", part or "-", parts or "-", " store-only" if only else "")
        self._send(201, item_public(row))

    def h_upload(self, raw_id: str) -> None:
        cfg, db, st = self.app.cfg, self.app.db, self.app.storage
        iid = self._item_id(raw_id)
        it = db.item(iid)
        if not it:
            raise APIError(404, "not_found", "item not registered", close=True)
        if it["stored"]:
            self._send(200, {"received_bytes": it["size_bytes"], "stored": True}, close=True)
            return
        n = self._content_length()
        if n is None:
            raise APIError(411, "length_required", "Content-Length is required", close=True)
        m = RANGE_RE.fullmatch((self.headers.get("Content-Range") or "").strip())
        if not m:
            raise APIError(400, "invalid_range", "Content-Range must be 'bytes first-last/total'", close=True)
        first, last, total = (int(x) for x in m.groups())
        if total != it["size_bytes"] or last < first or last >= total:
            raise APIError(400, "invalid_range", "Content-Range does not fit size_bytes", close=True,
                           received_bytes=it["received_bytes"])
        length = last - first + 1
        if length != n:
            raise APIError(400, "invalid_range", "Content-Length does not match Content-Range", close=True)
        if length > cfg.max_chunk_bytes:
            raise APIError(413, "chunk_too_large", "chunk exceeds max_chunk_bytes", close=True,
                           max_chunk_bytes=cfg.max_chunk_bytes)
        lock = self.server.item_lock(iid)
        if not lock.acquire(timeout=LOCK_WAIT_S):
            raise APIError(503, "busy", "another upload of this item is still running; retry", close=True,
                           headers={"Retry-After": "5"})
        try:
            it = db.item(iid)
            if it["stored"]:
                self._send(200, {"received_bytes": it["size_bytes"], "stored": True}, close=True)
                return
            if first != it["received_bytes"]:
                raise APIError(409, "offset_mismatch", "continue from received_bytes", close=True,
                               received_bytes=it["received_bytes"])
            if st.free_bytes() < length + cfg.min_free_bytes // 4:
                raise APIError(507, "insufficient_storage", "the bridge computer is low on disk space; retry later",
                               close=True, headers={"Retry-After": "600"})
            try:
                new = st.write_chunk(it["rel_path"], first, length, self.rfile)
            except ClientGone:
                LOG.info("upload cut id=%s at=%d (chunk dropped, resume from %d)", iid, first, first)
                self.close_connection = True
                return
            except DiskFull:
                raise APIError(507, "insufficient_storage", "disk full", close=True,
                               headers={"Retry-After": "600"}) from None
            except StorageError as e:
                LOG.error("upload write failed id=%s at=%d err=%s", iid, first, e)
                raise APIError(503, "storage_error", "could not write the chunk; retry later", close=True,
                               headers={"Retry-After": "30"}) from None
            with db.tx() as c:
                db.set_item(c, iid, received_bytes=new, last_activity=time.time(), emit=False)
        finally:
            lock.release()
        self._send(200, {"received_bytes": new})

    def h_complete(self, raw_id: str) -> None:
        db, st = self.app.db, self.app.storage
        iid = self._item_id(raw_id)
        self._json_body(required=False)
        it = db.item(iid)
        if not it:
            raise APIError(404, "not_found", "item not registered")
        lock = self.server.item_lock(iid)
        if not lock.acquire(timeout=LOCK_WAIT_S):
            raise APIError(503, "busy", "upload still running; retry", headers={"Retry-After": "5"})
        try:
            it = db.item(iid)
            if it["stored"]:
                self._send(200, item_public(it))
                return
            if it["received_bytes"] < it["size_bytes"] or st.size_on_disk(it["rel_path"]) < it["size_bytes"]:
                got = min(it["received_bytes"], st.size_on_disk(it["rel_path"]))
                if got != it["received_bytes"]:
                    with db.tx() as c:
                        db.set_item(c, iid, received_bytes=got, emit=False)
                raise APIError(409, "incomplete", "not all bytes received yet", received_bytes=got)
            try:
                digest = st.sha256_of(st.part_path(it["rel_path"]))
            except (OSError, StorageError):
                raise APIError(500, "internal", "could not read the upload") from None
            if digest != it["sha256"]:
                st.reset(it["rel_path"])
                with db.tx() as c:
                    db.set_item(c, iid, received_bytes=0, last_activity=time.time(), emit=False)
                LOG.warning("hash mismatch id=%s: content cleared, app must re-upload from 0", iid)
                raise APIError(422, "hash_mismatch", "sha256 does not match; upload again from 0", received_bytes=0)
            st.finalize(it["rel_path"])
            with db.tx() as c:
                after = db.set_item(c, iid, stored=1, state="stored", stored_at=time.time(), last_activity=time.time(),
                                    error=None)
        finally:
            lock.release()
        with self.server.item_locks_guard:
            self.server.item_locks.pop(iid, None)
        LOG.info("item stored id=%s kind=%s bytes=%d", iid, after["kind"], after["size_bytes"])
        self.app.pipeline.notify("asr_voice", "asr_bulk", "orch")
        self._send(200, item_public(after))

    def h_item(self, raw_id: str) -> None:
        iid = self._item_id(raw_id)
        it = self.app.db.item(iid)
        if not it:
            raise APIError(404, "not_found", "item not registered")
        self._send(200, item_public(it))

    def h_transcript(self, raw_id: str) -> None:
        """Protocol 3.6: a recording's transcript in timed sentences, for the R1's player. Never sent to the bot."""
        it = self.app.db.item(raw_id) if is_uuid4(raw_id) else None
        if not it or it["kind"] != "recording":
            raise APIError(404, "not_found", "no such recording")
        if it["state"] not in ("transcribed", "forwarded", "replied"):
            self._send(202, {"state": "transcribing"})
            return
        self._send(200, recording_transcript(it))

    def h_message(self) -> None:
        cfg, db = self.app.cfg, self.app.db
        b = self._json_body()
        mid = b.get("id")
        if not is_uuid4(mid):
            raise APIError(400, "invalid_id", "id must be a lowercase UUID v4")
        existing = db.one("SELECT id FROM messages WHERE id=?", (mid,))
        if existing:
            self._send(202, {"id": mid, "accepted": True})
            return
        bot_id = b.get("bot_id") or cfg.default_bot().id
        if not isinstance(bot_id, str) or not BOT_ID_RE.fullmatch(bot_id):
            raise APIError(400, "invalid_bot", "bot_id is malformed")
        text = b.get("text")
        if text is not None and not isinstance(text, str):
            raise APIError(400, "invalid_message", "text must be a string or null")
        text = (text or "").strip() or None
        if text and len(text) > MAX_TEXT_CHARS:
            raise APIError(413, "too_large", f"text is longer than {MAX_TEXT_CHARS} characters")
        item_id = b.get("item_id")
        if item_id is not None and not is_uuid4(item_id):
            raise APIError(400, "invalid_id", "item_id must be a UUID v4 or null")
        try:  # protocol 4: photos and clips to look at with this message
            atts = attach_mod.check(db, attach_mod.parse(b.get("attachments")), bot_id)
        except attach_mod.BadAttachment as e:
            raise APIError(422, "bad_attachment", str(e)) from None
        if not text and not item_id and not atts:
            raise APIError(400, "invalid_message", "text, item_id or attachments is required")
        created = b.get("created_at")
        if created is None:
            created = iso_now()
        elif parse_rfc3339(created) is None:
            raise APIError(400, "invalid_time", "created_at must be RFC 3339 with an offset")
        if atts:
            wait = attach_mod.not_ready(db, self.app.cfg, atts, time.time())
            if wait:
                raise APIError(409, "incomplete", "an attachment is not on the bridge yet; send the message again "
                               "later", headers={"Retry-After": str(wait[1])}, item_id=wait[0])
        status = "waiting_attach" if atts else "ready" if text else "waiting_voice"
        try:
            with db.tx() as c:
                c.execute("INSERT INTO messages(id, bot_id, created_at, received, text, item_id, status) "
                          "VALUES(?,?,?,?,?,?,?)", (mid, bot_id, created, time.time(), text, item_id, status))
                for n, it in enumerate(atts, 1):
                    c.execute("INSERT INTO message_attachments(message_id, n, item_id) VALUES(?,?,?)",
                              (mid, n, it["id"]))
        except sqlite3.IntegrityError:
            pass  # the same message twice at once: the first one counts
        LOG.info("message accepted id=%s bot=%s voice=%s attachments=%d", mid, bot_id, bool(item_id and not text),
                 len(atts))
        self.app.pipeline.notify("orch")
        self._send(202, {"id": mid, "accepted": True})

    def _wait_param(self) -> float:
        q = urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query)
        try:
            wait = float((q.get("wait") or ["0"])[0])
        except ValueError:
            raise APIError(400, "invalid_wait", "wait must be a number of seconds (0-25)") from None
        if wait != wait:  # NaN
            raise APIError(400, "invalid_wait", "wait must be a number of seconds (0-25)")
        return max(0.0, min(25.0, wait))

    def h_crop(self, raw_id: str) -> None:
        """Protocol 3.5: note a crop box; the cropped file is made later, from the original, into the library."""
        db = self.app.db
        iid = self._item_id(raw_id)
        b = self._json_body()
        it = db.item(iid)
        if not it:
            raise APIError(404, "not_found", "item not registered")
        if it["kind"] not in crop_mod.KINDS:
            raise APIError(422, "bad_crop", "only photos and clips can be cropped")
        if not it["stored"]:
            raise APIError(409, "incomplete", "the item is not stored yet; send the crop after complete",
                           received_bytes=it["received_bytes"])
        try:
            ratio, box = crop_mod.parse(b)
        except crop_mod.BadCrop as e:
            raise APIError(422, "bad_crop", str(e)) from None
        if box is not None:
            size = self.app.cropper.size_now(it)
            if size and not crop_mod.ratio_fits(ratio, box, *size):
                raise APIError(422, "bad_crop", f"w and h do not make {ratio} on this picture ({size[0]}x{size[1]} "
                                                "upright)")
        self.app.cropper.request(iid, ratio, box)
        self._send(200, {"accepted": True})

    def h_speech(self, raw_id: str) -> None:
        """Protocol 4.1: a bot reply as audio. The first request starts the synthesis; 202 until it is ready."""
        wait = self._wait_param()
        if not is_uuid4(raw_id):
            raise APIError(404, "not_found", "no such bot reply")
        took = wait > 0 and self.server.long_polls.acquire(blocking=False)
        try:
            kind, got = self.app.speech.get(raw_id, wait if took else 0.0)
        finally:
            if took:
                self.server.long_polls.release()
        if kind == "audio":
            fh, size = got
            with fh:
                self._send_file(fh, size, "audio/mp4")
            return
        if kind == "working":
            self._send(202, {"state": "working"})
        elif kind == "not_found":
            raise APIError(404, "not_found", "no such bot reply")
        elif kind == "nothing":
            raise APIError(422, "nothing_to_say", "nothing readable is left without links and symbols")
        else:
            raise APIError(503, "speech_unavailable", "spoken replies are off, or the speech server is not available")

    def _send_file(self, fh: Any, size: int, ctype: str) -> None:
        try:
            self.send_response(200)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(size))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.end_headers()
            shutil.copyfileobj(fh, self.wfile, 64 * 1024)
            self.wfile.flush()
        except OSError:
            self.close_connection = True

    def h_events(self) -> None:
        db = self.app.db
        q = urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query)
        after_raw = (q.get("after") or ["0"])[0]
        wait_raw = (q.get("wait") or ["0"])[0]
        if not after_raw.isdigit() or len(after_raw) > 18:
            raise APIError(400, "invalid_cursor", "after must be a non-negative integer")
        try:
            wait = float(wait_raw)
        except ValueError:
            raise APIError(400, "invalid_wait", "wait must be a number of seconds (0-25)") from None
        if wait != wait:  # NaN
            raise APIError(400, "invalid_wait", "wait must be a number of seconds (0-25)")
        wait = max(0.0, min(25.0, wait))
        after = int(after_raw)
        if after > db.last_seq():
            after = 0  # cursor from a wiped/older database: start again from the oldest kept event
        events = db.events_after(after)
        if not events and wait > 0 and self.server.long_polls.acquire(blocking=False):
            try:
                db.wait_events(after, wait)
            finally:
                self.server.long_polls.release()
            events = db.events_after(after)
        cursor = events[-1]["seq"] if events else after
        self._send(200, {"cursor": cursor, "events": events})


def _opt_ms(b: Dict[str, Any], key: str) -> Optional[int]:
    v = b.get(key)
    if v is None:
        return None
    if not is_int(v) or not 0 <= v <= MAX_MS:
        raise APIError(400, "invalid_" + key, f"{key} must be a non-negative integer (ms) or null")
    return v


def _route_name(path: str) -> str:
    """Log-safe route label (never echoes arbitrary client paths)."""
    for _, rx, name in ROUTES:
        if rx.fullmatch(path):
            return name
    return "unknown"
