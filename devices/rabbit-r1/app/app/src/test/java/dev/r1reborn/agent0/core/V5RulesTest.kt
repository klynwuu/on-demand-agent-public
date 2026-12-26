package dev.r1reborn.agent0.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The decisions of 0.5.0: photos stored only, attachments and the outbox,
 * speech prepared with the screen off, recordings in the album, their player and transcript.
 */
class V5RulesTest {
    private fun photo(id: String, at: Long = 0, bot: String = "agent", parent: String? = null, uploaded: Boolean = true) =
        AlbumPart(id, Kinds.PHOTO, at, "/m/$id", null, null, null, uploaded, botId = bot, parentId = parent)

    private fun clipPart(id: String, group: String, part: Int, at: Long = 0, ms: Long = 5_000, bot: String = "agent") =
        AlbumPart(id, Kinds.VIDEO, at, "/m/$id", ms, group, part, true, botId = bot)

    private fun recPart(id: String, group: String?, at: Long, ms: Long) =
        AlbumPart(id, Kinds.RECORDING, at, "/m/$id", ms, group, null, true, botId = "agent")

    // ---------- 1. stored only ----------

    @Test
    fun toBotFalseIsSentForATopLevelPhotoOrClipAndItsKeyFrames() {
        fun reg(kind: String, toBot: Boolean, parent: String? = null) =
            JSONObject(Protocol.itemRegistration(ItemMeta("i", kind, "agent", "t", Kinds.mime(kind), 1, "00", parentId = parent, toBot = toBot)))
        assertFalse(reg(Kinds.PHOTO, false).getBoolean("to_bot"))
        assertFalse(reg(Kinds.VIDEO, false).getBoolean("to_bot"))
        // As before (0.4.0 and an older bridge): no field at all.
        assertFalse(reg(Kinds.PHOTO, true).has("to_bot"))
        assertFalse(reg(Kinds.PHOTO, false, parent = "rec").has("to_bot"))
        // A clip's key frames carry the same value as its parts (protocol 3.1).
        assertFalse(reg(Kinds.KEYFRAME, false, parent = "clip").getBoolean("to_bot"))
        assertFalse(reg(Kinds.KEYFRAME, true, parent = "clip").has("to_bot"))
        assertFalse(reg(Kinds.RECORDING, false).has("to_bot"))
    }

    @Test
    fun featuresStoreOnlyAttachAndTranscript() {
        val all = Protocol.parseConfig("""{"protocol":1,"bots":[],"features":{"speech":true,"store_only":true,"attach":true,"transcript":true}}""")!!
        assertTrue(all.storeOnly)
        assertTrue(all.attach)
        assertTrue(all.transcript)
        val old = Protocol.parseConfig("""{"protocol":1,"bots":[],"features":{"speech":true,"crop":true}}""")!!
        assertFalse(old.storeOnly)
        assertFalse(old.attach)
        assertFalse(old.transcript)
        val older = Protocol.parseConfig("""{"protocol":1,"bots":[]}""")!!
        assertFalse(older.storeOnly || older.attach || older.transcript)
    }

    @Test
    fun aStoredOnlyShotIsDecidedAtCaptureTime() {
        // An older bridge: every shot goes to the bot, whatever the switch says.
        assertTrue(ShotRoute.toBot(storeOnlyFeature = false, sendSetting = false, duringRecording = false))
        // 0.5.0 bridge: stored only unless switched on; a photo taken during a recording always goes.
        assertFalse(ShotRoute.toBot(storeOnlyFeature = true, sendSetting = false, duringRecording = false))
        assertTrue(ShotRoute.toBot(storeOnlyFeature = true, sendSetting = true, duringRecording = false))
        assertTrue(ShotRoute.toBot(storeOnlyFeature = true, sendSetting = false, duringRecording = true))
        // The switch is only offered where it means something.
        assertTrue(ShotRoute.switchShown(storeOnlyFeature = true))
        assertFalse(ShotRoute.switchShown(storeOnlyFeature = false))
    }

