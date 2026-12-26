package dev.r1reborn.agent0.core

/**
 * Bot replies read aloud (spec 0.4.0 section 5). The decisions only; the player and the HTTP
 * calls are in rec.Speech.
 */
object SpeechRules {
    /** Only replies that arrived within this are read on their own; older ones (after a reconnect) are not. */
    const val MAX_AGE_MS = 5 * 60_000L

    /** The cache of fetched audio in the app's cache directory. */
    const val CACHE_LIMIT_BYTES = 20L * 1024 * 1024

    /** How long the bridge may hold one request (`wait`, 0..25 s). */
    const val WAIT_S = 20

    /** 202 "working" this many times in a row: given up (about 3 minutes). */
    const val MAX_POLLS = 9

    /** Replies that arrive while recording, filming or holding to talk: read afterwards, at most this many (the latest). */
    const val AFTER_BUSY_MAX = 3

    /** What the device's current audio output is, for automatic reading. */
    enum class Output { SPEAKER, EXTERNAL }

    /** What happens to a reply that just arrived. */
    enum class Arrival {
        /** Read now (or after the ones already waiting). */
        READ,

        /** Recording, filming or holding to talk: read when that is over (only the latest [AFTER_BUSY_MAX]). */
        AFTER_BUSY,

        /** Not read on its own: the play key is still there. */
        NO,
    }

    /**
     * A reply that just arrived, whatever its style (section 5.0): read on its own only with speech
     * offered by the bridge, the setting on, headphones or a speaker connected, and the reply new
     * (not one caught up after a reconnect). [createdMs] is the bridge's time, [nowMs] the R1's.
     * Its age counts when it arrives; how long a recording keeps it waiting does not.
     */
    fun onArrival(feature: Boolean, setting: Boolean, output: Output, busy: Boolean, createdMs: Long, nowMs: Long): Arrival = when {
        !feature || !setting || output != Output.EXTERNAL -> Arrival.NO
        nowMs - createdMs > MAX_AGE_MS || createdMs - nowMs > MAX_AGE_MS -> Arrival.NO
        busy -> Arrival.AFTER_BUSY
        else -> Arrival.READ
    }

    /** A reply that arrived with the screen off is prepared if the screen is still off this much later (spec 0.5.0 section 3). */
    const val PREPARE_AFTER_MS = 3_000L

    /** At most this many replies are prepared at a time: the latest. */
    const val PREPARE_MAX = 3

    /** The processor is kept awake for at most this long per reply being prepared. */
    const val PREPARE_WAKE_MS = 60_000L

    /**
     * Whether a reply's audio is fetched into the cache without a sound (spec 0.5.0 section 3): the
     * screen is off (at arrival, and again [PREPARE_AFTER_MS] later), the Mac offers speech, the
     * reply will not be read on its own (no headphones, or reading switched off), it is at most
     * [MAX_AGE_MS] old, and its audio is not on the R1 yet. Recording or filming does not matter:
     * it is only a download.
     */
    fun prepare(feature: Boolean, setting: Boolean, output: Output, screenOn: Boolean, cached: Boolean, createdMs: Long, nowMs: Long): Boolean = when {
        !feature || screenOn || cached -> false
        setting && output == Output.EXTERNAL -> false
        else -> nowMs - createdMs <= MAX_AGE_MS && createdMs - nowMs <= MAX_AGE_MS
    }

    /** What a reply's play key shows. */
    enum class Key { PLAY, PREPARING, STOP }

    /** [current] is the reply being fetched or played, [playing] whether its sound has started. */
    fun key(id: String, current: String?, playing: Boolean): Key = when {
        current != id -> Key.PLAY
        playing -> Key.STOP
        else -> Key.PREPARING
    }

    /** The message event's `style`: "voice" or "text"; anything else (or none, from an older bridge) is text. */
    fun style(wire: String?): String = if (wire?.trim()?.lowercase() == VOICE) VOICE else TEXT

    const val VOICE = "voice"
    const val TEXT = "text"

    /** What to do with an answer to `GET /v1/messages/{id}/speech`. */
    enum class Next {
        /** 200: the file is there, play it. */
        PLAY,

        /** 202: ask again (the bridge waits up to [WAIT_S] each time). */
        ASK_AGAIN,

        /** 404 or 422: there is nothing to read for this one; no message. */
        NOTHING,

        /** 503: no speech on the Mac right now; tell the owner once, stop trying. */
        UNAVAILABLE,

        /** Anything else (network gone, 401, 5xx, too many 202): give up on this one quietly. */
        GIVE_UP,
    }

    /** [code] is the HTTP status, 0 if the network failed; [polls] counts the 202s already seen for this reply. */
    fun next(code: Int, error: String?, polls: Int): Next = when {
        code == 200 -> Next.PLAY
        code == 202 -> if (polls + 1 < MAX_POLLS) Next.ASK_AGAIN else Next.GIVE_UP
        code == 404 || code == 422 || error == "nothing_to_say" || error == "not_found" -> Next.NOTHING
        code == 503 || error == "speech_unavailable" -> Next.UNAVAILABLE
        else -> Next.GIVE_UP
    }

    data class CachedFile(val name: String, val bytes: Long, val modifiedMs: Long)

