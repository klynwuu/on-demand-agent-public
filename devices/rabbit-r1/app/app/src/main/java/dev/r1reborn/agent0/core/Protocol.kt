package dev.r1reborn.agent0.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Wire model of docs/protocol.md v1 (at the repository root). Parsing never throws on unknown fields, and unknown
 * `kind`, `type` or `state` values come through as raw strings so callers can skip them safely.
 */
object Protocol {
    const val VERSION = 1

    const val DEFAULT_MAX_CHUNK = 4L * 1024 * 1024
    const val DEFAULT_VIDEO_MAX_MS = 30_000L
    const val DEFAULT_MAX_ITEM = 2L * 1024 * 1024 * 1024
    const val DEFAULT_BOT = "agent"

    // ---------- config ----------

    fun parseConfig(text: String): BridgeConfig? = try {
        val o = JSONObject(text)
        val bots = mutableListOf<Bot>()
        o.optJSONArray("bots")?.let { arr ->
            for (i in 0 until arr.length()) {
                val b = arr.optJSONObject(i) ?: continue
                val id = str(b, "id") ?: continue
                bots += Bot(
                    id = id,
                    name = str(b, "name") ?: id,
                    isDefault = b.optBoolean("default", false),
                    ready = b.optBoolean("ready", true),
                )
            }
        }
        val limits = o.optJSONObject("limits")
        val features = o.optJSONObject("features")
        BridgeConfig(
            protocol = o.optInt("protocol", VERSION),
            serverTime = str(o, "server_time"),
            bots = bots,
            maxChunkBytes = positive(limits, "max_chunk_bytes") ?: DEFAULT_MAX_CHUNK,
            videoMaxMs = positive(limits, "video_max_ms") ?: DEFAULT_VIDEO_MAX_MS,
            maxItemBytes = positive(limits, "max_item_bytes") ?: DEFAULT_MAX_ITEM,
            speech = features?.optBoolean("speech", false) == true,
            crop = features?.optBoolean("crop", false) == true,
            storeOnly = features?.optBoolean("store_only", false) == true,
            attach = features?.optBoolean("attach", false) == true,
            transcript = features?.optBoolean("transcript", false) == true,
            raw = text,
        )
    } catch (_: JSONException) {
        null
    }

    // ---------- items ----------

    fun itemRegistration(m: ItemMeta): String = JSONObject().apply {
        put("id", m.id)
        put("kind", m.kind)
        put("bot_id", m.botId)
        put("created_at", m.createdAt)
        put("mime", m.mime)
        put("size_bytes", m.sizeBytes)
        put("sha256", m.sha256)
        putOrNull("duration_ms", m.durationMs)
        putOrNull("parent_id", m.parentId)
        putOrNull("offset_ms", m.offsetMs)
        putOrNull("group_id", m.groupId)
        putOrNull("part", m.part)
        putOrNull("parts", m.parts)
        putOrNull("lens", m.lens)
        // Spec 0.5.0 section 1: only ever sent as false, for a top-level photo, every part of a clip
        // and that clip's key frames (protocol 3.1).
        val shot = m.parentId == null && (m.kind == Kinds.PHOTO || m.kind == Kinds.VIDEO)
        if (!m.toBot && (shot || m.kind == Kinds.KEYFRAME)) put("to_bot", false)
    }.toString()

    fun parseItemStatus(text: String): ItemStatus? = try {
        itemStatus(JSONObject(text))
    } catch (_: JSONException) {
        null
    }

    fun itemStatus(o: JSONObject): ItemStatus? {
        val id = str(o, "id") ?: return null
        return ItemStatus(
            id = id,
            kind = str(o, "kind"),
            state = str(o, "state"),
            stored = o.optBoolean("stored", false),
            receivedBytes = if (o.has("received_bytes") && !o.isNull("received_bytes")) o.optLong("received_bytes", 0) else null,
            transcript = str(o, "transcript"),
            error = errorText(o),
            updatedAt = str(o, "updated_at"),
        )
    }

    /** `{"received_bytes":N}` from a successful PUT. */
    fun parseReceived(text: String): Long? = try {
        val o = JSONObject(text)
        if (o.has("received_bytes") && !o.isNull("received_bytes")) o.getLong("received_bytes") else null
    } catch (_: JSONException) {
        null
    }

    // ---------- errors ----------

    /** `{"error":{"code":"…","message":"…", …extra}}`. Extra `received_bytes` may sit inside or beside `error`. */
    fun parseError(text: String?): ApiError {
        if (text.isNullOrBlank()) return ApiError(null, null, null)
        return try {
            val o = JSONObject(text)
            val e = o.optJSONObject("error")
            val received = longOrNull(e, "received_bytes") ?: longOrNull(o, "received_bytes")
            ApiError(
                code = e?.let { str(it, "code") }, message = e?.let { str(it, "message") }, receivedBytes = received,
                itemId = e?.let { str(it, "item_id") } ?: str(o, "item_id"),
            )
        } catch (_: JSONException) {
            ApiError(null, text.take(200), null)
        }
    }

