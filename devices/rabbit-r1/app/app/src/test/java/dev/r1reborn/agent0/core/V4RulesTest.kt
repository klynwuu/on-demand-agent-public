package dev.r1reborn.agent0.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The decisions of 0.4.0: hold, pause, discard, the photo key's taps, the finder, crops, clip length, speech. */
class V4RulesTest {
    // ---------- hold ----------

    @Test
    fun holdLastsWhileRecordingThenTenSecondsAfterAStop() {
        val b = HoldBook()
        b.begin("r1")
        assertEquals(HoldRule.WHILE_RECORDING, b.untilFor("r1"))
        assertEquals(HoldBook.State.RECORDING, b.state("r1", 5_000))
        assertEquals(setOf("r1"), b.held(5_000))
        assertTrue(b.graceEnds(5_000).isEmpty())

        assertEquals(15_000L, b.stop("r1", HoldRule.Stop.ASKED, 5_000))
        assertEquals(HoldBook.State.GRACE, b.state("r1", 14_999))
        assertEquals(10, HoldRule.secondsLeft(15_000, 5_000))
        assertEquals(1, HoldRule.secondsLeft(15_000, 14_001))
        assertEquals(0, HoldRule.secondsLeft(15_000, 15_000))
        assertEquals(listOf(15_000L), b.graceEnds(6_000))
        assertEquals(HoldBook.State.SENDING, b.state("r1", 15_000))
        assertTrue(b.held(15_000).isEmpty())
        // Stopping twice does not start a new grace.
        assertEquals(15_000L, b.stop("r1", HoldRule.Stop.ASKED, 9_000))
    }

    @Test
    fun automaticStopsAreSentAtOnceAndAPauseTimeoutGetsTheGrace() {
        val b = HoldBook()
        b.begin("a")
        assertEquals(HoldRule.NONE, b.stop("a", HoldRule.Stop.AUTOMATIC, 1_000))
        assertEquals(HoldBook.State.SENDING, b.state("a", 1_000))
        b.begin("p")
        assertEquals(31_000L, b.stop("p", HoldRule.Stop.PAUSE_TIMEOUT, 21_000))
        // A group this process never saw (recovered after a crash) is not held.
        assertEquals(HoldRule.NONE, b.untilFor("old"))
        assertNull(b.state("old", 0))
        assertEquals(HoldRule.NONE, b.stop("old", HoldRule.Stop.ASKED, 0))
    }

    @Test
    fun sendNowLetsGoAndDiscardOnlyWorksWhileHeld() {
        val b = HoldBook()
        b.begin("r")
        b.stop("r", HoldRule.Stop.ASKED, 0)
        assertTrue(b.sendNow("r", 2_000))
        assertFalse(b.sendNow("r", 2_001))
        assertFalse("sent: nothing deleted any more", b.discard("r", 2_002))

        b.begin("s")
        b.stop("s", HoldRule.Stop.ASKED, 0)
        assertFalse("grace over", b.discard("s", 10_000))
        assertEquals(HoldBook.State.SENDING, b.state("s", 0))

        b.begin("t")
        assertTrue("while recording", b.discard("t", 0))
        assertEquals(HoldBook.State.DISCARDED, b.state("t", 99_999))
        assertTrue("held until its rows are gone", "t" in b.held(99_999))
        assertFalse(b.sendNow("t", 1))
        assertTrue(b.discard("t", 5))

        b.begin("u")
        b.stop("u", HoldRule.Stop.ASKED, 0)
        assertTrue("within the grace", b.discard("u", 9_999))
    }

    @Test
    fun theUploaderClaimsAGroupSoALateDiscardIsRefused() {
        val b = HoldBook()
        b.begin("r")
        b.stop("r", HoldRule.Stop.ASKED, 0)
        assertFalse(b.claim("r", 9_000))
        assertTrue(b.claim("r", 10_000))
        assertFalse(b.discard("r", 10_001))
        assertTrue("rows of unknown groups go normally", b.claim("x", 0))
        b.begin("d")
        b.discard("d", 0)
        assertFalse(b.claim("d", Long.MAX_VALUE - 1))
    }

