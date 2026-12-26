"""Spoken replies (docs/protocol.md 4.1): a bot reply as AAC audio for the R1's headphones or speaker.

What is read: the bot's own `speech` (reply_to_r1, at most 600 characters) when it gave one, else the reply text.
`speech_text` is the clean-up before reading: a pure function. `Speech` is the cache in DATA_DIR/speech and its
own worker thread: one synthesis at a time, so transcription, delivery and the bot never wait for it. Requests
start the work; the queue lives in memory only, so a restart leaves nothing stuck: the app asks again and the job
is queued again. Nothing is written to the library, nothing goes to the bot or MCP, and no reply text is logged.
"""
from __future__ import annotations

import hashlib
import html
import logging
import os
import re
import shutil
import subprocess
import threading
import time
from collections import OrderedDict
from pathlib import Path
from typing import Any, BinaryIO, Callable, Dict, Optional, Tuple

from . import tts as tts_mod
from .config import Config
from .db import DB

LOG = logging.getLogger("r1-bridge.speech")

MORE_ZH = "后面的请看屏幕。"
MORE_EN = "The rest is on the screen."
SPEECH_LIMIT = 600            # what the bot wrote for reading aloud (reply_to_r1 speech) is read up to this
MAX_QUEUE = 50
FAIL_COOLDOWN_S = 20.0        # a failed reply is not tried again for this long (the app asks once, not in a loop)
EMPTY_COOLDOWN_S = 3600.0
PRUNE_EVERY_S = 3600.0
TRANSCODE_TIMEOUT_S = 300.0

# ---------------------------------------------------------------- text clean-up (pure)
_FENCE = re.compile(r"^\s*(```|~~~).*?^\s*\1[^\n]*$", re.M | re.S)
_IMAGE = re.compile(r"!\[([^\]\n]*)\]\([^)\n]*\)")
_LINK = re.compile(r"\[([^\]\n]+)\]\([^)\n]*\)")
_AUTOLINK = re.compile(r"<(?:https?://|mailto:|www\.)[^>\s]*>", re.I)
_REFDEF = re.compile(r"^\s{0,3}\[[^\]\n]+\]:\s*\S+.*$", re.M)
_URL = re.compile(r"(?:https?://|www\.)[A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]+", re.I)
_URL_TAIL = ".,;:!?)]'"
_HTML_TAG = re.compile(r"</?[A-Za-z][A-Za-z0-9-]*(?:\s[^<>\n]*)?/?>")
_UUID = re.compile(r"\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b", re.I)
# an 8-character short id (docs/storage.md): lowercase hex with at least one digit and one letter
_SHORT_ID = re.compile(r"(?<![0-9A-Za-z])(?=[0-9a-f]{0,7}[a-f])(?=[0-9a-f]{0,7}[0-9])[0-9a-f]{8}(?![0-9A-Za-z])")
_SENTENCE_MARK = re.compile(r"[。！？!?，,；;.]")
_SHORT_ID_LABEL = re.compile(r"[（(\[]?\s*(?:编号|事件|event(?:_id)?|id)?\s*[:：#]?\s*`?\s*$", re.I)
_HEADING = re.compile(r"^\s{0,3}#{1,6}\s+(.*?)\s*#*\s*$")
_QUOTE = re.compile(r"^\s{0,3}(?:>\s?)+")
_BULLET = re.compile(r"^\s*(?:[-*+•·▪●◦]|\[[ xX]\])\s+(?:\[[ xX]\]\s+)?")
_RULE = re.compile(r"^\s*([-*_=])(?:\s*\1){2,}\s*$")
_TABLE_SEP = re.compile(r"^\s*\|?\s*:?-{2,}:?\s*(?:\|\s*:?-{2,}:?\s*)*\|?\s*$")
_EMPH = [re.compile(r"\*\*(.+?)\*\*"), re.compile(r"__(.+?)__"), re.compile(r"~~(.+?)~~"),
         re.compile(r"(?<![\w*])\*(?!\s)(.+?)(?<!\s)\*(?![\w*])")]
_CODE = re.compile(r"`+([^`\n]*)`+")
_ESCAPE = re.compile(r"\\([\\`*_{}\[\]()#+\-.!|>~])")
_HASHTAG = re.compile(r"(?<![\w&#])#(?=\w)")
_ARROWS = re.compile(r"\s*[←-⇿⟰-⟿⤀-⥿]+\s*")
_EMOJI = re.compile("[\U0001F000-\U0001FAFF\U0001FC00-\U0001FFFF☀-➿⬀-⯿⌀-⏿"
                    "■-◿︀-️‍⃣\U000e0000-\U000e007f〰〽㊗㊙]")
