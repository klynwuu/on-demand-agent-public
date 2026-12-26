package dev.r1reborn.agent0.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneOffset

class TimelineTest {
    @get:Rule
    val tmp = TemporaryFolder()

    // ---------- photo offsets on the recording's own timeline ----------

    @Test
    fun offsetFollowsSamplesWritten() {
        val c = AudioClock(48_000)
        assertEquals(0, c.positionMs(1_000))
        c.onSamples(48_000 * 11 * 60 + 48_000 * 10, 700_000) // 11:10 of audio read by t=700 s
        assertEquals(670_000, c.positionMs(700_000))
        // 40 ms after the last read: extrapolated.
        assertEquals(670_040, c.positionMs(700_040))
    }

    @Test
    fun extrapolationIsCapped() {
        val c = AudioClock(48_000)
        c.onSamples(48_000, 10_000)
        assertEquals(1_000 + AudioClock.MAX_EXTRAPOLATE_MS, c.positionMs(60_000))
        // A moment before the last read never goes backwards past the written audio.
        assertEquals(1_000, c.positionMs(9_000))
    }

    @Test
    fun droppedSamplesDoNotShiftOffsets() {
        // The capture thread stalled for 2 s: wall time 12 s, audio 10 s. Offsets follow the audio file.
        val c = AudioClock(48_000)
        c.onSamples(480_000, 12_000)
        assertEquals(10_000, c.positionMs(12_000))
    }

    @Test
    fun samplesToMs() {
        assertEquals(1_000, AudioClock.samplesToMs(48_000, 48_000))
        assertEquals(21, AudioClock.samplesToMs(1_024, 48_000))
        assertEquals(2 * 3_600_000L, AudioClock.samplesToMs(48_000L * 7_200, 48_000))
    }

    // ---------- time formats ----------

    @Test
    fun rfc3339HasMillisAndOffset() {
        val ms = 1_797_402_725_120L // 2026-12-16T06:32:05.120Z
        assertEquals("2026-12-16T14:32:05.120+08:00", Timefmt.rfc3339(ms, ZoneOffset.ofHours(8)))
        assertEquals("2026-12-16T06:32:05.120Z", Timefmt.rfc3339(ms, ZoneOffset.UTC))
        assertEquals(ms, Timefmt.parseEpochMs("2026-12-16T14:32:05.120+08:00"))
        assertEquals(ms, Timefmt.parseEpochMs(Timefmt.rfc3339(ms)))
        assertNull(Timefmt.parseEpochMs("yesterday"))
        assertNull(Timefmt.parseEpochMs(null))
    }

    @Test
    fun clockText() {
        assertEquals("00:00", Timefmt.clock(0))
        assertEquals("00:00", Timefmt.clock(-5))
        assertEquals("11:10", Timefmt.clock(670_000))
        assertEquals("59:59", Timefmt.clock(3_599_999))
        assertEquals("1:00:00", Timefmt.clock(3_600_000))
        assertEquals("44:40", Timefmt.clock(2_680_000))
    }

    // ---------- video parts share one 30 s budget ----------

    @Test
    fun partsShareTheBudget() {
        val b = VideoBudget(30_000)
        assertEquals(30_000, b.remainingMs(0))
        assertEquals(18_000, b.remainingMs(12_000))
        b.closePart(12_000)
        assertEquals(12_000, b.totalMs(0))
        assertEquals(18_000, b.remainingMs(0))
        b.closePart(17_500)
        assertEquals(500, b.remainingMs(0))
        assertFalse(b.canStartPart())
        assertEquals(0, b.remainingMs(9_999))
        assertEquals(29_500, b.usedClosedMs)
    }

    @Test
    fun newPartNeedsASecond() {
        val b = VideoBudget(30_000)
        b.closePart(29_000)
        assertTrue(b.canStartPart())
        b.closePart(1)
        assertFalse(b.canStartPart())
    }

    // ---------- key frames ----------

    @Test
    fun threeKeyframesSpreadOverOnePart() {
        val p = KeyframePlan.picks(listOf(30_000))
        assertEquals(listOf(KeyframePlan.Pick(0, 5_000), KeyframePlan.Pick(0, 15_000), KeyframePlan.Pick(0, 25_000)), p)
    }

    @Test
    fun keyframesMapToTheRightPart() {
        // Parts of 12 s and 18 s: picks at 5, 15, 25 s of the group.
        val p = KeyframePlan.picks(listOf(12_000, 18_000))
        assertEquals(listOf(KeyframePlan.Pick(0, 5_000), KeyframePlan.Pick(1, 3_000), KeyframePlan.Pick(1, 13_000)), p)
    }

    @Test
    fun tinyPartsAreSkipped() {
        val p = KeyframePlan.picks(listOf(300, 6_000, 200))
        assertEquals(3, p.size)
        assertTrue(p.all { it.partIndex == 1 })
        assertEquals(listOf(1_000L, 3_000L, 5_000L), p.map { it.atMs })
    }

    @Test
    fun noKeyframesForNothing() {
        assertTrue(KeyframePlan.picks(emptyList()).isEmpty())
        assertTrue(KeyframePlan.picks(listOf(100)).isEmpty())
        assertTrue(KeyframePlan.picks(listOf(5_000), count = 0).isEmpty())
    }

    // ---------- ADTS files survive a crash ----------

    private fun writeFrames(f: File, payloads: List<Int>) {
        f.outputStream().use { out ->
            for (n in payloads) {
                out.write(Adts.header(n))
                out.write(ByteArray(n) { 0x11 })
            }
        }
    }

    @Test
    fun headerRoundTrip() {
        val h = Adts.header(200)
        assertEquals(7, h.size)
        assertEquals(0xFF, h[0].toInt() and 0xFF)
        assertEquals(0xF1, h[1].toInt() and 0xFF)
        assertEquals(207, Adts.frameLength(h))
        // 48 kHz is index 3, AAC LC profile 1, mono.
        assertEquals(3, (h[2].toInt() shr 2) and 0x0F)
        assertEquals(1, (h[2].toInt() shr 6) and 0x03)
        assertEquals(1, ((h[2].toInt() and 1) shl 2) or ((h[3].toInt() shr 6) and 3))
        assertEquals(-1, Adts.frameLength(byteArrayOf(0, 1, 2, 3, 4, 5, 6)))
    }

    @Test
    fun scanCountsFramesAndDuration() {
        val f = tmp.newFile("a.aac")
        writeFrames(f, List(47) { 160 }) // 47 frames of 1024 samples at 48 kHz ≈ 1002 ms
        val s = Adts.scan(f)
        assertEquals(47, s.frames)
        assertEquals(f.length(), s.validBytes)
        assertEquals(48_000, s.sampleRate)
        assertEquals(1_002, s.durationMs)
    }

    @Test
    fun repairCutsATornLastFrame() {
        val f = tmp.newFile("b.aac")
        writeFrames(f, List(10) { 100 })
        val good = f.length()
        f.appendBytes(Adts.header(300) + ByteArray(120)) // crash in the middle of frame 11
        val s = Adts.repair(f)
        assertEquals(10, s.frames)
        assertEquals(good, f.length())
        assertEquals(good, s.validBytes)
    }

    @Test
    fun repairOfGarbageKeepsNothing() {
        val f = tmp.newFile("c.aac")
        f.writeBytes(ByteArray(50) { 3 })
        assertEquals(0, Adts.repair(f).frames)
        assertEquals(0, f.length())
        assertEquals(0, Adts.scan(File(tmp.root, "missing.aac")).frames)
    }
}
