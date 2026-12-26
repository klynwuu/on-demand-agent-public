"""Mock mode end to end with the real worker threads, plus --doctor and --selftest."""
from __future__ import annotations

import io
import json
import time
import unittest

from fakes import JPEG, MCP_TOKEN, TOKEN, FakeASR, FakeWebhook, Harness, fake_aac, make_config, uid
from r1bridge.config import Bot
from r1bridge.doctor import doctor, selftest


def wait_for(client, cond, timeout=20.0):
    cursor, seen = 0, []
    end = time.time() + timeout
    while time.time() < end:
        js = client.events(cursor, wait=2)
        seen.extend(js["events"])
        cursor = js["cursor"]
        if cond(seen):
            return seen
    raise AssertionError("timed out; events so far: %s" % [(e["type"], e.get("item", e.get("message", {})).get("state"))
                                                          for e in seen])


def bot_reply(seen):
    return [e["message"] for e in seen if e["type"] == "message" and e["message"]["role"] == "bot"]


class MockModeTest(unittest.TestCase):
    def setUp(self):
        self.h = Harness(mode="mock", workers=True, with_hook=False, mock_reply_delay_s=1.0)

    def tearDown(self):
        self.h.close()

    def test_recording_photo_reply_and_restart(self):
        c = self.h.client
        st, js, _ = c.req("GET", "/v1/config")
        self.assertEqual((js["mode"], js["bots"][0]["ready"]), ("mock", True))
        rec = uid()
        c.send_item(JPEG, "photo", parent_id=rec, offset_ms=5500)
        c.send_item(fake_aac(30_000), "recording", id=rec, duration_ms=12000)
        wait_for(c, lambda s: any(e["type"] == "item" and e["item"]["id"] == rec and
                                  e["item"]["state"] == "forwarded" for e in s))
        self.assertEqual(self.h.app.db.one("SELECT COUNT(*) AS n FROM mock_replies")["n"], 1)
        # restart while the fake bot's answer is still pending: it survives in the database
        self.h.restart()
        seen = wait_for(self.h.client, lambda s: bot_reply(s))
        reply = bot_reply(seen)[0]
        self.assertEqual(reply["reply_to"], rec)
        self.assertIn("(mock Agent)", reply["text"])
        self.assertIn("1 photo(s)", reply["text"])
        # it went through the same code as the MCP tool: recorded as a reply, counted against the limit
        r = self.h.app.db.one("SELECT event_id FROM replies")
        self.assertEqual(r["event_id"], rec)
        out = self.h.dir / "mock-out"
        payloads = [json.loads(p.read_text()) for p in (out / "webhook").rglob("*.json")]
        self.assertEqual(len(payloads), 1)
        p = payloads[0]
        self.assertEqual((p["type"], p["event_id"]), ("recording", rec))
        self.assertIn("[photo 1 @ 0:05] The second topic is hiring", p["text"])
        self.assertEqual(p["photos"], [{"n": 1, "title": "photo 1 @ 0:05", "offset_ms": 5500}])
        self.assertEqual(sorted(x.name for x in out.iterdir()), ["webhook"])  # nothing else written, nothing sent
        st, js, _ = self.h.client.req("GET", f"/v1/items/{rec}")
        self.assertEqual(js["state"], "replied")
        # the MCP endpoint works in mock mode as well
        ev = self.h.mcp.call_json("get_r1_event", event_id=rec)
        self.assertEqual(ev["event_id"], rec)
        self.assertEqual(ev["replies"], [bot_reply(seen)[0]["text"]])  # what the R1 already got

    def test_text_message_mock_reply(self):
        c = self.h.client
        mid = uid()
        c.req("POST", "/v1/messages", {"id": mid, "text": "hello", "item_id": None})
        seen = wait_for(c, lambda s: bot_reply(s))
        self.assertEqual(bot_reply(seen)[0]["reply_to"], mid)
        self.assertIn("hello", bot_reply(seen)[0]["text"])

    def test_healthz_reports_workers(self):
        st, js, _ = self.h.client.req("GET", "/healthz")
        self.assertEqual((st, js), (200, {"ok": True}))


