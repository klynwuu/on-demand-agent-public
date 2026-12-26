"""The owner's library (docs/storage.md): the originals with readable names plus one Markdown record per day.

Everything that writes to the library folder runs in this module's own thread, and never while the database
lock is held, so a slow, full, missing or hanging library cannot hold up uploads, transcription, delivery,
replies or the health check. The upload, checksum and transcription keep working on the copy in DATA_DIR.

Nothing here deletes anything in the library. A copy is written to a temporary name in its target folder,
fsynced, compared by SHA-256 with the item and renamed to a name that is not taken; the library path and
time are then noted on the item, and an item that was noted once is never copied again. The only deletion
is the local clean-up of working copies in DATA_DIR (`cleanup`), under the rules of step 5 of the contract.
Cropped copies (crop.py) are encoded in DATA_DIR by their own thread and put next to their original here, the
same way: temporary name, fsync, check, rename to a free name; never over anything, never twice.
"""
from __future__ import annotations

import errno
import hashlib
import json
import logging
import os
import posixpath
import re
import shutil
import sqlite3
import stat
import threading
import time
from datetime import datetime, timedelta
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Set, Tuple

from . import attach
from .config import Config
from .crop import SUFFIX
from .db import DB
from .storage import Storage, StorageError
from .util import fmt_duration, fmt_offset, parse_rfc3339, tz

LOG = logging.getLogger("r1-bridge.library")

COPY_KINDS = ("recording", "photo", "video")       # key frames and spoken questions (voice) are not copied
FINISHED = ("forwarded", "replied")
TMP_NAME = ".r1-bridge.tmp"                          # one per folder; this worker writes one file at a time
PIECE = 1024 * 1024
MAX_SUFFIX = 999
MAX_DELAY = 1800.0                                   # library problems: retry after 10 s, 20 s, ... at most 30 min
ITEM_DELAY, ITEM_MAX_DELAY = 600.0, 86400.0          # one item that cannot be copied (its working copy is bad)
COPY_BUDGET_S = 60.0                                 # then day records and the clean-up get their turn
CLEANUP_EVERY_S = 600.0
LIBRARY_COLS = ("id, kind, bot_id, created_at, received_at, mime, size_bytes, sha256, duration_ms, parent_id, "
                "offset_ms, group_id, part, parts, lens, rel_path, stored, stored_at, registered, state, transcript, "
                "asr_text, asr_note, delivery_id, photo_no, lib_path, lib_at, lib_day, local_gone, crop_key, store_only")
COPY_COLS = ("id, kind, created_at, received_at, mime, size_bytes, sha256, group_id, part, registered, rel_path, "
             "stored, stored_at, state, delivery_id, lib_path, lib_at, local_gone, store_only")  # no transcripts
