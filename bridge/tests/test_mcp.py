"""MCP endpoint (protocol 6.2): handshake, tools, token separation and the internet-facing limits."""
from __future__ import annotations

import base64
import io
import json
import logging
import socket
import threading
import time
import unittest

from fakes import JPEG, MCP_TOKEN, TOKEN, Client, Harness, MCPClient, fake_aac, uid
from r1bridge import egress

try:
    from PIL import Image
except ImportError:  # host without Pillow: the image tests run in the container
    Image = None

INIT = {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "test-client", "version": "1"}}


def raw(port: int, data: bytes, timeout: float = 5.0) -> bytes:
    s = socket.create_connection(("127.0.0.1", port), timeout=timeout)
    try:
        s.sendall(data)
        out = b""
        while True:
            try:
                chunk = s.recv(65536)
            except (socket.timeout, ConnectionResetError):
                break
            if not chunk:
                break
            out += chunk
        return out
    finally:
        s.close()


def head(method="POST", path="/mcp", token=MCP_TOKEN, extra="", length=None) -> bytes:
    h = f"{method} {path} HTTP/1.1\r\nHost: x\r\nContent-Type: application/json\r\n"
    if token:
        h += f"Authorization: Bearer {token}\r\n"
    if length is not None:
        h += f"Content-Length: {length}\r\n"
    return (h + extra + "\r\n").encode()


class MCPBase(unittest.TestCase):
    over: dict = {}

    def setUp(self):
        self.h = Harness(mode="live", **self.over)
        self.m = self.h.mcp
        self.port = self.h.app.mcp.server_address[1]

    def tearDown(self):
        self.h.close()

    def delivered_photo(self, data: bytes = JPEG) -> str:
        pid = self.h.client.send_item(data, "photo")
        self.h.drive(lambda: len(self.h.hook.received) >= 1, what="photo delivered")
        return pid


class HandshakeTest(MCPBase):
    def test_handshake_the_way_a_client_does_it(self):
        first = MCPClient(self.port, version=None)  # initialize is sent before a version is agreed
        st, js, hdr = first.rpc("initialize", INIT)
        self.assertEqual(st, 200)
        res = js["result"]
        self.assertEqual(res["protocolVersion"], "2025-06-18")
        self.assertEqual(res["capabilities"], {"tools": {"listChanged": False}})
        self.assertEqual(res["serverInfo"]["name"], "r1-bridge")
        self.assertTrue(hdr["content-type"].startswith("application/json"))
        self.assertNotIn("server", hdr)
        self.assertNotIn("mcp-session-id", hdr)
        st, js, hdr = self.m.post({"jsonrpc": "2.0", "method": "notifications/initialized"})
        self.assertEqual((st, js), (202, None))
        st, js, _ = self.m.rpc("tools/list")
        tools = {t["name"]: t for t in js["result"]["tools"]}
        self.assertEqual(set(tools), {"get_r1_event", "get_r1_photo", "reply_to_r1"})
        self.assertTrue(tools["get_r1_event"]["annotations"]["readOnlyHint"])
        self.assertTrue(tools["get_r1_photo"]["annotations"]["readOnlyHint"])
        self.assertFalse(tools["reply_to_r1"]["annotations"]["readOnlyHint"])
        for t in tools.values():
            self.assertIn("event_id", t["inputSchema"]["required"])
            self.assertIn("event_id", t["inputSchema"]["properties"]["event_id"]["description"])
        self.assertEqual(tools["reply_to_r1"]["inputSchema"]["properties"]["text"]["maxLength"], 4000)
        st, js, _ = self.m.rpc("ping")
        self.assertEqual((st, js["result"]), (200, {}))
        # every supported version works; a newer client is offered our newest
        for v in ("2025-03-26", "2025-11-25"):
            self.assertEqual(MCPClient(self.port, version=v).rpc("tools/list")[0], 200)
        st, js, _ = first.rpc("initialize", dict(INIT, protocolVersion="2026-07-28"))
        self.assertEqual(js["result"]["protocolVersion"], "2025-11-25")

    def test_unsupported_version_header_lets_new_clients_fall_back(self):
        st, js, _ = MCPClient(self.port, version="2026-07-28").rpc("server/discover", {})
        self.assertEqual(st, 400)
        self.assertEqual(js["error"]["code"], -32022)
        self.assertEqual(js["error"]["data"], {"supported": ["2025-11-25", "2025-06-18", "2025-03-26"],
                                               "requested": "2026-07-28"})
        self.assertEqual(js["id"], 1)

    def test_jsonrpc_errors_and_batches(self):
        st, js, _ = self.m.post(None, raw=b"{not json")
        self.assertEqual((st, js["error"]["code"]), (400, -32700))
        st, js, _ = self.m.rpc("resources/list")
        self.assertEqual(js["error"]["code"], -32601)
        st, js, _ = self.m.rpc("tools/call", {"name": "delete_everything", "arguments": {}})
        self.assertEqual(js["error"]["code"], -32602)
        st, js, _ = self.m.post([{"jsonrpc": "2.0", "id": 7, "method": "ping"},
                                 {"jsonrpc": "2.0", "method": "notifications/cancelled", "params": {}}])
        self.assertEqual((st, js), (200, [{"jsonrpc": "2.0", "id": 7, "result": {}}]))
        res = self.m.call("reply_to_r1", text="hi")
        self.assertTrue(res["isError"])
        self.assertIn("event_id is required", res["content"][0]["text"])