    @Test
    fun theUploaderWakesWhenTheFirstGraceEnds() {
        assertEquals(4_000L, HoldRule.wakeInMs(listOf(HoldRule.WHILE_RECORDING, 9_000L, 5_000L), 1_000))
        assertNull(HoldRule.wakeInMs(listOf(HoldRule.WHILE_RECORDING), 1_000))
        assertNull(HoldRule.wakeInMs(listOf(500L), 1_000))
    }

    // ---------- pause ----------

    @Test
    fun pausedTimeIsNotCounted() {
        val c = PauseClock()
        c.start(1_000)
        assertEquals(4_000L, c.activeMs(5_000))
        assertTrue(c.pause(5_000))
        assertFalse(c.pause(6_000))
        assertEquals(4_000L, c.activeMs(65_000))
        assertEquals(60_000L, c.pausedForMs(65_000))
        assertTrue(c.resume(65_000))
        assertFalse(c.resume(66_000))
        assertEquals(6_000L, c.activeMs(67_000))
        assertEquals(0L, c.pausedForMs(67_000))
        c.pause(70_000)
        c.resume(80_000)
        assertEquals(19_000L, c.activeMs(90_000))
    }

    @Test
    fun aPauseOfThirtyMinutesEndsTheRecording() {
        val c = PauseClock()
        c.start(0)
        assertNull(c.timeoutAt())
        c.pause(10_000)
        assertEquals(10_000 + 30 * 60_000L, c.timeoutAt())
        assertFalse(c.timedOut(10_000 + 30 * 60_000L - 1))
        assertTrue(c.timedOut(10_000 + 30 * 60_000L))
        c.resume(20_000)
        assertFalse(c.timedOut(Long.MAX_VALUE / 2))
    }

    // ---------- discard ----------

    @Test
    fun discardNeedsASecondTapWithinThreeSeconds() {
        val t = TwoTapConfirm()
        assertFalse(t.tap(1_000))
        assertTrue(t.armed(3_999))
        assertTrue(t.tap(3_999))
        assertFalse(t.armed(4_000))
        assertFalse(t.tap(10_000))
        assertFalse("too late: arms again", t.tap(13_000))
        assertTrue(t.tap(13_100))
        t.tap(20_000)
        t.disarm()
        assertFalse(t.tap(20_100))
    }

    // ---------- photo key ----------

    @Test
    fun oneTapIsDecidedAfterTheWindowTwoAtOnce() {
        val s = VirtualScheduler()
        val got = mutableListOf<Pair<Int, Long>>()
        val c = TapCounter(s, { got += it to s.now })
        c.tap()
        assertTrue(c.waiting)
        s.advance(349)
        assertTrue(got.isEmpty())
        s.advance(1)
        assertEquals(listOf(1 to 350L), got)
        assertFalse(c.waiting)

        got.clear()
        s.advance(1_000)
        c.tap()
        s.advance(200)
        c.tap()
        assertEquals(listOf(2 to 1_550L), got)
        assertEquals(0, s.pending)

        got.clear()
        c.tap()
        s.advance(400)
        c.tap()
        s.advance(400)
        assertEquals("two slow taps are two photos", listOf(1, 1), got.map { it.first })

        got.clear()
        c.tap()
        c.cancel()
        s.advance(1_000)
        assertTrue(got.isEmpty())
    }

    // ---------- finder ----------

    @Test
    fun aThreeByFourPictureFillsTheR1Screen() {
        assertEquals(Box(0, 0, 480, 640), Finder.fit(1080, 1440, 480, 640))
        assertEquals(Box(0, 0, 480, 640), Finder.fit(2448, 3264, 480, 640))
        // The old 9:16 clips: black at the sides, nothing shown that is not recorded.
        assertEquals(Box(60, 0, 360, 640), Finder.fit(1080, 1920, 480, 640))
        assertEquals(Box(0, 0, 0, 0), Finder.fit(0, 10, 480, 640))
    }

