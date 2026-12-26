"""Wires config, storage, database, webhook backend, pipeline, the R1 API and the MCP listener."""
from __future__ import annotations

import logging
import os
import threading
from typing import Any, Callable, Dict, List, Optional

from . import VERSION, asr as asr_mod, tts as tts_mod
from .api import APIServer
from .botlink import BotLink
from .config import Config, summarize_bots
from .crop import Cropper
from .db import DB
from .ipallow import IPAllow
from .library import Library
from .mcp import MCPServer
from .photolinks import MAX_LINKS, MAX_USES, TTL_S
from .pipeline import Pipeline
from .speech import Speech
from .storage import Storage
from .util import register_secret, set_timezone
from .webhook import LiveWebhook, MockWebhook

LOG = logging.getLogger("r1-bridge")


class App:
    def __init__(self, cfg: Config, *, transcribe: Optional[Callable[..., Dict[str, Any]]] = None,
                 webhook: Any = None, ip_fetch: Optional[Callable[[], bytes]] = None,
                 speech_transcode: Optional[Callable[..., None]] = None, speech_synth: Optional[Callable[..., None]] = None):
        self.cfg = cfg
        set_timezone(cfg.timezone_name)
        for s in [cfg.device_token, cfg.mcp_token] + [b.webhook_key for b in cfg.bots] + \
                 [b.webhook_url for b in cfg.bots]:
            register_secret(s)
        cfg.data_dir.mkdir(parents=True, exist_ok=True)
        self.storage = Storage(cfg.data_dir)
        self.db = DB(cfg.data_dir / "r1-bridge.sqlite3")
        self.mock_out = cfg.data_dir / "mock-out"
        if webhook is None:
            webhook = (MockWebhook(self.mock_out, self.storage.root) if cfg.mode == "mock"
                       else LiveWebhook(self.storage.root, allow_loopback_http=cfg.allow_loopback_http))
        self.webhook = webhook
        self.link = BotLink(cfg, self.db, self.storage)
        self.pipeline = Pipeline(cfg, self.db, self.storage, webhook, self.link,
                                 transcribe=transcribe or asr_mod.transcribe)
        # the library folder is only ever touched from the library's own thread (library.py)
        self.library: Optional[Library] = Library(cfg, self.db, self.storage) if cfg.library_dir else None
        # spoken replies and crops: each in its own thread, so neither can slow down the R1's work
        self.speech = Speech(cfg, self.db, transcode_fn=speech_transcode, synth_fn=speech_synth)
        self.cropper = Cropper(cfg, self.db, self.storage)
        self.ip_fetch = ip_fetch
        self.ipallow: Optional[IPAllow] = None
        self.server: Optional[APIServer] = None
        self.mcp: Optional[MCPServer] = None
        self._threads: List[threading.Thread] = []

    # ----- lifecycle -----
    def announce(self) -> None:
        cfg = self.cfg
        LOG.info("r1-bridge %s starting pid=%s data=%s library=%s keep_days=%g history_days=%g", VERSION, os.getpid(),
                 cfg.data_dir, cfg.library_dir or "-", cfg.local_keep_days, cfg.history_days)
        if cfg.mode == "mock":
            LOG.info("MODE=MOCK: nothing is sent to any agent. Payloads are written to %s; "
                     "a fake bot answers after %.0fs through the reply_to_r1 code path.", self.mock_out,
                     cfg.mock_reply_delay_s)
        else:
            LOG.info("MODE=LIVE: events go to each bot's routine webhook; answers come back over MCP")
        if not cfg.mcp_token:
            LOG.warning("R1_MCP_TOKEN is empty: the MCP listener is NOT started, so bots cannot read photos "
                        "or reply to the R1")
        for b in summarize_bots(cfg):
            LOG.info("bot %s (%s)%s ready=%s%s", b["id"], b["name"], " default" if b["default"] else "",
                     "yes" if b["ready"] else "no", "" if b["ready"] else f" -> items wait: {b['why']}")
        LOG.info("spoken replies: %s", self.speech.describe())
        if self.speech.enabled:
            ok, note = tts_mod.health(cfg.tts_style, cfg.tts_url, cfg.tts_voice)
            (LOG.info if ok else LOG.warning)("speech server %s: %s", "reachable" if ok else "NOT reachable", note)
        LOG.info("crops: %s", "on" if self.cropper.enabled else
                 "off (no library)" if not cfg.library_dir else "off (ffmpeg, ffprobe or Pillow missing: rebuild the image)")
        u = cfg.asr_url.split("://", 1)[-1]
        try:
            h = asr_mod.health(cfg.asr_url, timeout=5)
            LOG.info("ASR %s reachable status=%s queue=%s/%s", u, h.get("status"), h.get("queue_depth"),
                     h.get("queue_capacity"))
        except asr_mod.ASRError as e:
            LOG.warning("ASR %s NOT reachable (%s); items will wait and retry", u, e.short())

    def _serve(self, srv: Any, name: str) -> None:
        t = threading.Thread(target=srv.serve_forever, kwargs={"poll_interval": 0.5}, name=name, daemon=True)
        t.start()
        self._threads.append(t)

    def start(self, port: Optional[int] = None, workers: bool = True, mcp_port: Optional[int] = None) -> int:
        self.pipeline.recover()
        self.server = APIServer((self.cfg.listen_host, self.cfg.listen_port if port is None else port), self)
        self._serve(self.server, "http")
        if self.cfg.mcp_token:
            if self.cfg.mcp_ip_check:  # fetched only when the MCP listener exists
                self.ipallow = IPAllow(self.cfg.data_dir, **({"fetch": self.ip_fetch} if self.ip_fetch else {}))
                self.ipallow.start()
            else:
                LOG.info("R1_MCP_IP_CHECK=off (the default): /mcp accepts the right token from any address")
            self.mcp = MCPServer((self.cfg.listen_host, self.cfg.mcp_port if mcp_port is None else mcp_port),
                                 self.link, self.cfg.mcp_token, self.cfg.mcp_max_connections, self.ipallow,
                                 public_url=self.cfg.mcp_public_url)
            self._serve(self.mcp, "mcp")
            LOG.info("MCP listening on %s:%d (only POST /mcp%s)", self.cfg.listen_host, self.mcp.server_address[1],
                     " and photo links" if self.mcp.photos is not None else "")
            if self.mcp.photos is not None:
                LOG.warning("photo links on (R1_MCP_PUBLIC_URL): GET /mcp/photo/<link>.jpg is open WITHOUT token or "
                            "address check; each get_r1_photo result gets a link to its JPEG, valid %d min for %d "
                            "downloads, at most %d links, in memory only", int(TTL_S // 60), MAX_USES, MAX_LINKS)
        if workers:
            self.pipeline.start()
            if self.library:
                self.library.start()
            self.speech.start()
            if self.cropper.enabled:
                self.cropper.start()
        bound = self.server.server_address[1]
        LOG.info("R1 API listening on %s:%d", self.cfg.listen_host, bound)
        return bound

    def healthy(self) -> bool:
        try:
            self.db.one("SELECT 1 AS ok")
        except Exception:
            return False
        return self.pipeline.alive() if self.pipeline.threads else True

    def stop(self) -> None:
        self.pipeline.stop()
        self.speech.stop()
        self.cropper.stop()
        if self.library:
            self.library.stop()
        if self.ipallow:
            self.ipallow.stop.set()
            self.ipallow.early.set()
        for srv in (self.server, self.mcp):
            if srv:
                srv.shutdown()
                srv.server_close()
        for t in self.pipeline.threads:
            t.join(timeout=2)
        if self.library and self.library.thread:
            self.library.thread.join(timeout=2)  # a hanging library folder does not hold up the stop
        for t in (self.speech.thread, self.cropper.thread):  # a synthesis or an encode in progress is not waited for
            if t:
                t.join(timeout=1)
        self.db.close()