EXT = {
    "audio/aac": "aac", "audio/aacp": "aac", "audio/x-aac": "aac", "audio/mp4": "m4a", "audio/m4a": "m4a",
    "audio/x-m4a": "m4a", "audio/mpeg": "mp3", "audio/ogg": "ogg", "audio/opus": "opus", "audio/wav": "wav",
    "audio/x-wav": "wav", "audio/webm": "webm", "audio/3gpp": "3gp", "audio/amr": "amr",
    "video/mp4": "mp4", "video/quicktime": "mov", "video/3gpp": "3gp",
    "image/jpeg": "jpg", "image/png": "png",
}
PROBLEMS = {
    "missing": "the library folder does not exist",
    "not_writable": "the library folder is not writable",
    "full": "the library's disk is short of space (free space must stay above MIN_FREE_GB)",
    "error": "error reading or writing the library",
}
_DISK_FULL = {errno.ENOSPC, getattr(errno, "EDQUOT", errno.ENOSPC), getattr(errno, "EFBIG", errno.ENOSPC)}
LENS = {"out": "rear", "self": "selfie"}
WEEKDAYS = ("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
HEADER = ("> Made by r1-bridge from its database. When anything on this day changes the whole file is written "
          "again, so edits made here are overwritten.")


class LibraryProblem(Exception):
    """The library as a whole cannot be used right now (missing, not writable, full, I/O error)."""

    def __init__(self, code: str):
        super().__init__(code)
        self.code = code


class ItemProblem(Exception):
    """This one item cannot be copied (its working copy is missing or damaged); the others go on."""


class _Stopped(Exception):
    pass


def classify(e: OSError) -> str:
    if e.errno in (errno.ENOENT, errno.ENOTDIR):
        return "missing"
    if e.errno in (errno.EACCES, errno.EPERM, errno.EROFS):
        return "not_writable"
    if e.errno in _DISK_FULL:
        return "full"
    return "error"


# ---------------------------------------------------------------- time and names
def _received(v: Any) -> datetime:
    if isinstance(v, (int, float)):
        return datetime.fromtimestamp(v, tz())
    d = parse_rfc3339(v)
    return d.astimezone(tz()) if d else datetime.now(tz())


def local_time(created_at: Any, received: Any) -> datetime:
    """The R1's created_at in R1_TIMEZONE; the receive time when it is missing or cannot be right
    (unparsable, before 2020, or more than a day after the bridge received it)."""
    rec = _received(received)
    d = parse_rfc3339(created_at)
    if d is None or d.year < 2020 or d - rec > timedelta(days=1):
        return rec
    return d.astimezone(tz())


def item_time(it: Dict[str, Any]) -> datetime:
    return local_time(it.get("created_at"), it.get("received_at"))


def message_time(m: Dict[str, Any]) -> datetime:
    return local_time(m.get("created_at"), m.get("received"))


def day_of(d: datetime) -> str:
    return d.strftime("%Y-%m-%d")


def record_rel(day: str) -> str:
    return f"{day[:4]}/{day}/{day}.md"


def lib_ext(it: Dict[str, Any]) -> str:
    """From a fixed table keyed by the validated mime, else the stored file's server-made extension."""
    ext = EXT.get(it.get("mime") or "")
    if ext:
        return ext
    m = re.search(r"\.([a-z0-9]{2,4})$", it.get("rel_path") or "")
    return m.group(1) if m else "bin"


_MD_SPECIAL = re.compile(r"([\\`*_\[\]<>#|~])")


def md(text: Any) -> str:
    """Plain text for Markdown: nothing in it can become a link, an image, HTML or a heading; one line per
    paragraph."""
    s = str(text or "").replace("\r\n", "\n").replace("\r", "\n")
    s = _MD_SPECIAL.sub(r"\\\1", s)
    return "\n\n".join(p.strip() for p in s.split("\n") if p.strip())


# ---------------------------------------------------------------- the worker
class Library:
    def __init__(self, cfg: Config, db: DB, storage: Storage):
        self.cfg, self.db, self.storage = cfg, db, storage
        self.root = Path(cfg.library_dir) if cfg.library_dir else Path("/library")
        self.stop_event = threading.Event()
        self.wake = threading.Event()
        self.thread: Optional[threading.Thread] = None
        self.poll_s = 5.0
        self.problem: Optional[str] = None
        self.delay = 0.0
        self.retry_at = 0.0
        self.item_fail: Dict[str, Tuple[str, float, float]] = {}   # item id -> (reason, next try, delay)
        self.dirty: Dict[str, Tuple[float, float]] = {}            # day -> (first change, last change)
        self.day_fail: Dict[str, str] = {}                          # day -> content digest that could not be written
        self.seq: Optional[int] = None
        self.last_cleanup = 0.0
        self.status_written = False

    # ----- thread -----
    def start(self) -> None:
        self.thread = threading.Thread(target=self._run, name="library", daemon=True)
        self.thread.start()

    def stop(self) -> None:
        self.stop_event.set()
        self.wake.set()

    def _run(self) -> None:
        while not self.stop_event.is_set():
            try:
                pause = self.step()
            except Exception as e:  # never let the worker die; the rest of the bridge does not depend on it
                if self.stop_event.is_set():
                    return
                LOG.warning("library worker error type=%s", type(e).__name__)
                pause = 10.0
            self.wake.wait(max(0.05, pause))
            self.wake.clear()

    def step(self, now: Optional[float] = None) -> float:
        """One round: note what changed (database only), then copy, write day records and clean up.
        Returns how long to wait before the next round."""
        now = time.time() if now is None else now
        self._track(now)
        if now < self.retry_at:
            return min(self.retry_at - now, self.poll_s)
        try:
            self._check_root()
            self._copy_pending()
            self._place_crops(now)
            self._write_days(now)
            if now - self.last_cleanup >= CLEANUP_EVERY_S:
                self.last_cleanup = now
                self.cleanup(now)
        except LibraryProblem as p:
            self._set_problem(p.code, now)
            return self.delay
        self._clear_problem(now)
        due = [last + self.cfg.library_settle_s if now - first < self.cfg.library_max_wait_s else now
               for first, last in self.dirty.values()]
        return min(self.poll_s, max(0.5, min(due, default=now + self.poll_s) - now))

    # ----- problems -----
    def _set_problem(self, code: str, now: float) -> None:
        if code != self.problem:
            LOG.warning("library %s: %s; uploads, transcription and the bot go on as usual, copies are retried",
                        self.root, code)
            self.problem, self.delay = code, 0.0
            self._status({"problem": code, "since": now})
        self.delay = min(MAX_DELAY, max(10.0, self.delay * 2))
        self.retry_at = now + self.delay

    def _clear_problem(self, now: float) -> None:
        if self.problem:
            LOG.info("library %s is usable again (was: %s)", self.root, self.problem)
        if self.problem or not self.status_written:
            self._status({"problem": None, "since": now})
        self.problem, self.delay, self.retry_at = None, 0.0, 0.0

    def _status(self, st: Dict[str, Any]) -> None:
        try:
            self.db.meta_set("library_status", json.dumps(st))
            self.status_written = True
        except sqlite3.Error:
            pass

    def _check_root(self) -> None:
        try:
            st = os.stat(self.root)
        except OSError as e:
            raise LibraryProblem(classify(e)) from None
        if not stat.S_ISDIR(st.st_mode):
            raise LibraryProblem("missing")
        if not os.access(self.root, os.W_OK):
            raise LibraryProblem("not_writable")

    # ----- which days changed (database only) -----
    def _track(self, now: float) -> None:
        db = self.db
        marks = db.all("SELECT item_id FROM crop_marks LIMIT 1000")  # a crop was set, made or given up
        if marks:
            with db.tx() as c:
                c.executemany("DELETE FROM crop_marks WHERE item_id=?", [(m["item_id"],) for m in marks])
            for m in marks:
                self._dirty(self._item_days(m["item_id"]), now)
        rows = db.all("SELECT id, kind, created_at, received_at, group_id, part, registered FROM items "
                      "WHERE lib_day IS NULL LIMIT 1000")
        if rows:
            days = [(day_of(self._base_time(it)), it["id"]) for it in rows]
            with db.tx() as c:
                c.executemany("UPDATE items SET lib_day=? WHERE id=?", days)
            for it in rows:
                self._dirty(self._item_days(it["id"]), now)
        msgs = db.all("SELECT id, created_at, received FROM messages WHERE lib_day IS NULL LIMIT 1000")
        if msgs:
            days = [(day_of(message_time(m)), m["id"]) for m in msgs]
            with db.tx() as c:
                c.executemany("UPDATE messages SET lib_day=? WHERE id=?", days)
            self._dirty({d for d, _ in days}, now)
        oldest = db.one("SELECT MIN(seq) AS s FROM events")
        if self.seq is None or (oldest and oldest["s"] is not None and oldest["s"] > self.seq + 1):
            # first round after a start (or events pruned meanwhile): look at every day once
            self.seq = db.last_seq()
            days = {r["d"] for r in db.all("SELECT DISTINCT lib_day AS d FROM items UNION "
                                           "SELECT DISTINCT lib_day AS d FROM messages") if r["d"]}
            self._dirty(days, now, at_once=True)
            return
        while True:
            evs = db.events_after(self.seq, 500)
            if not evs:
                return
            for e in evs:
                self.seq = e["seq"]
                if e["type"] == "item":
                    self._dirty(self._item_days((e.get("item") or {}).get("id")), now)
                elif e["type"] == "message":
                    m = e.get("message") or {}
                    self._dirty(self._ref_days(m.get("reply_to") or m.get("id")), now)

    def _dirty(self, days: Iterable[Optional[str]], now: float, at_once: bool = False) -> None:
        for d in days:
            if not d:
                continue
            first, _ = self.dirty.get(d, (now, now))
            if at_once:
                first = now - self.cfg.library_max_wait_s
            self.dirty[d] = (first, now)

    def _ref_days(self, ref: Any) -> Set[str]:
        """Days that show event/message/item `ref` (a reply's reply_to, a message id or an item id)."""
        if not isinstance(ref, str):
            return set()
        days = {r["lib_day"] for r in self.db.all("SELECT lib_day FROM messages WHERE id=?", (ref,))}
        return {d for d in days if d} | self._item_days(ref)

    def _item_days(self, iid: Any) -> Set[str]:
        """Every day record an item can appear in: its own, its parent's, its clip's and its children's."""
        if not isinstance(iid, str):
            return set()
        db = self.db
        it = db.one("SELECT id, kind, lib_day, parent_id, group_id FROM items WHERE id=?", (iid,))
        if not it:
            return set()
        days = {it["lib_day"]}
        ids = {it["id"]}
        if it["parent_id"]:
            p = db.one("SELECT id, kind, lib_day, group_id FROM items WHERE id=?", (it["parent_id"],))
            if p:
                days.add(p["lib_day"])
                if p["kind"] == "video":
                    ids.add(p["id"])
                    it_group = p["group_id"] or p["id"]
                    days |= {r["lib_day"] for r in db.all("SELECT lib_day FROM items WHERE kind='video' AND "
                                                          "(group_id=? OR id=?)", (it_group, it_group))}
        if it["kind"] == "video":
            g = it["group_id"] or it["id"]
            days |= {r["lib_day"] for r in db.all("SELECT lib_day FROM items WHERE kind='video' AND (group_id=? OR id=?)",
                                                  (g, g))}
        days |= {r["lib_day"] for r in db.all("SELECT lib_day FROM items WHERE parent_id=?", (iid,))}
        days |= {r["lib_day"] for r in db.all("SELECT lib_day FROM messages WHERE item_id=?", (iid,))}
        days |= self._attached_days(it)
        return {d for d in days if d}

    def _attached_days(self, it: Dict[str, Any]) -> Set[str]:
        """Days of the chat messages a photo or clip is attached to (they link to its file)."""
        ids = attach.attached_as(self.db, it["parent_id"] if it["kind"] == "keyframe" and it["parent_id"] else it["id"])
        if not ids:
            return set()
        q = ",".join("?" * len(ids))
        return {r["lib_day"] for r in self.db.all(
            f"SELECT m.lib_day FROM message_attachments a JOIN messages m ON m.id=a.message_id WHERE a.item_id IN ({q})",
            tuple(ids)) if r["lib_day"]}

    def _base_time(self, it: Dict[str, Any]) -> datetime:
        """A clip's parts are named and filed after its first part (15-20-03_video.mp4, 15-20-03_video-2.mp4)."""
        if it["kind"] == "video" and it.get("group_id"):
            members = self.db.all("SELECT created_at, received_at, part, registered FROM items WHERE kind='video' "
                                  "AND (group_id=? OR id=?)", (it["group_id"], it["group_id"]))
            if members:
                first = min(members, key=lambda m: (m["part"] or 1, m["registered"]))
                return item_time(first)
        return item_time(it)

    # ----- copies -----
    def _copy_pending(self) -> None:
        rows = self.db.all(f"SELECT {COPY_COLS} FROM items WHERE stored=1 AND lib_at IS NULL AND local_gone IS NULL "
                           "AND kind IN ('recording','photo','video') ORDER BY stored_at, registered")
        deadline = time.monotonic() + COPY_BUDGET_S
        for it in rows:
            if self.stop_event.is_set():
                return
            fail = self.item_fail.get(it["id"])
            if fail and fail[1] > time.time():
                continue
            if time.monotonic() > deadline:
                self.wake.set()  # more to copy: come back right after this round
                return
            try:
                self.copy_item(it)
            except ItemProblem as p:
                self._item_failed(it, str(p))
            except LibraryProblem as p:
                if p.code == "error":  # maybe only this file: the others get the first try next round
                    self._item_failed(it, "write error in the library")
                raise
            except _Stopped:
                return

    def _item_failed(self, it: Dict[str, Any], reason: str) -> None:
        old = self.item_fail.get(it["id"])
        delay = ITEM_DELAY if not old else min(ITEM_MAX_DELAY, old[2] * 2)
        if not old or old[0] != reason:
            LOG.warning("library: item=%s kind=%s not copied: %s (retried later)", it["id"], it["kind"], reason)
        self.item_fail[it["id"]] = (reason, time.time() + delay, delay)

    def copy_item(self, it: Dict[str, Any]) -> str:
        """Copy one stored original into the library and note it on the item. Returns the library path."""
        try:
            src = self.storage.path(it["rel_path"])
            sst = os.stat(src)
        except StorageError:
            raise ItemProblem("bad stored path") from None
        except FileNotFoundError:
            raise ItemProblem("working copy is missing") from None
        except OSError as e:
            raise ItemProblem(f"working copy unreadable ({errno.errorcode.get(e.errno, e.errno)})") from None
        if sst.st_size != it["size_bytes"]:
            raise ItemProblem("working copy has the wrong size")
        try:
            free = shutil.disk_usage(self.root).free
        except OSError as e:
            raise LibraryProblem(classify(e)) from None
        if free < it["size_bytes"] + self.cfg.min_free_bytes:
            raise LibraryProblem("full")
        rel = it.get("lib_path")
        if rel and self._is_ours(rel, it):  # copied and renamed, but stopped before it was noted
            self._note(it, rel)
            return rel
        if not rel or os.path.lexists(self.root / rel):
            rel = self._claim(it)
        final = self.root / rel
        try:
            final.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        except OSError as e:
            raise LibraryProblem(classify(e)) from None
        tmp = final.parent / TMP_NAME
        try:
            self._write_copy(src, tmp, it)
            if os.path.lexists(final):  # appeared meanwhile: never overwrite anything in the library
                rel = self._claim(it)
                final = self.root / rel
            os.rename(tmp, final)
        except (LibraryProblem, ItemProblem, _Stopped):
            _empty(tmp)
            raise
        except OSError as e:
            _empty(tmp)
            raise LibraryProblem(classify(e)) from None
        _settle(final)
        self._note(it, rel)
        return rel

    def _write_copy(self, src: Path, tmp: Path, it: Dict[str, Any]) -> None:
        h = hashlib.sha256()
        try:
            fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        except OSError as e:
            raise LibraryProblem(classify(e)) from None
        try:
            try:
                f = open(src, "rb")
            except OSError:
                raise ItemProblem("working copy unreadable") from None
            with f:
                while True:
                    if self.stop_event.is_set():
                        raise _Stopped()
                    try:
                        b = f.read(PIECE)
                    except OSError:
                        raise ItemProblem("working copy unreadable") from None
                    if not b:
                        break
                    h.update(b)
                    view = memoryview(b)
                    while view:
                        try:
                            n = os.write(fd, view)
                        except OSError as e:
                            raise LibraryProblem(classify(e)) from None
                        if n <= 0:
                            raise LibraryProblem("full")
                        view = view[n:]
            try:
                os.fsync(fd)
            except OSError as e:
                raise LibraryProblem(classify(e)) from None
        finally:
            os.close(fd)
        if h.hexdigest() != it["sha256"]:
            raise ItemProblem("working copy does not match its SHA-256 (damaged on this Mac)")
        try:
            ok = os.stat(tmp).st_size == it["size_bytes"] and _sha256(tmp) == it["sha256"]
        except OSError as e:
            raise LibraryProblem(classify(e)) from None
        if not ok:
            raise LibraryProblem("error")

    def _is_ours(self, rel: str, it: Dict[str, Any]) -> bool:
        p = self.root / rel
        try:
            return p.is_file() and p.stat().st_size == it["size_bytes"] and _sha256(p) == it["sha256"]
        except OSError:
            return False

    def _claim(self, it: Dict[str, Any]) -> str:
        """The first free name: HH-MM-SS_kind.ext, then -2, -3 ... (part N of a clip starts at -N).
        Free = not noted for another item and nothing at that path in the library."""
        d = self._base_time(it)
        stem = f"{d:%Y}/{d:%Y-%m-%d}/{d:%H-%M-%S}_{it['kind']}"
        ext = lib_ext(it)
        start = it["part"] if it["kind"] == "video" and it.get("part") and it["part"] > 1 else 1
        for n in range(start, MAX_SUFFIX + 1):
            rel = f"{stem}{'' if n == 1 else f'-{n}'}.{ext}"
            if self.db.one("SELECT 1 AS x FROM items WHERE lib_path=? AND id<>?", (rel, it["id"])):
                continue
            try:
                if os.path.lexists(self.root / rel):
                    continue
            except OSError as e:
                raise LibraryProblem(classify(e)) from None
            self.db.exec("UPDATE items SET lib_path=? WHERE id=?", (rel, it["id"]))
            it["lib_path"] = rel
            return rel
        raise ItemProblem("no free file name")

    def _note(self, it: Dict[str, Any], rel: str) -> None:
        now = time.time()
        self.db.exec("UPDATE items SET lib_path=?, lib_at=? WHERE id=? AND lib_at IS NULL", (rel, now, it["id"]))
        self.item_fail.pop(it["id"], None)
        self._dirty(self._item_days(it["id"]), now)
        LOG.info("library: copied item=%s kind=%s bytes=%d to %s", it["id"], it["kind"], it["size_bytes"], rel)

    # ----- cropped copies -----
    def _place_crops(self, now: float) -> None:
        """Put each encoded crop (DATA_DIR/crops) next to its original. A crop whose original was moved, renamed
        or removed is given up with state source_gone; one that is no longer wanted with superseded."""
        rows = self.db.all("SELECT c.item_id, c.ckey, c.ratio, c.work, i.kind, i.lib_path AS orig, i.size_bytes, "
                           "i.crop_key FROM crops c JOIN items i ON i.id=c.item_id WHERE c.state='encoded' "
                           "ORDER BY c.requested LIMIT 20")
        work_dir = self.cfg.data_dir / "crops"
        for r in rows:
            if self.stop_event.is_set():
                return
            work = work_dir / posixpath.basename(r["work"] or "-")
            key = (r["item_id"], r["ckey"])
            if r["crop_key"] != r["ckey"]:
                self._crop_state(key, "superseded", work)
                continue
            if not work.is_file():
                self.db.exec("UPDATE crops SET state='pending', work=NULL WHERE item_id=? AND ckey=?", key)
                continue
            try:
                ost = os.stat(self.root / r["orig"])  # stat only: a synced original may be online-only
                ok = stat.S_ISREG(ost.st_mode) and ost.st_size == r["size_bytes"]
            except OSError:
                ok = False
            if not ok:
                LOG.warning("library: crop of item=%s not placed: the original is no longer where it was put",
                            r["item_id"])
                self._crop_state(key, "source_gone", work, "the original was moved, renamed or removed")
                continue
            rel = self._claim_crop(r)
            if rel is None:
                self._crop_state(key, "failed", work, "no free file name")
                continue
            final = self.root / rel
            tmp = final.parent / TMP_NAME
            size = work.stat().st_size
            digest = _sha256(work)
            try:
                try:
                    free = shutil.disk_usage(self.root).free
                except OSError as e:
                    raise LibraryProblem(classify(e)) from None
                if free < size + self.cfg.min_free_bytes:
                    raise LibraryProblem("full")
                self._write_copy(work, tmp, {"sha256": digest, "size_bytes": size})
                if os.path.lexists(final):  # appeared meanwhile: never overwrite; the next round picks another
                    _empty(tmp)
                    continue
                os.rename(tmp, final)
            except ItemProblem:
                _empty(tmp)
                self._crop_state(key, "failed", work, "the encoded file could not be read back")
                continue
            except _Stopped:
                _empty(tmp)
                return
            except LibraryProblem:
                _empty(tmp)
                raise
            except OSError as e:
                _empty(tmp)
                raise LibraryProblem(classify(e)) from None
            _settle(final)
            self.db.exec("UPDATE crops SET state='done', lib_path=?, done=?, work=NULL, error=NULL WHERE item_id=? "
                         "AND ckey=?", (rel, now, *key))
            try:
                work.unlink()
            except OSError:
                pass
            self._dirty(self._item_days(r["item_id"]), now)
            LOG.info("library: crop of item=%s (%s) put at %s", r["item_id"], r["ratio"], rel)

    def _crop_state(self, key: Tuple[str, str], state: str, work: Path, error: Optional[str] = None) -> None:
        self.db.exec("UPDATE crops SET state=?, work=NULL, error=? WHERE item_id=? AND ckey=?", (state, error, *key))
        try:
            work.unlink()
        except OSError:
            pass
        self._dirty(self._item_days(key[0]), time.time())

    def _claim_crop(self, r: Dict[str, Any]) -> Optional[str]:
        """Next to the original: <its name>_1x1.jpg, then _1x1-2, _1x1-3 ... (free = no file there, not noted)."""
        folder, base = posixpath.split(r["orig"])
        stem = posixpath.splitext(base)[0]
        ext = "jpg" if r["kind"] == "photo" else "mp4"
        tag = SUFFIX.get(r["ratio"], "crop")
        for n in range(1, MAX_SUFFIX + 1):
            rel = posixpath.join(folder, f"{stem}_{tag}{'' if n == 1 else f'-{n}'}.{ext}")
            if self.db.one("SELECT 1 AS x FROM crops WHERE lib_path=?", (rel,)) or \
                    self.db.one("SELECT 1 AS x FROM items WHERE lib_path=?", (rel,)):
                continue
            try:
                if os.path.lexists(self.root / rel):
                    continue
            except OSError as e:
                raise LibraryProblem(classify(e)) from None
            return rel
        return None

    # ----- day records -----
    def _write_days(self, now: float) -> None:
        for day in sorted(self.dirty):
            if self.stop_event.is_set():
                return
            first, last = self.dirty[day]
            if now - last < self.cfg.library_settle_s and now - first < self.cfg.library_max_wait_s:
                continue
            if self._day_waits_for_copies(day):
                continue  # an unfinished day is never written half: its copies come first
            content = build_day(self.db, self.cfg, day)
            if content is None:
                self.dirty.pop(day, None)
                continue
            digest = hashlib.sha256(content.encode("utf-8")).hexdigest()
            prev = self.db.one("SELECT digest FROM library_days WHERE day=?", (day,))
            if (not prev or prev["digest"] != digest) and self.day_fail.get(day) != digest:
                try:
                    self._write_record(day, content)
                except LibraryProblem as p:
                    if p.code != "error":
                        raise  # missing, full, not writable: the whole library waits
                    # something odd at this one path (say, a folder named like the record): the rest goes on
                    LOG.warning("library: day record %s not written (tried again when the day changes)", day)
                    self.day_fail[day] = digest
                    self.dirty.pop(day, None)
                    continue
                self.day_fail.pop(day, None)
                self.db.exec("INSERT INTO library_days(day, digest, written) VALUES(?,?,?) ON CONFLICT(day) "
                             "DO UPDATE SET digest=excluded.digest, written=excluded.written", (day, digest, now))
                LOG.info("library: day record %s written (%d chars)", day, len(content))
            if self.dirty.get(day) == (first, last):
                self.dirty.pop(day, None)

    def _day_waits_for_copies(self, day: str) -> bool:
        for r in self.db.all("SELECT id FROM items WHERE lib_day=? AND stored=1 AND lib_at IS NULL AND local_gone "
                             "IS NULL AND kind IN ('recording','photo','video')", (day,)):
            fail = self.item_fail.get(r["id"])
            if not fail:
                return True
        return False

    def _write_record(self, day: str, content: str) -> None:
        final = self.root / record_rel(day)
        tmp = final.parent / TMP_NAME
        try:
            final.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
            fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            try:
                data = memoryview(content.encode("utf-8"))
                while data:
                    n = os.write(fd, data)
                    if n <= 0:
                        raise LibraryProblem("full")
                    data = data[n:]
                os.fsync(fd)
            finally:
                os.close(fd)
            os.rename(tmp, final)
        except OSError as e:
            _empty(tmp)
            raise LibraryProblem(classify(e)) from None
        except LibraryProblem:
            _empty(tmp)
            raise
        _settle(final)

    # ----- local clean-up (the only deletion anywhere) -----
    def refusal(self, it: Dict[str, Any], now: Optional[float] = None) -> Optional[str]:
        """Why this item's working copy must stay; None = it may be removed (docs/storage.md step 5)."""
        now = time.time() if now is None else now
        keep = self.cfg.local_keep_days
        if not keep or keep <= 0:
            return "R1_LOCAL_KEEP_DAYS is 0"
        if it["kind"] not in COPY_KINDS:
            return f"{it['kind']} is never copied to the library"
        if not it["stored"] or it.get("local_gone"):
            return "no working copy"
        if it.get("store_only"):  # never sent on its own: finished once stored (a clip: transcribed)
            if it["kind"] == "video" and it["state"] not in ("transcribed",) + FINISHED:
                return "not finished"
            sent = [it.get("stored_at") or now]
        else:
            if it["state"] not in FINISHED:
                return "not finished"
            d = self.db.one("SELECT status, delivered FROM deliveries WHERE id=?", (it.get("delivery_id") or "",))
            if not d or d["status"] != "delivered" or not d["delivered"]:
                return "not finished"
            sent = [it.get("stored_at") or now, d["delivered"]]
        if not it.get("lib_at") or not it.get("lib_path"):
            return "not copied to the library"
        ids = attach.attached_as(self.db, it["id"])  # the bot may look at an attached photo until it is this old
        if ids:
            q = ",".join("?" * len(ids))
            for r in self.db.all(f"SELECT d.status, d.delivered FROM message_attachments a JOIN messages m ON "
                                 f"m.id=a.message_id LEFT JOIN deliveries d ON d.id=m.id WHERE a.item_id IN ({q})",
                                 tuple(ids)):
                if r["status"] != "delivered" or not r["delivered"]:
                    return "attached to a chat message that is not sent yet"
                sent.append(r["delivered"])
        if max(sent) > now - keep * 86400:
            return "younger than R1_LOCAL_KEEP_DAYS"
        try:
            if not stat.S_ISDIR(os.stat(self.root).st_mode):
                return "library missing"
        except OSError:
            return "library missing"
        try:
            st = os.stat(self.root / it["lib_path"])  # stat only: a synced file may be online-only
        except OSError:
            return "library file missing"
        if not stat.S_ISREG(st.st_mode):
            return "library file missing"
        if st.st_size != it["size_bytes"]:
            return "library file has the wrong size"
        return None

    def cleanup(self, now: Optional[float] = None) -> int:
        now = time.time() if now is None else now
        if not self.cfg.local_keep_days or self.cfg.local_keep_days <= 0:
            return 0
        rows = self.db.all(f"SELECT {COPY_COLS} FROM items WHERE stored=1 AND local_gone IS NULL AND lib_at IS NOT "
                           "NULL AND (state IN ('forwarded','replied') OR store_only=1) AND stored_at < ? ORDER BY stored_at",
                           (now - self.cfg.local_keep_days * 86400,))
        removed = 0
        for it in rows:
            if self.stop_event.is_set() or self.refusal(it, now):
                continue
            try:
                self.storage.path(it["rel_path"]).unlink(missing_ok=True)
            except (OSError, StorageError) as e:
                LOG.warning("local clean-up: item=%s not removed type=%s", it["id"], type(e).__name__)
                continue
            self.db.exec("UPDATE items SET local_gone=? WHERE id=?", (now, it["id"]))
            removed += 1
        if removed:
            LOG.info("local clean-up: removed %d working copies older than %g days (all of them are in the library)",
                     removed, self.cfg.local_keep_days)
        return removed


def _sha256(p: Path) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        while True:
            b = f.read(PIECE)
            if not b:
                return h.hexdigest()
            h.update(b)


def _empty(tmp: Path) -> None:
    """A failed attempt leaves our own temporary file empty (it is reused next time), never deleted."""
    try:
        with open(tmp, "r+b") as f:
            f.truncate(0)
    except OSError:
        pass


def _settle(final: Path) -> None:
    """chmod and directory fsync; a folder that does not support them is fine."""
    try:
        os.chmod(final, 0o600)
    except OSError:
        pass
    try:
        dfd = os.open(final.parent, os.O_RDONLY)
        try:
            os.fsync(dfd)
        finally:
            os.close(dfd)
    except OSError:
        pass


# ---------------------------------------------------------------- the day record
def _link(rel: Optional[str], day: str) -> Optional[str]:
    return posixpath.relpath(rel, posixpath.dirname(record_rel(day))) if rel else None


def _status_text(it: Dict[str, Any], what: str) -> str:
    if it["state"] in ("stored", "transcribing"):
        return "(transcribing)"
    if it.get("asr_note"):
        return f"({what} could not be transcribed: {md(it['asr_note'])})"
    text = (it.get("transcript") if it["kind"] == "recording" else None) or it.get("asr_text") or ""
    return md(text) if text.strip() else "(no speech recognised)"


def build_day(db: DB, cfg: Config, day: str) -> Optional[str]:
    """The Markdown record of one day, from the database only (deterministic: same data, same text).
    None when the day has nothing to show."""
    sections: List[Tuple[Tuple[Any, ...], List[str]]] = []

    def get(iid: Optional[str]) -> Optional[Dict[str, Any]]:
        return db.one(f"SELECT {LIBRARY_COLS} FROM items WHERE id=?", (iid,)) if iid else None

    def bot_name(bot_id: str) -> str:
        b = cfg.bot(bot_id) or (cfg.default_bot() if cfg.bots else None)
        return b.name if b else bot_id

    def answers(event_ids: Iterable[Optional[str]]) -> List[str]:
        ids = sorted({e for e in event_ids if e})
        if not ids:
            return []
        q = ",".join("?" * len(ids))
        rows = db.all(f"SELECT r.text, r.bot_id FROM replies r JOIN deliveries d ON d.id=r.event_id "
                      f"WHERE r.event_id IN ({q}) AND d.type<>'bridge_test' ORDER BY r.created, r.msg_id", tuple(ids))
        return [f"**{md(bot_name(r['bot_id']))}:** {md(r['text'])}" for r in rows]

    def file_line(it: Dict[str, Any], label: str) -> str:
        if it.get("lib_at") and it.get("lib_path"):
            name = posixpath.basename(it["lib_path"])
            return f"{label}: [{name}]({_link(it['lib_path'], day)})"
        return f"{label}: (not in the library yet)"

    def photo_lines(photos: List[Dict[str, Any]], noun: str = "photo") -> Tuple[List[str], List[Optional[str]]]:
        photos = sorted(photos, key=lambda a: (a["photo_no"] is None, a["photo_no"] or 0, a["offset_ms"] is None,
                                               a["offset_ms"] or 0, a["registered"]))
        out, events = [], []
        for n, p in enumerate(photos, 1):
            no = p["photo_no"] or n
            label = f"{noun} {no} @ {fmt_offset(p['offset_ms'])}" if p["offset_ms"] is not None else f"{noun} {no}"
            if p.get("lib_at") and p.get("lib_path"):
                out.append(f"![{label}]({_link(p['lib_path'], day)})")
            else:
                out.append(f"({label} not in the library yet)")
            out += crop_line(p)
            events.append(p["delivery_id"])
        return out, events

    def children(parent_ids: List[str]) -> List[Dict[str, Any]]:
        q = ",".join("?" * len(parent_ids))
        return db.all(f"SELECT {LIBRARY_COLS} FROM items WHERE parent_id IN ({q}) AND kind='photo' AND stored=1",
                      tuple(parent_ids))

    def short(it_or_id: Any) -> str:
        return str(it_or_id)[:8]

    def crop_line(it: Dict[str, Any]) -> List[str]:
        """The crop the R1 shows now, once its file is in the library."""
        k = it.get("crop_key")
        if not k or k == "original":
            return []
        c = db.one("SELECT ratio, lib_path FROM crops WHERE item_id=? AND ckey=? AND state='done'", (it["id"], k))
        if not c or not c["lib_path"]:
            return []
        return [f"crop {c['ratio']}: [{posixpath.basename(c['lib_path'])}]({_link(c['lib_path'], day)})"]

    def attachment_lines(atts: List[Dict[str, Any]]) -> List[str]:
        """The photos and clips attached to a question, as links to the files already in the library."""
        out: List[str] = []
        for a in atts:
            it = get(a["item_id"])
            if not it:
                continue
            n = a["n"]
            if it["kind"] == "photo":
                if it.get("lib_at") and it.get("lib_path"):
                    out.append(f"![photo {n}]({_link(it['lib_path'], day)})")
                else:
                    out.append(f"(photo {n} not in the library yet)")
                out += crop_line(it)
                continue
            g = it["group_id"] or it["id"]
            members = db.all(f"SELECT {LIBRARY_COLS} FROM items WHERE kind='video' AND (group_id=? OR id=?)", (g, g))
            parts = sorted([p for p in members if p["stored"]] or [it], key=lambda p: (p["part"] or 1, p["registered"]))
            multi = len(parts) > 1 or max([p["parts"] or 1 for p in members] + [1]) > 1
            for p in parts:
                out.append(file_line(p, f"clip {n}" + (f" · part {p['part'] or 1}" if multi else "")))
                out += crop_line(p)
        return out

    items = db.all(f"SELECT {LIBRARY_COLS} FROM items WHERE lib_day=? AND stored=1", (day,))
    done_groups: Set[str] = set()
    for it in items:
        t = item_time(it)
        if it["kind"] == "recording":
            head = f"## {t:%H:%M} Recording" + (f" · {fmt_duration(it['duration_ms'])}" if it["duration_ms"] else "")
            eid = it["delivery_id"] or it["id"]
            lines = [f"{head} · {short(eid)}", file_line(it, "Recording file"), _status_text(it, "this recording")]
            pics, pic_events = photo_lines(children([it["id"]]))
            lines += pics
            lines += answers([eid, it["id"]] + pic_events)
            sections.append(((t, 0, it["registered"], it["id"]), lines))
        elif it["kind"] == "photo":
            parent = get(it["parent_id"])
            if parent and parent["stored"] and parent["kind"] in ("recording", "video"):
                continue  # shown under its recording or clip
            lens = LENS.get(it["lens"] or "")
            eid = it["delivery_id"] or it["id"]
            lines = [f"## {t:%H:%M} Photo" + (f" · {lens}" if lens else "") + f" · {short(eid)}"]
            if it.get("lib_at") and it.get("lib_path"):
                lines.append(f"![photo]({_link(it['lib_path'], day)})")
            else:
                lines.append("(photo not in the library yet)")
            lines += crop_line(it)
            if it["parent_id"] and (parent is None or parent["kind"] in ("recording", "video")):
                lines.append("(its recording or video has not arrived yet)")
            lines += answers([eid, it["id"]])
            sections.append(((t, 1, it["registered"], it["id"]), lines))
        elif it["kind"] == "video":
            g = it["group_id"] or it["id"]
            if g in done_groups:
                continue
            done_groups.add(g)
            members = db.all(f"SELECT {LIBRARY_COLS} FROM items WHERE kind='video' AND (group_id=? OR id=?)", (g, g))
            parts = sorted([m for m in members if m["stored"]], key=lambda m: (m["part"] or 1, m["registered"]))
            anchor = parts[0]
            if anchor["lib_day"] != day:
                continue  # the clip is shown on the day of its first part
            t = item_time(anchor)
            expected = max([m["parts"] or 1 for m in members] + [1])
            multi = len(parts) > 1 or expected > 1
            total = sum(p["duration_ms"] or 0 for p in parts)
            eid = anchor["delivery_id"] or anchor["id"]
            head = f"## {t:%H:%M} Video" + (f" · {expected} parts" if multi else "") + \
                   (f" · {fmt_duration(total)}" if total else "")
            lines = [f"{head} · {short(eid)}"]
            for p in parts:
                lens = LENS.get(p["lens"] or "")
                label = (f"part {p['part'] or 1}" + (f" · {lens}" if lens else "")) if multi else \
                    ("Video file" + (f" ({lens})" if lens else ""))
                lines.append(file_line(p, label))
                lines += crop_line(p)
            for p in parts:
                if multi:
                    lens = LENS.get(p["lens"] or "")
                    lines.append(f"**Part {p['part'] or 1}" + (f" · {lens}" if lens else "") + "**")
                lines.append(_status_text(p, "this part"))
            have = {p["part"] or 1 for p in parts}
            missing = [str(i) for i in range(1, expected + 1) if i not in have]
            if missing:
                lines.append(f"(part {', '.join(missing)} not received yet)")
            pics, pic_events = photo_lines(children([p["id"] for p in parts]))
            lines += pics
            lines += answers([p["delivery_id"] for p in parts] + [p["id"] for p in parts] + pic_events)
            sections.append(((t, 2, anchor["registered"], anchor["id"]), lines))
    for m in db.all("SELECT id, bot_id, created_at, received, text, item_id, status FROM messages WHERE lib_day=?",
                    (day,)):
        t = message_time(m)
        voice = get(m["item_id"]) if m["item_id"] else None
        is_voice = bool(voice and voice["kind"] == "voice")
        atts = db.all("SELECT n, item_id FROM message_attachments WHERE message_id=? ORDER BY n", (m["id"],))
        if m["text"]:
            said = md(m["text"])
        elif m["status"] == "waiting_voice" or (m["status"] == "waiting_attach" and m["item_id"] and m["text"] is None):
            said = "(voice still being transcribed)"
        elif m["status"] == "failed" or (m["item_id"] and atts and not voice):
            said = "(this voice message never reached the bridge)"
        elif voice and voice.get("asr_note"):
            said = f"(voice not transcribed: {md(voice['asr_note'])})"
        elif atts and not m["item_id"]:
            said = "(pictures only)"
        else:
            said = "(no speech recognised)"
        lines = [f"## {t:%H:%M} Question" + (" (voice)" if is_voice else "") + f" · {short(m['id'])}", f"**Me:** {said}"]
        lines += attachment_lines(atts)
        lines += answers([m["id"]])
        sections.append(((t, 3, m["received"], m["id"]), lines))
    if not sections:
        return None
    d0 = datetime.strptime(day, "%Y-%m-%d")
    out = [HEADER, "", f"# {day} {WEEKDAYS[d0.weekday()]}"]
    for _, lines in sorted(sections, key=lambda s: s[0]):
        out.append("")
        out.append("\n\n".join(lines))
    return "\n".join(out) + "\n"


# ---------------------------------------------------------------- --doctor
def doctor_report(cfg: Config, timeout: float = 5.0) -> List[Tuple[str, str, str]]:
    """(level, what, fix) lines for --doctor: the library folder, the copy queue and the clean-up rules.
    The folder is looked at in a helper thread, so a hanging synced folder cannot hang the doctor."""
    out: List[Tuple[str, str, str]] = []
    root = Path(cfg.library_dir) if cfg.library_dir else None
    if root is None:
        return out
    result: Dict[str, Any] = {}

    def look() -> None:
        try:
            st = os.stat(root)
            if not stat.S_ISDIR(st.st_mode):
                result["state"] = "missing"
            elif not os.access(root, os.W_OK):
                result["state"] = "not_writable"
            else:
                result["state"] = "ok"
                result["free"] = shutil.disk_usage(root).free
        except OSError as e:
            result["state"] = classify(e)

    th = threading.Thread(target=look, daemon=True)
    th.start()
    th.join(timeout)
    where = f"library {root} (R1_LIBRARY_DIR in .env on the host)"
    state = result.get("state") if not th.is_alive() else "hang"
    if state == "hang":
        out.append(("warn", f"{where} did not answer within {timeout:.0f} s",
                    "a sync app may be stuck; the bridge keeps working and copying retries by itself"))
    elif state == "missing":
        out.append(("warn", f"{where} does not exist",
                    "set R1_LIBRARY_DIR in .env (put the whole path in double quotes if it has spaces or apostrophes), "
                    "then docker compose up -d; everything works meanwhile and is copied into the library later"))
    elif state == "not_writable":
        out.append(("warn", f"{where} is not writable",
                    "check that you own the folder (BRIDGE_UID/BRIDGE_GID are id -u / id -g), that Docker Desktop's file "
                    "sharing includes it, and that docker-compose.yml does not mount it read-only"))
    elif state in ("full", "error"):
        out.append(("warn", f"{where}: {PROBLEMS[state]}", "see the library line in docker compose logs"))
    else:
        gb = result.get("free", 0) / 1024 ** 3
        level = "ok" if result.get("free", 0) >= cfg.min_free_bytes * 2 else "warn"
        out.append((level, f"{where} is writable, {gb:.1f} GB free",
                    "" if level == "ok" else "copying pauses while space is short (uploads still come in) and "
                    "resumes once disk space is freed"))
    path = cfg.data_dir / "r1-bridge.sqlite3"
    if path.exists():
        try:
            conn = sqlite3.connect(f"file:{path}?mode=ro", uri=True, timeout=5)
            try:
                conn.row_factory = sqlite3.Row
                kinds = "('recording','photo','video')"
                done = conn.execute(f"SELECT COUNT(*) FROM items WHERE kind IN {kinds} AND lib_at IS NOT NULL").fetchone()[0]
                waiting = conn.execute(f"SELECT COUNT(*) FROM items WHERE kind IN {kinds} AND stored=1 AND lib_at IS NULL "
                                       "AND local_gone IS NULL").fetchone()[0]
                gone = conn.execute("SELECT COUNT(*) FROM items WHERE local_gone IS NOT NULL").fetchone()[0]
                row = conn.execute("SELECT v FROM meta WHERE k='library_status'").fetchone()
            finally:
                conn.close()
            line = f"{done} file(s) in the library, {waiting} waiting to be copied; {gone} local working copies removed"
            st = json.loads(row[0]) if row else {}
            if st.get("problem"):
                since = datetime.fromtimestamp(st.get("since") or 0, tz()).strftime("%m-%d %H:%M")
                out.append(("warn", f"{line}. Copying paused since {since}: {PROBLEMS.get(st['problem'], st['problem'])}",
                            "it resumes by itself once the problem is fixed, no restart needed"))
            else:
                out.append(("ok", line, ""))
        except (sqlite3.Error, ValueError):
            out.append(("warn", "the database has no library columns yet", "start the bridge once with this version: it upgrades "
                        "the database by itself (it only adds columns, old data is kept)"))
    keep = cfg.local_keep_days
    keep_text = ("local working copies are never removed (R1_LOCAL_KEEP_DAYS=0)" if not keep else
                     f"local working copies that are done, copied into the library and still there are removed after "
                     f"{keep:g} days")
    out.append(("ok", f"{keep_text}; the agent can read events of the last {cfg.history_days:g} days", ""))
    return out