    @Test
    fun guideFramesAreSquareAndNineBySixteen() {
        val pic = Box(0, 0, 480, 640)
        assertEquals(Box(0, 80, 480, 480), Finder.guide(CropRatio.SQUARE, pic))
        assertEquals(Box(60, 0, 360, 640), Finder.guide(CropRatio.PORTRAIT, pic))
        assertEquals(Box(60, 0, 360, 640), Finder.guide(CropRatio.PORTRAIT, Finder.fit(1080, 1920, 480, 640)))
    }

    @Test
    fun theSizeLineComesFromTheRealSize() {
        assertEquals("3:4 · 2448×3264", Finder.label(2448, 3264))
        assertEquals("3:4 · 1080×1440", Finder.label(1080, 1440))
        assertEquals("9:16 · 1080×1920", Finder.label(1080, 1920))
        assertEquals("3:4 · 1392×1856", Finder.label(1392, 1856))
        assertEquals("3:4 · 768×1024", Finder.label(768, 1024))
        assertEquals("9:16 · 720×1280", Finder.label(720, 1280))
        assertEquals("11:9 · 176×144", Finder.label(176, 144))
        assertEquals(1080 to 1440, Finder.upright(1440, 1080, 90))
        assertEquals(1080 to 1440, Finder.upright(1440, 1080, 270))
        assertEquals(1440 to 1080, Finder.upright(1440, 1080, 0))
        assertEquals(1080 to 1440, Finder.upright(1440, 1080, -90))
    }

    // ---------- crop ----------

    @Test
    fun largestFramesOfAThreeByFourPicture() {
        assertEquals(Crop(CropRatio.SQUARE, 0.0, 0.125, 1.0, 0.75), CropGeometry.largest(CropRatio.SQUARE, 2448, 3264))
        assertEquals(Crop(CropRatio.PORTRAIT, 0.125, 0.0, 0.75, 1.0), CropGeometry.largest(CropRatio.PORTRAIT, 1080, 1440))
        val wide = CropGeometry.largest(CropRatio.LANDSCAPE, 1080, 1440)!!
        assertEquals(1.0, wide.w, 0.0)
        assertEquals(0.4219, wide.h, 1e-9)
        assertEquals(0.2891, wide.y, 1e-9)
        assertNull(CropGeometry.largest(CropRatio.ORIGINAL, 1080, 1440))
        for (r in listOf(CropRatio.SQUARE, CropRatio.PORTRAIT, CropRatio.LANDSCAPE)) {
            for ((w, h) in listOf(2448 to 3264, 1080 to 1440, 1080 to 1920, 1920 to 1080, 1856 to 1392)) {
                assertTrue("$r of ${w}x$h", CropGeometry.valid(CropGeometry.largest(r, w, h)!!, w, h))
            }
        }
    }

    @Test
    fun anOldNineBySixteenClipAndAWideOne() {
        assertEquals(Crop(CropRatio.PORTRAIT, 0.0, 0.0, 1.0, 1.0), CropGeometry.largest(CropRatio.PORTRAIT, 1080, 1920))
        val sq = CropGeometry.largest(CropRatio.SQUARE, 1080, 1920)!!
        assertEquals(1.0, sq.w, 0.0)
        assertEquals(0.5625, sq.h, 1e-9)
        // A clip stored 1920x1080 with a rotation tag of 90 is 1080x1920 upright: the caller passes the upright size.
        val sq2 = CropGeometry.largest(CropRatio.SQUARE, 1920, 1080)!!
        assertEquals(0.5625, sq2.w, 1e-9)
        assertEquals(1.0, sq2.h, 0.0)
    }

