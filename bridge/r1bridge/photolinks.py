"""Photo links (protocol 6.3): a short-lived download address for the JPEG a get_r1_photo call returned.

Some bot platforms hand the bot only the text of a tool result and drop the image; the bot can still
download a file with its own computer. Each link serves exactly the bytes that one call returned
(the output of egress.shareable_jpeg), from memory: it lives TTL_S seconds, allows MAX_USES completed
downloads and MAX_STARTS started ones (finished or not), and at most MAX_LINKS exist (a new one drops
the oldest). Nothing is written to disk or to the database, so a restart ends every link.

A link is found by the SHA-256 of the presented token; the raw token is never kept (nor logged), so this
store holds nothing that could be turned back into a working address.
"""
from __future__ import annotations

import base64
import hashlib
import secrets
import threading
import time
from collections import OrderedDict
from typing import Callable, Optional

TTL_S = 600.0      # a link lives 10 minutes ...
MAX_USES = 3       # ... and allows 3 completed downloads
MAX_STARTS = 10    # ... out of at most 10 started ones, finished or not
MAX_LINKS = 32     # at most this many at once; making another drops the oldest
TOKEN_BYTES = 32   # URL-safe base64 without padding: 43 characters


class Link:
    """One link: the JPEG and what the log needs. `pending` downloads are reserved but not finished yet;
    `started` counts every download that was let through, finished or not."""
    __slots__ = ("data", "event_id", "n", "created", "done", "pending", "started")

    def __init__(self, data: bytes, event_id: str, n: int, created: float):
        self.data, self.event_id, self.n, self.created = data, event_id, n, created
        self.done = self.pending = self.started = 0


def new_token() -> str:
    return base64.urlsafe_b64encode(secrets.token_bytes(TOKEN_BYTES)).rstrip(b"=").decode("ascii")


def _key(token: str) -> bytes:
    return hashlib.sha256(token.encode("utf-8", "replace")).digest()


class PhotoLinks:
    """Thread-safe link store. `clock` is injectable so tests need not sleep."""

    def __init__(self, clock: Callable[[], float] = time.monotonic):
        self.clock = clock
        self._lock = threading.Lock()
        self._links: "OrderedDict[bytes, Link]" = OrderedDict()  # oldest first

    def __len__(self) -> int:
        with self._lock:
            self._purge(self.clock())
            return len(self._links)

    def _purge(self, now: float) -> None:
        # all links live equally long, so the expired ones are always at the front
        while self._links:
            link = next(iter(self._links.values()))
            if now - link.created < TTL_S:
                return
            self._links.popitem(last=False)

    def make(self, data: bytes, event_id: str, n: int) -> str:
        """A new link to these bytes; returns its token (the caller builds the address and forgets it)."""
        token = new_token()
        with self._lock:
            now = self.clock()
            self._purge(now)
            self._links[_key(token)] = Link(bytes(data), event_id, n, now)
            while len(self._links) > MAX_LINKS:
                self._links.popitem(last=False)
        return token

    def checkout(self, token: str) -> Optional[Link]:
        """Reserve one download. None = unknown, expired or used up (the caller cannot tell which).

        A reservation keeps concurrent downloads from going past MAX_USES; `finish` counts it or gives it back.
        Every reservation is a start, and after MAX_STARTS starts the link is used up however many completed,
        so downloads that never finish cannot be started again and again."""
        with self._lock:
            self._purge(self.clock())
            link = self._links.get(_key(token))
            if link is None or link.done + link.pending >= MAX_USES or link.started >= MAX_STARTS:
                return None
            link.pending += 1
            link.started += 1
            return link

    def finish(self, token: str, link: Link, written: bool) -> int:
        """End a download. Only one that was fully written counts. Returns the downloads left."""
        with self._lock:
            link.pending -= 1
            if written:
                link.done += 1
            if link.done >= MAX_USES or (link.started >= MAX_STARTS and not link.pending):
                k = _key(token)
                if self._links.get(k) is link:
                    del self._links[k]
            return MAX_USES - link.done
