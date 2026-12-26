"""Media files under DATA_DIR/media/YYYY/MM/DD/. Paths are built only from server values.

The client's id never becomes part of a path: the file name is a server-side
random hex string, the folder is the server's receive date, and the extension
comes from a fixed table keyed by the (validated) kind and mime.
"""
from __future__ import annotations

import errno
import hashlib
import os
import re
import secrets
import shutil
from datetime import datetime
from pathlib import Path
from typing import BinaryIO, Optional

from .util import tz

READ_PIECE = 64 * 1024
REL_RE = re.compile(r"^\d{4}/\d{2}/\d{2}/[a-z]{3,10}-[0-9a-f]{32}\.(aac|mp4|jpg|png|bin)$")

_EXT = {
    ("recording", None): "aac", ("voice", None): "aac", ("video", None): "mp4",
    ("photo", None): "jpg", ("keyframe", None): "jpg",
    ("photo", "image/png"): "png", ("keyframe", "image/png"): "png",
}
_PREFIX = {"recording": "recording", "voice": "voice", "video": "video", "photo": "photo", "keyframe": "keyframe"}


class StorageError(Exception):
    pass


class DiskFull(StorageError):
    pass


class ClientGone(StorageError):
    pass


_os_write = os.write  # indirection so tests can simulate short writes
_DISK_FULL = {errno.ENOSPC, getattr(errno, "EDQUOT", errno.ENOSPC), getattr(errno, "EFBIG", errno.ENOSPC)}


def _write_all(fd: int, data: bytes) -> None:
    """os.write until every byte is written; never acknowledge bytes that did not reach the file."""
    view = memoryview(data)
    while view:
        try:
            n = _os_write(fd, view)
        except OSError as e:
            if e.errno in _DISK_FULL:
                raise DiskFull("disk full") from None
            raise StorageError(f"write failed ({errno.errorcode.get(e.errno, e.errno)})") from None
        if n <= 0:
            raise DiskFull("write made no progress")
        view = view[n:]


class Storage:
    def __init__(self, data_dir: Path):
        self.root = (data_dir / "media").resolve()
        self.root.mkdir(parents=True, exist_ok=True)

    def new_rel_path(self, kind: str, mime: Optional[str]) -> str:
        ext = _EXT.get((kind, mime)) or _EXT.get((kind, None)) or "bin"
        prefix = _PREFIX.get(kind, "item")
        day = datetime.now(tz()).strftime("%Y/%m/%d")
        return f"{day}/{prefix}-{secrets.token_hex(16)}.{ext}"

    def path(self, rel: str) -> Path:
        if not isinstance(rel, str) or not REL_RE.fullmatch(rel):
            raise StorageError("bad stored path")
        p = (self.root / rel).resolve()
        if not p.is_relative_to(self.root):
            raise StorageError("path escapes media root")
        return p

    def part_path(self, rel: str) -> Path:
        p = self.path(rel)
        return p.with_name(p.name + ".part")

    def free_bytes(self) -> int:
        try:
            return shutil.disk_usage(self.root).free
        except OSError:
            return 0

    # ----- upload -----
    def write_chunk(self, rel: str, first: int, length: int, src: BinaryIO) -> int:
        """Append exactly `length` bytes at offset `first`; fsync; return the new size.

        Streams in 64 KiB pieces. If the client disconnects or sends fewer bytes,
        the partial chunk is cut off again so only complete chunks count. A short
        write (os.write may write less than asked, e.g. when the disk fills up) is
        continued until the whole piece is on disk; a write that makes no progress
        counts as a full disk. The size is checked after fsync, so a chunk is only
        acknowledged when every byte of it is on disk.
        """
        part = self.part_path(rel)
        part.parent.mkdir(parents=True, exist_ok=True)
        fd = os.open(part, os.O_RDWR | os.O_CREAT, 0o600)
        try:
            os.ftruncate(fd, first)  # drop any tail beyond what was acknowledged
            os.lseek(fd, first, os.SEEK_SET)
            left = length
            try:
                while left > 0:
                    try:
                        buf = src.read(min(READ_PIECE, left))
                    except (OSError, ValueError) as e:  # socket timeout / reset while reading the body
                        raise ClientGone(type(e).__name__) from None
                    if not buf:
                        raise ClientGone("client sent fewer bytes than Content-Length")
                    _write_all(fd, buf)
                    left -= len(buf)
                os.fsync(fd)
                size = os.fstat(fd).st_size
                if size != first + length:
                    raise StorageError(f"chunk not fully on disk ({size - first} of {length} bytes)")
            except BaseException:
                try:
                    os.ftruncate(fd, first)
                except OSError:
                    pass
                raise
            return first + length
        finally:
            os.close(fd)

    def reset(self, rel: str) -> None:
        part = self.part_path(rel)
        try:
            with open(part, "r+b") as f:
                f.truncate(0)
                os.fsync(f.fileno())
        except FileNotFoundError:
            pass

    def sha256_of(self, p: Path) -> str:
        h = hashlib.sha256()
        with p.open("rb") as f:
            while True:
                b = f.read(1024 * 1024)
                if not b:
                    break
                h.update(b)
        return h.hexdigest()

    def finalize(self, rel: str) -> None:
        """fsync the data, move .part to the final name, fsync the folder."""
        part, final = self.part_path(rel), self.path(rel)
        with open(part, "rb") as f:
            os.fsync(f.fileno())
        os.replace(part, final)
        os.chmod(final, 0o600)
        dfd = os.open(final.parent, os.O_RDONLY)
        try:
            os.fsync(dfd)
        finally:
            os.close(dfd)

    def size_on_disk(self, rel: str) -> int:
        try:
            return self.part_path(rel).stat().st_size
        except FileNotFoundError:
            return 0

    def truncate_part(self, rel: str, size: int) -> None:
        part = self.part_path(rel)
        if part.exists() and part.stat().st_size > size:
            with open(part, "r+b") as f:
                f.truncate(size)
                os.fsync(f.fileno())

    def final_exists(self, rel: str) -> bool:
        return self.path(rel).exists()
