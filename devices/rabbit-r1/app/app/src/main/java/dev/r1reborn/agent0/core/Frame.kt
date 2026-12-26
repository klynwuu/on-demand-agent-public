package dev.r1reborn.agent0.core

import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** A rectangle in pixels of the screen (or any box). */
data class Box(val left: Int, val top: Int, val width: Int, val height: Int) {
    val right: Int get() = left + width
    val bottom: Int get() = top + height
}

/**
 * The camera screen (spec 0.4.0 section 4): the picture fills as much of the screen as its shape
 * allows, whole (FIT_CENTER); guide frames for 1:1 and 9:16; a small line with the real shape and size.
 */
object Finder {
    /** The largest [w] x [h] shape that fits in [boxW] x [boxH], centred. */
    fun fit(w: Int, h: Int, boxW: Int, boxH: Int): Box {
        if (w <= 0 || h <= 0 || boxW <= 0 || boxH <= 0) return Box(0, 0, 0, 0)
        val (fw, fh) = if (w.toLong() * boxH > h.toLong() * boxW) {
            boxW to (h.toLong() * boxW / w).toInt()
        } else {
            (w.toLong() * boxH / h).toInt() to boxH
        }
        return Box((boxW - fw) / 2, (boxH - fh) / 2, fw, fh)
    }

    /** A guide frame of [ratio] inside the picture at [picture]: the largest one, centred. */
    fun guide(ratio: CropRatio, picture: Box): Box {
        val c = CropGeometry.largest(ratio, picture.width, picture.height) ?: return picture
        return Box(
            picture.left + (c.x * picture.width).roundToInt(), picture.top + (c.y * picture.height).roundToInt(),
            (c.w * picture.width).roundToInt(), (c.h * picture.height).roundToInt(),
        )
    }

    /** "3:4", "9:16", "1:1", … for an upright [w] x [h]: the usual shapes within 1 %, else the reduced fraction. */
    fun shape(w: Int, h: Int): String {
        if (w <= 0 || h <= 0) return "?"
        val r = w.toDouble() / h
        for ((a, b) in COMMON) if (abs(r / (a.toDouble() / b) - 1) < 0.01) return "$a:$b"
        val g = gcd(w, h)
        return "${w / g}:${h / g}"
    }

    /** The resident line: "3:4 · 1080×1440". */
    fun label(w: Int, h: Int): String = "${shape(w, h)} · ${w}×$h"

    /** A camera size as it stands upright: swapped when the picture is turned by 90 or 270 degrees. */
    fun upright(w: Int, h: Int, rotationDegrees: Int): Pair<Int, Int> =
        if (((rotationDegrees % 360) + 360) % 180 == 90) h to w else w to h

    private val COMMON = listOf(3 to 4, 4 to 3, 9 to 16, 16 to 9, 1 to 1, 2 to 3, 3 to 2)

    private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
}

/** The crops the album offers (spec 0.4.0 section 4.2); [wire] is the protocol's `ratio`. */
enum class CropRatio(val wire: String, val w: Int, val h: Int) {
    ORIGINAL("original", 0, 0),
    SQUARE("1:1", 1, 1),
    PORTRAIT("9:16", 9, 16),
    LANDSCAPE("16:9", 16, 9),
    ;

