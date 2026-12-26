"""Cropped copies of photos and clips (docs/protocol.md 3.5, docs/storage.md).

The R1 only stores a crop box; the bridge makes the cropped file from the original and puts it next to the
original in the library. Nothing here goes to the bot or MCP, and nothing in the library is overwritten or deleted.

  request()  API thread: note the box (table `crops`; the item's current box is items.crop_key)
  step()     this module's own thread, at low priority: encode one pending box into DATA_DIR/crops/
             (the library worker then copies it into the library: temporary name, fsync, check, rename)

The queue is the database, so a restart goes on where it stopped. Boxes are fractions of the upright picture:
photos may carry an EXIF orientation and clips a rotation tag; both are applied before cutting, and the output
is stored upright with no orientation of its own.
"""
from __future__ import annotations

import hashlib
import json
import logging
import math
import os
import shutil
import subprocess
import threading
import time
from pathlib import Path
from typing import Any, Dict, Optional, Tuple

from .config import Config
from .db import DB
from .storage import Storage, StorageError
from .util import pixel_box

try:
    from PIL import Image, ImageOps
except ImportError:  # pragma: no cover - photo crops then wait with an error, nothing else is affected
    Image = ImageOps = None

LOG = logging.getLogger("r1-bridge.crop")

RATIOS = {"1:1": 1.0, "9:16": 9 / 16, "16:9": 16 / 9}
SUFFIX = {"1:1": "1x1", "9:16": "9x16", "16:9": "16x9"}
KINDS = ("photo", "video")
TOLERANCE = 0.01          # w/h may differ from the ratio by 1 %
EDGE = 1e-4               # x + w and y + h may pass 1 by this much (rounding in the app)
MIN_SIDE = 0.01
PHOTO_MAX_PIXELS = 80_000_000
MAX_ATTEMPTS = 3
RETRY_S = 300.0
PROBE_TIMEOUT_S = 30.0
ENCODE_TIMEOUT_S = 3600.0
NICE = 10


class BadCrop(ValueError):
    """The box cannot be used (422 bad_crop)."""


class CropFailed(Exception):
    """kind: "retry" (try again later) | "final" (give up; the state says why)."""

    def __init__(self, kind: str, reason: str):
        super().__init__(reason)
        self.kind, self.reason = kind, reason


# ---------------------------------------------------------------- pure helpers
def _num(v: Any, name: str) -> float:
    if isinstance(v, bool) or not isinstance(v, (int, float)) or not math.isfinite(v):
        raise BadCrop(f"{name} must be a number from 0 to 1")
    return float(v)


def parse(body: Dict[str, Any]) -> Tuple[str, Optional[Tuple[float, float, float, float]]]:
    """(ratio, (x, y, w, h)) or ("original", None). Raises BadCrop."""
    ratio = body.get("ratio")
    if ratio == "original":
        return "original", None
    if ratio not in RATIOS:
        raise BadCrop("ratio must be 1:1, 9:16, 16:9 or original")
    x, y, w, h = (_num(body.get(k), k) for k in ("x", "y", "w", "h"))
    if x < 0 or y < 0 or w < MIN_SIDE or h < MIN_SIDE or x + w > 1 + EDGE or y + h > 1 + EDGE:
        raise BadCrop("the box must lie inside the picture: 0 <= x, y and x + w, y + h <= 1")
    return ratio, (x, y, w, h)


def ratio_fits(ratio: str, box: Tuple[float, float, float, float], width: int, height: int) -> bool:
    """Does the box, measured in pixels of the upright picture, have the ratio (1 % tolerance)?"""
    _, _, w, h = box
    return abs((w * width) / (h * height) / RATIOS[ratio] - 1) <= TOLERANCE


def crop_key(ratio: str, box: Tuple[float, float, float, float]) -> str:
    return ratio + ":" + ":".join(f"{v:.4f}" for v in box)


def out_ext(kind: str) -> str:
    return "jpg" if kind == "photo" else "mp4"


# ---------------------------------------------------------------- media
def _tool(name: str) -> Optional[str]:
    return shutil.which(name)


