package dev.r1reborn.agent0.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.abs

/** 0.5.1: "send" in the album viewer, through Tailscale's share screen (core.Share). */
class ShareTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val t = ZonedDateTime.of(2026, 12, 21, 11, 10, 5, 0, zone).toInstant().toEpochMilli()

    private val id1 = "0f8c1e7a-3b2d-4c5e-9f60-7a1b2c3d4e5f"
    private val id2 = "1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d"
    private val id3 = "2b3c4d5e-6f7a-4b8c-9d0e-1f2a3b4c5d6e"

    private fun photo(crop: String? = null) = AlbumEntry(listOf(AlbumPart(id1, Kinds.PHOTO, t, "/m/photo/$id1.jpg", null, null, null, true, crop)))

    private fun clip(vararg nums: Int, total: Int? = nums.size, crop: String? = null) = AlbumEntry(
        nums.map { n ->
            val id = listOf(id1, id2, id3)[n - 1]
            AlbumPart(id, Kinds.VIDEO, t + (n - 1) * 45_000L, "/m/video/$id.mp4", 45_000, "g", n, true, crop, parts = total)
        },
    )

    private val recording = AlbumEntry(listOf(AlbumPart(id1, Kinds.RECORDING, t, "/m/recording/$id1.aac", 60_000, "h", null, true)))

    // ---------- which entries get the key ----------

    @Test
    fun aPhotoOrAWholeClipGetsTheKeyARecordingNever() {
        assertTrue(Share.offered(photo()))
        assertTrue(Share.offered(photo(crop = """{"ratio":"1:1","x":0.0,"y":0.125,"w":1.0,"h":0.75}""")))
        assertTrue(Share.offered(clip(1)))
        assertTrue(Share.offered(clip(1, 2, 3)))
        assertFalse(Share.offered(recording))
        assertFalse(Share.offered(AlbumEntry(listOf(AlbumPart(id1, Kinds.KEYFRAME, t, "/m/k.jpg", null, null, null, true)))))
        assertFalse(Share.offered(AlbumEntry(listOf(AlbumPart(id1, Kinds.VOICE, t, "/m/v.aac", null, null, null, true)))))
    }

    @Test
    fun aClipWithAPartGoneFromTheR1GetsNoKey() {
        // The album lists only parts whose file is still there: two of three left.
        assertFalse(Share.offered(clip(1, 3, total = 3)))
        assertFalse(Share.offered(clip(2, 3, total = 3)))
        assertFalse(Share.offered(clip(1, 2, total = 3)))
        // A part count not known (older rows): the parts there are the clip.
        assertTrue(Share.offered(clip(1, 2, total = null)))
    }

    @Test
    fun atTheTapEveryFileIsCheckedAgain() {
        val c = clip(1, 2, 3)
        assertTrue(Share.ready(c) { true })
        assertFalse(Share.ready(c) { it.id != id2 })
        assertTrue(Share.ready(photo()) { true })
        assertFalse(Share.ready(photo()) { false })
        assertFalse(Share.ready(recording) { true })
    }

    // ---------- what is sent ----------

    private val square = """{"ratio":"1:1","x":0.0,"y":0.125,"w":1.0,"h":0.75}"""
    private val wider = """{"ratio":"16:9","x":0.0,"y":0.2891,"w":1.0,"h":0.4219}"""

    @Test
    fun whatIsSentFollowsTheCropStoredNow() {
        // A photo: as it is without a stored crop, cropped with one.
        assertEquals(Share.Ref(Share.Variant.FILE, id1), Share.ref(Kinds.PHOTO, id1, null))
        assertEquals(Share.Ref(Share.Variant.FILE, id1), Share.ref(Kinds.PHOTO, id1, """{"ratio":"original"}"""))
        assertEquals(Share.Ref(Share.Variant.FILE, id1), Share.ref(Kinds.PHOTO, id1, "not json"))
        assertEquals(Share.Ref(Share.Variant.CROP, id1, Share.cropTag(square)), Share.ref(Kinds.PHOTO, id1, square))
        // A clip part: as filmed, also with a crop.
        assertEquals(Share.Ref(Share.Variant.FILE, id2), Share.ref(Kinds.VIDEO, id2, square))
        assertTrue(Share.clipSentUncropped(clip(1, 2, 3, crop = square)))
        assertFalse(Share.clipSentUncropped(clip(1)))
        assertFalse(Share.clipSentUncropped(photo(crop = square)))
    }

    @Test
    fun theOriginalOfACroppedPhotoIsNeverServed() {
        val file = Share.Ref(Share.Variant.FILE, id1)
        assertTrue(Share.serves(file, Kinds.PHOTO, null))
        assertTrue(Share.serves(file, Kinds.PHOTO, """{"ratio":"original"}"""))
        assertFalse(Share.serves(file, Kinds.PHOTO, square))
        assertFalse(Share.serves(file, Kinds.PHOTO, wider))
        // Clips go as filmed; nothing else is served at all.
        assertTrue(Share.serves(file, Kinds.VIDEO, square))
        assertTrue(Share.serves(file, Kinds.VIDEO, null))
        for (kind in listOf(Kinds.RECORDING, Kinds.KEYFRAME, Kinds.VOICE)) {
            assertFalse(kind, Share.serves(file, kind, null))
            assertFalse(kind, Share.serves(Share.Ref(Share.Variant.CROP, id1, Share.cropTag(square)), kind, square))
        }
        // A crop URI only for a photo that is cropped now.
        assertFalse(Share.serves(Share.Ref(Share.Variant.CROP, id1, Share.cropTag(square)), Kinds.PHOTO, null))
        assertFalse(Share.serves(Share.Ref(Share.Variant.CROP, id1, Share.cropTag(square)), Kinds.VIDEO, square))
        // Whatever is sent can be served, and only that.
        for (kind in listOf(Kinds.PHOTO, Kinds.VIDEO)) {
            for (stored in listOf(null, """{"ratio":"original"}""", square, wider)) {
                val sent = Share.ref(kind, id1, stored)
                assertTrue("$kind $stored", Share.serves(sent, kind, stored))
                val other = if (sent.variant == Share.Variant.FILE) Share.Ref(Share.Variant.CROP, id1, Share.cropTag(square)) else Share.Ref(Share.Variant.FILE, id1)
                if (!(kind == Kinds.VIDEO && other.variant == Share.Variant.FILE)) assertFalse("$kind $stored", Share.serves(other, kind, stored))
            }
        }
    }

    @Test
    fun aCropGrantDoesNotFollowALaterCrop() {
        val sent = Share.ref(Kinds.PHOTO, id1, square)
        assertTrue(Share.serves(sent, Kinds.PHOTO, square))
        // The owner widens the frame: the old URI is refused, the new crop has its own.
        assertFalse(Share.serves(sent, Kinds.PHOTO, wider))
        val again = Share.ref(Kinds.PHOTO, id1, wider)
        assertNotEquals(sent, again)
        assertTrue(Share.serves(again, Kinds.PHOTO, wider))
        // The tag: 12 hex digits of the SHA-256 of the stored JSON, so the same crop always has the same one.
        assertEquals(Share.TAG_LENGTH, Share.cropTag(square).length)
        assertTrue(Regex("[0-9a-f]{12}").matches(Share.cropTag(square)))
        assertEquals(Share.cropTag(square), Share.cropTag(String(square.toCharArray())))
        assertNotEquals(Share.cropTag(square), Share.cropTag(wider))
        // The cache file is named by item and crop, so an old render is never served for a new crop.
        assertEquals("$id1-${Share.cropTag(square)}.jpg", Share.cropFileName(id1, Share.cropTag(square)))
        assertNotEquals(Share.cropFileName(id1, Share.cropTag(square)), Share.cropFileName(id1, Share.cropTag(wider)))
    }

    @Test
    fun oneFileIsSendSeveralPartsAreSendMultiple() {
        assertFalse(Share.multiple(1))
        assertTrue(Share.multiple(2))
        assertTrue(Share.multiple(3))
        assertEquals("image/jpeg", Share.mime(video = false))
        assertEquals("video/mp4", Share.mime(video = true))
        assertEquals("com.tailscale.ipn", Share.TAILSCALE)
    }

    // ---------- names ----------

    @Test
    fun theReceiverSeesWhenItWasTakenNotAnId() {
        assertEquals("R1-20261221-111005.jpg", Share.fileName(t, 1, video = false, zone = zone))
        assertEquals("R1-20261221-111005.mp4", Share.fileName(t, 1, video = true, zone = zone))
        assertEquals("R1-20261221-111005-2.mp4", Share.fileName(t, 2, video = true, zone = zone))
        // The device's time zone, not UTC.
        assertEquals("R1-20261221-031005.jpg", Share.fileName(t, 1, video = false, zone = ZoneId.of("UTC")))
        assertEquals(listOf("R1-20261221-111005.jpg"), Share.names(photo(), zone))
        // A clip's parts all start from the first part's time.
        assertEquals(listOf("R1-20261221-111005.mp4", "R1-20261221-111005-2.mp4", "R1-20261221-111005-3.mp4"), Share.names(clip(1, 2, 3), zone))
        for (n in Share.names(clip(1, 2, 3), zone)) assertFalse(n, n.contains(id1) || n.contains(id2) || n.contains(id3))
    }

    // ---------- URI <-> id ----------

    @Test
    fun aUriNamesAnItemByItsIdAndACropByItsTag() {
        val tag = Share.cropTag(square)
        for (ref in listOf(Share.Ref(Share.Variant.FILE, id1), Share.Ref(Share.Variant.CROP, id2, tag))) {
            assertEquals(ref, Share.parse(Share.path(ref)))
        }
        assertEquals("/item/$id1", Share.path(Share.Ref(Share.Variant.FILE, id1)))
        assertEquals("/crop/$id1/$tag", Share.path(Share.Ref(Share.Variant.CROP, id1, tag)))
        assertEquals("dev.r1reborn.agent0.share", Share.authority("dev.r1reborn.agent0"))
    }

    @Test
    fun anythingElseIsRefused() {
        val bad = listOf(
            null, "", "/", "/item", "/item/", "/item/$id1/", "/item/$id1/x", "item/$id1", "//item/$id1", "/item//$id1",
            "/files/$id1", "/photo/$id1", "/ITEM/$id1", "/item/${id1.uppercase()}", "/item/$id1.jpg", "/item/../$id1",
            "/item/../../databases/agent0.db", "/item/..", "/crop/../item/$id1", "/item/$id1/../$id2", "/item/ $id1",
            "/item/${id1.replace("-", "")}", "/item/${id1.dropLast(1)}", "/item/${id1}0", "/item/$id1\n", "/item/%2e%2e",
            "/data/data/dev.r1reborn.agent0/files/media/photo/$id1.jpg", "/item/$id1?x=1", "/item/$id1#x",
            // A crop needs its tag, exactly: 12 lower-case hex digits, nothing after it; an item has none.
            "/crop/$id1", "/crop/$id1/", "/crop/$id1/0123456789a", "/crop/$id1/0123456789abc", "/crop/$id1/0123456789AB",
            "/crop/$id1/0123456789ag", "/crop/$id1/0123456789ab/", "/crop/$id1/0123456789ab/x", "/crop/$id1/0123456789ab.jpg",
            "/crop/$id1/../0123456789ab", "/crop//0123456789ab", "/crop/0123456789ab/$id1", "/item/$id1/0123456789ab",
            "/crop/${id1.uppercase()}/0123456789ab", "/crop/$id1-0123456789ab", "/crop/$id1/0123456789ab\n",
        )
        for (p in bad) assertNull("$p", Share.parse(p))
    }

    @Test
    fun aFileIsServedOnlyFromInsideItsFolder() {
        val media = "/data/user/0/dev.r1reborn.agent0/files/media"
        assertTrue(Share.inside("$media/photo/$id1.jpg", media))
        assertTrue(Share.inside("$media/video/$id1.mp4", "$media/"))
        assertFalse(Share.inside(media, media))
        assertFalse(Share.inside("$media/", media))
        assertFalse(Share.inside("${media}2/photo/$id1.jpg", media))
        assertFalse(Share.inside("/data/user/0/dev.r1reborn.agent0/databases/agent0.db", media))
        assertFalse(Share.inside("/x", ""))
    }

    // ---------- a crop as the album shows it ----------

    @Test
    fun aCropIsRenderedWithTheAlbumsFrameAndBoundedInSize() {
        val square = Crop(CropRatio.SQUARE, 0.0, 0.125, 1.0, 0.75)
        // An R1 photo (2448 x 3264, upright): scaled so the square is 2048 on its side.
        val p = Share.cropPlan(square, 2448, 3264)!!
        assertTrue(maxOf(p.width, p.height) <= Share.CROP_MAX_SIDE)
        assertTrue(abs(p.width - p.height) <= 1)
        assertTrue(p.width >= 2046)
        assertEquals(2048, p.targetW)
        assertTrue(p.targetW.toLong() * p.targetH <= Share.CROP_MAX_PIXELS)
        // The same frame as the album: CropGeometry.onScreen of the fitted crop.
        val b = CropGeometry.onScreen(CropGeometry.fitTo(square, 2448, 3264), Box(0, 0, p.targetW, p.targetH))
        assertEquals(listOf(b.left, b.top, b.right, b.bottom), listOf(p.left, p.top, p.right, p.bottom))
        // A small picture keeps its size; the rectangle stays inside it.
        val s = Share.cropPlan(Crop(CropRatio.PORTRAIT, 0.0, 0.0, 0.5625, 0.75), 480, 640)!!
        assertEquals(480 to 640, s.targetW to s.targetH)
        assertEquals(0, s.left)
        assertTrue(s.right <= 480 && s.bottom <= 640 && s.width > 0 && s.height > 0)
        assertTrue(abs(s.width.toDouble() / s.height - 9.0 / 16) < 0.01)
        // A huge picture is decoded from at most 8 MP.
        val h = Share.cropPlan(Crop(CropRatio.SQUARE, 0.0, 0.0, 0.1, 0.1), 8000, 8000)!!
        assertTrue(h.targetW.toLong() * h.targetH <= Share.CROP_MAX_PIXELS)
        // A crop made for another shape of the picture is re-placed as the album does.
        val wide = Share.cropPlan(Crop(CropRatio.LANDSCAPE, 0.0, 0.0, 1.0, 0.5625), 3264, 2448)!!
        assertTrue(abs(wide.width.toDouble() / wide.height - 16.0 / 9) < 0.01)
        // No crop, or no picture: nothing to render.
        assertNull(Share.cropPlan(Crop.NONE, 2448, 3264))
        assertNull(Share.cropPlan(square, 0, 0))
    }

    @Test
    fun theTextsAreInBothLanguages() {
        val zh = ResStrings.load("values-zh-rCN")
        val en = ResStrings.load("values")
        assertEquals("发送", zh.getValue("album_send").value)
        assertEquals("send", en.getValue("album_send").value)
        for (k in listOf("album_send", "share_title", "share_clip_uncropped", "share_failed", "share_no_app")) {
            assertTrue(k, zh.getValue(k).value.isNotBlank() && en.getValue(k).value.isNotBlank())
        }
        // Labels in lower case, as everywhere in English.
        for (k in listOf("album_send", "share_title")) assertEquals(k, en.getValue(k).value.lowercase(), en.getValue(k).value)
    }
}