    @Test
    fun aStoredOnlyItemWaitsWhileTheBridgeCannotStoreWithoutSending() {
        // 0.5.1: the bridge says features.store_only: everything may go.
        assertTrue(ShotRoute.mayUpload(toBot = false, storeOnlyFeature = true))
        assertTrue(ShotRoute.mayUpload(toBot = true, storeOnlyFeature = true))
        assertFalse(ShotRoute.holdStoredOnly(storeOnlyFeature = true))
        // An older bridge (or none seen yet) would hand a stored-only item to the bot: it waits.
        assertFalse(ShotRoute.mayUpload(toBot = false, storeOnlyFeature = false))
        assertTrue(ShotRoute.holdStoredOnly(storeOnlyFeature = false))
        // What the bot may get goes on meanwhile, also when it was queued after a held one.
        assertTrue(ShotRoute.mayUpload(toBot = true, storeOnlyFeature = false))
        // The config as the app keeps it: no store_only, no features, or no config at all means hold.
        val older = Protocol.parseConfig("""{"protocol":1,"bots":[]}""")!!
        assertTrue(ShotRoute.holdStoredOnly(older.storeOnly))
        val v5 = Protocol.parseConfig("""{"protocol":1,"bots":[],"features":{"store_only":true}}""")!!
        assertFalse(ShotRoute.holdStoredOnly(v5.storeOnly))
        val none: BridgeConfig? = null
        assertTrue(ShotRoute.holdStoredOnly(none?.storeOnly == true))
    }

    @Test
    fun theStatusPageOfAStoredOnlyShotStopsAtStored() {
        assertEquals(
            listOf(ShotRoute.Step.LOCAL, ShotRoute.Step.STORED),
            ShotRoute.steps(Kinds.PHOTO, toBot = false),
        )
        assertEquals(
            listOf(ShotRoute.Step.LOCAL, ShotRoute.Step.STORED, ShotRoute.Step.TRANSCRIBED),
            ShotRoute.steps(Kinds.VIDEO, toBot = false),
        )
        assertEquals(
            listOf(ShotRoute.Step.LOCAL, ShotRoute.Step.STORED, ShotRoute.Step.FORWARDED, ShotRoute.Step.REPLIED),
            ShotRoute.steps(Kinds.PHOTO, toBot = true),
        )
        assertEquals(
            listOf(ShotRoute.Step.LOCAL, ShotRoute.Step.STORED, ShotRoute.Step.TRANSCRIBED, ShotRoute.Step.FORWARDED, ShotRoute.Step.REPLIED),
            ShotRoute.steps(Kinds.RECORDING, toBot = true),
        )
        // No reply is waited for: nothing keeps the event poller awake for it.
        assertEquals(0L, ShotRoute.replyWindowMs(Kinds.PHOTO, toBot = false, durationMs = null))
        assertEquals(0L, ShotRoute.replyWindowMs(Kinds.VIDEO, toBot = false, durationMs = 30_000))
        assertEquals(ReplyWatch.PHOTO_WINDOW_MS, ShotRoute.replyWindowMs(Kinds.PHOTO, toBot = true, durationMs = null))
        assertEquals(ReplyWatch.VIDEO_WINDOW_MS, ShotRoute.replyWindowMs(Kinds.VIDEO, toBot = true, durationMs = null))
        assertEquals(0L, ShotRoute.replyWindowMs(Kinds.KEYFRAME, toBot = true, durationMs = null))
    }

    // ---------- 2. attachments ----------

    @Test
    fun messageBodyCarriesAttachmentsOnlyWhenThereAreAny() {
        val plain = JSONObject(Protocol.messageBody("m", "agent", "t", "hi", null))
        assertFalse(plain.has("attachments"))
        val withPics = JSONObject(Protocol.messageBody("m", "agent", "t", null, null, listOf("a", "b")))
        assertTrue(withPics.isNull("text"))
        assertTrue(withPics.isNull("item_id"))
        val arr = withPics.getJSONArray("attachments")
        assertEquals(listOf("a", "b"), (0 until arr.length()).map { arr.getString(it) })
    }

