"""Agent webhooks (protocol 6.1): live (HTTPS POST + Bearer, no redirects) and mock (write to disk)."""
from __future__ import annotations

import json
import os
import secrets
import time
from pathlib import Path
from typing import Any, Dict, Optional

from . import egress
from .config import Bot
from .util import fmt_duration, local_dt


class WebhookError(Exception):
    def __init__(self, kind: str, status: Optional[int] = None):
        super().__init__(kind)
        self.kind, self.status = kind, status

    def short(self) -> str:
        return f"{self.kind}" + (f" HTTP {self.status}" if self.status else "")


def _body(payload: Dict[str, Any], indent: Optional[int] = None) -> bytes:
    return json.dumps(payload, ensure_ascii=False, indent=indent).encode()


class LiveWebhook:
    mock = False

    def __init__(self, media_root: Optional[Path] = None, allow_loopback_http: bool = False, timeout: float = 30):
        self.media_root = media_root
        self.allow = allow_loopback_http
        self.timeout = timeout

    def send(self, bot: Bot, payload: Dict[str, Any]) -> int:
        egress.check_payload(payload, self.media_root)
        err = egress.check_webhook_url(bot.webhook_url, self.allow)
        if err or not bot.webhook_key:
            raise WebhookError("not_configured")
        try:
            status, _, _ = egress.http_call(
                "POST", bot.webhook_url, data=_body(payload), timeout=self.timeout, allow_loopback_http=self.allow,
                max_bytes=64 * 1024,
                headers={"Authorization": f"Bearer {bot.webhook_key}", "Content-Type": "application/json"})
        except egress.HTTPFailure as e:
            raise WebhookError(e.kind) from None
        if not 200 <= status < 300:
            raise WebhookError("http", status)
        return status


def mock_reply_text(payload: Dict[str, Any], bot_name: str) -> str:
    """What the fake bot answers in mock mode (sent through the same function as reply_to_r1)."""
    t = payload.get("type")
    text = (payload.get("text") or "").strip()
    head = text.replace("\n", " ")[:60]
    n = len(payload.get("photos") or [])
    who = f"(mock {bot_name}) "
    if t == "bridge_test":
        return "ok"
    if t == "recording":
        dur = fmt_duration(payload.get("duration_ms"))
        return (f"{who}Got a recording" + (f" of {dur}" if dur else "") +
                f", transcript {len(text)} characters, {n} photo(s). It starts: \"{head}\"")
    if t == "video":
        dur = fmt_duration(payload.get("duration_ms"))
        return f"{who}Got a video" + (f" of {dur}" if dur else "") + f", {n} key frame(s). Heard: \"{head}\""
    if t == "photo":
        return f"{who}Got {n} photo(s)." + (f" Note: {head}" if head else "")
    if t == "message":
        if n and not text:
            return f"{who}Got {n} picture(s)."
        return f"{who}You said: \"{head}\"" + (f", with {n} picture(s) attached." if n else "")
    return f"{who}Got it."


class MockWebhook:
    """Writes each payload to DATA_DIR/mock-out/webhook/<day>/; nothing leaves the container.

    The pipeline then schedules the fake bot's answer (table mock_replies)."""
    mock = True

    def __init__(self, out_dir: Path, media_root: Optional[Path] = None):
        self.out = out_dir / "webhook"
        self.media_root = media_root

    def send(self, bot: Bot, payload: Dict[str, Any]) -> int:
        egress.check_payload(payload, self.media_root)
        d = self.out / local_dt(payload.get("received_at")).strftime("%Y-%m-%d")
        d.mkdir(parents=True, exist_ok=True)
        # file name from server values only (time + type + random); the event_id is inside the JSON
        name = f"{int(time.time() * 1000)}-{payload.get('type')}-{secrets.token_hex(4)}.json"
        tmp = d / (name + ".tmp")
        tmp.write_bytes(_body(payload, indent=1))
        os.replace(tmp, d / name)
        return 200
