package dev.r1reborn.agent0.core

import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlbumTest {
    private fun part(
        id: String, kind: String = Kinds.PHOTO, at: Long = 0, group: String? = null, part: Int? = null,
        ms: Long? = null, uploaded: Boolean = true,
    ) = AlbumPart(id, kind, at, "/media/$id", ms, group, part, uploaded)

    // ---------- what the album lists ----------

    @Test
    fun newestFirstPhotosClipsAndRecordingsButNoKeyFramesOrVoice() {
        val list = Album.group(
            listOf(
                part("p1", at = 100), part("rec", Kinds.RECORDING, at = 500), part("k", Kinds.KEYFRAME, at = 400),
                part("v", Kinds.VOICE, at = 450), part("p2", at = 300), part("c1", Kinds.VIDEO, at = 200, group = "g", part = 1),
            ),
        )
        // 0.5.0: recordings are listed with the photos and clips (spec 0.5.0 section 4).
        assertEquals(listOf("rec", "p2", "c1", "p1"), list.map { it.id })
        assertTrue(list[0].isRecording)
        assertFalse(list[0].isClip)
        assertTrue(list[2].isClip)
        assertFalse(list[1].isClip)
        assertFalse(list[1].isRecording)
    }

    @Test
    fun partsOfAClipAreOneSquareInPartOrder() {
        // The database hands them newest first.
        val list = Album.group(
            listOf(
                part("b", Kinds.VIDEO, at = 20_000, group = "g", part = 2, ms = 9_000),
                part("photo", at = 15_000),
                part("a", Kinds.VIDEO, at = 10_000, group = "g", part = 1, ms = 4_000),
                part("x", Kinds.VIDEO, at = 1_000, group = "h", part = 1, ms = 30_000),
            ),
        )
        assertEquals(listOf("photo", "a", "x"), list.map { it.id })
        val clip = list[1]
        assertEquals(listOf("a", "b"), clip.parts.map { it.id })
        assertEquals(13_000L, clip.durationMs)
        assertEquals(10_000L, clip.createdMs)
        assertEquals(30_000L, list[2].durationMs)
    }

    @Test
    fun aClipIsUploadedOnlyWhenEveryPartIs() {
        val half = Album.group(
            listOf(
                part("a", Kinds.VIDEO, group = "g", part = 1, uploaded = true),
                part("b", Kinds.VIDEO, group = "g", part = 2, uploaded = false),
            ),
        ).single()
        assertFalse(half.uploaded)
        assertTrue(Album.group(listOf(part("p"))).single().uploaded)
        // A clip without a group (older data) is still one square of its own.
        assertEquals(listOf("lone"), Album.group(listOf(part("lone", Kinds.VIDEO, ms = 5_000))).map { it.id })
    }

    @Test
    fun deletingByHandNeedsTheMacToHaveEveryPart() {
        assertTrue(Album.mayDelete(listOf(UpStep.DONE)))
        assertTrue(Album.mayDelete(listOf(UpStep.DONE, UpStep.DONE)))
        assertFalse(Album.mayDelete(listOf(UpStep.DONE, UpStep.UPLOAD)))
        for (s in listOf(UpStep.REGISTER, UpStep.UPLOAD, UpStep.COMPLETE, UpStep.FAILED)) assertFalse(Album.mayDelete(listOf(s)))
        assertFalse(Album.mayDelete(listOf(UpStep.DONE, null)))
        assertFalse(Album.mayDelete(emptyList()))
    }

    @Test
    fun viewerLine() {
        val zone = ZoneId.of("Asia/Shanghai")
        val at = LocalDateTime.of(2026, 12, 17, 9, 5).atZone(zone).toInstant().toEpochMilli()
        val now = LocalDateTime.of(2026, 12, 31, 23, 0).atZone(zone).toInstant().toEpochMilli()
        assertEquals("12-17 09:05", Album.whenText(at, now, zone))
        val nextYear = LocalDateTime.of(2027, 1, 2, 8, 0).atZone(zone).toInstant().toEpochMilli()
        assertEquals("2026-12-17 09:05", Album.whenText(at, nextYear, zone))
        assertEquals("3/27", Album.position(2, 27))
        // A recording's square (0.5.0): day and time on two lines, so a year still fits.
        assertEquals("12-17" to "09:05", Album.whenLines(at, now, zone))
        assertEquals("2026-12-17" to "09:05", Album.whenLines(at, nextYear, zone))
    }

    // ---------- wheel ----------

    @Test
    fun viewerStepsOverRecordings() {
        // photo, recording, recording, clip, recording
        val v = listOf(true, false, false, true, false)
        assertEquals(3, AlbumNav.stepViewable(0, 1, v))
        assertEquals(3, AlbumNav.stepViewable(3, 1, v))
        assertEquals(0, AlbumNav.stepViewable(3, -1, v))
        assertEquals(0, AlbumNav.stepViewable(0, -1, v))
        assertEquals(3, AlbumNav.nearestViewable(1, v))
        assertEquals(3, AlbumNav.nearestViewable(4, v))
        assertEquals(0, AlbumNav.nearestViewable(0, v))
        assertEquals(-1, AlbumNav.nearestViewable(0, listOf(false, false)))
        assertEquals(-1, AlbumNav.nearestViewable(0, emptyList()))
    }

    @Test
    fun wheelStepsOneSquareAndStopsAtTheEnds() {
        assertEquals(1, AlbumNav.step(0, 1, 5))
        assertEquals(0, AlbumNav.step(0, -1, 5))
        assertEquals(4, AlbumNav.step(4, 1, 5))
        assertEquals(3, AlbumNav.step(4, -1, 5))
        assertEquals(0, AlbumNav.step(0, 1, 1))
        assertEquals(0, AlbumNav.step(3, 1, 0))
        var i = 0
        repeat(300) { i = AlbumNav.step(i, 1, 200) }
        assertEquals(199, i)
    }

    @Test
    fun selectionFollowsItsEntryWhenTheListChanges() {
        assertEquals(2, AlbumNav.reselect(listOf("new", "a", "b"), "b", 1))
        // Deleted: the one now in its place, or the last.
        assertEquals(1, AlbumNav.reselect(listOf("a", "c"), "b", 1))
        assertEquals(1, AlbumNav.reselect(listOf("a", "c"), "z", 7))
        assertEquals(0, AlbumNav.reselect(emptyList(), "a", 3))
        assertEquals(0, AlbumNav.reselect(listOf("a"), null, 0))
    }

    @Test
    fun gridJumpsOnlyAsFarAsNeeded() {
        // View 8..1100, squares 150 high.
        assertEquals(0, AlbumNav.scrollToShow(8, 158, 8, 1100))
        assertEquals(0, AlbumNav.scrollToShow(950, 1100, 8, 1100))
        assertEquals(58, AlbumNav.scrollToShow(1008, 1158, 8, 1100))
        assertEquals(-142, AlbumNav.scrollToShow(-134, 16, 8, 1100))
        // Taller than the view: its top is kept in view.
        assertEquals(92, AlbumNav.scrollToShow(100, 1300, 8, 1100))
    }

    @Test
    fun picturesFitTheScreenUpright() {
        assertEquals(480 to 640, AlbumNav.fit(2448, 3264, 480, 640))
        assertEquals(480 to 360, AlbumNav.fit(3264, 2448, 480, 640))
        assertEquals(480 to 270, AlbumNav.fit(1920, 1080, 480, 640))
        // Smaller ones are not enlarged when decoding, but a clip's surface is.
        assertEquals(320 to 240, AlbumNav.fit(320, 240, 480, 640))
        assertEquals(480 to 360, AlbumNav.fit(320, 240, 480, 640, enlarge = true))
        assertEquals(0 to 0, AlbumNav.fit(0, 240, 480, 640))
    }

    // ---------- clip volume ----------

    @Test
    fun twelveStepsOverTheR1sRange() {
        // The R1's music stream: 0..25.
        val up = generateSequence(0) { v -> ClipVolume.step(v, 1, 25).takeIf { it != v } }.toList()
        assertEquals(listOf(0, 2, 4, 6, 8, 10, 13, 15, 17, 19, 21, 23, 25), up)
        val down = generateSequence(25) { v -> ClipVolume.step(v, -1, 25).takeIf { it != v } }.toList()
        assertEquals(up.reversed(), down)
        // Stays at the ends.
        assertEquals(25, ClipVolume.step(25, 1, 25))
        assertEquals(0, ClipVolume.step(0, -1, 25))
    }

    @Test
    fun aLevelSetElsewhereMovesToTheNextStep() {
        assertEquals(13, ClipVolume.step(11, 1, 25))
        assertEquals(10, ClipVolume.step(11, -1, 25))
        assertEquals(2, ClipVolume.step(1, 1, 25))
        assertEquals(0, ClipVolume.step(1, -1, 25))
        assertEquals(25, ClipVolume.step(24, 1, 25))
        // Out of range is read as the nearest end.
        assertEquals(25, ClipVolume.step(40, 1, 25))
        assertEquals(2, ClipVolume.step(-3, 1, 25))
    }

    @Test
    fun otherRangesStillReachZeroAndMax() {
        for (max in listOf(1, 7, 15, 25, 100, 160)) {
            var v = 0
            var n = 0
            while (v < max) {
                val next = ClipVolume.step(v, 1, max)
                assertTrue("step up from $v of $max", next > v)
                v = next
                n++
            }
            assertEquals(max, v)
            assertTrue("$n steps for $max", n <= ClipVolume.STEPS)
            if (max >= ClipVolume.STEPS) assertEquals(ClipVolume.STEPS, n)
            while (v > 0) v = ClipVolume.step(v, -1, max)
            assertEquals(0, v)
        }
        // No stream to control.
        assertEquals(0, ClipVolume.step(3, 1, 0))
        assertEquals(0, ClipVolume.atFraction(1f, 0))
        assertEquals(0, ClipVolume.lit(3, 0))
    }

    @Test
    fun theBarSetsTheLevelDirectly() {
        assertEquals(0, ClipVolume.atFraction(0f, 25))
        assertEquals(0, ClipVolume.atFraction(0.03f, 25))
        assertEquals(13, ClipVolume.atFraction(0.5f, 25))
        assertEquals(25, ClipVolume.atFraction(0.97f, 25))
        assertEquals(25, ClipVolume.atFraction(1f, 25))
        // Dragged past either end.
        assertEquals(0, ClipVolume.atFraction(-0.4f, 25))
        assertEquals(25, ClipVolume.atFraction(1.6f, 25))
        assertEquals(0, ClipVolume.atFraction(Float.NaN, 25))
    }

    @Test
    fun theBarLightsOneBlockPerStep() {
        val levels = (0..ClipVolume.STEPS).map { ClipVolume.level(it, 25) }
        assertEquals((0..ClipVolume.STEPS).toList(), levels.map { ClipVolume.lit(it, 25) })
        // Any sound lights a block; only the maximum lights all of them.
        assertEquals(1, ClipVolume.lit(1, 25))
        assertEquals(ClipVolume.STEPS - 1, ClipVolume.lit(24, 25))
        assertEquals(0, ClipVolume.percent(0, 25))
        assertEquals(52, ClipVolume.percent(13, 25))
        assertEquals(100, ClipVolume.percent(25, 25))
    }
}