def tools_ok() -> bool:
    return Image is not None and bool(_tool("ffmpeg")) and bool(_tool("ffprobe"))


def upright_size(kind: str, path: Path) -> Tuple[int, int]:
    """Width and height as the picture is meant to be seen. Raises CropFailed("final") if it cannot be read."""
    if kind == "photo":
        if Image is None:
            raise CropFailed("retry", "Pillow is not installed")
        try:
            with Image.open(path) as im:
                w, h = im.size
                orient = im.getexif().get(0x0112)
        except (OSError, ValueError, SyntaxError):
            raise CropFailed("final", "the photo cannot be read") from None
        return (h, w) if orient in (5, 6, 7, 8) else (w, h)
    exe = _tool("ffprobe")
    if not exe:
        raise CropFailed("retry", "no ffprobe in this image")
    try:
        r = subprocess.run([exe, "-v", "error", "-select_streams", "v:0", "-show_entries",
                            "stream=width,height:stream_side_data=rotation", "-of", "json", str(path)],
                           stdin=subprocess.DEVNULL, capture_output=True, timeout=PROBE_TIMEOUT_S)
        st = (json.loads(r.stdout.decode("utf-8") or "{}").get("streams") or [{}])[0]
        w, h = int(st["width"]), int(st["height"])
    except (subprocess.TimeoutExpired, ValueError, KeyError, TypeError, IndexError):
        raise CropFailed("final", "the clip cannot be read") from None
    rot = 0
    for sd in st.get("side_data_list") or []:
        if isinstance(sd, dict) and "rotation" in sd:
            try:
                rot = int(float(sd["rotation"]))
            except (TypeError, ValueError):
                pass
    return (h, w) if abs(rot) % 180 == 90 else (w, h)


def make_photo(src: Path, dst: Path, box: Tuple[float, float, float, float]) -> Tuple[int, int]:
    """JPEG quality 95, upright, EXIF kept (shooting time) without an orientation of its own."""
    if Image is None:
        raise CropFailed("retry", "Pillow is not installed")
    try:
        with Image.open(src) as im:
            if im.width * im.height > PHOTO_MAX_PIXELS:
                raise CropFailed("final", "the photo is too large")
            icc = im.info.get("icc_profile")
            up = ImageOps.exif_transpose(im)
            exif = up.getexif()
            exif.pop(0x0112, None)
            left, top, cw, ch = pixel_box(box, up.width, up.height, even=False)
            out = up.crop((left, top, left + cw, top + ch))
            if out.mode not in ("RGB", "L"):
                out = out.convert("RGB")
            kw: Dict[str, Any] = {"quality": 95}
            if exif:
                kw["exif"] = exif.tobytes()
            if icc:
                kw["icc_profile"] = icc
            out.save(dst, "JPEG", **kw)
            return cw, ch
    except CropFailed:
        raise
    except (OSError, ValueError, SyntaxError) as e:
        raise CropFailed("final", f"the photo cannot be cropped ({type(e).__name__})") from None


def make_video(src: Path, dst: Path, box: Tuple[float, float, float, float], size: Tuple[int, int],
               threads: int) -> Tuple[int, int]:
    """H.264 CRF 18, sound copied as it is, even sizes. ffmpeg turns the picture upright first (its rotation tag),
    so the box is cut from what the R1 showed, and the output has no rotation tag. A 2-minute clip takes about
    40 s with 2 threads and at most about 200 MB (the shorter look-ahead saves 70 MB of the 512 MB limit)."""
    exe = _tool("ffmpeg")
    if not exe:
        raise CropFailed("retry", "no ffmpeg in this image")
    left, top, cw, ch = pixel_box(box, size[0], size[1], even=True)
    t = str(max(1, threads))
    cmd = [exe, "-nostdin", "-hide_banner", "-loglevel", "error", "-y", "-filter_threads", "1",
           "-threads", t, "-i", str(src), "-map", "0:v:0", "-map", "0:a?",
           "-vf", f"crop={cw}:{ch}:{left}:{top},format=yuv420p",
           "-c:v", "libx264", "-preset", "medium", "-crf", "18", "-threads", t, "-rc-lookahead", "20",
           "-c:a", "copy", "-map_metadata", "0", "-movflags", "+faststart", "-f", "mp4", str(dst)]
    try:
        r = subprocess.run(cmd, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
                           timeout=ENCODE_TIMEOUT_S)
    except subprocess.TimeoutExpired:
        raise CropFailed("retry", "ffmpeg took too long") from None
    if r.returncode != 0 or not dst.exists() or dst.stat().st_size == 0:
        raise CropFailed("retry", f"ffmpeg failed (exit {r.returncode})")
    return cw, ch