class TokenTest(MCPBase):
    def test_tokens_are_not_interchangeable(self):
        api_port = self.h.client.port
        replies = []
        for tok in (None, TOKEN, "x" * 40, MCP_TOKEN[:-1]):
            st, body, hdr = MCPClient(self.port, token=tok).rpc("tools/list")
            replies.append((st, body, sorted(k for k in hdr if k != "date")))
        self.assertEqual({r[0] for r in replies}, {401})
        self.assertEqual(len({json.dumps(r) for r in replies}), 1)  # missing and wrong look the same
        self.assertIsNone(replies[0][1])  # no reason, no version
        self.assertEqual(Client(api_port, token=MCP_TOKEN).req("GET", "/v1/config")[0], 401)
        # 4310 has no /mcp, 4311 has nothing else
        self.assertEqual(MCPClient(api_port, token=TOKEN).rpc("tools/list")[0], 404)
        for path in ("/healthz", "/v1/config", "/", "/mcp/x"):
            self.assertEqual(MCPClient(self.port).post(None, path=path, method="GET")[0], 404, path)
        _, _, hdr = self.h.client.req("GET", "/healthz")
        self.assertNotIn("server", hdr)

    def test_token_checked_before_the_body_is_read(self):
        t0 = time.time()
        out = raw(self.port, head(token="w" * 40, length=60000))  # body never sent
        self.assertTrue(out.startswith(b"HTTP/1.1 401 "), out[:40])
        self.assertLess(time.time() - t0, 2)
        self.assertNotIn(b"r1-bridge", out)
        self.assertNotIn(b"Python", out)

    def test_equal_tokens_refuse_to_start_and_empty_token_opens_nothing(self):
        from r1bridge.config import check_tokens
        cfg = self.h.config()
        cfg.mcp_token = TOKEN
        self.assertIn("differ", check_tokens(cfg))
        cfg.mcp_token = "short"
        self.assertIn("too short", check_tokens(cfg))
        cfg.mcp_token = ""
        self.assertIsNone(check_tokens(cfg))
        self.h.restart(cfg)
        self.assertIsNone(self.h.app.mcp)
        with self.assertRaises(OSError):
            socket.create_connection(("127.0.0.1", self.port), timeout=1).close()


