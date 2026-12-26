"""The library (docs/storage.md): copies with readable names, day records, problems, local clean-up, short ids."""
from __future__ import annotations

import io
import json
import os
import re
import sqlite3
import tempfile
import threading
import time
import unittest
from datetime import datetime
from pathlib import Path

from fakes import JPEG, MCP_TOKEN, TOKEN, Harness, fake_aac, fake_mp4, sha, uid
from r1bridge import egress
from r1bridge.config import ConfigError, load_config
from r1bridge.db import DB, SCHEMA
from r1bridge.doctor import doctor
from r1bridge.library import HEADER, Library, build_day
from r1bridge.util import tz

DAY = "2026/2026-12-17"


def at(hms: str, day: str = "2026-12-17") -> str:
    return f"{day}T{hms}.000+08:00"  # the tests run in Asia/Shanghai (fakes.make_config)


class LibraryBase(unittest.TestCase):
    mode = "live"
    over: dict = {}

    def setUp(self):
        self.libtmp = tempfile.TemporaryDirectory(prefix="r1b-lib-")
        self.lib_dir = Path(self.libtmp.name) / "My Library's Folder"
        self.lib_dir.mkdir()
        over = dict(library_dir=self.lib_dir, library_settle_s=0, library_max_wait_s=0)
        over.update(self.over)
        self.h = Harness(mode=self.mode, **over)
        self.c = self.h.client

    def tearDown(self):
        self.h.close()
        for p in self.lib_dir.parent.rglob("*"):  # undo chmods made by the tests
            if p.is_dir():
                p.chmod(0o700)
        if self.lib_dir.parent.exists():
            self.lib_dir.parent.chmod(0o700)
        self.libtmp.cleanup()

    @property
    def lib(self) -> Library:
        return self.h.app.library

    def run_library(self, rounds: int = 3) -> None:
        for _ in range(rounds):
            self.lib.retry_at = 0
            self.lib.step()

    def files(self) -> list:
        return sorted(str(p.relative_to(self.lib_dir)) for p in self.lib_dir.rglob("*") if p.is_file())

    def delivered(self, n: int):
        self.h.drive(lambda: len(self.h.hook.received) >= n, what=f"{n} deliveries", timeout=20)

    def record(self, day: str = "2026-12-17") -> str:
        return (self.lib_dir / day[:4] / day / f"{day}.md").read_text(encoding="utf-8")