    companion object {
        fun of(wire: String?): CropRatio? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * A crop: fractions (0..1) of the upright picture's width and height, top left origin. ORIGINAL
 * has no frame. The R1 only keeps this and shows the picture framed; the Mac makes the files.
 */
data class Crop(val ratio: CropRatio, val x: Double = 0.0, val y: Double = 0.0, val w: Double = 1.0, val h: Double = 1.0) {
    val original: Boolean get() = ratio == CropRatio.ORIGINAL

    /** The body of `PUT /v1/items/{id}/crop`, also what the R1 stores. */
    /** The body of `PUT /v1/items/{id}/crop`; numbers always with a decimal point, as in the contract's example. */
    fun json(): String =
        if (original) """{"ratio":"${ratio.wire}"}""" else """{"ratio":"${ratio.wire}","x":${num(x)},"y":${num(y)},"w":${num(w)},"h":${num(h)}}"""

    companion object {
        val NONE = Crop(CropRatio.ORIGINAL)

        /** 0.1250, 1.0, 0.0: at most four places, never written as a whole number. */
        private fun num(v: Double): String {
            val s = java.math.BigDecimal.valueOf(v).setScale(4, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
            return if ('.' in s) s else "$s.0"
        }

        /** Reads what [json] wrote; null for anything else. */
        fun parse(s: String?): Crop? {
            if (s.isNullOrBlank()) return null
            return runCatching {
                val o = JSONObject(s)
                val r = CropRatio.of(o.optString("ratio")) ?: return null
                if (r == CropRatio.ORIGINAL) NONE else Crop(r, o.getDouble("x"), o.getDouble("y"), o.getDouble("w"), o.getDouble("h"))
            }.getOrNull()
        }
    }
}

object CropGeometry {
    /** The protocol's tolerance for the ratio and the edges. */
    const val TOLERANCE = 0.01

    /** One wheel step moves the frame this much of the picture. */
    const val WHEEL_STEP = 0.05

    /**
     * The largest frame of [ratio] in an upright [picW] x [picH] picture, centred on ([cx], [cy])
     * as far as the edges allow. Null for ORIGINAL or an empty picture.
     */
    fun largest(ratio: CropRatio, picW: Int, picH: Int, cx: Double = 0.5, cy: Double = 0.5): Crop? {
        if (ratio == CropRatio.ORIGINAL || picW <= 0 || picH <= 0) return null
        val want = ratio.w.toDouble() / ratio.h
        val have = picW.toDouble() / picH
        val (w, h) = if (have > want) (want / have) to 1.0 else 1.0 to (have / want)
        return place(Crop(ratio, 0.0, 0.0, round(w), round(h)), cx - w / 2, cy - h / 2)
    }

    /** The same frame moved by ([dx], [dy]) fractions of the picture, kept inside it. */
    fun move(c: Crop, dx: Double, dy: Double): Crop = if (c.original) c else place(c, c.x + dx, c.y + dy)

    /**
     * One wheel step ([direction] -1 or +1) along the axis the frame can move on: across for a frame
     * as tall as the picture, up and down otherwise.
     */
    fun wheel(c: Crop, direction: Int): Crop = when {
        c.original -> c
        c.w < 1.0 - 1e-9 -> move(c, direction * WHEEL_STEP, 0.0)
        else -> move(c, 0.0, direction * WHEEL_STEP)
    }

    /** Whether the bridge would take [c] for an upright [picW] x [picH] picture (protocol tolerance 1 %). */
    fun valid(c: Crop, picW: Int, picH: Int): Boolean {
        if (c.original) return true
        val inside = c.x >= -TOLERANCE && c.y >= -TOLERANCE && c.w > 0 && c.h > 0 &&
            c.x + c.w <= 1 + TOLERANCE && c.y + c.h <= 1 + TOLERANCE
        if (!inside || picW <= 0 || picH <= 0) return inside
        val got = c.w * picW / (c.h * picH)
        val want = c.ratio.w.toDouble() / c.ratio.h
        return abs(got / want - 1) <= TOLERANCE
    }

    /** The frame on screen: [c] of the picture drawn at [picture]. */
    fun onScreen(c: Crop, picture: Box): Box = Box(
        picture.left + (c.x * picture.width).roundToInt(), picture.top + (c.y * picture.height).roundToInt(),
        (c.w * picture.width).roundToInt(), (c.h * picture.height).roundToInt(),
    )

    /** A crop made for another shape of the same picture still fits: re-placed if it does not. */
    fun fitTo(c: Crop, picW: Int, picH: Int): Crop {
        if (c.original || valid(c, picW, picH)) return c
        return largest(c.ratio, picW, picH, c.x + c.w / 2, c.y + c.h / 2) ?: Crop.NONE
    }

    private fun place(c: Crop, x: Double, y: Double): Crop =
        c.copy(x = round(x.coerceIn(0.0, (1.0 - c.w).coerceAtLeast(0.0))), y = round(y.coerceIn(0.0, (1.0 - c.h).coerceAtLeast(0.0))))

    /** Four decimals are plenty (a 3264 px side moves by a third of a pixel) and keep the JSON short. */
    private fun round(v: Double): Double = (v * 10_000).roundToInt() / 10_000.0
}

/**
 * The clip length setting (spec 0.4.0 section 4.1): a few lengths up to 2 minutes, 45 s unless
 * chosen otherwise, and never longer than the bridge allows (`limits.video_max_ms`).
 */
object ClipLength {
    val CHOICES_S = intArrayOf(15, 30, 45, 60, 120)
    const val DEFAULT_S = 45

    /** About 5 Mbps of picture and 128 kbps of sound, with a margin: 2 minutes need about 75 MB. */
    private const val BYTES_PER_S = 5_000_000L / 8 + 128_000L / 8

    /** A stored value that is not one of the choices (or none) becomes the default. */
    fun sanitize(s: Int): Int = if (s in CHOICES_S) s else DEFAULT_S

    /** The next choice, round again after the longest: what one tap on the setting does. */
    fun next(s: Int): Int {
        val i = CHOICES_S.indexOf(sanitize(s))
        return CHOICES_S[(i + 1) % CHOICES_S.size]
    }

    /** How long a clip may be: the setting, or the bridge's limit if that is lower. */
    fun effectiveMs(settingS: Int, bridgeMaxMs: Long): Long {
        val want = sanitize(settingS) * 1000L
        return if (bridgeMaxMs > 0) minOf(want, bridgeMaxMs) else want
    }

    /** Whether the bridge's limit makes the chosen length shorter. */
    fun capped(settingS: Int, bridgeMaxMs: Long): Boolean = effectiveMs(settingS, bridgeMaxMs) < sanitize(settingS) * 1000L

    /** For the label: whole minutes from 1 minute on, else seconds. Returns (number, minutes?). */
    fun parts(ms: Long): Pair<Int, Boolean> {
        val s = (ms / 1000).toInt()
        return if (s >= 60 && s % 60 == 0) (s / 60) to true else s to false
    }

    /** The space a clip of [ms] needs while it is written. */
    fun bytesFor(ms: Long): Long = (ms / 1000 + 1) * BYTES_PER_S * 11 / 10

    /** The clip's timer in the thin strip: "0:12 / 0:45". */
    fun timer(elapsedMs: Long, maxMs: Long): String = "${clock(elapsedMs)} / ${clock(maxMs)}"

    /** "0:45", "2:00". */
    fun clock(ms: Long): String {
        val s = (ms.coerceAtLeast(0) / 1000).toInt()
        return String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
    }
}
