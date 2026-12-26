"""Store-only items and photos or clips attached to a chat message (protocol 3.1 and 4, docs/spec-0.5.0.md 1-2).

Store only: a photo or clip registered with `to_bot: false`, and the key frames of such a clip, are stored,
copied to the library and (a clip) transcribed like any other item, but no event is made for them. Such an item
gets its own id as delivery_id, so every query for "not delivered yet" (delivery_id IS NULL), those of the
previous version included, passes it by; the column store_only says why.

Attachments: POST /v1/messages may name 1 to 4 photos or clips (taken under any bot). The message is accepted only when
they are stored (a clip: all its parts and the key frames it has), then waits in the pipeline (status
waiting_attach) for its spoken question and the clips' transcripts. The bot sees the photos and the clips' key
frames, numbered in order, through this message's event only; a clip itself is never sent or served.
"""
from __future__ import annotations

import math
from typing import Any, Dict, List, Optional, Sequence, Set, Tuple

from .util import is_uuid4

MAX = 4
KINDS = ("photo", "video")
DONE = ("transcribed", "forwarded", "replied")   # a clip part's transcript exists (or was given up)
ACTIVE_S = 600.0                                 # an upload that moved this recently is still coming


class BadAttachment(Exception):
    """422 bad_attachment: the message names something that cannot be attached."""


# ---------------------------------------------------------------- store only (registration)
def store_only_for(c: Any, kind: str, parent: Optional[str], group: Optional[str], to_bot: Any) -> int:
    """1 when a newly registered item is store-only. Runs inside the registration transaction (`c`).

    Only photos and clips without a parent use their own `to_bot`; the parts of a clip follow its first part; a
    key frame follows its clip, and until the clip is registered its own `to_bot: false` stands in for it."""
    off = to_bot is False
    if parent:
        p = c.execute("SELECT kind, store_only FROM items WHERE id=?", (parent,)).fetchone()
        if p is not None:
            return 1 if p["kind"] == "video" and p["store_only"] else 0
        return 1 if kind == "keyframe" and off else 0
    if kind not in KINDS:
        return 0
    if kind == "video" and group:
        first = c.execute("SELECT store_only FROM items WHERE kind='video' AND (group_id=? OR id=?) "
                          "ORDER BY registered LIMIT 1", (group, group)).fetchone()
        if first is not None:
            return 1 if first["store_only"] else 0
    return 1 if off else 0


def follow_clip(c: Any, video_id: str, store_only: int) -> None:
    """Key frames (and any photo) that arrived before their clip take the clip's choice; never one that already
    went to the bot."""
    c.execute("UPDATE items SET store_only=?, delivery_id=CASE WHEN ?=1 THEN id ELSE NULL END WHERE parent_id=? "
              "AND kind IN ('keyframe','photo') AND (delivery_id IS NULL OR (store_only=1 AND delivery_id=id))",
              (store_only, store_only, video_id))


# ---------------------------------------------------------------- attachments (POST /v1/messages)
def parse(raw: Any) -> List[str]:
    """The ids of `attachments`; [] when the field is missing, null or empty. Raises BadAttachment."""
    if raw is None or raw == []:
        return []
    if not isinstance(raw, list) or len(raw) > MAX:
        raise BadAttachment(f"attachments must be a list of 1 to {MAX} item ids")
    if not all(is_uuid4(a) for a in raw):
        raise BadAttachment("attachments must be item ids (lowercase UUID v4)")
    if len(set(raw)) != len(raw):
        raise BadAttachment("the same item is attached twice")
    return list(raw)


def clip_parts(db: Any, it: Dict[str, Any]) -> List[Dict[str, Any]]:
    """Every registered part of the clip `it` belongs to, in part order."""
    g = it.get("group_id") or it["id"]
    rows = db.all("SELECT * FROM items WHERE kind='video' AND (group_id=? OR id=?)", (g, g))
    if not any(r["id"] == it["id"] for r in rows):
        rows.append(it)
    return sorted(rows, key=lambda m: (m["part"] or 1, m["registered"]))


def check(db: Any, ids: Sequence[str], bot_id: str) -> List[Dict[str, Any]]:
    """The attached items, in order. Raises BadAttachment for an unknown id, a kind other than a photo or clip,
    an item with a parent (a recording's photo, a key frame), or one clip named twice. The item may have been
    taken while another bot was chosen: a stored photo belongs to the owner, and attaching it is what shows it
    to this bot."""
    out, clips = [], set()
    for a in ids:
        it = db.item(a)
        if it is None:
            raise BadAttachment("an attachment is not a registered item")
        if it["kind"] not in KINDS or it["parent_id"]:
            raise BadAttachment("only photos and clips (without parent_id) can be attached")
        if it["kind"] == "video":
            g = it["group_id"] or it["id"]
            if g in clips:
                raise BadAttachment("two parts of the same clip are attached")
            clips.add(g)
        out.append(it)
    return out


