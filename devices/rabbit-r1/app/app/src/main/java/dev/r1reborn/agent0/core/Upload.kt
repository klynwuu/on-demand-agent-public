package dev.r1reborn.agent0.core

import java.io.OutputStream
import kotlin.random.Random

/** Result of one HTTP exchange with r1-bridge. */
sealed class ApiResult<out T> {
    data class Ok<T>(val code: Int, val value: T) : ApiResult<T>()
    data class Http(val code: Int, val error: ApiError) : ApiResult<Nothing>()
    data class NetFail(val message: String) : ApiResult<Nothing>()
}

/** A byte range of a local file, streamed into the request body. */
interface ChunkBody {
    val length: Long
    fun writeTo(out: OutputStream)
}

/** The r1-bridge API as the app uses it (docs/protocol.md). */
interface BridgeApi {
    fun health(): ApiResult<Unit>
    fun config(): ApiResult<BridgeConfig>
    fun register(meta: ItemMeta): ApiResult<ItemStatus>
    fun putContent(id: String, first: Long, total: Long, body: ChunkBody): ApiResult<Long>
    fun complete(id: String): ApiResult<ItemStatus>
    fun item(id: String): ApiResult<ItemStatus>
    /** [attachments]: photo and clip ids (spec 0.5.0 section 2); left out of the body when empty. */
    fun postMessage(id: String, botId: String, createdAt: String, text: String?, itemId: String?, attachments: List<String> = emptyList()): ApiResult<Unit>
    fun events(after: Long, waitSec: Int): ApiResult<EventsPage>

    /** `PUT /v1/items/{id}/crop` with [json] as body (spec 0.4.0 section 4.2). */
    fun putCrop(id: String, json: String): ApiResult<Unit>

    /**
     * `GET /v1/messages/{id}/speech?wait=`: true when the audio was written to [out] (200), false
     * while the bridge is still working on it (202).
     */
    fun speech(id: String, waitSec: Int, out: java.io.File): ApiResult<Boolean>

    /** `GET /v1/items/{id}/transcript` (spec 0.5.0 section 4.1): the transcript (200), or null while it is being made (202). */
    fun transcript(id: String): ApiResult<ItemTranscript?>
}

/** Local file access for the upload machine. */
interface ContentSource {
    fun exists(path: String): Boolean
    fun size(path: String): Long
    fun chunk(path: String, offset: Long, length: Long): ChunkBody
    fun sha256(path: String): String
}

enum class UpStep { REGISTER, UPLOAD, COMPLETE, DONE, FAILED }

/** Upload progress of one item; persisted by the app after every step. */
data class UploadRecord(
    val meta: ItemMeta,
    val path: String,
    val step: UpStep = UpStep.REGISTER,
    val sentBytes: Long = 0,
    val attempts: Int = 0,
    val nextAttemptMs: Long = 0,
    val lastError: String? = null,
    val hashFailures: Int = 0,
    val confirmedMs: Long? = null,
    val serverState: String? = null,
)

enum class Signal {
    /** Do the next step of this item right away. */
    CONTINUE,

    /** Backoff set in nextAttemptMs; move on to other work. */
    WAIT,

    /** 401: the token is wrong. Pause the whole queue until settings change. */
    AUTH,

    /** stored:true received. The local file may be deleted once the retention rule allows. */
    DONE,

    /** Needs a person; the file is kept. */
    FAILED,
}

data class StepResult(val record: UploadRecord, val signal: Signal)

/** Exponential backoff with jitter: 2 s, 4 s, 8 s … capped at 5 min. */
class Backoff(
    private val baseMs: Long = 2_000,
    private val maxMs: Long = 300_000,
    private val random: Random = Random.Default,
) {
    fun delayMs(attempt: Int): Long {
        val n = attempt.coerceIn(1, 30)
        var d = baseMs
        repeat(n - 1) { d = (d * 2).coerceAtMost(maxMs) }
        val jitter = 0.8 + random.nextDouble() * 0.4
        return (d * jitter).toLong().coerceIn(1, maxMs)
    }
}