    @Test
    fun ownMessageEventsCarryTheirAttachments() {
        val page = Protocol.parseEvents(
            """{"cursor":3,"events":[{"seq":3,"type":"message","message":{"id":"m","role":"me","bot_id":"agent",
               "text":"","created_at":"2026-12-18T10:00:00.000+08:00","reply_to":null,"attachments":["a","b",3]}}]}""",
        )!!
        val m = (page.events.single() as BridgeEvent.Message).message
        assertEquals(listOf("a", "b"), m.attachments)
        val none = Protocol.parseEvents("""{"cursor":1,"events":[{"seq":1,"type":"message","message":{"id":"x","role":"bot","text":"ok"}}]}""")!!
        assertTrue((none.events.single() as BridgeEvent.Message).message.attachments.isEmpty())
    }

    @Test
    fun topLevelPhotosAndClipsOfAnyBotMayBeAttached() {
        assertTrue(Attach.allowed(AlbumEntry(listOf(photo("p")))))
        // Taken while another bot was chosen: attached, it is for this chat's bot.
        assertTrue(Attach.allowed(AlbumEntry(listOf(photo("p", bot = "work")))))
        assertFalse(Attach.allowed(AlbumEntry(listOf(photo("p", parent = "rec")))))
        assertTrue(Attach.allowed(AlbumEntry(listOf(clipPart("a", "g", 1), clipPart("b", "g", 2)))))
        assertFalse(Attach.allowed(AlbumEntry(listOf(recPart("r", "h", 0, 1_000)))))
    }

    @Test
    fun pickerChoosesUpToFourAndAClipGoesByItsFirstPart() {
        val pick = AttachPick()
        val p1 = AlbumEntry(listOf(photo("p1")))
        val p2 = AlbumEntry(listOf(photo("p2")))
        val clip2 = AlbumEntry(listOf(clipPart("c1", "g", 1), clipPart("c2", "g", 2)))
        val p3 = AlbumEntry(listOf(photo("p3")))
        assertEquals(AttachPick.Toggle.ADDED, pick.toggle(p1))
        assertEquals(AttachPick.Toggle.ADDED, pick.toggle(clip2))
        assertEquals(AttachPick.Toggle.ADDED, pick.toggle(p2))
        // A clip in two parts is one attachment, named by its first part (protocol section 4).
        assertEquals(listOf("p1", "c1", "p2"), pick.ids)
        assertEquals(3, pick.size)
        assertEquals(AttachPick.Toggle.ADDED, pick.toggle(p3))
        assertEquals(AttachPick.Toggle.FULL, pick.toggle(AlbumEntry(listOf(photo("p4")))))
        assertEquals(2, pick.number("c1"))
        // Tapping a chosen one takes it out; then there is room again.
        assertEquals(AttachPick.Toggle.REMOVED, pick.toggle(clip2))
        assertEquals(listOf("p1", "p2", "p3"), pick.ids)
        assertTrue(pick.remove("p2"))
        assertEquals(listOf("p1", "p3"), pick.ids)
        assertEquals(0, pick.number("p2"))
    }

    @Test
    fun theStripDropsWhatLeftTheAlbum() {
        val pick = AttachPick(listOf(AlbumEntry(listOf(photo("p1"))), AlbumEntry(listOf(photo("p2"))), AlbumEntry(listOf(photo("p3", bot = "work")))))
        val album = Album.group(listOf(photo("p1", uploaded = false), photo("p3", bot = "work")))
        assertTrue(pick.retain(album))
        assertEquals(listOf("p1", "p3"), pick.ids)
        // The kept ones show the album's current state.
        assertFalse(pick.entries.first().uploaded)
        assertFalse(pick.retain(album))
    }

    @Test
    fun attachmentIdsAreKeptCommaSeparated() {
        assertNull(Attach.encode(emptyList()))
        assertEquals("a,b", Attach.encode(listOf("a", "b")))
        assertEquals(listOf("a", "b"), Attach.decode("a, b,"))
        assertTrue(Attach.decode(null).isEmpty())
    }

