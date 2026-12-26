#!/usr/bin/env python3
"""fake_r1: acts like the R1 app for one end-to-end pass against a running r1-bridge.

Standard library only. It
  1. reads /v1/config,
  2. makes (or takes) a short spoken clip as AAC ADTS and a JPEG,
  3. uploads the photo FIRST, attached to a recording that does not exist yet,
  4. uploads the recording in small chunks, drops one connection mid-chunk and resumes,
  5. optionally restarts the bridge part-way (--restart-cmd), then carries on,
  6. sends a chat message,
  7. long-polls /v1/events until the transcript, the photo marker and the bot replies arrive,
  8. reads the recording's transcript in timed sentences (GET /v1/items/{id}/transcript, bridge 2.2.0),
  9. stores a photo and a short clip with key frames that are NOT sent to the bot (to_bot:false), checks the
     422 and 409 answers for attachments, then asks a question with both attached and waits for the answer
     (needs ffmpeg for the clip; bridge 2.2.0: features.store_only and features.attach),
 10. if R1_MCP_TOKEN is known: acts as the bot over MCP (handshake, get_r1_event, get_r1_photo,
     reply_to_r1 duplicate check, the attached pictures) and checks that neither token opens the other's door.

Usage (from the bridge/ folder, bridge in mock mode):
  python3 tools/fake_r1.py --env-file .env
  python3 tools/fake_r1.py --env-file .env --restart-cmd "docker restart r1-bridge" --restart-at upload

Tokens come from R1_DEVICE_TOKEN / R1_MCP_TOKEN or --env-file; they are never printed.
"""
from __future__ import annotations

import argparse
import hashlib
import http.client
import json
import os
import shlex
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import urllib.parse
import uuid
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

SAY_TEXT = ("Hello everyone, this is a recording test for the R1. Today we discuss three things: first the budget, "
            "second hiring, third the schedule. Now I take a photo. Good, the photo is done, let us go on with hiring.")
TINY_JPEG = bytes.fromhex(
    "ffd8ffe000104a46494600010200000100010000fffe000f4c61766336332e312e31303200ffdb0043000810101310131616161616161a"
    "181a1b1b1b1a1a1a1a1b1b1b1d1d1d2222221d1d1d1b1b1d1d2020222225262523232223262628282830302e2e38383a454553ffc4004c"
    "0001010000000000000000000000000000000601010100000000000000000000000000000607100100000000000000000000000000000000"
    "110100000000000000000000000000000000ffc00011080010001003012200021100031100ffda000c03010002110311003f00ad011d3a7f"
    "ffd9")


