"""Optional extra source restriction for the MCP listener (R1_MCP_IP_CHECK=on; off by default): /mcp then
accepts calls only from the address ranges Cursor publishes for its cloud agents. It is NOT a Grok-specific
list, and it is not verified to cover the addresses a Grok bot (or any other agent) calls from: if your agent's
calls get 401 with the right token, turn it off. The token is the real protection either way.

The list is every range under `cloudAgents` and `gitEgressProxy` in egress.CURSOR_IPS_URL. It is fetched at
start and every 24 h; the last good copy is kept in DATA_DIR and used when a fetch
fails. With no list at all, every caller is refused. The caller's address is the one
X-Forwarded-For value that tailscaled (Funnel) sets; the listener itself only binds
to 127.0.0.1 on the host, so nothing else can set that header.
"""
from __future__ import annotations

import ipaddress
import json
import logging
import os
import threading
import time
from pathlib import Path
from typing import Callable, List, Optional, Tuple, Union

from . import egress

LOG = logging.getLogger("r1-bridge.ipallow")

CACHE_NAME = "allowlist-ips.json"
REFRESH_S = 24 * 3600
RETRY_S = 600          # after a failed fetch, and the minimum gap for an early refresh
MIN_PREFIX = 16        # a list with anything broader than /16 is refused as a whole
Net = Union[ipaddress.IPv4Network, ipaddress.IPv6Network]


class BadList(Exception):
    pass


def parse_list(raw: bytes) -> List[Net]:
    """Strict: {"version":1, "cloudAgents": {region: ["a.b.c.d/nn", ...]}, "gitEgressProxy": [...]}."""
    try:
        obj = json.loads(raw)
    except (ValueError, RecursionError):
        raise BadList("not JSON") from None
    if not isinstance(obj, dict) or obj.get("version") != 1 or not isinstance(obj.get("cloudAgents"), dict):
        raise BadList("unexpected shape")
    nets: List[Net] = []
    groups = {f"cloudAgents.{k}": v for k, v in obj["cloudAgents"].items()}
    groups["gitEgressProxy"] = obj.get("gitEgressProxy", [])
    for group, ranges in groups.items():
        if not isinstance(ranges, list):
            raise BadList(f"{group} is not a list")
        for r in ranges:
            try:
                if not isinstance(r, str):
                    raise TypeError
                n = ipaddress.ip_network(r, strict=True)
            except (TypeError, ValueError):
                raise BadList("a range does not parse") from None
            if n.prefixlen < MIN_PREFIX:
                raise BadList(f"range broader than /{MIN_PREFIX}")
            nets.append(n)
    if not nets:
        raise BadList("empty")
    return nets


def read_cache(data_dir: Path) -> Optional[Tuple[int, float]]:
    """(number of ranges, file time) of the saved copy, for --doctor; None if missing or bad."""
    p = data_dir / CACHE_NAME
    try:
        return len(parse_list(p.read_bytes())), p.stat().st_mtime
    except (OSError, BadList):
        return None


class IPAllow:
    def __init__(self, data_dir: Path, fetch: Callable[[], bytes] = egress.fetch_cursor_ips):
        self.cache = data_dir / CACHE_NAME
        self.fetch = fetch
        self.nets: Tuple[Net, ...] = ()
        self.stop = threading.Event()
        self.early = threading.Event()
        self.last_try = 0.0
        self.last_warn = float("-inf")  # some clocks start at 0 when the process starts
        self.guard = threading.Lock()
        try:
            self.nets = tuple(parse_list(self.cache.read_bytes()))
            LOG.info("address allowlist: %d ranges from the saved copy", len(self.nets))
        except FileNotFoundError:
            pass
        except (OSError, BadList) as e:
            LOG.warning("saved address allowlist ignored: %s", e)
        if not self.nets:
            LOG.warning("no address allowlist yet: /mcp refuses every caller until one is fetched")

    def refresh(self) -> bool:
        self.last_try = time.monotonic()
        try:
            raw = self.fetch()
            nets = parse_list(raw)
        except (egress.HTTPFailure, BadList, OSError) as e:
            why = e.kind + (f" {e.status}" if e.status else "") if isinstance(e, egress.HTTPFailure) else str(e)
            if self.nets:
                LOG.warning("address allowlist refresh failed (%s); keeping %d ranges", why, len(self.nets))
            else:
                LOG.error("address allowlist unavailable (%s): /mcp refuses EVERY caller", why)
            return False
        self.nets = tuple(nets)
        tmp = self.cache.with_suffix(".tmp")
        try:
            tmp.write_bytes(raw)
            os.replace(tmp, self.cache)
        except OSError as e:
            LOG.warning("could not save the address allowlist: %s", type(e).__name__)
        LOG.info("address allowlist: %d ranges", len(nets))
        return True

    def check(self, xff: Optional[str]) -> Tuple[bool, str]:
        """(allowed, address as text). Exactly one X-Forwarded-For value, a bare IP address."""
        if not xff or "," in xff:
            return False, "-"
        try:
            a = ipaddress.ip_address(xff.strip())
        except ValueError:
            return False, "-"
        if a.version == 6 and a.ipv4_mapped:
            a = a.ipv4_mapped
        return any(a.version == n.version and a in n for n in self.nets), str(a)

    def note_unlisted(self, addr: str) -> None:
        """The right token from an address not on the list: say so, and fetch the list again soon."""
        now = time.monotonic()
        with self.guard:
            warn = now - self.last_warn >= 60
            if warn:
                self.last_warn = now
        if warn:
            LOG.warning("mcp: right token from an address not on the allowlist: %s (list has %d ranges)",
                        addr, len(self.nets))
        if now - self.last_try >= RETRY_S:
            self.early.set()

    def _loop(self) -> None:
        ok = self.refresh()
        while not self.stop.is_set():
            self.early.wait(REFRESH_S if ok else RETRY_S)
            if self.stop.is_set():
                return
            if self.early.is_set() and time.monotonic() - self.last_try < RETRY_S:
                self.early.clear()
                continue
            self.early.clear()
            ok = self.refresh()

    def start(self) -> None:
        threading.Thread(target=self._loop, name="ipallow", daemon=True).start()
