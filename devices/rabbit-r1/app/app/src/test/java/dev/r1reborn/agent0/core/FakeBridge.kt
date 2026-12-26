package dev.r1reborn.agent0.core

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.security.MessageDigest

/** In-memory r1-bridge that follows docs/protocol.md sections 3 and 4, with fault switches. */
class FakeBridge : BridgeApi {
    class Stored(val meta: ItemMeta) {
        val data = ByteArrayOutputStream()
        var stored = false
        var state = "receiving"
    }

    val items = LinkedHashMap<String, Stored>()
    val messages = LinkedHashMap<String, String?>()
    val log = mutableListOf<String>()

    // Fault switches.
    var unauthorized = false
    var offline = false
    /** Next N PUTs break mid-body: nothing of that chunk counts. */
    var dropNextPuts = 0
    /** Next N PUTs are stored but the response is lost. */
    var loseNextPutResponses = 0
    /** Flip a byte of the next stored chunk (hash mismatch at complete). */
    var corruptNextChunk = false
    /** Next N complete calls return stored:false (not yet fsynced). */
    var notStoredYet = 0
    var maxChunk = Long.MAX_VALUE

    private fun status(s: Stored) = ItemStatus(
        id = s.meta.id, kind = s.meta.kind, state = s.state, stored = s.stored,
        receivedBytes = s.data.size().toLong(), transcript = null, error = null, updatedAt = null,
    )

    private fun err(code: Int, c: String, received: Long? = null) = ApiResult.Http(code, ApiError(c, c, received))

    override fun health(): ApiResult<Unit> = if (offline) ApiResult.NetFail("offline") else ApiResult.Ok(200, Unit)

    override fun config(): ApiResult<BridgeConfig> = when {
        offline -> ApiResult.NetFail("offline")
        unauthorized -> err(401, "unauthorized")
        else -> ApiResult.Ok(200, BridgeConfig(1, null, listOf(Bot("agent", "Agent", true, true)), 4_194_304, 30_000, 2L shl 30))
    }

    override fun register(meta: ItemMeta): ApiResult<ItemStatus> {
        log += "register ${meta.id}"
        if (offline) return ApiResult.NetFail("offline")
        if (unauthorized) return err(401, "unauthorized")
        val old = items[meta.id]
        if (old != null) {
            if (old.meta.sha256 != meta.sha256) return err(409, "id_conflict")
            return ApiResult.Ok(200, status(old))
        }
        val s = Stored(meta)
        items[meta.id] = s
        return ApiResult.Ok(201, status(s))
    }

    override fun putContent(id: String, first: Long, total: Long, body: ChunkBody): ApiResult<Long> {
        log += "put $id $first+${body.length}"
        if (offline) return ApiResult.NetFail("offline")
        if (unauthorized) return err(401, "unauthorized")
        val s = items[id] ?: return err(404, "not_found")
        if (s.stored) return ApiResult.Ok(200, s.data.size().toLong())
        if (body.length > maxChunk) return err(413, "chunk_too_large")
        if (total != s.meta.sizeBytes) return err(400, "bad_range")
        if (first != s.data.size().toLong()) return err(409, "offset_mismatch", s.data.size().toLong())
        val buf = ByteArrayOutputStream()
        body.writeTo(buf)
        val bytes = buf.toByteArray()
        check(bytes.size.toLong() == body.length) { "body length ${bytes.size} != ${body.length}" }
        if (dropNextPuts > 0) {
            dropNextPuts--
            return ApiResult.NetFail("connection reset")
        }
        if (corruptNextChunk && bytes.isNotEmpty()) {
            corruptNextChunk = false
            bytes[0] = (bytes[0].toInt() xor 0xFF).toByte()
        }
        s.data.write(bytes)
        if (loseNextPutResponses > 0) {
            loseNextPutResponses--
            return ApiResult.NetFail("read timed out")
        }
        return ApiResult.Ok(200, s.data.size().toLong())
    }

    override fun complete(id: String): ApiResult<ItemStatus> {
        log += "complete $id"
        if (offline) return ApiResult.NetFail("offline")
        if (unauthorized) return err(401, "unauthorized")
        val s = items[id] ?: return err(404, "not_found")
        if (s.stored) return ApiResult.Ok(200, status(s))
        val got = s.data.size().toLong()
        if (got < s.meta.sizeBytes) return err(409, "incomplete", got)
        if (sha(s.data.toByteArray()) != s.meta.sha256) {
            s.data.reset()
            return err(422, "hash_mismatch")
        }
        if (notStoredYet > 0) {
            notStoredYet--
            return ApiResult.Ok(200, status(s))
        }
        s.stored = true
        s.state = "stored"
        return ApiResult.Ok(200, status(s))
    }

