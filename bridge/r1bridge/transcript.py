"""Transcripts and ASR word timestamps: photo markers placed in a transcript (the bot's text), and a recording's
transcript cut into timed sentences (protocol 3.6, the R1's player)."""
from __future__ import annotations

import bisect
import json
import re
from typing import Any, Dict, List, Mapping, Optional, Sequence, Tuple

SENTENCE_END = "。！？!?；;\n"
CLAUSE_END = "，,：:、—"


def _word_spans(text: str, words: Sequence[Sequence]) -> List[Tuple[int, int, int, int]]:
    """(start_ms, end_ms, char_index, length) for each word found in `text`, in order.

    ASR words carry no punctuation and may differ slightly from the text after
    dictionary fixes, so a word that cannot be found nearby is skipped.
    """
    out: List[Tuple[int, int, int, int]] = []
    pos = 0
    lower = text.lower()
    if len(lower) != len(text):  # a few letters change length in lower case; the positions would not fit
        lower = ""
    for w in words:
        try:
            start_ms, token = int(w[0]), str(w[2]).strip()
        except (TypeError, ValueError, IndexError):
            continue
        try:
            end_ms = max(start_ms, int(w[1]))
        except (TypeError, ValueError):
            end_ms = start_ms
        if not token:
            continue
        idx = text.find(token, pos, pos + 40 + len(token))  # at most 40 characters further on
        if idx < 0 and lower:
            idx = lower.find(token.lower(), pos, pos + 40 + len(token))
        if idx < 0:
            continue
        out.append((start_ms, end_ms, idx, len(token)))
        pos = idx + len(token)
    return out


def _word_positions(text: str, words: Sequence[Sequence]) -> List[Tuple[int, int]]:
    """(start_ms, char_index) for each word found in `text`, in order."""
    return [(s, idx) for s, _, idx, _ in _word_spans(text, words)]


SNAP_MS = 5000


def _ends_sentence(s: str) -> bool:
    return any(ch in SENTENCE_END for ch in s) or re.search(r"[.!?]\s", s) is not None


def _ends_clause(s: str) -> bool:
    return any(ch in CLAUSE_END for ch in s)


def _snap(text: str, positions: List[Tuple[int, int]], k: int, earliest_ms: int) -> int:
    """Move the marker back to the nearest sentence start, else clause start, not earlier than earliest_ms."""
    for is_boundary in (_ends_sentence, _ends_clause):
        j = k
        while j >= 0 and positions[j][0] >= earliest_ms:
            if j == 0 or is_boundary(text[positions[j - 1][1]:positions[j][1]]):
                return j
            j -= 1
    return k


def _wide(ch: str) -> bool:
    return ch != "" and ord(ch) >= 0x2E80  # CJK text and punctuation need no spaces around a marker