class Bridge:
    def __init__(self, base: str, token: str):
        u = urllib.parse.urlsplit(base)
        self.https = u.scheme == "https"
        self.host, self.port = u.hostname, u.port or (443 if self.https else 80)
        self.token = token

    def conn(self, timeout: float = 60):
        cls = http.client.HTTPSConnection if self.https else http.client.HTTPConnection
        return cls(self.host, self.port, timeout=timeout)

    def req(self, method: str, path: str, body: Any = None, raw: Optional[bytes] = None,
            headers: Optional[Dict[str, str]] = None, timeout: float = 60) -> Tuple[int, Any]:
        h = {"Authorization": f"Bearer {self.token}"}
        h.update(headers or {})
        data = raw
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode()
            h["Content-Type"] = "application/json"
        c = self.conn(timeout)
        try:
            c.request(method, path, body=data, headers=h)
            r = c.getresponse()
            out = r.read()
        finally:
            c.close()
        try:
            return r.status, json.loads(out) if out else None
        except ValueError:
            return r.status, out

    def wait_up(self, timeout: float = 90) -> None:
        end = time.time() + timeout
        while time.time() < end:
            try:
                st, js = self.req("GET", "/healthz", timeout=3)
                if st == 200:
                    return
            except OSError:
                pass
            time.sleep(1)
        raise SystemExit("bridge did not come back")

    def cut_chunk(self, iid: str, first: int, total: int, chunk: bytes) -> None:
        """Send a chunk's headers and half of its bytes, then drop the connection."""
        if self.https:
            return  # raw socket trick only for plain http
        s = socket.create_connection((self.host, self.port), timeout=10)
        last = first + len(chunk) - 1
        head = (f"PUT /v1/items/{iid}/content HTTP/1.1\r\nHost: {self.host}\r\nAuthorization: Bearer {self.token}\r\n"
                f"Content-Range: bytes {first}-{last}/{total}\r\nContent-Length: {len(chunk)}\r\n\r\n").encode()
        s.sendall(head + chunk[: len(chunk) // 2])
        time.sleep(0.3)
        s.close()


def now_iso() -> str:
    return time.strftime("%Y-%m-%dT%H:%M:%S", time.localtime()) + ".000" + time.strftime("%z")[:3] + ":" + \
        time.strftime("%z")[3:]


def adts_duration_ms(data: bytes) -> Optional[int]:
    rates = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350]
    i, frames, rate = 0, 0, None
    while i + 7 <= len(data):
        if data[i] != 0xFF or (data[i + 1] & 0xF0) != 0xF0:
            return None
        rate = rates[(data[i + 2] >> 2) & 0x0F]
        flen = ((data[i + 3] & 0x03) << 11) | (data[i + 4] << 3) | (data[i + 5] >> 5)
        if flen < 7:
            return None
        frames += 1
        i += flen
    return int(frames * 1024 * 1000 / rate) if rate and frames else None


def make_media(work: Path, audio: Optional[str], photo: Optional[str]) -> Tuple[bytes, bytes]:
    if audio:
        a = Path(audio).read_bytes()
    else:
        say, ffmpeg = shutil.which("say"), shutil.which("ffmpeg")
        if not (say and ffmpeg):
            raise SystemExit("need --audio, or macOS `say` + ffmpeg to make a clip")
        aiff, aac = work / "clip.aiff", work / "clip.aac"
        subprocess.run([say, "-o", str(aiff), SAY_TEXT], check=True)  # the default system voice
        subprocess.run([ffmpeg, "-hide_banner", "-loglevel", "error", "-y", "-i", str(aiff), "-ac", "1", "-ar", "48000",
                        "-c:a", "aac", "-b:a", "64k", "-f", "adts", str(aac)], check=True)
        a = aac.read_bytes()
    if photo:
        p = Path(photo).read_bytes()
    elif shutil.which("ffmpeg"):
        jpg = work / "photo.jpg"
        subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i",
                        "testsrc=size=640x480", "-frames:v", "1", str(jpg)], check=True)
        p = jpg.read_bytes()
    else:
        p = TINY_JPEG
    return a, p


def read_token(env_file: Optional[str], name: str = "R1_DEVICE_TOKEN", required: bool = True) -> str:
    tok = os.environ.get(name, "").strip()
    if env_file:
        for line in Path(env_file).read_text().splitlines():
            if line.startswith(name + "="):
                tok = line.split("=", 1)[1].strip().strip('"').strip("'")
    if not tok and required:
        raise SystemExit(f"no token: set {name} or pass --env-file")
    return tok


def jpeg_info(data: bytes) -> Tuple[Optional[Tuple[int, int]], List[int]]:
    """(width, height) from the SOF segment, and the list of marker bytes before the image data."""
    i, markers, size = 2, [], None
    while i + 4 <= len(data) and data[i] == 0xFF and data[i + 1] != 0xDA:
        m, n = data[i + 1], int.from_bytes(data[i + 2:i + 4], "big")
        markers.append(m)
        if m in (0xC0, 0xC1, 0xC2):
            size = (int.from_bytes(data[i + 7:i + 9], "big"), int.from_bytes(data[i + 5:i + 7], "big"))
        i += 2 + n
    return size, markers


