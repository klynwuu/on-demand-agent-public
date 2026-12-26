"""Local fakes for tests: ASR, speech server and agent webhook, plus clients for the R1 API and the MCP endpoint.

Nothing here talks to the internet. All servers listen on 127.0.0.1 with an
ephemeral port.
"""
from __future__ import annotations

import hashlib
import http.client
import io
import json
import math
import os
import re
import socket
import sys
import tempfile
import threading
import time
import urllib.parse
import uuid
import wave
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from r1bridge.app import App  # noqa: E402

import logging  # noqa: E402

if not os.environ.get("R1_TEST_LOG"):
    logging.getLogger().addHandler(logging.NullHandler())
else:
    from r1bridge.util import setup_logging  # noqa: E402
    setup_logging()
from r1bridge.config import Bot, Config  # noqa: E402

TOKEN = "test-device-token-" + "k3Jx9QpL2mVb7Rt4Wz8Nc5Yh"
MCP_TOKEN = "test-mcp-token-" + "Hq7Zr2Lw9Xc4Vb8Nm3Kp6Jd"
JPEG = bytes.fromhex(
    "ffd8ffe000104a46494600010200000100010000fffe000f4c61766336332e312e31303200ffdb0043000810101310131616161616161a"
    "181a1b1b1b1a1a1a1a1b1b1b1d1d1d2222221d1d1d1b1b1d1d2020222225262523232223262628282830302e2e38383a454553ffc4004c"
    "0001010000000000000000000000000000000601010100000000000000000000000000000607100100000000000000000000000000000000"
    "110100000000000000000000000000000000ffc00011080010001003012200021100031100ffda000c03010002110311003f00ad011d3a7f"
    "ffd9")


def uid() -> str:
    return str(uuid.uuid4())


def sha(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def fake_aac(n: int, seed: int = 1) -> bytes:
    """Bytes that look like ADTS audio (sync word), never like an image."""
    import random
    r = random.Random(seed)
    body = bytes(r.getrandbits(8) for _ in range(max(0, n - 7)))
    return (b"\xff\xf1\x50\x80\x02\x1f\xfc" + body)[:n]


def fake_mp4(n: int, seed: int = 2) -> bytes:
    import random
    r = random.Random(seed)
    head = b"\x00\x00\x00\x18ftypmp42\x00\x00\x00\x00mp42isom"
    return (head + bytes(r.getrandbits(8) for _ in range(max(0, n - len(head)))))[:n]


class _Server:
    def __init__(self, handler_cls):
        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), handler_cls)
        self.httpd.daemon_threads = True
        self.httpd.owner = self  # type: ignore[attr-defined]
        self.port = self.httpd.server_address[1]
        self.thread = threading.Thread(target=self.httpd.serve_forever, kwargs={"poll_interval": 0.1}, daemon=True)
        self.thread.start()

    def close(self) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()


def _parse_multipart(ctype: str, body: bytes) -> Dict[str, Any]:
    boundary = ctype.split("boundary=", 1)[1].strip().encode()
    out: Dict[str, Any] = {}
    for part in body.split(b"--" + boundary):
        if not part.strip() or part.strip() == b"--":
            continue
        head, _, data = part.lstrip(b"\r\n").partition(b"\r\n\r\n")
        data = data[:-2] if data.endswith(b"\r\n") else data
        name = head.split(b'name="', 1)[1].split(b'"', 1)[0].decode()
        out[name] = data if b"filename=" in head else data.decode()
    return out


# ---------------------------------------------------------------- ASR
SCRIPT_TEXT = "Hello everyone. Today we discuss the budget. The second topic is hiring. Finally the schedule."


def script_words(text: str = SCRIPT_TEXT, step_ms: int = 500) -> List[Dict[str, Any]]:
    words, t = [], 0
    for tok in text.split():
        tok = tok.strip(".,!?")
        if not tok:
            continue
        words.append({"word": tok, "start": t / 1000, "end": (t + step_ms) / 1000})
        t += step_ms
    return words


