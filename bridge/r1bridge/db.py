"""SQLite (WAL) state: items, messages, deliveries, bot replies, events.

One connection guarded by a re-entrant lock; every public method is short.
Network calls never happen while the lock is held.
"""
from __future__ import annotations

import json
import logging
import sqlite3
import threading
import time
from contextlib import contextmanager
from pathlib import Path
from typing import Any, Dict, Iterator, List, Optional

from .util import iso_now

SCHEMA_VERSION = 5
DELIVERIES_DDL = """CREATE TABLE IF NOT EXISTS deliveries (
  id TEXT PRIMARY KEY, type TEXT NOT NULL, bot_id TEXT NOT NULL, ref_id TEXT NOT NULL,
  status TEXT NOT NULL, item_ids TEXT NOT NULL, spec TEXT NOT NULL,
  attempts INTEGER NOT NULL DEFAULT 0, next_at REAL NOT NULL DEFAULT 0, last_error TEXT,
  created REAL NOT NULL, delivered REAL
)"""
REPLIES_DDL = """CREATE TABLE IF NOT EXISTS replies (
  msg_id TEXT PRIMARY KEY, event_id TEXT NOT NULL, bot_id TEXT NOT NULL, text TEXT NOT NULL,
  text_hash TEXT NOT NULL, created REAL NOT NULL, UNIQUE (event_id, text_hash)
)"""
SCHEMA = """
CREATE TABLE IF NOT EXISTS meta (k TEXT PRIMARY KEY, v TEXT);
CREATE TABLE IF NOT EXISTS items (
  id TEXT PRIMARY KEY, kind TEXT NOT NULL, bot_id TEXT NOT NULL, created_at TEXT, received_at TEXT NOT NULL,
  mime TEXT, size_bytes INTEGER NOT NULL, sha256 TEXT NOT NULL, duration_ms INTEGER,
  parent_id TEXT, offset_ms INTEGER, group_id TEXT, part INTEGER, parts INTEGER, lens TEXT,
  rel_path TEXT NOT NULL, received_bytes INTEGER NOT NULL DEFAULT 0, stored INTEGER NOT NULL DEFAULT 0,
  registered REAL NOT NULL, last_activity REAL NOT NULL, stored_at REAL,
  state TEXT NOT NULL, transcript TEXT, error TEXT, updated_at TEXT NOT NULL,
  asr_attempts INTEGER NOT NULL DEFAULT 0, asr_perm_fail INTEGER NOT NULL DEFAULT 0, asr_next REAL NOT NULL DEFAULT 0,
  asr_text TEXT, asr_words TEXT, asr_note TEXT,
  delivery_id TEXT, photo_no INTEGER
);
CREATE INDEX IF NOT EXISTS items_parent ON items(parent_id);
CREATE INDEX IF NOT EXISTS items_group ON items(group_id);
CREATE INDEX IF NOT EXISTS items_state ON items(state, stored);
CREATE TABLE IF NOT EXISTS messages (
  id TEXT PRIMARY KEY, bot_id TEXT NOT NULL, created_at TEXT, received REAL NOT NULL, text TEXT, item_id TEXT,
  status TEXT NOT NULL, delivery_id TEXT
);
CREATE INDEX IF NOT EXISTS messages_status ON messages(status);
""" + DELIVERIES_DDL + """;
CREATE INDEX IF NOT EXISTS deliveries_status ON deliveries(status, next_at);
""" + REPLIES_DDL + """;
CREATE INDEX IF NOT EXISTS replies_bot ON replies(bot_id, created);
CREATE TABLE IF NOT EXISTS mock_replies (event_id TEXT PRIMARY KEY, text TEXT NOT NULL, due REAL NOT NULL);
CREATE TABLE IF NOT EXISTS events (
  seq INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT NOT NULL, body TEXT NOT NULL, created REAL NOT NULL
);
"""
# Version 3 (the library, docs/storage.md) only ADDS columns, a table and indexes, so an image of version 2
# can still open the database after a rollback (it ignores what it does not know).
V3_COLUMNS = (
    ("items", "lib_path", "TEXT"),      # where the original was put in the library (relative path)
    ("items", "lib_at", "REAL"),        # when it was copied and verified; set once, never copied again
    ("items", "lib_day", "TEXT"),       # the day record (YYYY-MM-DD) this item belongs to
    ("items", "local_gone", "REAL"),    # when the working copy was removed by the local clean-up
    ("messages", "lib_day", "TEXT"),
)
V3_SCHEMA = """
CREATE TABLE IF NOT EXISTS library_days (day TEXT PRIMARY KEY, digest TEXT NOT NULL, written REAL NOT NULL);
CREATE INDEX IF NOT EXISTS items_lib_day ON items(lib_day);
CREATE INDEX IF NOT EXISTS items_lib_path ON items(lib_path);
CREATE INDEX IF NOT EXISTS messages_lib_day ON messages(lib_day);
"""
# Version 4 (crops, protocol 3.5; spoken replies, protocol 4.1) adds columns and two tables, again without
# changing anything old.
V4_COLUMNS = (
    ("items", "crop_key", "TEXT"),      # the box the R1 shows now: NULL = never cropped, 'original' = no box
    ("replies", "speech", "TEXT"),      # what the bot wrote to be read aloud (reply_to_r1 speech), else NULL
    ("replies", "style", "TEXT"),       # voice | text as shown on the R1; NULL for replies from before 0.4.0
)
V4_SCHEMA = """
CREATE TABLE IF NOT EXISTS crops (
  item_id TEXT NOT NULL, ckey TEXT NOT NULL, ratio TEXT NOT NULL, x REAL, y REAL, w REAL, h REAL,
  requested REAL NOT NULL, state TEXT NOT NULL, work TEXT, lib_path TEXT, done REAL,
  attempts INTEGER NOT NULL DEFAULT 0, next_at REAL NOT NULL DEFAULT 0, error TEXT,
  PRIMARY KEY (item_id, ckey)
);
CREATE INDEX IF NOT EXISTS crops_state ON crops(state, next_at);
CREATE INDEX IF NOT EXISTS crops_lib_path ON crops(lib_path);
CREATE TABLE IF NOT EXISTS crop_marks (item_id TEXT PRIMARY KEY);
"""
# Version 5 (bridge 2.2.0, spec 0.5.0): items stored but not sent to the bot, and photos or clips attached to a
# chat message. Again only a column and a table. A store-only item also gets its own id as delivery_id, so every
# "not delivered yet" query (delivery_id IS NULL), the previous version's included, leaves it alone.
V5_COLUMNS = (
    ("items", "store_only", "INTEGER"),  # 1 = registered with to_bot:false (or a key frame of such a clip)
)
V5_SCHEMA = """
CREATE TABLE IF NOT EXISTS message_attachments (
  message_id TEXT NOT NULL, n INTEGER NOT NULL, item_id TEXT NOT NULL, PRIMARY KEY (message_id, n)
);
CREATE INDEX IF NOT EXISTS message_attachments_item ON message_attachments(item_id);
"""
ITEM_PUBLIC = ("id", "kind", "state", "stored", "received_bytes", "transcript", "error", "updated_at")


