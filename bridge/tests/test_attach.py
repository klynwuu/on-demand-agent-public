"""Bridge 2.2.0 (docs/spec-0.5.0.md): photos and clips that are stored but not sent to the bot, photos and clips
attached to a chat message, and a recording's transcript in timed sentences (protocol 3.1, 3.6, 4)."""
from __future__ import annotations

import base64
import io
import json
import tempfile
import time
import unittest
from pathlib import Path

from PIL import Image

from fakes import JPEG, MCP_TOKEN, SCRIPT_TEXT, Client, Harness, fake_aac, fake_mp4, uid
from r1bridge.transcript import recording_transcript, sentences
from r1bridge.webhook import mock_reply_text


def at(hms: str) -> str:
    return f"2026-12-17T{hms}.000+08:00"


def jpeg(w: int, h: int, color=(200, 30, 30), left=None, exif: bool = False) -> bytes:
    """A JPEG of w x h; `left` paints the left eighth in another colour (to see a crop)."""
    im = Image.new("RGB", (w, h), color)
    if left:
        im.paste(left, (0, 0, w // 8, h))
    buf = io.BytesIO()
    kw = {}
    if exif:
        e = Image.Exif()
        e[0x010F] = "PhoneMaker"
        kw["exif"] = e
    im.save(buf, "JPEG", quality=92, **kw)
    return buf.getvalue()


def image_of(res: dict) -> Image.Image:
    data = base64.b64decode([c for c in res["content"] if c["type"] == "image"][0]["data"])
    im = Image.open(io.BytesIO(data))
    im.load()
    return im


class Base(unittest.TestCase):
    over: dict = {}
    mode = "live"

    def setUp(self):
        self.h = Harness(mode=self.mode, **self.over)
        self.c = self.h.client
        self.m = self.h.mcp

    def tearDown(self):
        self.h.close()

    def settle(self, rounds: int = 40) -> None:
        for _ in range(rounds):
            if not self.h.step():
                return

    def photo(self, data: bytes = JPEG, **kw) -> str:
        kw.setdefault("to_bot", False)
        return self.c.send_item(data, "photo", **kw)

    def clip(self, frames: int = 2, **kw):
        kw.setdefault("to_bot", False)
        vid = self.c.send_item(fake_mp4(3000), "video", duration_ms=4000, **kw)
        kfs = [self.c.send_item(jpeg(64, 48, (40 * i, 200, 30)), "keyframe", parent_id=vid, offset_ms=1000 * i)
               for i in range(frames)]
        return vid, kfs

    def transcribed(self, iid: str) -> None:
        self.h.drive(lambda: self.h.item(iid)["state"] in ("transcribed", "forwarded", "replied"), what="transcribed")

    def message(self, attachments, text=None, item_id=None, mid=None, bot_id="agent"):
        mid = mid or uid()
        st, js, hd = self.c.req("POST", "/v1/messages", {"id": mid, "bot_id": bot_id, "created_at": at("12:05:00"),
                                                         "text": text, "item_id": item_id,
                                                         "attachments": attachments})
        return mid, st, js, hd

    def hooks(self, kind=None):
        return [p for p in self.h.hook.received if kind is None or p["type"] == kind]

    def delivered_message(self, n: int = 1) -> dict:
        self.h.drive(lambda: len(self.hooks("message")) >= n, what="message delivered", timeout=15)
        return self.hooks("message")[n - 1]

    def attached(self, mid: str):
        return [r["item_id"] for r in self.h.app.db.all(
            "SELECT item_id FROM message_attachments WHERE message_id=? ORDER BY n", (mid,))]


# ---------------------------------------------------------------- 1. store only
class StoreOnlyTest(Base):
    def test_config_lists_the_new_features(self):
        st, js, _ = self.c.req("GET", "/v1/config")
        self.assertEqual(st, 200)
        for k in ("store_only", "attach", "transcript"):
            self.assertIs(js["features"][k], True, k)

    def test_photo_is_stored_but_never_sent(self):
        pid = self.photo()
        self.settle()
        self.assertEqual(self.hooks(), [])
        it = self.h.item(pid)
        self.assertEqual((it["state"], it["store_only"]), ("stored", 1))
        self.assertEqual(it["delivery_id"], pid)  # so no "not delivered yet" query, old or new, picks it up
        self.assertIsNone(self.h.app.db.one("SELECT id FROM deliveries WHERE id=?", (pid,)))
        res = self.m.call("get_r1_event", event_id=pid)
        self.assertTrue(res["isError"])
        self.assertIn("not found", res["content"][0]["text"])
        self.assertTrue(self.m.call("get_r1_photo", event_id=pid, n=1)["isError"])
        # an older app sends no to_bot: as before, the photo goes to the bot
        old = self.c.send_item(JPEG, "photo")
        self.h.drive(lambda: len(self.hooks()) == 1, what="old app photo")
        self.assertEqual(self.hooks()[0]["event_id"], old)
        self.assertFalse(self.h.item(old)["store_only"])
        self.assertEqual(self.h.item(old)["state"], "forwarded")

    def test_only_false_means_store_only(self):
        for value in (True, None, 0, "false"):
            pid = self.c.send_item(jpeg(8, 8, (1, 2, 3)), "photo", to_bot=value)
            self.assertFalse(self.h.item(pid)["store_only"], repr(value))

    def test_clip_is_transcribed_and_its_key_frames_follow_it(self):
        vid, kfs = self.clip()
        self.transcribed(vid)
        self.settle()
        self.assertEqual(self.hooks(), [])
        self.assertEqual(self.h.item(vid)["state"], "transcribed")
        self.assertEqual(self.h.item(vid)["transcript"], SCRIPT_TEXT)
        for k in kfs:
            it = self.h.item(k)
            self.assertEqual((it["store_only"], it["delivery_id"], it["state"]), (1, k, "stored"))
        self.assertEqual(self.h.app.db.one("SELECT COUNT(*) AS n FROM deliveries")["n"], 0)

    def test_key_frame_before_its_clip(self):
        vid = uid()
        early = self.c.send_item(jpeg(16, 16), "keyframe", parent_id=vid, offset_ms=0)  # no to_bot: follows later
        hinted = self.c.send_item(jpeg(16, 16, (9, 9, 9)), "keyframe", parent_id=vid, offset_ms=500, to_bot=False)
        self.assertFalse(self.h.item(early)["store_only"])
        self.assertEqual(self.h.item(hinted)["store_only"], 1)
        self.settle()
        self.assertEqual(self.hooks(), [])  # waits for its clip
        self.c.send_item(fake_mp4(2000), "video", id=vid, duration_ms=3000, to_bot=False)
        self.transcribed(vid)
        self.settle()
        self.assertEqual(self.hooks(), [])
        for k in (early, hinted):
            self.assertEqual((self.h.item(k)["store_only"], self.h.item(k)["delivery_id"]), (1, k))

    def test_a_clip_sent_to_the_bot_takes_its_early_key_frames_along(self):
        vid = uid()
        kf = self.c.send_item(jpeg(16, 16), "keyframe", parent_id=vid, offset_ms=0, to_bot=False)
        self.c.send_item(fake_mp4(2000), "video", id=vid, duration_ms=3000)  # an old app: sent
        self.h.drive(lambda: len(self.hooks("video")) == 1, what="clip delivered")
        self.assertEqual(len(self.hooks("video")[0]["photos"]), 1)
        self.assertFalse(self.h.item(kf)["store_only"])

    def test_first_registration_wins_and_parts_follow_the_first(self):
        data = jpeg(20, 20)
        pid, st, _ = self.c.register(data, "photo", to_bot=False)
        self.assertEqual(st, 201)
        _, st, _ = self.c.register(data, "photo", id=pid, to_bot=True)
        self.assertEqual(st, 200)
        self.assertEqual(self.h.item(pid)["store_only"], 1)
        g = uid()
        p1 = self.c.send_item(fake_mp4(1500), "video", group_id=g, part=1, parts=2, duration_ms=2000, to_bot=False)
        p2 = self.c.send_item(fake_mp4(1600, seed=5), "video", group_id=g, part=2, parts=2, duration_ms=2000)
        self.assertEqual((self.h.item(p1)["store_only"], self.h.item(p2)["store_only"]), (1, 1))

    def test_a_recordings_photo_ignores_to_bot(self):
        rec = self.c.send_item(fake_aac(4000), "recording", duration_ms=8000)
        pid = self.c.send_item(JPEG, "photo", parent_id=rec, offset_ms=1000, to_bot=False)
        self.assertFalse(self.h.item(pid)["store_only"])
        self.h.drive(lambda: len(self.hooks("recording")) == 1, what="recording delivered")
        self.assertEqual(len(self.hooks("recording")[0]["photos"]), 1)


# ---------------------------------------------------------------- 2. attachments: what is accepted
class AttachRequestTest(Base):
    def test_bad_attachments_are_422(self):
        pid = self.photo()
        other = self.photo(jpeg(10, 10), bot_id="other")
        rec = self.c.send_item(fake_aac(3000), "recording", duration_ms=5000)
        child = self.c.send_item(jpeg(12, 12), "photo", parent_id=rec, offset_ms=100)
        vid, kfs = self.clip(1)
        g = uid()
        p1 = self.c.send_item(fake_mp4(1500), "video", group_id=g, part=1, parts=2, to_bot=False)
        p2 = self.c.send_item(fake_mp4(1600, seed=7), "video", group_id=g, part=2, parts=2)
        five = [self.photo(jpeg(8 + i, 8)) for i in range(5)]
        for atts, why in (([uid()], "unknown id"), ([rec], "a recording"), ([kfs[0]], "a key frame"),
                          ([child], "a photo with parent_id"),
                          (five, "five"), ([pid, pid], "the same twice"), ([p1, p2], "two parts of one clip"),
                          ("x", "not a list"), ([pid.upper()], "not a lowercase UUID"), ([1], "not an id"),
                          ({"a": pid}, "an object")):
            mid, st, js, _ = self.message(atts, text="look")
            self.assertEqual((st, js["error"]["code"]), (422, "bad_attachment"), why)
            self.assertIsNone(self.h.app.db.one("SELECT id FROM messages WHERE id=?", (mid,)), why)
        _, st, js, _ = self.message([], text=None)
        self.assertEqual((st, js["error"]["code"]), (400, "invalid_message"))  # [] is no attachment
        _, st, _, _ = self.message([other], text="look")  # taken while another bot was chosen: allowed
        self.assertIn(st, (202, 409))
        mid, st, _, _ = self.message(five[:4] + [], text=None)
        self.assertEqual(st, 202)  # four pictures and no words
        mid, st, _, _ = self.message([vid, pid], text="look")
        self.assertEqual(st, 202)

    def test_incomplete_until_stored(self):
        data = jpeg(30, 30)
        pid, st, _ = self.c.register(data, "photo", to_bot=False)
        mid, st, js, hd = self.message([pid], text="what is this")
        self.assertEqual((st, js["error"]["code"], js["error"]["item_id"]), (409, "incomplete", pid))
        self.assertTrue(hd.get("retry-after"))
        self.assertIsNone(self.h.app.db.one("SELECT id FROM messages WHERE id=?", (mid,)))
        self.c.upload(pid, data)
        _, st, js, _ = self.message([pid], text="what is this", mid=mid)  # the app sends the same message again
        self.assertEqual((st, js), (202, {"id": mid, "accepted": True}))

    def test_same_id_twice_keeps_the_first(self):
        a, b = self.photo(jpeg(10, 10)), self.photo(jpeg(11, 11))
        mid, st, _, _ = self.message([a], text="one")
        self.assertEqual(st, 202)
        _, st, js, _ = self.message([b, a], text="two", mid=mid)
        self.assertEqual((st, js), (202, {"id": mid, "accepted": True}))
        _, st, _, _ = self.message([uid()], text="three", mid=mid)
        self.assertEqual(st, 202)  # the first result, even for what would be refused now
        self.assertEqual(self.attached(mid), [a])
        self.assertEqual(self.h.app.db.one("SELECT text FROM messages WHERE id=?", (mid,))["text"], "one")

    def test_old_app_message_is_unchanged(self):
        mid = uid()
        st, js, _ = self.c.req("POST", "/v1/messages", {"id": mid, "bot_id": "agent", "created_at": at("12:00:00"),
                                                        "text": "hello", "item_id": None})
        self.assertEqual((st, js), (202, {"id": mid, "accepted": True}))
        p = self.delivered_message()
        self.assertEqual((p["text"], p["photos"], p["reply_style"]), ("hello", [], "text"))
        self.assertEqual(self.h.app.db.one("SELECT status FROM messages WHERE id=?", (mid,))["status"], "done")


class ClipGraceTest(Base):
    over = {"keyframe_grace_s": 60, "attach_wait_max_s": 1800}

    def test_clip_answers_409_until_its_key_frames_are_in(self):
        vid = self.c.send_item(fake_mp4(3000), "video", duration_ms=4000, to_bot=False)
        mid, st, js, hd = self.message([vid], text="look at this clip")
        self.assertEqual((st, js["error"]["code"], js["error"]["item_id"]), (409, "incomplete", vid))
        self.assertTrue(1 <= int(hd["retry-after"]) <= 60)
        db = self.h.app.db
        db.exec("UPDATE items SET stored_at=stored_at-120 WHERE id=?", (vid,))  # the grace period is over
        data = jpeg(32, 24)
        kf, st, _ = self.c.register(data, "keyframe", parent_id=vid, offset_ms=0)
        _, st, js, _ = self.message([vid], text="look at this clip", mid=mid)
        self.assertEqual((st, js["error"]["code"]), (409, "incomplete"))  # a key frame is on its way
        self.c.upload(kf, data)
        _, st, _, _ = self.message([vid], text="look at this clip", mid=mid)
        self.assertEqual(st, 202)

    def test_a_key_frame_that_stopped_moving_is_not_waited_for_forever(self):
        vid = self.c.send_item(fake_mp4(3000), "video", duration_ms=4000, to_bot=False)
        kf, st, _ = self.c.register(jpeg(32, 24), "keyframe", parent_id=vid, offset_ms=0)
        db = self.h.app.db
        db.exec("UPDATE items SET stored_at=stored_at-120 WHERE id=?", (vid,))
        db.exec("UPDATE items SET last_activity=last_activity-700 WHERE id=?", (kf,))
        _, st, _, _ = self.message([vid], text="look at this clip")
        self.assertEqual(st, 202)


# ---------------------------------------------------------------- 2. attachments: what the bot gets
class AttachDeliveryTest(Base):
    def test_text_with_a_photo_and_a_clip(self):
        pid = self.photo()
        vid, kfs = self.clip(2)
        self.transcribed(vid)
        mid, st, _, _ = self.message([pid, vid], text="what is this?")
        self.assertEqual(st, 202)
        p = self.delivered_message()
        self.assertEqual(p["event_id"], mid)
        self.assertEqual(p["reply_style"], "text")
        self.assertEqual(p["text"], "what is this?\n[clip 2 sound] " + SCRIPT_TEXT)
        self.assertEqual(p["photos"], [{"n": 1, "title": "photo 1", "offset_ms": None},
                                       {"n": 2, "title": "clip 2 · frame 1", "offset_ms": None},
                                       {"n": 3, "title": "clip 2 · frame 2", "offset_ms": None}])
        self.settle()
        self.assertEqual(len(self.hooks()), 1)  # nothing else went out: no photo, no clip event
        self.assertEqual(self.h.item(pid)["state"], "stored")
        self.assertEqual(self.h.item(vid)["state"], "transcribed")
        for k in kfs:
            self.assertEqual(self.h.item(k)["state"], "stored")
        ev = self.m.call_json("get_r1_event", event_id=mid)
        self.assertEqual(ev["photos"], p["photos"])
        self.assertEqual(ev["text"], p["text"])
        for n in (1, 2, 3):
            res = self.m.call("get_r1_photo", event_id=mid[:8], n=n)
            self.assertFalse(res["isError"], res)
            self.assertEqual(image_of(res).format, "JPEG")
        self.assertEqual(image_of(self.m.call("get_r1_photo", event_id=mid, n=2)).size, (64, 48))
        res = self.m.call("get_r1_photo", event_id=mid, n=4)
        self.assertTrue(res["isError"])
        self.assertIn("n = 1, 2, 3", res["content"][0]["text"])
        for iid in (pid, vid, kfs[0]):  # only through the message's event
            self.assertTrue(self.m.call("get_r1_event", event_id=iid)["isError"])
        r = self.m.call_json("reply_to_r1", event_id=mid, text="A red picture and a short clip.")
        self.assertTrue(r["ok"])
        self.assertEqual(self.h.item(pid)["state"], "stored")  # an answer changes nothing on the attachments

    def test_pictures_only(self):
        pid = self.photo()
        mid, st, _, _ = self.message([pid])
        self.assertEqual(st, 202)
        p = self.delivered_message()
        self.assertEqual((p["text"], p["reply_style"], len(p["photos"])), ("", "text", 1))
        self.assertEqual(p["photos"][0]["title"], "photo 1")
        mes = [e for e in self.c.events()["events"] if e["type"] == "message"]
        self.assertEqual(mes, [])  # only a spoken question gets a role:"me" event, as before

    def test_spoken_question_with_attachments(self):
        pid = self.photo()
        self.h.asr.plan = [("ok", {"text": "Look at this one.", "words": [], "segments": []})]
        voice = self.c.send_item(fake_aac(2000), "voice", duration_ms=1500)
        mid, st, _, _ = self.message([pid], item_id=voice)
        self.assertEqual(st, 202)
        p = self.delivered_message()
        self.assertEqual((p["text"], p["reply_style"], p["duration_ms"]), ("Look at this one.", "voice", 1500))
        self.assertEqual(len(p["photos"]), 1)
        me = [e["message"] for e in self.c.events()["events"] if e["type"] == "message"]
        self.assertEqual(len(me), 1)
        self.assertEqual((me[0]["id"], me[0]["role"], me[0]["text"], me[0]["attachments"]),
                         (mid, "me", "Look at this one.", [pid]))
        self.assertEqual(self.h.item(voice)["state"], "forwarded")
        self.assertEqual(self.h.item(pid)["state"], "stored")

    def test_waits_for_the_clips_transcript(self):
        self.h.asr.plan = [("status", 503, 1)]
        vid, _ = self.clip(1)
        mid, st, _, _ = self.message([vid], text="what did he say")
        self.assertEqual(st, 202)
        self.settle(5)
        self.assertNotEqual(self.h.item(vid)["state"], "transcribed")
        self.assertEqual(self.hooks(), [])
        p = self.delivered_message()
        self.assertEqual(p["text"], "what did he say\n[clip 1 sound] " + SCRIPT_TEXT)

    def test_does_not_wait_for_a_transcript_forever(self):
        self.h.app.cfg.attach_asr_wait_s = 0.3
        self.h.asr.plan = [("status", 503, 60)]
        vid, _ = self.clip(1)
        mid, st, _, _ = self.message([vid], text="what did he say")
        p = self.delivered_message()
        self.assertEqual((p["text"], len(p["photos"])), ("what did he say", 1))
        self.assertNotEqual(self.h.item(vid)["state"], "transcribed")

    def test_failed_transcription_has_no_sound_line(self):
        self.h.app.cfg.asr_permanent_attempts = 1
        self.h.asr.plan = [("status", 400)]
        vid, _ = self.clip(2)
        self.transcribed(vid)
        self.assertTrue(self.h.item(vid)["asr_note"])
        self.message([vid])
        p = self.delivered_message()
        self.assertEqual((p["text"], len(p["photos"])), ("", 2))

    def test_photo_is_shown_cropped_and_stripped(self):
        data = jpeg(400, 300, left=(20, 20, 220), exif=True)
        pid = self.photo(data)
        st, _, _ = self.c.req("PUT", f"/v1/items/{pid}/crop", {"ratio": "1:1", "x": 0.125, "y": 0.0, "w": 0.75,
                                                               "h": 1.0})
        self.assertEqual(st, 200)
        mid, st, _, _ = self.message([pid], text="the cropped one")
        self.delivered_message()
        res = self.m.call("get_r1_photo", event_id=mid, n=1)
        self.assertFalse(res["isError"], res)
        im = image_of(res)
        self.assertEqual(im.size, (300, 300))
        r, g, b = im.convert("RGB").getpixel((3, 150))
        self.assertGreater(r, b)  # the blue strip on the left was cut off
        self.assertEqual(dict(im.getexif()), {})
        raw = base64.b64decode([c for c in res["content"] if c["type"] == "image"][0]["data"])
        self.assertNotIn(b"PhoneMaker", raw)
        self.c.req("PUT", f"/v1/items/{pid}/crop", {"ratio": "original"})  # the crop the R1 shows now counts
        im = image_of(self.m.call("get_r1_photo", event_id=mid, n=1))
        self.assertEqual(im.size, (400, 300))
        r, g, b = im.convert("RGB").getpixel((3, 150))
        self.assertGreater(b, r)

    def test_key_frames_of_a_cropped_clip_are_cropped(self):
        vid, kfs = self.clip(1)
        self.h.app.cropper.request(vid, "9:16", (0.25, 0.0, 0.5, 1.0))
        mid, _, _, _ = self.message([vid], text="the cropped clip")
        self.delivered_message()
        self.assertEqual(image_of(self.m.call("get_r1_photo", event_id=mid, n=1)).size, (32, 48))

    def test_the_clip_itself_is_never_served(self):
        vid, kfs = self.clip(1)
        mid, _, _, _ = self.message([vid], text="look")
        self.delivered_message()
        db = self.h.app.db
        d = db.one("SELECT spec FROM deliveries WHERE id=?", (mid,))
        spec = json.loads(d["spec"])
        spec["photos"][0]["item_id"] = vid  # even if the record pointed at the video
        db.exec("UPDATE deliveries SET spec=? WHERE id=?", (json.dumps(spec), mid))
        res = self.m.call("get_r1_photo", event_id=mid, n=1)
        self.assertTrue(res["isError"])
        self.assertNotIn("image", [c["type"] for c in res["content"]])

    def test_a_photo_already_sent_alone_can_be_attached(self):
        pid = self.c.send_item(JPEG, "photo")  # an old-style photo: its own event first
        self.h.drive(lambda: len(self.hooks("photo")) == 1, what="photo event")
        mid, st, _, _ = self.message([pid], text="look again")
        self.assertEqual(st, 202)
        p = self.delivered_message()
        self.assertEqual(p["photos"][0]["title"], "photo 1")
        self.assertFalse(self.m.call("get_r1_photo", event_id=mid, n=1)["isError"])
        self.assertFalse(self.m.call("get_r1_photo", event_id=pid, n=1)["isError"])


class AttachMockTest(Base):
    mode = "mock"

    def test_mock_bot_answers(self):
        pid = self.photo()
        mid, st, _, _ = self.message([pid])
        self.assertEqual(st, 202)

        def answered():
            return [e["message"] for e in self.c.events()["events"] if e["type"] == "message"
                    and e["message"]["role"] == "bot" and e["message"]["reply_to"] == mid]
        self.h.drive(lambda: answered(), what="mock answer", timeout=15)
        self.assertIn("Got 1 picture(s)", answered()[0]["text"])
        self.settle()
        self.assertFalse([e for e in self.c.events()["events"] if e["type"] == "message"
                          and e["message"].get("reply_to") == pid])

    def test_mock_text(self):
        self.assertIn("Got 2 picture(s)", mock_reply_text({"type": "message", "text": "", "photos": [{}, {}]}, "R"))
        t = mock_reply_text({"type": "message", "text": "look", "photos": [{}]}, "R")
        self.assertIn('"look"', t)
        self.assertIn("with 1 picture(s) attached", t)
        self.assertNotIn("picture", mock_reply_text({"type": "message", "text": "look", "photos": []}, "R"))


# ---------------------------------------------------------------- library and clean-up
class AttachLibraryTest(Base):
    def setUp(self):
        self.libtmp = tempfile.TemporaryDirectory(prefix="r1b-lib-")
        self.lib_dir = Path(self.libtmp.name) / "Library"
        self.lib_dir.mkdir()
        self.over = dict(library_dir=self.lib_dir, library_settle_s=0, library_max_wait_s=0, local_keep_days=1)
        super().setUp()

    def tearDown(self):
        super().tearDown()
        self.libtmp.cleanup()

    def run_library(self, rounds: int = 3) -> None:
        for _ in range(rounds):
            self.h.app.library.retry_at = 0
            self.h.app.library.step()

    def files(self) -> list:
        return sorted(str(p.relative_to(self.lib_dir)) for p in self.lib_dir.rglob("*") if p.is_file())

    def record(self) -> str:
        return (self.lib_dir / "2026" / "2026-12-17" / "2026-12-17.md").read_text(encoding="utf-8")

    def test_day_record_links_the_files_already_there(self):
        pid = self.photo(created_at=at("12:00:00"))
        vid, _ = self.clip(1, created_at=at("12:01:00"))
        self.transcribed(vid)
        self.run_library()
        before = self.files()
        self.assertEqual(len([f for f in before if f.endswith(".jpg")]), 1)
        self.assertEqual(len([f for f in before if f.endswith(".mp4")]), 1)
        rec = self.record()
        self.assertIn("## 12:00 Photo", rec)  # the photo and the clip have their own sections, as always
        mid, st, _, _ = self.message([pid, vid], text="these two")
        self.delivered_message()
        self.h.app.pipeline.link.reply(mid, "Seen.")
        self.run_library()
        self.assertEqual(self.files(), before)  # no second copy, only the day record was rewritten
        rec = self.record()
        sec = rec.split(f"## 12:05 Question · {mid[:8]}", 1)[1]
        jpg = [f for f in before if f.endswith(".jpg")][0].split("/")[-1]
        mp4 = [f for f in before if f.endswith(".mp4")][0].split("/")[-1]
        self.assertIn("**Me:** these two", sec)
        self.assertIn(f"![photo 1]({jpg})", sec)
        self.assertIn(f"clip 2: [{mp4}]({mp4})", sec)
        self.assertIn("Seen.", sec)

    def test_pictures_only_question_in_the_record(self):
        pid = self.photo(created_at=at("12:00:00"))
        mid, _, _, _ = self.message([pid])
        self.delivered_message()
        self.run_library()
        self.assertIn("**Me:** (pictures only)", self.record())

    def test_clean_up_of_store_only_items(self):
        lib = self.h.app.library
        pid = self.photo(created_at=at("12:00:00"))
        vid = self.c.send_item(fake_mp4(3000), "video", duration_ms=4000, to_bot=False, created_at=at("12:01:00"))
        later = time.time() + 3 * 86400
        self.run_library()
        self.assertEqual(lib.refusal(self.h.item(vid), later), "not finished")  # not transcribed yet
        self.transcribed(vid)
        self.assertIsNone(lib.refusal(self.h.item(vid), later))
        self.assertIsNone(lib.refusal(self.h.item(pid), later))
        self.assertEqual(lib.refusal(self.h.item(pid)), "younger than R1_LOCAL_KEEP_DAYS")
        mid, _, _, _ = self.message([pid], text="look")
        self.assertEqual(lib.refusal(self.h.item(pid), later), "attached to a chat message that is not sent yet")
        self.delivered_message()
        self.assertIsNone(lib.refusal(self.h.item(pid), later))
        self.assertEqual(lib.refusal(self.h.item(pid), time.time() + 0.5 * 86400), "younger than R1_LOCAL_KEEP_DAYS")
        lib_files = self.files()
        self.assertEqual(lib.cleanup(later), 2)
        self.assertTrue(self.h.item(pid)["local_gone"] and self.h.item(vid)["local_gone"])
        self.assertEqual(self.files(), lib_files)  # the library keeps everything
        res = self.m.call("get_r1_photo", event_id=mid, n=1)
        self.assertTrue(res["isError"])
        self.assertIn("no longer on the Mac", res["content"][0]["text"])


# ---------------------------------------------------------------- 3.6 the transcript of a recording
class TranscriptEndpointTest(Base):
    def get(self, iid: str):
        return self.c.req("GET", f"/v1/items/{iid}/transcript")

    def test_status_codes_and_sentences(self):
        for iid in (uid(), "not-a-uuid", self.photo()):
            st, js, _ = self.get(iid)
            self.assertEqual((st, js["error"]["code"]), (404, "not_found"), iid)
        data = fake_aac(3000)
        rec, st, _ = self.c.register(data, "recording", duration_ms=15000)
        self.assertEqual(self.get(rec)[:2], (202, {"state": "transcribing"}))
        self.c.upload(rec, data)
        self.assertEqual(self.get(rec)[:2], (202, {"state": "transcribing"}))
        self.transcribed(rec)
        st, js, _ = self.get(rec)
        self.assertEqual(st, 200)
        self.assertEqual(js, {"id": rec, "duration_ms": 15000, "timed": True, "segments": [
            {"t": 0, "text": "Hello everyone."}, {"t": 1000, "text": "Today we discuss the budget."},
            {"t": 3500, "text": "The second topic is hiring."}, {"t": 6000, "text": "Finally the schedule."}]})
        self.h.drive(lambda: len(self.hooks("recording")) == 1, what="recording delivered")
        self.assertEqual(self.get(rec)[1], js)  # the same once forwarded; the bot's text is not touched
        self.assertEqual(self.hooks("recording")[0]["text"], SCRIPT_TEXT)

    def test_device_token_only(self):
        rec = self.c.send_item(fake_aac(3000), "recording")
        self.transcribed(rec)
        st, _, _ = Client(self.c.port, token=MCP_TOKEN).req("GET", f"/v1/items/{rec}/transcript")
        self.assertEqual(st, 401)
        st, _, _ = Client(self.h.app.mcp.server_address[1]).req("GET", f"/v1/items/{rec}/transcript")
        self.assertIn(st, (401, 404))  # the internet-facing port has only /mcp

    def test_no_times_no_text_and_given_up(self):
        self.h.asr.plan = [("ok", {"text": "第一句。第二句！", "words": [], "segments": []})]
        rec = self.c.send_item(fake_aac(3000, seed=3), "recording")
        self.transcribed(rec)
        js = self.get(rec)[1]
        self.assertEqual((js["timed"], js["duration_ms"]), (False, None))
        self.assertEqual(js["segments"], [{"t": None, "text": "第一句。"}, {"t": None, "text": "第二句！"}])
        self.h.asr.plan = [("ok", {"text": "", "words": [], "segments": []})]
        rec = self.c.send_item(fake_aac(3000, seed=4), "recording", duration_ms=2000)
        self.transcribed(rec)
        self.assertEqual(self.get(rec)[:2], (200, {"id": rec, "duration_ms": 2000, "timed": False, "segments": []}))
        self.h.app.cfg.asr_permanent_attempts = 1
        self.h.asr.plan = [("status", 400)]
        rec = self.c.send_item(fake_aac(3000, seed=5), "recording", duration_ms=2000)
        self.transcribed(rec)
        self.assertTrue(self.h.item(rec)["asr_note"])
        self.assertEqual(self.get(rec)[1]["segments"], [])

    def test_a_recording_from_an_older_version(self):
        rec = self.c.send_item(fake_aac(3000, seed=6), "recording")
        self.transcribed(rec)
        self.h.app.db.exec("UPDATE items SET asr_text=NULL, asr_words=NULL, transcript=? WHERE id=?",
                           ("旧的一句 [photo 1 @ 00:01] 话。还有一句", rec))
        st, js, _ = self.get(rec)
        self.assertEqual(st, 200)
        self.assertEqual(js["segments"], [{"t": None, "text": "旧的一句话。"}, {"t": None, "text": "还有一句"}])
        self.h.app.db.exec("UPDATE items SET asr_text='好。', asr_words='not json' WHERE id=?", (rec,))
        self.assertEqual(self.get(rec)[1]["segments"], [{"t": None, "text": "好。"}])


class SentenceUnitTest(unittest.TestCase):
    @staticmethod
    def char_words(text: str, step: int = 250, pause_at=None, pause: int = 0):
        words, t = [], 0
        for i, ch in enumerate(text):
            if not ch.strip() or ch in "。，！？,.!?":
                continue
            if pause_at is not None and i == pause_at:
                t += pause
            words.append([t, t + step - 50, ch])
            t += step
        return words

    def test_chinese(self):
        text = "今天先说三件事。第一件是下周的发布，要准备文档！第二件呢？还没定"
        segs, timed = sentences(text, self.char_words(text))
        self.assertTrue(timed)
        self.assertEqual([s["text"] for s in segs], ["今天先说三件事。", "第一件是下周的发布，要准备文档！", "第二件呢？", "还没定"])
        self.assertEqual([s["t"] for s in segs], [0, 1750, 5250, 6250])

    def test_english(self):
        text = "Hello there. This is a test of the system! Does it work? Yes... it does"
        words, t = [], 0
        for w in text.replace(".", "").replace("!", "").replace("?", "").split():
            words.append([t, t + 300, w])
            t += 400
        segs, timed = sentences(text, words)
        self.assertEqual([s["text"] for s in segs], ["Hello there.", "This is a test of the system!", "Does it work?",
                                                     "Yes...", "it does"])
        self.assertEqual([s["t"] for s in segs], [0, 800, 3600, 4800, 5200])
        self.assertEqual(sentences("Version 2.5 is out. Next", None)[0][0]["text"], "Version 2.5 is out.")

    def test_mixed(self):
        text = "我们用 Python 写了一个 script. It works well。然后呢? 再说"
        words = [[0, 90, "我们"], [100, 190, "用"], [200, 290, "Python"], [300, 390, "写了"], [400, 490, "一个"],
                 [500, 590, "script"], [1200, 1290, "It"], [1300, 1390, "works"], [1400, 1490, "well"],
                 [3000, 3090, "然后呢"], [3500, 3590, "再说"]]
        segs, _ = sentences(text, words)
        self.assertEqual(segs, [{"t": 0, "text": "我们用 Python 写了一个 script."}, {"t": 1200, "text": "It works well。"},
                                {"t": 3000, "text": "然后呢?"}, {"t": 3500, "text": "再说"}])

    def test_no_punctuation(self):
        text = "我们今天要讨论的事情很多首先是预算然后是人员安排" + "最后是时间表大家看看有没有问题" * 8
        segs, timed = sentences(text, self.char_words(text, pause_at=24, pause=3000))
        self.assertTrue(timed)
        self.assertEqual(segs[0]["text"], "我们今天要讨论的事情很多首先是预算然后是人员安排")  # cut at the long pause
        self.assertEqual(segs[1]["t"], 24 * 250 + 3000)
        self.assertTrue(all(len(s["text"]) <= 80 for s in segs))
        self.assertEqual("".join(s["text"] for s in segs), text)
        ts = [s["t"] for s in segs]
        self.assertEqual(ts, sorted(ts))
        words = " ".join(["word"] * 60)
        segs, _ = sentences(words, None)
        self.assertTrue(all(len(s["text"]) <= 80 and not s["text"].startswith(" ") for s in segs))
        self.assertEqual(" ".join(s["text"] for s in segs), words)  # cut between words, never inside one

    def test_long_sentence_is_cut_after_a_comma(self):
        text = "这是一句很长的话" * 6 + "，后面还有" + "很多很多的内容" * 6 + "。"
        segs, _ = sentences(text, None)
        self.assertTrue(segs[0]["text"].endswith("，"))
        self.assertTrue(all(len(s["text"]) <= 80 for s in segs))

    def test_no_times(self):
        segs, timed = sentences("一。二。", [])
        self.assertFalse(timed)
        self.assertEqual(segs, [{"t": None, "text": "一。"}, {"t": None, "text": "二。"}])
        segs, timed = sentences("一。二。", [[0, 10, "完全不同"]])  # words that are not in the text
        self.assertFalse(timed)
        self.assertEqual([s["t"] for s in segs], [None, None])

    def test_empty(self):
        self.assertEqual(sentences("", []), ([], False))
        self.assertEqual(sentences(None, None), ([], False))
        self.assertEqual(sentences("  \n ", [[0, 10, "x"]]), ([], False))
        self.assertEqual(sentences("。。", None)[0], [{"t": None, "text": "。。"}])

    def test_markers_are_left_out(self):
        segs, _ = sentences("一句 [photo 1 @ 00:01] 话。[key frame 2] Next [photo 3] one", None)
        self.assertEqual([s["text"] for s in segs], ["一句话。", "Next one"])

    def test_segment_times(self):
        text = "第一句话。第二句话。第三句话。"
        segs, timed = sentences(text, [[0, 6000, text]])
        self.assertTrue(timed)
        self.assertEqual([s["t"] for s in segs], [0, 2000, 4000])

    def test_recording_transcript_duration_from_the_words(self):
        it = {"id": "x", "asr_text": "OK.", "asr_words": json.dumps([[100, 900, "OK"]]), "asr_note": None,
              "duration_ms": None}
        self.assertEqual(recording_transcript(it), {"id": "x", "duration_ms": 900, "timed": True,
                                                    "segments": [{"t": 100, "text": "OK."}]})


if __name__ == "__main__":
    unittest.main()
