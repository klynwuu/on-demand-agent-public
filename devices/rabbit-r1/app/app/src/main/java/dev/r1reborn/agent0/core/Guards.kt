package dev.r1reborn.agent0.core

import java.util.Locale

/**
 * What the recording service does when the microphone dies mid-recording: start again in a new file
 * at once, and give up only after [maxFailures] restarts in a row went nowhere. A restart that starts
 * but dies again before running [healthyRunMs] counts as a failed one, so a microphone that keeps
 * dropping out cannot produce an endless string of tiny files.
 */
class RestartPolicy(
    val maxFailures: Int = 3,
    val healthyRunMs: Long = 10_000,
    private val delaysMs: LongArray = longArrayOf(0, 1_000, 3_000),
) {
    sealed class Decision {
        data class Retry(val afterMs: Long) : Decision()
        object GiveUp : Decision()
    }

    /** Failed restarts in a row so far. */
    var failures = 0
        private set

    private var segmentIsRestart = false

    /** A segment started; [byRestart] is false for the one the user started. */
    fun onStarted(byRestart: Boolean) {
        segmentIsRestart = byRestart
    }

    /** The running segment ended on its own after [ranMs]. */
    fun onDied(ranMs: Long): Decision {
        if (!segmentIsRestart || ranMs >= healthyRunMs) failures = 0 else failures++
        return decide()
    }

    /** A restart could not open the microphone. */
    fun onStartFailed(): Decision {
        failures++
        return decide()
    }

    private fun decide(): Decision =
        if (failures >= maxFailures) Decision.GiveUp
        else Decision.Retry(delaysMs[minOf(failures, delaysMs.size - 1)])
}

/** No audio for [timeoutMs] while recording means the capture is dead, even if nothing threw. */
class StallWatch(val timeoutMs: Long = 5_000) {
    /** [lastSampleMs] is when samples last arrived (the segment start before the first ones). */
    fun stalled(nowMs: Long, lastSampleMs: Long): Boolean = nowMs - lastSampleMs > timeoutMs
}

/** Free-space floors. Below them nothing new starts, and a running recording stops while it can still close cleanly. */
object SpaceRule {
    const val MB = 1024L * 1024

    /** Start a recording or a short video: about 7 h of audio, or ten 30 s videos at 1080p. */
    const val START_LONG = 200 * MB

    /** Take a photo or a voice message. */
    const val START_SHORT = 64 * MB

    /** A running recording is stopped and saved below this. */
    const val STOP_RECORDING = 64 * MB

    /**
     * Photos are kept for the album; only below this much free space are old ones (stored on the Mac,
     * past the retention days) deleted, oldest first, until it is free again (see Retention).
     * Well above [START_LONG], so a recording can still start when it happens.
     */
    const val KEEP_PHOTOS_FREE = 2048 * MB

    const val CHECK_EVERY_MS = 10_000L

    fun canStartRecording(freeBytes: Long) = freeBytes >= START_LONG

    /** A clip of up to [maxMs] (spec 0.4.0 section 4.1: about 75 MB for 2 minutes), plus room for photos. */
    fun videoNeeds(maxMs: Long): Long = START_SHORT + ClipLength.bytesFor(maxMs)

    fun canStartVideo(freeBytes: Long, maxMs: Long) = freeBytes >= videoNeeds(maxMs)

    fun canTakePhoto(freeBytes: Long) = freeBytes >= START_SHORT

    fun canStartVoice(freeBytes: Long) = freeBytes >= START_SHORT

    fun mustStopRecording(freeBytes: Long) = freeBytes < STOP_RECORDING

    /** "180 MB" style, for messages. */
    fun megabytes(bytes: Long): String = "${maxOf(0, bytes) / MB} MB"
}

/** The longest recording; the wake lock that keeps the CPU up is only held this long. */
object RecordingLimit {
    const val MAX_MS = 6 * 3_600_000L

    fun reached(elapsedMs: Long, maxMs: Long = MAX_MS) = elapsedMs >= maxMs
}

/**
 * The four title patterns of one language (string resources title_rec, title_rec_part,
 * title_rec_recovered, title_rec_part_recovered). [first] and [firstRecovered] take the duration;
 * [part] and [partRecovered] take the part number, then the duration.
 */
class TitleWords(val first: String, val part: String, val firstRecovered: String, val partRecovered: String) {
    /** "Part N" as it appears in titles of this language: the text of [part] up to the number. */
    internal val partPattern: Regex? = part.indexOf("%1\$d").takeIf { it > 0 }?.let { at ->
        // The last word before the number is enough (Chinese "continued 2", "part 2"), and also matches the
        // recovered pattern and the titles written while capturing.
        val before = part.substring(0, at)
        val word = before.trimEnd().split(' ', '(', '\uFF08').last { it.isNotEmpty() }
        Regex(Regex.escape(word) + "\\s*(\\d+)")
    }
}

/** Titles of the files of one recording that had to be restarted. Language-neutral; words come in. */
object SegmentTitle {
    /** The finished file: part 1 is "<recording> 12:34"; later parts say which part they continue. */
    fun of(words: TitleWords, segment: Int, durationMs: Long, recovered: Boolean = false): String =
        make(words, segment, Timefmt.clock(durationMs), recovered)

    /** While the file is still written: no duration yet. Recovery reads the part number back from it. */
    fun capturing(words: TitleWords, segment: Int): String = make(words, segment, "", recovered = false)

    private fun make(w: TitleWords, segment: Int, clock: String, recovered: Boolean): String = when {
        recovered && segment <= 1 -> String.format(Locale.ROOT, w.firstRecovered, clock)
        recovered -> String.format(Locale.ROOT, w.partRecovered, segment, clock)
        segment <= 1 -> String.format(Locale.ROOT, w.first, clock)
        else -> String.format(Locale.ROOT, w.part, segment, clock)
    }.trim()

    /**
     * The part number in a title written in any of [languages] (the app writes the language chosen at
     * the time, and that may have changed since). 1 when the title names no part.
     */
    fun partOf(title: String?, languages: List<TitleWords>): Int {
        val t = title ?: return 1
        for (w in languages) {
            val n = w.partPattern?.find(t)?.groupValues?.get(1)?.toIntOrNull()
            if (n != null && n >= 1) return n
        }
        return 1
    }
}

/** Which camera arm the app drives, and what a move result means for the shot. */
object LensRule {
    enum class Motor {
        /** The ms35774 node, reached through root. */
        REAL,

        /** Not an R1 (emulator): no arm, moves are simulated. */
        FAKE,

        /** An R1 whose arm cannot be reached (root denied, node missing): every move fails. */
        NONE,
    }

    fun motor(isR1: Boolean, nodeReachable: Boolean): Motor = when {
        nodeReachable -> Motor.REAL
        isR1 -> Motor.NONE
        else -> Motor.FAKE
    }

    data class AfterMove(val shoot: Boolean, val parkAgain: Boolean)

    /**
     * A failed move means the lens may be inside the housing: never shoot then, and send the arm
     * back to parked (unless parking was what failed).
     */
    fun afterMove(moved: Boolean, targetIsParked: Boolean) = AfterMove(shoot = moved, parkAgain = !moved && !targetIsParked)
}
