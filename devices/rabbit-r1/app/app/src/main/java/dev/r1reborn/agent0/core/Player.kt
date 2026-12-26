package dev.r1reborn.agent0.core

/**
 * A recording in the album as one tape (spec 0.5.0 section 4): its files one after another, the
 * length the sum of theirs. Positions on the tape ("global") are what the page shows; a file and a
 * position inside it are what the player opens.
 */
class Tape(lengths: List<Long>) {
    val lengths: List<Long> = lengths.map { it.coerceAtLeast(0) }
    val totalMs: Long = this.lengths.sum()
    val count: Int get() = lengths.size

    /** Where file [index] starts on the tape. */
    fun start(index: Int): Long {
        var s = 0L
        for (i in 0 until index.coerceIn(0, lengths.size)) s += lengths[i]
        return s
    }

    /** The file and the position inside it for [globalMs] (clamped to the tape); the end is the end of the last file. */
    fun locate(globalMs: Long): Pair<Int, Long> {
        if (lengths.isEmpty()) return 0 to 0L
        var left = globalMs.coerceIn(0, totalMs)
        for (i in lengths.indices) {
            val len = lengths[i]
            // A position on the seam belongs to the next file, unless this is the last one.
            if (left < len || i == lengths.lastIndex) return i to left.coerceAtMost(len)
            left -= len
        }
        return lengths.lastIndex to lengths.last()
    }

    fun global(index: Int, posMs: Long): Long = (start(index) + posMs.coerceAtLeast(0)).coerceIn(0, totalMs)
}

/** The player page's keys (spec 0.5.0 section 4). */
object PlayerRules {
    /** One wheel step. */
    const val JUMP_MS = 10_000L

    /** The speed key goes round these; pitch stays. */
    val SPEEDS = floatArrayOf(1f, 1.5f, 2f)

    /** The next speed after [current]; an unknown value (an old setting) starts again at 1x. */
    fun nextSpeed(current: Float): Float {
        val i = SPEEDS.indexOfFirst { kotlin.math.abs(it - current) < 0.01f }
        return if (i < 0) SPEEDS[1] else SPEEDS[(i + 1) % SPEEDS.size]
    }

    /** A remembered speed, made one of [SPEEDS]. */
    fun known(speed: Float): Float = SPEEDS.firstOrNull { kotlin.math.abs(it - speed) < 0.01f } ?: 1f

    /** The key's label: "1×", "1.5×", "2×" (no words, the same in both languages). */
    fun label(speed: Float): String {
        val s = known(speed)
        return (if (s == s.toInt().toFloat()) s.toInt().toString() else s.toString()) + "×"
    }

    /** A wheel step of [direction] from [posMs], on a tape of [totalMs]: never past either end. */
    fun jump(posMs: Long, direction: Int, totalMs: Long): Long =
        (posMs + Integer.signum(direction) * JUMP_MS).coerceIn(0, totalMs.coerceAtLeast(0))

    /** Play pressed at the very end starts again from the beginning. */
    fun startAt(posMs: Long, totalMs: Long): Long = if (totalMs > 0 && posMs >= totalMs - END_SLACK_MS) 0 else posMs

    /** The progress bar's fill, 0..1. */
    fun fraction(posMs: Long, totalMs: Long): Float = if (totalMs <= 0) 0f else (posMs.toFloat() / totalMs).coerceIn(0f, 1f)

    /** A touch at [fraction] of the progress bar. */
    fun at(fraction: Float, totalMs: Long): Long {
        val f = if (fraction.isNaN()) 0f else fraction.coerceIn(0f, 1f)
        return (f * totalMs.coerceAtLeast(0)).toLong()
    }

    /** "01:23 / 45:00": what has played and the whole length. */
    fun times(posMs: Long, totalMs: Long): String = Timefmt.clock(posMs) + " / " + Timefmt.clock(totalMs)

    private const val END_SLACK_MS = 300L
}

/**
 * Who has the R1's sound (spec 0.5.0 sections 3 and 4), decided here only. The microphone (a
 * recording, a clip, holding to talk) always wins: it stops the recording player and a reply being
 * read. The player in turn makes new replies wait, as a recording does, until it stops; starting it
 * stops a reply being read (that reply waits too, with the latest few).
 */