class LayoutTest(LibraryBase):
    def test_recording_photo_clip_question_and_day_record(self):
        c, m = self.c, self.h.mcp
        audio, clip1, clip2 = fake_aac(40_000), fake_mp4(30_000, 3), fake_mp4(20_000, 4)
        rec = uid()
        pic = c.send_item(JPEG, "photo", parent_id=rec, offset_ms=3000, created_at=at("11:08:16"))
        c.send_item(audio, "recording", id=rec, duration_ms=125_000, created_at=at("11:06:24"))
        solo = c.send_item(JPEG, "photo", lens="out", created_at=at("12:00:00"))
        group, p1, p2 = uid(), uid(), uid()
        c.send_item(clip1, "video", id=p1, group_id=group, part=1, parts=2, lens="out", duration_ms=18_000,
                    created_at=at("15:20:03"))
        c.send_item(clip2, "video", id=p2, group_id=group, part=2, parts=2, lens="self", duration_ms=10_000,
                    created_at=at("15:20:18"))
        kf = c.send_item(JPEG, "keyframe", parent_id=p1, offset_ms=1000, created_at=at("15:20:04"))
        voice = c.send_item(fake_aac(6000, 9), "voice", duration_ms=3000, created_at=at("16:10:00"))
        q_voice, q_text = uid(), uid()
        c.req("POST", "/v1/messages", {"id": q_voice, "item_id": voice, "text": None, "created_at": at("16:10:01")})
        c.req("POST", "/v1/messages", {"id": q_text, "text": "When is the meeting tomorrow?", "item_id": None,
                                       "created_at": at("16:02:00")})
        self.delivered(5)  # recording, photo, clip, two questions
        m.call_json("reply_to_r1", event_id=rec, text="The meeting settled 3 things.")
        m.call_json("reply_to_r1", event_id=solo, text="A photo from the rear camera.")
        m.call_json("reply_to_r1", event_id=p1, text="Two people in the video.")
        m.call_json("reply_to_r1", event_id=q_text, text="Tomorrow at 10 am.")
        m.call_json("reply_to_r1", event_id=q_voice, text="Got the voice message.")
        # a bridge_test round trip never shows up in the library
        from r1bridge.doctor import selftest
        self.h.hook.on_receive = lambda p: p["type"] == "bridge_test" and m.call_json(
            "reply_to_r1", event_id=p["event_id"], text="ok")
        self.assertEqual(selftest(cfg=self.h.config(), out=io.StringIO(), wait_s=10), 0)
        self.run_library()

        expected = {f"{DAY}/11-06-24_recording.aac": audio, f"{DAY}/11-08-16_photo.jpg": JPEG,
                    f"{DAY}/12-00-00_photo.jpg": JPEG, f"{DAY}/15-20-03_video.mp4": clip1,
                    f"{DAY}/15-20-03_video-2.mp4": clip2}
        self.assertEqual(self.files(), sorted(list(expected) + [f"{DAY}/2026-12-17.md"]))  # no key frame, no voice
        for rel, data in expected.items():
            self.assertEqual((self.lib_dir / rel).read_bytes(), data, rel)
        for iid in (rec, pic, solo, p1, p2):
            it = self.h.item(iid)
            self.assertTrue(it["lib_at"] and it["lib_path"].startswith(DAY), iid)
        for iid in (kf, voice):
            self.assertIsNone(self.h.item(iid)["lib_at"])

        text = self.record()
        self.assertEqual(text.splitlines()[0], HEADER)
        self.assertIn("# 2026-12-17 Thursday", text)
        heads = re.findall(r"^## .*$", text, re.M)
        self.assertEqual(heads, [f"## 11:06 Recording · 2 min 5 s · {rec[:8]}", f"## 12:00 Photo · rear · {solo[:8]}",
                                 f"## 15:20 Video · 2 parts · 28 s · {p1[:8]}", f"## 16:02 Question · {q_text[:8]}",
                                 f"## 16:10 Question (voice) · {q_voice[:8]}"])
        sec = {h.split(" · ")[-1]: body for h, body in zip(heads, re.split(r"^## .*$", text, flags=re.M)[1:])}
        r = sec[rec[:8]]
        self.assertIn("Recording file: [11-06-24_recording.aac](11-06-24_recording.aac)", r)
        self.assertIn("Hello everyone. \\[photo 1 @ 0:03\\] Today we discuss the budget.", r)  # the transcript, markers kept
        self.assertIn("![photo 1 @ 0:03](11-08-16_photo.jpg)", r)
        self.assertIn("**Agent:** The meeting settled 3 things.", r)
        self.assertIn("![photo](12-00-00_photo.jpg)", sec[solo[:8]])
        v = sec[p1[:8]]
        self.assertIn("part 1 · rear: [15-20-03_video.mp4](15-20-03_video.mp4)", v)
        self.assertIn("part 2 · selfie: [15-20-03_video-2.mp4](15-20-03_video-2.mp4)", v)
        self.assertIn("**Part 2 · selfie**", v)
        self.assertIn("**Agent:** Two people in the video.", v)
        self.assertNotIn("keyframe", text)
        self.assertIn("**Me:** When is the meeting tomorrow?", sec[q_text[:8]])
        self.assertIn("**Agent:** Tomorrow at 10 am.", sec[q_text[:8]])
        self.assertIn("**Me:** Hello everyone.", sec[q_voice[:8]])
        for full in (rec, pic, solo, group, p1, p2, kf, voice, q_text, q_voice):
            self.assertNotIn(full, text)  # only the 8-character short ids
        for bad in ("bridge_test", "connection test", "/data", "media/", TOKEN, MCP_TOKEN, "http"):
            self.assertNotIn(bad, text)

        # the bot can use the short id from the heading for the two read tools, not for replies
        ev = m.call_json("get_r1_event", event_id=rec[:8])
        self.assertEqual(ev["event_id"], rec)
        if egress.Image is not None:
            res = m.call("get_r1_photo", event_id=rec[:13], n=1)
            self.assertFalse(res["isError"], res)
        self.assertIn("not found", m.call("reply_to_r1", event_id=rec[:8], text="x")["content"][0]["text"])

        # nothing changes: the record is not written again; a new answer rewrites it
        writes = []
        orig = self.lib._write_record
        self.lib._write_record = lambda day, content: (writes.append(day), orig(day, content))
        self.lib.step()
        self.assertEqual(writes, [])
        m.call_json("reply_to_r1", event_id=rec, text="Also: the budget is settled next week.")
        self.run_library()
        self.assertEqual(writes, ["2026-12-17"])
        self.assertIn("**Agent:** Also: the budget is settled next week.", self.record())

    def test_markdown_from_the_bot_or_the_transcript_stays_plain_text(self):
        self.h.asr.default = {"text": "# Title <b>bold</b> [link](https://x.test/a) `code`", "words": [], "segments": []}
        rec = self.c.send_item(fake_aac(9000), "recording", created_at=at("09:00:00"))
        self.delivered(1)
        self.h.mcp.call_json("reply_to_r1", event_id=rec, text="![x](https://tracker.test/p.png)\n<img src=x>\n*fine*")
        self.run_library()
        text = self.record()
        for bad in ("![x](", "<b>", "[link](", "\n# Title"):
            self.assertNotIn(bad, text)
        self.assertIsNone(re.search(r"(?<!\\)<", text))  # no raw HTML
        self.assertIn("\\#", text)
        self.assertIn("\\*fine\\*", text)