class HTTPLimitsTest(MCPBase):
    def test_methods_origin_sizes_and_framing(self):
        st, _, hdr = self.m.post(None, method="GET")
        self.assertEqual((st, hdr.get("allow")), (405, "POST"))
        self.assertEqual(self.m.post(None, method="DELETE")[0], 405)
        self.assertEqual(self.m.rpc("ping", headers={"Origin": "https://evil.example"})[0], 403)
        self.assertEqual(self.m.rpc("ping", headers={"Content-Type": "text/plain"})[0], 415)
        out = raw(self.port, head(length=64 * 1024 + 1))
        self.assertTrue(out.startswith(b"HTTP/1.1 413 "), out[:40])
        out = raw(self.port, head(extra="Transfer-Encoding: chunked\r\n") + b"4\r\n{}{}\r\n0\r\n\r\n")
        self.assertTrue(out.startswith(b"HTTP/1.1 411 "), out[:40])
        out = raw(self.port, head())
        self.assertTrue(out.startswith(b"HTTP/1.1 411 "), out[:40])
        out = raw(self.port, head(extra="X-Pad: " + "a" * 9000 + "\r\n"))
        self.assertTrue(out.startswith(b"HTTP/1.1 431 "), out[:40])
        out = raw(self.port, head(extra="".join(f"X-{i}: 1\r\n" for i in range(50))))
        self.assertTrue(out.startswith(b"HTTP/1.1 431 "), out[:40])
        out = raw(self.port, head(extra="Authorization: Bearer x\r\n", length=2) + b"{}")
        self.assertTrue(out.startswith(b"HTTP/1.1 4"), out[:40])  # duplicate auth header is not accepted
        body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "ping"}).encode()
        out = raw(self.port, head(length=len(body)) + body)
        self.assertTrue(out.startswith(b"HTTP/1.1 200 "), out[:40])

    def test_body_read_has_a_deadline(self):
        self.h.app.mcp.body_timeout = 0.5
        t0 = time.time()
        out = raw(self.port, head(length=100) + b"{", timeout=5)
        self.assertEqual(out, b"")  # dropped without an answer
        self.assertLess(time.time() - t0, 3)


class FloodTest(MCPBase):
    over = {"mcp_max_connections": 8}

    def test_the_refusal_line_counts_refusals_since_the_last_line(self):
        srv, bad = self.h.app.mcp, MCPClient(self.port, token="b" * 40)

        def counts(cm):
            return [int(r.getMessage().split(": ")[2].split(" ")[0]) for r in cm.records
                    if "refused requests (address or token)" in r.getMessage()]

        with self.assertLogs("r1-bridge.mcp", "WARNING") as cm:
            self.assertEqual(bad.rpc("ping")[0], 401)
            self.assertEqual(counts(cm), [1])
            for _ in range(6):
                self.assertEqual(bad.rpc("ping")[0], 401)
            self.assertEqual(counts(cm), [1])  # at most one line a minute
            with srv.guard:
                srv.fail_logged -= 61          # a minute later
            self.assertEqual(bad.rpc("ping")[0], 401)
            self.assertEqual(counts(cm), [1, 7])
            self.assertEqual(bad.rpc("ping")[0], 401)
            with srv.guard:
                srv.fail_logged -= 61
            self.assertEqual(bad.rpc("ping")[0], 401)
            self.assertEqual(counts(cm), [1, 7, 2])
        self.assertEqual(srv.fail_count, 10)   # the slowdown still counts every refusal of the minute
        self.assertEqual(self.m.rpc("ping")[0], 200)

    def test_slow_and_wrong_token_clients_cannot_block_the_bot(self):
        srv = self.h.app.mcp
        srv.head_timeout = 1.5
        idle = []
        for _ in range(30):  # slowloris: connect, send half a request line, never finish
            s = socket.create_connection(("127.0.0.1", self.port), timeout=10)
            s.sendall(b"POST /mcp HT")
            idle.append(s)
        stop = threading.Event()
        bad = MCPClient(self.port, token="b" * 40)

        def spam():
            while not stop.is_set():
                try:
                    bad.rpc("ping")
                except OSError:
                    pass

        spammers = [threading.Thread(target=spam, daemon=True) for _ in range(6)]
        for t in spammers:
            t.start()
        try:
            time.sleep(0.5)
            slowest = 0.0
            for _ in range(8):
                t0 = time.time()
                st, js, _ = self.m.rpc("ping")
                slowest = max(slowest, time.time() - t0)
                self.assertEqual((st, js["result"]), (200, {}))
            self.assertLess(slowest, 1.0)
            # wrong tokens are now answered slowly (rate limit), the right one is not
            t0 = time.time()
            self.assertEqual(bad.rpc("ping")[0], 401)
            self.assertGreaterEqual(time.time() - t0, 0.9)
        finally:
            stop.set()
            for t in spammers:
                t.join(5)
        # every slow connection is gone (evicted or timed out)
        time.sleep(srv.head_timeout + 0.5)
        for s in idle:
            s.settimeout(2)
            try:
                self.assertEqual(s.recv(10), b"")
            except OSError:
                pass
            s.close()
        self.assertEqual((len(srv.unauth), srv.n_auth), (0, 0))


