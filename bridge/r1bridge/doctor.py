"""`--doctor` (configuration check with fixes) and `--selftest` (bridge_test round trip per bot).

Neither prints a token, a webhook URL or key, or any transcript/reply text.
"""
from __future__ import annotations

import json
import os
import shutil
import sys
import time
from typing import Any, Dict, Optional, TextIO

from . import asr as asr_mod
from . import photolinks
from . import tts as tts_mod
from .crop import tools_ok as crop_tools_ok
from .speech import ffmpeg_path
from .botlink import BotLink, build_payload
from .config import Config, ConfigError, load_config, validate_token
from .db import DB
from .ipallow import read_cache
from .library import doctor_report
from .storage import Storage
from .util import iso_now, new_uuid, register_secret, set_timezone
from .webhook import LiveWebhook, MockWebhook, WebhookError, mock_reply_text

TOKEN_HOWTO = 'python3 -c "import secrets;print(secrets.token_urlsafe(36))"'


class Report:
    def __init__(self, out: TextIO):
        self.out = out
        self.failed = 0

    def ok(self, what: str) -> None:
        print(f"[ OK ] {what}", file=self.out)

    def warn(self, what: str, fix: str = "") -> None:
        print(f"[WARN] {what}" + (f"\n       what to do: {fix}" if fix else ""), file=self.out)

    def fail(self, what: str, fix: str) -> None:
        self.failed += 1
        print(f"[FAIL] {what}\n       how to fix: {fix}", file=self.out)


def _secrets(cfg: Config) -> None:
    for s in [cfg.device_token, cfg.mcp_token] + [b.webhook_key for b in cfg.bots] + [b.webhook_url for b in cfg.bots]:
        register_secret(s)


def doctor(env=None, out: TextIO = sys.stdout, cfg: Optional[Config] = None) -> int:
    r = Report(out)
    print("r1-bridge doctor", file=out)
    if cfg is None:
        try:
            cfg = load_config(env, require_token=False)
        except ConfigError as e:
            r.fail(f"configuration cannot be read: {e}", "check .env and bots.json as in the README (Setup), then docker compose up -d")
            return 1
    _secrets(cfg)
    set_timezone(cfg.timezone_name)
    r.ok(f"mode: {cfg.mode}" + (" (nothing is sent to any agent)" if cfg.mode == "mock" else ""))

    err = validate_token(cfg.device_token)
    if err:
        r.fail(f"device token: {err}", f"set R1_DEVICE_TOKEN in .env ({TOKEN_HOWTO}) and enter the same value in the device app")
    else:
        r.ok(f"device token: set ({len(cfg.device_token)} characters)")

    if not cfg.mcp_token:
        msg = "R1_MCP_TOKEN is empty: the MCP listener is not started, so the agent cannot read photos or reply to the device"
        fix = f"set R1_MCP_TOKEN in .env ({TOKEN_HOWTO}, different from the device token) and use the same value in your agent's MCP connector"
        if cfg.mode == "live":
            r.fail(msg, fix)
        else:
            r.warn(msg, fix)
    else:
        err = validate_token(cfg.mcp_token, "R1_MCP_TOKEN")
        if not err and cfg.mcp_token == cfg.device_token:
            err = "R1_MCP_TOKEN is the same as R1_DEVICE_TOKEN (the bridge refuses to start)"
        if err:
            r.fail(f"MCP token: {err}", f"make a new one ({TOKEN_HOWTO}) and change it in your agent's MCP connector too")
        else:
            r.ok(f"MCP token: set ({len(cfg.mcp_token)} characters); only POST /mcp on container port {cfg.mcp_port}")
        if not cfg.mcp_ip_check:
            r.ok("R1_MCP_IP_CHECK=off (the default): /mcp takes the right token from any address. "
                 "R1_MCP_IP_CHECK=on adds an optional allowlist of Cursor's published cloud-agent ranges")
        else:
            got = read_cache(cfg.data_dir)
            if got is None:
                r.fail("R1_MCP_IP_CHECK=on but there is no address allowlist: /mcp refuses every caller now",
                       "the bridge fetches it from cursor.com at start and every 24 hours; look for 'address allowlist' "
                       "in the log and check that this computer is online (or set R1_MCP_IP_CHECK=off)")
            else:
                age_h = (time.time() - got[1]) / 3600
                line = f"address allowlist (R1_MCP_IP_CHECK=on): {got[0]} ranges, updated {age_h:.0f} hours ago"
                if age_h > 72:
                    r.warn(line, "not refreshed for more than 3 days: look for 'address allowlist' in the log")
                else:
                    r.ok(line)
    photo_link_line(r, cfg)

    d = cfg.data_dir
    if not d.exists() or not os.access(d, os.W_OK):
        r.fail(f"data folder {d} is not writable", "on the host: set BRIDGE_UID/BRIDGE_GID in .env to id -u / id -g, then mkdir -p data && chmod 700 data")
    else:
        free = shutil.disk_usage(d).free
        gb = free / 1024 ** 3
        if free < cfg.min_free_bytes:
            r.fail(f"{gb:.1f} GB free on disk, below MIN_FREE_GB", "free some disk space; while space is short r1-bridge refuses new uploads (the app retries later)")
        elif free < cfg.min_free_bytes * 5:
            r.warn(f"{gb:.1f} GB free on disk, getting low", "a 90-minute recording is about 45 MB, a 2-minute clip about 75 MB")
        else:
            r.ok(f"data folder {d} is writable, {gb:.0f} GB free")

    for level, what, fix in doctor_report(cfg):
        if level == "ok":
            r.ok(what)
        else:
            r.warn(what, fix)

    host = cfg.asr_url.split("://", 1)[-1]
    try:
        h = asr_mod.health(cfg.asr_url, timeout=5)
        if h.get("status") == "healthy":
            caps = h.get("capabilities") or []
            note = "" if "verbose_json" in caps else " (no verbose_json: photo markers go at the end of the transcript)"
            r.ok(f"ASR {host} is healthy, queue {h.get('queue_depth')}/{h.get('queue_capacity')}{note}")
        else:
            r.warn(f"ASR {host} status is {h.get('status')}", "look at the transcription server's log; r1-bridge retries by itself")
    except asr_mod.ASRError as e:
        r.fail(f"ASR {host} is not reachable ({e.short()})",
               "check that the transcription server runs: on the host, curl http://127.0.0.1:4001/health; "
               "from the container it is host.docker.internal:4001")

    speech_line(r, cfg)
    if cfg.library_dir and not crop_tools_ok():
        r.warn("crops: the image has no ffmpeg, ffprobe or Pillow, so crops made on the device are recorded but no files are made",
               "in bridge/: docker compose build && docker compose up -d")

    for b in cfg.bots:
        ready, why = cfg.bot_status(b)
        label = f"bot {b.id} ({b.name}){', default' if b.default else ''}"
        if ready:
            r.ok(f"{label}: webhook URL (https) and key are set" if cfg.mode == "live" else f"{label}: mock, ready")
        elif cfg.mode == "live":
            r.fail(f"{label}: not ready: {why}",
                   f"copy the webhook URL and key from your agent's webhook trigger into {b.url_env} / {b.key_env} "
                   "in .env, then docker compose up -d; what is waiting for this bot is sent then")
        else:
            r.warn(f"{label}: not ready: {why}")
    if not any(b.default for b in cfg.bots):
        r.fail("bots.json has no default bot", "add \"default\": true to one of the bots")

    print(("All checks passed." if not r.failed else f"{r.failed} item(s) need attention."), file=out)
    return 0 if not r.failed else 1


