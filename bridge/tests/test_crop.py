"""Crops (protocol 3.5, storage.md): the R1 sends a box, the bridge puts a cropped copy next to the original."""
from __future__ import annotations

import io
import json
import shutil
import subprocess
import tempfile
import unittest
import wave
from pathlib import Path

from PIL import Image

from fakes import Harness, fake_aac, uid
from r1bridge import crop as crop_mod

HAVE_FFMPEG = bool(shutil.which("ffmpeg") and shutil.which("ffprobe"))
DAY = "2026/2026-12-17"
RED, GREEN, BLUE, WHITE = (255, 0, 0), (0, 255, 0), (0, 0, 255), (255, 255, 255)
UPRIGHT = (RED, GREEN, BLUE, WHITE)  # top left, top right, bottom left, bottom right as the R1 shows it


def at(hms: str) -> str:
    return f"2026-12-17T{hms}.000+08:00"


def quadrants(w: int, h: int, q=UPRIGHT) -> Image.Image:
    im = Image.new("RGB", (w, h))
    for i, c in enumerate(q):
        x, y = (i % 2) * (w // 2), (i // 2) * (h // 2)
        im.paste(c, (x, y, x + w // 2, y + h // 2))
    return im


def photo(orientation: int = 1, w: int = 300, h: int = 400) -> bytes:
    """A JPEG that shows `UPRIGHT` at w x h when its EXIF orientation is applied, with a shooting time."""
    up = quadrants(w, h)
    stored = {1: up, 6: up.transpose(Image.Transpose.ROTATE_90), 8: up.transpose(Image.Transpose.ROTATE_270),
              3: up.transpose(Image.Transpose.ROTATE_180)}[orientation]
    exif = Image.Exif()
    exif[0x0112] = orientation
    exif[0x0110] = "R1"
    exif.get_ifd(0x8769)[0x9003] = "2026:12:17 12:00:00"
    buf = io.BytesIO()
    stored.save(buf, "JPEG", quality=95, exif=exif.tobytes())
    return buf.getvalue()


def near(a, b, tol=48) -> bool:
    return all(abs(x - y) <= tol for x, y in zip(a, b))


def corners(im: Image.Image):
    w, h = im.size
    return [im.getpixel(p)[:3] for p in ((w // 8, h // 8), (w * 7 // 8, h // 8), (w // 8, h * 7 // 8),
                                          (w * 7 // 8, h * 7 // 8))]


def clip(rotation: int, d: Path) -> bytes:
    """A 1440x1080 H.264 + AAC clip tagged with `rotation` (as the R1 records them), upright 1080x1440."""
    W, H = 1440, 1080
    # what the sensor stores: the upright picture turned the other way, so the player's rotation undoes it
    q = (BLUE, RED, WHITE, GREEN) if rotation == 90 else (GREEN, WHITE, RED, BLUE)
    rows = []
    for top in (True, False):
        a, b = (q[0], q[1]) if top else (q[2], q[3])
        rows.append((bytes(a) * (W // 2) + bytes(b) * (W // 2)) * (H // 2))
    (d / "v.rgb").write_bytes(b"".join(rows) * 8)
    with wave.open(str(d / "a.wav"), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(48000)
        w.writeframes(b"\x00\x10" * 12000)
    run = lambda *a: subprocess.run(["ffmpeg", "-nostdin", "-loglevel", "error", "-y", *a], check=True)  # noqa: E731
    run("-f", "rawvideo", "-pix_fmt", "rgb24", "-s", f"{W}x{H}", "-r", "30", "-i", str(d / "v.rgb"),
        "-i", str(d / "a.wav"), "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac",
        "-shortest", str(d / "plain.mp4"))
    run("-display_rotation:v:0", str(rotation), "-i", str(d / "plain.mp4"), "-c", "copy", str(d / "tagged.mp4"))
    return (d / "tagged.mp4").read_bytes()


def probe(path: Path) -> dict:
    r = subprocess.run(["ffprobe", "-v", "error", "-show_entries",
                        "stream=codec_type,codec_name,width,height:stream_side_data=rotation", "-of", "json",
                        str(path)], capture_output=True, check=True)
    return {s["codec_type"]: s for s in json.loads(r.stdout)["streams"]}


def first_frame(path: Path, d: Path) -> Image.Image:
    out = d / "frame.rgb"
    st = probe(path)["video"]
    subprocess.run(["ffmpeg", "-nostdin", "-loglevel", "error", "-y", "-i", str(path), "-frames:v", "1", "-f",
                    "rawvideo", "-pix_fmt", "rgb24", str(out)], check=True)
    return Image.frombytes("RGB", (st["width"], st["height"]), out.read_bytes())


class CropBase(unittest.TestCase):
    def setUp(self):
        self.libtmp = tempfile.TemporaryDirectory(prefix="r1b-lib-")
        self.lib_dir = Path(self.libtmp.name) / "Library"
        self.lib_dir.mkdir()
        self.h = Harness(mode="live", library_dir=self.lib_dir, library_settle_s=0, library_max_wait_s=0)
        self.c = self.h.client

    def tearDown(self):
        self.h.close()
        self.libtmp.cleanup()

    @property
    def cropper(self) -> crop_mod.Cropper:
        return self.h.app.cropper

    def run_library(self, rounds: int = 3) -> None:
        for _ in range(rounds):
            self.h.app.library.retry_at = 0
            self.h.app.library.step()

    def work(self) -> None:
        """Everything the threads would do: copy originals, encode what is waiting, put it in the library."""
        self.run_library()
        while self.cropper.step():
            pass
        self.run_library()

    def put_crop(self, iid: str, ratio: str, x=None, y=None, w=None, h=None):
        body = {"ratio": ratio}
        if ratio != "original":
            body.update(x=x, y=y, w=w, h=h)
        return self.c.req("PUT", f"/v1/items/{iid}/crop", body)

    def files(self) -> list:
        return sorted(str(p.relative_to(self.lib_dir)) for p in self.lib_dir.rglob("*") if p.is_file())

    def record(self) -> str:
        return (self.lib_dir / DAY / "2026-12-17.md").read_text(encoding="utf-8")

    def crops(self, iid: str) -> list:
        return [dict(r) for r in self.h.app.db.all("SELECT ckey, ratio, state, lib_path, error FROM crops WHERE "
                                                   "item_id=? ORDER BY requested", (iid,))]

    def send_photo(self, data: bytes, hms: str = "12:00:00", **kw) -> str:
        iid = self.c.send_item(data, "photo", created_at=at(hms), **kw)
        self.run_library()
        self.assertTrue(self.h.item(iid)["lib_at"])
        return iid


class PhotoCropTest(CropBase):
    def test_config_reports_crop(self):
        st, js, _ = self.c.req("GET", "/v1/config")
        self.assertEqual(js["features"]["crop"], HAVE_FFMPEG)
        h = Harness(mode="live")
        try:
            self.assertFalse(h.client.req("GET", "/v1/config")[1]["features"]["crop"])  # no library, no crops
        finally:
            h.close()

    def test_requests_are_checked(self):
        data = photo()
        self.assertEqual(self.put_crop(uid(), "1:1", 0, 0, 1, 0.75)[1]["error"]["code"], "not_found")
        iid, st, _ = self.c.register(data, "photo", created_at=at("12:00:00"))
        st, js, _ = self.put_crop(iid, "1:1", 0, 0, 1, 0.75)
        self.assertEqual((st, js["error"]["code"], js["error"]["received_bytes"]), (409, "incomplete", 0))
        self.c.upload(iid, data)
        for body, why in (({"ratio": "4:3", "x": 0, "y": 0, "w": 1, "h": 1}, "unknown ratio"),
                          ({"ratio": "1:1", "x": 0, "y": 0.3, "w": 1, "h": 0.75}, "past the bottom"),
                          ({"ratio": "1:1", "x": -0.1, "y": 0, "w": 1, "h": 0.75}, "negative"),
                          ({"ratio": "1:1", "x": 0, "y": 0, "w": 1, "h": 1}, "not square on 300x400"),
                          ({"ratio": "1:1", "x": "0", "y": 0, "w": 1, "h": 0.75}, "not a number"),
                          ({"ratio": "1:1", "x": 0, "y": 0, "w": True, "h": 0.75}, "boolean"),
                          ({"ratio": "9:16", "x": 0, "y": 0, "w": 0, "h": 0}, "empty box")):
            st, js, _ = self.c.req("PUT", f"/v1/items/{iid}/crop", body)
            self.assertEqual((st, js["error"]["code"]), (422, "bad_crop"), why)
        rec = self.c.send_item(fake_aac(4000), "recording", created_at=at("11:00:00"))
        self.assertEqual(self.put_crop(rec, "1:1", 0, 0, 1, 1)[1]["error"]["code"], "bad_crop")
        st, js, _ = self.put_crop(iid, "1:1", 0, 0.125, 1, 0.75)
        self.assertEqual((st, js), (200, {"accepted": True}))
        st, js, _ = self.put_crop(iid, "1:1", 0, 0.125, 1.00004, 0.75)  # rounding in the app is fine
        self.assertEqual(st, 200)
        self.assertEqual(len(self.crops(iid)), 1)  # the same box twice is one crop

    def check_photo(self, orientation: int):
        iid = self.send_photo(photo(orientation))
        orig = (self.lib_dir / DAY / "12-00-00_photo.jpg").read_bytes()
        # square from the middle of the upright 300x400 picture: 300x300 from y=50
        self.assertEqual(self.put_crop(iid, "1:1", 0, 0.125, 1, 0.75)[0], 200)
        self.work()
        self.assertIn(f"{DAY}/12-00-00_photo_1x1.jpg", self.files())
        self.assertEqual((self.lib_dir / DAY / "12-00-00_photo.jpg").read_bytes(), orig)  # the original is untouched
        with Image.open(self.lib_dir / DAY / "12-00-00_photo_1x1.jpg") as im:
            self.assertEqual(im.size, (300, 300))
            got = corners(im.convert("RGB"))
            exif = im.getexif()
            self.assertNotIn(0x0112, exif)  # stored upright, no orientation of its own
            self.assertEqual(exif.get_ifd(0x8769).get(0x9003), "2026:12:17 12:00:00")  # shooting time kept
        for g, want in zip(got, UPRIGHT):
            self.assertTrue(near(g, want), (orientation, got))
        self.assertEqual(self.crops(iid)[0]["state"], "done")
        self.assertIn("crop 1:1: [12-00-00_photo_1x1.jpg](12-00-00_photo_1x1.jpg)", self.record())

    def test_upright_photo(self):
        self.check_photo(1)

    def test_photo_with_exif_orientation_6(self):
        self.check_photo(6)

    def test_photo_with_exif_orientation_8(self):
        self.check_photo(8)

    def test_new_box_new_file_never_overwritten(self):
        iid = self.send_photo(photo(), "12:00:00")
        owners = self.lib_dir / DAY / "12-00-00_photo_9x16.jpg"
        owners.write_bytes(b"the owner's own file")
        self.put_crop(iid, "1:1", 0, 0, 1, 0.75)
        self.work()
        self.put_crop(iid, "1:1", 0, 0.25, 1, 0.75)  # same ratio, another place
        self.work()
        self.put_crop(iid, "9:16", 0.25, 0, 0.5625, 0.75)
        self.work()
        names = [p for p in self.files() if p.startswith(f"{DAY}/12-00-00_photo")]
        self.assertEqual(names, [f"{DAY}/12-00-00_photo.jpg", f"{DAY}/12-00-00_photo_1x1-2.jpg",
                                 f"{DAY}/12-00-00_photo_1x1.jpg", f"{DAY}/12-00-00_photo_9x16-2.jpg",
                                 f"{DAY}/12-00-00_photo_9x16.jpg"])
        self.assertEqual(owners.read_bytes(), b"the owner's own file")
        text = self.record()
        self.assertIn("crop 9:16: [12-00-00_photo_9x16-2.jpg]", text)
        self.assertNotIn("_1x1", text)  # only the crop the R1 shows now
        # back to the first box: no new file, its link comes back
        self.put_crop(iid, "1:1", 0, 0, 1, 0.75)
        self.work()
        self.assertEqual(len([p for p in self.files() if "12-00-00_photo" in p]), 5)
        self.assertIn("crop 1:1: [12-00-00_photo_1x1.jpg]", self.record())
        # original: the link goes, the files stay
        self.assertEqual(self.put_crop(iid, "original")[0], 200)
        self.work()
        self.assertNotIn("crop ", self.record())
        self.assertEqual(len([p for p in self.files() if "12-00-00_photo" in p]), 5)

    def test_last_box_wins(self):
        iid = self.send_photo(photo())
        self.put_crop(iid, "1:1", 0, 0, 1, 0.75)
        self.put_crop(iid, "1:1", 0, 0.25, 1, 0.75)
        self.work()
        self.assertEqual([c["state"] for c in self.crops(iid)], ["superseded", "done"])
        self.assertEqual([p for p in self.files() if "_1x1" in p], [f"{DAY}/12-00-00_photo_1x1.jpg"])

    def test_waits_for_the_library_and_survives_a_restart(self):
        data = photo()
        iid = self.c.send_item(data, "photo", created_at=at("12:00:00"))
        self.assertEqual(self.put_crop(iid, "1:1", 0, 0, 1, 0.75)[0], 200)
        self.assertFalse(self.cropper.step())  # the original is not in the library yet
        self.h.restart()
        self.c = self.h.client
        self.work()
        self.assertIn(f"{DAY}/12-00-00_photo_1x1.jpg", self.files())
        self.assertEqual(self.crops(iid)[0]["state"], "done")

    def test_original_moved_by_the_owner(self):
        iid = self.send_photo(photo())
        (self.lib_dir / DAY / "12-00-00_photo.jpg").rename(self.lib_dir / "elsewhere.jpg")
        self.put_crop(iid, "1:1", 0, 0, 1, 0.75)
        self.assertTrue(self.cropper.step())
        self.assertFalse(self.cropper.step())  # given up, not tried again and again
        self.run_library()
        c = self.crops(iid)[0]
        self.assertEqual(c["state"], "source_gone")
        self.assertIn("moved", c["error"])
        self.assertFalse(any("_1x1" in p for p in self.files()))
        # moved away after the crop was made, before it was put next to it
        iid2 = self.send_photo(photo(), "13:00:00")
        self.put_crop(iid2, "1:1", 0, 0, 1, 0.75)
        self.assertTrue(self.cropper.step())
        (self.lib_dir / DAY / "13-00-00_photo.jpg").unlink()
        self.run_library()
        self.assertEqual(self.crops(iid2)[0]["state"], "source_gone")
        self.assertEqual(list((self.h.dir / "crops").iterdir()), [])
        # asked for again after the owner put it back: made this time
        (self.lib_dir / "elsewhere.jpg").rename(self.lib_dir / DAY / "12-00-00_photo.jpg")
        self.put_crop(iid, "1:1", 0, 0, 1, 0.75)
        self.work()
        self.assertEqual(self.crops(iid)[0]["state"], "done")

    def test_photo_in_a_recording(self):
        rec = uid()
        pic = self.c.send_item(photo(6), "photo", parent_id=rec, offset_ms=3000, created_at=at("11:08:16"))
        self.c.send_item(fake_aac(40_000), "recording", id=rec, duration_ms=60_000, created_at=at("11:06:24"))
        self.run_library()
        self.put_crop(pic, "16:9", 0, 0, 1, 0.421875)
        self.work()
        self.assertIn("crop 16:9: [11-08-16_photo_16x9.jpg](11-08-16_photo_16x9.jpg)", self.record())
        with Image.open(self.lib_dir / DAY / "11-08-16_photo_16x9.jpg") as im:
            self.assertEqual(im.size, (300, 169))

    def test_nothing_goes_to_the_bot(self):
        iid = self.send_photo(photo())
        sent = len(self.h.hook.received)
        self.put_crop(iid, "1:1", 0, 0, 1, 0.75)
        self.work()
        self.h.drive(lambda: True)
        self.assertEqual(len(self.h.hook.received), sent)
        res = self.h.mcp.call("get_r1_event", event_id=iid)
        self.assertNotIn("1x1", json.dumps(res, ensure_ascii=False))


class PureTest(unittest.TestCase):
    def test_pixel_boxes(self):
        self.assertEqual(crop_mod.pixel_box((0, 0.125, 1, 0.75), 1080, 1440, even=True), (0, 180, 1080, 1080))
        self.assertEqual(crop_mod.pixel_box((0.1, 0.1, 0.5, 0.5), 301, 401, even=True), (30, 40, 150, 200))
        self.assertEqual(crop_mod.pixel_box((0.9, 0.9, 0.2, 0.2), 100, 100, even=False), (80, 80, 20, 20))
        self.assertTrue(crop_mod.ratio_fits("9:16", (0.1, 0, 0.75, 1), 1080, 1440))  # 810x1440
        self.assertTrue(crop_mod.ratio_fits("9:16", (0.1, 0, 0.7545, 1), 1080, 1440))  # within 1 %
        self.assertFalse(crop_mod.ratio_fits("9:16", (0.1, 0, 0.77, 1), 1080, 1440))
        self.assertTrue(crop_mod.ratio_fits("16:9", (0, 0.2, 1, 0.421875), 1080, 1440))
        self.assertFalse(crop_mod.ratio_fits("16:9", (0, 0.2, 1, 0.5), 1080, 1440))


@unittest.skipUnless(HAVE_FFMPEG, "ffmpeg is built into the bridge image; this image has none")
class VideoCropTest(CropBase):
    def check_clip(self, rotation: int):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            data = clip(rotation, d)
            src = d / "src.mp4"
            src.write_bytes(data)
            st = probe(src)["video"]
            self.assertEqual((st["width"], st["height"]), (1440, 1080))
            self.assertEqual(int(st["side_data_list"][0]["rotation"]), rotation)
            self.assertEqual(crop_mod.upright_size("video", src), (1080, 1440))
            iid = self.c.send_item(data, "video", mime="video/mp4", duration_ms=300, created_at=at("15:20:03"))
            self.run_library()
            # square from the middle of the upright 1080x1440 picture
            self.assertEqual(self.put_crop(iid, "1:1", 0, 0.125, 1, 0.75)[0], 200)
            st, js, _ = self.put_crop(iid, "1:1", 0, 0, 1, 1)
            self.assertEqual((st, js["error"]["code"]), (422, "bad_crop"))  # 1080x1440 is not square
            self.work()
            out = self.lib_dir / DAY / "15-20-03_video_1x1.mp4"
            self.assertTrue(out.exists(), self.files())
            self.assertEqual((self.lib_dir / DAY / "15-20-03_video.mp4").read_bytes(), data)
            streams = probe(out)
            v = streams["video"]
            self.assertEqual((v["codec_name"], v["width"], v["height"]), ("h264", 1080, 1080))
            self.assertFalse(any("rotation" in sd for sd in v.get("side_data_list") or []))  # plays upright as is
            self.assertEqual(streams["audio"]["codec_name"], "aac")  # the sound is copied
            got = corners(first_frame(out, d))
            for g, want in zip(got, UPRIGHT):
                self.assertTrue(near(g, want), (rotation, got))
            raw = out.read_bytes()
            self.assertLess(raw.find(b"moov"), raw.find(b"mdat"))
            self.assertIn("crop 1:1: [15-20-03_video_1x1.mp4](15-20-03_video_1x1.mp4)", self.record())

    def test_clip_rotated_90(self):
        self.check_clip(90)

    def test_clip_rotated_minus_90(self):
        self.check_clip(-90)


if __name__ == "__main__":
    unittest.main()