    /** Which cached files to delete so the rest stays under [limit], oldest first; [keep] (playing now) never. */
    fun trim(files: List<CachedFile>, limit: Long = CACHE_LIMIT_BYTES, keep: String? = null): List<String> {
        var total = files.sumOf { it.bytes }
        if (total <= limit) return emptyList()
        val out = ArrayList<String>()
        for (f in files.sortedWith(compareBy({ it.modifiedMs }, { it.name }))) {
            if (total <= limit) break
            if (f.name == keep) continue
            out += f.name
            total -= f.bytes
        }
        return out
    }

    /** The cache file of a reply: its id, made safe as a file name. */
    fun fileName(messageId: String): String = messageId.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }.joinToString("") + ".m4a"
}

/**
 * Replies waiting to be read, in the order they arrived; each one once. A reply that is playing
 * or was played is not queued again. While recording, filming or holding to talk, only the latest
 * [SpeechRules.AFTER_BUSY_MAX] wait; they are read when that is over.
 */
class SpeechQueue(private val remember: Int = 200) {
    private val waiting = ArrayDeque<String>()
    private val seen = LinkedHashSet<String>()

    val size: Int get() = waiting.size

    /** False if it is already waiting or was taken before. [busy]: it waits for a recording, keeping the latest few. */
    fun add(id: String, busy: Boolean = false): Boolean {
        if (id in seen) return false
        seen += id
        while (seen.size > remember) seen.remove(seen.first())
        waiting.addLast(id)
        if (busy) keepLatest()
        return true
    }

    fun next(): String? = waiting.removeFirstOrNull()

    /** A recording, a clip or holding to talk starts: what waits is read afterwards, only the latest few. */
    fun keepLatest(max: Int = SpeechRules.AFTER_BUSY_MAX) {
        while (waiting.size > max) waiting.removeFirst()
    }

    /** Everything waiting is dropped (the owner pressed stop, or switched reading off). */
    fun clear() {
        waiting.clear()
    }

    /** What waits, in order (for tests and the log). */
    fun waiting(): List<String> = waiting.toList()

    fun contains(id: String): Boolean = id in waiting
}

/**
 * Replies to prepare while the screen is off (spec 0.5.0 section 3), one at a time: at most
 * [SpeechRules.PREPARE_MAX] together, counting the one being fetched, and always the latest. Each
 * reply is tried once; a failure is not tried again (the play key fetches it as before).
 */
class PrepareQueue(private val max: Int = SpeechRules.PREPARE_MAX, private val remember: Int = 200) {
    private val waiting = ArrayDeque<String>()
    private val tried = LinkedHashSet<String>()

    /** The one being fetched now; null when idle. */
    var running: String? = null
        private set

    /** False if it waits already or was tried. Older ones that no longer fit are dropped. */
    fun add(id: String): Boolean {
        if (id in tried || id in waiting || id == running) return false
        waiting.addLast(id)
        val room = max - if (running != null) 1 else 0
        while (waiting.size > room.coerceAtLeast(0)) waiting.removeFirst()
        return id in waiting
    }

    /** The next to fetch, now running; null if none waits or one is running. */
    fun start(): String? {
        if (running != null) return null
        val id = waiting.removeFirstOrNull() ?: return null
        running = id
        tried += id
        while (tried.size > remember) tried.remove(tried.first())
        return id
    }

    /** The running one is done (fetched or failed). */
    fun done() {
        running = null
    }

    fun waiting(): List<String> = waiting.toList()
}

/** Which outputs count as headphones or a speaker: Bluetooth, wired and USB ones, by AudioDeviceInfo type. */
object AudioOutputs {
    // AudioDeviceInfo.TYPE_* values, so this stays testable without Android.
    const val WIRED_HEADSET = 3
    const val WIRED_HEADPHONES = 4
    const val LINE_ANALOG = 5
    const val BLUETOOTH_SCO = 7
    const val BLUETOOTH_A2DP = 8
    const val USB_DEVICE = 11
    const val USB_HEADSET = 22
    const val HEARING_AID = 23
    const val BLE_HEADSET = 26
    const val BLE_SPEAKER = 27
    const val BLE_BROADCAST = 30

    private val EXTERNAL = setOf(
        WIRED_HEADSET, WIRED_HEADPHONES, LINE_ANALOG, BLUETOOTH_SCO, BLUETOOTH_A2DP, USB_DEVICE, USB_HEADSET,
        HEARING_AID, BLE_HEADSET, BLE_SPEAKER, BLE_BROADCAST,
    )
    private val BLUETOOTH = setOf(BLUETOOTH_SCO, BLUETOOTH_A2DP, HEARING_AID, BLE_HEADSET, BLE_SPEAKER, BLE_BROADCAST)

    fun external(type: Int): Boolean = type in EXTERNAL

    fun bluetooth(type: Int): Boolean = type in BLUETOOTH

    /** The name for the settings row: the first Bluetooth output's name, or null if none is connected. */
    fun bluetoothName(outputs: List<Pair<Int, String?>>): String? =
        outputs.firstOrNull { bluetooth(it.first) }?.let { it.second?.trim()?.takeIf(String::isNotEmpty) ?: "Bluetooth" }
}