def photo_link_line(r: Report, cfg: Config) -> None:
    """One line: photo links (protocol 6.3) off, or on and what that opens. Off is not a failure."""
    if not cfg.mcp_public_url:
        r.ok("photo links: off (R1_MCP_PUBLIC_URL is empty); the agent sees photos only as the image in get_r1_photo")
    elif not cfg.mcp_token:
        r.warn("photo links: R1_MCP_PUBLIC_URL is set, but the MCP listener is not started, so it has no effect",
               "set R1_MCP_TOKEN first; leave R1_MCP_PUBLIC_URL empty if you do not need photo links")
    else:
        r.ok(f"photo links: on. get_r1_photo results carry a download address; GET /mcp/photo/<link>.jpg needs no token "
             f"and no address check (R1_MCP_IP_CHECK does not cover it): whoever has the link can download that one "
             f"reduced photo at most {photolinks.MAX_USES} times within {int(photolinks.TTL_S // 60)} minutes. "
             f"Leave R1_MCP_PUBLIC_URL empty if you do not need it")


def speech_line(r: Report, cfg: Config) -> None:
    """One line: spoken replies off / OK / not reachable. Off is not a failure."""
    if not cfg.tts_url:
        r.ok("spoken replies: off (TTS_URL is empty)")
        return
    host = cfg.tts_url.split("://", 1)[-1]
    if not ffmpeg_path():
        r.fail(f"spoken replies: {cfg.tts_style} {host}, but the image has no ffmpeg to turn the audio into the device's format",
               "in bridge/: docker compose build && docker compose up -d")
        return
    ok, note = tts_mod.health(cfg.tts_style, cfg.tts_url, cfg.tts_voice)
    if ok:
        r.ok(f"spoken replies: {cfg.tts_style} {host} OK ({note})")
    else:
        r.fail(f"spoken replies: {cfg.tts_style} {host} is not reachable ({note})",
               "check that the speech server runs and TTS_STYLE and TTS_VOICE match it; from the container it is "
               "host.docker.internal:<port>. Leave TTS_URL empty if you do not want spoken replies")