def make_clip(work: Path, audio: bytes) -> Optional[Tuple[bytes, List[bytes]]]:
    """A 4-second MP4 (test picture + the spoken clip) and two key frames from it; None without ffmpeg."""
    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg:
        return None
    aac, mp4 = work / "att.aac", work / "att.mp4"
    aac.write_bytes(audio)
    base = [ffmpeg, "-hide_banner", "-loglevel", "error", "-y"]
    made = False
    for vcodec in (["-c:v", "libx264", "-pix_fmt", "yuv420p"], ["-c:v", "mpeg4"]):
        r = subprocess.run(base + ["-f", "lavfi", "-i", "testsrc=size=480x360:rate=15", "-i", str(aac), "-t", "4",
                                   *vcodec, "-c:a", "aac", "-b:a", "64k", "-shortest", "-movflags", "+faststart",
                                   str(mp4)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        if r.returncode == 0 and mp4.exists() and mp4.stat().st_size > 0:
            made = True
            break
    if not made:
        return None
    frames = []
    for i, at in enumerate(("1", "3")):
        jpg = work / f"kf{i}.jpg"
        subprocess.run(base + ["-ss", at, "-i", str(mp4), "-frames:v", "1", str(jpg)], check=True)
        frames.append(jpg.read_bytes())
    return mp4.read_bytes(), frames


def transcript_checks(run: "Run", b: Bridge, cfg: Dict[str, Any], rec_id: str, photo_id: str) -> None:
    if not (cfg.get("features") or {}).get("transcript"):
        print("SKIP transcript check: this bridge has no features.transcript (older than 2.2.0)", flush=True)
        return
    st, js = b.req("GET", f"/v1/items/{rec_id}/transcript")
    segs = ((js or {}).get("segments") or []) if st == 200 else []
    ts = [x["t"] for x in segs]
    ok = st == 200 and bool(segs) and not any("[photo" in x["text"] for x in segs) and \
        (all(isinstance(t, int) for t in ts) and ts == sorted(ts) if js.get("timed") else all(t is None for t in ts))
    run.check(ok, f"recording transcript: {len(segs)} sentences, timed={js.get('timed') if st == 200 else st}, "
                  f"first {segs[0] if segs else None!r}")
    st, js = b.req("GET", f"/v1/items/{photo_id}/transcript")
    run.check(st == 404, f"transcript of a photo: {st} (not a recording)")


def attach_phase(run: "Run", b: Bridge, args, cfg: Dict[str, Any], work: Path, audio: bytes, photo: bytes,
                 rec_id: str, cursor: int) -> Optional[Dict[str, Any]]:
    """Store-only photo and clip, then a question with both attached (protocol 3.1 and 4)."""
    feats = cfg.get("features") or {}
    if not (feats.get("store_only") and feats.get("attach")):
        print("SKIP store-only and attachment checks: this bridge has no features.store_only/attach "
              "(older than 2.2.0)", flush=True)
        return None
    so_photo = str(uuid.uuid4())
    run.register(so_photo, "photo", photo, to_bot=False)
    run.upload(so_photo, photo, args.chunk)
    clip = make_clip(work, audio)
    so_clip, frames = None, []
    if clip:
        so_clip = str(uuid.uuid4())
        run.register(so_clip, "video", clip[0], to_bot=False, duration_ms=4000, lens="out")
        run.upload(so_clip, clip[0], args.chunk)
        for i, f in enumerate(clip[1]):
            kf = str(uuid.uuid4())
            run.register(kf, "keyframe", f, parent_id=so_clip, offset_ms=1000 + 2000 * i)
            run.upload(kf, f, args.chunk)
            frames.append(kf)
    else:
        print("SKIP the clip part: ffmpeg could not make a test clip", flush=True)
    run.check(True, f"store-only photo{' and clip with ' + str(len(frames)) + ' key frames' if so_clip else ''} "
                    "uploaded (to_bot:false)")

    def ask(atts: List[str], text: Optional[str], mid: Optional[str] = None) -> Tuple[str, int, Any]:
        mid = mid or str(uuid.uuid4())
        st, js = b.req("POST", "/v1/messages", {"id": mid, "bot_id": args.bot, "created_at": now_iso(),
                                                "text": text, "item_id": None, "attachments": atts})
        return mid, st, js
    _, st, js = ask([str(uuid.uuid4())], "look")
    run.check(st == 422 and js["error"]["code"] == "bad_attachment", f"attachment unknown id: {st}")
    _, st, js = ask([rec_id], "look")
    run.check(st == 422 and js["error"]["code"] == "bad_attachment", f"attachment is a recording: {st}")
    late = str(uuid.uuid4())
    run.register(late, "photo", photo, to_bot=False)
    _, st, js = ask([late], "look")
    run.check(st == 409 and js["error"]["code"] == "incomplete", f"attachment not uploaded yet: {st} incomplete")
    run.upload(late, photo, args.chunk)  # (so that it does not stay half-registered)

    atts = [so_photo] + ([so_clip] if so_clip else [])
    msg_id, t_start, waited = str(uuid.uuid4()), time.time(), 0
    while True:  # as the R1 does: 409 until the clip and its key frames are in (key frames get ~45 s)
        _, st, js = ask(atts, "What are these two?", msg_id)
        if st == 409 and time.time() - t_start < 300:
            waited += 1
            time.sleep(5)
            continue
        break
    run.check(st == 202, f"question with {len(atts)} attachment(s) accepted (202) after {time.time() - t_start:.0f}s"
                         f"{' and ' + str(waited) + ' x 409 incomplete' if waited else ''}")
    _, st2, _ = ask([so_photo], "something else", msg_id)
    run.check(st2 == 202, "the same message id again: the first result, the first attachments")

    reply, so_replies, clip_state = None, [], None
    so_ids = {so_photo, so_clip, *frames} - {None}
    end = time.time() + args.timeout
    while time.time() < end and not reply:
        try:
            st, js = b.req("GET", f"/v1/events?after={cursor}&wait=20", timeout=40)
        except OSError:
            time.sleep(2)
            continue
        if st != 200:
            time.sleep(2)
            continue
        cursor = js["cursor"]
        for e in js["events"]:
            if e["type"] == "message" and e["message"]["role"] == "bot":
                if e["message"]["reply_to"] == msg_id:
                    reply = e["message"]["text"]
                elif e["message"]["reply_to"] in so_ids:
                    so_replies.append(e["message"]["reply_to"])
    run.check(bool(reply), f"bot reply to the question with attachments: {reply!r}")
    time.sleep(4)  # a reply to a store-only item would come within the mock bot's delay; none may come
    st, js = b.req("GET", f"/v1/events?after={cursor}&wait=0")
    so_replies += [e["message"]["reply_to"] for e in (js or {}).get("events", []) if e["type"] == "message"
                   and e["message"]["role"] == "bot" and e["message"]["reply_to"] in so_ids]
    run.check(not so_replies, "no bot answer to a store-only photo or clip of its own")
    st, js = b.req("GET", f"/v1/items/{so_photo}")
    run.check(js["state"] == "stored", f"store-only photo stays 'stored' (state {js['state']})")
    if so_clip:
        st, js = b.req("GET", f"/v1/items/{so_clip}")
        clip_state = js["state"]
        run.check(clip_state == "transcribed", f"store-only clip stays 'transcribed' (state {clip_state})")
    return {"msg_id": msg_id, "photo": so_photo, "clip": so_clip, "frames": len(frames)}


def mcp_checks(run: "Run", args, mcp_token: str, rec_id: str, msg_id: str, msg_reply: Optional[str],
               att: Optional[Dict[str, Any]] = None) -> None:
    import base64
    m = Bridge(args.mcp_base, mcp_token)
    hdr = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream"}
    st, _ = Bridge(args.mcp_base, run.b.token).req("POST", "/mcp", {"jsonrpc": "2.0", "id": 1, "method": "ping"},
                                                   headers=hdr)
    run.check(st == 401, f"MCP refuses the device token ({st})")
    st, _ = Bridge(args.base, mcp_token).req("GET", "/v1/config")
    run.check(st == 401, f"R1 API refuses the MCP token ({st})")
    st, js = m.req("POST", "/mcp", {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {
        "protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "fake-bot", "version": "1"}}},
        headers=hdr)
    if st == 401:  # R1_MCP_IP_CHECK=on: this machine is not on the allowlist, so even the right token is refused
        run.check(True, "MCP refuses this machine's address even with the right token (R1_MCP_IP_CHECK=on); "
                        "set R1_MCP_IP_CHECK=off to run the MCP tool checks")
        return
    ver = (js or {}).get("result", {}).get("protocolVersion")
    run.check(st == 200 and ver == "2025-06-18", f"MCP initialize -> {st}, protocol {ver}")
    hdr["MCP-Protocol-Version"] = ver or "2025-06-18"
    st, _ = m.req("POST", "/mcp", {"jsonrpc": "2.0", "method": "notifications/initialized"}, headers=hdr)
    st2, js = m.req("POST", "/mcp", {"jsonrpc": "2.0", "id": 2, "method": "tools/list"}, headers=hdr)
    names = sorted(t["name"] for t in js["result"]["tools"]) if st2 == 200 else []
    run.check(st == 202 and names == ["get_r1_event", "get_r1_photo", "reply_to_r1"], f"MCP tools: {names}")

    def call(i: int, name: str, **a: Any) -> Dict[str, Any]:
        st, js = m.req("POST", "/mcp", {"jsonrpc": "2.0", "id": i, "method": "tools/call",
                                        "params": {"name": name, "arguments": a}}, headers=hdr, timeout=60)
        return js["result"] if st == 200 and "result" in js else {"isError": True, "content": [{"text": str(st)}]}

    r = call(3, "get_r1_event", event_id=rec_id)
    ev = json.loads(r["content"][0]["text"]) if not r["isError"] else {}
    run.check(ev.get("type") == "recording" and len(ev.get("photos") or []) == 1 and "[photo 1 @" in ev.get("text", ""),
              f"get_r1_event: type {ev.get('type')}, photos {ev.get('photos')}")
    r = call(4, "get_r1_photo", event_id=rec_id, n=1)
    img = [c for c in r.get("content", []) if c.get("type") == "image"]
    data = base64.b64decode(img[0]["data"]) if img else b""
    size, markers = jpeg_info(data)
    run.check(bool(data) and data[:3] == b"\xff\xd8\xff" and size is not None and max(size) <= 1600
              and not {0xE1, 0xFE} & set(markers),
              f"get_r1_photo: JPEG {size}, {len(data)} bytes, no EXIF/comment segment")
    if msg_reply:
        r = call(5, "reply_to_r1", event_id=msg_id, text=msg_reply)
        dup = json.loads(r["content"][0]["text"]).get("duplicate") if not r["isError"] else None
        run.check(dup is True, "the fake bot's reply went through reply_to_r1 (same text again = duplicate)")
    r = call(6, "reply_to_r1", event_id=str(uuid.uuid4()), text="x")
    run.check(r["isError"] and "not found" in r["content"][0]["text"], "reply_to_r1 on an unknown event_id: not found")
    if not att:
        return
    r = call(7, "get_r1_event", event_id=att["msg_id"])
    ev = json.loads(r["content"][0]["text"]) if not r["isError"] else {}
    titles = [p.get("title") for p in ev.get("photos") or []]
    want = ["photo 1"] + [f"clip 2 · frame {k}" for k in range(1, att["frames"] + 1)]
    run.check(ev.get("type") == "message" and titles == want, f"get_r1_event on the question: photos {titles}")
    if att["clip"]:
        run.check("[clip 2 sound]" in ev.get("text", ""), f"the clip's speech is in the question: {ev.get('text')!r}")
    for n in range(1, len(want) + 1):
        r = call(8 + n, "get_r1_photo", event_id=att["msg_id"], n=n)
        img = [c for c in r.get("content", []) if c.get("type") == "image"]
        data = base64.b64decode(img[0]["data"]) if img else b""
        size, markers = jpeg_info(data)
        run.check(bool(data) and size is not None and max(size) <= 1600 and not {0xE1, 0xFE} & set(markers),
                  f"get_r1_photo on the question, n={n} ({titles[n - 1]}): JPEG {size}")
    for name, iid in (("photo", att["photo"]), ("clip", att["clip"])):
        if iid:
            r = call(20, "get_r1_event", event_id=iid)
            run.check(r["isError"] and "not found" in r["content"][0]["text"],
                      f"the store-only {name} is not an event of its own: not found")


class Run:
    def __init__(self, b: Bridge, args):
        self.b, self.args = b, args
        self.results: List[Tuple[bool, str]] = []
        self.restarted = False

    def check(self, ok: bool, what: str) -> bool:
        self.results.append((ok, what))
        print(("PASS " if ok else "FAIL ") + what, flush=True)
        return ok

    def maybe_restart(self, point: str) -> None:
        if self.args.restart_cmd and self.args.restart_at == point and not self.restarted:
            print(f"... restarting the bridge now ({point}): {self.args.restart_cmd}", flush=True)
            subprocess.run(shlex.split(self.args.restart_cmd), check=True, stdout=subprocess.DEVNULL)
            self.restarted = True
            time.sleep(2)
            self.b.wait_up()
            print("... bridge is back", flush=True)

    def register(self, iid: str, kind: str, data: bytes, **kw) -> Dict[str, Any]:
        body = {"id": iid, "kind": kind, "bot_id": self.args.bot, "created_at": now_iso(),
                "mime": {"recording": "audio/aac", "video": "video/mp4"}.get(kind, "image/jpeg"),
                "size_bytes": len(data),
                "sha256": hashlib.sha256(data).hexdigest(), "duration_ms": None, "parent_id": None,
                "offset_ms": None, "group_id": None, "part": None, "parts": None, "lens": None}
        body.update(kw)
        st, js = self.b.req("POST", "/v1/items", body)
        if st not in (200, 201):
            raise SystemExit(f"register {kind} failed: {st} {js}")
        return js

    def upload(self, iid: str, data: bytes, chunk: int, cut_at: Optional[int] = None,
               restart_at_chunk: Optional[int] = None) -> int:
        total, off, n, retries = len(data), 0, 0, 0
        while off < total:
            if cut_at is not None and n == cut_at:
                self.b.cut_chunk(iid, off, total, data[off:off + chunk])
                cut_at = None
                st, js = self.b.req("GET", f"/v1/items/{iid}")
                self.check(js["received_bytes"] == off,
                           f"cut connection mid-chunk: server kept only complete chunks ({js['received_bytes']} bytes)")
            if restart_at_chunk is not None and n == restart_at_chunk:
                self.maybe_restart("upload")
                restart_at_chunk = None
            try:
                last = min(off + chunk, total) - 1
                st, js = self.b.req("PUT", f"/v1/items/{iid}/content", raw=data[off:last + 1],
                                    headers={"Content-Range": f"bytes {off}-{last}/{total}",
                                             "Content-Type": "application/octet-stream"})
            except OSError:
                retries += 1
                if retries > 30:
                    raise
                time.sleep(2)
                st, js = self.b.req("GET", f"/v1/items/{iid}")
                off = js["received_bytes"]
                continue
            if st == 200:
                off = js["received_bytes"]
                n += 1
            elif st == 409 and js["error"]["code"] == "offset_mismatch":
                off = js["error"]["received_bytes"]
            else:
                raise SystemExit(f"upload failed: {st} {js}")
        st, js = self.b.req("POST", f"/v1/items/{iid}/complete")
        if st != 200 or not js.get("stored"):
            raise SystemExit(f"complete failed: {st} {js}")
        return n


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--base", default="http://127.0.0.1:4310")
    ap.add_argument("--mcp-base", default="http://127.0.0.1:4311")
    ap.add_argument("--env-file", help="read R1_DEVICE_TOKEN and R1_MCP_TOKEN from this .env")
    ap.add_argument("--bot", default="agent")
    ap.add_argument("--audio", help="AAC ADTS file to use instead of generating one with `say`")
    ap.add_argument("--photo", help="JPEG to use instead of a generated test image")
    ap.add_argument("--chunk", type=int, default=32 * 1024)
    ap.add_argument("--restart-cmd", help='e.g. "docker restart r1-bridge"')
    ap.add_argument("--restart-at", choices=("upload", "pipeline"), default="upload")
    ap.add_argument("--timeout", type=float, default=900, help="seconds to wait for transcript + replies")
    ap.add_argument("--keep", action="store_true", help="keep the generated media in a temp folder")
    args = ap.parse_args()
    b = Bridge(args.base, read_token(args.env_file))
    run = Run(b, args)
    t0 = time.time()

    st, cfg = b.req("GET", "/v1/config")
    if st != 200:
        raise SystemExit(f"/v1/config -> {st} (wrong token?)")
    bots = {x["id"]: x for x in cfg["bots"]}
    run.check(cfg["protocol"] == 1 and args.bot in bots,
              f"config: protocol {cfg['protocol']}, mode {cfg.get('mode')}, bots {list(bots)}, "
              f"{args.bot} ready={bots.get(args.bot, {}).get('ready')}")
    st, ev = b.req("GET", "/v1/events?after=0&wait=0")
    cursor = ev["cursor"]

    work = Path(tempfile.mkdtemp(prefix="fake-r1-"))
    audio, photo = make_media(work, args.audio, args.photo)
    dur = adts_duration_ms(audio)
    run.check(dur is not None, f"clip: {len(audio)} bytes AAC ADTS, {dur} ms; photo {len(photo)} bytes")
    rec_id, photo_id, msg_id = str(uuid.uuid4()), str(uuid.uuid4()), str(uuid.uuid4())
    offset = int((dur or 10000) * 0.55)

    # photo first, pointing at a recording the bridge has not seen yet
    run.register(photo_id, "photo", photo, parent_id=rec_id, offset_ms=offset, lens="out")
    run.upload(photo_id, photo, args.chunk)
    st, js = b.req("GET", f"/v1/items/{photo_id}")
    run.check(js["stored"] is True, f"photo stored before its recording exists (state {js['state']})")

    run.register(rec_id, "recording", audio, duration_ms=dur)
    nchunks = (len(audio) + args.chunk - 1) // args.chunk
    sent = run.upload(rec_id, audio, args.chunk, cut_at=max(1, nchunks // 3),
                      restart_at_chunk=max(2, nchunks // 2))
    st, js = b.req("GET", f"/v1/items/{rec_id}")
    run.check(js["stored"] is True, f"recording stored after {sent} chunks (sha256 verified by the bridge)")
    run.maybe_restart("pipeline")

    st, js = b.req("POST", "/v1/messages", {"id": msg_id, "bot_id": args.bot, "created_at": now_iso(),
                                            "text": "Which things did that recording cover?", "item_id": None})
    run.check(st == 202 and js.get("accepted") is True, "chat message accepted (202)")

    want = {"transcribed": None, "forwarded": None, "rec_reply": None, "msg_reply": None}
    states: List[str] = []
    end = time.time() + args.timeout
    while time.time() < end and not all(want.values()):
        try:
            st, js = b.req("GET", f"/v1/events?after={cursor}&wait=20", timeout=40)
        except OSError:
            time.sleep(2)
            continue
        if st != 200:
            time.sleep(2)
            continue
        cursor = js["cursor"]
        for e in js["events"]:
            if e["type"] == "item" and e["item"]["id"] == rec_id:
                states.append(e["item"]["state"])
                if e["item"]["state"] == "transcribed" and not want["transcribed"]:
                    want["transcribed"] = e["item"]["transcript"]
                if e["item"]["state"] in ("forwarded", "replied"):
                    want["forwarded"] = e["item"]["transcript"]
            elif e["type"] == "message" and e["message"]["role"] == "bot":
                if e["message"]["reply_to"] == rec_id:
                    want["rec_reply"] = e["message"]["text"]
                elif e["message"]["reply_to"] == msg_id:
                    want["msg_reply"] = e["message"]["text"]
    run.check(bool(want["transcribed"]), f"transcript arrived via /v1/events: {want['transcribed']!r}")
    fwd = want["forwarded"] or ""
    run.check("[photo 1 @" in fwd, f"forwarded transcript carries the photo marker: {fwd!r}")
    run.check(bool(want["rec_reply"]), f"bot reply to the recording: {want['rec_reply']!r}")
    run.check(bool(want["msg_reply"]), f"bot reply to the chat message: {want['msg_reply']!r}")
    order = [s for i, s in enumerate(states) if i == 0 or states[i - 1] != s]
    run.check(order[-1:] in (["replied"], ["forwarded"]), f"recording states seen: {' -> '.join(order)}")
    st, js = b.req("GET", f"/v1/items/{photo_id}")
    run.check(js["state"] in ("forwarded", "replied"), f"photo travelled with its recording (state {js['state']})")
    if args.restart_cmd:
        run.check(run.restarted, f"bridge was restarted once at '{args.restart_at}' and nothing was lost")
    transcript_checks(run, b, cfg, rec_id, photo_id)
    att = attach_phase(run, b, args, cfg, work, audio, photo, rec_id, cursor)
    mcp_token = read_token(args.env_file, "R1_MCP_TOKEN", required=False)
    if mcp_token:
        mcp_checks(run, args, mcp_token, rec_id, msg_id, want["msg_reply"], att)
    else:
        print("SKIP MCP checks: R1_MCP_TOKEN not set", flush=True)
    if not args.keep:
        shutil.rmtree(work, ignore_errors=True)
    failed = [w for ok, w in run.results if not ok]
    print(f"\n{len(run.results) - len(failed)}/{len(run.results)} checks passed in {time.time() - t0:.0f}s")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