/**
 * The item upload state machine of protocol.md 3.1 to 3.3. One call to [step] makes at most one
 * request and returns the new record. It never marks an item DONE without `stored:true`.
 */
class UploadMachine(
    private val api: BridgeApi,
    private val files: ContentSource,
    private val clock: () -> Long,
    private val backoff: Backoff = Backoff(),
    private val maxChunk: () -> Long = { Protocol.DEFAULT_MAX_CHUNK },
) {
    fun step(rec: UploadRecord): StepResult = when (rec.step) {
        UpStep.REGISTER -> register(rec)
        UpStep.UPLOAD -> upload(rec)
        UpStep.COMPLETE -> complete(rec)
        UpStep.DONE -> StepResult(rec, Signal.DONE)
        UpStep.FAILED -> StepResult(rec, Signal.FAILED)
    }

    private fun register(rec: UploadRecord): StepResult {
        if (!files.exists(rec.path)) return fail(rec, "file_missing")
        return when (val r = api.register(rec.meta)) {
            is ApiResult.Ok -> {
                val st = r.value
                val state = ItemStates.advance(rec.serverState, st.state)
                if (st.stored) done(rec.copy(serverState = state))
                else next(rec.copy(step = UpStep.UPLOAD, sentBytes = clamp(st.receivedBytes ?: 0, rec), serverState = state))
            }
            is ApiResult.Http -> when {
                r.code == 401 || r.code == 403 -> auth(rec)
                r.code == 409 && r.error.code == "id_conflict" -> fail(rec, "id_conflict")
                r.code == 413 -> fail(rec, "too_large")
                else -> retry(rec, "register ${r.code} ${r.error.code ?: ""}".trim())
            }
            is ApiResult.NetFail -> retry(rec, r.message)
        }
    }

    private fun upload(rec: UploadRecord): StepResult {
        if (!files.exists(rec.path)) return fail(rec, "file_missing")
        val total = rec.meta.sizeBytes
        if (rec.sentBytes >= total) return next(rec.copy(step = UpStep.COMPLETE, sentBytes = total))
        val len = minOf(maxChunk().coerceAtLeast(1), total - rec.sentBytes)
        val body = files.chunk(rec.path, rec.sentBytes, len)
        return when (val r = api.putContent(rec.meta.id, rec.sentBytes, total, body)) {
            is ApiResult.Ok -> {
                val got = clamp(r.value, rec)
                val step = if (got >= total) UpStep.COMPLETE else UpStep.UPLOAD
                next(rec.copy(step = step, sentBytes = got, attempts = 0, lastError = null))
            }
            is ApiResult.Http -> when {
                r.code == 409 && r.error.receivedBytes != null -> {
                    // offset_mismatch: the server says where to continue (typically a chunk whose
                    // answer was lost). Moving there is progress, so it goes on at once; a server
                    // that keeps naming the offset just sent gets backoff instead of a tight loop.
                    val at = clamp(r.error.receivedBytes, rec)
                    if (at != rec.sentBytes) next(rec.copy(sentBytes = at, attempts = 0, nextAttemptMs = 0, lastError = "offset_mismatch"))
                    else retry(rec, "offset_mismatch")
                }
                r.code == 404 -> next(rec.copy(step = UpStep.REGISTER, sentBytes = 0, lastError = "not_found"))
                r.code == 401 || r.code == 403 -> auth(rec)
                else -> retry(rec, "upload ${r.code} ${r.error.code ?: ""}".trim())
            }
            // Only whole chunks count: keep sentBytes; a 409 will correct it if the server got more.
            is ApiResult.NetFail -> retry(rec, r.message)
        }
    }

    private fun complete(rec: UploadRecord): StepResult = when (val r = api.complete(rec.meta.id)) {
        is ApiResult.Ok -> {
            val state = ItemStates.advance(rec.serverState, r.value.state)
            if (r.value.stored) done(rec.copy(serverState = state)) else retry(rec.copy(serverState = state), "not_stored_yet")
        }
        is ApiResult.Http -> when {
            r.code == 409 -> {
                val at = clamp(r.error.receivedBytes ?: 0, rec)
                next(rec.copy(step = UpStep.UPLOAD, sentBytes = at, lastError = "incomplete"))
            }
            r.code == 422 -> hashMismatch(rec)
            r.code == 404 -> next(rec.copy(step = UpStep.REGISTER, sentBytes = 0, lastError = "not_found"))
            r.code == 401 || r.code == 403 -> auth(rec)
            else -> retry(rec, "complete ${r.code} ${r.error.code ?: ""}".trim())
        }
        is ApiResult.NetFail -> retry(rec, r.message)
    }

    private fun hashMismatch(rec: UploadRecord): StepResult {
        val failures = rec.hashFailures + 1
        val local = runCatching { files.sha256(rec.path) }.getOrNull()
        if (local != null && !local.equals(rec.meta.sha256, ignoreCase = true)) {
            return fail(rec.copy(hashFailures = failures), "local_file_changed")
        }
        if (failures >= MAX_HASH_FAILURES) return fail(rec.copy(hashFailures = failures), "hash_mismatch")
        // The server cleared what it had; start over from byte 0.
        return next(rec.copy(step = UpStep.UPLOAD, sentBytes = 0, hashFailures = failures, lastError = "hash_mismatch"))
    }

    private fun clamp(v: Long, rec: UploadRecord) = v.coerceIn(0, rec.meta.sizeBytes)

    private fun next(rec: UploadRecord) = StepResult(rec, Signal.CONTINUE)

    private fun done(rec: UploadRecord) = StepResult(
        rec.copy(step = UpStep.DONE, sentBytes = rec.meta.sizeBytes, confirmedMs = clock(), attempts = 0, nextAttemptMs = 0, lastError = null),
        Signal.DONE,
    )

    private fun fail(rec: UploadRecord, why: String) = StepResult(rec.copy(step = UpStep.FAILED, lastError = why), Signal.FAILED)

    private fun auth(rec: UploadRecord) = StepResult(rec.copy(lastError = "unauthorized"), Signal.AUTH)

    private fun retry(rec: UploadRecord, why: String): StepResult {
        val attempts = rec.attempts + 1
        return StepResult(rec.copy(attempts = attempts, nextAttemptMs = clock() + backoff.delayMs(attempts), lastError = why), Signal.WAIT)
    }

    companion object {
        const val MAX_HASH_FAILURES = 3
    }
}