    @Test
    fun aMessageWaitsForItsVoiceAttachmentsKeyFramesAndCrops() {
        val done = Outbox.Need(UpStep.DONE)
        assertEquals(Outbox.Go.SEND, Outbox.decide(listOf(done, done), cropFeature = true))
        assertEquals(Outbox.Go.SEND, Outbox.decide(emptyList(), cropFeature = true))
        assertEquals(Outbox.Go.WAIT, Outbox.decide(listOf(done, Outbox.Need(UpStep.UPLOAD)), cropFeature = true))
        // A clip: its key frames too.
        assertEquals(Outbox.Go.WAIT, Outbox.decide(listOf(Outbox.Need(UpStep.DONE, keyframes = listOf(UpStep.DONE, UpStep.REGISTER))), cropFeature = true))
        assertEquals(Outbox.Go.SEND, Outbox.decide(listOf(Outbox.Need(UpStep.DONE, keyframes = listOf(UpStep.DONE, UpStep.DONE))), cropFeature = true))
        // A crop not sent yet: the bot must see the cropped picture. Without crops on the bridge, nothing waits for it.
        assertEquals(Outbox.Go.WAIT, Outbox.decide(listOf(Outbox.Need(UpStep.DONE, cropPending = true)), cropFeature = true))
        assertEquals(Outbox.Go.SEND, Outbox.decide(listOf(Outbox.Need(UpStep.DONE, cropPending = true)), cropFeature = false))
        // A row gone (cleaned up long after the Mac stored it) does not hold it back.
        assertEquals(Outbox.Go.SEND, Outbox.decide(listOf(Outbox.Need(null)), cropFeature = true))
        assertEquals(Outbox.Go.FAIL, Outbox.decide(listOf(done, Outbox.Need(UpStep.FAILED)), cropFeature = true))
        assertEquals(Outbox.Go.FAIL, Outbox.decide(listOf(Outbox.Need(UpStep.DONE, keyframes = listOf(UpStep.FAILED))), cropFeature = true))
    }

    @Test
    fun incompleteIsRetriedWithTheSameMessageAndOtherRefusalsFail() {
        val api = FakeBridge()
        var now = 1_000L
        val mm = MessageMachine(api, { now }, Backoff(random = kotlin.random.Random(1)))
        val photoMeta = ItemMeta("p1", Kinds.PHOTO, "agent", "t", "image/jpeg", 3, FakeBridge.sha(byteArrayOf(1, 2, 3)))
        api.register(photoMeta)
        val m = OutMessage("m1", "agent", "t", null, null, MsgState.PENDING, attachments = listOf("p1"))
        val (waiting, sig) = mm.step(m)
        assertEquals(Signal.WAIT, sig)
        assertEquals(MsgState.PENDING, waiting.state)
        assertEquals(MessageMachine.INCOMPLETE, waiting.lastError)
        assertTrue(waiting.nextAttemptMs > now)
        assertTrue(api.messages.isEmpty())
        // Stored now: the same id goes through, once.
        api.items.getValue("p1").stored = true
        now = waiting.nextAttemptMs
        val (sent, sig2) = mm.step(waiting)
        assertEquals(Signal.DONE, sig2)
        assertEquals(MsgState.SENT, sent.state)
        assertEquals(listOf("p1"), api.attachments["m1"])
        assertEquals(setOf("m1"), api.messages.keys)
        // 409 with Retry-After: tried again then, not sooner and not later (a clip's key frames get 45 s).
        assertEquals(45_000L, mm.incompleteDelayMs(45, 3))
        assertEquals(1_000L, mm.incompleteDelayMs(0, 3))
        assertEquals(300_000L, mm.incompleteDelayMs(9_999, 3))
        // Without one: the usual backoff, but at least every 30 s, and never given up.
        assertTrue(mm.incompleteDelayMs(null, 1) in 1..MessageMachine.INCOMPLETE_MAX_MS)
        assertEquals(MessageMachine.INCOMPLETE_MAX_MS, mm.incompleteDelayMs(null, 20))
        api.retryAfterS = 7
        val (again, _) = mm.step(OutMessage("m3", "agent", "t", "hi", null, MsgState.PENDING, attachments = listOf("p2")))
        assertEquals(MsgState.FAILED, again.state) // p2 is unknown: 422
        val p2 = ItemMeta("p2", Kinds.PHOTO, "work", "t", "image/jpeg", 3, FakeBridge.sha(byteArrayOf(1, 2, 3)))
        api.register(p2)
        val (later, sig4) = mm.step(OutMessage("m4", "agent", "t", "hi", null, MsgState.PENDING, attachments = listOf("p2")))
        assertEquals(Signal.WAIT, sig4)
        assertEquals(now + 7_000, later.nextAttemptMs)
        // A wrong attachment: 422 bad_attachment, not retried.
        val (bad, sig3) = mm.step(OutMessage("m2", "agent", "t", null, null, MsgState.PENDING, attachments = listOf("nope")))
        assertEquals(Signal.FAILED, sig3)
        assertEquals(MsgState.FAILED, bad.state)
        assertEquals("bad_attachment", bad.lastError)
    }

