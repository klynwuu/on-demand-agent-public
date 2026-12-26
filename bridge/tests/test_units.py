"""Unit tests: raw-media rule, URL rules, config/bots.json, text helpers, storage paths, redaction."""
from __future__ import annotations

import io
import json
import logging
import tempfile
import unittest
from pathlib import Path

from fakes import JPEG, Harness, fake_aac, fake_mp4, sha, uid
from r1bridge import egress
from r1bridge.asr import compact_words
from r1bridge.config import Bot, Config, ConfigError, load_bots, load_config
from r1bridge.storage import Storage, StorageError
from r1bridge.transcript import place_markers
from r1bridge.util import RedactFilter, fmt_duration, fmt_offset, is_uuid4, parse_rfc3339, register_secret
from r1bridge.webhook import LiveWebhook, WebhookError

GOOD_TOKEN = "q8Zr3Lk2Vn9Xp4Tb7Wm1Yc6Hd5Fg0Js2"


class RawMediaRuleTest(unittest.TestCase):
    """Original audio and video must never leave the Mac (egress.py is the single gate)."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.d = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def f(self, data: bytes) -> Path:
        p = self.d / uid()
        p.write_bytes(data)
        return p

    def test_shareable_jpeg_refuses_audio_video_and_disguises(self):
        jpg = self.f(JPEG)
        for kind in ("recording", "voice", "video", "hologram", None):
            with self.assertRaises(egress.RawMediaBlocked, msg=kind):
                egress.shareable_jpeg({"kind": kind, "mime": "image/jpeg"}, jpg)
        for data in (fake_aac(5000), fake_mp4(5000), b"RIFF....WAVEfmt " + b"\0" * 100, b""):
            with self.assertRaises(egress.RawMediaBlocked):
                egress.shareable_jpeg({"kind": "photo", "mime": "image/jpeg"}, self.f(data))
        with self.assertRaises(egress.RawMediaBlocked):
            egress.shareable_jpeg({"kind": "photo", "mime": "audio/aac"}, jpg)
        # a PNG header with garbage behind it is never passed through as-is
        png = self.f(b"\x89PNG\r\n\x1a\n" + b"\0" * 50)
        with self.assertRaises((egress.PhotoUnavailable, egress.RawMediaBlocked)):
            egress.shareable_jpeg({"kind": "photo", "mime": "image/png"}, png)
        if egress.Image is not None:
            out = egress.shareable_jpeg({"kind": "keyframe", "mime": "image/jpeg"}, jpg)
            self.assertEqual(out[:3], b"\xff\xd8\xff")
            self.assertNotEqual(out, JPEG)  # re-encoded (the original carries a comment segment)

    def test_payload_check(self):
        egress.check_payload({"text": "x", "photos": [{"n": 1, "title": "photo 1", "offset_ms": 0}]})
        bad = [
            {"photos": [{"n": 1, "item_id": uid()}]},
            {"photos": [{"n": 1, "url": "https://x/y.jpg"}]},
            {"photos": [{"n": 1, "data": "base64..."}]},
            {"photos": "nope"},
            {"files": []},
            {"path": "/data/media/x.aac"},
        ]
        for p in bad:
            with self.assertRaises(egress.RawMediaBlocked, msg=p):
                egress.check_payload(p)
        with self.assertRaises(egress.RawMediaBlocked):
            egress.check_payload({"text": "see /srv/data/media/2026/x.aac", "photos": []}, Path("/srv/data/media"))

    def test_asr_must_be_local(self):
        for u in ("http://127.0.0.1:4001", "http://host.docker.internal:4001", "http://localhost:4001"):
            self.assertIsNone(egress.check_asr_url(u))
        for u in ("https://asr.example.com", "http://10.0.0.5:4001", "http://100.64.1.2:4001", "ftp://127.0.0.1"):
            self.assertIsNotNone(egress.check_asr_url(u), u)
        with self.assertRaises(egress.RawMediaBlocked):
            egress.open_for_asr({"kind": "recording"}, self.f(b"x"), "https://evil.example/asr")
        with self.assertRaises(egress.RawMediaBlocked):
            egress.open_for_asr({"kind": "photo"}, self.f(JPEG), "http://127.0.0.1:4001")
        bots = Path(__file__).resolve().parent.parent / "bots.example.json"
        with self.assertRaises(ConfigError):
            load_config({"R1_DEVICE_TOKEN": GOOD_TOKEN, "BOTS_FILE": str(bots), "ASR_URL": "https://asr.example.com"})

    def test_webhook_url_rules(self):
        self.assertIsNone(egress.check_webhook_url("https://api.example.com/hook"))
        self.assertIsNotNone(egress.check_webhook_url("http://api.example.com/hook"))
        self.assertIsNotNone(egress.check_webhook_url("http://127.0.0.1:9/hook"))  # loopback only in tests
        self.assertIsNone(egress.check_webhook_url("http://127.0.0.1:9/hook", allow_loopback_http=True))
        self.assertIsNotNone(egress.check_webhook_url("http://10.1.1.1/hook", allow_loopback_http=True))
        self.assertIsNotNone(egress.check_webhook_url("https://user:pw@x.com/hook"))
        bot = Bot("agent", "Agent", True, "U", "K", webhook_url="http://127.0.0.1:9/hook", webhook_key="k" * 20)
        with self.assertRaises(WebhookError) as cm:
            LiveWebhook().send(bot, {"photos": []})
        self.assertEqual(cm.exception.kind, "not_configured")
        cfg = Config(mode="live", bots=[bot])
        ready, why = cfg.bot_status(bot)
        self.assertFalse(ready)
        self.assertIn("https://", why)


class RawMediaIntegrationTest(unittest.TestCase):
    def test_nothing_but_images_leaves_in_live_mode(self):
        h = Harness(mode="live")
        try:
            c = h.client
            audio, v1, voice = fake_aac(40_000, 11), fake_mp4(50_000, 12), fake_aac(9_000, 13)
            rec = c.send_item(audio, "recording", duration_ms=12000)
            c.send_item(JPEG, "photo", parent_id=rec, offset_ms=1000)
            vid = c.send_item(v1, "video", duration_ms=5000)
            c.send_item(JPEG, "keyframe", parent_id=vid, offset_ms=100)
            disguised = c.send_item(fake_mp4(20_000, 14), "photo", mime="image/jpeg")  # an MP4 claiming to be a JPEG
            vo = c.send_item(voice, "voice", duration_ms=2000)
            c.req("POST", "/v1/messages", {"id": uid(), "text": None, "item_id": vo})
            h.drive(lambda: len(h.hook.received) >= 4, what="all deliveries", timeout=20)
            media = str(h.app.storage.root)
            for p in h.hook.received:
                blob = json.dumps(p, ensure_ascii=False)
                self.assertNotIn(media, blob)
                for f in p["photos"]:
                    self.assertEqual(set(f), {"n", "title", "offset_ms"})
            # over MCP: the disguised "photo" and every audio/video item are refused
            for p in h.hook.received:
                for f in p["photos"]:
                    res = h.mcp.call("get_r1_photo", event_id=p["event_id"], n=f["n"])
                    if p["event_id"] == disguised:
                        self.assertTrue(res["isError"])
                    for c_ in res["content"]:
                        if c_["type"] == "image":
                            import base64
                            data = base64.b64decode(c_["data"])
                            self.assertEqual(data[:3], b"\xff\xd8\xff")
                            self.assertNotIn(sha(data), {sha(audio), sha(v1), sha(voice)})
            # audio/video went to the local ASR and nowhere else
            self.assertEqual({c_["sha"] for c_ in h.asr.calls}, {sha(audio), sha(v1), sha(voice)})
        finally:
            h.close()


class ConfigTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.d = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def bots(self, obj) -> Path:
        p = self.d / "bots.json"
        p.write_text(json.dumps(obj))
        return p

    def test_bots_json_rules(self):
        ok = {"bots": [{"id": "agent", "name": "Agent", "default": True, "webhook_url_env": "R1_BOT_AGENT_WEBHOOK_URL",
                        "webhook_key_env": "R1_BOT_AGENT_WEBHOOK_KEY"},
                       {"id": "work", "name": "Work", "webhook_url_env": "R1_BOT_WORK_WEBHOOK_URL",
                        "webhook_key_env": "R1_BOT_WORK_WEBHOOK_KEY"}]}
        bots = load_bots(self.bots(ok), {"R1_BOT_WORK_WEBHOOK_URL": "https://x/y", "R1_BOT_WORK_WEBHOOK_KEY": "k"})
        self.assertEqual([(b.id, b.default) for b in bots], [("agent", True), ("work", False)])
        self.assertEqual((bots[1].webhook_url, bots[1].webhook_key), ("https://x/y", "k"))
        broken = [
            {"bots": []},
            {"bots": [{"id": "Agent!", "name": "x", "webhook_url_env": "A_URL", "webhook_key_env": "A_KEY"}]},
            {"bots": [{"id": "a", "name": "x", "webhook_url_env": "https://real-url", "webhook_key_env": "A_KEY"}]},
            {"bots": [{"id": "a", "name": "x", "webhook_url_env": "A_URL", "webhook_key_env": "A_URL"}]},
            {"bots": [{"id": "a", "name": "x", "default": True, "webhook_url_env": "A_URL", "webhook_key_env": "A_KEY"},
                      {"id": "b", "name": "y", "default": True, "webhook_url_env": "B_URL", "webhook_key_env": "B_KEY"}]},
            {"bots": [{"id": "a", "name": "x", "webhook_url_env": "A_URL", "webhook_key_env": "A_KEY"},
                      {"id": "a", "name": "y", "webhook_url_env": "B_URL", "webhook_key_env": "B_KEY"}]},
        ]
        for b in broken:
            with self.assertRaises(ConfigError, msg=b):
                load_bots(self.bots(b), {})
        nodefault = load_bots(self.bots({"bots": [{"id": "a", "name": "x", "webhook_url_env": "A_URL",
                                                   "webhook_key_env": "A_KEY"}]}), {})
        self.assertTrue(nodefault[0].default)
        self.assertEqual(load_bots(Path(__file__).resolve().parent.parent / "bots.example.json", {})[0].id, "agent")

    def test_readiness_live_vs_mock(self):
        p = Path(__file__).resolve().parent.parent / "bots.example.json"
        env = {"R1_DEVICE_TOKEN": GOOD_TOKEN, "BOTS_FILE": str(p), "R1_MODE": "live"}
        cfg = load_config(env)
        ready, why = cfg.bot_status(cfg.bots[0])
        self.assertFalse(ready)
        for name in ("R1_BOT_AGENT_WEBHOOK_URL", "R1_BOT_AGENT_WEBHOOK_KEY"):
            self.assertIn(name, why)
        env.update({"R1_BOT_AGENT_WEBHOOK_URL": "http://agent.example/hook", "R1_BOT_AGENT_WEBHOOK_KEY": "s" * 24})
        cfg = load_config(env)
        self.assertIn("https://", cfg.bot_status(cfg.bots[0])[1])
        env["R1_BOT_AGENT_WEBHOOK_URL"] = "https://agent.example/hook"
        cfg = load_config(env)
        self.assertTrue(cfg.ready(cfg.bots[0]))
        cfg = load_config({"R1_DEVICE_TOKEN": GOOD_TOKEN, "BOTS_FILE": str(p), "MOCK_UNREADY_BOTS": "agent"})
        self.assertEqual(cfg.mode, "mock")
        self.assertFalse(cfg.ready(cfg.bots[0]))
        with self.assertRaises(ConfigError):
            load_config({"R1_DEVICE_TOKEN": GOOD_TOKEN, "BOTS_FILE": str(p), "R1_MODE": "production"})


class TextTest(unittest.TestCase):
    def test_markers(self):
        from fakes import SCRIPT_TEXT, script_words
        w = compact_words({"words": script_words()})
        self.assertEqual(place_markers(SCRIPT_TEXT, w, [(3000, "photo 1 @ 0:03")]),
                         "Hello everyone. [photo 1 @ 0:03] Today we discuss the budget. The second topic is hiring. "
                         "Finally the schedule.")
        # Chinese text has no spaces: the marker goes right at the sentence start (this fixture stays Chinese)
        zh = "大家好。今天我们讨论预算。"
        zw = [[i * 500, i * 500 + 500, ch] for i, ch in enumerate(c for c in zh if c != "。")]
        self.assertEqual(place_markers(zh, zw, [(2000, "photo 1 @ 0:02")]), "大家好。[photo 1 @ 0:02]今天我们讨论预算。")
        self.assertTrue(place_markers(SCRIPT_TEXT, [], [(3000, "photo 1")]).endswith("\n[photo 1]"))
        self.assertTrue(place_markers(SCRIPT_TEXT, w, [(10 ** 7, "photo 9")]).endswith("[photo 9]"))
        out = place_markers(SCRIPT_TEXT, w, [(8000, "b"), (3000, "a")])
        self.assertLess(out.index("[a]"), out.index("[b]"))
        en = place_markers("hello world. this is a test", [[i * 500, 0, t] for i, t in
                                                           enumerate("hello world this is a test".split())], [(2000, "p")])
        self.assertEqual(en, "hello world. [p] this is a test")

    def test_compact_words_and_segments_fallback(self):
        self.assertEqual(compact_words({"words": [{"word": "hi", "start": 1.2, "end": 1.5}]}), [[1200, 1500, "hi"]])
        self.assertEqual(compact_words({"segments": [{"text": "hello", "start": 0, "end": 1}]}), [[0, 1000, "hello"]])
        self.assertEqual(compact_words({"text": "x"}), [])

    def test_formats(self):
        self.assertEqual(fmt_offset(670000), "11:10")
        self.assertEqual(fmt_offset(3723000), "1:02:03")
        self.assertEqual(fmt_offset(None), "0:00")
        self.assertEqual(fmt_duration(2680000), "44 min 40 s")
        self.assertEqual(fmt_duration(28000), "28 s")
        self.assertTrue(is_uuid4("0b6f1c8e-2d3a-4f5b-9c7d-1e2f3a4b5c6d"))
        self.assertFalse(is_uuid4("0B6F1C8E-2D3A-4F5B-9C7D-1E2F3A4B5C6D"))
        self.assertIsNotNone(parse_rfc3339("2026-12-16T14:32:05.120+08:00"))
        self.assertIsNotNone(parse_rfc3339("2026-12-16T06:32:05Z"))
        self.assertIsNone(parse_rfc3339("2026-12-16 14:32"))


class StorageTest(unittest.TestCase):
    def test_paths_are_server_made(self):
        with tempfile.TemporaryDirectory() as t:
            st = Storage(Path(t))
            rel = st.new_rel_path("recording", "audio/aac")
            self.assertRegex(rel, r"^\d{4}/\d{2}/\d{2}/recording-[0-9a-f]{32}\.aac$")
            self.assertRegex(st.new_rel_path("photo", "image/png"), r"\.png$")
            self.assertRegex(st.new_rel_path("weird", "x/y"), r"/item-[0-9a-f]{32}\.bin$")
            for bad in ("../../etc/passwd", "2026/12/16/../../../x.aac", "/etc/passwd", "2026/12/16/recording-x.aac"):
                with self.assertRaises(StorageError):
                    st.path(bad)
            st.write_chunk(rel, 0, 5, io.BytesIO(b"hello"))
            with self.assertRaises(Exception):
                st.write_chunk(rel, 5, 10, io.BytesIO(b"abc"))  # client sends less than declared
            self.assertEqual(st.size_on_disk(rel), 5)


class RedactionTest(unittest.TestCase):
    def test_secrets_never_logged(self):
        register_secret("my-device-token-abcdef123456")
        rec = logging.LogRecord("x", logging.INFO, "f", 1, "tok=%s url=%s auth=%s", (
            "my-device-token-abcdef123456", "https://agent.example/hook?k=1", "Bearer s3cr3t"), None)
        RedactFilter().filter(rec)
        msg = rec.getMessage()
        for s in ("my-device-token-abcdef123456", "agent.example", "s3cr3t"):
            self.assertNotIn(s, msg)


if __name__ == "__main__":
    unittest.main()