# ---------------------------------------------------------------- the queue
class Cropper:
    def __init__(self, cfg: Config, db: DB, storage: Storage):
        self.cfg, self.db, self.storage = cfg, db, storage
        self.root = Path(cfg.library_dir) if cfg.library_dir else None
        self.dir = cfg.data_dir / "crops"
        self.stop_event = threading.Event()
        self.wake = threading.Event()
        self.thread: Optional[threading.Thread] = None
        self.dir.mkdir(parents=True, exist_ok=True)
        for p in self.dir.glob("*.part"):  # an encode cut by a restart starts again
            try:
                p.unlink()
            except OSError:
                pass

    @property
    def enabled(self) -> bool:
        """What /v1/config reports as features.crop: there is a library to put the files in, and the tools."""
        return self.root is not None and tools_ok()

    # ----- API side -----
    def source(self, it: Dict[str, Any]) -> Optional[Path]:
        """The working copy when it is still here (local, never online-only), else the library original."""
        if it.get("stored") and not it.get("local_gone"):
            try:
                p = self.storage.path(it["rel_path"])
                if p.is_file():
                    return p
            except StorageError:
                pass
        if self.root is not None and it.get("lib_at") and it.get("lib_path"):
            p = self.root / it["lib_path"]
            if p.is_file():
                return p
        return None

    def size_now(self, it: Dict[str, Any]) -> Optional[Tuple[int, int]]:
        """Upright size from the working copy, for the 422 check; None when that copy is gone (checked later)."""
        if not it.get("stored") or it.get("local_gone"):
            return None
        try:
            p = self.storage.path(it["rel_path"])
            if not p.is_file():
                return None
            return upright_size(it["kind"], p)
        except (StorageError, CropFailed, OSError):
            return None

    def request(self, item_id: str, ratio: str, box: Optional[Tuple[float, float, float, float]]) -> None:
        now = time.time()
        with self.db.tx() as c:
            if box is None:
                key = "original"
            else:
                key = crop_key(ratio, box)
                row = c.execute("SELECT state FROM crops WHERE item_id=? AND ckey=?", (item_id, key)).fetchone()
                if row is None:
                    c.execute("INSERT INTO crops(item_id, ckey, ratio, x, y, w, h, requested, state) "
                              "VALUES(?,?,?,?,?,?,?,?,'pending')", (item_id, key, ratio, *box, now))
                elif row["state"] in ("superseded", "failed", "source_gone"):
                    c.execute("UPDATE crops SET state='pending', requested=?, attempts=0, next_at=0, error=NULL "
                              "WHERE item_id=? AND ckey=?", (now, item_id, key))
            # the last box wins: an older one that was not made yet is not made at all
            c.execute("UPDATE crops SET state='superseded' WHERE item_id=? AND ckey<>? AND state IN "
                      "('pending','encoded')", (item_id, key))
            changed = c.execute("UPDATE items SET crop_key=? WHERE id=? AND COALESCE(crop_key,'')<>?",
                                (key, item_id, key)).rowcount
            if changed:
                c.execute("INSERT OR IGNORE INTO crop_marks(item_id) VALUES(?)", (item_id,))
        if changed:
            LOG.info("crop set item=%s ratio=%s", item_id, ratio)
        self.wake.set()

    # ----- worker -----
    def start(self) -> None:
        if self.root is None:
            return
        self.thread = threading.Thread(target=self._run, name="crop", daemon=True)
        self.thread.start()

    def stop(self) -> None:
        self.stop_event.set()
        self.wake.set()

    def _run(self) -> None:
        try:  # this thread only (Linux): encoding must not slow down transcription or speech
            os.setpriority(os.PRIO_PROCESS, threading.get_native_id(), NICE)
        except (AttributeError, OSError):
            pass
        while not self.stop_event.is_set():
            try:
                did = self.step()
            except Exception as e:  # never let the worker die
                LOG.warning("crop worker error type=%s", type(e).__name__)
                did = False
                self.stop_event.wait(5)
            if not did:
                self.wake.wait(30)
                self.wake.clear()

    def work_path(self, name: str) -> Path:
        return self.dir / os.path.basename(name)

    def step(self, now: Optional[float] = None) -> bool:
        """Encode the oldest pending box whose original is in the library. False when there is nothing to do."""
        now = time.time() if now is None else now
        if self.root is None:
            return False
        r = self.db.one("SELECT c.item_id, c.ckey, c.ratio, c.x, c.y, c.w, c.h, c.attempts FROM crops c "
                        "JOIN items i ON i.id=c.item_id WHERE c.state='pending' AND c.next_at<=? "
                        "AND i.lib_at IS NOT NULL ORDER BY c.requested LIMIT 1", (now,))
        if not r:
            return False
        it = self.db.item(r["item_id"])
        box = (r["x"], r["y"], r["w"], r["h"])
        if it.get("crop_key") != r["ckey"]:
            self._set(r, "superseded")
            return True
        started = time.monotonic()
        try:
            lib = self.root / it["lib_path"]
            try:
                ok = lib.is_file() and lib.stat().st_size == it["size_bytes"]  # stat only
            except OSError:
                ok = False
            if not ok:
                raise CropFailed("gone", "the original is no longer in the library (moved, renamed or removed)")
            src = self.source(it)
            if src is None:
                raise CropFailed("gone", "no copy of the original to crop from")
            size = upright_size(it["kind"], src)
            if not ratio_fits(r["ratio"], box, *size):
                raise CropFailed("final", "the box does not fit the ratio")
            name = hashlib.sha256(f"{r['item_id']}|{r['ckey']}".encode()).hexdigest()[:32] + "." + out_ext(it["kind"])
            part = self.dir / (name + ".part")
            if it["kind"] == "photo":
                made = make_photo(src, part, box)
            else:
                made = make_video(src, part, box, size, self.cfg.ffmpeg_threads)
            os.replace(part, self.dir / name)
        except CropFailed as e:
            self._failed(r, e)
            return True
        finally:
            for p in self.dir.glob("*.part"):
                try:
                    p.unlink()
                except OSError:
                    pass
        with self.db.tx() as c:
            c.execute("UPDATE crops SET state='encoded', work=?, error=NULL WHERE item_id=? AND ckey=? AND "
                      "state='pending'", (name, r["item_id"], r["ckey"]))
        LOG.info("crop encoded item=%s kind=%s ratio=%s size=%dx%d secs=%.1f", r["item_id"], it["kind"], r["ratio"],
                 made[0], made[1], time.monotonic() - started)
        return True

    def _set(self, r: Dict[str, Any], state: str, error: Optional[str] = None) -> None:
        self.db.exec("UPDATE crops SET state=?, error=? WHERE item_id=? AND ckey=?", (state, error, r["item_id"],
                                                                                    r["ckey"]))

    def _failed(self, r: Dict[str, Any], e: CropFailed) -> None:
        attempts = r["attempts"] + 1
        if e.kind == "gone":
            state = "source_gone"
        elif e.kind == "final" or attempts >= MAX_ATTEMPTS:
            state = "failed"
        else:
            state = "pending"
        with self.db.tx() as c:
            c.execute("UPDATE crops SET state=?, attempts=?, next_at=?, error=? WHERE item_id=? AND ckey=?",
                      (state, attempts, time.time() + RETRY_S * attempts, e.reason[:200], r["item_id"], r["ckey"]))
            if state != "pending":
                c.execute("INSERT OR IGNORE INTO crop_marks(item_id) VALUES(?)", (r["item_id"],))
        LOG.warning("crop item=%s ratio=%s: %s -> %s", r["item_id"], r["ratio"], e.reason, state)