class ToolTest(MCPBase):
    def test_unknown_undelivered_and_expired_events_are_not_found(self):
        cfg = self.h.config()
        cfg.bots[0].webhook_url = ""  # not ready: items stay undelivered
        self.h.restart(cfg)
        m = self.h.mcp
        pending = self.h.client.send_item(JPEG, "photo")
        for _ in range(10):
            self.h.step()
        self.assertEqual(self.h.app.db.one("SELECT status FROM deliveries WHERE id=?", (pending,))["status"], "pending")
        msgs = set()
        for eid in (uid(), "not-a-uuid", pending, None, 12):
            for tool, args in (("get_r1_event", {}), ("get_r1_photo", {"n": 1}), ("reply_to_r1", {"text": "x"})):
                res = m.call(tool, event_id=eid, **args)
                self.assertTrue(res["isError"], (tool, eid))
                msgs.add(res["content"][0]["text"])
        self.assertEqual(len(msgs), 1)
        self.assertIn("not found", msgs.pop())
        self.h.restart()
        self.h.drive(lambda: len(self.h.hook.received) >= 1, what="delivered")
        self.assertFalse(self.h.mcp.call("get_r1_event", event_id=pending)["isError"])
        self.h.app.db.exec("UPDATE deliveries SET delivered=delivered-31*86400 WHERE id=?", (pending,))
        self.assertIn("not found", self.h.mcp.call("reply_to_r1", event_id=pending, text="x")["content"][0]["text"])

    def test_reply_rules_duplicate_and_limit(self):
        pid = self.delivered_photo()
        ev = self.m.call_json("get_r1_event", event_id=pid)
        self.assertEqual((ev["event_id"], ev["type"], ev["photos"][0]["n"]), (pid, "photo", 1))
        self.assertNotIn("next_text_offset", ev)
        self.assertEqual(ev["replies"], [])
        for bad, why in (("", "1 to 4000"), ("   ", "1 to 4000"), ("x" * 4001, "4001"), (5, "string")):
            res = self.m.call("reply_to_r1", event_id=pid, text=bad)
            self.assertTrue(res["isError"])
            self.assertIn(why, res["content"][0]["text"])
        r1 = self.m.call_json("reply_to_r1", event_id=pid, text="reply 1")
        again = self.m.call_json("reply_to_r1", event_id=pid, text="reply 1")
        self.assertEqual((r1["duplicate"], again["duplicate"], again["replies_used"]), (False, True, 1))
        for i in range(2, 6):
            self.assertEqual(self.m.call_json("reply_to_r1", event_id=pid, text=f"reply {i}")["replies_left"], 5 - i)
        res = self.m.call("reply_to_r1", event_id=pid, text="reply 6")
        self.assertTrue(res["isError"])
        self.assertIn("5 replies", res["content"][0]["text"])
        self.assertTrue(self.m.call_json("reply_to_r1", event_id=pid, text="reply 1")["duplicate"])
        bot = [e["message"] for e in self.h.client.events()["events"] if e["type"] == "message"]
        self.assertEqual([b["text"] for b in bot], ["reply 1", "reply 2", "reply 3", "reply 4", "reply 5"])
        self.assertEqual({b["reply_to"] for b in bot}, {pid})

    def test_bridge_test_reply_is_not_shown_on_the_r1(self):
        from r1bridge.doctor import selftest
        self.h.hook.on_receive = lambda p: self.m.call_json("reply_to_r1", event_id=p["event_id"], text="ok")
        out = io.StringIO()
        self.assertEqual(selftest(cfg=self.h.config(), out=out, wait_s=10), 0, out.getvalue())
        text = out.getvalue()
        self.assertIn("outbound (webhook) HTTP 200", text)
        self.assertIn("return path (MCP reply_to_r1) received", text)
        p = self.h.hook.received[0]
        self.assertEqual((p["type"], p["photos"], p["is_owner"]), ("bridge_test", [], True))
        self.assertEqual([e for e in self.h.client.events()["events"] if e["type"] == "message"], [])

    def test_photo_without_pillow_is_refused_never_sent_as_original(self):
        pid = self.delivered_photo()
        saved = egress.Image
        egress.Image = None
        try:
            res = self.m.call("get_r1_photo", event_id=pid, n=1)
        finally:
            egress.Image = saved
        self.assertTrue(res["isError"])
        self.assertEqual([c["type"] for c in res["content"]], ["text"])

    def test_photo_numbers_and_audio_never_served(self):
        rec = self.h.client.send_item(fake_aac(9000), "recording")
        self.h.drive(lambda: len(self.h.hook.received) >= 1, what="recording delivered")
        res = self.m.call("get_r1_photo", event_id=rec, n=1)
        self.assertTrue(res["isError"])
        self.assertIn("no photos", res["content"][0]["text"])
        # even a tampered spec cannot make the audio go out
        db = self.h.app.db
        spec = json.loads(db.one("SELECT spec FROM deliveries WHERE id=?", (rec,))["spec"])
        spec["photos"] = [{"n": 1, "item_id": rec, "title": "x", "offset_ms": None}]
        db.exec("UPDATE deliveries SET spec=? WHERE id=?", (json.dumps(spec), rec))
        res = self.m.call("get_r1_photo", event_id=rec, n=1)
        self.assertTrue(res["isError"])
        self.assertNotIn("image", [c["type"] for c in res["content"]])