class NamesTest(LibraryBase):
    def test_same_second_bad_time_owner_files_and_mime_extensions(self):
        c = self.c
        a = c.send_item(JPEG, "photo", created_at=at("09:00:00"))
        b = c.send_item(JPEG + b"\0", "photo", created_at=at("09:00:00"))
        (self.lib_dir / DAY).mkdir(parents=True)
        owner = self.lib_dir / DAY / "10-00-00_photo.jpg"
        owner.write_bytes(b"the owner's own file")
        d = c.send_item(JPEG, "photo", created_at=at("10:00:00"))
        old = c.send_item(JPEG, "photo", created_at="2001-01-01T00:00:00+08:00")      # clock not set
        future = c.send_item(JPEG, "photo", created_at="2031-01-01T00:00:00+08:00")   # clock far ahead
        mp3 = c.send_item(fake_aac(5000), "recording", mime="audio/mpeg", created_at=at("09:30:00"))
        self.run_library()
        lp = {iid: self.h.item(iid)["lib_path"] for iid in (a, b, d, old, future, mp3)}
        self.assertEqual(lp[a], f"{DAY}/09-00-00_photo.jpg")
        self.assertEqual(lp[b], f"{DAY}/09-00-00_photo-2.jpg")
        self.assertEqual(lp[d], f"{DAY}/10-00-00_photo-2.jpg")
        self.assertEqual(owner.read_bytes(), b"the owner's own file")  # never overwritten
        today = datetime.now(tz()).strftime("%Y/%Y-%m-%d/")
        self.assertTrue(lp[old].startswith(today), lp[old])   # the receive time instead
        self.assertTrue(lp[future].startswith(today), lp[future])
        self.assertEqual(lp[mp3], f"{DAY}/09-30-00_recording.mp3")
        # noted once, never copied again: the owner may delete, rename and move files
        (self.lib_dir / lp[a]).unlink()
        (self.lib_dir / lp[b]).rename(self.lib_dir / DAY / "holiday.jpg")
        before = {iid: self.h.item(iid)["lib_at"] for iid in (a, b)}
        self.run_library()
        self.assertFalse((self.lib_dir / lp[a]).exists())
        self.assertFalse((self.lib_dir / lp[b]).exists())
        self.assertEqual({iid: self.h.item(iid)["lib_at"] for iid in (a, b)}, before)

    def test_copy_renamed_but_not_noted_is_not_copied_twice(self):
        pid = self.c.send_item(JPEG, "photo", created_at=at("08:00:00"))
        self.run_library()
        rel = self.h.item(pid)["lib_path"]
        self.h.app.db.exec("UPDATE items SET lib_at=NULL WHERE id=?", (pid,))  # as if it stopped right after rename
        self.run_library()
        self.assertEqual(self.h.item(pid)["lib_path"], rel)
        self.assertIsNotNone(self.h.item(pid)["lib_at"])
        self.assertEqual([f for f in self.files() if f.endswith(".jpg")], [rel])

    def test_damaged_working_copy_is_not_copied_and_does_not_stop_the_others(self):
        bad = self.c.send_item(JPEG, "photo", created_at=at("07:00:00"))
        good = self.c.send_item(JPEG + b"\1", "photo", created_at=at("07:00:01"))
        p = self.h.app.storage.path(self.h.item(bad)["rel_path"])
        p.write_bytes(b"X" * len(JPEG))  # same size, other bytes
        with self.assertLogs("r1-bridge.library", "WARNING") as logs:
            self.run_library(4)
        self.assertEqual(sum("not copied" in x for x in logs.output), 1)  # one warning, not one per try
        self.assertIsNone(self.h.item(bad)["lib_at"])
        self.assertIsNotNone(self.h.item(good)["lib_at"])
        self.assertEqual([f for f in self.files() if f.endswith(".jpg")], [f"{DAY}/07-00-01_photo.jpg"])
        self.assertIn("2026-12-17.md", " ".join(self.files()))  # the day is written; the bad one is marked
        self.assertIn("(photo not in the library yet)", self.record())