class FakeASR(_Server):
    def __init__(self):
        self.calls: List[Dict[str, Any]] = []
        self.plan: List[Tuple] = []  # ("status", code, retry_after) | ("ok", data) | ("hang", secs)
        self.default: Dict[str, Any] = {"text": SCRIPT_TEXT, "words": script_words(), "segments": []}
        self.lock = threading.Lock()
        owner = self

        class H(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def do_GET(self):
                body = json.dumps({"status": "healthy", "queue_depth": 0, "queue_capacity": 8,
                                   "capabilities": ["verbose_json"]}).encode()
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_POST(self):
                n = int(self.headers.get("Content-Length") or 0)
                raw = self.rfile.read(n)
                form = _parse_multipart(self.headers.get("Content-Type", ""), raw)
                with owner.lock:
                    owner.calls.append({"fields": {k: v for k, v in form.items() if k != "file"},
                                        "sha": sha(form.get("file", b"")), "size": len(form.get("file", b""))})
                    step = owner.plan.pop(0) if owner.plan else ("ok", owner.default)
                if step[0] == "hang":
                    time.sleep(step[1])
                    step = ("ok", owner.default)
                if step[0] == "status":
                    body = json.dumps({"detail": {"code": "fake", "message": "fake"}}).encode()
                    self.send_response(step[1])
                    if len(step) > 2 and step[2]:
                        self.send_header("Retry-After", str(step[2]))
                else:
                    data = dict(step[1])
                    if form.get("response_format") == "json":
                        data = {"text": data["text"]}
                    body = json.dumps(data, ensure_ascii=False).encode()
                    self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        super().__init__(H)

    @property
    def url(self) -> str:
        return f"http://127.0.0.1:{self.port}"


# ---------------------------------------------------------------- webhook
class FakeWebhook(_Server):
    KEY = "routine-secret-for-tests-123"

    def __init__(self):
        self.received: List[Dict[str, Any]] = []
        self.auth: List[str] = []
        self.plan: List[int] = []  # statuses to return before succeeding
        self.on_receive = None  # optional callback(payload), run in a thread: a fake bot answering over MCP
        self.lock = threading.Lock()
        owner = self

        class H(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def do_POST(self):
                n = int(self.headers.get("Content-Length") or 0)
                raw = self.rfile.read(n)
                with owner.lock:
                    owner.auth.append(self.headers.get("Authorization") or "")
                    status = owner.plan.pop(0) if owner.plan else 200
                    if self.headers.get("Authorization") != f"Bearer {owner.KEY}":
                        status = 401
                    if status == 200:
                        owner.received.append(json.loads(raw))
                        if owner.on_receive:
                            threading.Thread(target=owner.on_receive, args=(json.loads(raw),), daemon=True).start()
                if status in (301, 302, 307):
                    self.send_response(status)
                    self.send_header("Location", "http://127.0.0.1:9/elsewhere")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                self.send_response(status)
                self.send_header("Content-Length", "2")
                self.end_headers()
                self.wfile.write(b"{}")

        super().__init__(H)

    @property
    def url(self) -> str:
        return f"http://127.0.0.1:{self.port}/hook"


# ---------------------------------------------------------------- speech server
def make_wav(seconds: float = 0.6, rate: int = 48000, width: int = 3) -> bytes:
    """A short tone, as a speech server may send it (here 48 kHz mono 24-bit)."""
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(width)
        w.setframerate(rate)
        frames = bytearray()
        for i in range(int(seconds * rate)):
            v = int(0.3 * (2 ** (8 * width - 1) - 1) * math.sin(2 * math.pi * 440 * i / rate))
            frames += v.to_bytes(width, "little", signed=True)
        w.writeframes(bytes(frames))
    return buf.getvalue()


class FakeTTS(_Server):
    """An OpenAI-style speech server: POST /v1/audio/speech answers a WAV, GET /health answers healthy.
    `down` makes every request a 503; while `release` is clear a request waits (up to 30 s) before it answers."""
    WAV = make_wav()

    def __init__(self):
        self.lock = threading.Lock()
        self.texts: List[str] = []          # the text of every accepted request, in order
        self.requests: List[Tuple[str, str]] = []
        self.bodies: List[Dict[str, Any]] = []
        self.down = False
        self.release = threading.Event()
        self.release.set()
        owner = self

        class H(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *a):
                pass

            def _send(self, status, body, ctype="application/json", headers=None):
                data = body if isinstance(body, bytes) else json.dumps(body).encode()
                self.send_response(status)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Length", str(len(data)))
                for k, v in (headers or {}).items():
                    self.send_header(k, v)
                self.end_headers()
                self.wfile.write(data)

            def _body(self):
                n = int(self.headers.get("Content-Length") or 0)
                return json.loads(self.rfile.read(n) or b"{}")

            def do_GET(self):
                u = urllib.parse.urlsplit(self.path)
                with owner.lock:
                    owner.requests.append(("GET", u.path))
                if owner.down:
                    return self._send(503, {"error": {"code": "engine_unavailable"}})
                if u.path == "/health":
                    return self._send(200, {"status": "healthy"})
                return self._send(404, {"error": {"code": "not_found"}})

            def do_POST(self):
                u = urllib.parse.urlsplit(self.path)
                body = self._body()
                with owner.lock:
                    owner.requests.append(("POST", u.path))
                    owner.bodies.append(body)
                if owner.down:
                    return self._send(503, {"error": {"code": "engine_unavailable"}})
                if u.path == "/v1/audio/speech":
                    if not body.get("input") or body.get("response_format") != "wav":
                        return self._send(400, {"error": {"code": "bad_request"}})
                    owner.release.wait(30)
                    with owner.lock:
                        owner.texts.append(body["input"])
                    return self._send(200, owner.WAV, "audio/wav")
                return self._send(404, {"error": {"code": "not_found"}})

        super().__init__(H)

    @property
    def url(self) -> str:
        return f"http://127.0.0.1:{self.port}"


# ---------------------------------------------------------------- harness
def make_config(data_dir: Path, *, mode: str = "live", asr: Optional[FakeASR] = None,
                hook: Optional[FakeWebhook] = None,
                bots: Optional[List[Bot]] = None, **over: Any) -> Config:
    if bots is None:
        bots = [Bot(id="agent", name="Agent", default=True, url_env="R1_BOT_AGENT_WEBHOOK_URL",
                    key_env="R1_BOT_AGENT_WEBHOOK_KEY", webhook_url=hook.url if hook else "",
                    webhook_key=FakeWebhook.KEY if hook else "")]
    cfg = Config(mode=mode, data_dir=data_dir, device_token=TOKEN, mcp_token=MCP_TOKEN, listen_host="127.0.0.1",
                 asr_url=asr.url if asr else "http://127.0.0.1:9", bots=bots,
                 allow_loopback_http=True, photo_grace_s=0, keyframe_grace_s=0, attach_wait_max_s=5,
                 video_group_timeout_s=60, min_free_bytes=0, mock_reply_delay_s=0.2, mcp_ip_check=False,
                 asr_timeout_s=30, timezone_name="Asia/Shanghai")
    for k, v in over.items():
        setattr(cfg, k, v)
    return cfg


class Client:
    def __init__(self, port: int, token: str = TOKEN):
        self.port, self.token = port, token

    def req(self, method: str, path: str, body: Any = None, headers: Optional[Dict[str, str]] = None,
            raw: Optional[bytes] = None) -> Tuple[int, Any, Dict[str, str]]:
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=60)
        h = {"Authorization": f"Bearer {self.token}"} if self.token else {}
        h.update(headers or {})
        data = raw
        if body is not None:
            data = json.dumps(body).encode()
            h["Content-Type"] = "application/json"
        c.request(method, path, body=data, headers=h)
        r = c.getresponse()
        out = r.read()
        hdrs = {k.lower(): v for k, v in r.getheaders()}
        c.close()
        try:
            return r.status, json.loads(out) if out else None, hdrs
        except ValueError:
            return r.status, out, hdrs

    def register(self, data: bytes, kind: str, **kw: Any) -> Tuple[str, int, Any]:
        iid = kw.pop("id", None) or uid()
        mime = kw.pop("mime", {"recording": "audio/aac", "voice": "audio/aac", "video": "video/mp4"}.get(kind, "image/jpeg"))
        body = {"id": iid, "kind": kind, "bot_id": kw.pop("bot_id", "agent"),
                "created_at": "2026-12-16T14:32:05.120+08:00", "mime": mime, "size_bytes": len(data),
                "sha256": sha(data), "duration_ms": None, "parent_id": None, "offset_ms": None,
                "group_id": None, "part": None, "parts": None, "lens": None}
        body.update(kw)
        st, js, _ = self.req("POST", "/v1/items", body)
        return iid, st, js

    def put(self, iid: str, data: bytes, first: int, total: int) -> Tuple[int, Any]:
        last = first + len(data) - 1
        st, js, _ = self.req("PUT", f"/v1/items/{iid}/content", raw=data,
                             headers={"Content-Range": f"bytes {first}-{last}/{total}",
                                      "Content-Type": "application/octet-stream"})
        return st, js

    def upload(self, iid: str, data: bytes, chunk: int = 64 * 1024) -> Any:
        off = 0
        while off < len(data):
            st, js = self.put(iid, data[off:off + chunk], off, len(data))
            assert st == 200, (st, js)
            off = js["received_bytes"]
        st, js, _ = self.req("POST", f"/v1/items/{iid}/complete")
        assert st == 200 and js["stored"], (st, js)
        return js

    def send_item(self, data: bytes, kind: str, **kw: Any) -> str:
        iid, st, js = self.register(data, kind, **kw)
        assert st in (200, 201), (st, js)
        self.upload(iid, data)
        return iid

    def events(self, after: int = 0, wait: float = 0) -> Any:
        st, js, _ = self.req("GET", f"/v1/events?after={after}&wait={wait}")
        assert st == 200, (st, js)
        return js

    def cut_upload(self, iid: str, first: int, total: int, declared: int, send: bytes) -> None:
        """Send headers for a `declared`-byte chunk, then only `send` bytes, then drop the connection."""
        s = socket.create_connection(("127.0.0.1", self.port), timeout=10)
        last = first + declared - 1
        head = (f"PUT /v1/items/{iid}/content HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer {self.token}\r\n"
                f"Content-Range: bytes {first}-{last}/{total}\r\nContent-Length: {declared}\r\n\r\n").encode()
        s.sendall(head + send)
        time.sleep(0.2)
        s.close()


class MCPClient:
    """Speaks to POST /mcp the way an MCP client does (JSON-RPC over Streamable HTTP, JSON responses)."""

    def __init__(self, port: int, token: Optional[str] = MCP_TOKEN, version: Optional[str] = "2025-06-18"):
        self.port, self.token, self.version = port, token, version
        self._id = 0

    def post(self, body: Any, headers: Optional[Dict[str, str]] = None, path: str = "/mcp",
             method: str = "POST", raw: Optional[bytes] = None) -> Tuple[int, Any, Dict[str, str]]:
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=30)
        h = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream"}
        if self.token:
            h["Authorization"] = f"Bearer {self.token}"
        if self.version:
            h["MCP-Protocol-Version"] = self.version
        h.update(headers or {})
        h = {k: v for k, v in h.items() if v is not None}
        data = raw if raw is not None else (json.dumps(body).encode() if body is not None else None)
        c.request(method, path, body=data, headers=h)
        r = c.getresponse()
        out = r.read()
        hdrs = {k.lower(): v for k, v in r.getheaders()}
        c.close()
        try:
            return r.status, (json.loads(out) if out else None), hdrs
        except ValueError:
            return r.status, out, hdrs

    def rpc(self, method: str, params: Optional[Dict[str, Any]] = None, **kw: Any) -> Tuple[int, Any, Dict[str, str]]:
        self._id += 1
        msg: Dict[str, Any] = {"jsonrpc": "2.0", "id": self._id, "method": method}
        if params is not None:
            msg["params"] = params
        return self.post(msg, **kw)

    def call(self, tool: str, **args: Any) -> Dict[str, Any]:
        st, js, _ = self.rpc("tools/call", {"name": tool, "arguments": args})
        assert st == 200 and "result" in js, (st, js)
        return js["result"]

    def call_json(self, tool: str, **args: Any) -> Any:
        res = self.call(tool, **args)
        assert not res["isError"], res
        return json.loads(res["content"][0]["text"])