object AudioTurn {
    /** Replies are not read now but afterwards ([SpeechRules.Arrival.AFTER_BUSY]). */
    fun repliesWait(recording: Boolean, filming: Boolean, talking: Boolean, playerPlaying: Boolean): Boolean =
        recording || filming || talking || playerPlaying

    /** The player may start: nothing is using the microphone. */
    fun playerMayStart(recording: Boolean, filming: Boolean, talking: Boolean): Boolean = !(recording || filming || talking)
}

/**
 * The transcript of a recording on the player page (spec 0.5.0 section 4.1): one sentence per row,
 * times on the tape. A recording in several files is joined like its sound: each file's sentences
 * moved by the length of the files before it.
 */
object Transcript {
    /** One sentence; [atMs] on the whole tape, null when the speech recogniser gave no times. */
    data class Line(val atMs: Long?, val text: String)

    /** How long after a finger drag the list does not follow the sentence being played. */
    const val FOLLOW_PAUSE_MS = 5_000L

    /** [parts] in file order, each file's own transcript; [tape] gives their lengths. */
    fun join(parts: List<ItemTranscript>, tape: Tape): List<Line> {
        val out = ArrayList<Line>()
        parts.forEachIndexed { i, p ->
            val offset = tape.start(i)
            for (s in p.segments) {
                val text = s.text.trim()
                if (text.isEmpty()) continue
                out += Line(s.t?.let { offset + it.coerceAtLeast(0) }, text)
            }
        }
        return out
    }

    /** Whether any sentence has a time: else nothing is highlighted and a tap does nothing. */
    fun timed(lines: List<Line>): Boolean = lines.any { it.atMs != null }

    /** The sentence being played at [posMs]: the last one with a time at or before it; -1 before the first. */
    fun current(lines: List<Line>, posMs: Long): Int {
        var at = -1
        for (i in lines.indices) {
            val t = lines[i].atMs ?: continue
            if (t <= posMs) at = i else break
        }
        return at
    }

    /** Where a tap on sentence [index] seeks to; null for a sentence without a time. */
    fun seekFor(lines: List<Line>, index: Int): Long? = lines.getOrNull(index)?.atMs

    /** The list follows a new sentence unless a finger dragged it within [FOLLOW_PAUSE_MS] (elapsed clock). */
    fun follows(nowMs: Long, lastDragMs: Long?): Boolean = lastDragMs == null || nowMs - lastDragMs >= FOLLOW_PAUSE_MS

    /** What the transcript area shows. */
    enum class State {
        /** The bridge has no transcripts (`features.transcript` missing): no area at all. */
        HIDDEN,

        /** Being asked for the first time: the area stays empty. */
        LOADING,

        /** The sentences. */
        SHOWN,

        /** "the mac is still transcribing": not transcribed yet (or not even on the Mac yet). */
        TRANSCRIBING,

        /** "no transcript": nobody spoke, or transcription failed. */
        NONE,

        /** "connect to the mac to see the transcript": not reachable and nothing kept. */
        OFFLINE,
    }

    /** What one file's request gave. */
    enum class Answer { TEXT, TRANSCRIBING, MISSING, OFFLINE }

    /**
     * The area's state from each file's answer ([Answer.TEXT] also for a transcript kept on the R1)
     * and whether the joined text has any sentence. A file still being transcribed makes the whole
     * wait, so the sentences never show with a gap that fills in later; without the Mac and without a
     * kept copy, offline. A file the Mac has no transcript for ([Answer.MISSING]) adds nothing.
     */
    fun state(feature: Boolean, answers: List<Answer>, anyText: Boolean): State = when {
        !feature -> State.HIDDEN
        answers.isEmpty() -> State.LOADING
        answers.any { it == Answer.OFFLINE } -> State.OFFLINE
        answers.any { it == Answer.TRANSCRIBING } -> State.TRANSCRIBING
        anyText -> State.SHOWN
        else -> State.NONE
    }

    /**
     * Whether to ask the Mac again while the page is open: the area waits for the Mac, and an item
     * event since the last request moved a file of the recording to `transcribed` or later.
     */
    fun askAgain(state: State, serverStatesNow: List<String?>, serverStatesAsked: List<String?>): Boolean {
        if (state != State.TRANSCRIBING && state != State.OFFLINE) return false
        val done = ItemStates.rank("transcribed")!!
        return serverStatesNow != serverStatesAsked && serverStatesNow.any { (ItemStates.rank(it) ?: -1) >= done }
    }
}
