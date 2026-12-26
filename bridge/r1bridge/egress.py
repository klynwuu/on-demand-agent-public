"""Everything that leaves this process goes through here.

Privacy rule (protocol section 6): original audio and video stay on the Mac.
The webhook carries text and photo metadata only; the bot fetches a photo over
MCP, and `shareable_jpeg` is the only function that hands out image bytes: a
downscaled re-encode without EXIF, never the original file. With photo links on
(R1_MCP_PUBLIC_URL, protocol 6.3) the same bytes a get_r1_photo call returned
may also leave through that call's short-lived link (photolinks.py), served from
memory; no other bytes ever have a link. Raw media may go to
exactly one place: the local ASR service, whose host must be this machine.
The text of a bot reply may go to the local speech server (spoken replies,
`check_tts_url`), whose host must be this machine too; it sends audio back.
The only other request is `fetch_cursor_ips` (a fixed public address list, only with R1_MCP_IP_CHECK=on).
"""
from __future__ import annotations

import io
import ipaddress
import json
import threading
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any, BinaryIO, Dict, Mapping, Optional, Tuple

from .util import pixel_box

try:  # the only third-party dependency (hash-pinned in requirements.txt)
    from PIL import Image, ImageOps
except ImportError:  # pragma: no cover - photos are then refused, never sent as originals
    Image = ImageOps = None

SHAREABLE_KINDS = frozenset({"photo", "keyframe"})
RAW_MEDIA_KINDS = frozenset({"recording", "voice", "video"})
LOCAL_HOSTS = frozenset({"127.0.0.1", "localhost", "::1", "host.docker.internal", "gateway.docker.internal"})
LOCAL_ASR_HOSTS = LOCAL_HOSTS
MAX_RESPONSE_BYTES = 8 * 1024 * 1024
# Optional allowlist (R1_MCP_IP_CHECK=on, ipallow.py): the address ranges Cursor publishes for its cloud
# agents. Not verified to cover any particular agent. Fixed host and path; never fetched while the check is off.
CURSOR_IPS_URL = "https://cursor.com/docs/ips.json"
CURSOR_IPS_MAX_BYTES = 1024 * 1024
PHOTO_LONG_EDGE = 1600
PHOTO_MAX_PIXELS = 80_000_000      # refuse decompression bombs before decoding
PAYLOAD_PHOTO_KEYS = frozenset({"n", "title", "offset_ms"})
_convert_slots = threading.BoundedSemaphore(2)  # bounds memory: a 12 MP decode is ~36 MB

_IMAGE_MAGIC = (
    (b"\xff\xd8\xff", "image/jpeg"),
    (b"\x89PNG\r\n\x1a\n", "image/png"),
)


class RawMediaBlocked(Exception):
    """Raised whenever something tries to send audio/video (or non-image bytes) off the Mac."""


class HTTPFailure(Exception):
    def __init__(self, kind: str, status: Optional[int] = None):
        super().__init__(kind)
        self.kind, self.status = kind, status


# ---------- URL rules ----------
def _is_loopback(host: str) -> bool:
    if host == "localhost":
        return True
    try:
        return ipaddress.ip_address(host).is_loopback
    except ValueError:
        return False


def check_webhook_url(url: str, allow_loopback_http: bool = False) -> Optional[str]:
    try:
        p = urllib.parse.urlsplit(url)
    except ValueError:
        return "not a valid URL"
    if not p.hostname:
        return "URL has no host"
    if p.username or p.password:
        return "URL must not contain credentials"
    if p.scheme == "https":
        return None
    if p.scheme == "http" and allow_loopback_http and _is_loopback(p.hostname):
        return None
    return "must start with https://"


def _check_local_url(url: str, what: str) -> Optional[str]:
    try:
        p = urllib.parse.urlsplit(url)
    except ValueError:
        return "not a valid URL"
    if p.scheme not in ("http", "https") or not p.hostname:
        return "must be http(s)://host:port"
    if p.username or p.password or p.query or p.fragment:
        return "must be http(s)://host:port with no credentials, query or fragment"
    if p.hostname not in LOCAL_HOSTS:
        return f"{what} on this Mac; host must be one of " + ", ".join(sorted(LOCAL_HOSTS))
    return None


def check_asr_url(url: str) -> Optional[str]:
    return _check_local_url(url, "raw audio may only go to an ASR")


def check_tts_url(url: str) -> Optional[str]:
    """Spoken replies: the reply text may only go to a speech server on this Mac."""
    return _check_local_url(url, "reply text may only go to a speech server")


# ---------- the raw-media rule ----------
def _sniff_image(path: Path) -> Optional[str]:
    with path.open("rb") as f:
        head = f.read(16)
    for magic, mime in _IMAGE_MAGIC:
        if head.startswith(magic):
            return mime
    return None


class PhotoUnavailable(Exception):
    """The image cannot be produced safely (no Pillow, unreadable file); the original is never sent instead."""


