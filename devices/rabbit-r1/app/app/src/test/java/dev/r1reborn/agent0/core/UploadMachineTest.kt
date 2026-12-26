package dev.r1reborn.agent0.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.random.Random

class UploadMachineTest {
    private lateinit var server: FakeBridge
    private lateinit var files: MemFiles
    private var now = 1_000_000L
    private lateinit var machine: UploadMachine
    private val chunk = 1_000L

    @Before
    fun setUp() {
        server = FakeBridge()
        files = MemFiles()
        now = 1_000_000L
        machine = newMachine()
    }

    private fun newMachine() = UploadMachine(server, files, { now }, Backoff(random = Random(1)), { chunk })

    private fun record(size: Int, kind: String = Kinds.RECORDING, id: String = "11111111-2222-4333-8444-555555555555"): UploadRecord {
        val data = ByteArray(size) { (it * 31 + 7).toByte() }
        val path = "/m/$id"
        files.files[path] = data
        val meta = ItemMeta(id, kind, "agent", "2026-12-16T14:32:05.120+08:00", Kinds.mime(kind), size.toLong(), FakeBridge.sha(data))
        return UploadRecord(meta, path)
    }

    /** Runs the machine like the worker does, jumping the clock over every backoff. */
    private fun drive(start: UploadRecord, maxSteps: Int = 200, onStep: (UploadRecord, Signal) -> Unit = { _, _ -> }): StepResult {
        var rec = start
        repeat(maxSteps) {
            val r = machine.step(rec)
            onStep(r.record, r.signal)
            rec = r.record
            when (r.signal) {
                Signal.CONTINUE -> Unit
                Signal.WAIT -> {
                    assertTrue("backoff must be in the future", r.record.nextAttemptMs > now)
                    now = r.record.nextAttemptMs
                }
                else -> return r
            }
        }
        throw AssertionError("did not finish: $rec")
    }

    @Test
    fun happyPathUploadsInChunksAndEndsStored() {
        val rec = record(3_500)
        val r = drive(rec)
        assertEquals(Signal.DONE, r.signal)
        assertEquals(UpStep.DONE, r.record.step)
        assertEquals(now, r.record.confirmedMs)
        assertArrayEquals(files.files[rec.path], server.items[rec.meta.id]!!.data.toByteArray())
        assertEquals(4, server.log.count { it.startsWith("put") })
        assertTrue(server.items[rec.meta.id]!!.stored)
    }

    @Test
    fun chunkNeverExceedsLimit() {
        server.maxChunk = chunk
        val r = drive(record(10_001))
        assertEquals(Signal.DONE, r.signal)
    }

    @Test
    fun emptyFileGoesStraightToComplete() {
        val r = drive(record(0))
        assertEquals(Signal.DONE, r.signal)
        assertEquals(0, server.log.count { it.startsWith("put") })
    }

    @Test
    fun brokenChunkIsResentFromTheSameOffset() {
        val rec = record(3_000)
        server.dropNextPuts = 1
        val signals = mutableListOf<Signal>()
        val r = drive(rec) { _, s -> signals += s }
        assertEquals(Signal.DONE, r.signal)
        assertTrue(Signal.WAIT in signals)
        val puts = server.log.filter { it.startsWith("put") }
        assertEquals(listOf("put ${rec.meta.id} 0+1000", "put ${rec.meta.id} 0+1000"), puts.take(2))
        assertArrayEquals(files.files[rec.path], server.items[rec.meta.id]!!.data.toByteArray())
    }

    @Test
    fun lostResponseIsCorrectedByOffsetMismatch() {
        val rec = record(3_000)
        server.loseNextPutResponses = 1
        val r = drive(rec)
        assertEquals(Signal.DONE, r.signal)
        // After the lost response the app re-sends 0, the server answers 409 with 1000, the app continues there.
        assertTrue(server.log.contains("put ${rec.meta.id} 1000+1000"))
        assertArrayEquals(files.files[rec.path], server.items[rec.meta.id]!!.data.toByteArray())
    }

    @Test
    fun offsetCorrectionAfterAnOutageGoesOnAtOnce() {
        val rec = record(3_000)
        var r = machine.step(rec) // register
        r = machine.step(r.record) // chunk 0
        server.loseNextPutResponses = 1
        r = machine.step(r.record) // chunk 1 arrives, its answer is lost
        assertEquals(Signal.WAIT, r.signal)
        server.offline = true
        var cur = r.record
        repeat(6) { cur = machine.step(cur).record }
        assertEquals(7, cur.attempts)
        server.offline = false
        val fix = machine.step(cur) // 409 offset_mismatch, received_bytes 2000
        assertEquals(Signal.CONTINUE, fix.signal)
        assertEquals(2_000, fix.record.sentBytes)
        assertEquals(0, fix.record.attempts)
        assertEquals(Signal.DONE, drive(fix.record).signal)
    }