class OddPathTest(LibraryBase):
    def test_a_folder_named_like_the_day_record_stops_only_that_record(self):
        (self.lib_dir / DAY / "2026-12-17.md").mkdir(parents=True)
        a = self.c.send_item(JPEG, "photo", created_at=at("10:00:00"))
        with self.assertLogs("r1-bridge.library", "WARNING") as logs:
            self.run_library(3)
        self.assertEqual(sum("not written" in x for x in logs.output), 1)
        self.assertIsNone(self.lib.problem)
        self.assertIsNotNone(self.h.item(a)["lib_at"])
        b = self.c.send_item(JPEG + b"b", "photo", created_at=at("11:00:00", "2026-12-18"))
        self.run_library(2)
        self.assertIsNotNone(self.h.item(b)["lib_at"])
        self.assertIn("2026/2026-12-18/2026-12-18.md", self.files())
        self.assertTrue((self.lib_dir / DAY / "2026-12-17.md").is_dir())  # left as it was


class ProblemTest(LibraryBase):
    def test_missing_library_then_back_backfills_everything(self):
        self.lib_dir.rename(self.lib_dir.with_name("elsewhere"))
        rec = self.c.send_item(fake_aac(9000), "recording", created_at=at("10:00:00", "2026-12-16"))
        pid = self.c.send_item(JPEG, "photo", created_at=at("10:05:00", "2026-12-16"))
        self.delivered(2)  # uploads, transcription and delivery do not care
        self.h.mcp.call_json("reply_to_r1", event_id=rec, text="OK.")
        with self.assertLogs("r1-bridge.library", "WARNING") as logs:
            delays = []
            for _ in range(4):
                self.lib.retry_at = 0  # do not wait for the growing delay
                self.lib.step()
                delays.append(self.lib.delay)
        self.assertEqual(sum("missing" in x for x in logs.output), 1)
        self.assertEqual(delays, [10, 20, 40, 80])
        self.assertEqual(json.loads(self.h.app.db.meta_get("library_status"))["problem"], "missing")
        self.assertIsNone(self.h.item(rec)["lib_at"])
        out = io.StringIO()
        doctor(cfg=self.h.config(), out=out)
        self.assertIn("does not exist", out.getvalue())
        self.assertIn("Copying paused since", out.getvalue())
        # the folder comes back: everything that is already in the database goes in, with its day record
        self.lib_dir.with_name("elsewhere").rename(self.lib_dir)
        with self.assertLogs("r1-bridge.library", "INFO") as logs:
            self.run_library(2)
        self.assertTrue(any("usable again" in x for x in logs.output))
        self.assertEqual(self.files(), ["2026/2026-12-16/10-00-00_recording.aac", "2026/2026-12-16/10-05-00_photo.jpg",
                                        "2026/2026-12-16/2026-12-16.md"])
        self.assertIn("**Agent:** OK.", self.record("2026-12-16"))
        self.assertIsNone(json.loads(self.h.app.db.meta_get("library_status"))["problem"])
        self.assertIsNotNone(self.h.item(pid)["lib_at"])

    @unittest.skipIf(os.geteuid() == 0, "root can write anywhere")
    def test_read_only_library(self):
        self.lib_dir.chmod(0o555)
        pid = self.c.send_item(JPEG, "photo", created_at=at("10:00:00"))
        self.delivered(1)
        self.lib.step()
        self.assertEqual(self.lib.problem, "not_writable")
        self.assertIsNone(self.h.item(pid)["lib_at"])
        out = io.StringIO()
        doctor(cfg=self.h.config(), out=out)
        self.assertIn("is not writable", out.getvalue())
        self.lib_dir.chmod(0o700)
        self.run_library(1)
        self.assertIsNotNone(self.h.item(pid)["lib_at"])

    def test_full_library_disk_waits(self):
        pid = self.c.send_item(JPEG, "photo", created_at=at("10:00:00"))
        self.h.app.cfg.min_free_bytes = 1 << 62  # "less free space than MIN_FREE_GB"
        self.lib.step()
        self.assertEqual(self.lib.problem, "full")
        self.assertEqual(self.files(), [])
        self.h.app.cfg.min_free_bytes = 0
        self.run_library(1)
        self.assertIsNotNone(self.h.item(pid)["lib_at"])