    @Test
    fun framesMoveButStayInside() {
        val c = CropGeometry.largest(CropRatio.SQUARE, 1080, 1440)!!
        assertEquals(0.0, CropGeometry.move(c, 0.0, -1.0).y, 0.0)
        assertEquals(0.25, CropGeometry.move(c, 0.0, 1.0).y, 1e-9)
        assertEquals("cannot move across", 0.0, CropGeometry.move(c, 0.3, 0.0).x, 0.0)
        assertEquals(0.175, CropGeometry.wheel(c, 1).y, 1e-9)
        assertEquals(0.075, CropGeometry.wheel(c, -1).y, 1e-9)
        val p = CropGeometry.largest(CropRatio.PORTRAIT, 1080, 1440)!!
        assertEquals(0.175, CropGeometry.wheel(p, 1).x, 1e-9)
        assertEquals(0.0, CropGeometry.largest(CropRatio.PORTRAIT, 1080, 1440, cx = 0.0)!!.x, 0.0)
        assertEquals(0.25, CropGeometry.largest(CropRatio.PORTRAIT, 1080, 1440, cx = 1.0)!!.x, 1e-9)
        assertEquals(Crop.NONE, CropGeometry.wheel(Crop.NONE, 1))
    }

    @Test
    fun cropBodiesAreWhatTheProtocolSays() {
        val c = CropGeometry.largest(CropRatio.SQUARE, 2448, 3264)!!
        val o = org.json.JSONObject(c.json())
        assertEquals("1:1", o.getString("ratio"))
        assertEquals(0.0, o.getDouble("x"), 0.0)
        assertEquals(0.125, o.getDouble("y"), 0.0)
        assertEquals(1.0, o.getDouble("w"), 0.0)
        assertEquals(0.75, o.getDouble("h"), 0.0)
        assertEquals("""{"ratio":"original"}""", Crop.NONE.json())
        // As written in the contract: decimals, also for 0 and 1.
        assertEquals("""{"ratio":"1:1","x":0.0,"y":0.125,"w":1.0,"h":0.75}""", c.json())
        assertEquals(c, Crop.parse(c.json()))
        assertEquals(Crop.NONE, Crop.parse(Crop.NONE.json()))
        assertNull(Crop.parse("""{"ratio":"2:1","x":0}"""))
        assertNull(Crop.parse("nonsense"))
        assertNull(Crop.parse(null))
    }

    @Test
    fun cropChecksMatchTheBridgesTolerance() {
        assertFalse(CropGeometry.valid(Crop(CropRatio.SQUARE, 0.0, 0.3, 1.0, 0.75), 1080, 1440))
        assertFalse(CropGeometry.valid(Crop(CropRatio.SQUARE, 0.0, 0.0, 1.0, 0.9), 1080, 1440))
        assertTrue(CropGeometry.valid(Crop(CropRatio.SQUARE, 0.0, 0.0, 1.0, 0.755), 1080, 1440))
        assertTrue(CropGeometry.valid(Crop.NONE, 1, 1))
        val onScreen = CropGeometry.onScreen(CropGeometry.largest(CropRatio.SQUARE, 1080, 1440)!!, Box(0, 0, 480, 640))
        assertEquals(Box(0, 80, 480, 480), onScreen)
        // A square made on a 3:4 still that turns out to belong to a 9:16 clip is placed again.
        val fixed = CropGeometry.fitTo(Crop(CropRatio.SQUARE, 0.0, 0.125, 1.0, 0.75), 1080, 1920)
        assertTrue(CropGeometry.valid(fixed, 1080, 1920))
    }

    // ---------- clip length ----------