/** Outgoing chat message delivery (protocol.md section 4). */
enum class MsgState { WAIT_ITEM, PENDING, SENT, FAILED }

data class OutMessage(
    val id: String,
    val botId: String,
    val createdAt: String,
    val text: String?,
    val itemId: String?,
    val state: MsgState,
    val attempts: Int = 0,
    val nextAttemptMs: Long = 0,
    val lastError: String? = null,
    /** Photos and clips attached (spec 0.5.0 section 2). */
    val attachments: List<String> = emptyList(),
)

class MessageMachine(
    private val api: BridgeApi,
    private val clock: () -> Long,
    private val backoff: Backoff = Backoff(),
) {
    fun step(m: OutMessage): Pair<OutMessage, Signal> {
        if (m.state != MsgState.PENDING) return m to if (m.state == MsgState.SENT) Signal.DONE else Signal.WAIT
        return when (val r = api.postMessage(m.id, m.botId, m.createdAt, m.text, m.itemId, m.attachments)) {
            is ApiResult.Ok -> m.copy(state = MsgState.SENT, lastError = null) to Signal.DONE
            is ApiResult.Http -> when {
                r.code == 401 || r.code == 403 -> m.copy(lastError = "unauthorized") to Signal.AUTH
                // An attachment (or a clip's key frame) is not stored yet: the same message again when
                // the bridge says (Retry-After), never a second one, and never given up.
                r.code == 409 && r.error.code == INCOMPLETE -> {
                    val a = m.attempts + 1
                    m.copy(attempts = a, nextAttemptMs = clock() + incompleteDelayMs(r.error.retryAfterS, a), lastError = INCOMPLETE) to Signal.WAIT
                }
                r.code == 400 || r.code == 409 || r.code == 422 -> m.copy(state = MsgState.FAILED, lastError = r.error.code ?: "http ${r.code}") to Signal.FAILED
                else -> retry(m, "http ${r.code}")
            }
            is ApiResult.NetFail -> retry(m, r.message)
        }
    }

    private fun retry(m: OutMessage, why: String): Pair<OutMessage, Signal> {
        val a = m.attempts + 1
        return m.copy(attempts = a, nextAttemptMs = clock() + backoff.delayMs(a), lastError = why) to Signal.WAIT
    }

    /** After 409 `incomplete`: what `Retry-After` says (1 s to 5 min), else the usual backoff, at most [INCOMPLETE_MAX_MS]. */
    fun incompleteDelayMs(retryAfterS: Long?, attempt: Int): Long =
        retryAfterS?.let { (it * 1000).coerceIn(1_000, 300_000) } ?: backoff.delayMs(attempt).coerceAtMost(INCOMPLETE_MAX_MS)

    companion object {
        const val INCOMPLETE = "incomplete"

        /** Without a `Retry-After`, a message waiting for its pictures is tried again at least this often. */
        const val INCOMPLETE_MAX_MS = 30_000L
    }
}