    // ---------- 3. speech prepared with the screen off ----------

    @Test
    fun speechIsPreparedOnlyWithTheScreenOffAndWhenItWillNotBeReadAnyway() {
        val now = 1_000_000L
        fun p(feature: Boolean = true, setting: Boolean = true, out: SpeechRules.Output = SpeechRules.Output.SPEAKER, on: Boolean = false, cached: Boolean = false, at: Long = now) =
            SpeechRules.prepare(feature, setting, out, on, cached, at, now)
        assertTrue(p())
        assertTrue(p(setting = false, out = SpeechRules.Output.EXTERNAL))
        assertFalse(p(on = true))
        assertFalse(p(feature = false))
        assertFalse(p(cached = true))
        // Headphones and reading on: it is read aloud on its own, nothing to prepare.
        assertFalse(p(out = SpeechRules.Output.EXTERNAL))
        assertTrue(p(at = now - SpeechRules.MAX_AGE_MS))
        assertFalse(p(at = now - SpeechRules.MAX_AGE_MS - 1))
        assertEquals(3_000L, SpeechRules.PREPARE_AFTER_MS)
        assertEquals(60_000L, SpeechRules.PREPARE_WAKE_MS)
    }

    @Test
    fun atMostTheLatestThreeArePreparedOneAtATimeEachOnce() {
        val q = PrepareQueue()
        assertTrue(q.add("a"))
        assertEquals("a", q.start())
        assertNull(q.start())
        assertTrue(q.add("b"))
        assertTrue(q.add("c"))
        // With one running, two more fit: the oldest waiting one goes.
        assertTrue(q.add("d"))
        assertEquals(listOf("c", "d"), q.waiting())
        assertFalse(q.add("a"))
        assertFalse(q.add("d"))
        q.done()
        assertEquals("c", q.start())
        q.done()
        assertEquals("d", q.start())
        q.done()
        assertNull(q.start())
        // Tried once, failed or not: never again.
        assertFalse(q.add("c"))
        val idle = PrepareQueue()
        for (id in listOf("1", "2", "3", "4", "5")) idle.add(id)
        assertEquals(listOf("3", "4", "5"), idle.waiting())
    }

    // ---------- 4. recordings in the album ----------

    @Test
    fun aRecordingInSeveralFilesIsOneEntryInOrder() {
        val list = Album.group(
            listOf(
                recPart("r2", "h", at = 60_000, ms = 30_000), photo("p", at = 40_000),
                recPart("r1", "h", at = 10_000, ms = 50_000), recPart("old", null, at = 5_000, ms = 7_000),
                clipPart("c", "h", 1, at = 1_000),
            ),
        )
        assertEquals(listOf("p", "r1", "old", "c"), list.map { it.id })
        val rec = list[1]
        assertTrue(rec.isRecording)
        assertEquals(listOf("r1", "r2"), rec.parts.map { it.id })
        assertEquals(80_000L, rec.durationMs)
        // A clip that happens to share the id is its own entry.
        assertTrue(list[3].isClip)
        assertEquals(1, list[3].parts.size)
    }

    @Test
    fun tapePositionsCrossTheFiles() {
        val t = Tape(listOf(50_000, 30_000, 20_000))
        assertEquals(100_000L, t.totalMs)
        assertEquals(0 to 0L, t.locate(0))
        assertEquals(0 to 49_999L, t.locate(49_999))
        assertEquals(1 to 0L, t.locate(50_000))
        assertEquals(1 to 25_000L, t.locate(75_000))
        assertEquals(2 to 20_000L, t.locate(100_000))
        assertEquals(2 to 20_000L, t.locate(500_000))
        assertEquals(0 to 0L, t.locate(-5))
        assertEquals(80_000L, t.start(2))
        assertEquals(85_000L, t.global(2, 5_000))
        assertEquals(0 to 0L, Tape(emptyList()).locate(10))
    }