class HangTest(LibraryBase):
    mode = "mock"
    over = {"mock_reply_delay_s": 0.2}

    def setUp(self):
        self.release = threading.Event()
        self.entered = threading.Event()
        orig = Library._check_root

        def hang(lib):
            self.entered.set()
            self.release.wait(60)  # a synced folder that does not answer
            return orig(lib)
        Library._check_root = hang
        self.addCleanup(setattr, Library, "_check_root", orig)
        self.addCleanup(self.release.set)
        self.over = dict(self.over, workers=True, with_hook=False)
        super().setUp()

    def test_a_hanging_library_blocks_nothing(self):
        self.assertTrue(self.entered.wait(10))
        c = self.c
        rec = uid()
        c.send_item(JPEG, "photo", parent_id=rec, offset_ms=1000)
        c.send_item(fake_aac(20_000), "recording", id=rec, duration_ms=8000)
        mid = uid()
        c.req("POST", "/v1/messages", {"id": mid, "text": "are you there", "item_id": None})
        end, replies = time.time() + 30, set()
        while time.time() < end and replies != {rec, mid}:
            replies = {e["message"]["reply_to"] for e in c.events(0, wait=1)["events"]
                       if e["type"] == "message" and e["message"]["role"] == "bot"}
        self.assertEqual(replies, {rec, mid})  # transcribed, delivered, answered
        self.assertEqual(c.req("GET", "/healthz")[:2], (200, {"ok": True}))
        self.assertTrue(self.h.app.library.thread.is_alive())
        self.assertEqual(self.files(), [])
        t0 = time.monotonic()
        self.h.app.stop()  # the stuck thread does not hold up a stop either
        self.assertLess(time.monotonic() - t0, 6)
        self.h.app = None
        self.release.set()

    def tearDown(self):
        if self.h.app is None:
            self.h.app = type("Stopped", (), {"stop": lambda s: None})()
        super().tearDown()