    // ---------- messages ----------

    fun messageBody(
        id: String, botId: String, createdAt: String, text: String?, itemId: String?,
        attachments: List<String> = emptyList(),
    ): String =
        JSONObject().apply {
            put("id", id)
            put("bot_id", botId)
            put("created_at", createdAt)
            putOrNull("text", text)
            putOrNull("item_id", itemId)
            // Spec 0.5.0 section 2: only when there are any, so an older bridge sees the same body as before.
            if (attachments.isNotEmpty()) put("attachments", JSONArray(attachments))
        }.toString()

    // ---------- transcripts ----------

    /**
     * `GET /v1/items/{id}/transcript` 200 (spec 0.5.0 section 4.1). Sentences without text are
     * skipped; `t` is null when the recogniser gave no times (`timed` false), and is ignored then.
     */
    fun parseTranscript(text: String): ItemTranscript? = try {
        val o = JSONObject(text)
        val timed = o.optBoolean("timed", false)
        val list = ArrayList<ItemTranscript.Segment>()
        o.optJSONArray("segments")?.let { arr ->
            for (i in 0 until arr.length()) {
                val seg = arr.optJSONObject(i) ?: continue
                val words = str(seg, "text")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                list += ItemTranscript.Segment(if (timed) longOrNull(seg, "t")?.coerceAtLeast(0) else null, words)
            }
        }
        ItemTranscript(id = str(o, "id"), durationMs = longOrNull(o, "duration_ms"), timed = timed, segments = list)
    } catch (_: JSONException) {
        null
    }

    /** The same, as kept on the R1 (the 200 body is kept as received). */
    fun transcriptJson(t: ItemTranscript): String = JSONObject().apply {
        putOrNull("id", t.id)
        putOrNull("duration_ms", t.durationMs)
        put("timed", t.timed)
        put("segments", JSONArray().apply {
            for (s in t.segments) put(JSONObject().apply { putOrNull("t", s.t); put("text", s.text) })
        })
    }.toString()

    // ---------- events ----------

    fun parseEvents(text: String): EventsPage? = try {
        val o = JSONObject(text)
        val list = mutableListOf<BridgeEvent>()
        val arr: JSONArray? = o.optJSONArray("events")
        if (arr != null) for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            list += event(e)
        }
        val cursor = if (o.has("cursor") && !o.isNull("cursor")) o.optLong("cursor", -1) else -1
        val maxSeq = list.maxOfOrNull { it.seq } ?: -1
        EventsPage(cursor = if (cursor >= 0) cursor else maxSeq, events = list)
    } catch (_: JSONException) {
        null
    }

    private fun event(e: JSONObject): BridgeEvent {
        val seq = e.optLong("seq", -1)
        return when (val type = str(e, "type")) {
            "item" -> e.optJSONObject("item")?.let { itemStatus(it) }?.let { BridgeEvent.Item(seq, it) }
                ?: BridgeEvent.Unknown(seq, type)
            "message" -> e.optJSONObject("message")?.let { message(it) }?.let { BridgeEvent.Message(seq, it) }
                ?: BridgeEvent.Unknown(seq, type)
            else -> BridgeEvent.Unknown(seq, type)
        }
    }

    private fun message(m: JSONObject): ChatMessage? {
        val id = str(m, "id") ?: return null
        return ChatMessage(
            id = id,
            role = str(m, "role") ?: "bot",
            botId = str(m, "bot_id"),
            text = str(m, "text"),
            createdAt = str(m, "created_at"),
            replyTo = str(m, "reply_to"),
            itemId = str(m, "item_id"),
            style = str(m, "style")?.let(SpeechRules::style),
            attachments = strings(m, "attachments"),
        )
    }

    // ---------- helpers ----------

    /** A string value, or null when absent or JSON null (org.json's optString would give "null"). */
    fun str(o: JSONObject?, key: String): String? {
        if (o == null || !o.has(key) || o.isNull(key)) return null
        val v = o.opt(key)
        return v as? String ?: v?.toString()
    }

    /** A list of strings; anything else in it is skipped, and an absent or broken list is empty. */
    fun strings(o: JSONObject?, key: String): List<String> {
        val arr = o?.optJSONArray(key) ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i -> arr.opt(i) as? String }
    }

    private fun errorText(o: JSONObject): String? {
        if (!o.has("error") || o.isNull("error")) return null
        val v = o.opt("error")
        return when (v) {
            is JSONObject -> str(v, "message") ?: str(v, "code")
            else -> v?.toString()
        }
    }

    private fun longOrNull(o: JSONObject?, key: String): Long? =
        if (o != null && o.has(key) && !o.isNull(key)) o.optLong(key) else null

    private fun positive(o: JSONObject?, key: String): Long? = longOrNull(o, key)?.takeIf { it > 0 }

    private fun JSONObject.putOrNull(key: String, v: Any?) {
        put(key, v ?: JSONObject.NULL)
    }
}