class Harness:
    """An App on a temp dir with fakes. `restart()` simulates a process restart on the same data."""

    def __init__(self, mode: str = "live", workers: bool = False, with_hook: bool = True, ip_fetch=None,
                 app_kw: Optional[Dict[str, Any]] = None, **over: Any):
        self.tmp = tempfile.TemporaryDirectory(prefix="r1b-test-")
        self.dir = Path(self.tmp.name)
        self.asr = FakeASR()
        self.hook = FakeWebhook() if with_hook else None
        self.mode, self.workers, self.over, self.ip_fetch = mode, workers, over, ip_fetch
        self.app_kw = app_kw or {}
        self.app: Optional[App] = None
        self.client: Optional[Client] = None
        self.mcp: Optional[MCPClient] = None
        self.boot()

    def config(self) -> Config:
        return make_config(self.dir, mode=self.mode, asr=self.asr, hook=self.hook, **self.over)

    def boot(self, cfg: Optional[Config] = None) -> None:
        self.app = App(cfg or self.config(), ip_fetch=self.ip_fetch, **self.app_kw)
        port = self.app.start(port=0, workers=self.workers, mcp_port=0)
        self.client = Client(port)
        self.mcp = MCPClient(self.app.mcp.server_address[1]) if self.app.mcp else None

    def restart(self, cfg: Optional[Config] = None) -> None:
        self.app.stop()
        self.boot(cfg)

    def step(self) -> bool:
        p = self.app.pipeline
        did = False
        for fn in (lambda: p.asr_step("voice"), lambda: p.asr_step("bulk"), p.orchestrate_step, p.delivery_step,
                   p.mock_step):
            did = fn() or did
        return did

    def drive(self, cond, timeout: float = 10.0, what: str = "condition") -> None:
        end = time.time() + timeout
        while time.time() < end:
            if cond():
                return
            if not self.step():
                time.sleep(0.02)
        raise AssertionError(f"timed out waiting for {what}")

    def item(self, iid: str) -> Dict[str, Any]:
        return self.app.db.item(iid)

    def close(self) -> None:
        try:
            self.app.stop()
        except Exception:
            pass
        for s in (self.asr, self.hook):
            if s:
                s.close()
        self.tmp.cleanup()