class DoctorTest(unittest.TestCase):
    def setUp(self):
        import tempfile
        from pathlib import Path
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self.tmp.name)
        self.asr, self.hook = FakeASR(), FakeWebhook()

    def tearDown(self):
        for s in (self.asr, self.hook):
            s.close()
        self.tmp.cleanup()

    def run_doctor(self, cfg):
        out = io.StringIO()
        code = doctor(cfg=cfg, out=out)
        return code, out.getvalue()

    def test_doctor_live_all_good(self):
        cfg = make_config(self.dir, mode="live", asr=self.asr, hook=self.hook, min_free_bytes=1024)
        code, text = self.run_doctor(cfg)
        self.assertEqual(code, 0, text)
        self.assertIn("MCP token: set", text)
        for secret in (TOKEN, MCP_TOKEN, FakeWebhook.KEY, self.hook.url):
            self.assertNotIn(secret, text)

    def test_doctor_explains_failures(self):
        cfg = make_config(self.dir, mode="live", asr=None, hook=None, mcp_token="")
        cfg.device_token = "short"
        code, text = self.run_doctor(cfg)
        self.assertEqual(code, 1)
        for needle in ("device token", "R1_MCP_TOKEN is empty: the MCP listener is not started", "ASR", "R1_BOT_AGENT_WEBHOOK_URL", "how to fix"):
            self.assertIn(needle, text)
        cfg = make_config(self.dir, mode="live", asr=self.asr, hook=self.hook, mcp_token=TOKEN)
        code, text = self.run_doctor(cfg)
        self.assertEqual(code, 1)
        self.assertIn("is the same as", text)
        cfg.bots[0].webhook_url = "http://agent.example/hook"
        cfg.allow_loopback_http = False
        code, text = self.run_doctor(cfg)
        self.assertIn("https://", text)
        self.assertNotIn("agent.example", text)

    def test_doctor_mock_without_mcp_token_only_warns(self):
        cfg = make_config(self.dir, mode="mock", asr=self.asr, min_free_bytes=1024, mcp_token="")
        code, text = self.run_doctor(cfg)
        self.assertEqual(code, 0, text)
        self.assertIn("[WARN] R1_MCP_TOKEN is empty", text)


class SelftestTest(unittest.TestCase):
    def setUp(self):
        self.h = Harness(mode="live")

    def tearDown(self):
        self.h.close()

    def run_selftest(self, cfg, wait_s=10):
        out = io.StringIO()
        code = selftest(cfg=cfg, out=out, wait_s=wait_s)
        text = out.getvalue()
        for secret in (TOKEN, MCP_TOKEN, FakeWebhook.KEY, self.h.hook.url):
            self.assertNotIn(secret, text)
        return code, text

    def test_round_trip_through_webhook_and_mcp(self):
        self.h.hook.on_receive = lambda p: (time.sleep(0.3), self.h.mcp.call_json(
            "reply_to_r1", event_id=p["event_id"], text="ok"))
        code, text = self.run_selftest(self.h.config())
        self.assertEqual(code, 0, text)
        self.assertRegex(text, r"outbound \(webhook\) HTTP 200 in \d+\.\d s")
        self.assertRegex(text, r"return path \(MCP reply_to_r1\) received, round trip \d+\.\d s")
        self.assertIn("selftest passed", text)

    def test_says_which_half_failed(self):
        cfg = self.h.config()
        cfg.bots.append(Bot("work", "Work", False, "R1_BOT_WORK_WEBHOOK_URL", "R1_BOT_WORK_WEBHOOK_KEY"))
        code, text = self.run_selftest(cfg, wait_s=1)  # nobody answers
        self.assertEqual(code, 1)
        self.assertIn("bot agent: outbound (webhook) HTTP 200", text)
        self.assertIn("bot agent: return path failed", text)
        self.assertIn("bot work: outbound (webhook) is not configured", text)
        cfg = self.h.config()
        cfg.bots[0].webhook_key = "wrong-key-wrong-key"
        code, text = self.run_selftest(cfg, wait_s=1)
        self.assertEqual(code, 1)
        self.assertIn("outbound (webhook) failed: http HTTP 401", text)
        self.assertIn("The return path was not tested", text)
        # a failed bridge_test can never be answered
        eid = self.h.app.db.one("SELECT id FROM deliveries WHERE status='failed'")["id"]
        self.assertTrue(self.h.mcp.call("reply_to_r1", event_id=eid, text="ok")["isError"])

    def test_mock_selftest(self):
        mh = Harness(mode="mock", with_hook=False, mock_reply_delay_s=0.2)
        try:
            out = io.StringIO()
            self.assertEqual(selftest(cfg=mh.config(), out=out, wait_s=10), 0, out.getvalue())
            self.assertIn("mock", out.getvalue())
            self.assertTrue(list((mh.dir / "mock-out" / "webhook").rglob("*bridge_test*.json")))
            self.assertEqual([e for e in mh.client.events()["events"] if e["type"] == "message"], [])
        finally:
            mh.close()


if __name__ == "__main__":
    unittest.main()