    @Test
    fun serverRepeatingTheSameOffsetBacksOff() {
        val stuck = object : BridgeApi by server {
            override fun putContent(id: String, first: Long, total: Long, body: ChunkBody): ApiResult<Long> =
                ApiResult.Http(409, ApiError("offset_mismatch", null, first))
        }
        val m = UploadMachine(stuck, files, { now }, Backoff(random = Random(1)), { chunk })
        val rec = record(3_000).copy(step = UpStep.UPLOAD, sentBytes = 1_000)
        val r = m.step(rec)
        assertEquals(Signal.WAIT, r.signal)
        assertEquals(1_000, r.record.sentBytes)
        assertTrue(r.record.nextAttemptMs > now)
    }

    @Test
    fun appRestartResumesFromServerOffset() {
        val rec = record(5_000)
        // First life: two chunks, then the process dies (the record saved before the 2nd answer).
        var saved = rec
        var n = 0
        run {
            var cur = rec
            while (n < 3) {
                val r = machine.step(cur)
                if (n < 2) saved = r.record // the third step's result never gets saved
                cur = r.record
                n++
            }
        }
        assertEquals(1_000, saved.sentBytes)
        assertEquals(2_000L, server.items[rec.meta.id]!!.data.size().toLong())
        // Second life: a new machine, from what was persisted.
        machine = newMachine()
        val r = drive(saved)
        assertEquals(Signal.DONE, r.signal)
        assertArrayEquals(files.files[rec.path], server.items[rec.meta.id]!!.data.toByteArray())
        assertTrue(server.log.any { it.contains("put ${rec.meta.id} 2000+1000") })
    }

    @Test
    fun alreadyStoredAtRegisterIsDoneWithoutUpload() {
        val rec = record(2_000)
        drive(rec)
        server.log.clear()
        val r = drive(rec.copy(step = UpStep.REGISTER, sentBytes = 0))
        assertEquals(Signal.DONE, r.signal)
        assertEquals(listOf("register ${rec.meta.id}"), server.log)
    }

    @Test
    fun hashMismatchRestartsFromZero() {
        val rec = record(2_500)
        server.corruptNextChunk = true
        val r = drive(rec)
        assertEquals(Signal.DONE, r.signal)
        assertEquals(1, r.record.hashFailures)
        assertArrayEquals(files.files[rec.path], server.items[rec.meta.id]!!.data.toByteArray())
        assertEquals(2, server.log.count { it == "put ${rec.meta.id} 0+1000" })
    }

    @Test
    fun localFileChangedFailsInsteadOfLooping() {
        val rec = record(1_500)
        files.files[rec.path] = ByteArray(1_500) { 1 }
        val r = drive(rec)
        assertEquals(Signal.FAILED, r.signal)
        assertEquals("local_file_changed", r.record.lastError)
        assertNull(r.record.confirmedMs)
    }

    @Test
    fun repeatedHashMismatchGivesUp() {
        val rec = record(500)
        var rounds = 0
        val r = drive(rec) { cur, _ ->
            if (cur.step == UpStep.UPLOAD && cur.sentBytes == 0L) {
                server.corruptNextChunk = true
                rounds++
            }
        }
        assertEquals(Signal.FAILED, r.signal)
        assertEquals("hash_mismatch", r.record.lastError)
        assertEquals(UploadMachine.MAX_HASH_FAILURES, r.record.hashFailures)
        assertTrue(rounds >= 3)
    }

    @Test
    fun unauthorizedPausesWithoutChangingStep() {
        val rec = record(1_000)
        server.unauthorized = true
        val r = machine.step(rec)
        assertEquals(Signal.AUTH, r.signal)
        assertEquals(UpStep.REGISTER, r.record.step)
    }

    @Test
    fun idConflictFails() {
        val rec = record(1_000)
        drive(rec)
        val other = rec.copy(meta = rec.meta.copy(sha256 = "00".repeat(32)), step = UpStep.REGISTER)
        val r = machine.step(other)
        assertEquals(Signal.FAILED, r.signal)
        assertEquals("id_conflict", r.record.lastError)
    }

    @Test
    fun serverLostTheItemRegistersAgain() {
        val rec = record(2_000)
        val first = machine.step(rec)
        assertEquals(UpStep.UPLOAD, first.record.step)
        server.items.clear()
        val r = drive(first.record)
        assertEquals(Signal.DONE, r.signal)
        assertEquals(2, server.log.count { it.startsWith("register") })
    }

    @Test
    fun notStoredMeansNotDone() {
        val rec = record(800)
        server.notStoredYet = 2
        val seen = mutableListOf<Signal>()
        val r = drive(rec) { cur, s ->
            seen += s
            if (s == Signal.WAIT) assertNull(cur.confirmedMs)
        }
        assertEquals(Signal.DONE, r.signal)
        assertEquals(2, seen.count { it == Signal.WAIT })
    }