class CleanupTest(LibraryBase):
    over = {"local_keep_days": 30, "history_days": 30}

    def age(self, iids, days=31):
        db = self.h.app.db
        for iid in iids:
            it = self.h.item(iid)
            db.exec("UPDATE items SET stored_at=stored_at-? WHERE id=?", (days * 86400, iid))
            db.exec("UPDATE deliveries SET delivered=delivered-? WHERE id=?", (days * 86400, it["delivery_id"]))

    def working(self, iid) -> Path:
        return self.h.app.storage.path(self.h.item(iid)["rel_path"])

    def test_removed_only_when_finished_copied_and_still_in_the_library(self):
        c, m = self.c, self.h.mcp
        rec = uid()
        pic = c.send_item(JPEG, "photo", parent_id=rec, offset_ms=500, created_at=at("09:00:01"))
        c.send_item(fake_aac(9000), "recording", id=rec, created_at=at("09:00:00"))
        solo = c.send_item(JPEG + b"1", "photo", created_at=at("09:10:00"))
        wrong = c.send_item(JPEG + b"2", "photo", created_at=at("09:11:00"))
        gone = c.send_item(JPEG + b"3", "photo", created_at=at("09:12:00"))
        young = c.send_item(JPEG + b"4", "photo", created_at=at("09:13:00"))
        vid = c.send_item(fake_mp4(9000), "video", created_at=at("09:20:00"))
        kf = c.send_item(JPEG + b"5", "keyframe", parent_id=vid, offset_ms=100, created_at=at("09:20:01"))
        voice = c.send_item(fake_aac(3000, 7), "voice", created_at=at("09:30:00"))
        c.req("POST", "/v1/messages", {"id": uid(), "item_id": voice, "text": None})
        self.delivered(7)
        m.call_json("reply_to_r1", event_id=rec, text="fine")
        uncopied = c.send_item(JPEG + b"6", "photo", created_at=at("09:40:00"))
        self.h.drive(lambda: self.h.item(uncopied)["state"] == "forwarded", what="uncopied delivered")
        self.h.asr.plan = [("status", 503, None)] * 50  # the next one stays at "transcribing"
        unfinished = c.send_item(fake_aac(4000, 5), "recording", created_at=at("09:50:00"))
        self.h.step()
        self.assertEqual(self.h.item(unfinished)["state"], "transcribing")
        self.run_library()
        self.assertIsNotNone(self.h.item(unfinished)["lib_at"])  # copied before it is transcribed
        self.h.app.db.exec("UPDATE items SET lib_at=NULL, lib_path=NULL WHERE id=?", (uncopied,))
        self.age([rec, pic, solo, wrong, gone, vid, kf, voice, uncopied])
        db = self.h.app.db
        db.exec("UPDATE items SET stored_at=stored_at-? WHERE id=?", (31 * 86400, unfinished))
        (self.lib_dir / self.h.item(wrong)["lib_path"]).write_bytes(b"short")
        (self.lib_dir / self.h.item(gone)["lib_path"]).unlink()
        lib = self.lib
        why = {k: lib.refusal(self.h.item(v)) for k, v in dict(
            rec=rec, pic=pic, solo=solo, wrong=wrong, gone=gone, young=young, vid=vid, kf=kf, voice=voice,
            uncopied=uncopied, unfinished=unfinished).items()}
        self.assertEqual(why, {"rec": None, "pic": None, "solo": None, "vid": None,
                               "wrong": "library file has the wrong size", "gone": "library file missing",
                               "young": "younger than R1_LOCAL_KEEP_DAYS",
                               "kf": "keyframe is never copied to the library",
                               "voice": "voice is never copied to the library",
                               "uncopied": "not copied to the library", "unfinished": "not finished"})
        # library missing: nothing at all is removed
        self.lib_dir.rename(self.lib_dir.with_name("away"))
        self.assertEqual(lib.cleanup(), 0)
        self.assertEqual(lib.refusal(self.h.item(rec)), "library missing")
        self.lib_dir.with_name("away").rename(self.lib_dir)
        # keep days 0: nothing is removed
        self.h.app.cfg.local_keep_days = 0
        self.assertEqual(lib.cleanup(), 0)
        self.assertEqual(lib.refusal(self.h.item(rec)), "R1_LOCAL_KEEP_DAYS is 0")
        self.h.app.cfg.local_keep_days = 30
        everyone = [rec, pic, solo, wrong, gone, young, vid, kf, voice, uncopied, unfinished]
        self.assertTrue(all(self.working(i).exists() for i in everyone))
        files_before = self.files()
        self.assertEqual(lib.cleanup(), 4)
        for iid in everyone:
            removed = iid in (rec, pic, solo, vid)
            self.assertEqual(self.working(iid).exists(), not removed, iid)
            self.assertEqual(bool(self.h.item(iid)["local_gone"]), removed, iid)
            self.assertTrue(self.h.item(iid)["stored"])  # still "stored" for the R1
        self.assertEqual(self.files(), files_before)  # nothing in the library was touched
        self.assertEqual(lib.cleanup(), 0)
        st, js, _ = c.req("GET", f"/v1/items/{rec}")
        self.assertEqual((st, js["stored"], js["state"]), (200, True, "replied"))
        # past R1_HISTORY_DAYS the bot cannot ask for it; with a longer window it is told the photo is gone
        res = m.call("get_r1_photo", event_id=rec, n=1)
        self.assertIn("not found", res["content"][0]["text"])
        self.h.app.cfg.history_days = 100
        res = m.call("get_r1_photo", event_id=rec, n=1)
        self.assertIn("no longer on the Mac", res["content"][0]["text"])
        # the day record still links to the library copies
        self.run_library()
        self.assertIn("![photo 1 @ 0:00](09-00-01_photo.jpg)", self.record())


