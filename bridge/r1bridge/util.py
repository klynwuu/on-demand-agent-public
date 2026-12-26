"""Small shared helpers: redacted logging, time formatting, strict validators."""
from __future__ import annotations

import logging
import re
import sys
import threading
import uuid
from datetime import datetime, timedelta, timezone, tzinfo
from typing import Any, Optional, Tuple

LOG = logging.getLogger("r1-bridge")

# ---------- validation ----------
# Lowercase UUID v4 only (protocol section 1). Anything else is rejected before it
# can reach SQL, the file system or a log line.
UUID4_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
BOT_ID_RE = re.compile(r"^[a-z0-9][a-z0-9_-]{0,31}$")
KIND_RE = re.compile(r"^[a-z][a-z0-9_]{0,31}$")
ENV_NAME_RE = re.compile(r"^[A-Z][A-Z0-9_]{2,63}$")


def is_uuid4(v: Any) -> bool:
    return isinstance(v, str) and UUID4_RE.fullmatch(v) is not None


_UUID4_SHAPE = "hhhhhhhh-hhhh-4hhh-vhhh-hhhhhhhhhhhh"
_SHAPE_OK = {"h": frozenset("0123456789abcdef"), "-": frozenset("-"), "4": frozenset("4"), "v": frozenset("89ab")}


def is_uuid_prefix(v: Any) -> bool:
    """A non-empty beginning of a lowercase UUID v4 (so only 0-9, a-f and '-' where a UUID has them)."""
    return (isinstance(v, str) and 0 < len(v) <= len(_UUID4_SHAPE)
            and all(ch in _SHAPE_OK[t] for ch, t in zip(v, _UUID4_SHAPE)))


def new_uuid() -> str:
    return str(uuid.uuid4())


def is_int(v: Any) -> bool:
    return isinstance(v, int) and not isinstance(v, bool)


# ---------- time ----------
_TZ: tzinfo = timezone.utc


def set_timezone(name: str) -> str:
    """Zone for server-made timestamps: an IANA name, or a fixed offset like +08:00; empty = UTC."""
    global _TZ
    if not name or name.upper() == "UTC":
        _TZ = timezone.utc
        return "UTC"
    try:
        from zoneinfo import ZoneInfo

        _TZ = ZoneInfo(name)
        return name
    except Exception:
        m = re.fullmatch(r"([+-])(\d{2}):(\d{2})", name or "")
        if m:
            sign = 1 if m.group(1) == "+" else -1
            _TZ = timezone(sign * timedelta(hours=int(m.group(2)), minutes=int(m.group(3))))
            return name
        _TZ = timezone.utc
        return "UTC"


def tz() -> tzinfo:
    return _TZ


def iso_now() -> str:
    return datetime.now(_TZ).isoformat(timespec="milliseconds")


def iso_from_epoch(t: float) -> str:
    return datetime.fromtimestamp(t, _TZ).isoformat(timespec="milliseconds")


def parse_rfc3339(v: Any) -> Optional[datetime]:
    """Aware datetime or None. Requires an explicit offset (protocol section 1)."""
    if not isinstance(v, str) or not (10 <= len(v) <= 40):
        return None
    try:
        d = datetime.fromisoformat(v.replace("z", "Z").replace("Z", "+00:00"))
    except ValueError:
        return None
    if d.tzinfo is None:
        return None
    return d


def local_dt(v: Any) -> datetime:
    """The R1's own wall-clock time: keeps the offset the app sent (its local zone).

    Used for dates in the mock output, so they follow the device, not the computer the bridge runs on.
    Falls back to the server zone."""
    d = parse_rfc3339(v)
    return d if d is not None else datetime.now(_TZ)


def fmt_offset(ms: Optional[int]) -> str:
    """670000 -> '11:10', 3723000 -> '1:02:03' (offset inside a recording)."""
    if not ms or ms < 0:
        ms = 0
    s = int(ms // 1000)
    h, rem = divmod(s, 3600)
    m, sec = divmod(rem, 60)
    return f"{h}:{m:02d}:{sec:02d}" if h else f"{m}:{sec:02d}"


def pixel_box(box: Tuple[float, float, float, float], width: int, height: int, even: bool) -> Tuple[int, int, int, int]:
    """A crop box (fractions of the upright picture, protocol 3.5) as (left, top, width, height) in pixels;
    even numbers for video (4:2:0 chroma). Used for the cropped files (crop.py) and the bot's pictures (egress.py)."""
    x, y, w, h = box
    cw, ch = min(width, max(1, round(w * width))), min(height, max(1, round(h * height)))
    left, top = round(x * width), round(y * height)
    if even:
        cw, ch, left, top = max(2, cw - cw % 2), max(2, ch - ch % 2), left - left % 2, top - top % 2
    return max(0, min(left, width - cw)), max(0, min(top, height - ch)), cw, ch


def fmt_duration(ms: Optional[int]) -> str:
    """65000 -> '1 min 5 s', 3900000 -> '1 h 5 min', 45000 -> '45 s' (lengths in the day record and mock replies)."""
    if not ms or ms <= 0:
        return ""
    s = int(round(ms / 1000))
    h, rem = divmod(s, 3600)
    m, sec = divmod(rem, 60)
    if h:
        return f"{h} h {m} min"
    if m:
        return f"{m} min {sec} s" if sec else f"{m} min"
    return f"{sec} s"


# ---------- logging / redaction ----------
_secrets_lock = threading.Lock()
_secrets: list = []

_REDACT = [
    (re.compile(r"(Bearer\s+)\S+", re.I), r"\1***"),
    (re.compile(r"https?://[^\s'\"<>]+"), "[url-redacted]"),
]


def register_secret(value: Optional[str]) -> None:
    """Exact values (device token, webhook keys/URLs) that must never reach a log line."""
    if value and len(value) >= 6:
        with _secrets_lock:
            if value not in _secrets:
                _secrets.append(value)
                _secrets.sort(key=len, reverse=True)


def redact(s: str) -> str:
    with _secrets_lock:
        for v in _secrets:
            if v in s:
                s = s.replace(v, "***")
    for rx, rep in _REDACT:
        s = rx.sub(rep, s)
    return s


class RedactFilter(logging.Filter):
    def filter(self, record: logging.LogRecord) -> bool:
        try:
            msg = record.getMessage()
        except Exception:
            msg = str(record.msg)
        record.msg, record.args = redact(msg), None
        if record.exc_info:
            # never print raw tracebacks: they can carry URLs, headers or payloads
            et = record.exc_info[0]
            record.msg += f" exc={et.__name__ if et else '?'}"
            record.exc_info = None
            record.exc_text = None
        return True


def setup_logging(level: int = logging.INFO) -> None:
    h = logging.StreamHandler(sys.stdout)
    h.setFormatter(logging.Formatter("[%(asctime)s] [%(levelname)s] %(name)s: %(message)s"))
    h.addFilter(RedactFilter())
    root = logging.getLogger()
    root.handlers[:] = [h]
    root.setLevel(level)