data class Bot(val id: String, val name: String, val isDefault: Boolean, val ready: Boolean)

data class BridgeConfig(
    val protocol: Int,
    val serverTime: String?,
    val bots: List<Bot>,
    val maxChunkBytes: Long,
    val videoMaxMs: Long,
    val maxItemBytes: Long,
    /** `features.speech`: replies can be fetched as audio (spec 0.4.0 section 5). An older bridge has no `features`. */
    val speech: Boolean = false,
    /** `features.crop`: `PUT /v1/items/{id}/crop` is understood (spec 0.4.0 section 4.2). */
    val crop: Boolean = false,
    /** `features.store_only`: a photo or clip may be registered with `"to_bot": false` (spec 0.5.0 section 1). */
    val storeOnly: Boolean = false,
    /** `features.attach`: a message may carry `attachments` (spec 0.5.0 section 2). */
    val attach: Boolean = false,
    /** `features.transcript`: `GET /v1/items/{id}/transcript` for recordings (spec 0.5.0 section 4.1). */
    val transcript: Boolean = false,
    /** The response as received, for the offline cache. */
    val raw: String? = null,
)

/** What the app registers in `POST /v1/items`. */
data class ItemMeta(
    val id: String,
    val kind: String,
    val botId: String,
    val createdAt: String,
    val mime: String,
    val sizeBytes: Long,
    val sha256: String,
    val durationMs: Long? = null,
    val parentId: String? = null,
    val offsetMs: Long? = null,
    val groupId: String? = null,
    val part: Int? = null,
    val parts: Int? = null,
    val lens: String? = null,
    /** False: stored on the Mac only, never handed to the bot (spec 0.5.0 section 1). */
    val toBot: Boolean = true,
)

/** Section 3.4 item state. */
data class ItemStatus(
    val id: String,
    val kind: String?,
    val state: String?,
    val stored: Boolean,
    val receivedBytes: Long?,
    val transcript: String?,
    val error: String?,
    val updatedAt: String?,
)

data class ApiError(
    val code: String?,
    val message: String?,
    val receivedBytes: Long?,
    /** The `Retry-After` header in seconds (409 `incomplete` of a message, protocol section 4). */
    val retryAfterS: Long? = null,
    /** The item a 409 `incomplete` message still waits for. */
    val itemId: String? = null,
)

/** A recording file's transcript (spec 0.5.0 section 4.1); `t` from the start of this file. */
data class ItemTranscript(val id: String?, val durationMs: Long?, val timed: Boolean, val segments: List<Segment>) {
    data class Segment(val t: Long?, val text: String)
}

data class ChatMessage(
    val id: String,
    val role: String,
    val botId: String?,
    val text: String?,
    val createdAt: String?,
    val replyTo: String?,
    val itemId: String?,
    /** 0.4.0: "voice" (shown as a voice message) or "text"; null from an older bridge (text). */
    val style: String? = null,
    /** 0.5.0: the photos and clips the owner attached to their own message; empty otherwise. */
    val attachments: List<String> = emptyList(),
)

sealed class BridgeEvent(open val seq: Long) {
    data class Item(override val seq: Long, val item: ItemStatus) : BridgeEvent(seq)
    data class Message(override val seq: Long, val message: ChatMessage) : BridgeEvent(seq)
    data class Unknown(override val seq: Long, val type: String?) : BridgeEvent(seq)
}

data class EventsPage(val cursor: Long, val events: List<BridgeEvent>)

/** The item `state` ladder of section 3.4. Unknown values rank as null and never move progress backwards. */
object ItemStates {
    private val order = listOf("receiving", "stored", "transcribing", "transcribed", "forwarded", "replied")

    fun rank(state: String?): Int? = order.indexOf(state).takeIf { it >= 0 }

    /** The further of two states; an unknown new state keeps the old one. */
    fun advance(old: String?, new: String?): String? {
        val n = rank(new) ?: return old
        val o = rank(old) ?: return new
        return if (n >= o) new else old
    }
}

object Kinds {
    const val RECORDING = "recording"
    const val PHOTO = "photo"
    const val VIDEO = "video"
    const val KEYFRAME = "keyframe"
    const val VOICE = "voice"

    fun mime(kind: String): String = when (kind) {
        RECORDING, VOICE -> "audio/aac"
        PHOTO, KEYFRAME -> "image/jpeg"
        VIDEO -> "video/mp4"
        else -> "application/octet-stream"
    }

    /** Upload order: chat voice first, then small pictures, then long media. */
    fun priority(kind: String): Int = when (kind) {
        VOICE -> 0
        PHOTO -> 1
        KEYFRAME -> 2
        RECORDING -> 3
        VIDEO -> 4
        else -> 5
    }
}