    @Test
    fun clipLengthIsTheSettingCappedByTheBridge() {
        assertEquals(45, ClipLength.sanitize(0))
        assertEquals(45, ClipLength.sanitize(3600))
        assertEquals(15, ClipLength.sanitize(15))
        assertEquals(45_000L, ClipLength.effectiveMs(45, 120_000))
        assertEquals(30_000L, ClipLength.effectiveMs(45, 30_000))
        assertEquals(120_000L, ClipLength.effectiveMs(120, 120_000))
        assertEquals(15_000L, ClipLength.effectiveMs(15, 30_000))
        assertEquals(45_000L, ClipLength.effectiveMs(45, 0))
        assertTrue(ClipLength.capped(60, 30_000))
        assertFalse(ClipLength.capped(30, 30_000))
        assertEquals(listOf(30, 45, 60, 120, 15), ClipLength.CHOICES_S.map { ClipLength.next(it) })
        assertEquals(60, ClipLength.next(45))
        assertEquals(1 to true, ClipLength.parts(60_000))
        assertEquals(2 to true, ClipLength.parts(120_000))
        assertEquals(45 to false, ClipLength.parts(45_000))
        assertEquals("0:12 / 0:45", ClipLength.timer(12_400, 45_000))
        assertEquals("1:05 / 2:00", ClipLength.timer(65_000, 120_000))
    }

    @Test
    fun twoMinutesNeedAboutSeventyFiveMegabytes() {
        val mb = ClipLength.bytesFor(120_000) / 1_000_000.0
        assertTrue("$mb", mb in 75.0..90.0)
        assertTrue(ClipLength.bytesFor(15_000) < ClipLength.bytesFor(45_000))
    }

    // ---------- speech ----------

    @Test
    fun onlyNewRepliesAreReadAndOnlyOnHeadphones() {
        val now = 10_000_000L
        val ext = SpeechRules.Output.EXTERNAL
        val read = SpeechRules.Arrival.READ
        val no = SpeechRules.Arrival.NO
        assertEquals(read, SpeechRules.onArrival(true, true, ext, false, now - 60_000, now))
        assertEquals("no speech on the bridge", no, SpeechRules.onArrival(false, true, ext, false, now, now))
        assertEquals("switched off", no, SpeechRules.onArrival(true, false, ext, false, now, now))
        assertEquals("loudspeaker: only by hand", no, SpeechRules.onArrival(true, true, SpeechRules.Output.SPEAKER, false, now, now))
        assertEquals("loudspeaker, recording", no, SpeechRules.onArrival(true, true, SpeechRules.Output.SPEAKER, true, now, now))
        assertEquals(read, SpeechRules.onArrival(true, true, ext, false, now - 5 * 60_000, now))
        assertEquals("old, after a reconnect", no, SpeechRules.onArrival(true, true, ext, false, now - 5 * 60_000 - 1, now))
        assertEquals("old, during a recording", no, SpeechRules.onArrival(true, true, ext, true, now - 6 * 60_000, now))
    }

    @Test
    fun repliesDuringARecordingAreReadAfterwardsOnlyTheLatestThree() {
        val now = 10_000_000L
        val ext = SpeechRules.Output.EXTERNAL
        assertEquals(SpeechRules.Arrival.AFTER_BUSY, SpeechRules.onArrival(true, true, ext, true, now, now))
        // Two waiting when a recording starts, four more during it: the latest three are read, in order.
        val q = SpeechQueue()
        q.add("a")
        q.add("b")
        q.keepLatest() // recording starts (Speech.interrupt)
        assertEquals(listOf("a", "b"), q.waiting())
        for (id in listOf("c", "d", "e", "f")) assertTrue(q.add(id, busy = true))
        assertEquals(listOf("d", "e", "f"), q.waiting())
        assertFalse("a reply comes once", q.add("e", busy = true))
        assertEquals("d", q.next())
        assertEquals("e", q.next())
        assertEquals("f", q.next())
        assertNull(q.next())
        // The 5 minutes count when a reply arrives, not while it waits: an hour-long recording still reads them.
        val q2 = SpeechQueue()
        assertEquals(SpeechRules.Arrival.AFTER_BUSY, SpeechRules.onArrival(true, true, ext, true, now - 4 * 60_000, now))
        q2.add("g", busy = true)
        assertEquals("g", q2.next())
        // The owner's stop key forgets what waits.
        q2.add("h", busy = true)
        q2.clear()
        assertNull(q2.next())
    }

