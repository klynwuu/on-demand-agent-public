package dev.r1reborn.agent0.core

/**
 * Photos and clips attached to one chat message (spec 0.5.0 section 2). The decisions only: the
 * picker and the strip are in ui.ChatActivity, the waiting message in data.MessageStore.
 */
object Attach {
    /** At most this many item ids in one message (protocol section 4). */
    const val MAX = 4

    /**
     * Whether [e] may be attached: a photo or clip, taken while any bot was chosen (attached, it is
     * for the bot of the chat), but not one taken during a recording (those carry a `parent_id` and
     * went to the bot with it). Recordings never (protocol section 4).
     */
    fun allowed(e: AlbumEntry): Boolean =
        !e.isRecording && e.parts.all { (it.kind == Kinds.PHOTO || it.kind == Kinds.VIDEO) && it.parentId == null }

    /**
     * The ids a message carries for [entries], in the order chosen: one per photo or clip, a clip in
     * several parts by its first part (the bridge refuses two parts of one clip).
     */
    fun ids(entries: List<AlbumEntry>): List<String> = entries.map { it.id }

    /** As kept in the messages table: comma separated (ids are UUIDs); null when there are none. */
    fun encode(ids: List<String>): String? = ids.filter { it.isNotBlank() }.takeIf { it.isNotEmpty() }?.joinToString(",")

    fun decode(text: String?): List<String> = text?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
}

/**
 * What is chosen for the next message, in the order chosen: the picker's selection and, once
 * confirmed, the strip above the input row. Kept by the app in memory only (spec: leaving the chat
 * keeps it, starting the app again clears it).
 */
class AttachPick(initial: List<AlbumEntry> = emptyList()) {
    private val list = ArrayList(initial)

    val entries: List<AlbumEntry> get() = list
    val size: Int get() = list.size
    val isEmpty: Boolean get() = list.isEmpty()
    val ids: List<String> get() = Attach.ids(list)

    fun contains(id: String): Boolean = list.any { it.id == id }

    /** Where [id] is in the order chosen (1-based, for the picker's number), or 0. */
    fun number(id: String): Int = list.indexOfFirst { it.id == id } + 1

    enum class Toggle { ADDED, REMOVED, FULL }

    /** A tap in the picker: chosen if fewer than four are, else [Toggle.FULL]; chosen again: taken out. */
    fun toggle(e: AlbumEntry): Toggle {
        val at = list.indexOfFirst { it.id == e.id }
        if (at >= 0) {
            list.removeAt(at)
            return Toggle.REMOVED
        }
        if (list.size >= Attach.MAX) return Toggle.FULL
        list += e
        return Toggle.ADDED
    }

    /** "✕" on a thumbnail of the strip. */
    fun remove(id: String): Boolean = list.removeAll { it.id == id }

    fun clear() = list.clear()

    fun set(other: AttachPick) {
        list.clear()
        list.addAll(other.list)
    }

    /**
     * The album changed (something deleted or cleaned up): what is no longer there drops out; the
     * rest take the album's current state (uploaded, crop, parts). True if anything dropped out.
     */
    fun retain(album: List<AlbumEntry>): Boolean {
        val now = album.associateBy { it.id }
        val before = list.size
        val kept = list.mapNotNull { e -> now[e.id]?.takeIf { Attach.allowed(it) } }
        list.clear()
        list.addAll(kept)
        return list.size != before
    }
}

/**
 * When an outgoing message that waits may be posted (protocol section 4 and spec 0.5.0 section 2):
 * the bridge refuses it (409 `incomplete`) until its voice item and every attachment are stored, a
 * clip with all its parts and key frames, and an album crop has to be there before, so the bot sees
 * the cropped picture. Until then it stays in the outbox ("waiting for upload"). The bridge may still answer
 * 409 for a while after (it gives a just-filmed clip time for its key frames): [MessageMachine]
 * then tries the same message again when the bridge says.
 */
object Outbox {
    enum class Go {
        /** Something it needs is not on the Mac yet. */
        WAIT,

        /** Post it now. */
        SEND,

        /** Something it needs failed to upload: shown as not sent ("retry" in settings tries again). */
        FAIL,
    }

    /**
     * One item the message needs on the Mac first: its upload step (null: no row any more, which
     * only happens long after the Mac stored it), whether its album crop is still to be sent, and
     * the upload steps of its key frames (clips).
     */
    data class Need(val step: UpStep?, val cropPending: Boolean = false, val keyframes: List<UpStep> = emptyList())

    /** [cropFeature]: the bridge takes crops; without it a crop is never sent, so nothing waits for one. */
    fun decide(needs: List<Need>, cropFeature: Boolean): Go {
        if (needs.any { n -> n.step == UpStep.FAILED || n.keyframes.any { it == UpStep.FAILED } }) return Go.FAIL
        val ready = needs.all { n ->
            (n.step == null || n.step == UpStep.DONE) && !(cropFeature && n.cropPending) && n.keyframes.all { it == UpStep.DONE }
        }
        return if (ready) Go.SEND else Go.WAIT
    }
}
