"""Spoken replies (protocol 4.1): text clean-up, the OpenAI-style speech server client, the cache and its worker."""
from __future__ import annotations

import logging
import os
import shutil
import subprocess
import tempfile
import time
import unittest
import wave
from pathlib import Path

from fakes import FakeTTS, Harness, uid
from r1bridge import egress, speech as speech_mod, tts
from r1bridge.config import ConfigError, load_config
from r1bridge.speech import Speech, speech_text

GOOD_TOKEN = "q8Zr3Lk2Vn9Xp4Tb7Wm1Yc6Hd5Fg0Js2"
BOTS = str(Path(__file__).resolve().parent.parent / "bots.example.json")
HAVE_FFMPEG = bool(shutil.which("ffmpeg") and shutil.which("ffprobe"))
SECRET_TEXT = "Meet the investors next Wednesday and bring budget version seven."


def fake_transcode(src: Path, dst: Path) -> None:
    """Stands in for ffmpeg where the image has none: marks the file so tests can tell it went through."""
    dst.write_bytes(b"\x00\x00\x00\x18ftypM4A " + src.read_bytes()[:64])


# ---------------------------------------------------------------- the text that is read
class SpeechTextTest(unittest.TestCase):
    def test_markdown_is_read_as_plain_text(self):
        t = ("## 要点\n\n**结论**：明天下午 3 点开会。\n\n- 带上 *Q4 roadmap*\n- [ ] 订会议室\n"
             "> 引用的一句话\n\n1. 第一件事 → 预算\n\n---\n`npm test` 跑通了")
        out = speech_text(t)
        for mark in ("#", "**", "*", "- ", "[ ]", ">", "---", "`", "→"):
            self.assertNotIn(mark, out, mark)
        for words in ("要点", "结论：明天下午 3 点开会。", "带上 Q4 roadmap", "订会议室", "引用的一句话",
                      "第一件事，预算", "npm test 跑通了"):
            self.assertIn(words, out)

    def test_links_and_urls_go(self):
        t = ("看[这份文档](https://example.com/doc?id=1)和 https://example.com/a_(b)。也见 <https://x.example/y>。\n"
             "![图](https://example.com/p.png)\nwww.example.org/path, then stop.")
        out = speech_text(t)
        self.assertNotIn("http", out)
        self.assertNotIn("example", out)
        self.assertIn("看这份文档和 。", out)
        self.assertIn("\nthen stop.", out)

    def test_id_lines_and_ids_go(self):
        t = ("> **R1 · 提问 · 12月17日 11:10** · `1a2b3c4d`\n"
             "明天的会改到下午。\n"
             "事件 3f2a9c1e-4b7d-4e8a-9f00-123456789abc 已处理。\n"
             "以后问编号 1a2b3c4d 的那段录音，我就能找到它，还有别的吗？")
        out = speech_text(t)
        self.assertNotIn("1a2b3c4d", out)
        self.assertNotIn("3f2a9c1e", out)
        self.assertNotIn("R1 · 提问", out)
        self.assertIn("明天的会改到下午。", out)
        self.assertIn("以后问 的那段录音，我就能找到它，还有别的吗？", out)
        # numbers are not ids: dates, phone numbers and words stay
        self.assertEqual(speech_text("电话 12345678，代码 deadbeef，日期 20261217。"), "电话 12345678，代码 deadbeef，日期 20261217。")

    def test_emoji_and_symbols_go(self):
        out = speech_text("好的 👍😀 收到 ✅ ★ 🇨🇳 👨‍👩‍👧 ok")
        self.assertEqual(out, "好的 收到 ok")

    def test_tables_and_code_blocks(self):
        t = "| 项 | 负责 |\n|---|:---:|\n| API | 我 |\n\n```python\nprint('secret')\n```\n完。"
        self.assertEqual(speech_text(t), "项，负责\nAPI，我\n完。")

    def test_mixed_chinese_and_english_kept(self):
        t = "我们用 Kotlin 写 App，bridge 用 Python 3.12。It works on the R1."
        self.assertEqual(speech_text(t), t.replace("R1", "R one"))

    def test_r1_is_read_in_english(self):
        self.assertEqual(speech_text("用 R1 录一条，R1也行。"), "用 R one 录一条，R one也行。")
        self.assertEqual(speech_text("Record it on the R1. 好，CR10 和 R12 不变。"),
                         "Record it on the R one. 好，CR10 和 R12 不变。")
        self.assertEqual(speech_text("Record it on the R1."), "Record it on the R1.")

    def test_nothing_to_say(self):
        for t in ("", "   ", "😀🎉", "https://example.com/x", "---\n***", "`1a2b3c4d`", None, 42, "|||"):
            self.assertEqual(speech_text(t), "", t)

    def test_long_replies_are_cut_with_a_notice(self):
        zh = "这是一句很长的测试回复，用来检查截断。" * 40
        out = speech_text(zh)
        self.assertLessEqual(len(out), 400)
        self.assertGreater(len(out), 300)
        self.assertTrue(out.endswith("截断。后面的请看屏幕。"))  # cut after a whole sentence, then the notice
        en = "This sentence is here to be cut. " * 30
        out = speech_text(en)
        self.assertLessEqual(len(out), 400)
        self.assertTrue(out.endswith("to be cut. The rest is on the screen."), out[-60:])
        self.assertTrue(speech_text("word " * 200).endswith("word... The rest is on the screen."))
        self.assertEqual(speech_text("短。" * 10, limit=18), "短。短。短。" + speech_mod.MORE_ZH)
        self.assertEqual(speech_text("短。" * 10, limit=12), "短。" * 6)
        exact = "z" * 400
        self.assertEqual(speech_text(exact), exact)