def shareable_jpeg(item: Mapping[str, Any], path: Path,
                   box: Optional[Tuple[float, float, float, float]] = None) -> bytes:
    """A photo/key frame for the bot: orientation applied, long edge <= 1600 px, JPEG, no metadata.

    Checks the item kind, the declared mime and the actual file signature, so a
    recording or video can never go out even if mislabelled as a photo.
    `box` (fractions of the upright picture, protocol 3.5) cuts the picture first: a photo or clip that was
    cropped on the R1 and attached to a chat message is shown to the bot as cropped.
    """
    kind = item.get("kind")
    if kind not in SHAREABLE_KINDS:
        raise RawMediaBlocked(f"kind {kind!r} never leaves the Mac")
    if not str(item.get("mime") or "").startswith("image/"):
        raise RawMediaBlocked("declared mime is not an image")
    if not _sniff_image(path):
        raise RawMediaBlocked("file content is not a JPEG/PNG image")
    if Image is None:
        raise PhotoUnavailable("Pillow is not installed")
    with _convert_slots:
        try:
            with Image.open(path) as im:
                if im.format not in ("JPEG", "PNG"):
                    raise RawMediaBlocked("file content is not a JPEG/PNG image")
                if im.width * im.height > PHOTO_MAX_PIXELS:
                    raise PhotoUnavailable("image too large")
                if box is None:  # (a crop needs the full resolution: the box may be a small part of it)
                    im.draft("RGB", (PHOTO_LONG_EDGE, PHOTO_LONG_EDGE))  # fast JPEG downscale while decoding
                out = ImageOps.exif_transpose(im)  # reads the orientation before EXIF is dropped
                if box is not None:
                    left, top, cw, ch = pixel_box(box, out.width, out.height, even=False)
                    out = out.crop((left, top, left + cw, top + ch))
                if out.mode not in ("RGB", "L"):
                    out = out.convert("RGB")
                out.thumbnail((PHOTO_LONG_EDGE, PHOTO_LONG_EDGE), Image.Resampling.LANCZOS)
                out.info = {}  # no EXIF, XMP, comment or ICC profile is written
                buf = io.BytesIO()
                out.save(buf, "JPEG", quality=85, optimize=True)
        except (OSError, ValueError, Image.DecompressionBombError) as e:
            raise PhotoUnavailable(type(e).__name__) from None
    return buf.getvalue()


def open_for_asr(item: Mapping[str, Any], path: Path, asr_url: str) -> BinaryIO:
    """Raw media may only be read for the local ASR service."""
    err = check_asr_url(asr_url)
    if err:
        raise RawMediaBlocked(f"ASR destination refused: {err}")
    if item.get("kind") not in RAW_MEDIA_KINDS:
        raise RawMediaBlocked("only audio/video items are transcribed")
    return path.open("rb")


def check_payload(payload: Mapping[str, Any], media_root: Optional[Path] = None) -> None:
    """Applied to every webhook body before it is sent (and in mock mode before it is written)."""
    photos = payload.get("photos") or []
    if not isinstance(photos, list):
        raise RawMediaBlocked("photos must be a list")
    for f in photos:
        if not isinstance(f, dict) or not set(f) <= PAYLOAD_PHOTO_KEYS:
            raise RawMediaBlocked("a photo entry may only carry n, title and offset_ms")
    for k in ("files", "path", "local_path", "data", "url"):
        if k in payload:
            raise RawMediaBlocked(f"payload must not carry {k!r}")
    if media_root is not None and str(media_root) in json.dumps(payload, ensure_ascii=False):
        raise RawMediaBlocked("payload mentions a local media path")


# ---------- HTTP client (HTTPS-only, no redirects) ----------
class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):  # keeps the bearer on exactly one host
        return None


_opener = urllib.request.build_opener(_NoRedirect)


def http_call(method: str, url: str, *, data: Any = None, headers: Optional[Dict[str, str]] = None,
              timeout: float = 30, allow_loopback_http: bool = False,
              max_bytes: int = MAX_RESPONSE_BYTES) -> Tuple[int, Mapping[str, str], bytes]:
    """One request. Returns (status, headers, body). Redirects are returned as-is, never followed."""
    err = check_webhook_url(url, allow_loopback_http)
    if err:
        raise HTTPFailure("insecure_url")
    req = urllib.request.Request(url, data=data, method=method, headers=headers or {})
    try:
        resp = _opener.open(req, timeout=timeout)
    except urllib.error.HTTPError as e:
        try:
            body = e.read(max_bytes) if e.fp else b""
        except Exception:
            body = b""
        finally:
            e.close()
        return e.code, e.headers or {}, body
    except Exception as e:
        raise HTTPFailure(type(e).__name__) from None
    with resp:
        try:
            body = resp.read(max_bytes)
        except Exception as e:
            raise HTTPFailure(type(e).__name__) from None
        return resp.status, resp.headers, body


def fetch_cursor_ips(timeout: float = 20) -> bytes:
    """GET the published address list: HTTPS only, no redirects, at most 1 MB."""
    status, _, body = http_call("GET", CURSOR_IPS_URL, timeout=timeout, max_bytes=CURSOR_IPS_MAX_BYTES + 1,
                                headers={"Accept": "application/json", "User-Agent": "r1-bridge"})
    if status != 200:
        raise HTTPFailure("http", status)
    if len(body) > CURSOR_IPS_MAX_BYTES:
        raise HTTPFailure("too_large")
    return body
