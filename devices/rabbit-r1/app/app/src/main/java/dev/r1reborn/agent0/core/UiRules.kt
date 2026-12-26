package dev.r1reborn.agent0.core

/** The two interface languages. Chinese unless English was chosen: the system language is never followed. */
enum class Language(val tag: String) {
    ZH("zh-CN"),
    EN("en");

    fun other(): Language = if (this == ZH) EN else ZH

    companion object {
        /**
         * The stored choice; null when nothing was chosen yet. Only English means English;
         * everything else, nothing included, is Chinese (the R1's system language is en-US, so
         * "follow the system" would be wrong).
         */
        fun fromTag(tag: String?): Language {
            val t = tag?.trim()?.lowercase().orEmpty()
            return if (t == "en" || t.startsWith("en-")) EN else ZH
        }
    }
}

/**
 * The tape reel of the recording screen. It turns one step of 6 degrees per whole second (a full
 * turn per minute) and never animates in between; its needle turns with it. A photo mark appears
 * at the top of the reel (12 o'clock) when the photo is taken and then travels round with the reel,
 * as in the mockup (mark at -m*6 degrees on a reel turned by t*6).
 */
object Reel {
    const val STEP_DEGREES = 6

    /** Rotation of the reel after [elapsedMs] of recording, 0..354. */
    fun turnDegrees(elapsedMs: Long): Float = ((elapsedMs.coerceAtLeast(0) / 1000) % 60 * STEP_DEGREES).toFloat()

    /** Where a mark made at [atMs] sits in the reel's own frame, 0..354. */
    fun markDegrees(atMs: Long): Float = ((360 - (atMs.coerceAtLeast(0) / 1000) % 60 * STEP_DEGREES) % 360).toFloat()

    /** Where that mark is on screen (0 = under the needle) once the recording is at [elapsedMs]. */
    fun screenDegrees(elapsedMs: Long, atMs: Long): Float = (turnDegrees(elapsedMs) + markDegrees(atMs)) % 360
}

/**
 * The home screen's six keys, in wheel order: top to bottom as they are drawn (the dial, then the
 * right-hand column's album and settings), then the bottom row left to right.
 */
object HomeKeys {
    const val RECORD = 0
    const val ALBUM = 1
    const val SETTINGS = 2
    const val PHOTO = 3
    const val CLIP = 4
    const val CHAT = 5
    const val COUNT = 6

    /** One wheel step from [selected]; wraps round both ways. */
    fun step(selected: Int, direction: Int): Int = ((selected + direction) % COUNT + COUNT) % COUNT
}

/**
 * Remembers the last value shown so a screen only touches its views when something changed: a
 * view that is not touched costs no frame (spec 3: "if the value did not change, do not touch the View").
 */
class Shown<T>(private var last: T? = null) {
    private var set = last != null

    /** True (and remembered) if [value] differs from what was shown last. */
    fun changed(value: T): Boolean {
        if (set && last == value) return false
        last = value
        set = true
        return true
    }

    fun forget() {
        set = false
        last = null
    }
}

/** What the recording screen's level bars show: a short history, louder parts marked. */
class LevelHistory(val size: Int = 34) {
    private val values = FloatArray(size)
    private var head = 0

    fun push(level: Float) {
        values[head] = level.coerceIn(0f, 1f)
        head = (head + 1) % size
    }

    /** Oldest first. */
    operator fun get(i: Int): Float = values[(head + i) % size]

    fun clear() {
        values.fill(0f)
        head = 0
    }

    companion object {
        /** Above this a bar is drawn in orange. */
        const val HOT = 0.78f
    }
}
