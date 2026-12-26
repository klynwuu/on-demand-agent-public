"""Pipeline tests in live mode against local fakes (ASR, agent webhook); the bot answers over MCP."""
from __future__ import annotations

import threading
import time
import unittest

from fakes import JPEG, FakeWebhook, Harness, fake_aac, fake_mp4, sha, uid
from r1bridge.config import Bot

PAYLOAD_KEYS = {"source", "type", "bot", "event_id", "reply_style", "created_at", "received_at", "is_owner", "text",
                "text_truncated", "duration_ms", "photos"}


def events(h, after=0):
    return h.client.events(after)["events"]


def msg_events(h):
    return [e["message"] for e in events(h) if e["type"] == "message"]


def item_states(h, iid):
    return [e["item"]["state"] for e in events(h) if e["type"] == "item" and e["item"]["id"] == iid]


class PipelineBase(unittest.TestCase):
    mode = "live"
    over: dict = {}

    def setUp(self):
        self.h = Harness(mode=self.mode, **self.over)
        self.c = self.h.client

    def tearDown(self):
        self.h.close()

    def delivered(self, n=1):
        return lambda: len(self.h.hook.received) >= n


class RecordingFlowTest(PipelineBase):
    def test_photo_before_recording_payload_and_reply_over_mcp(self):
        rec_id = uid()
        audio = fake_aac(150_000)
        photo_id = self.c.send_item(JPEG, "photo", parent_id=rec_id, offset_ms=3000, lens="out")
        for _ in range(20):
            self.h.step()
        self.assertEqual(self.h.item(photo_id)["state"], "stored")  # waits for its recording
        self.assertEqual(self.h.hook.received, [])
        self.c.send_item(audio, "recording", id=rec_id, duration_ms=15000)
        self.h.drive(self.delivered(), what="webhook")
        p = self.h.hook.received[0]
        self.assertEqual(self.h.hook.auth[0], f"Bearer {FakeWebhook.KEY}")
        self.assertEqual(set(p), PAYLOAD_KEYS)  # no media, no paths, no internal fields
        self.assertEqual((p["source"], p["type"], p["bot"], p["event_id"]), ("r1", "recording", "agent", rec_id))
        self.assertEqual((p["is_owner"], p["text_truncated"], p["duration_ms"]), (True, False, 15000))
        self.assertIn("Hello everyone. [photo 1 @ 0:03] Today we discuss the budget.", p["text"])
        self.assertEqual(p["photos"], [{"n": 1, "title": "photo 1 @ 0:03", "offset_ms": 3000}])
        # ASR got the audio exactly once, as verbose_json with allow_partial
        self.assertEqual(len(self.h.asr.calls), 1)
        self.assertEqual(self.h.asr.calls[0]["sha"], sha(audio))
        self.assertEqual(self.h.asr.calls[0]["fields"]["response_format"], "verbose_json")
        self.assertEqual(self.h.asr.calls[0]["fields"]["allow_partial"], "true")
        self.assertEqual(item_states(self.h, rec_id),
                         ["receiving", "stored", "transcribing", "transcribed", "transcribed", "forwarded"])
        self.assertEqual(self.h.item(photo_id)["state"], "forwarded")
        st, js, _ = self.c.req("GET", f"/v1/items/{rec_id}")
        self.assertIn("[photo 1 @ 0:03]", js["transcript"])
        # the bot answers through MCP
        r = self.h.mcp.call_json("reply_to_r1", event_id=rec_id, text="The meeting settled 3 things.")
        self.assertEqual((r["ok"], r["duplicate"], r["replies_left"]), (True, False, 4))
        bot = msg_events(self.h)[0]
        self.assertEqual((bot["role"], bot["bot_id"], bot["reply_to"], bot["text"]),
                         ("bot", "agent", rec_id, "The meeting settled 3 things."))
        self.assertRegex(bot["id"], r"^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
        self.assertIn("+08:00", bot["created_at"])
        self.assertEqual(self.h.item(rec_id)["state"], "replied")
        self.assertEqual(self.h.item(photo_id)["state"], "replied")
        for _ in range(10):
            self.h.step()
        self.assertEqual(len(self.h.hook.received), 1)  # sent once, never again

    def test_late_photo_follows_its_recording(self):
        self.h.hook.plan = [500]
        rec_id = self.c.send_item(fake_aac(20_000), "recording", duration_ms=9000)
        self.h.drive(lambda: self.h.item(rec_id)["error"], what="first attempt failed")
        late = self.c.send_item(JPEG, "photo", parent_id=rec_id, offset_ms=8000)
        for _ in range(10):
            self.h.step()
        self.assertEqual(self.h.hook.received, [])  # the late photo waits for its recording
        self.h.app.db.exec("UPDATE deliveries SET next_at=0")
        self.h.drive(self.delivered(2), what="recording then late photo")
        first, p = self.h.hook.received
        self.assertEqual((first["event_id"], first["photos"]), (rec_id, []))
        self.assertEqual((p["type"], p["event_id"], p["late"], p["parent_event_id"]), ("photo", late, True, rec_id))
        self.assertEqual(p["photos"], [{"n": 1, "title": "photo 1 @ 0:08", "offset_ms": 8000}])
        self.assertIn("[photo 1 @ 0:08]", p["text"])

    def test_standalone_photo_and_unknown_bot_falls_back_to_default(self):
        pid = self.c.send_item(JPEG, "photo", bot_id="ghost", lens="self")
        self.h.drive(self.delivered(), what="photo")
        p = self.h.hook.received[0]
        self.assertEqual((p["type"], p["bot"], p["event_id"], p["lens"], p["text"]), ("photo", "agent", pid, "self", ""))
        self.assertEqual(p["photos"], [{"n": 1, "title": "photo", "offset_ms": None}])

    def test_long_transcript_is_cut_and_paged(self):
        long_text = " ".join(f"Line {i}." for i in range(7000))  # ~76000 characters: 4 pages
        self.h.asr.default = {"text": long_text, "words": [], "segments": []}
        rec = self.c.send_item(fake_aac(9000), "recording")
        self.h.drive(self.delivered(), what="delivery")
        p = self.h.hook.received[0]
        self.assertTrue(p["text_truncated"])
        self.assertEqual(p["text"], long_text[:20000])
        got, off, calls = "", 0, 0
        while off is not None:
            ev = self.h.mcp.call_json("get_r1_event", event_id=rec, text_offset=off)
            got += ev["text"]
            off = ev.get("next_text_offset")
            calls += 1
            self.assertEqual(ev["text_truncated"], off is not None)
        self.assertEqual((got, calls), (long_text, -(-len(long_text) // 20000)))
        res = self.h.mcp.call("get_r1_event", event_id=rec, text_offset=len(long_text) + 1)
        self.assertTrue(res["isError"])
        self.assertIn("text_offset", res["content"][0]["text"])


class VideoTest(PipelineBase):
    def test_multipart_video_handled_as_one(self):
        g = uid()
        p1, p2 = uid(), uid()
        v1, v2 = fake_mp4(80_000, 1), fake_mp4(60_000, 2)
        # part 2 and a key frame arrive before part 1
        self.c.send_item(v2, "video", id=p2, group_id=g, part=2, parts=2, lens="self", duration_ms=12000)
        self.c.send_item(JPEG, "keyframe", parent_id=p2, offset_ms=2000)
        for _ in range(20):
            self.h.step()
        self.assertEqual(self.h.hook.received, [])  # waits for part 1
        self.c.send_item(v1, "video", id=p1, group_id=g, part=1, parts=2, lens="out", duration_ms=10000)
        self.c.send_item(JPEG, "keyframe", parent_id=p1, offset_ms=1000)
        self.h.drive(self.delivered(), what="video")
        for _ in range(10):
            self.h.step()
        self.assertEqual(len(self.h.hook.received), 1)
        p = self.h.hook.received[0]
        self.assertEqual((p["type"], p["event_id"], p["group_id"], p["parts"], p["duration_ms"]), ("video", p1, g, 2, 22000))
        self.assertIn("[part 1 · rear]", p["text"])
        self.assertIn("[part 2 · selfie]", p["text"])
        self.assertLess(p["text"].index("part 1"), p["text"].index("part 2"))
        self.assertEqual([(f["n"], f["offset_ms"]) for f in p["photos"]], [(1, 1000), (2, 12000)])
        self.assertEqual({c["sha"] for c in self.h.asr.calls}, {sha(v1), sha(v2)})
        for iid in (p1, p2):
            self.assertEqual(self.h.item(iid)["state"], "forwarded")

    def test_missing_part_times_out_then_late_part_follows(self):
        self.h.app.cfg.video_group_timeout_s = 0.5
        g = uid()
        p1 = self.c.send_item(fake_mp4(30_000, 5), "video", group_id=g, part=1, parts=2, duration_ms=8000)
        self.h.drive(self.delivered(), what="partial group", timeout=15)
        self.assertIn("part 2 not received", self.h.hook.received[0]["text"])
        self.assertEqual(self.h.hook.received[0]["event_id"], p1)
        p2 = self.c.send_item(fake_mp4(30_000, 6), "video", group_id=g, part=2, parts=2, duration_ms=5000)
        self.h.drive(self.delivered(2), what="late part")
        late = self.h.hook.received[1]
        self.assertEqual((late["type"], late["event_id"], late["late"], late["parent_event_id"]), ("video", p2, True, p1))


class VoiceMessageTest(PipelineBase):
    def test_voice_then_text_with_recent_conversation(self):
        vid = self.c.send_item(fake_aac(8000, 4), "voice", duration_ms=2500)
        mid = uid()
        st, js, _ = self.c.req("POST", "/v1/messages", {"id": mid, "bot_id": "agent", "text": None, "item_id": vid,
                                                         "created_at": "2026-12-16T15:00:00.000+08:00"})
        self.assertEqual(st, 202)
        self.h.drive(self.delivered(), what="voice message")
        me = [m for m in msg_events(self.h) if m["id"] == mid]
        self.assertEqual(len(me), 1)
        self.assertEqual((me[0]["role"], me[0]["text"]), ("me", "Hello everyone. Today we discuss the budget. The second topic is hiring. Finally the schedule."))
        p = self.h.hook.received[0]
        self.assertEqual(set(p), PAYLOAD_KEYS | {"recent"})
        self.assertEqual((p["type"], p["event_id"], p["photos"], p["duration_ms"], p["recent"]),
                         ("message", mid, [], 2500, []))
        self.assertEqual(self.h.asr.calls[0]["fields"].get("allow_partial"), None)
        self.h.mcp.call_json("reply_to_r1", event_id=mid, text="The second topic is hiring. " + "long " * 400)
        self.assertEqual(self.h.item(vid)["state"], "replied")
        mid2 = uid()
        self.c.req("POST", "/v1/messages", {"id": mid2, "text": "And the second one?", "item_id": None,
                                            "created_at": "2026-12-16T15:01:00.000+08:00"})
        self.h.drive(self.delivered(2), what="text message")
        p2 = self.h.hook.received[1]
        self.assertEqual(p2["text"], "And the second one?")
        self.assertEqual([r["role"] for r in p2["recent"]], ["me", "bot"])
        self.assertEqual(p2["recent"][0]["text"], me[0]["text"])
        self.assertEqual(p2["recent"][0]["at"], "2026-12-16T15:00:00.000+08:00")
        self.assertEqual(len(p2["recent"][1]["text"]), 500)
        self.h.mcp.call_json("reply_to_r1", event_id=mid2, text="The second one is hiring.")
        self.assertEqual(msg_events(self.h)[-1]["reply_to"], mid2)


class ReadinessAndFailureTest(PipelineBase):
    over = {"delivery_max_backoff_s": 0.2}

    def test_bot_not_ready_then_ready(self):
        cfg = self.h.config()
        cfg.bots[0].webhook_url = ""
        self.h.restart(cfg)
        st, js, _ = self.h.client.req("GET", "/v1/config")
        self.assertEqual(js["bots"][0]["ready"], False)
        rec = self.h.client.send_item(fake_aac(9000), "recording")
        self.h.drive(lambda: self.h.item(rec)["state"] == "transcribed", what="transcribed")
        for _ in range(20):
            self.h.step()
        self.assertEqual(self.h.hook.received, [])
        self.assertIsNone(self.h.item(rec)["error"])
        self.h.restart()  # the user fills in the env vars and restarts
        st, js, _ = self.h.client.req("GET", "/v1/config")
        self.assertTrue(js["bots"][0]["ready"])
        self.h.drive(self.delivered(), what="delivery after config")
        self.assertEqual(self.h.hook.received[0]["event_id"], rec)

    def test_webhook_failing_then_recovering_without_duplicates(self):
        self.h.hook.plan = [500, 401, 302]
        rec = self.c.send_item(fake_aac(9000), "recording")
        self.c.send_item(JPEG, "photo", parent_id=rec, offset_ms=500)
        self.h.drive(lambda: self.h.item(rec)["error"] is not None, what="error shown")
        self.assertIn("Agent", self.h.item(rec)["error"])
        self.assertEqual(self.h.item(rec)["state"], "transcribed")
        self.h.drive(self.delivered(), what="recovered delivery", timeout=20)
        self.assertEqual(len(self.h.hook.auth), 4)  # 3 failures (incl. a redirect that was not followed) + 1
        self.assertIsNone(self.h.item(rec)["error"])
        self.assertEqual(self.h.item(rec)["state"], "forwarded")
        for _ in range(10):
            self.h.step()
        self.assertEqual(len(self.h.hook.received), 1)

    def test_asr_queue_full_then_ok_and_permanent_failure_never_loses_item(self):
        self.h.asr.plan = [("status", 503, 1), ("ok", self.h.asr.default)]
        rec = self.c.send_item(fake_aac(9000), "recording")
        self.h.drive(lambda: self.h.item(rec)["error"] is not None, what="asr error")
        self.assertIn("queue", self.h.item(rec)["error"])
        self.h.drive(self.delivered(), what="delivered after asr retry", timeout=15)
        self.assertIsNone(self.h.item(rec)["error"])
        # a file the ASR always rejects: verbose_json, then json fallback, then give up but still deliver
        self.h.asr.plan = [("status", 400), ("status", 400), ("status", 400)]
        rec2 = self.c.send_item(fake_aac(9000, 7), "recording")
        self.c.send_item(JPEG, "photo", parent_id=rec2, offset_ms=100)
        self.h.drive(self.delivered(2), what="delivered without transcript", timeout=90)
        p = self.h.hook.received[1]
        self.assertIn("could not be transcribed", p["text"])
        self.assertIn("[photo 1 @ 0:00]", p["text"])
        self.assertEqual(len(p["photos"]), 1)
        fmts = [c["fields"]["response_format"] for c in self.h.asr.calls[-3:]]
        self.assertEqual(fmts, ["verbose_json", "json", "verbose_json"])

    def test_two_bots_one_not_ready(self):
        cfg = self.h.config()
        cfg.bots.append(Bot(id="work", name="Work", default=False, url_env="R1_BOT_WORK_WEBHOOK_URL",
                            key_env="R1_BOT_WORK_WEBHOOK_KEY"))
        self.h.restart(cfg)
        st, js, _ = self.h.client.req("GET", "/v1/config")
        self.assertEqual([(b["id"], b["ready"]) for b in js["bots"]], [("agent", True), ("work", False)])
        w = self.h.client.send_item(JPEG, "photo", bot_id="work")
        r = self.h.client.send_item(JPEG, "photo", bot_id="agent")
        self.h.drive(self.delivered(), what="agent photo")
        for _ in range(10):
            self.h.step()
        self.assertEqual([p["event_id"] for p in self.h.hook.received], [r])
        self.assertEqual(self.h.item(w)["state"], "stored")
        cfg2 = self.h.config()
        cfg2.bots.append(Bot(id="work", name="Work", default=False, url_env="X_URL", key_env="X_KEY",
                             webhook_url=self.h.hook.url, webhook_key=FakeWebhook.KEY))
        self.h.restart(cfg2)
        self.h.drive(self.delivered(2), what="work photo")
        self.assertEqual(self.h.hook.received[1]["bot"], "work")


class RestartTest(PipelineBase):
    def test_restart_before_asr(self):
        rec = self.c.send_item(fake_aac(9000), "recording")
        self.h.restart()
        self.h.drive(self.delivered(), what="delivery")
        self.assertEqual(self.h.hook.received[0]["event_id"], rec)

    def test_restart_during_asr(self):
        self.h.asr.plan = [("hang", 1.5)]
        rec = self.c.send_item(fake_aac(9000), "recording")
        app = self.h.app

        def run():
            try:
                app.pipeline.asr_step("bulk")
            except Exception as e:  # the old process "dies": its DB handle is closed
                errors.append(type(e).__name__)

        errors = []
        t = threading.Thread(target=run)
        t.start()
        time.sleep(0.3)
        self.assertEqual(self.h.item(rec)["state"], "transcribing")
        self.h.restart()  # the old worker's result lands on a closed DB and is dropped
        t.join(5)
        self.assertEqual(errors, ["ProgrammingError"])
        self.assertEqual(self.h.item(rec)["state"], "transcribing")
        self.h.drive(self.delivered(), what="delivery after asr restart")
        self.assertEqual(len(self.h.asr.calls), 2)

    def test_restart_after_transcribed(self):
        self.c.send_item(fake_aac(9000), "recording")
        self.assertTrue(self.h.app.pipeline.asr_step("bulk"))
        self.h.restart()
        self.h.drive(self.delivered(), what="delivery")
        self.assertEqual(len(self.h.asr.calls), 1)

    def test_restart_between_webhook_and_reply(self):
        rec = self.c.send_item(fake_aac(9000), "recording")
        self.h.drive(self.delivered(), what="delivery")
        self.h.restart()
        for _ in range(10):
            self.h.step()
        self.assertEqual(len(self.h.hook.received), 1)  # not sent again after the restart
        self.h.mcp.call_json("reply_to_r1", event_id=rec, text="OK")
        self.assertEqual(msg_events(self.h)[0]["reply_to"], rec)
        self.assertEqual(self.h.item(rec)["state"], "replied")


if __name__ == "__main__":
    unittest.main()
