"""Configuration: environment variables (secrets) + bots.json (non-secret bot list)."""
from __future__ import annotations

import ipaddress
import json
import os
import re
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, List, Mapping, Optional, Tuple

from . import egress
from .util import BOT_ID_RE, ENV_NAME_RE

TTS_STYLES = ("openai",)
TTS_VOICE_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.@:-]{0,63}$")

MIN_TOKEN_LEN = 32
MODES = ("mock", "live")


class ConfigError(Exception):
    pass


@dataclass
class Bot:
    id: str
    name: str
    default: bool
    url_env: str
    key_env: str
    webhook_url: str = ""
    webhook_key: str = ""


@dataclass
class Config:
    mode: str = "mock"
    data_dir: Path = Path("/data")
    library_dir: Optional[Path] = None   # None = no library worker (tests); the container uses /library
    device_token: str = ""
    mcp_token: str = ""                  # empty = no MCP listener (the bot cannot reply)
    # optional extra restriction (ipallow.py): /mcp only from Cursor's published cloud-agent ranges. Off by default
    mcp_ip_check: bool = False
    # photo links (protocol 6.3): the public address of /mcp, https://<host>[:port]/mcp. "" = off
    mcp_public_url: str = ""
    listen_host: str = "0.0.0.0"
    listen_port: int = 4310
    mcp_port: int = 4311
    timezone_name: str = "UTC"
    asr_url: str = "http://host.docker.internal:4001"
    asr_language: str = ""
    asr_timeout_s: float = 6.5 * 3600  # ASR queue wait (4 h) + run limit (2 h) + margin
    asr_max_backoff_s: float = 600
    # spoken replies (protocol 4.1): the reply text goes only to a speech server on this computer. "" = off
    tts_url: str = ""
    tts_style: str = "openai"            # openai: any server with POST /v1/audio/speech
    tts_voice: str = ""                  # "" = the style's default voice
    tts_timeout_s: float = 600.0         # one reply, queue and model loading included
    speech_keep_days: float = 7.0        # the audio cache in DATA_DIR/speech: oldest go after 7 days ...
    speech_max_bytes: int = 200 * 1024 * 1024   # ... or when the cache is larger than this
    speech_max_chars: int = 400          # a reply without the bot's own speech is read up to about this
    ffmpeg_threads: int = 2              # crops encode with at most this many threads, at low priority
    bots: List[Bot] = field(default_factory=list)
    mock_reply_delay_s: float = 3.0
    mock_unready: frozenset = frozenset()
    max_chunk_bytes: int = 4 * 1024 * 1024
    max_item_bytes: int = 2 * 1024 * 1024 * 1024
    video_max_ms: int = 120000
    video_tolerance_ms: int = 2000
    max_parts: int = 20
    min_free_bytes: int = 2 * 1024 * 1024 * 1024
    photo_grace_s: float = 20.0
    keyframe_grace_s: float = 45.0
    attach_wait_max_s: float = 1800.0
    attach_asr_wait_s: float = 900.0     # a chat message waits this long at most for its clips' transcripts
    video_group_timeout_s: float = 1800.0
    orphan_timeout_s: float = 48 * 3600.0
    voice_wait_max_s: float = 48 * 3600.0
    asr_permanent_attempts: int = 3
    delivery_max_backoff_s: float = 900.0
    history_days: float = 30.0           # R1_HISTORY_DAYS: the bot can read/answer an event this long after delivery
    local_keep_days: float = 30.0        # R1_LOCAL_KEEP_DAYS: working copies of finished, copied items; 0 = keep all
    library_settle_s: float = 15.0       # a day record is rewritten this long after the day's last change ...
    library_max_wait_s: float = 120.0    # ... or at the latest this long after its first unwritten change
    events_keep: int = 50000
    max_connections: int = 64
    max_long_polls: int = 32
    mcp_max_connections: int = 32        # unauthenticated connections beyond this evict the oldest one
    # Tests only: lets fakes listen on plain http://127.0.0.1. Never read from the environment.
    allow_loopback_http: bool = False

    # ----- derived -----
    @property
    def event_ttl_s(self) -> float:
        return self.history_days * 86400.0

    def bot(self, bot_id: Optional[str]) -> Optional[Bot]:
        for b in self.bots:
            if b.id == bot_id:
                return b
        return None

    def default_bot(self) -> Bot:
        for b in self.bots:
            if b.default:
                return b
        return self.bots[0]

    def effective_bot(self, bot_id: Optional[str]) -> Bot:
        """Same rule as the app (protocol section 2): an unknown bot falls back to the default one."""
        return self.bot(bot_id) or self.default_bot()

    def bot_status(self, bot: Bot) -> Tuple[bool, str]:
        """(ready, reason). ready:false keeps that bot's items waiting (protocol section 2)."""
        if self.mode == "mock":
            if bot.id in self.mock_unready:
                return False, "listed in MOCK_UNREADY_BOTS"
            return True, ""
        problems = []
        if not bot.webhook_url:
            problems.append(f"missing env {bot.url_env}")
        else:
            err = egress.check_webhook_url(bot.webhook_url, self.allow_loopback_http)
            if err:
                problems.append(f"{bot.url_env}: {err}")
        if not bot.webhook_key:
            problems.append(f"missing env {bot.key_env}")
        return (not problems), "; ".join(problems)

    def ready(self, bot: Bot) -> bool:
        return self.bot_status(bot)[0]


