#!/usr/bin/env python3
"""r1-bridge: receives recordings, photos, short videos and chat from the device app (Rabbit R1),
stores them on this computer, transcribes audio with a local ASR server, sends text and photo
metadata to your agent's webhook, and serves a small MCP endpoint (own port) where the agent
reads photos and posts its reply back to the device.

  python bridge.py              run the service
  python bridge.py --doctor     check configuration and connectivity, with fixes
  python bridge.py --selftest   bridge_test round trip per bot (webhook out, reply_to_r1 back)

Contract: docs/protocol.md. Standard library plus Pillow (photos only).
"""
from __future__ import annotations

import logging
import os
import signal
import sys
import threading

from r1bridge.app import App
from r1bridge.config import ConfigError, load_config
from r1bridge.doctor import doctor, selftest
from r1bridge.util import setup_logging

LOG = logging.getLogger("r1-bridge")


def main() -> int:
    setup_logging()
    os.umask(0o077)
    try:
        cfg = load_config()
    except ConfigError as e:
        LOG.error("refusing to start: %s (see .env.example / README)", e)
        return 2
    try:
        cfg.data_dir.mkdir(parents=True, exist_ok=True)
        probe = cfg.data_dir / ".write-test"
        probe.write_text("ok")
        probe.unlink()
    except OSError:
        LOG.error("DATA_DIR %s is not writable: set BRIDGE_UID/BRIDGE_GID to your id -u / id -g", cfg.data_dir)
        return 2
    app = App(cfg)
    app.announce()
    stop = threading.Event()

    def _term(*_):
        LOG.info("stopping")
        stop.set()

    signal.signal(signal.SIGTERM, _term)
    signal.signal(signal.SIGINT, _term)
    app.start()
    while not stop.wait(5):
        if not app.healthy():
            LOG.error("a worker died; exiting so Docker restarts the bridge")
            return 1
    app.stop()
    return 0


if __name__ == "__main__":
    if "--selftest" in sys.argv:
        setup_logging(logging.WARNING)
        sys.exit(selftest())
    if "--doctor" in sys.argv:
        setup_logging(logging.WARNING)
        sys.exit(doctor())
    sys.exit(main())