def place_markers(text: str, words: Optional[Sequence[Sequence]], markers: Sequence[Tuple[int, str]],
                  snap_ms: int = SNAP_MS) -> str:
    """Insert `[label]` into `text` where the photo was taken.

    The marker goes before the first word spoken at/after the offset. If a
    sentence began at most `snap_ms` earlier it moves to that sentence start,
    otherwise to the nearest clause start (after a comma, colon or list comma, full-width ones too) in that
    window, so it does not
    split a word or phrase. markers:
    (offset_ms, label). Without usable timestamps the markers are appended at
    the end, in order, so nothing is ever dropped.
    """
    if not markers:
        return text
    markers = sorted(markers, key=lambda m: (m[0] if m[0] is not None else 1 << 62))
    positions = _word_positions(text, words or [])
    inserts: List[Tuple[int, str]] = []
    tail: List[str] = []
    for off, label in markers:
        if not positions or off is None:
            tail.append(label)
            continue
        k = next((i for i, (start_ms, _) in enumerate(positions) if start_ms >= off), None)
        if k is None:
            tail.append(label)
            continue
        k = _snap(text, positions, k, off - snap_ms)
        idx = positions[k][1]
        # step back over opening quotes/brackets/space so the marker sits between sentences/words
        while idx > 0 and text[idx - 1] in " \t“\"「『(（":
            idx -= 1
        inserts.append((idx, label))
    # sorted() is stable, so markers that land on the same word keep their offset order
    pieces: List[str] = []
    last, prev = 0, ""
    for idx, label in sorted(inserts, key=lambda x: x[0]):
        seg = text[last:idx]
        pieces.append(seg)
        if seg:
            prev = seg[-1]
        nxt = text[idx:idx + 1]
        lead = "" if (prev == "" or prev.isspace() or _wide(prev)) else " "
        if prev == "]":
            lead = " "  # two markers on the same spot
        trail = "" if (nxt == "" or nxt.isspace() or _wide(nxt)) else " "
        pieces.append(f"{lead}[{label}]{trail}")
        prev = trail[-1:] or "]"
        last = idx
    pieces.append(text[last:])
    result = "".join(pieces)
    if tail:
        sep = "\n" if result.strip() else ""
        result = result.rstrip() + sep + " ".join(f"[{t}]" for t in tail)
    return result.strip()


# ---------------------------------------------------------------- a recording's transcript for the R1 (protocol 3.6)
STOPS = "。！？!?；;…\n"           # a sentence ends after these
CLAUSES = "，,：:、—"               # where a long sentence may be cut
CLOSERS = "”’\"」』)）]】》"        # stay with the sentence they close
OPENERS = "“‘\"「『(（【《"         # go with the sentence they open
PAUSE_MS = 1200                    # a longer silence between two words ends a sentence too
PAUSE_MIN_CHARS = 6                # ... unless the sentence would be shorter than this
MAX_CHARS = 80                     # longer sentences are cut, at a comma or space if there is one
MARKER_RE = re.compile(r"[ \t]*\[(?:photo|late photo|key frame|late key frame|clip|frame)[^\[\]\n]{0,40}\][ \t]*")


def _drop_marker(m: "re.Match[str]") -> str:
    """A marker goes; a space stays between two Latin words, none next to Chinese text."""
    before, after = m.string[m.start() - 1:m.start()] if m.start() else "", m.string[m.end():m.end() + 1]
    return " " if before and after and not (_wide(before) or _wide(after) or after.isspace()) else ""


def _stop_cuts(text: str) -> List[int]:
    """Where a sentence begins after sentence-ending punctuation (Chinese and Latin), a line break or '. '."""
    cuts, i, n = [], 0, len(text)
    while i < n:
        ch = text[i]
        latin_dot = ch == "." and (i + 1 == n or text[i + 1].isspace())
        if ch in STOPS or latin_dot:
            j = i + 1
            while j < n and (text[j] in STOPS or text[j] in CLOSERS or text[j] == "."):
                j += 1
            cuts.append(j)
            i = j
        else:
            i += 1
    return cuts


def _word_start(text: str, idx: int) -> int:
    while idx > 0 and text[idx - 1] in OPENERS:
        idx -= 1
    return idx


def _split_long(text: str, s: int, e: int, starts: Sequence[int], max_chars: int) -> List[Tuple[int, int]]:
    """Cut text[s:e] into pieces of at most max_chars: after a comma, else at a space, else between two words,
    else simply at max_chars."""
    out = []
    while e - s > max_chars:
        lo, hi = s + max_chars * 2 // 5, s + max_chars
        cut = None
        for k in range(hi, lo, -1):  # after a comma (and what closes it)
            if text[k - 1] in CLAUSES:
                cut = k
                while cut < e and text[cut] in CLOSERS:
                    cut += 1
                break
        if cut is None:
            cut = next((k for k in range(hi, lo, -1) if text[k].isspace()), None)
        if cut is None:
            cut = next((k for k in reversed(starts) if lo < k <= hi), None)
        if cut is None:
            cut = hi
        out.append((s, cut))
        s = cut
    out.append((s, e))
    return out