def validate_token(tok: str, name: str = "R1_DEVICE_TOKEN") -> Optional[str]:
    if not tok:
        return f"{name} is not set"
    if len(tok) < MIN_TOKEN_LEN:
        return f"{name} is too short ({len(tok)} chars, need >= {MIN_TOKEN_LEN})"
    if any(c.isspace() or not (33 <= ord(c) <= 126) for c in tok):
        return f"{name} must be printable ASCII without spaces"
    low = tok.lower()
    if len(set(tok)) < 8 or any(w in low for w in ("change", "example", "placeholder", "xxxxxxxx")):
        return f"{name} looks like a placeholder; generate one (see .env.example)"
    return None


def check_days(cfg: "Config") -> Optional[str]:
    """Working copies must outlive the window in which the bot can still ask for a photo (docs/storage.md)."""
    if cfg.local_keep_days and cfg.local_keep_days < cfg.history_days:
        return (f"R1_LOCAL_KEEP_DAYS ({cfg.local_keep_days:g}) must be 0 (never remove) or at least R1_HISTORY_DAYS "
                f"({cfg.history_days:g}): the bot can ask for photos of the last R1_HISTORY_DAYS days, so their "
                "working copies have to stay that long")
    return None


def check_tts(cfg: "Config") -> Optional[str]:
    """Spoken replies are optional; when TTS_URL is set it must be a server on this computer."""
    if cfg.tts_style not in TTS_STYLES:
        return "TTS_STYLE must be openai"
    if cfg.tts_voice and not TTS_VOICE_RE.fullmatch(cfg.tts_voice):
        return "TTS_VOICE must be 1-64 letters, digits, '_', '.', '@', ':' or '-'"
    if cfg.tts_url:
        err = egress.check_tts_url(cfg.tts_url)
        if err:
            return f"TTS_URL: {err}"
    return None


_LABEL = r"[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?"
PUBLIC_URL_RE = re.compile(rf"https://(?:{_LABEL}(?:\.{_LABEL})*|\[(?P<v6>[0-9A-Fa-f:.]+)\])"
                           r"(?::(?P<port>[1-9][0-9]{0,4}))?/mcp")