# ---------------------------------------------------------------- settings
class SpeechConfigTest(unittest.TestCase):
    def env(self, **kw):
        e = {"R1_DEVICE_TOKEN": GOOD_TOKEN, "BOTS_FILE": BOTS}
        e.update(kw)
        return e

    def test_text_only_goes_to_this_machine(self):
        self.assertIsNone(egress.check_tts_url("http://host.docker.internal:4011"))
        self.assertIsNone(egress.check_tts_url("http://127.0.0.1:4011/base"))
        for bad in ("https://tts.example.com", "http://10.0.0.5:4011", "http://user:pw@127.0.0.1:1",
                    "http://127.0.0.1:1/?k=v", "ftp://127.0.0.1", "127.0.0.1:4011"):
            self.assertIsNotNone(egress.check_tts_url(bad), bad)
        with self.assertRaises(ConfigError):
            load_config(self.env(TTS_URL="https://tts.example.com"))
        with self.assertRaises(egress.RawMediaBlocked):
            tts.synth_openai("http://192.0.2.1:1", "", "x", Path("/nonexistent"), 1)

    def test_settings(self):
        cfg = load_config(self.env())
        self.assertEqual((cfg.tts_url, cfg.tts_style), ("", "openai"))
        cfg = load_config(self.env(TTS_URL=" http://host.docker.internal:4011/ ", TTS_STYLE="OpenAI",
                                   TTS_VOICE="nova"))
        self.assertEqual((cfg.tts_url, cfg.tts_style, cfg.tts_voice),
                         ("http://host.docker.internal:4011", "openai", "nova"))
        for bad in ({"TTS_STYLE": "elevenlabs"}, {"TTS_STYLE": "piper"}, {"TTS_VOICE": "bad voice"},
                    {"TTS_VOICE": "../x"}):
            with self.assertRaises(ConfigError, msg=bad):
                load_config(self.env(TTS_URL="http://127.0.0.1:4011", **bad))
        self.assertEqual(load_config(self.env()).video_max_ms, 120000)


