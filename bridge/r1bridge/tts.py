"""Client for a speech server on this computer (spoken replies, docs/protocol.md 4.1).

TTS_STYLE `openai`: any server with the OpenAI-style route
  POST {TTS_URL}/v1/audio/speech {"model", "input", "voice", "response_format": "wav"} -> audio bytes

Only the cleaned text of one bot reply is sent (egress.check_tts_url: the host must be this machine). The audio is
streamed to a file; the caller transcodes it. Nothing here logs the text.
"""
from __future__ import annotations

import http.client
import json
import socket
import urllib.parse
from pathlib import Path
from typing import Any, Dict, Optional, Tuple

from . import egress

OPENAI_MODEL = "tts-1"               # what OpenAI-compatible servers expect; change here if yours needs another
DEFAULT_VOICE = {"openai": "alloy"}
MAX_AUDIO_BYTES = 256 * 1024 * 1024  # 600 characters are about 2.5 minutes: 22 MB as 48 kHz 24-bit WAV
PIECE = 256 * 1024


class TTSError(Exception):
    """kind: "unavailable" (server down, refused, timed out, failed) or "empty" (nothing it could read)."""

    def __init__(self, kind: str, detail: str = ""):
        super().__init__(kind)
        self.kind, self.detail = kind, detail

    def short(self) -> str:
        return self.kind + (f" {self.detail}" if self.detail else "")


def voice_of(style: str, voice: str) -> str:
    return voice or DEFAULT_VOICE.get(style, "")


# ---------------------------------------------------------------- HTTP
class _Conn:
    def __init__(self, base: str, timeout: float):
        err = egress.check_tts_url(base)
        if err:
            raise egress.RawMediaBlocked(f"speech server refused: {err}")
        self.u = urllib.parse.urlsplit(base)
        self.prefix = self.u.path.rstrip("/")
        self.timeout = timeout

    def request(self, method: str, path: str, body: Any = None, headers: Optional[Dict[str, str]] = None,
                timeout: Optional[float] = None, to_file: Optional[Path] = None) -> Tuple[int, Dict[str, str], bytes]:
        """One request. JSON bodies in and out; with to_file a 200 body is streamed to that file instead."""
        cls = http.client.HTTPSConnection if self.u.scheme == "https" else http.client.HTTPConnection
        conn = cls(self.u.hostname, self.u.port or (443 if self.u.scheme == "https" else 80),
                   timeout=timeout or self.timeout)
        h = {"Accept": "application/json"}
        data = None
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            h["Content-Type"] = "application/json"
        h.update(headers or {})
        try:
            conn.request(method, self.prefix + path, body=data, headers=h)
            resp = conn.getresponse()
            hdrs = {k.lower(): v for k, v in resp.getheaders()}
            if to_file is not None and resp.status == 200:
                n = 0
                with open(to_file, "wb") as f:
                    while True:
                        b = resp.read(PIECE)
                        if not b:
                            break
                        n += len(b)
                        if n > MAX_AUDIO_BYTES:
                            raise TTSError("unavailable", "audio too large")
                        f.write(b)
                return resp.status, hdrs, b""
            return resp.status, hdrs, resp.read(4 * 1024 * 1024)
        except (socket.timeout, TimeoutError):
            raise TTSError("unavailable", "timeout") from None
        except (OSError, http.client.HTTPException) as e:
            raise TTSError("unavailable", type(e).__name__) from None
        finally:
            conn.close()


def _json(raw: bytes) -> Dict[str, Any]:
    try:
        d = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, ValueError):
        return {}
    return d if isinstance(d, dict) else {}


def _error(raw: bytes) -> Dict[str, Any]:
    e = _json(raw).get("error")
    return e if isinstance(e, dict) else {}


# ---------------------------------------------------------------- openai
def synth_openai(base: str, voice: str, text: str, dest: Path, timeout: float) -> None:
    st, h, raw = _Conn(base, timeout).request(
        "POST", "/v1/audio/speech", {"model": OPENAI_MODEL, "input": text, "voice": voice or DEFAULT_VOICE["openai"],
                                     "response_format": "wav"}, to_file=dest)
    if st != 200:
        code = str(_error(raw).get("code") or "")[:40]
        raise TTSError("unavailable", f"http {st}" + (f" {code}" if code else ""))
    if (h.get("content-type") or "").startswith(("application/json", "text/")):
        raise TTSError("unavailable", "no audio in the answer")


def synthesize(style: str, base: str, voice: str, text: str, dest: Path, budget_s: float) -> None:
    """Reads text aloud into dest (a WAV file). Only TTS_STYLE openai is built in; add another style here."""
    synth_openai(base, voice, text, dest, budget_s)


def health(style: str, base: str, voice: str, timeout: float = 5) -> Tuple[bool, str]:
    """(reachable, short note) for --doctor and the start-up line."""
    try:
        st, _, _ = _Conn(base, timeout).request("GET", "/health")  # no standard health route: any HTTP answer means it is there
        return True, f"answers (GET /health -> {st})"
    except TTSError as e:
        return False, e.short()
    except egress.RawMediaBlocked as e:
        return False, str(e)
