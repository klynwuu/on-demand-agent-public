package dev.r1reborn.agent0.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardsTest {
    private fun retry(ms: Long) = RestartPolicy.Decision.Retry(ms)

    // ---------- restart policy ----------

    @Test
    fun firstFileDyingAfterALongRunRestartsAtOnce() {
        val p = RestartPolicy()
        p.onStarted(byRestart = false)
        assertEquals(retry(0), p.onDied(ranMs = 40 * 60_000L))
        assertEquals(0, p.failures)
    }

    @Test
    fun firstFileDyingQuicklyIsNotARestartFailure() {
        val p = RestartPolicy()
        p.onStarted(byRestart = false)
        assertEquals(retry(0), p.onDied(ranMs = 2_000))
        assertEquals(0, p.failures)
    }

    @Test
    fun threeFailedOpensInARowGiveUp() {
        val p = RestartPolicy()
        p.onStarted(byRestart = false)
        assertEquals(retry(0), p.onDied(60_000))
        assertEquals(retry(1_000), p.onStartFailed())
        assertEquals(retry(3_000), p.onStartFailed())
        assertEquals(RestartPolicy.Decision.GiveUp, p.onStartFailed())
        assertEquals(3, p.failures)
    }

    @Test
    fun restartsThatDieAtOnceCountAsFailures() {
        val p = RestartPolicy()
        p.onStarted(false)
        p.onDied(60_000)
        p.onStarted(true)
        assertEquals(retry(1_000), p.onDied(1_500))
        p.onStarted(true)
        assertEquals(retry(3_000), p.onDied(800))
        p.onStarted(true)
        assertEquals(RestartPolicy.Decision.GiveUp, p.onDied(300))
    }

    @Test
    fun aRestartThatRanWellClearsTheCount() {
        val p = RestartPolicy()
        p.onStarted(false)
        p.onDied(60_000)
        p.onStartFailed()
        p.onStartFailed()
        assertEquals(2, p.failures)
        p.onStarted(true)
        assertEquals(retry(0), p.onDied(p.healthyRunMs))
        assertEquals(0, p.failures)
        // So two more bad opens later on are not the end yet.
        assertEquals(retry(1_000), p.onStartFailed())
        assertEquals(retry(3_000), p.onStartFailed())
    }

    @Test
    fun mixedFailuresInARowAddUp() {
        val p = RestartPolicy()
        p.onStarted(false)
        p.onDied(60_000)
        p.onStartFailed()
        p.onStarted(true)
        p.onDied(2_000)
        assertEquals(RestartPolicy.Decision.GiveUp, p.onStartFailed())
    }

    // ---------- stall watch ----------

    @Test
    fun stallIsDeclaredOnlyAfterTheTimeout() {
        val w = StallWatch(5_000)
        assertFalse(w.stalled(nowMs = 10_000, lastSampleMs = 10_000))
        assertFalse(w.stalled(nowMs = 15_000, lastSampleMs = 10_000))
        assertTrue(w.stalled(nowMs = 15_001, lastSampleMs = 10_000))
    }

    @Test
    fun freshSamplesKeepTheWatchQuiet() {
        val w = StallWatch(5_000)
        var last = 0L
        for (t in 0L..60_000L step 40) {
            last = t
            assertFalse(w.stalled(t, last))
        }
        assertTrue(w.stalled(last + 5_001, last))
    }

    // ---------- space ----------

    @Test
    fun recordingNeedsTheLargeFloorAndAClipItsLength() {
        val mb = SpaceRule.MB
        assertFalse(SpaceRule.canStartRecording(199 * mb))
        assertTrue(SpaceRule.canStartRecording(200 * mb))
        // A clip: room for its chosen length (about 75 MB for 2 minutes) plus the photo floor.
        assertFalse(SpaceRule.canStartVideo(100 * mb, 120_000))
        assertTrue(SpaceRule.canStartVideo(160 * mb, 120_000))
        assertFalse(SpaceRule.canStartVideo(70 * mb, 15_000))
        assertTrue(SpaceRule.canStartVideo(90 * mb, 15_000))
        assertTrue(SpaceRule.videoNeeds(45_000) < SpaceRule.videoNeeds(120_000))
        assertTrue(SpaceRule.canStartVideo(5_000 * mb, 120_000))
    }

    @Test
    fun photosAndVoiceNeedLess() {
        val mb = SpaceRule.MB
        assertTrue(SpaceRule.canTakePhoto(100 * mb))
        assertTrue(SpaceRule.canStartVoice(64 * mb))
        assertFalse(SpaceRule.canTakePhoto(63 * mb))
    }

    @Test
    fun runningRecordingStopsBeforeTheDiskIsFull() {
        val mb = SpaceRule.MB
        assertFalse(SpaceRule.mustStopRecording(200 * mb))
        assertFalse(SpaceRule.mustStopRecording(64 * mb))
        assertTrue(SpaceRule.mustStopRecording(63 * mb))
        assertTrue(SpaceRule.mustStopRecording(0))
        // The stop floor is below the start floor, so a recording that just started does not stop at once.
        assertTrue(SpaceRule.STOP_RECORDING < SpaceRule.START_LONG)
    }

    @Test
    fun megabytesForMessages() {
        assertEquals("150 MB", SpaceRule.megabytes(150 * SpaceRule.MB + 123))
        assertEquals("0 MB", SpaceRule.megabytes(-5))
    }

    // ---------- length limit and titles ----------

    @Test
    fun recordingLimitIsSixHours() {
        assertFalse(RecordingLimit.reached(6 * 3_600_000L - 1))
        assertTrue(RecordingLimit.reached(6 * 3_600_000L))
        assertTrue(RecordingLimit.reached(90_000, maxMs = 90_000))
    }

    @Test
    fun continuationTitlesSayWhichPart() {
        val zh = ResStrings.zh
        assertEquals("录音 12:34", SegmentTitle.of(zh, 1, (12 * 60 + 34) * 1000L))
        assertEquals("录音（续 2）05:00", SegmentTitle.of(zh, 2, 5 * 60_000L))
        assertEquals("录音（已恢复）00:10", SegmentTitle.of(zh, 1, 10_000, recovered = true))
        assertEquals("录音（续 3，已恢复）00:10", SegmentTitle.of(zh, 3, 10_000, recovered = true))
    }

    @Test
    fun continuationTitlesInEnglish() {
        val en = ResStrings.en
        assertEquals("recording 12:34", SegmentTitle.of(en, 1, (12 * 60 + 34) * 1000L))
        assertEquals("recording (part 2) 05:00", SegmentTitle.of(en, 2, 5 * 60_000L))
        assertEquals("recording (recovered) 00:10", SegmentTitle.of(en, 1, 10_000, recovered = true))
        assertEquals("recording (part 3, recovered) 00:10", SegmentTitle.of(en, 3, 10_000, recovered = true))
    }

    @Test
    fun titlesWhileCapturingHaveNoDuration() {
        assertEquals("录音", SegmentTitle.capturing(ResStrings.zh, 1))
        assertEquals("录音（续 2）", SegmentTitle.capturing(ResStrings.zh, 2))
        assertEquals("recording", SegmentTitle.capturing(ResStrings.en, 1))
        assertEquals("recording (part 4)", SegmentTitle.capturing(ResStrings.en, 4))
    }

    @Test
    fun recoveryReadsThePartInEitherLanguage() {
        val both = ResStrings.both
        // Titles written by 0.1.x (Chinese only, before the language switch existed).
        assertEquals(2, SegmentTitle.partOf("录音（续 2）05:00", both))
        assertEquals(3, SegmentTitle.partOf("录音（续 3，已恢复）00:10", both))
        assertEquals(12, SegmentTitle.partOf("录音（续 12）", both))
        // Titles written in English, finished, recovered and still capturing.
        assertEquals(2, SegmentTitle.partOf("recording (part 2) 05:00", both))
        assertEquals(3, SegmentTitle.partOf("recording (part 3, recovered) 00:10", both))
        assertEquals(4, SegmentTitle.partOf("recording (part 4)", both))
        // No part named: the first part.
        assertEquals(1, SegmentTitle.partOf("录音 12:34", both))
        assertEquals(1, SegmentTitle.partOf("recording 12:34", both))
        assertEquals(1, SegmentTitle.partOf("录音（已恢复）00:10", both))
        assertEquals(1, SegmentTitle.partOf(null, both))
        // Round trip in both languages, whatever the language at recovery time.
        for (w in both) for (n in 1..5) {
            assertEquals(n, SegmentTitle.partOf(SegmentTitle.capturing(w, n), both))
            assertEquals(n, SegmentTitle.partOf(SegmentTitle.of(w, n, 61_000, recovered = n % 2 == 0), both))
        }
    }

    // ---------- lens ----------

    @Test
    fun simulatedArmOnlyWhenThisIsNotAnR1() {
        assertEquals(LensRule.Motor.REAL, LensRule.motor(isR1 = true, nodeReachable = true))
        assertEquals(LensRule.Motor.NONE, LensRule.motor(isR1 = true, nodeReachable = false))
        assertEquals(LensRule.Motor.FAKE, LensRule.motor(isR1 = false, nodeReachable = false))
        assertEquals(LensRule.Motor.REAL, LensRule.motor(isR1 = false, nodeReachable = true))
    }

    @Test
    fun failedMoveNeverShootsAndParksAgain() {
        assertEquals(LensRule.AfterMove(shoot = true, parkAgain = false), LensRule.afterMove(moved = true, targetIsParked = false))
        assertEquals(LensRule.AfterMove(shoot = false, parkAgain = true), LensRule.afterMove(moved = false, targetIsParked = false))
        // Parking itself failed: nothing more to try.
        assertEquals(LensRule.AfterMove(shoot = false, parkAgain = false), LensRule.afterMove(moved = false, targetIsParked = true))
    }
}