# ---------------------------------------------------------------- the speech server clients
class ClientTest(unittest.TestCase):
    def setUp(self):
        self.fake = FakeTTS()
        self.tmp = tempfile.TemporaryDirectory()
        self.dest = Path(self.tmp.name) / "a.wav"

    def tearDown(self):
        self.fake.close()
        self.tmp.cleanup()

    def test_openai(self):
        tts.synthesize("openai", self.fake.url, "", "hello world", self.dest, 10)
        self.assertEqual(self.dest.read_bytes(), FakeTTS.WAV)
        self.assertEqual(self.fake.bodies[-1], {"model": "tts-1", "input": "hello world", "voice": "alloy",
                                                "response_format": "wav"})
        self.assertEqual(tts.health("openai", self.fake.url, "")[0], True)

    def test_errors(self):
        self.fake.down = True
        with self.assertRaises(tts.TTSError) as cm:
            tts.synthesize("openai", self.fake.url, "", "Hello.", self.dest, 10)
        self.assertEqual(cm.exception.kind, "unavailable")
        self.assertEqual(tts.health("openai", "http://127.0.0.1:9", "")[0], False)
        with self.assertRaises(tts.TTSError):
            tts.synth_openai("http://127.0.0.1:9", "", "x", self.dest, 2)


# ---------------------------------------------------------------- the endpoint, cache and worker
def bot_reply(h: Harness, text: str) -> str:
    """A message from the R1, delivered to the bot, and the bot's answer; returns the answer's message id."""
    mid = uid()
    st, _, _ = h.client.req("POST", "/v1/messages", {"id": mid, "bot_id": "agent", "text": "a question",
                                                     "created_at": "2026-12-17T10:00:00+08:00", "item_id": None})
    assert st == 202, st
    h.drive(lambda: h.app.db.one("SELECT 1 AS x FROM deliveries WHERE id=? AND status='delivered'", (mid,)),
            what="delivery")
    h.app.link.reply(mid, text)
    return h.app.db.one("SELECT msg_id FROM replies WHERE event_id=? ORDER BY created DESC LIMIT 1",
                        (mid,))["msg_id"]