def not_ready(db: Any, cfg: Any, items: Sequence[Dict[str, Any]], now: float) -> Optional[Tuple[str, int]]:
    """(item id, seconds to wait) while an attachment is not complete (409 incomplete), else None.

    A clip is complete the way a clip event is (pipeline._videos): its parts are stored (or the missing ones gave
    up), KEYFRAME_GRACE_S has passed since its last part was stored, so the R1 had time to register its key
    frames, and every key frame it registered is stored (or has not moved for a while)."""
    for it in items:
        if not it["stored"]:
            return it["id"], 10
        if it["kind"] != "video":
            continue
        members = clip_parts(db, it)
        stored = [m for m in members if m["stored"]]
        first = min(m["stored_at"] or 0 for m in stored)
        last = max(m["stored_at"] or 0 for m in stored)
        expected = max([m["parts"] or 1 for m in members] + [1])
        have = {m["part"] or 1 for m in stored}
        if not all(p in have for p in range(1, expected + 1)) and now - first < cfg.video_group_timeout_s:
            return it["id"], 30
        if any(not m["stored"] and now - m["last_activity"] < ACTIVE_S for m in members):
            return it["id"], 10
        if now < last + cfg.keyframe_grace_s:
            return it["id"], max(1, min(60, math.ceil(last + cfg.keyframe_grace_s - now)))
        q = ",".join("?" * len(stored))
        frames_now = db.all(f"SELECT stored, last_activity FROM items WHERE kind='keyframe' AND parent_id IN ({q})",
                            tuple(m["id"] for m in stored))
        if any(not f["stored"] and now - f["last_activity"] < ACTIVE_S for f in frames_now) and \
                now - last < cfg.attach_wait_max_s:
            return it["id"], 10
    return None


# ---------------------------------------------------------------- what the bot sees
def attached(db: Any, message_id: str) -> List[Tuple[int, Dict[str, Any]]]:
    """(n, item) of a message's attachments, in order."""
    out = []
    for r in db.all("SELECT n, item_id FROM message_attachments WHERE message_id=? ORDER BY n", (message_id,)):
        it = db.item(r["item_id"])
        if it is not None:
            out.append((r["n"], it))
    return out


def frames(db: Any, parts: Sequence[Dict[str, Any]]) -> List[Dict[str, Any]]:
    """The stored key frames of these clip parts, in the order they appear in the clip."""
    if not parts:
        return []
    starts, acc = {}, 0
    for p in parts:
        starts[p["id"]] = acc
        acc += p["duration_ms"] or 0
    q = ",".join("?" * len(parts))
    rows = db.all(f"SELECT * FROM items WHERE kind='keyframe' AND stored=1 AND parent_id IN ({q})",
                  tuple(p["id"] for p in parts))
    return sorted(rows, key=lambda k: (starts.get(k["parent_id"], 0) + (k["offset_ms"] or 0), k["registered"]))


def clip_text(parts: Sequence[Dict[str, Any]]) -> str:
    """What was said in a clip, as one line; "" when nothing was recognised or the transcription gave up."""
    said = [" ".join((p["asr_text"] or "").split()) for p in parts if not p["asr_note"]]
    return " ".join(t for t in said if t)


def plan(db: Any, items: Sequence[Tuple[int, Dict[str, Any]]]) -> Tuple[List[Dict[str, Any]], List[str], bool]:
    """(photos as in a delivery spec, `[clip N sound] …` lines, whether a clip is still being transcribed).

    Photo N is "photo N"; clip N gives its key frames as "clip N · frame K"; `n` counts the pictures from 1."""
    photos: List[Dict[str, Any]] = []
    lines: List[str] = []
    pending = False
    for n, it in items:
        if it["kind"] == "photo":
            photos.append({"n": len(photos) + 1, "item_id": it["id"], "title": f"photo {n}", "offset_ms": None})
            continue
        parts = [p for p in clip_parts(db, it) if p["stored"]]
        for k, f in enumerate(frames(db, parts), 1):
            photos.append({"n": len(photos) + 1, "item_id": f["id"], "title": f"clip {n} · frame {k}",
                           "offset_ms": None})
        if any(p["state"] not in DONE for p in parts):
            pending = True
        said = clip_text(parts)
        if said:
            lines.append(f"[clip {n} sound] {said}")
    return photos, lines, pending


def allowed(db: Any, message_id: str) -> Set[str]:
    """The pictures a message's event may show: its photos and its clips' key frames. Never a clip itself."""
    ids: Set[str] = set()
    for _, it in attached(db, message_id):
        if it["kind"] == "photo":
            ids.add(it["id"])
        elif it["kind"] == "video":
            ids |= {f["id"] for f in frames(db, [p for p in clip_parts(db, it) if p["stored"]])}
    return ids


def crop_box(db: Any, it: Dict[str, Any]) -> Optional[Tuple[float, float, float, float]]:
    """The box the R1 shows now for a photo, or for the clip part a key frame comes from; None = whole picture."""
    src: Optional[Dict[str, Any]] = it
    if it["kind"] == "keyframe":
        src = db.item(it["parent_id"]) if it.get("parent_id") else None
    if not src or src["kind"] not in KINDS:
        return None
    key = src.get("crop_key")
    if not key or key == "original":
        return None
    r = db.one("SELECT x, y, w, h FROM crops WHERE item_id=? AND ckey=?", (src["id"], key))
    if not r or any(r[k] is None for k in ("x", "y", "w", "h")):
        return None
    return r["x"], r["y"], r["w"], r["h"]


def attached_as(db: Any, iid: str) -> List[str]:
    """The ids under which item `iid` may be named in `attachments`: itself, and for a clip part every part."""
    it = db.one("SELECT id, kind, group_id FROM items WHERE id=?", (iid,))
    if not it:
        return []
    if it["kind"] == "video" and it["group_id"]:
        return [r["id"] for r in db.all("SELECT id FROM items WHERE kind='video' AND (group_id=? OR id=?)",
                                        (it["group_id"], it["group_id"]))]
    return [it["id"]]