def item_public(row: Dict[str, Any]) -> Dict[str, Any]:
    """Protocol section 3.4 body (plus a few optional fields, allowed by section 7)."""
    out = {k: row.get(k) for k in ITEM_PUBLIC}
    out["stored"] = bool(row.get("stored"))
    out["bot_id"] = row.get("bot_id")
    out["size_bytes"] = row.get("size_bytes")
    for k in ("parent_id", "group_id"):
        if row.get(k):
            out[k] = row[k]
    return out


class DB:
    def __init__(self, path: Path):
        self.path = path
        self.lock = threading.RLock()
        self.cond = threading.Condition(threading.Lock())  # new-event notifications
        self.conn = sqlite3.connect(str(path), timeout=30, isolation_level=None, check_same_thread=False)
        self.conn.row_factory = sqlite3.Row
        with self.lock:
            self.conn.execute("PRAGMA journal_mode=WAL")
            self.conn.execute("PRAGMA synchronous=FULL")
            self.conn.execute("PRAGMA foreign_keys=OFF")
            self.conn.executescript(SCHEMA)
            self._migrate_v3()
            self._add_columns(V4_COLUMNS)
            self.conn.executescript(V4_SCHEMA)
            self._add_columns(V5_COLUMNS)
            self.conn.executescript(V5_SCHEMA)
            self.conn.execute("INSERT OR REPLACE INTO meta(k, v) VALUES('schema', ?)", (str(SCHEMA_VERSION),))
        self._pending_notify = False

    def _migrate_v3(self) -> None:
        """Additive only (new columns, table, indexes); safe to run on every start."""
        self._add_columns(V3_COLUMNS)
        self.conn.executescript(V3_SCHEMA)

    def _add_columns(self, columns: tuple) -> None:
        missing = [(t, c, typ) for t, c, typ in columns
                   if c not in {r[1] for r in self.conn.execute(f"PRAGMA table_info({t})")}]
        if missing:
            self.conn.execute("BEGIN IMMEDIATE")
            try:
                for t, c, typ in missing:
                    self.conn.execute(f"ALTER TABLE {t} ADD COLUMN {c} {typ}")
                self.conn.execute("COMMIT")
            except BaseException:
                self.conn.execute("ROLLBACK")
                raise

    def close(self) -> None:
        with self.lock:
            try:
                self.conn.close()
            except Exception:
                pass

    # ----- primitives -----
    @contextmanager
    def tx(self) -> Iterator[sqlite3.Connection]:
        with self.lock:
            self.conn.execute("BEGIN IMMEDIATE")
            try:
                yield self.conn
            except BaseException:
                self.conn.execute("ROLLBACK")
                self._pending_notify = False
                raise
            else:
                self.conn.execute("COMMIT")
                notify, self._pending_notify = self._pending_notify, False
        if notify:
            with self.cond:
                self.cond.notify_all()

    def one(self, sql: str, args: tuple = ()) -> Optional[Dict[str, Any]]:
        with self.lock:
            r = self.conn.execute(sql, args).fetchone()
        return dict(r) if r else None

    def all(self, sql: str, args: tuple = ()) -> List[Dict[str, Any]]:
        with self.lock:
            return [dict(r) for r in self.conn.execute(sql, args).fetchall()]

    def exec(self, sql: str, args: tuple = ()) -> None:
        with self.tx() as c:
            c.execute(sql, args)

    # ----- meta -----
    def meta_get(self, k: str) -> Optional[str]:
        r = self.one("SELECT v FROM meta WHERE k=?", (k,))
        return r["v"] if r else None

    def meta_set(self, k: str, v: str) -> None:
        self.exec("INSERT INTO meta(k,v) VALUES(?,?) ON CONFLICT(k) DO UPDATE SET v=excluded.v", (k, v))

    # ----- events -----
    def add_event(self, c: sqlite3.Connection, etype: str, body: Dict[str, Any]) -> int:
        """Must be called inside tx(); listeners are woken after COMMIT."""
        cur = c.execute("INSERT INTO events(type, body, created) VALUES(?,?,?)",
                        (etype, json.dumps(body, ensure_ascii=False), time.time()))
        self._pending_notify = True
        return int(cur.lastrowid)

    def last_seq(self) -> int:
        r = self.one("SELECT seq FROM sqlite_sequence WHERE name='events'")
        return int(r["seq"]) if r else 0

    def events_after(self, after: int, limit: int = 200) -> List[Dict[str, Any]]:
        rows = self.all("SELECT seq, type, body FROM events WHERE seq > ? ORDER BY seq LIMIT ?", (after, limit))
        out = []
        for r in rows:
            ev = {"seq": r["seq"], "type": r["type"]}
            ev.update(json.loads(r["body"]))
            out.append(ev)
        return out

    def wait_events(self, after: int, timeout: float) -> None:
        deadline = time.monotonic() + timeout
        with self.cond:
            while True:
                if self.last_seq() > after:
                    return
                left = deadline - time.monotonic()
                if left <= 0:
                    return
                self.cond.wait(min(left, 5.0))

    def prune_events(self, keep: int) -> int:
        last = self.last_seq()
        if last <= keep:
            return 0
        with self.tx() as c:
            cur = c.execute("DELETE FROM events WHERE seq <= ?", (last - keep,))
            return cur.rowcount

    # ----- items -----
    def item(self, item_id: str) -> Optional[Dict[str, Any]]:
        return self.one("SELECT * FROM items WHERE id=?", (item_id,))

    def set_item(self, c: sqlite3.Connection, item_id: str, *, emit: bool = True, **fields: Any) -> Dict[str, Any]:
        """Update an item inside tx(); emits an `item` event when state/error/transcript changed."""
        before = c.execute("SELECT * FROM items WHERE id=?", (item_id,)).fetchone()
        if before is None:
            raise KeyError(item_id)
        before = dict(before)
        public_change = any(k in fields and fields[k] != before.get(k)
                            for k in ("state", "error", "transcript", "stored", "received_bytes"))
        if public_change:
            fields["updated_at"] = iso_now()
        if fields:
            cols = ", ".join(f"{k}=?" for k in fields)
            c.execute(f"UPDATE items SET {cols} WHERE id=?", (*fields.values(), item_id))
        after = dict(before)
        after.update(fields)
        if emit and public_change and any(k in fields and fields[k] != before.get(k)
                                          for k in ("state", "error", "transcript", "stored")):
            self.add_event(c, "item", {"item": item_public(after)})
        return after