/** When local files may go, and what may be sent on the current network. */
object LocalPolicy {
    const val DAY_MS = 86_400_000L

    /** Only after stored:true, and only once the content is older than [retentionDays]. */
    fun mayDeleteLocal(step: UpStep, createdMs: Long, now: Long, retentionDays: Int): Boolean =
        step == UpStep.DONE && now - createdMs >= retentionDays.coerceAtLeast(0) * DAY_MS

    /** "video on wi-fi only": a video waits while the network is metered. Everything else goes at once. */
    fun mayUploadNow(kind: String, videoWifiOnly: Boolean, online: Boolean, metered: Boolean): Boolean =
        online && !(kind == Kinds.VIDEO && videoWifiOnly && metered)
}

/**
 * Which local copies housekeeping (and "clean up" in settings) deletes, and in what order. Recordings,
 * clips, keyframes and voice go as before: stored on the Mac and older than the retention days.
 * Photos stay for the album and are only deleted when free space is below [SpaceRule.KEEP_PHOTOS_FREE]:
 * the oldest stored photos past the retention days first, until enough is free again.
 * Nothing the Mac has not stored (up_step DONE) is ever chosen.
 */
object Retention {
    /** One local file: [bytes] is what deleting it gives back. */
    data class Copy(val id: String, val kind: String, val step: UpStep, val createdMs: Long, val bytes: Long)

    fun plan(copies: List<Copy>, now: Long, retentionDays: Int, freeBytes: Long, floor: Long = SpaceRule.KEEP_PHOTOS_FREE): List<Copy> {
        val due = copies.filter { LocalPolicy.mayDeleteLocal(it.step, it.createdMs, now, retentionDays) }
        val out = due.filter { it.kind != Kinds.PHOTO }.sortedWith(compareBy({ it.createdMs }, { it.id })).toMutableList()
        // What is free once those are gone; photos only go while that is still below the floor.
        var free = freeBytes + out.sumOf { it.bytes.coerceAtLeast(0) }
        for (p in due.filter { it.kind == Kinds.PHOTO }.sortedWith(compareBy({ it.createdMs }, { it.id }))) {
            if (free >= floor) break
            out += p
            free += p.bytes.coerceAtLeast(0)
        }
        return out
    }
}
