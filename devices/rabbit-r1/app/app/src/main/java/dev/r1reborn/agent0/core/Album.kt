package dev.r1reborn.agent0.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * One file the album may show: a photo, one part of a clip, or one file of a recording. Only the
 * columns the album needs. [groupId] joins the parts: a clip's group, or for a recording the
 * recording it belongs to (its hold group: one recording can be several files).
 */
data class AlbumPart(
    val id: String,
    val kind: String,
    val createdMs: Long,
    val path: String,
    val durationMs: Long?,
    val groupId: String?,
    val part: Int?,
    /** The Mac has stored it (up_step DONE). */
    val uploaded: Boolean,
    /** The album's crop as stored ([Crop.json]), or null if never cropped. */
    val crop: String? = null,
    /** The bot it went to; only that bot's chat may attach it (spec 0.5.0 section 2). */
    val botId: String? = null,
    /** Set for a photo taken during a recording: it went with the recording and is never attached. */
    val parentId: String? = null,
    /** A clip part: how many parts the whole clip has (null for anything else). */
    val parts: Int? = null,
)

/**
 * One square of the album: a photo, a clip with all its parts in order, or a recording with all its
 * files in order (both played one after another, as one).
 */
data class AlbumEntry(val parts: List<AlbumPart>) {
    /** The first part's id; thumbnails are named after it. */
    val id: String get() = parts.first().id
    val createdMs: Long get() = parts.first().createdMs
    val isClip: Boolean get() = parts.first().kind == Kinds.VIDEO
    val isRecording: Boolean get() = parts.first().kind == Kinds.RECORDING
    val durationMs: Long get() = parts.sumOf { it.durationMs ?: 0 }

    /** Every part is stored on the Mac. */
    val uploaded: Boolean get() = parts.all { it.uploaded }

    /** How it is shown: the first part's crop (all parts get the same one), or the whole picture. */
    val crop: Crop get() = Crop.parse(parts.first().crop) ?: Crop.NONE
}

/** What the album shows, and when a local copy may be deleted by hand. */
object Album {
    /**
     * Photos, clips and recordings (spec 0.5.0 section 4), newest first. The parts of a clip (same
     * group) make one entry, in part order; the files of one recording (same recording) one entry,
     * in the order they were written. Key frames and spoken questions (voice) are left out.
     */
    fun group(parts: List<AlbumPart>): List<AlbumEntry> {
        val out = ArrayList<AlbumEntry>()
        val groups = LinkedHashMap<String, MutableList<AlbumPart>>()
        for (p in parts) {
            val joined = (p.kind == Kinds.VIDEO || p.kind == Kinds.RECORDING) && p.groupId != null
            when {
                // Kind in the key: a clip's group and a recording's never share one entry.
                joined -> groups.getOrPut(p.kind + "/" + p.groupId) { ArrayList() } += p
                p.kind == Kinds.VIDEO || p.kind == Kinds.PHOTO || p.kind == Kinds.RECORDING -> out += AlbumEntry(listOf(p))
            }
        }
        for (g in groups.values) out += AlbumEntry(g.sortedWith(compareBy({ it.part ?: Int.MAX_VALUE }, { it.createdMs }, { it.id })))
        out.sortWith(compareByDescending<AlbumEntry> { it.createdMs }.thenBy { it.id })
        return out
    }

    /** Only once the Mac has stored every part (up_step DONE); a copy it has not got is never deleted. */
    fun mayDelete(steps: List<UpStep?>): Boolean = steps.isNotEmpty() && steps.all { it == UpStep.DONE }

    /** "3/27" under the date in the viewer. */
    fun position(index: Int, count: Int): String = "${index + 1}/$count"

    private val dayThisYear = DateTimeFormatter.ofPattern("MM-dd", Locale.ROOT)
    private val dayOtherYear = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)
    private val clockOnly = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

    /** A recording's square: the day (with the year only if it is not this one) and the time, as two lines. */
    fun whenLines(ms: Long, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Pair<String, String> {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        return t.format(if (t.year == now.year) dayThisYear else dayOtherYear) to t.format(clockOnly)
    }

    private val sameYear = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT)
    private val otherYear = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)

    /** When it was taken, in numbers only (no words to translate); the year only if it is not this one. */
    fun whenText(ms: Long, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        return t.format(if (t.year == now.year) sameYear else otherYear)
    }
}

/** Moving through the album with the wheel (and swipes in the viewer). Nothing wraps round. */
object AlbumNav {
    /** One step from [selected] among [count] squares; stops at both ends. */
    fun step(selected: Int, direction: Int, count: Int): Int = if (count <= 0) 0 else (selected + direction).coerceIn(0, count - 1)