def selftest(env=None, out: TextIO = sys.stdout, cfg: Optional[Config] = None, webhook: Any = None,
             wait_s: float = 180.0) -> int:
    """Per bot: send a bridge_test webhook, then wait for the bot to call reply_to_r1 on it.

    Runs next to the live bridge (same SQLite file, WAL). The two halves are reported separately."""
    if cfg is None:
        try:
            cfg = load_config(env, require_token=False)
        except ConfigError as e:
            print(f"selftest: configuration error: {e}", file=out)
            return 2
    _secrets(cfg)
    db = DB(cfg.data_dir / "r1-bridge.sqlite3")
    storage = Storage(cfg.data_dir)
    link = BotLink(cfg, db, storage)
    if webhook is None:
        webhook = (MockWebhook(cfg.data_dir / "mock-out", storage.root) if cfg.mode == "mock"
                   else LiveWebhook(allow_loopback_http=cfg.allow_loopback_http))
    waiting: Dict[str, Any] = {}
    failed = 0
    try:
        for b in cfg.bots:
            ready, why = cfg.bot_status(b)
            if cfg.mode == "live" and not ready:
                print(f"bot {b.id}: outbound (webhook) is not configured: {why}", file=out)
                failed += 1
                continue
            eid, now = new_uuid(), time.time()
            spec = {"text": "r1-bridge connection test (bridge_test): please answer ok with reply_to_r1.", "created_at": iso_now(),
                    "received_at": iso_now(), "duration_ms": None, "photos": [], "extra": {}}
            # recorded as delivered first, so a fast reply_to_r1 is never refused as "not found"
            with db.tx() as c:
                c.execute("INSERT INTO deliveries(id, type, bot_id, ref_id, status, item_ids, spec, created, delivered) "
                          "VALUES(?,?,?,?,?,?,?,?,?)", (eid, "bridge_test", b.id, eid, "delivered", "[]",
                                                         json.dumps(spec, ensure_ascii=False), now, now))
            d = db.one("SELECT * FROM deliveries WHERE id=?", (eid,))
            payload, _ = build_payload(d, spec)
            t0 = time.monotonic()
            try:
                status = webhook.send(b, payload)
            except WebhookError as e:
                db.exec("UPDATE deliveries SET status='failed', last_error=? WHERE id=?", (e.short(), eid))
                print(f"bot {b.id}: outbound (webhook) failed: {e.short()} after {time.monotonic() - t0:.1f} s. "
                      "Check the webhook URL and key in .env and that the agent's trigger is enabled. "
                      "The return path was not tested.", file=out)
                failed += 1
                continue
            print(f"bot {b.id}: outbound (webhook) HTTP {status} in {time.monotonic() - t0:.1f} s"
                  + (" (mock: written to mock-out only, nothing sent)" if cfg.mode == "mock" else ""), file=out)
            if cfg.mode == "mock":
                with db.tx() as c:
                    link.schedule_mock_reply(c, eid, mock_reply_text(payload, b.name))
            waiting[eid] = (b, t0)
        if waiting:
            print(f"waiting for the agent to call reply_to_r1 (at most {wait_s:.0f} s) ...", file=out, flush=True)
        deadline = time.monotonic() + wait_s
        while waiting and time.monotonic() < deadline:
            if cfg.mode == "mock":
                link.fire_mock_replies()
            for eid in list(waiting):
                row = db.one("SELECT text FROM replies WHERE event_id=? ORDER BY created LIMIT 1", (eid,))
                if row:
                    b, t0 = waiting.pop(eid)
                    note = "" if row["text"].strip().lower() == "ok" else " (the text is not ok, but the round trip works)"
                    print(f"bot {b.id}: return path (MCP reply_to_r1) received, round trip {time.monotonic() - t0:.1f} s{note}", file=out)
            time.sleep(0.5)
        for eid, (b, _t0) in waiting.items():
            failed += 1
            hint = ("R1_MCP_TOKEN is empty, so the MCP listener is not started" if not cfg.mcp_token else
                    "the outbound half worked, the return path did not: check the URL and token of your agent's MCP "
                    "connector, that Tailscale Funnel is on, and that the routine prompt asks for reply_to_r1")
            print(f"bot {b.id}: return path failed: no reply_to_r1 within {wait_s:.0f} s. {hint}", file=out)
    finally:
        db.close()
    print("selftest passed." if not failed else f"selftest: {failed} check(s) failed.", file=out)
    return 1 if failed else 0