class SpeechAPITest(unittest.TestCase):
    style = "openai"

    def setUp(self):
        self.fake = FakeTTS()
        self.h = Harness(mode="live", tts_url=self.fake.url, tts_style=self.style,
                         app_kw={"speech_transcode": fake_transcode})
        self.c = self.h.client

    def tearDown(self):
        self.h.close()
        self.fake.close()

    @property
    def sp(self) -> Speech:
        return self.h.app.speech

    def bot_reply(self, text: str) -> str:
        return bot_reply(self.h, text)

    def get(self, msg_id: str, wait: float = 0):
        return self.c.req("GET", f"/v1/messages/{msg_id}/speech?wait={wait}")

    def test_config_reports_the_features(self):
        st, js, _ = self.c.req("GET", "/v1/config")
        self.assertEqual(js["features"], {"speech": True, "crop": False, "store_only": True, "attach": True,
                                          "transcript": True})

    def test_first_request_starts_then_audio_is_cached(self):
        m = self.bot_reply("**OK**, see you [tomorrow](https://example.com). 😀")
        st, js, _ = self.get(m)
        self.assertEqual((st, js), (202, {"state": "working"}))
        st, js, _ = self.get(m)  # asked again while waiting: still one job
        self.assertEqual(st, 202)
        self.assertTrue(self.sp.step())
        self.assertFalse(self.sp.step())
        self.assertEqual(self.fake.texts, ["OK, see you tomorrow."])
        st, body, hdrs = self.get(m)
        self.assertEqual(st, 200)
        self.assertEqual(hdrs["content-type"], "audio/mp4")
        self.assertEqual(int(hdrs["content-length"]), len(body))
        self.assertTrue(body.startswith(b"\x00\x00\x00\x18ftyp"))
        self.assertEqual(self.get(m)[1], body)
        self.assertEqual(len(self.fake.texts), 1)  # cached: no second synthesis
        cached = list((self.h.dir / "speech").glob("*.m4a"))
        self.assertEqual(len(cached), 1)
        self.assertNotIn(m, cached[0].name)
        self.assertEqual(list((self.h.dir / "speech" / "work").iterdir()), [])

    def test_wait_returns_the_audio_when_it_is_ready(self):
        self.sp.start()
        m = self.bot_reply("Hello.")
        st, body, hdrs = self.get(m, wait=10)
        self.assertEqual((st, hdrs["content-type"]), (200, "audio/mp4"))

    def test_not_found_and_bad_requests(self):
        self.assertEqual(self.get(uid())[0], 404)
        self.assertEqual(self.get("not-a-uuid")[0], 404)
        st, js, _ = self.get(uid(), wait="x")
        self.assertEqual((st, js["error"]["code"]), (400, "invalid_wait"))
        # the R1's own message is not a bot reply
        me = uid()
        self.c.req("POST", "/v1/messages", {"id": me, "text": "what I said", "item_id": None})
        self.assertEqual(self.get(me)[1]["error"]["code"], "not_found")
        # the answer to the bridge self-test is never shown, so never read
        db = self.h.app.db
        ev, msg = uid(), uid()
        with db.tx() as c:
            c.execute("INSERT INTO deliveries(id, type, bot_id, ref_id, status, item_ids, spec, created, delivered) "
                      "VALUES(?, 'bridge_test', 'agent', ?, 'delivered', '[]', '{}', ?, ?)",
                      (ev, ev, time.time(), time.time()))
            c.execute("INSERT INTO replies(msg_id, event_id, bot_id, text, text_hash, created) VALUES(?,?,?,?,?,?)",
                      (msg, ev, "agent", "ok", "h", time.time()))
        self.assertEqual(self.get(msg)[0], 404)
        self.assertEqual(self.fake.texts, [])

    def test_nothing_to_say(self):
        m = self.bot_reply("👍 https://example.com/x")
        st, js, _ = self.get(m)
        self.assertEqual((st, js["error"]["code"]), (422, "nothing_to_say"))
        self.assertEqual(self.fake.requests, [])

    def test_server_down_gives_503_once_then_tries_again_later(self):
        m = self.bot_reply("Hello.")
        self.fake.down = True
        self.assertEqual(self.get(m)[0], 202)
        self.sp.step()
        st, js, _ = self.get(m)
        self.assertEqual((st, js["error"]["code"]), (503, "speech_unavailable"))
        n = len(self.fake.requests)
        self.assertEqual(self.get(m)[0], 503)  # within the pause: not tried again
        self.assertFalse(self.sp.step())
        self.assertEqual(len(self.fake.requests), n)
        self.fake.down = False
        for k in list(self.sp.failed):
            self.sp.failed[k] = (0.0, "unavailable")
        self.assertEqual(self.get(m)[0], 202)
        self.sp.step()
        self.assertEqual(self.get(m)[0], 200)

    def test_off_without_a_server(self):
        h = Harness(mode="live")
        try:
            st, js, _ = h.client.req("GET", "/v1/config")
            self.assertEqual(js["features"]["speech"], False)
            m = bot_reply(h, "Hello.")
            st, js, _ = h.client.req("GET", f"/v1/messages/{m}/speech")
            self.assertEqual((st, js["error"]["code"]), (503, "speech_unavailable"))
            self.assertFalse((h.dir / "speech").exists())
        finally:
            h.close()

    def test_restart_leaves_nothing_stuck(self):
        m = self.bot_reply("Hello.")
        self.assertEqual(self.get(m)[0], 202)
        work = self.h.dir / "speech" / "work"
        (work / "half-made.m4a").write_bytes(b"x")
        self.h.restart()
        self.c = self.h.client
        self.assertFalse((work / "half-made.m4a").exists())
        self.assertEqual(self.get(m)[0], 202)  # asked again: queued again
        self.assertTrue(self.h.app.speech.step())
        self.assertEqual(self.get(m)[0], 200)

    def test_a_slow_server_does_not_hold_up_the_bridge(self):
        self.fake.release.clear()
        self.sp.start()
        m = self.bot_reply("Hello.")
        self.assertEqual(self.get(m)[0], 202)
        time.sleep(0.3)
        t0 = time.monotonic()
        m2 = self.bot_reply("Second one.")  # delivery and replies go on
        st, js, _ = self.get(m2, wait=1)
        self.assertEqual(st, 202)
        self.assertLess(time.monotonic() - t0, 8)
        self.fake.release.set()
        self.h.drive(lambda: self.get(m2)[0] == 200, what="second reply read", timeout=15)
        self.assertEqual(self.get(m)[0], 200)

    def test_reply_text_is_never_logged(self):
        with self.assertLogs("r1-bridge", level="DEBUG") as logs:
            logging.getLogger("r1-bridge").debug("start")
            m = self.bot_reply(SECRET_TEXT)
            self.get(m)
            self.sp.step()
            self.assertEqual(self.get(m)[0], 200)
            self.fake.down = True
            m2 = self.bot_reply(SECRET_TEXT + " Say it again.")
            self.get(m2)
            self.sp.step()
        joined = "\n".join(logs.output)
        self.assertNotIn("investors", joined)
        self.assertIn("speech made", joined)

    def test_cache_is_pruned_by_age_and_size(self):
        d = self.h.dir / "speech"
        now = time.time()
        for i, age_days in enumerate((10, 3, 2, 1, 0)):
            p = d / f"{i:040d}.m4a"
            p.write_bytes(b"x" * 1000)
            os.utime(p, (now - age_days * 86400, now - age_days * 86400))
        self.assertEqual(self.sp.prune(now), 1)  # older than 7 days
        self.h.app.cfg.speech_max_bytes = 2500
        self.assertEqual(self.sp.prune(now), 2)  # then the oldest until it fits
        self.assertEqual(sorted(p.name[:40] for p in d.glob("*.m4a")), [f"{3:040d}", f"{4:040d}"])

    def test_long_reply_is_cut_before_it_is_sent(self):
        m = self.bot_reply("This is a long test reply to check the cut. " * 80)
        self.get(m)
        self.sp.step()
        self.assertLessEqual(len(self.fake.texts[0]), 400)
        self.assertTrue(self.fake.texts[0].endswith(speech_mod.MORE_EN))