IP_LIST = {"version": 1, "modified": "2026-12-16T00:00:00Z",
             "cloudAgents": {"us-east": ["203.0.113.0/24", "198.51.100.7/32"], "eu": ["2001:db8::/48"]},
             "gitEgressProxy": ["192.0.2.0/24"]}


class FakeList:
    """Stands in for the published address list; the real URL is never contacted in tests."""

    def __init__(self, body=None):
        self.body = json.dumps(IP_LIST if body is None else body).encode()
        self.calls = 0
        self.fail = False

    def __call__(self) -> bytes:
        self.calls += 1
        if self.fail:
            raise egress.HTTPFailure("URLError")
        return self.body


class IPGateTest(unittest.TestCase):
    def setUp(self):
        self.list = FakeList()
        self.h = Harness(mode="live", ip_fetch=self.list, mcp_ip_check=True)
        self.wait_list()

    def tearDown(self):
        self.h.close()

    def wait_list(self, n=4):
        end = time.time() + 5
        while time.time() < end and len(self.h.app.ipallow.nets) != n:
            time.sleep(0.02)
        self.assertEqual(len(self.h.app.ipallow.nets), n)

    def ping(self, xff=None, token=MCP_TOKEN):
        return MCPClient(self.h.app.mcp.server_address[1], token=token).rpc(
            "ping", headers={"X-Forwarded-For": xff} if xff is not None else None)

    def test_only_listed_addresses_with_the_right_token(self):
        for xff in ("203.0.113.5", "198.51.100.7", "2001:db8::1", "::ffff:203.0.113.9", " 203.0.113.5 ",
                    "192.0.2.1"):  # from the gitEgressProxy group
            self.assertEqual(self.ping(xff)[0], 200, xff)
        refused = []
        for xff, tok in (("198.51.100.8", MCP_TOKEN), (None, MCP_TOKEN), ("", MCP_TOKEN), ("nonsense", MCP_TOKEN),
                         ("203.0.113.5, 203.0.113.6", MCP_TOKEN), ("203.0.113.5:443", MCP_TOKEN),
                         ("203.0.113.5", "w" * 40), ("203.0.113.5", None)):
            st, body, hdr = self.ping(xff, tok)
            refused.append((st, body, sorted(k for k in hdr if k != "date")))
        self.assertEqual({r[0] for r in refused}, {401})
        self.assertEqual(len({json.dumps(r) for r in refused}), 1)  # address and token failures look the same
        port = self.h.app.mcp.server_address[1]
        two = head(extra="X-Forwarded-For: 203.0.113.5\r\nX-Forwarded-For: 203.0.113.5\r\n", length=2) + b"{}"
        self.assertTrue(raw(port, two).startswith(b"HTTP/1.1 401 "))
        self.assertEqual(self.list.calls, 1)

    def test_right_token_from_unlisted_address_is_logged_and_refreshes_early(self):
        allow = self.h.app.ipallow
        allow.last_try -= 601  # the last fetch was more than 10 minutes ago
        with self.assertLogs("r1-bridge.ipallow", "WARNING") as cm:
            self.assertEqual(self.ping("198.51.100.99")[0], 401)
            self.assertEqual(self.ping("198.51.100.98")[0], 401)
        self.assertEqual(len(cm.output), 1)  # rate limited
        self.assertIn("198.51.100.99", cm.output[0])
        end = time.time() + 5
        while time.time() < end and self.list.calls < 2:
            time.sleep(0.02)
        self.assertEqual(self.list.calls, 2)
        self.ping("198.51.100.97")
        time.sleep(0.3)
        self.assertEqual(self.list.calls, 2)  # at most one early refresh every 10 minutes
        # a wrong token from an unlisted address is not worth a warning
        allow.last_warn -= 61
        seen = []
        handler = logging.Handler()
        handler.emit = lambda rec: seen.append(rec.getMessage())
        logging.getLogger("r1-bridge").addHandler(handler)
        try:
            self.ping("198.51.100.96", token="w" * 40)
        finally:
            logging.getLogger("r1-bridge").removeHandler(handler)
        self.assertFalse([m for m in seen if "198.51.100.96" in m])

    def test_bad_lists_are_refused_and_the_saved_copy_is_used(self):
        from r1bridge.ipallow import BadList, parse_list
        for bad in (b"{", b"[]", b'{"version":2,"cloudAgents":{"a":["1.2.3.0/24"]}}',
                    b'{"version":1,"cloudAgents":{}}', b'{"version":1,"cloudAgents":{"a":[]}}',
                    b'{"version":1,"cloudAgents":{"a":"1.2.3.0/24"}}', b'{"version":1,"cloudAgents":{"a":[5]}}',
                    b'{"version":1,"cloudAgents":{"a":["1.2.3.4/24"]}}',  # host bits set
                    b'{"version":1,"cloudAgents":{"a":["1.2.3.0/24","10.0.0.0/8"]}}',
                    b'{"version":1,"cloudAgents":{"a":["0.0.0.0/0"]}}', b'{"version":1,"cloudAgents":{"a":["::/0"]}}'):
            with self.assertRaises(BadList, msg=bad):
                parse_list(bad)
        self.assertEqual(len(parse_list(b'{"version":1,"cloudAgents":{"a":["10.1.0.0/16"]}}')), 1)
        for bad in (b'[1]', b'"1.2.3.0/24"', b'["0.0.0.0/0"]'):
            with self.assertRaises(BadList):
                parse_list(b'{"version":1,"cloudAgents":{"a":["10.1.0.0/16"]},"gitEgressProxy":' + bad + b"}")
        allow = self.h.app.ipallow
        self.list.body = b'{"version":1,"cloudAgents":{"a":["0.0.0.0/1"]}}'
        self.assertFalse(allow.refresh())
        self.assertEqual(len(allow.nets), 4)  # the last good list stays
        self.assertEqual(self.ping("203.0.113.5")[0], 200)
        self.assertEqual(self.ping("1.2.3.4")[0], 401)
        # restart without network: the saved copy is used
        self.list.fail = True
        self.h.restart()
        self.wait_list()
        self.assertEqual(self.ping("203.0.113.5")[0], 200)

    def test_no_list_at_all_refuses_everyone(self):
        from r1bridge.doctor import doctor
        self.h.app.stop()
        (self.h.dir / "allowlist-ips.json").unlink()
        self.list.fail = True
        with self.assertLogs("r1-bridge.ipallow", "WARNING") as cm:
            self.h.boot()
            end = time.time() + 5
            while time.time() < end and not any("EVERY" in l for l in cm.output):
                time.sleep(0.02)
        self.assertTrue(any("refuses EVERY caller" in l for l in cm.output), cm.output)
        for xff in ("203.0.113.5", "1.2.3.4", None):
            self.assertEqual(self.ping(xff)[0], 401)
        out = io.StringIO()
        self.assertEqual(doctor(cfg=self.h.config(), out=out), 1)
        self.assertIn("there is no address allowlist", out.getvalue())
        self.list.fail = False
        self.assertTrue(self.h.app.ipallow.refresh())
        self.assertEqual(self.ping("203.0.113.5")[0], 200)
        out = io.StringIO()
        doctor(cfg=self.h.config(), out=out)
        self.assertIn("address allowlist (R1_MCP_IP_CHECK=on): 4 ranges", out.getvalue())

    def test_switch_and_fixed_source(self):
        from r1bridge.config import ConfigError, load_config
        import os
        bots = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "bots.example.json")
        env = {"R1_DEVICE_TOKEN": TOKEN, "R1_MCP_TOKEN": MCP_TOKEN, "BOTS_FILE": bots}
        self.assertFalse(load_config(env).mcp_ip_check)  # optional: off unless asked for
        self.assertTrue(load_config(dict(env, R1_MCP_IP_CHECK="on")).mcp_ip_check)
        self.assertFalse(load_config(dict(env, R1_MCP_IP_CHECK="off")).mcp_ip_check)
        with self.assertRaises(ConfigError):
            load_config(dict(env, R1_MCP_IP_CHECK="maybe"))
        self.assertEqual(egress.CURSOR_IPS_URL, "https://cursor.com/docs/ips.json")
        self.assertIsNone(egress.check_webhook_url(egress.CURSOR_IPS_URL))


