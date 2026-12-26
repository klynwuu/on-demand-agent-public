package dev.r1reborn.agent0.core

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Maps a moment (elapsedRealtime) onto the audio file's own timeline, which is counted in
 * samples. If the capture thread ever drops samples, wall time and file time drift apart; photo
 * offsets follow the file, which is what the transcript markers are placed against.
 */
class AudioClock(private val sampleRate: Int) {
    private var samples = 0L
    private var lastReadAt = -1L

    /** Call after every successful read of [count] samples that ended at [elapsedMs]. */
    @Synchronized
    fun onSamples(count: Int, elapsedMs: Long) {
        samples += count
        lastReadAt = elapsedMs
    }

    @get:Synchronized
    val samplesWritten: Long get() = samples

    @Synchronized
    fun positionMs(elapsedMs: Long): Long = positionMs(samples, lastReadAt, elapsedMs, sampleRate)

    companion object {
        /** How far past the last read a moment may be extrapolated (one capture buffer is ~40 ms). */
        const val MAX_EXTRAPOLATE_MS = 500L

        fun samplesToMs(samples: Long, sampleRate: Int): Long = samples * 1000L / sampleRate

        fun positionMs(samples: Long, lastReadAt: Long, elapsedMs: Long, sampleRate: Int): Long {
            val base = samplesToMs(samples, sampleRate)
            if (lastReadAt < 0) return 0
            val extra = (elapsedMs - lastReadAt).coerceIn(0, MAX_EXTRAPOLATE_MS)
            return base + extra
        }
    }
}

object Timefmt {
    private val rfc3339 = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.ROOT)

    /** RFC 3339 with milliseconds and the zone offset, as protocol.md section 1 asks. */
    fun rfc3339(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        OffsetDateTime.ofInstant(Instant.ofEpochMilli(epochMs), zone).format(rfc3339)

    fun parseEpochMs(text: String?): Long? = try {
        if (text == null) null else OffsetDateTime.parse(text).toInstant().toEpochMilli()
    } catch (_: Exception) {
        null
    }

    /** mm:ss, or h:mm:ss past an hour. */
    fun clock(ms: Long): String {
        val s = (ms.coerceAtLeast(0) / 1000)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, sec) else String.format(Locale.ROOT, "%02d:%02d", m, sec)
    }

    /** hh:mm:ss, always eight characters: the recording timer, so it never changes width. */
    fun hms(ms: Long): String {
        val s = (ms.coerceAtLeast(0) / 1000)
        return String.format(Locale.ROOT, "%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
    }

    /** m:ss for short things (a clip, a voice message). */
    fun mss(ms: Long): String {
        val s = (ms.coerceAtLeast(0) / 1000)
        return String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
    }
}

/** Remaining time of a short video whose parts share one [limitMs] budget. */
class VideoBudget(val limitMs: Long) {
    private var closedMs = 0L

    val usedClosedMs: Long get() = closedMs

    fun closePart(durationMs: Long) {
        closedMs += durationMs.coerceAtLeast(0)
    }

    fun totalMs(currentPartMs: Long): Long = closedMs + currentPartMs.coerceAtLeast(0)

    fun remainingMs(currentPartMs: Long): Long = (limitMs - totalMs(currentPartMs)).coerceAtLeast(0)

    /** A new part is only worth starting with at least this much time left. */
    fun canStartPart(): Boolean = remainingMs(0) >= MIN_PART_MS

    companion object {
        const val MIN_PART_MS = 1_000L
    }
}

/** Where to grab key frames from a group of video parts: spread evenly over the whole group. */
object KeyframePlan {
    data class Pick(val partIndex: Int, val atMs: Long)

    /**
     * [durations] are the parts in order. Returns up to [count] picks at 1/(2n), 3/(2n), … of the
     * total, each mapped to the part that contains it. Parts shorter than [minPartMs] are skipped.
     */
    fun picks(durations: List<Long>, count: Int = 3, minPartMs: Long = 500): List<Pick> {
        val usable = durations.withIndex().filter { it.value >= minPartMs }
        val total = usable.sumOf { it.value }
        if (total <= 0 || count <= 0) return emptyList()
        val out = mutableListOf<Pick>()
        for (k in 0 until count) {
            var t = total * (2 * k + 1) / (2L * count)
            for (p in usable) {
                if (t < p.value) {
                    out += Pick(p.index, t)
                    break
                }
                t -= p.value
            }
        }
        return out
    }
}