    @Test
    fun offlineBacksOffAndKeepsProgress() {
        val rec = record(3_000)
        var r = machine.step(rec) // register
        r = machine.step(r.record) // first chunk
        assertEquals(1_000, r.record.sentBytes)
        server.offline = true
        val delays = mutableListOf<Long>()
        var cur = r.record
        repeat(4) {
            val w = machine.step(cur)
            assertEquals(Signal.WAIT, w.signal)
            assertEquals(1_000, w.record.sentBytes)
            delays += w.record.nextAttemptMs - now
            cur = w.record
        }
        assertTrue("backoff grows: $delays", delays.zipWithNext().all { (a, b) -> b > a })
        server.offline = false
        val done = drive(cur)
        assertEquals(Signal.DONE, done.signal)
    }

    @Test
    fun missingFileFails() {
        val rec = record(100)
        files.files.clear()
        assertEquals(Signal.FAILED, machine.step(rec).signal)
    }

    @Test
    fun backoffIsBoundedAndGrows() {
        val b = Backoff(random = Random(7))
        val d1 = b.delayMs(1)
        assertTrue(d1 in 1_600..2_400)
        assertTrue(b.delayMs(3) in 6_400..9_600)
        assertTrue(b.delayMs(50) <= 300_000)
        assertTrue(b.delayMs(50) >= 240_000)
    }

    @Test
    fun voiceMessageGoesAfterItsVoiceIsStored() {
        val voice = record(700, Kinds.VOICE, "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee")
        val mm = MessageMachine(server, { now }, Backoff(random = Random(1)))
        val msg = OutMessage("99999999-2222-4333-8444-555555555555", "agent", "2026-12-16T14:32:05.120+08:00", null, voice.meta.id, MsgState.PENDING)
        // Sent too early, the bridge refuses (our worker never does this: WAIT_ITEM until stored).
        assertEquals(Signal.FAILED, mm.step(msg).second)
        drive(voice)
        val (sent, sig) = mm.step(msg)
        assertEquals(Signal.DONE, sig)
        assertEquals(MsgState.SENT, sent.state)
        assertTrue(server.messages.containsKey(msg.id))
        assertNull(server.messages[msg.id])
    }

    @Test
    fun messageRetriesOfflineAndPausesOnAuth() {
        val mm = MessageMachine(server, { now }, Backoff(random = Random(1)))
        val msg = OutMessage("99999999-2222-4333-8444-000000000000", "agent", "2026-12-16T14:32:05.120+08:00", "hello", null, MsgState.PENDING)
        server.offline = true
        val (m1, s1) = mm.step(msg)
        assertEquals(Signal.WAIT, s1)
        assertEquals(1, m1.attempts)
        assertEquals(MsgState.PENDING, m1.state)
        server.offline = false
        server.unauthorized = true
        assertEquals(Signal.AUTH, mm.step(m1).second)
        server.unauthorized = false
        val (m3, s3) = mm.step(m1)
        assertEquals(Signal.DONE, s3)
        assertEquals(MsgState.SENT, m3.state)
        // A message waiting for its voice is not sent.
        assertEquals(Signal.WAIT, mm.step(msg.copy(state = MsgState.WAIT_ITEM)).second)
    }

    @Test
    fun localFilesStayUntilStoredAndOldEnough() {
        val day = LocalPolicy.DAY_MS
        assertTrue(!LocalPolicy.mayDeleteLocal(UpStep.UPLOAD, 0, 30 * day, 7))
        assertTrue(!LocalPolicy.mayDeleteLocal(UpStep.COMPLETE, 0, 30 * day, 7))
        assertTrue(!LocalPolicy.mayDeleteLocal(UpStep.FAILED, 0, 30 * day, 7))
        assertTrue(!LocalPolicy.mayDeleteLocal(UpStep.DONE, 0, 7 * day - 1, 7))
        assertTrue(LocalPolicy.mayDeleteLocal(UpStep.DONE, 0, 7 * day, 7))
        assertTrue(LocalPolicy.mayDeleteLocal(UpStep.DONE, 0, 0, 0))
    }

    @Test
    fun videoWaitsForUnmeteredOnlyWhenAsked() {
        assertTrue(LocalPolicy.mayUploadNow(Kinds.VIDEO, videoWifiOnly = false, online = true, metered = true))
        assertTrue(!LocalPolicy.mayUploadNow(Kinds.VIDEO, videoWifiOnly = true, online = true, metered = true))
        assertTrue(LocalPolicy.mayUploadNow(Kinds.VIDEO, videoWifiOnly = true, online = true, metered = false))
        assertTrue(LocalPolicy.mayUploadNow(Kinds.PHOTO, videoWifiOnly = true, online = true, metered = true))
        assertTrue(!LocalPolicy.mayUploadNow(Kinds.PHOTO, videoWifiOnly = false, online = false, metered = false))
    }

    @Test
    fun recordOfDoneItemIsStable() {
        val r = drive(record(10))
        val again = machine.step(r.record)
        assertEquals(Signal.DONE, again.signal)
        assertNotNull(again.record.confirmedMs)
    }
}