@unittest.skipIf(Image is None, "Pillow not installed here; runs in the container")
class PhotoTest(MCPBase):
    def make_jpeg(self, w: int, h: int) -> bytes:
        im = Image.new("RGB", (w, h), (200, 30, 30))
        im.paste((30, 30, 200), (0, 0, w // 4, h // 4))  # a marker in the top-left corner
        exif = Image.Exif()
        exif[0x0112] = 6            # orientation: rotate 90 CW to display
        exif[0x010F] = "PhoneMaker"
        exif[0x0110] = "SecretModel"
        buf = io.BytesIO()
        im.save(buf, "JPEG", exif=exif, comment=b"secret comment", quality=90)
        return buf.getvalue()

    def test_photo_is_rotated_downscaled_and_stripped(self):
        orig = self.make_jpeg(3200, 2000)
        with Image.open(io.BytesIO(orig)) as o:
            self.assertEqual(o.getexif().get(0x0112), 6)
        pid = self.delivered_photo(orig)
        res = self.m.call("get_r1_photo", event_id=pid, n=1)
        self.assertFalse(res["isError"], res)
        img = [c for c in res["content"] if c["type"] == "image"][0]
        self.assertEqual(img["mimeType"], "image/jpeg")
        data = base64.b64decode(img["data"])
        self.assertNotEqual(data, orig)
        with Image.open(io.BytesIO(data)) as im:
            self.assertEqual(im.format, "JPEG")
            self.assertEqual(im.size, (1000, 1600))  # orientation applied, long edge 1600
            self.assertEqual(dict(im.getexif()), {})
            self.assertNotIn("comment", im.info)
            self.assertNotIn("icc_profile", im.info)
            r, g, b = im.convert("RGB").getpixel((im.width - 5, 5))
            self.assertGreater(b, r)  # top-left marker is now top-right: rotated, not just relabelled
        # no APP1 (EXIF/XMP), APP2 (ICC) or COM segment
        i = 2
        while i < len(data) and data[i] == 0xFF and data[i + 1] != 0xDA:
            self.assertNotIn(data[i + 1], (0xE1, 0xE2, 0xFE))
            i += 2 + int.from_bytes(data[i + 2:i + 4], "big")
        self.assertNotIn(b"PhoneMaker", data)
        self.assertNotIn(b"SecretModel", data)
        self.assertNotIn(b"secret comment", data)
        res = self.m.call("get_r1_photo", event_id=pid, n=2)
        self.assertTrue(res["isError"])
        self.assertIn("n = 1", res["content"][0]["text"])
        # nothing was cached outside the data dir: the stored original is unchanged
        st = self.h.app.storage
        self.assertEqual(st.path(self.h.item(pid)["rel_path"]).read_bytes(), orig)

    def test_small_photo_is_not_enlarged(self):
        pid = self.delivered_photo(JPEG)
        res = self.m.call("get_r1_photo", event_id=pid, n=1)
        self.assertFalse(res["isError"], res)
        data = base64.b64decode([c for c in res["content"] if c["type"] == "image"][0]["data"])
        with Image.open(io.BytesIO(data)) as im:
            self.assertEqual(im.size, (16, 16))


if __name__ == "__main__":
    unittest.main()