def check_public_url(url: str) -> Optional[str]:
    """Photo links are optional; when R1_MCP_PUBLIC_URL is set it must be exactly https://<host>[:port]/mcp:
    lower-case https://, a host of letters, digits, '.' and '-' (labels start and end with a letter or digit)
    or an IPv6 address in brackets, an optional port 1-65535 without a leading zero, then /mcp.

    The links' base comes only from this value, never from a request's Host header."""
    if not url:
        return None
    shape = "R1_MCP_PUBLIC_URL must be the public address of /mcp, like https://<host>[:port]/mcp"
    if not url.startswith("https://"):
        return f"{shape} (it must start with https:// in lower case)"
    if "@" in url:
        return f"{shape} (no user name or password)"
    if "?" in url or "#" in url:
        return f"{shape} (no query and no fragment)"
    m = PUBLIC_URL_RE.fullmatch(url)
    if not m:
        return (f"{shape} (host: letters, digits, '.' and '-', or an IPv6 address in brackets; port 1 to 65535 "
                "without a leading zero; path exactly /mcp)")
    if m.group("port") and int(m.group("port")) > 65535:
        return f"{shape} (the port must be a number from 1 to 65535)"
    if m.group("v6"):
        try:
            ipaddress.IPv6Address(m.group("v6"))
        except ValueError:
            return f"{shape} (the address in brackets is not an IPv6 address)"
    return None


def check_tokens(cfg: "Config") -> Optional[str]:
    """Device token required; MCP token optional, but valid and different when set."""
    err = validate_token(cfg.device_token)
    if err:
        return err
    if cfg.mcp_token:
        err = validate_token(cfg.mcp_token, "R1_MCP_TOKEN")
        if err:
            return err
        if cfg.mcp_token == cfg.device_token:
            return "R1_MCP_TOKEN must differ from R1_DEVICE_TOKEN (each one only opens its own door)"
    return None


def load_bots(path: Path, env: Mapping[str, str]) -> List[Bot]:
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError:
        raise ConfigError(f"bots file not found: {path}") from None
    except (OSError, ValueError) as e:
        raise ConfigError(f"bots file {path} is not valid JSON ({type(e).__name__})") from None
    items = raw.get("bots") if isinstance(raw, dict) else raw
    if not isinstance(items, list) or not items:
        raise ConfigError("bots.json must contain a non-empty \"bots\" list")
    if len(items) > 20:
        raise ConfigError("bots.json: at most 20 bots")
    bots: List[Bot] = []
    seen_ids, seen_env = set(), set()
    for i, b in enumerate(items):
        if not isinstance(b, dict):
            raise ConfigError(f"bots.json entry {i} is not an object")
        bid, name = b.get("id"), b.get("name")
        url_env, key_env = b.get("webhook_url_env"), b.get("webhook_key_env")
        if not isinstance(bid, str) or not BOT_ID_RE.fullmatch(bid):
            raise ConfigError(f"bots.json entry {i}: id must match [a-z0-9][a-z0-9_-]{{0,31}}")
        if bid in seen_ids:
            raise ConfigError(f"bots.json: duplicate id {bid}")
        if not isinstance(name, str) or not (1 <= len(name.strip()) <= 40):
            raise ConfigError(f"bots.json {bid}: name must be 1-40 characters")
        for label, v in (("webhook_url_env", url_env), ("webhook_key_env", key_env)):
            if not isinstance(v, str) or not ENV_NAME_RE.fullmatch(v):
                raise ConfigError(f"bots.json {bid}: {label} must be an env var NAME like R1_BOT_X_WEBHOOK_URL")
            if v in seen_env:
                raise ConfigError(f"bots.json {bid}: env var {v} is used twice")
            seen_env.add(v)
        default = b.get("default", False)
        if not isinstance(default, bool):
            raise ConfigError(f"bots.json {bid}: default must be true or false")
        seen_ids.add(bid)
        bots.append(Bot(id=bid, name=name.strip(), default=default, url_env=url_env, key_env=key_env,
                        webhook_url=(env.get(url_env) or "").strip(),
                        webhook_key=(env.get(key_env) or "").strip()))
    defaults = [b for b in bots if b.default]
    if len(defaults) > 1:
        raise ConfigError("bots.json: only one bot may have \"default\": true")
    if not defaults:
        bots[0].default = True
    return bots


def _num(env: Mapping[str, str], name: str, default: float, lo: float, hi: float) -> float:
    v = (env.get(name) or "").strip()
    if not v:
        return default
    try:
        x = float(v)
    except ValueError:
        raise ConfigError(f"{name} must be a number") from None
    if not lo <= x <= hi:
        raise ConfigError(f"{name} must be between {lo:g} and {hi:g}")
    return x


def _csv(env: Mapping[str, str], name: str) -> frozenset:
    return frozenset(x.strip() for x in (env.get(name) or "").split(",") if x.strip())