_SPEAKABLE = re.compile(r"[^\W_]")
_SPACES = re.compile(r"[ \t 　]+")
_EMPTY_BRACKETS = re.compile(r"[（(\[【]\s*[，,、:：]?\s*[）)\]】]")
_R1 = re.compile(r"(?<![0-9A-Za-z])R1(?![0-9A-Za-z])")   # inside Chinese the "1" would be read as "yi"
_HAN = re.compile(r"[㐀-䶿一-鿿]")
_ENDS = "。！？!?…\n"


def _drop_url(m: "re.Match[str]") -> str:
    u = m.group(0)
    tail = ""
    while u and u[-1] in _URL_TAIL:
        if u[-1] == ")" and u.count("(") >= u.count(")"):
            break
        tail, u = u[-1] + tail, u[:-1]
    return tail


def _short_ids(line: str) -> Optional[str]:
    """None = an id line (a heading or label that carries an 8-character short id): drop it. A sentence that
    mentions an id keeps its words and loses the id and its label."""
    if not _SHORT_ID.search(line):
        return line
    rest = _SHORT_ID.sub("", line)
    if not _SENTENCE_MARK.search(rest) or len(_SPEAKABLE.findall(rest)) <= 12:
        return None
    out, pos = [], 0
    for m in _SHORT_ID.finditer(line):
        before = line[pos:m.start()]
        lab = _SHORT_ID_LABEL.search(before)
        opened = bool(lab and lab.group(0)[:1] in "（([")
        out.append(before[:lab.start()] if lab else before)
        pos = m.end()
        while pos < len(line) and line[pos] == "`":
            pos += 1
        if opened and pos < len(line) and line[pos] in "）)]":
            pos += 1
    out.append(line[pos:])
    return "".join(out)


def _table_row(line: str) -> str:
    cells = [c.strip() for c in line.strip().strip("|").split("|")]
    return "，".join(c for c in cells if c)