    @Test
    fun voiceRepliesAndThePlayKey() {
        assertEquals("voice", SpeechRules.style("voice"))
        assertEquals("voice", SpeechRules.style(" Voice "))
        assertEquals("text", SpeechRules.style("text"))
        assertEquals("text", SpeechRules.style("song"))
        assertEquals("text", SpeechRules.style(null))
        assertEquals(SpeechRules.Key.PLAY, SpeechRules.key("a", null, false))
        assertEquals(SpeechRules.Key.PLAY, SpeechRules.key("a", "b", true))
        assertEquals("audio not there yet", SpeechRules.Key.PREPARING, SpeechRules.key("a", "a", false))
        assertEquals(SpeechRules.Key.STOP, SpeechRules.key("a", "a", true))
    }

    @Test
    fun speechAnswers() {
        assertEquals(SpeechRules.Next.PLAY, SpeechRules.next(200, null, 0))
        assertEquals(SpeechRules.Next.ASK_AGAIN, SpeechRules.next(202, null, 0))
        assertEquals(SpeechRules.Next.ASK_AGAIN, SpeechRules.next(202, null, SpeechRules.MAX_POLLS - 2))
        assertEquals(SpeechRules.Next.GIVE_UP, SpeechRules.next(202, null, SpeechRules.MAX_POLLS - 1))
        assertEquals(SpeechRules.Next.NOTHING, SpeechRules.next(404, "not_found", 0))
        assertEquals(SpeechRules.Next.NOTHING, SpeechRules.next(422, "nothing_to_say", 0))
        assertEquals(SpeechRules.Next.UNAVAILABLE, SpeechRules.next(503, "speech_unavailable", 0))
        assertEquals(SpeechRules.Next.GIVE_UP, SpeechRules.next(0, null, 0))
        assertEquals(SpeechRules.Next.GIVE_UP, SpeechRules.next(401, "unauthorized", 0))
        assertEquals(SpeechRules.Next.GIVE_UP, SpeechRules.next(500, null, 0))
    }

    @Test
    fun theCacheKeepsUnderTwentyMegabytesDroppingTheOldest() {
        val mb = 1024L * 1024
        val files = listOf(
            SpeechRules.CachedFile("c", 8 * mb, 3), SpeechRules.CachedFile("a", 8 * mb, 1),
            SpeechRules.CachedFile("b", 8 * mb, 2), SpeechRules.CachedFile("d", 1 * mb, 4),
        )
        assertEquals(listOf("a"), SpeechRules.trim(files))
        assertEquals(listOf("b"), SpeechRules.trim(files, keep = "a"))
        assertTrue(SpeechRules.trim(files.take(2)).isEmpty())
        assertEquals("m-1_2.m4a", SpeechRules.fileName("m-1/2"))
    }

    @Test
    fun repliesAreQueuedInOrderAndOnce() {
        val q = SpeechQueue(remember = 3)
        assertTrue(q.add("a"))
        assertTrue(q.add("b"))
        assertFalse(q.add("a"))
        assertEquals("a", q.next())
        assertFalse("played already", q.add("a"))
        assertEquals("b", q.next())
        assertNull(q.next())
        q.add("c")
        q.clear()
        assertNull(q.next())
        assertFalse(q.add("c"))
    }

    @Test
    fun headphonesAndSpeakersCountAsExternal() {
        assertTrue(AudioOutputs.external(AudioOutputs.BLUETOOTH_A2DP))
        assertTrue(AudioOutputs.external(AudioOutputs.WIRED_HEADPHONES))
        assertTrue(AudioOutputs.external(AudioOutputs.BLE_SPEAKER))
        assertFalse("built-in speaker", AudioOutputs.external(2))
        assertFalse("earpiece", AudioOutputs.external(1))
        assertEquals("Buds", AudioOutputs.bluetoothName(listOf(2 to "R1", 8 to "Buds")))
        assertEquals("Bluetooth", AudioOutputs.bluetoothName(listOf(26 to " ")))
        assertNull(AudioOutputs.bluetoothName(listOf(4 to "Wired")))
    }
}