def sentences(text: Optional[str], words: Optional[Sequence[Sequence]], *, pause_ms: int = PAUSE_MS,
              max_chars: int = MAX_CHARS) -> Tuple[List[Dict[str, Any]], bool]:
    """([{"t": start ms or None, "text": sentence}], timed): the transcript one sentence per item.

    Sentences end at 。！？!?；; '. ' and line breaks, and at a silence of `pause_ms` between two words; none is
    longer than about `max_chars` characters. `t` comes from the ASR word (or segment) times; a sentence that
    starts inside a long timed segment gets a time in proportion. Without usable times `timed` is False and
    every `t` is None. Photo markers such as [photo 1 @ 11:10] are left out."""
    text = MARKER_RE.sub(_drop_marker, text or "")
    spans = _word_spans(text, words or [])
    n = len(text)
    candidates = [(c, False) for c in _stop_cuts(text)]
    for a, b in zip(spans, spans[1:]):
        if b[0] - a[1] >= pause_ms:
            candidates.append((_word_start(text, b[2]), True))
    cuts, last = [], 0
    for pos, pause in sorted(candidates):
        if pos <= last or pos >= n:
            continue
        if pause and len(text[last:pos].strip()) < PAUSE_MIN_CHARS:
            continue
        cuts.append(pos)
        last = pos
    starts = [_word_start(text, sp[2]) for sp in spans]
    pieces: List[Tuple[int, int]] = []
    for s, e in zip([0] + cuts, cuts + [n]):
        while s < e and text[s].isspace():
            s += 1
        while e > s and text[e - 1].isspace():
            e -= 1
        if s >= e:
            continue
        if not any(ch.isalnum() for ch in text[s:e]) and pieces:  # stray punctuation joins the sentence before
            pieces[-1] = (pieces[-1][0], e)
            continue
        pieces.extend(_split_long(text, s, e, starts, max_chars))
    idxs = [sp[2] for sp in spans]
    out: List[Dict[str, Any]] = []
    prev_t = 0
    for s, e in pieces:
        said = " ".join(text[s:e].split())
        if not said:
            continue
        t: Optional[int] = None
        if spans:
            k = bisect.bisect_left(idxs, s)
            before = spans[k - 1] if k > 0 else None
            if before and before[2] < s < before[2] + before[3]:  # starts inside a timed word or segment
                st, en, idx, ln = before
                t = st + (en - st) * (s - idx) // max(1, ln)
            elif k < len(spans) and idxs[k] < e:
                t = spans[k][0]
            else:  # no timed word in it: it began when the speech before it ended
                t = before[1] if before else 0
            t = max(t, prev_t)
            prev_t = t
        out.append({"t": t, "text": said})
    return out, bool(spans) and bool(out)


def recording_transcript(it: Mapping[str, Any]) -> Dict[str, Any]:
    """GET /v1/items/{id}/transcript for a transcribed recording (protocol 3.6), from what the ASR step kept:
    asr_text and asr_words. A recording from before those columns has only `transcript` (markers are dropped)."""
    if it.get("asr_note"):
        text, words = "", []
    else:
        text = it.get("asr_text")
        if text is None:
            text = it.get("transcript") or ""
        try:
            words = json.loads(it.get("asr_words") or "[]")
        except ValueError:
            words = []
        if not isinstance(words, list):
            words = []
    segments, timed = sentences(text, words)
    if not timed:
        for seg in segments:
            seg["t"] = None
    duration = it.get("duration_ms")
    if duration is None and timed:
        duration = max((w[1] for w in words if isinstance(w, (list, tuple)) and len(w) > 1
                        and isinstance(w[1], int)), default=None)
    return {"id": it["id"], "duration_ms": duration, "timed": timed, "segments": segments}