def _cut(text: str, limit: int) -> str:
    """At most `limit` characters, cut after a sentence when there is one in the last third, with a notice."""
    more = MORE_ZH if _HAN.search(text) else MORE_EN
    if limit <= len(more) + 4:
        return text[:limit]
    room = limit - len(more) - 4

    def sentence_end(i: int) -> bool:
        return text[i] in _ENDS or (text[i] in ".!?;" and (i + 1 >= len(text) or text[i + 1].isspace()))

    ends = [i + 1 for i in range(room * 2 // 3, room) if sentence_end(i)]
    if ends:
        head = text[:ends[-1]]
    else:
        head = text[:room]
        soft = [i + 1 for i, ch in enumerate(head) if ch in "，,；;、 " and i + 1 >= room * 2 // 3]
        if soft:
            head = head[:soft[-1] - 1]
    head = head.rstrip(" ，,；;、:：\n")
    if head.endswith(tuple(_ENDS)):
        sep = ""
    elif head.endswith((".", "!", "?", ";")):
        sep = " "
    else:
        sep = "……" if more is MORE_ZH else "... "
    return head + sep + more


def speech_text(text: Any, limit: int = 400) -> str:
    """What is read aloud from one bot reply: no Markdown marks, links, ids, emoji or symbols; at most `limit`
    characters. "" = nothing to say. Chinese, English or both."""
    if not isinstance(text, str):
        return ""
    s = text.replace("\r\n", "\n").replace("\r", "\n")
    s = _FENCE.sub("\n", s)
    s = _IMAGE.sub("", s)
    s = _LINK.sub(r"\1", s)
    s = _AUTOLINK.sub("", s)
    s = _REFDEF.sub("", s)
    s = _URL.sub(_drop_url, s)
    s = _HTML_TAG.sub("", s)
    s = html.unescape(s)
    s = _UUID.sub("", s)
    lines = []
    for line in s.split("\n"):
        if _RULE.match(line) or _TABLE_SEP.match(line) and "-" in line:
            continue
        m = _HEADING.match(line)
        if m:
            line = m.group(1)
        line = _QUOTE.sub("", line)
        line = _BULLET.sub("", line)
        if line.count("|") >= 2:
            line = _table_row(line)
        for rx in _EMPH:
            line = rx.sub(r"\1", line)
        line = _CODE.sub(r"\1", line)
        line = _ESCAPE.sub(r"\1", line)
        line = _HASHTAG.sub("", line)
        cleaned = _short_ids(line)
        if cleaned is None:
            continue
        line = _ARROWS.sub("，", cleaned)
        line = _EMOJI.sub("", line)
        line = line.replace("*", "").replace("`", "")
        line = _EMPTY_BRACKETS.sub("", line)
        line = _SPACES.sub(" ", line).strip(" ，,、·|")
        if _SPEAKABLE.search(line):
            lines.append(line)
    s = "\n".join(lines).strip()
    if not s:
        return ""
    if _HAN.search(s):
        s = _R1.sub("R one", s)
    return _cut(s, limit) if len(s) > limit else s


# ---------------------------------------------------------------- audio
def ffmpeg_path() -> Optional[str]:
    return shutil.which("ffmpeg")


def transcode(src: Path, dst: Path) -> None:
    """Any audio the server sends -> AAC in MP4: mono, 24 kHz, 48 kbps, moov first (playback starts at once)."""
    exe = ffmpeg_path()
    if not exe:
        raise tts_mod.TTSError("unavailable", "no ffmpeg")
    cmd = [exe, "-nostdin", "-hide_banner", "-loglevel", "error", "-y", "-threads", "1", "-i", str(src),
           "-vn", "-sn", "-dn", "-map_metadata", "-1", "-ac", "1", "-ar", "24000", "-c:a", "aac", "-b:a", "48k",
           "-movflags", "+faststart", "-f", "mp4", str(dst)]
    try:
        r = subprocess.run(cmd, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
                           timeout=TRANSCODE_TIMEOUT_S)
    except subprocess.TimeoutExpired:
        raise tts_mod.TTSError("unavailable", "transcode timeout") from None
    if r.returncode != 0 or not dst.exists() or dst.stat().st_size == 0:
        raise tts_mod.TTSError("unavailable", f"transcode failed rc={r.returncode}")


# ---------------------------------------------------------------- the cache and its worker
class Speech:
    def __init__(self, cfg: Config, db: DB, *, transcode_fn: Optional[Callable[[Path, Path], None]] = None,
                 synth_fn: Optional[Callable[..., None]] = None):
        self.cfg, self.db = cfg, db
        self.dir = cfg.data_dir / "speech"
        self.work = self.dir / "work"
        self.transcode = transcode_fn or transcode
        self.synth = synth_fn or tts_mod.synthesize
        self.voice = tts_mod.voice_of(cfg.tts_style, cfg.tts_voice)
        self.tools_ok = transcode_fn is not None or ffmpeg_path() is not None
        self.cond = threading.Condition()
        self.queue: "OrderedDict[str, Tuple[str, str]]" = OrderedDict()   # key -> (message id, text)
        self.working: Optional[str] = None
        self.failed: Dict[str, Tuple[float, str]] = {}                    # key -> (until, "unavailable" | "nothing")
        self.stop_event = threading.Event()
        self.wake = threading.Event()
        self.thread: Optional[threading.Thread] = None
        self.last_prune = 0.0
        if self.enabled:
            self.dir.mkdir(parents=True, exist_ok=True)
            shutil.rmtree(self.work, ignore_errors=True)  # half-made files from before a restart
            self.work.mkdir(parents=True, exist_ok=True)

    @property
    def configured(self) -> bool:
        return bool(self.cfg.tts_url)

    @property
    def enabled(self) -> bool:
        """What /v1/config reports as features.speech."""
        return self.configured and self.tools_ok

    def key(self, msg_id: str) -> str:
        """The cache file name: never the message id itself; a new voice or server makes new audio."""
        raw = "|".join((msg_id, self.cfg.tts_style, self.voice, "v3"))
        return hashlib.sha256(raw.encode("utf-8")).hexdigest()[:40]

    def path(self, key: str) -> Path:
        return self.dir / f"{key}.m4a"

    def reply_text(self, msg_id: str) -> Optional[Tuple[str, Optional[str]]]:
        """(text, speech) of a bot reply that is shown on the R1 (bridge_test answers never are), else None."""
        r = self.db.one("SELECT r.text, r.speech FROM replies r JOIN deliveries d ON d.id=r.event_id "
                        "WHERE r.msg_id=? AND d.type<>'bridge_test'", (msg_id,))
        return (r["text"], r["speech"]) if r else None

    def to_say(self, text: str, spoken: Optional[str]) -> str:
        """The bot's own `speech` when it has something readable, else the cleaned text (about 400 characters)."""
        said = speech_text(spoken, SPEECH_LIMIT) if spoken else ""
        return said or speech_text(text, self.cfg.speech_max_chars)

    # ----- the request side (API threads) -----
    def get(self, msg_id: str, wait: float = 0.0) -> Tuple[str, Optional[Tuple[BinaryIO, int]]]:
        """("audio", (open file, size)) | ("working", None) | ("not_found", None) | ("nothing", None) |
        ("unavailable", None)."""
        reply = self.reply_text(msg_id)
        if reply is None:
            return "not_found", None
        if not self.enabled:
            return "unavailable", None
        said = self.to_say(*reply)
        if not said:
            return "nothing", None
        key = self.key(msg_id)
        got = self._open(key)
        if got:
            return "audio", got
        deadline = time.monotonic() + max(0.0, wait)
        with self.cond:
            f = self.failed.get(key)
            if f and time.monotonic() < f[0]:
                return f[1], None
            self.failed.pop(key, None)
            if key != self.working and key not in self.queue:
                if len(self.queue) >= MAX_QUEUE:
                    LOG.warning("speech queue full (%d); msg=%s refused for now", MAX_QUEUE, msg_id)
                    return "unavailable", None
                self.queue[key] = (msg_id, said)
                self.wake.set()
            while key == self.working or key in self.queue:
                left = deadline - time.monotonic()
                if left <= 0:
                    break
                self.cond.wait(left)
            f = self.failed.get(key)
        got = self._open(key)
        if got:
            return "audio", got
        if f:
            return f[1], None
        return "working", None

    def _open(self, key: str) -> Optional[Tuple[BinaryIO, int]]:
        try:
            fh = open(self.path(key), "rb")
        except OSError:
            return None
        return fh, os.fstat(fh.fileno()).st_size

    # ----- the worker -----
    def start(self) -> None:
        if not self.enabled:
            return
        self.thread = threading.Thread(target=self._run, name="speech", daemon=True)
        self.thread.start()

    def stop(self) -> None:
        self.stop_event.set()
        self.wake.set()

    def _run(self) -> None:
        while not self.stop_event.is_set():
            try:
                did = self.step()
                if time.time() - self.last_prune >= PRUNE_EVERY_S:
                    self.prune()
            except Exception as e:  # never let the worker die
                LOG.warning("speech worker error type=%s", type(e).__name__)
                did = False
                self.stop_event.wait(2)
            if not did:
                self.wake.wait(60)
                self.wake.clear()

    def step(self) -> bool:
        """Make the oldest queued reply. Returns False when the queue is empty."""
        with self.cond:
            if not self.queue:
                return False
            key, (msg_id, text) = self.queue.popitem(last=False)
            self.working = key
        started = time.monotonic()
        outcome: Optional[Tuple[float, str]] = None
        try:
            size = self._make(key, text)
            LOG.info("speech made msg=%s chars=%d bytes=%d secs=%.1f", msg_id, len(text), size,
                     time.monotonic() - started)
        except tts_mod.TTSError as e:
            empty = e.kind == "empty"
            outcome = (time.monotonic() + (EMPTY_COOLDOWN_S if empty else FAIL_COOLDOWN_S),
                       "nothing" if empty else "unavailable")
            LOG.warning("speech failed msg=%s %s secs=%.1f", msg_id, e.short(), time.monotonic() - started)
        except Exception as e:
            outcome = (time.monotonic() + FAIL_COOLDOWN_S, "unavailable")
            LOG.warning("speech failed msg=%s type=%s", msg_id, type(e).__name__)
        finally:
            with self.cond:
                self.working = None
                if outcome:
                    self.failed[key] = outcome
                self.cond.notify_all()
        if outcome is None:
            self.prune()
        return True

    def _make(self, key: str, text: str) -> int:
        self.work.mkdir(parents=True, exist_ok=True)
        raw, out = self.work / f"{key}.src", self.work / f"{key}.m4a"
        try:
            self.synth(self.cfg.tts_style, self.cfg.tts_url, self.voice, text, raw, self.cfg.tts_timeout_s)
            self.transcode(raw, out)
            size = out.stat().st_size
            os.replace(out, self.path(key))
            return size
        finally:
            for p in (raw, out):
                try:
                    p.unlink()
                except OSError:
                    pass

    def prune(self, now: Optional[float] = None) -> int:
        """Remove cached audio older than speech_keep_days, then the oldest until the cache fits speech_max_bytes."""
        now = time.time() if now is None else now
        self.last_prune = now
        files = []
        try:
            for p in self.dir.glob("*.m4a"):
                try:
                    st = p.stat()
                except OSError:
                    continue
                files.append((st.st_mtime, st.st_size, p))
        except OSError:
            return 0
        files.sort()
        total = sum(f[1] for f in files)
        removed = 0
        for mtime, size, p in files:
            if mtime >= now - self.cfg.speech_keep_days * 86400 and total <= self.cfg.speech_max_bytes:
                break
            try:
                p.unlink()
            except OSError:
                continue
            total -= size
            removed += 1
        if removed:
            LOG.info("speech cache: removed %d old file(s), %d KB left", removed, total // 1024)
        return removed

    def describe(self) -> str:
        if not self.configured:
            return "off (TTS_URL is empty)"
        host = self.cfg.tts_url.split("://", 1)[-1]
        return (f"{self.cfg.tts_style} {host} voice={self.voice}" +
                ("" if self.tools_ok else " NO FFMPEG IN THIS IMAGE: rebuild it"))