def _onoff(env: Mapping[str, str], name: str, default: bool) -> bool:
    v = (env.get(name) or "").strip().lower()
    if not v:
        return default
    if v not in ("on", "off"):
        raise ConfigError(f"{name} must be on or off")
    return v == "on"


def load_config(env: Optional[Mapping[str, str]] = None, *, require_token: bool = True) -> Config:
    env = os.environ if env is None else env
    mode = (env.get("R1_MODE") or "mock").strip().lower()
    if mode not in MODES:
        raise ConfigError("R1_MODE must be mock or live")
    here = Path(__file__).resolve().parent.parent
    # bots.json is yours (cp bots.example.json bots.json); without it the example list is used
    default_bots = here / "bots.json" if (here / "bots.json").exists() else here / "bots.example.json"
    bots_file = Path(env.get("BOTS_FILE") or default_bots)
    cfg = Config(
        mode=mode,
        data_dir=Path(env.get("DATA_DIR") or "/data"),
        library_dir=Path(env.get("LIBRARY_DIR") or "/library"),
        device_token=(env.get("R1_DEVICE_TOKEN") or "").strip(),
        mcp_token=(env.get("R1_MCP_TOKEN") or "").strip(),
        listen_port=int(_num(env, "R1_PORT", 4310, 1, 65535)),
        mcp_port=int(_num(env, "R1_MCP_PORT", 4311, 1, 65535)),
        mcp_ip_check=_onoff(env, "R1_MCP_IP_CHECK", False),
        mcp_public_url=(env.get("R1_MCP_PUBLIC_URL") or "").strip(),
        timezone_name=(env.get("R1_TIMEZONE") or "UTC").strip(),
        asr_url=(env.get("ASR_URL") or "http://host.docker.internal:4001").strip().rstrip("/"),
        asr_language=(env.get("ASR_LANGUAGE") or "").strip(),
        tts_url=(env.get("TTS_URL") or "").strip().rstrip("/"),
        tts_style=(env.get("TTS_STYLE") or "openai").strip().lower(),
        tts_voice=(env.get("TTS_VOICE") or "").strip(),
        bots=load_bots(bots_file, env),
        mock_reply_delay_s=_num(env, "MOCK_REPLY_DELAY_S", 3, 0, 600),
        mock_unready=_csv(env, "MOCK_UNREADY_BOTS"),
        min_free_bytes=int(_num(env, "MIN_FREE_GB", 2, 0, 10000) * 1024 ** 3),
        photo_grace_s=_num(env, "PHOTO_GRACE_S", 20, 0, 3600),
        keyframe_grace_s=_num(env, "KEYFRAME_GRACE_S", 45, 0, 3600),
        video_group_timeout_s=_num(env, "VIDEO_GROUP_TIMEOUT_S", 1800, 10, 7 * 86400),
        orphan_timeout_s=_num(env, "ORPHAN_PHOTO_TIMEOUT_H", 48, 0.01, 24 * 30) * 3600,
        history_days=_num(env, "R1_HISTORY_DAYS", 30, 1, 3650),
        local_keep_days=_num(env, "R1_LOCAL_KEEP_DAYS", 30, 0, 36500),
    )
    err = check_days(cfg)
    if err:
        raise ConfigError(err)
    err = egress.check_asr_url(cfg.asr_url)
    if err:
        raise ConfigError(f"ASR_URL: {err}")
    err = check_tts(cfg)
    if err:
        raise ConfigError(err)
    err = check_public_url(cfg.mcp_public_url)
    if err:
        raise ConfigError(err)
    if cfg.mcp_port == cfg.listen_port:
        raise ConfigError("R1_MCP_PORT must differ from R1_PORT")
    if require_token:
        err = check_tokens(cfg)
        if err:
            raise ConfigError(err)
    return cfg


def summarize_bots(cfg: Config) -> List[Dict[str, object]]:
    out = []
    for b in cfg.bots:
        ready, why = cfg.bot_status(b)
        out.append({"id": b.id, "name": b.name, "default": b.default, "ready": ready, "why": why})
    return out