    @Test
    fun wheelJumpsTenSecondsAndStopsAtTheEnds() {
        assertEquals(15_000L, PlayerRules.jump(5_000, 1, 100_000))
        assertEquals(0L, PlayerRules.jump(5_000, -1, 100_000))
        assertEquals(100_000L, PlayerRules.jump(95_000, 1, 100_000))
        // Across a file boundary it is the same tape.
        val t = Tape(listOf(50_000, 50_000))
        assertEquals(1 to 5_000L, t.locate(PlayerRules.jump(45_000, 1, t.totalMs)))
        assertEquals(0L, PlayerRules.startAt(99_900, 100_000))
        assertEquals(40_000L, PlayerRules.startAt(40_000, 100_000))
    }

    @Test
    fun speedGoesRoundOneOneAndAHalfTwo() {
        assertEquals(1.5f, PlayerRules.nextSpeed(1f))
        assertEquals(2f, PlayerRules.nextSpeed(1.5f))
        assertEquals(1f, PlayerRules.nextSpeed(2f))
        assertEquals(1.5f, PlayerRules.nextSpeed(3f))
        assertEquals(1f, PlayerRules.known(0.7f))
        assertEquals("1×", PlayerRules.label(1f))
        assertEquals("1.5×", PlayerRules.label(1.5f))
        assertEquals("2×", PlayerRules.label(2f))
        assertEquals("01:23 / 45:00", PlayerRules.times(83_000, 2_700_000))
        assertEquals(0.5f, PlayerRules.fraction(50, 100))
        assertEquals(25_000L, PlayerRules.at(0.25f, 100_000))
    }

    @Test
    fun theMicrophoneWinsAndThePlayerMakesRepliesWait() {
        assertTrue(AudioTurn.playerMayStart(recording = false, filming = false, talking = false))
        assertFalse(AudioTurn.playerMayStart(recording = true, filming = false, talking = false))
        assertFalse(AudioTurn.playerMayStart(recording = false, filming = true, talking = false))
        assertFalse(AudioTurn.playerMayStart(recording = false, filming = false, talking = true))
        assertTrue(AudioTurn.repliesWait(recording = false, filming = false, talking = false, playerPlaying = true))
        assertFalse(AudioTurn.repliesWait(recording = false, filming = false, talking = false, playerPlaying = false))
        // While it plays, replies wait like during a recording.
        assertEquals(
            SpeechRules.Arrival.AFTER_BUSY,
            SpeechRules.onArrival(true, true, SpeechRules.Output.EXTERNAL, AudioTurn.repliesWait(false, false, false, true), 0, 0),
        )
    }

    @Test
    fun sideButtonWhilePlayingOnlyTurnsTheScreenOffAndOn() {
        assertEquals(RecordTap.Action.SCREEN_OFF, RecordTap.decide(recording = false, fromScreenOff = false, playing = true))
        assertEquals(RecordTap.Action.NONE, RecordTap.decide(recording = false, fromScreenOff = true, playing = true))
        assertEquals(RecordTap.Action.START, RecordTap.decide(recording = false, fromScreenOff = true, playing = false))
        assertEquals(RecordTap.Action.NONE, RecordTap.decide(recording = true, fromScreenOff = true, playing = true))
    }

    // ---------- 4.1 transcript ----------

    @Test
    fun transcriptParsesTimedAndUntimed() {
        val t = Protocol.parseTranscript(
            """{"id":"r","duration_ms":9000,"timed":true,"segments":[{"t":0,"text":"First."},{"t":4200,"text":" Second. "},{"t":5000,"text":""}]}""",
        )!!
        assertTrue(t.timed)
        assertEquals(listOf(0L, 4200L), t.segments.map { it.t })
        assertEquals("Second.", t.segments[1].text)
        val u = Protocol.parseTranscript("""{"id":"r","timed":false,"segments":[{"t":null,"text":"No times."}]}""")!!
        assertFalse(u.timed)
        assertNull(u.segments.single().t)
        assertTrue(Protocol.parseTranscript("""{"id":"r","timed":true,"segments":[]}""")!!.segments.isEmpty())
        assertNull(Protocol.parseTranscript("not json"))
        // Kept on the R1 and read back the same.
        assertEquals(t, Protocol.parseTranscript(Protocol.transcriptJson(t)))
    }