@unittest.skipUnless(HAVE_FFMPEG, "ffmpeg is built into the bridge image; this image has none")
class RealTranscodeTest(unittest.TestCase):
    def test_wav_becomes_aac_in_mp4(self):
        with tempfile.TemporaryDirectory() as d:
            src, dst = Path(d) / "a.wav", Path(d) / "a.m4a"
            src.write_bytes(FakeTTS.WAV)
            speech_mod.transcode(src, dst)
            r = subprocess.run(["ffprobe", "-v", "error", "-show_entries",
                                "stream=codec_name,sample_rate,channels:format=format_name", "-of",
                                "default=nw=1", str(dst)], capture_output=True, text=True)
            self.assertIn("codec_name=aac", r.stdout)
            self.assertIn("sample_rate=24000", r.stdout)
            self.assertIn("channels=1", r.stdout)
            self.assertIn("mp4", r.stdout)
            data = dst.read_bytes()
            self.assertLess(data.find(b"moov"), data.find(b"mdat"))  # faststart: playback starts at once

    def test_whole_flow_with_ffmpeg(self):
        fake = FakeTTS()
        h = Harness(mode="live", tts_url=fake.url, tts_style="openai")
        try:
            self.assertTrue(h.app.speech.enabled)
            h.app.speech.start()
            msg = bot_reply(h, "OK.")
            st, body, hdrs = h.client.req("GET", f"/v1/messages/{msg}/speech?wait=20")
            self.assertEqual((st, hdrs["content-type"]), (200, "audio/mp4"))
            self.assertIn(b"ftyp", body[:16])
        finally:
            h.close()
            fake.close()


class DoctorSpeechLineTest(unittest.TestCase):
    def line(self, cfg):
        import io
        from r1bridge.doctor import Report, speech_line
        out = io.StringIO()
        r = Report(out)
        speech_line(r, cfg)
        lines = [ln for ln in out.getvalue().splitlines() if ln.startswith("[")]
        self.assertEqual(len(lines), 1, out.getvalue())
        return r.failed, lines[0]

    def test_one_line(self):
        fake = FakeTTS()
        h = Harness(mode="live")
        try:
            cfg = h.app.cfg
            failed, line = self.line(cfg)
            self.assertEqual(failed, 0)  # off is not a failure
            self.assertIn("off", line)
            cfg.tts_url, cfg.tts_style = fake.url, "openai"
            failed, line = self.line(cfg)
            self.assertEqual(bool(failed), not HAVE_FFMPEG)
            cfg.tts_url = "http://127.0.0.1:9"  # nothing listens there
            failed, line = self.line(cfg)
            self.assertEqual(failed, 1)
            self.assertIn("[FAIL]", line)
        finally:
            h.close()
            fake.close()


if __name__ == "__main__":
    unittest.main()
