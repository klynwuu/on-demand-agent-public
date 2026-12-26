"""Client for the local speech-to-text server: any OpenAI-compatible transcription server
(POST /v1/audio/transcriptions, plus GET /health; docs/protocol.md and AGENTS.md describe the contract).

A typical local ASR serves one job at a time from a FIFO queue (wait up to 4 h, run up to
2 h), so a single request may legitimately take hours. The upload is streamed
from disk; the response is verbose_json with word timestamps.
"""
from __future__ import annotations

import http.client
import json
import secrets
import socket
import urllib.parse
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Tuple

from . import egress

PIECE = 256 * 1024
MAX_RESPONSE = 64 * 1024 * 1024


class ASRError(Exception):
    def __init__(self, kind: str, status: Optional[int] = None, retry_after: Optional[float] = None,
                 detail: str = ""):
        super().__init__(kind)
        self.kind = kind  # "transient" | "permanent"
        self.status = status
        self.retry_after = retry_after
        self.detail = detail

    def short(self) -> str:
        return f"{self.kind} status={self.status}" + (f" {self.detail}" if self.detail else "")


def _fields(fmt: str, language: str, allow_partial: bool) -> List[Tuple[str, str]]:
    out = [("response_format", fmt)]
    if language:
        out.append(("language", language))
    if allow_partial and fmt == "verbose_json":
        out.append(("allow_partial", "true"))
    return out


def transcribe(asr_url: str, item: Mapping[str, Any], path: Path, *, language: str = "",
               timeout: float = 23400, fmt: str = "verbose_json", allow_partial: bool = False) -> Dict[str, Any]:
    u = urllib.parse.urlsplit(asr_url)
    boundary = "r1bridge" + secrets.token_hex(12)
    ext = path.suffix.lstrip(".") or "bin"
    filename = f"{item.get('kind', 'audio')}.{ext}"
    mime = item.get("mime") if isinstance(item.get("mime"), str) else "application/octet-stream"
    pre = b""
    for k, v in _fields(fmt, language, allow_partial):
        pre += (f"--{boundary}\r\nContent-Disposition: form-data; name=\"{k}\"\r\n\r\n{v}\r\n").encode()
    pre += (f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{filename}\"\r\n"
            f"Content-Type: {mime}\r\n\r\n").encode()
    post = f"\r\n--{boundary}--\r\n".encode()
    size = path.stat().st_size
    length = len(pre) + size + len(post)
    conn_cls = http.client.HTTPSConnection if u.scheme == "https" else http.client.HTTPConnection
    conn = conn_cls(u.hostname, u.port or (443 if u.scheme == "https" else 80), timeout=timeout)
    try:
        src = egress.open_for_asr(item, path, asr_url)
        try:
            conn.putrequest("POST", (u.path.rstrip("/") or "") + "/v1/audio/transcriptions")
            conn.putheader("Content-Type", f"multipart/form-data; boundary={boundary}")
            conn.putheader("Content-Length", str(length))
            conn.putheader("Accept", "application/json")
            conn.endheaders()
            conn.send(pre)
            while True:
                b = src.read(PIECE)
                if not b:
                    break
                conn.send(b)
            conn.send(post)
        finally:
            src.close()
        resp = conn.getresponse()
        body = resp.read(MAX_RESPONSE)
        status = resp.status
        retry_after = resp.getheader("Retry-After")
    except egress.RawMediaBlocked:
        raise
    except (socket.timeout, TimeoutError):
        raise ASRError("transient", None, detail="timeout") from None
    except (OSError, http.client.HTTPException) as e:
        raise ASRError("transient", None, detail=type(e).__name__) from None
    finally:
        conn.close()
    if status == 200:
        try:
            data = json.loads(body.decode("utf-8"))
        except Exception:
            raise ASRError("transient", status, detail="bad json") from None
        if not isinstance(data, dict) or not isinstance(data.get("text"), str):
            raise ASRError("transient", status, detail="no text")
        return data
    ra = None
    try:
        ra = float(retry_after) if retry_after else None
    except ValueError:
        ra = None
    code = ""
    try:
        d = json.loads(body.decode("utf-8"))
        det = d.get("detail") if isinstance(d, dict) else None
        if isinstance(det, dict):
            code = str(det.get("code") or "")[:40]
        elif isinstance(det, str):
            code = det[:60]
    except Exception:
        pass
    if status in (408, 425, 429) or status >= 500:
        raise ASRError("transient", status, ra, code)
    raise ASRError("permanent", status, ra, code)


def health(asr_url: str, timeout: float = 5) -> Dict[str, Any]:
    u = urllib.parse.urlsplit(asr_url)
    conn_cls = http.client.HTTPSConnection if u.scheme == "https" else http.client.HTTPConnection
    conn = conn_cls(u.hostname, u.port or (443 if u.scheme == "https" else 80), timeout=timeout)
    try:
        conn.request("GET", (u.path.rstrip("/") or "") + "/health")
        r = conn.getresponse()
        body = r.read(1024 * 1024)
        if r.status != 200:
            raise ASRError("transient", r.status)
        return json.loads(body.decode("utf-8"))
    except ASRError:
        raise
    except Exception as e:
        raise ASRError("transient", None, detail=type(e).__name__) from None
    finally:
        conn.close()


def compact_words(data: Mapping[str, Any]) -> List[List[Any]]:
    """[[start_ms, end_ms, word], ...] from verbose_json words (or segments as a fallback)."""
    out: List[List[Any]] = []
    src = data.get("words")
    if not isinstance(src, list) or not src:
        src = data.get("segments") if isinstance(data.get("segments"), list) else []
        key = "text"
    else:
        key = "word"
    for w in src:
        if not isinstance(w, dict):
            continue
        try:
            s, e = float(w.get("start")), float(w.get("end"))
        except (TypeError, ValueError):
            continue
        t = w.get(key)
        if isinstance(t, str) and t.strip():
            out.append([int(round(s * 1000)), int(round(e * 1000)), t])
    return out