    /**
     * The viewer's step (0.5.0): the next photo or clip in [direction], over any recording between
     * (a recording opens its own page); [at] itself at the end. [viewable] has one flag per entry.
     */
    fun stepViewable(at: Int, direction: Int, viewable: List<Boolean>): Int {
        var i = at
        while (true) {
            val n = step(i, direction, viewable.size)
            if (n == i) return at
            if (viewable[n]) return n
            i = n
        }
    }

    /** The photo or clip at [at], or the nearest one after it, else before it; -1 if there is none. */
    fun nearestViewable(at: Int, viewable: List<Boolean>): Int {
        if (viewable.isEmpty()) return -1
        val from = at.coerceIn(0, viewable.size - 1)
        for (i in from until viewable.size) if (viewable[i]) return i
        for (i in from - 1 downTo 0) if (viewable[i]) return i
        return -1
    }

    /** After the list was loaded again: the same entry if it is still there, else the nearest place. */
    fun reselect(ids: List<String>, id: String?, fallback: Int): Int {
        if (ids.isEmpty()) return 0
        val at = if (id == null) -1 else ids.indexOf(id)
        return if (at >= 0) at else fallback.coerceIn(0, ids.size - 1)
    }

    /**
     * How far to jump the grid (no smooth scroll) so a square from [top] to [bottom] is fully inside
     * [viewTop]..[viewBottom]: negative is up, 0 if it already is. A square taller than the view keeps its top.
     */
    fun scrollToShow(top: Int, bottom: Int, viewTop: Int, viewBottom: Int): Int = when {
        top < viewTop -> top - viewTop
        bottom > viewBottom -> minOf(bottom - viewBottom, top - viewTop)
        else -> 0
    }

    /** The largest size of [w] x [h] that fits in [boxW] x [boxH]; smaller pictures stay as they are unless [enlarge]. */
    fun fit(w: Int, h: Int, boxW: Int, boxH: Int, enlarge: Boolean = false): Pair<Int, Int> {
        if (w <= 0 || h <= 0 || boxW <= 0 || boxH <= 0) return 0 to 0
        if (!enlarge && w <= boxW && h <= boxH) return w to h
        return if (w.toLong() * boxH > h.toLong() * boxW) {
            boxW to maxOf(1, (h.toLong() * boxW / w).toInt())
        } else {
            maxOf(1, (w.toLong() * boxH / h).toInt()) to boxH
        }
    }
}

/**
 * The clip player's volume steps. The R1 has no volume keys, so the viewer has its own: [STEPS]
 * even steps over the music stream's 0..max (0..25 on the R1), rounded to whole stream levels and
 * always reaching exactly 0 and max. A level set elsewhere (between two steps) moves to the next
 * step in that direction. No allocations: the steps are computed, not listed.
 */
object ClipVolume {
    const val STEPS = 12

    /** The stream level of step [k] (0..[STEPS]), rounded half up. */
    fun level(k: Int, max: Int): Int = if (max <= 0) 0 else (k.coerceIn(0, STEPS) * max * 2 + STEPS) / (STEPS * 2)

    /** One step louder ([direction] > 0) or quieter (< 0) from [current]; stays at 0 and [max]. */
    fun step(current: Int, direction: Int, max: Int): Int {
        if (max <= 0) return 0
        val now = current.coerceIn(0, max)
        if (direction > 0) {
            for (k in 0..STEPS) level(k, max).let { if (it > now) return it }
            return max
        }
        if (direction < 0) {
            for (k in STEPS downTo 0) level(k, max).let { if (it < now) return it }
            return 0
        }
        return now
    }

    /** The level for a touch at [fraction] (0 = left end, 1 = right end) of the bar: the nearest step. */
    fun atFraction(fraction: Float, max: Int): Int {
        val f = if (fraction.isNaN()) 0f else fraction.coerceIn(0f, 1f)
        return level((f * STEPS + 0.5f).toInt(), max)
    }

    /** How many of the bar's [STEPS] blocks are lit for [current]: one or more whenever there is sound, all only at max. */
    fun lit(current: Int, max: Int): Int {
        if (max <= 0 || current <= 0) return 0
        if (current >= max) return STEPS
        return ((current * STEPS * 2 + max) / (max * 2)).coerceIn(1, STEPS - 1)
    }

    /** For the bar's description: 0..100. */
    fun percent(current: Int, max: Int): Int = if (max <= 0) 0 else (current.coerceIn(0, max) * 100 + max / 2) / max
}