    @Test
    fun filesAreJoinedLikeTheirSound() {
        val tape = Tape(listOf(10_000, 8_000))
        val a = ItemTranscript("a", 10_000, true, listOf(ItemTranscript.Segment(0, "One."), ItemTranscript.Segment(6_000, "Two.")))
        val b = ItemTranscript("b", 8_000, true, listOf(ItemTranscript.Segment(500, "Three.")))
        val lines = Transcript.join(listOf(a, b), tape)
        assertEquals(listOf(0L, 6_000L, 10_500L), lines.map { it.atMs })
        assertTrue(Transcript.timed(lines))
        assertEquals(-1, Transcript.current(listOf(Transcript.Line(1_000, "x")), 999))
        assertEquals(0, Transcript.current(lines, 0))
        assertEquals(0, Transcript.current(lines, 5_999))
        assertEquals(1, Transcript.current(lines, 6_000))
        assertEquals(1, Transcript.current(lines, 10_499))
        assertEquals(2, Transcript.current(lines, 99_000))
        assertEquals(10_500L, Transcript.seekFor(lines, 2))
        assertNull(Transcript.seekFor(lines, 7))
        val untimed = Transcript.join(listOf(ItemTranscript("u", null, false, listOf(ItemTranscript.Segment(null, "Words.")))), Tape(listOf(1_000)))
        assertFalse(Transcript.timed(untimed))
        assertEquals(-1, Transcript.current(untimed, 500))
        assertNull(Transcript.seekFor(untimed, 0))
    }

    @Test
    fun theListFollowsExceptJustAfterADrag() {
        assertTrue(Transcript.follows(10_000, null))
        assertFalse(Transcript.follows(10_000, 6_000))
        assertTrue(Transcript.follows(11_000, 6_000))
    }

    @Test
    fun transcriptStates() {
        val T = Transcript.Answer.TEXT
        assertEquals(Transcript.State.HIDDEN, Transcript.state(false, listOf(T), true))
        assertEquals(Transcript.State.LOADING, Transcript.state(true, emptyList(), false))
        assertEquals(Transcript.State.SHOWN, Transcript.state(true, listOf(T, T), true))
        assertEquals(Transcript.State.NONE, Transcript.state(true, listOf(T, T), false))
        assertEquals(Transcript.State.TRANSCRIBING, Transcript.state(true, listOf(T, Transcript.Answer.TRANSCRIBING), true))
        assertEquals(Transcript.State.OFFLINE, Transcript.state(true, listOf(Transcript.Answer.OFFLINE, Transcript.Answer.TRANSCRIBING), false))
        assertEquals(Transcript.State.NONE, Transcript.state(true, listOf(Transcript.Answer.MISSING), false))
        // One file without a transcript: the other's sentences still show.
        assertEquals(Transcript.State.SHOWN, Transcript.state(true, listOf(T, Transcript.Answer.MISSING), true))
    }

    @Test
    fun aTranscribedEventWhileWaitingAsksAgainOnce() {
        val asked = listOf("stored", "transcribing")
        assertTrue(Transcript.askAgain(Transcript.State.TRANSCRIBING, listOf("stored", "transcribed"), asked))
        assertFalse(Transcript.askAgain(Transcript.State.TRANSCRIBING, asked, asked))
        assertFalse(Transcript.askAgain(Transcript.State.TRANSCRIBING, listOf("stored", "stored"), asked))
        assertFalse(Transcript.askAgain(Transcript.State.SHOWN, listOf("forwarded", "forwarded"), asked))
    }

    @Test
    fun theTestBridgeAnswersTranscripts() {
        val api = FakeBridge()
        api.transcribing += "r"
        assertEquals(ApiResult.Ok(202, null), api.transcript("r"))
        assertTrue(api.transcript("x") is ApiResult.Http)
    }
}