class ShortIdTest(LibraryBase):
    over = {"history_days": 7, "local_keep_days": 7}

    def add_delivered(self, eid, age_days=0.0, status="delivered"):
        spec = {"text": "x", "created_at": None, "received_at": None, "duration_ms": None, "photos": [], "extra": {}}
        now = time.time()
        self.h.app.db.exec("INSERT INTO deliveries(id, type, bot_id, ref_id, status, item_ids, spec, created, delivered) "
                           "VALUES(?,?,?,?,?,?,?,?,?)", (eid, "message", "agent", eid, status, "[]", json.dumps(spec),
                                                         now, now - age_days * 86400))

    def test_prefixes(self):
        m = self.h.mcp
        a, b = "1a2b3c4d-0000-4000-8000-00000000000a", "1a2b3c4d-1111-4000-8000-00000000000b"
        old, pending = "2b2b3c4d-0000-4000-8000-00000000000c", "3c2b3c4d-0000-4000-8000-00000000000d"
        self.add_delivered(a)
        self.add_delivered(b)
        self.add_delivered(old, age_days=8)
        self.add_delivered(pending, status="pending")

        def found(eid):
            res = m.call("get_r1_event", event_id=eid)
            return None if res["isError"] else json.loads(res["content"][0]["text"])["event_id"]
        self.assertEqual(found(a), a)
        self.assertIsNone(found("1a2b3c4d"))           # two events start like this
        self.assertEqual(found("1a2b3c4d-0"), a)
        self.assertEqual(found("1a2b3c4d-1111-4"), b)
        self.assertIsNone(found("1a2b3c4"))            # fewer than 8 characters
        self.assertIsNone(found("2b2b3c4d"))           # older than R1_HISTORY_DAYS
        self.assertIsNone(found("3c2b3c4d"))           # not delivered
        for bad in ("1a2b3c4%", "1a2b3c4_", "%%%%%%%%", "1A2B3C4D-0", "1a2b3c4d-0000-5", "1a2b3c4d 0", "1a2b3c4d0",
                    "", None, 12345678):
            self.assertIsNone(found(bad), bad)
        res = m.call("get_r1_photo", event_id="1a2b3c4d-0", n=1)
        self.assertIn("no photos", res["content"][0]["text"])  # found, it just has no photos
        res = m.call("reply_to_r1", event_id="1a2b3c4d-0", text="x")
        self.assertTrue(res["isError"])
        text = res["content"][0]["text"]
        self.assertIn("in the last 7 days", text)
        self.assertIn("first 8 or more characters", text)
        self.assertFalse(m.call("reply_to_r1", event_id=a, text="x")["isError"])
        tools = {t["name"]: t for t in m.rpc("tools/list")[1]["result"]["tools"]}
        self.assertIn("8 or more characters", tools["get_r1_event"]["inputSchema"]["properties"]["event_id"]["description"])
        self.assertIn("full event_id", tools["reply_to_r1"]["description"])


class ConfigDaysTest(unittest.TestCase):
    def env(self, **kw):
        e = {"R1_DEVICE_TOKEN": TOKEN, "BOTS_FILE": str(Path(__file__).resolve().parent.parent / "bots.example.json")}
        e.update(kw)
        return e

    def test_keep_days_at_least_history_days(self):
        cfg = load_config(self.env())
        self.assertEqual((cfg.history_days, cfg.local_keep_days, cfg.event_ttl_s), (30, 30, 30 * 86400))
        self.assertEqual((cfg.data_dir, cfg.library_dir), (Path("/data"), Path("/library")))
        cfg = load_config(self.env(LIBRARY_DIR="/somewhere else/with an 's", R1_HISTORY_DAYS="10",
                                   R1_LOCAL_KEEP_DAYS="0"))
        self.assertEqual((str(cfg.library_dir), cfg.event_ttl_s, cfg.local_keep_days),
                         ("/somewhere else/with an 's", 10 * 86400, 0))
        with self.assertRaises(ConfigError) as e:
            load_config(self.env(R1_HISTORY_DAYS="30", R1_LOCAL_KEEP_DAYS="7"))
        self.assertIn("R1_LOCAL_KEEP_DAYS", str(e.exception))
        self.assertIn("R1_HISTORY_DAYS", str(e.exception))
        for bad in ("-1", "x"):
            with self.assertRaises(ConfigError):
                load_config(self.env(R1_LOCAL_KEEP_DAYS=bad))
        with self.assertRaises(ConfigError):
            load_config(self.env(R1_HISTORY_DAYS="0"))


