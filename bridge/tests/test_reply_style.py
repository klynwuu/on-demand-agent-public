"""When a reply is spoken (spec 0.4.0 5.0, protocol 6.1 and 6.2): reply_style, and reply_to_r1 speech and style."""
from __future__ import annotations

import json
import time
import unittest

from fakes import FakeTTS, Harness, fake_aac, uid
from test_speech import fake_transcode

SPOKEN = "Meeting tomorrow at ten, remember the budget."


class ReplyStyleTest(unittest.TestCase):
    def setUp(self):
        self.fake = FakeTTS()
        self.h = Harness(mode="live", tts_url=self.fake.url, tts_style="openai",
                         app_kw={"speech_transcode": fake_transcode})
        self.c, self.m = self.h.client, self.h.mcp

    def tearDown(self):
        self.h.close()
        self.fake.close()

    def delivered(self, n: int) -> None:
        self.h.drive(lambda: len(self.h.hook.received) >= n, what=f"{n} deliveries")

    def typed(self, text: str = "When is the meeting tomorrow?") -> str:
        mid = uid()
        self.c.req("POST", "/v1/messages", {"id": mid, "text": text, "item_id": None,
                                            "created_at": "2026-12-17T10:00:00.000+08:00"})
        self.delivered(len(self.h.hook.received) + 1)
        return mid

    def spoken(self) -> str:
        vid = self.c.send_item(fake_aac(8000, 4), "voice", duration_ms=2500)
        mid = uid()
        self.c.req("POST", "/v1/messages", {"id": mid, "text": None, "item_id": vid,
                                            "created_at": "2026-12-17T10:01:00.000+08:00"})
        self.delivered(len(self.h.hook.received) + 1)
        return mid

    def bot_events(self):
        return [e["message"] for e in self.c.events()["events"]
                if e["type"] == "message" and e["message"]["role"] == "bot"]

    def reply_row(self, event_id: str):
        return self.h.app.db.one("SELECT * FROM replies WHERE event_id=? ORDER BY created DESC LIMIT 1", (event_id,))

    def read_aloud(self, msg_id: str) -> str:
        n = len(self.fake.texts)
        st, js, _ = self.c.req("GET", f"/v1/messages/{msg_id}/speech")
        self.assertEqual(st, 202, js)
        self.h.app.speech.step()
        self.assertEqual(self.c.req("GET", f"/v1/messages/{msg_id}/speech")[0], 200)
        self.assertEqual(len(self.fake.texts), n + 1)
        return self.fake.texts[-1]

    # ----- going out -----
    def test_reply_style_in_webhook_and_get_r1_event(self):
        t = self.typed()
        v = self.spoken()
        rec = self.c.send_item(fake_aac(20_000), "recording", duration_ms=60_000)
        self.delivered(3)
        styles = {p["event_id"]: p["reply_style"] for p in self.h.hook.received}
        self.assertEqual(styles, {t: "text", v: "voice", rec: "text"})
        self.assertEqual(self.m.call_json("get_r1_event", event_id=v)["reply_style"], "voice")
        self.assertEqual(self.m.call_json("get_r1_event", event_id=t[:8])["reply_style"], "text")

    # ----- coming back -----
    def test_default_style_follows_the_event(self):
        t, v = self.typed(), self.spoken()
        rt = self.m.call_json("reply_to_r1", event_id=t, text="Ten.")
        rv = self.m.call_json("reply_to_r1", event_id=v, text="The meeting is at ten.")
        self.assertEqual((rt["style"], rv["style"]), ("text", "voice"))
        self.assertNotIn("note", rt)
        styles = {e["reply_to"]: e["style"] for e in self.bot_events()}
        self.assertEqual(styles, {t: "text", v: "voice"})

    def test_owner_wish_overrides_and_speech_is_read(self):
        t = self.typed("Answer me by voice from now on. When is the meeting tomorrow?")
        r = self.m.call_json("reply_to_r1", event_id=t, text="**Tomorrow 10:00**, room B.\n- bring the budget\n- bring the slides",
                             speech=SPOKEN, style="voice")
        self.assertEqual((r["style"], r["speech"]), ("voice", "yours"))
        ev = self.bot_events()[-1]
        self.assertEqual(ev["style"], "voice")
        self.assertNotIn("speech", ev)  # the app never gets the speech text itself
        self.assertEqual(self.read_aloud(ev["id"]), SPOKEN)
        # and the other way round: a spoken question, answered as text on request
        v = self.spoken()
        r = self.m.call_json("reply_to_r1", event_id=v, text="OK, text only from now on.", style="TEXT")
        self.assertEqual(r["style"], "text")
        self.assertEqual(self.read_aloud(self.bot_events()[-1]["id"]), "OK, text only from now on.")

    def test_bad_values_never_lose_the_reply(self):
        t = self.typed()
        cases = [({"style": "loud"}, "style must be voice or text", "the text"),
                 ({"style": 3}, "style must be voice or text", "the text"),
                 ({"speech": "s" * 601}, "speech must be 1 to 600", "the text"),
                 ({"speech": ["x"]}, "speech must be a string", "the text"),
                 ({"speech": "   "}, None, "the text"),
                 ({"speech": None, "style": None}, None, "the text"),
                 ({"speech": "", "style": ""}, None, "the text")]
        for i, (extra, note, said) in enumerate(cases):
            r = self.m.call_json("reply_to_r1", event_id=t, text=f"Reply {i}.", **extra) if i < 5 else None
            if r is None:  # five replies per event: the rest go to a new event
                t = self.typed()
                r = self.m.call_json("reply_to_r1", event_id=t, text=f"Reply {i}.", **extra)
            self.assertTrue(r["ok"], extra)
            self.assertEqual((r["speech"], r["style"]), (said, "text"), extra)
            if note:
                self.assertIn(note, r["note"])
            else:
                self.assertNotIn("note", r, extra)
            self.assertEqual(self.bot_events()[-1]["text"], f"Reply {i}.")
        row = self.reply_row(t)
        self.assertIsNone(row["speech"])
        self.assertEqual(row["style"], "text")
        # an unknown argument from a newer or older bot is ignored
        r = self.m.call_json("reply_to_r1", event_id=t, text="One more.", mood="happy")
        self.assertTrue(r["ok"])

    def test_bad_speech_falls_back_to_the_text(self):
        t = self.typed()
        self.m.call_json("reply_to_r1", event_id=t, text="OK, tomorrow at ten.", speech="😀 https://example.com")
        self.assertEqual(self.read_aloud(self.bot_events()[-1]["id"]), "OK, tomorrow at ten.")
        long_text = "This is a long reply to check the cut. " * 60
        self.m.call_json("reply_to_r1", event_id=t, text=long_text)
        said = self.read_aloud(self.bot_events()[-1]["id"])
        self.assertLessEqual(len(said), 400)
        self.assertTrue(said.endswith("The rest is on the screen."))

    def test_same_text_still_counts_once(self):
        t = self.typed()
        a = self.m.call_json("reply_to_r1", event_id=t, text="Ten.", speech="The meeting is at ten.", style="voice")
        b = self.m.call_json("reply_to_r1", event_id=t, text="Ten.", speech="Something else.", style="text")
        self.assertEqual((a["duplicate"], b["duplicate"], b["replies_used"]), (False, True, 1))
        rows = self.h.app.db.all("SELECT speech, style FROM replies WHERE event_id=?", (t,))
        self.assertEqual([dict(r) for r in rows], [{"speech": "The meeting is at ten.", "style": "voice"}])
        self.assertEqual(len(self.bot_events()), 1)

    def test_old_replies_without_the_new_fields(self):
        t = self.typed()
        msg = uid()
        with self.h.app.db.tx() as c:  # as stored by the previous version: no speech, no style
            c.execute("INSERT INTO replies(msg_id, event_id, bot_id, text, text_hash, created) VALUES(?,?,?,?,?,?)",
                      (msg, t, "agent", "A reply stored by an older version.", "old", time.time()))
        self.assertEqual(self.read_aloud(msg), "A reply stored by an older version.")
        self.assertEqual(self.m.call_json("get_r1_event", event_id=t)["replies"], ["A reply stored by an older version."])

    def test_mock_bot_and_bridge_test_still_work(self):
        h = Harness(mode="mock")
        try:
            vid = h.client.send_item(fake_aac(8000, 4), "voice", duration_ms=2500)
            mid = uid()
            h.client.req("POST", "/v1/messages", {"id": mid, "text": None, "item_id": vid})
            h.drive(lambda: h.app.db.one("SELECT 1 AS x FROM replies WHERE event_id=?", (mid,)), what="mock reply",
                    timeout=15)
            self.assertEqual(h.app.db.one("SELECT style FROM replies WHERE event_id=?", (mid,))["style"], "voice")
        finally:
            h.close()

    def test_tool_schema_stays_tolerant(self):
        st, js, _ = self.m.rpc("tools/list")
        tool = {t["name"]: t for t in js["result"]["tools"]}["reply_to_r1"]
        props, schema = tool["inputSchema"]["properties"], tool["inputSchema"]
        self.assertEqual(schema["required"], ["event_id", "text"])
        self.assertNotIn("additionalProperties", schema)
        for k in ("speech", "style"):
            self.assertEqual(set(props[k]), {"type", "description"}, k)  # no enum or length a client could reject
        self.assertIn("600", props["speech"]["description"])
        self.assertIn("voice", props["style"]["description"])
        json.dumps(tool)  # plain JSON


if __name__ == "__main__":
    unittest.main()