    override fun item(id: String): ApiResult<ItemStatus> =
        items[id]?.let { ApiResult.Ok(200, status(it)) } ?: err(404, "not_found")

    /** The `Retry-After` a 409 `incomplete` message answer carries; null: none. */
    var retryAfterS: Long? = null

    /** Attachments of each accepted message, as the bridge keeps them (the first time wins). */
    val attachments = LinkedHashMap<String, List<String>>()

    override fun postMessage(id: String, botId: String, createdAt: String, text: String?, itemId: String?, attachments: List<String>): ApiResult<Unit> {
        if (offline) return ApiResult.NetFail("offline")
        if (unauthorized) return err(401, "unauthorized")
        if (id in messages) return ApiResult.Ok(202, Unit)
        if (itemId != null && items[itemId]?.stored != true) return err(409, "item_not_stored")
        // Protocol section 4: 1 to 4 known photos or clips without a parent (any bot), no repeats, a
        // clip by its first part only; all stored with every part and key frame, else 409 incomplete.
        if (attachments.isNotEmpty()) {
            val known = attachments.map { items[it] }
            if (attachments.size > 4 || attachments.toSet().size != attachments.size ||
                known.any { it == null || it.meta.kind !in setOf(Kinds.PHOTO, Kinds.VIDEO) || it.meta.parentId != null || (it.meta.part ?: 1) > 1 }
            ) return err(422, "bad_attachment")
            val parts = known.filterNotNull().flatMap { a ->
                if (a.meta.groupId == null) listOf(a) else items.values.filter { it.meta.kind == Kinds.VIDEO && it.meta.groupId == a.meta.groupId }
            }
            val keyframes = items.values.filter { k -> k.meta.kind == Kinds.KEYFRAME && parts.any { it.meta.id == k.meta.parentId } }
            if (parts.any { !it.stored } || keyframes.any { !it.stored }) {
                return ApiResult.Http(409, ApiError("incomplete", null, null, retryAfterS = retryAfterS))
            }
        } else if (text == null && itemId == null) {
            return err(400, "invalid_message")
        }
        messages[id] = text
        this.attachments[id] = attachments
        return ApiResult.Ok(202, Unit)
    }

    /** Transcripts by item id; an id in [transcribing] answers 202. */
    val transcripts = HashMap<String, ItemTranscript>()
    val transcribing = HashSet<String>()

    override fun transcript(id: String): ApiResult<ItemTranscript?> = when {
        offline -> ApiResult.NetFail("offline")
        id in transcribing -> ApiResult.Ok(202, null)
        else -> transcripts[id]?.let { ApiResult.Ok(200, it) } ?: err(404, "not_found")
    }

    override fun events(after: Long, waitSec: Int): ApiResult<EventsPage> = ApiResult.Ok(200, EventsPage(after, emptyList()))

    /** Crop bodies received, by item id (the last one wins, as on the bridge). */
    val crops = HashMap<String, String>()

    override fun putCrop(id: String, json: String): ApiResult<Unit> {
        if (offline) return ApiResult.NetFail("offline")
        if (unauthorized) return err(401, "unauthorized")
        val it = items[id] ?: return err(404, "not_found")
        if (!it.stored) return err(409, "incomplete")
        crops[id] = json
        return ApiResult.Ok(200, Unit)
    }

    /** Speech: how many 202s to answer before the audio, and the audio itself; null = 503. */
    var speechWorking = 0
    var speechAudio: ByteArray? = byteArrayOf(1, 2, 3)

    override fun speech(id: String, waitSec: Int, out: java.io.File): ApiResult<Boolean> {
        if (offline) return ApiResult.NetFail("offline")
        val audio = speechAudio ?: return err(503, "speech_unavailable")
        if (speechWorking > 0) {
            speechWorking--
            return ApiResult.Ok(202, false)
        }
        out.writeBytes(audio)
        return ApiResult.Ok(200, true)
    }

    companion object {
        fun sha(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    }
}

/** Local files kept in memory. */
class MemFiles : ContentSource {
    val files = HashMap<String, ByteArray>()

    override fun exists(path: String) = files.containsKey(path)

    override fun size(path: String) = files.getValue(path).size.toLong()

    override fun chunk(path: String, offset: Long, length: Long): ChunkBody {
        val b = files.getValue(path)
        return object : ChunkBody {
            override val length = length

            override fun writeTo(out: OutputStream) = out.write(b, offset.toInt(), length.toInt())
        }
    }

    override fun sha256(path: String) = FakeBridge.sha(files.getValue(path))
}
