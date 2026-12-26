"""HTTP API contract tests (docs/protocol.md sections 1-5)."""
from __future__ import annotations

import os
import threading
import time
import unittest

from fakes import Client, Harness, fake_aac, sha, uid


class APITest(unittest.TestCase):
    def setUp(self):
        self.h = Harness(mode="live")
        self.c = self.h.client

    def tearDown(self):
        self.h.close()

    # ----- auth -----
    def test_auth_required_everywhere_except_healthz(self):
        anon = Client(self.c.port, token="")
        st, js, _ = anon.req("GET", "/healthz")
        self.assertEqual(st, 200)
        self.assertEqual(js, {"ok": True})
        for method, path in (("GET", "/v1/config"), ("GET", "/v1/events"), ("GET", f"/v1/items/{uid()}"),
                             ("POST", "/v1/items"), ("POST", "/v1/messages"), ("GET", "/nope")):
            st, js, _ = anon.req(method, path)
            self.assertEqual(st, 401, path)
            self.assertEqual(js["error"]["code"], "unauthorized")
        wrong = Client(self.c.port, token="x" * 40)
        st, _, _ = wrong.req("GET", "/v1/config")
        self.assertEqual(st, 401)
        st, _, _ = self.c.req("GET", "/v1/config", headers={"Authorization": "Basic abc"})
        self.assertEqual(st, 401)
        # token prefix of the real one is not enough
        pre = Client(self.c.port, token=self.c.token[:-1])
        self.assertEqual(pre.req("GET", "/v1/config")[0], 401)

    def test_unauthorized_upload_body_is_not_stored(self):
        data = fake_aac(1000)
        iid, st, _ = self.c.register(data, "recording")
        bad = Client(self.c.port, token="y" * 40)
        st, _ = bad.put(iid, data, 0, len(data))
        self.assertEqual(st, 401)
        self.assertEqual(self.h.item(iid)["received_bytes"], 0)

    # ----- config -----
    def test_config_shape(self):
        st, js, hdr = self.c.req("GET", "/v1/config")
        self.assertEqual(st, 200)
        self.assertEqual(js["protocol"], 1)
        self.assertIn("+08:00", js["server_time"])
        self.assertEqual(js["bots"], [{"id": "agent", "name": "Agent", "default": True, "ready": True}])
        self.assertEqual(js["limits"], {"max_chunk_bytes": 4194304, "video_max_ms": 120000,
                                        "max_item_bytes": 2147483648})
        self.assertEqual(hdr["cache-control"], "no-store")

    # ----- register -----
    def test_register_new_then_duplicate_then_conflict(self):
        data = fake_aac(5000)
        iid, st, js = self.c.register(data, "recording", duration_ms=1000)
        self.assertEqual(st, 201)
        self.assertEqual(js["state"], "receiving")
        self.assertFalse(js["stored"])
        self.assertEqual(js["received_bytes"], 0)
        for k in ("id", "kind", "state", "stored", "received_bytes", "transcript", "error", "updated_at"):
            self.assertIn(k, js)
        iid2, st, js = self.c.register(data, "recording", id=iid)
        self.assertEqual((iid2, st), (iid, 200))
        _, st, js = self.c.register(fake_aac(5000, seed=9), "recording", id=iid)
        self.assertEqual(st, 409)
        self.assertEqual(js["error"]["code"], "id_conflict")

    def test_register_validation(self):
        data = fake_aac(100)
        bad = [
            ({"id": "ABC"}, "invalid_id"),
            ({"id": str(uid()).upper()}, "invalid_id"),
            ({"id": "../../etc/passwd"}, "invalid_id"),
            ({"id": "6ba7b810-9dad-11d1-80b4-00c04fd430c8"}, "invalid_id"),  # v1, not v4
            ({"bot_id": "Agent Bot"}, "invalid_bot"),
            ({"created_at": "yesterday"}, "invalid_time"),
            ({"created_at": "2026-12-16T14:32:05"}, "invalid_time"),  # no offset
            ({"mime": "image/jpeg"}, "invalid_mime"),
            ({"sha256": "abc"}, "invalid_sha256"),
            ({"size_bytes": 0}, "invalid_size"),
            ({"size_bytes": True}, "invalid_size"),
            ({"parent_id": "nope"}, "invalid_parent"),
            ({"offset_ms": -5}, "invalid_offset_ms"),
            ({"part": 3, "parts": 2}, "invalid_part"),
            ({"group_id": "g1"}, "invalid_group"),
        ]
        for over, code in bad:
            _, st, js = self.c.register(data, "recording", **over)
            self.assertEqual(st, 400, over)
            self.assertEqual(js["error"]["code"], code, over)
        for kind in ("../x", "", "Recording", "a" * 40):
            _, st, js = self.c.register(data, kind)
            self.assertEqual((st, js["error"]["code"]), (400, "invalid_kind"), kind)
        _, st, js = self.c.register(data, "recording", size_bytes=2147483649)
        self.assertEqual(st, 413)
        _, st, js = self.c.register(fake_aac(100), "video", mime="video/mp4", duration_ms=125000)
        self.assertEqual((st, js["error"]["code"]), (400, "limit_exceeded"))
        _, st, js = self.c.register(fake_aac(100), "video", mime="video/mp4", duration_ms=120000)
        self.assertEqual(st, 201)  # a 2-minute clip (spec 0.4.0, 4.1)
        # unknown fields are ignored; unknown kinds are stored safely
        _, st, js = self.c.register(data, "recording", future_field={"x": 1})
        self.assertEqual(st, 201)
        _, st, js = self.c.register(data, "hologram", mime="application/x-holo")
        self.assertEqual(st, 201)

    def test_bad_json_and_sizes(self):
        st, js, _ = self.c.req("POST", "/v1/items", raw=b"{not json", headers={"Content-Type": "application/json"})
        self.assertEqual((st, js["error"]["code"]), (400, "invalid_json"))
        st, js, _ = self.c.req("POST", "/v1/items", raw=b"[1,2]")
        self.assertEqual(st, 400)
        st, js, _ = self.c.req("POST", "/v1/items", raw=b"{" + b" " * 70000 + b"}")
        self.assertEqual(st, 413)

    # ----- upload -----
    def test_chunked_upload_complete_and_media_path(self):
        data = fake_aac(300_000)
        iid, _, _ = self.c.register(data, "recording")
        st, js = self.c.put(iid, data[:100_000], 0, len(data))
        self.assertEqual((st, js), (200, {"received_bytes": 100_000}))
        st, js = self.c.put(iid, data[100_000:150_000], 120_000, len(data))  # wrong offset
        self.assertEqual(st, 409)
        self.assertEqual(js["error"]["code"], "offset_mismatch")
        self.assertEqual(js["error"]["received_bytes"], 100_000)
        self.assertEqual(js["received_bytes"], 100_000)
        st, js, _ = self.c.req("POST", f"/v1/items/{iid}/complete")
        self.assertEqual((st, js["error"]["code"], js["error"]["received_bytes"]), (409, "incomplete", 100_000))
        st, js = self.c.put(iid, data[100_000:], 100_000, len(data))
        self.assertEqual(js["received_bytes"], len(data))
        st, js, _ = self.c.req("POST", f"/v1/items/{iid}/complete")
        self.assertEqual(st, 200)
        self.assertTrue(js["stored"])
        self.assertEqual(js["state"], "stored")
        st2, js2, _ = self.c.req("POST", f"/v1/items/{iid}/complete")  # repeat = same result
        self.assertEqual((st2, js2["stored"], js2["state"]), (200, True, "stored"))
        it = self.h.item(iid)
        p = self.h.app.storage.path(it["rel_path"])
        self.assertTrue(p.is_relative_to((self.h.dir / "media").resolve()))
        self.assertRegex(it["rel_path"], r"^\d{4}/\d{2}/\d{2}/recording-[0-9a-f]{32}\.aac$")
        self.assertNotIn(iid, str(p))  # client id never becomes part of a path
        self.assertEqual(sha(p.read_bytes()), sha(data))
        self.assertEqual(oct(p.stat().st_mode & 0o777), "0o600")
        # PUT after stored is a harmless no-op
        st, js = self.c.put(iid, data[:10], 0, len(data))
        self.assertEqual((st, js["stored"]), (200, True))

    def test_resume_after_cut_upload(self):
        data = fake_aac(200_000)
        iid, _, _ = self.c.register(data, "recording")
        self.assertEqual(self.c.put(iid, data[:50_000], 0, len(data))[0], 200)
        # connection drops in the middle of the second chunk: only complete chunks count
        self.c.cut_upload(iid, 50_000, len(data), declared=50_000, send=data[50_000:70_000])
        deadline = time.time() + 5
        while time.time() < deadline and self.h.app.storage.size_on_disk(self.h.item(iid)["rel_path"]) != 50_000:
            time.sleep(0.05)
        self.assertEqual(self.h.item(iid)["received_bytes"], 50_000)
        self.assertEqual(self.h.app.storage.size_on_disk(self.h.item(iid)["rel_path"]), 50_000)
        st, js = self.c.put(iid, data[60_000:], 60_000, len(data))
        self.assertEqual((st, js["received_bytes"]), (409, 50_000))
        off = 50_000
        while off < len(data):
            st, js = self.c.put(iid, data[off:off + 50_000], off, len(data))
            off = js["received_bytes"]
        st, js, _ = self.c.req("POST", f"/v1/items/{iid}/complete")
        self.assertEqual((st, js["stored"]), (200, True))
        self.assertEqual(sha(self.h.app.storage.path(self.h.item(iid)["rel_path"]).read_bytes()), sha(data))

    def test_restart_mid_upload_keeps_received_bytes(self):
        data = fake_aac(120_000)
        iid, _, _ = self.c.register(data, "recording")
        self.c.put(iid, data[:40_000], 0, len(data))
        self.h.restart()
        st, js, _ = self.h.client.req("GET", f"/v1/items/{iid}")
        self.assertEqual((js["state"], js["received_bytes"]), ("receiving", 40_000))
        st, js = self.h.client.put(iid, data[40_000:], 40_000, len(data))
        self.assertEqual(js["received_bytes"], len(data))
        st, js, _ = self.h.client.req("POST", f"/v1/items/{iid}/complete")
        self.assertTrue(js["stored"])

    def test_restart_after_partial_tail_on_disk_is_trimmed(self):
        data = fake_aac(90_000)
        iid, _, _ = self.c.register(data, "recording")
        self.c.put(iid, data[:30_000], 0, len(data))
        rel = self.h.item(iid)["rel_path"]
        with open(self.h.app.storage.part_path(rel), "ab") as f:  # bytes written but never acknowledged
            f.write(b"garbage" * 100)
        self.h.restart()
        self.assertEqual(self.h.app.storage.size_on_disk(rel), 30_000)

    def test_hash_mismatch_clears_and_restarts_from_zero(self):
        data = fake_aac(10_000)
        iid, _, _ = self.c.register(data, "recording")
        tampered = bytearray(data)
        tampered[500] ^= 0xFF
        self.c.put(iid, bytes(tampered), 0, len(data))
        st, js, _ = self.c.req("POST", f"/v1/items/{iid}/complete")
        self.assertEqual((st, js["error"]["code"], js["error"]["received_bytes"]), (422, "hash_mismatch", 0))
        self.assertEqual(self.h.item(iid)["received_bytes"], 0)
        self.assertEqual(self.h.app.storage.size_on_disk(self.h.item(iid)["rel_path"]), 0)
        self.c.upload(iid, data)
        self.assertTrue(self.h.item(iid)["stored"])

    def test_range_and_limits(self):
        data = fake_aac(5000)
        iid, _, _ = self.c.register(data, "recording")
        st, js, _ = self.c.req("PUT", f"/v1/items/{iid}/content", raw=data,
                               headers={"Content-Range": "bytes=0-4999/5000"})
        self.assertEqual((st, js["error"]["code"]), (400, "invalid_range"))
        st, js = self.c.put(iid, data, 0, 6000)  # total != size_bytes
        self.assertEqual(st, 400)
        st, js, _ = self.c.req("PUT", f"/v1/items/{iid}/content", raw=data[:100],
                               headers={"Content-Range": "bytes 0-199/5000"})  # length mismatch
        self.assertEqual(st, 400)
        self.h.app.cfg.max_chunk_bytes = 1000
        st, js = self.c.put(iid, data[:2000], 0, len(data))
        self.assertEqual((st, js["error"]["code"]), (413, "chunk_too_large"))
        st, js = self.c.put(uid(), data, 0, len(data))
        self.assertEqual(st, 404)

    def test_path_traversal_attempts(self):
        for path in ("/v1/items/../../etc/passwd/content", "/v1/items/..%2F..%2Fetc%2Fpasswd/content",
                     "/v1/items/%2e%2e/complete", "/v1/items/a/b/content", "/v1/items/" + "a" * 5000,
                     "/v1/items/00000000-0000-4000-8000-000000000000%00/content"):
            st, js, _ = self.c.req("PUT", path, raw=b"x", headers={"Content-Range": "bytes 0-0/1"})
            self.assertIn(st, (400, 404, 405), path)
        st, js, _ = self.c.req("GET", "/v1/items/..%2F..%2Fr1-bridge.sqlite3")
        self.assertEqual(st, 400)
        media = self.h.dir / "media"
        self.assertEqual([p for p in media.rglob("*") if p.is_file()], [])

    def test_short_writes_are_completed_or_refused(self):
        from unittest import mock
        import r1bridge.storage as storage_mod
        real = storage_mod._os_write
        calls = {"n": 0}

        def short(fd, data):  # the OS writes at most 777 bytes per call
            calls["n"] += 1
            return real(fd, bytes(data[:777]))

        data = fake_aac(100_000)
        iid, _, _ = self.c.register(data, "recording")
        with mock.patch.object(storage_mod, "_os_write", short):
            st, js = self.c.put(iid, data[:60_000], 0, len(data))
        self.assertEqual((st, js["received_bytes"]), (200, 60_000))
        self.assertGreater(calls["n"], 60_000 // 777)
        self.assertEqual(self.h.app.storage.size_on_disk(self.h.item(iid)["rel_path"]), 60_000)

        budget = {"left": 10_000}

        def filling(fd, data):  # disk fills up after 10 000 more bytes: writes get short, then make no progress
            n = min(len(data), budget["left"], 3000)
            budget["left"] -= n
            return real(fd, bytes(data[:n])) if n else 0

        with mock.patch.object(storage_mod, "_os_write", filling):
            st, js = self.c.put(iid, data[60_000:], 60_000, len(data))
        self.assertEqual((st, js["error"]["code"]), (507, "insufficient_storage"))
        # nothing of the failed chunk is acknowledged or left on disk
        self.assertEqual(self.h.item(iid)["received_bytes"], 60_000)
        self.assertEqual(self.h.app.storage.size_on_disk(self.h.item(iid)["rel_path"]), 60_000)
        st, js, _ = self.c.req("GET", f"/v1/items/{iid}")
        self.assertEqual(js["received_bytes"], 60_000)

        def eio(fd, data):
            raise OSError(5, "I/O error")

        with mock.patch.object(storage_mod, "_os_write", eio):
            st, js = self.c.put(iid, data[60_000:], 60_000, len(data))
        self.assertEqual((st, js["error"]["code"]), (503, "storage_error"))
        self.assertEqual(self.h.item(iid)["received_bytes"], 60_000)
        st, js = self.c.put(iid, data[60_000:], 60_000, len(data))
        self.assertEqual((st, js["received_bytes"]), (200, len(data)))
        st, js, _ = self.c.req("POST", f"/v1/items/{iid}/complete")
        self.assertEqual((st, js["stored"]), (200, True))
        self.assertEqual(sha(self.h.app.storage.path(self.h.item(iid)["rel_path"]).read_bytes()), sha(data))

    def test_disk_space_refusal(self):
        self.h.app.cfg.min_free_bytes = 1 << 60
        _, st, js = self.c.register(fake_aac(100), "recording")
        self.assertEqual((st, js["error"]["code"]), (507, "insufficient_storage"))

    # ----- messages -----
    def test_messages_idempotent_and_validated(self):
        mid = uid()
        body = {"id": mid, "bot_id": "agent", "created_at": "2026-12-16T14:32:05.120+08:00",
                "text": "What did the meeting just settle?", "item_id": None}
        for _ in range(2):
            st, js, _ = self.c.req("POST", "/v1/messages", body)
            self.assertEqual((st, js), (202, {"id": mid, "accepted": True}))
        self.assertEqual(self.h.app.db.one("SELECT COUNT(*) AS n FROM messages")["n"], 1)
        st, js, _ = self.c.req("POST", "/v1/messages", {"id": uid(), "text": None, "item_id": None})
        self.assertEqual(st, 400)
        st, js, _ = self.c.req("POST", "/v1/messages", {"id": uid(), "text": "x" * 9000})
        self.assertEqual(st, 413)

    # ----- events -----
    def test_events_long_poll_and_cursor_survives_restart(self):
        js = self.c.events(0)
        base = js["cursor"]
        got = {}

        def poll():
            got["r"] = self.c.events(base, wait=10)

        t = threading.Thread(target=poll)
        t0 = time.time()
        t.start()
        time.sleep(0.3)
        iid, _, _ = self.c.register(fake_aac(100), "recording")
        t.join(5)
        self.assertLess(time.time() - t0, 5)
        evs = got["r"]["events"]
        self.assertEqual(evs[0]["type"], "item")
        self.assertEqual(evs[0]["item"]["id"], iid)
        cursor = got["r"]["cursor"]
        self.assertEqual(cursor, evs[-1]["seq"])
        # empty poll times out with the same cursor
        t0 = time.time()
        js = self.c.events(cursor, wait=0.5)
        self.assertEqual((js["events"], js["cursor"]), ([], cursor))
        self.assertGreaterEqual(time.time() - t0, 0.45)
        self.h.restart()
        iid2, _, _ = self.h.client.register(fake_aac(100, seed=3), "recording")
        js = self.h.client.events(cursor)
        self.assertEqual([e["item"]["id"] for e in js["events"]], [iid2])
        self.assertGreater(js["events"][0]["seq"], cursor)
        # after=0 replays from the oldest kept event; bad params are rejected
        self.assertEqual(self.h.client.events(0)["events"][0]["item"]["id"], iid)
        st, js, _ = self.h.client.req("GET", "/v1/events?after=-1")
        self.assertEqual(st, 400)
        st, js, _ = self.h.client.req("GET", "/v1/events?after=0&wait=abc")
        self.assertEqual(st, 400)
        # a cursor from the future (wiped DB) starts over instead of hanging forever
        js = self.h.client.events(10 ** 9)
        self.assertTrue(js["events"])

    def test_method_not_allowed_and_unknown(self):
        st, js, hdr = self.c.req("DELETE", "/v1/config")
        self.assertEqual(st, 405)
        st, js, _ = self.c.req("GET", "/v2/whatever")
        self.assertEqual(st, 404)


class TokenTest(unittest.TestCase):
    def test_refuses_to_start_without_good_tokens(self):
        from r1bridge.config import ConfigError, load_config, validate_token
        self.assertIsNotNone(validate_token(""))
        self.assertIsNotNone(validate_token("short"))
        self.assertIsNotNone(validate_token("a" * 40))
        self.assertIsNotNone(validate_token("change-me-change-me-change-me-12345"))
        self.assertIsNotNone(validate_token("has space " * 5))
        self.assertIsNone(validate_token("q8Zr3Lk2Vn9Xp4Tb7Wm1Yc6Hd5Fg0Js2"))
        bots = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "bots.example.json")
        good, other = "q8Zr3Lk2Vn9Xp4Tb7Wm1Yc6Hd5Fg0Js2", "Mw4Kc8Tq2Zx6Bn1Rv9Hy3Lp7Dj5Fs0Ga"
        for env in ({"R1_DEVICE_TOKEN": "tooshort"},
                    {"R1_DEVICE_TOKEN": good, "R1_MCP_TOKEN": good},          # same token for both doors
                    {"R1_DEVICE_TOKEN": good, "R1_MCP_TOKEN": "short-mcp"},
                    {"R1_DEVICE_TOKEN": good, "R1_MCP_TOKEN": other, "R1_MCP_PORT": "4310"}):
            with self.assertRaises(ConfigError, msg=str(list(env))):
                load_config(dict(env, BOTS_FILE=bots))
        cfg = load_config({"R1_DEVICE_TOKEN": good, "BOTS_FILE": bots})
        self.assertEqual((cfg.mode, cfg.mcp_token, cfg.mcp_port), ("mock", "", 4311))
        cfg = load_config({"R1_DEVICE_TOKEN": good, "R1_MCP_TOKEN": other, "BOTS_FILE": bots})
        self.assertEqual(cfg.mcp_token, other)


if __name__ == "__main__":
    unittest.main()