class AdditiveMigrationTest(unittest.TestCase):
    """The library only adds columns, a table and indexes: the previous image can still open the database."""
    OLD_INSERT = ("INSERT INTO items(id, kind, bot_id, created_at, received_at, mime, size_bytes, sha256, rel_path, "
                  "registered, last_activity, state, updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)")

    def test_upgrade_and_rollback(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / "r1-bridge.sqlite3"
            old = sqlite3.connect(str(path))
            old.executescript(SCHEMA)  # the version 2 shape (unchanged)
            old.execute("INSERT INTO meta(k, v) VALUES('schema', '2')")
            row = (uid(), "photo", "agent", at("10:00:00"), at("10:00:01"), "image/jpeg", len(JPEG), sha(JPEG),
                   "2026/12/17/photo-" + "0" * 32 + ".jpg", 1.0, 1.0, "stored", "x")
            old.execute(self.OLD_INSERT, row)
            old.commit()
            before = {t: [r[1] for r in old.execute(f"PRAGMA table_info({t})")] for t in ("items", "messages")}
            old.close()
            db = DB(path)
            self.assertEqual(db.meta_get("schema"), "5")
            for t, cols in before.items():
                now_cols = [r["name"] for r in db.all(f"PRAGMA table_info({t})")]
                self.assertEqual(now_cols[:len(cols)], cols)  # nothing renamed, dropped or moved
            self.assertTrue({"lib_path", "lib_at", "lib_day", "local_gone", "crop_key"} <= set(
                r["name"] for r in db.all("PRAGMA table_info(items)")))
            self.assertTrue({"crops", "crop_marks", "message_attachments"} <= {r["name"] for r in db.all(
                "SELECT name FROM sqlite_master WHERE type='table'")})
            self.assertIn("store_only", {r["name"] for r in db.all("PRAGMA table_info(items)")})
            self.assertEqual(db.item(row[0])["state"], "stored")
            db.exec("UPDATE items SET lib_day='2026-12-17', lib_path='x', lib_at=1 WHERE id=?", (row[0],))
            db.close()
            # the previous image starts on it: its schema script and its inserts still work
            prev = sqlite3.connect(str(path))
            prev.executescript(SCHEMA)
            prev.execute("INSERT OR REPLACE INTO meta(k, v) VALUES('schema', '2')")
            prev.execute(self.OLD_INSERT, (uid(),) + row[1:])
            self.assertEqual(prev.execute("SELECT COUNT(*) FROM items").fetchone()[0], 2)
            prev.commit()
            prev.close()
            db = DB(path)  # and back again
            self.assertEqual(db.meta_get("schema"), "5")
            self.assertEqual(db.item(row[0])["lib_path"], "x")
            db.close()


class DayRecordUnitTest(LibraryBase):
    def test_nothing_to_show_writes_nothing(self):
        kf = self.c.send_item(JPEG, "keyframe", created_at=at("10:00:00"))
        self.run_library()
        self.assertEqual(self.files(), [])
        self.assertIsNone(build_day(self.h.app.db, self.h.app.cfg, self.h.item(kf)["lib_day"]))

    def test_doctor_reports_the_library(self):
        self.c.send_item(JPEG, "photo", created_at=at("10:00:00"))
        self.run_library()
        out = io.StringIO()
        doctor(cfg=self.h.config(), out=out)
        text = out.getvalue()
        self.assertIn("is writable", text)
        self.assertIn("1 file(s) in the library, 0 waiting to be copied", text)
        self.assertIn("removed after 30 days", text)


if __name__ == "__main__":
    unittest.main()
