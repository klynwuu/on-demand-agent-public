package dev.r1reborn.agent0.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.Button
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.core.AlbumEntry
import dev.r1reborn.agent0.core.ClipVolume
import dev.r1reborn.agent0.core.Timefmt
import kotlin.math.abs
import kotlin.math.min

/*
 * The album's own views. Same limits as Widgets.kt: flat fills, strokes and lines, nothing
 * translucent, nothing allocated in onDraw, and a view is only invalidated when what it shows changed.
 */

private fun View.dpf(v: Float): Float = v * resources.displayMetrics.density

private fun fill(color: Int): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }

private fun stroke(color: Int, width: Float): Paint = fill(color).apply {
    style = Paint.Style.STROKE
    strokeWidth = width
}

/** A right-pointing triangle filling [w] x [h] at ([x], [y]). */
private fun Path.triangle(x: Float, y: Float, w: Float, h: Float) {
    reset()
    moveTo(x, y)
    lineTo(x + w, y + h / 2)
    lineTo(x, y + h)
    close()
}

/**
 * One square of the album grid: the thumbnail (a plain square while it loads, or for a file that
 * cannot be read), a solid ▶ and the length in the lower left for clips, an unlit lamp in the upper
 * right while the Mac does not have it yet, and a 2 dp orange frame when the wheel is on it.
 * 0.5.0: a recording is a light square with a microphone, its date and time, and its length; in
 * the chat's picker a chosen square has its number on an orange disc in the upper left.
 */
class AlbumCell @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    /** The entry shown; read by the album to hand finished thumbnails to the right square. */
    var boundId: String? = null
        private set
    var position = -1
        private set

    private var bitmap: Bitmap? = null
    private var broken = false
    private var clip = false
    private var recording = false
    private var whenLine = ""
    private var uploaded = true
    private var length = ""
    private var lengthW = 0f

    private val loadingFill = fill(context.getColor(R.color.key))
    private val brokenFill = fill(context.getColor(R.color.line))
    private val picturePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val block = fill(context.getColor(R.color.ink))
    private val mark = fill(context.getColor(R.color.display_text))
    private val text = fill(context.getColor(R.color.display_text)).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, resources.displayMetrics)
    }

    /** The clip length's face (Hanken medium), shared by all squares. */
    var font: Typeface?
        get() = text.typeface
        set(v) {
            text.typeface = v
        }
    private val lampOff = fill(context.getColor(R.color.line))
    private val lampRing = stroke(context.getColor(R.color.ink), dpf(1f))
    private val frame = stroke(context.getColor(R.color.accent), dpf(2f))
    private val recordingFill = fill(context.getColor(R.color.key))
    private val micInk = fill(context.getColor(R.color.ink))
    private val micStroke = stroke(context.getColor(R.color.ink), dpf(1.6f))
    private val whenText = fill(context.getColor(R.color.ink2)).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10.5f, resources.displayMetrics)
        textAlign = Paint.Align.CENTER
    }
    private val chosenFill = fill(context.getColor(R.color.accent))
    private val chosenText = fill(context.getColor(R.color.ink)).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, resources.displayMetrics)
        textAlign = Paint.Align.CENTER
    }
    private val micBody = RectF()
    private val micCup = RectF()
    private var chosenLabel = ""
    private val dst = RectF()
    private val blockRect = RectF()
    private val frameRect = RectF()
    private val play = Path()
    private val pad = dpf(4f)
    private val blockH = dpf(17f)
    private val lampR = dpf(3.5f)

    var selectedCell = false
        set(v) {
            if (field == v) return
            field = v
            invalidate()
        }

    /** The picker's order number of a chosen square (1..4); 0 = not chosen. */
    var chosen = 0
        set(v) {
            if (field == v) return
            field = v
            chosenLabel = if (v > 0) v.toString() else ""
            invalidate()
        }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** Shows [e] at [pos]; [bmp] is its thumbnail if already loaded. Redraws only if something differs. */
    /** [whenShown]: a recording's date and time, as two lines ([Album.whenLines]). */
    fun bind(e: AlbumEntry, pos: Int, bmp: Bitmap?, isBroken: Boolean, selected: Boolean, whenShown: Pair<String, String>? = null) {
        position = pos
        val len = when {
            e.isClip -> Timefmt.mss(e.durationMs)
            e.isRecording -> Timefmt.clock(e.durationMs)
            else -> ""
        }
        val w = if (e.isRecording && whenShown != null) whenShown.first + "\n" + whenShown.second else ""
        val same = boundId == e.id && bitmap === bmp && broken == isBroken && clip == e.isClip && recording == e.isRecording &&
            uploaded == e.uploaded && length == len && whenLine == w
        boundId = e.id
        selectedCell = selected
        if (same) return
        bitmap = bmp
        broken = isBroken
        clip = e.isClip
        recording = e.isRecording
        whenLine = w
        uploaded = e.uploaded
        length = len
        lengthW = text.measureText(len)
        invalidate()
    }

    /** A thumbnail finished loading; null means the file cannot be read. */
    fun takePicture(id: String, bmp: Bitmap?) {
        if (id != boundId) return
        if (bmp == null) {
            if (broken) return
            broken = true
        } else {
            if (bitmap === bmp) return
            bitmap = bmp
        }
        invalidate()
    }

    /** Has its picture (or knows it has none; a recording needs none), so the first page counts as shown. */
    val settled: Boolean get() = bitmap != null || broken || recording

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, w)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        dst.set(0f, 0f, w.toFloat(), h.toFloat())
        frameRect.set(dst)
        frameRect.inset(frame.strokeWidth / 2, frame.strokeWidth / 2)
        val t = h - pad - blockH
        val side = blockH * 0.5f
        play.triangle(pad + dpf(5f), t + (blockH - side) / 2, side * 0.85f, side)
        // The microphone: a capsule on a cup and a stem, in the upper middle.
        val cx = w / 2f
        val top = h * 0.09f
        val mw = dpf(8f)
        val mh = dpf(12f)
        micBody.set(cx - mw / 2, top, cx + mw / 2, top + mh)
        micCup.set(cx - mw * 0.95f, top + mh * 0.35f, cx + mw * 0.95f, top + mh + dpf(3f))
    }

    override fun onDraw(canvas: Canvas) {
        val b = bitmap
        when {
            recording -> drawRecording(canvas)
            b != null -> canvas.drawBitmap(b, null, dst, picturePaint)
            broken -> canvas.drawRect(dst, brokenFill)
            else -> canvas.drawRect(dst, loadingFill)
        }
        if (recording) {
            val t = height - pad - blockH
            blockRect.set(pad, t, pad + dpf(5f) + lengthW + dpf(5f), t + blockH)
            canvas.drawRect(blockRect, block)
            canvas.drawText(length, pad + dpf(5f), t + blockH / 2 - (text.ascent() + text.descent()) / 2, text)
        }
        if (clip) {
            val t = height - pad - blockH
            blockRect.set(pad, t, pad + dpf(17f) + lengthW + dpf(5f), t + blockH)
            canvas.drawRect(blockRect, block)
            canvas.drawPath(play, mark)
            canvas.drawText(length, pad + dpf(16f), t + blockH / 2 - (text.ascent() + text.descent()) / 2, text)
        }
        if (!uploaded) {
            val cx = width - pad - lampR - dpf(2f)
            val cy = pad + lampR + dpf(2f)
            canvas.drawCircle(cx, cy, lampR, lampOff)
            canvas.drawCircle(cx, cy, lampR + lampRing.strokeWidth / 2, lampRing)
        }
        if (chosen > 0) {
            val r = dpf(9f)
            val cx = pad + r
            val cy = pad + r
            canvas.drawCircle(cx, cy, r, chosenFill)
            canvas.drawText(chosenLabel, cx, cy - (chosenText.ascent() + chosenText.descent()) / 2, chosenText)
        }
        if (selectedCell) canvas.drawRect(frameRect, frame)
    }

    private fun drawRecording(canvas: Canvas) {
        canvas.drawRect(dst, recordingFill)
        canvas.drawRoundRect(micBody, micBody.width() / 2, micBody.width() / 2, micInk)
        canvas.drawArc(micCup, 0f, 180f, false, micStroke)
        val cx = width / 2f
        canvas.drawLine(cx, micCup.bottom, cx, micCup.bottom + dpf(3f), micStroke)
        canvas.drawLine(cx - dpf(4f), micCup.bottom + dpf(3f), cx + dpf(4f), micCup.bottom + dpf(3f), micStroke)
        if (whenLine.isNotEmpty()) {
            val cut = whenLine.indexOf('\n')
            val lineH = whenText.textSize * 1.15f
            canvas.drawText(whenLine, 0, cut, cx, height * 0.5f, whenText)
            canvas.drawText(whenLine, cut + 1, whenLine.length, cx, height * 0.5f + lineH, whenText)
        }
    }
}

/**
 * The camera screen's key to the last picture: its thumbnail in a light frame, in the corner of
 * the viewfinder. A plain square if the picture cannot be read.
 */
class ThumbKey @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val frame = stroke(context.getColor(R.color.display_text), dpf(1.5f))
    private val empty = fill(context.getColor(R.color.ink2))
    private val picturePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val inset = dpf(3f)
    private val dst = RectF()
    private val frameRect = RectF()

    var picture: Bitmap? = null
        set(v) {
            if (field === v) return
            field = v
            invalidate()
        }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val side = min(w, h) - 2 * inset
        dst.set((w - side) / 2, (h - side) / 2, (w + side) / 2, (h + side) / 2)
        frameRect.set(dst)
        frameRect.inset(-frame.strokeWidth / 2, -frame.strokeWidth / 2)
    }

    override fun onDraw(canvas: Canvas) {
        val b = picture
        if (b != null) canvas.drawBitmap(b, null, dst, picturePaint) else canvas.drawRect(dst, empty)
        canvas.drawRect(frameRect, frame)
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
}

/** The ▶ over a clip in the viewer: a light disc with an ink triangle. Drawn once. */
class PlayMark @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val disc = fill(context.getColor(R.color.key))
    private val ring = stroke(context.getColor(R.color.line), dpf(1f))
    private val ink = fill(context.getColor(R.color.ink))
    private val play = Path()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val r = min(w, h) / 2f
        val side = r * 0.8f
        // Optical centre of a triangle is left of its box centre.
        play.triangle(w / 2f - side * 0.36f, h / 2f - side / 2, side * 0.87f, side)
    }

    override fun onDraw(canvas: Canvas) {
        val r = min(width, height) / 2f
        canvas.drawCircle(width / 2f, height / 2f, r - ring.strokeWidth, disc)
        canvas.drawCircle(width / 2f, height / 2f, r - ring.strokeWidth / 2, ring)
        canvas.drawPath(play, ink)
    }
}

/**
 * The viewer's picture area: a tap, or a sideways swipe (-1 = to the previous, +1 = to the next).
 * Draws nothing.
 */
class SwipePad @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var onSwipe: ((Int) -> Unit)? = null
    var onTap: (() -> Unit)? = null

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val swipeMin = dpf(40f)
    private var x0 = 0f
    private var y0 = 0f

    init {
        isClickable = true
        // Not focusable: leaving touch mode would otherwise focus it and eat the wheel's first step.
        isFocusable = false
        isSoundEffectsEnabled = false
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                x0 = e.x
                y0 = e.y
            }
            MotionEvent.ACTION_UP -> {
                val dx = e.x - x0
                val dy = e.y - y0
                when {
                    abs(dx) >= swipeMin && abs(dx) > abs(dy) * 1.5f -> onSwipe?.invoke(if (dx < 0) 1 else -1)
                    abs(dx) < slop && abs(dy) < slop -> performClick()
                }
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        onTap?.invoke()
        return true
    }
}

/**
 * The clip player's volume level on the volume strip: [ClipVolume.STEPS] blocks rising from left
 * to right, lit up to the level. A tap or a drag sets the level directly: [onPick] gets where,
 * 0 (left end of the first block) to 1 (right end of the last). Redraws only when the number of
 * lit blocks changes.
 */
class VolumeBar @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var onPick: ((Float) -> Unit)? = null

    private val on = fill(context.getColor(R.color.display_text))
    private val off = fill(context.getColor(R.color.ink2))
    private val blocks = Array(ClipVolume.STEPS) { RectF() }
    private val padX = dpf(6f)
    private val gap = dpf(2f)
    private val lowH = dpf(4f)
    private val highH = dpf(16f)
    private var left = 0f
    private var right = 1f

    /** Lit blocks, 0..[ClipVolume.STEPS]. */
    var lit = 0
        set(v) {
            val n = v.coerceIn(0, ClipVolume.STEPS)
            if (field == n) return
            field = n
            invalidate()
        }

    init {
        isClickable = true
        isFocusable = false
        isSoundEffectsEnabled = false
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val n = ClipVolume.STEPS
        left = padX
        right = (w - padX).coerceAtLeast(left + 1f)
        val bw = (right - left - gap * (n - 1)) / n
        val bottom = h / 2f + highH / 2
        for (i in 0 until n) {
            val x = left + i * (bw + gap)
            val bh = lowH + (highH - lowH) * i / (n - 1)
            blocks[i].set(x, bottom - bh, x + bw, bottom)
        }
    }

    override fun onDraw(canvas: Canvas) {
        for (i in blocks.indices) canvas.drawRect(blocks[i], if (i < lit) on else off)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                onPick?.invoke((e.x - left) / (right - left))
            }
            MotionEvent.ACTION_UP -> {
                onPick?.invoke((e.x - left) / (right - left))
                performClick()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

/**
 * A small picture of an attached photo or clip (spec 0.5.0 section 2): in the strip above the chat's
 * input row, with a "✕" in its corner (a tap anywhere on it takes it out), and in the owner's
 * bubble. A clip has a small ▶ in the lower left; a picture that cannot be read is a plain square.
 */
class AttachThumb @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val picturePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val empty = fill(context.getColor(R.color.line))
    private val block = fill(context.getColor(R.color.ink))
    private val mark = fill(context.getColor(R.color.display_text))
    private val badgeFill = fill(context.getColor(R.color.ink))
    private val cross = stroke(context.getColor(R.color.display_text), dpf(1.4f))
    private val dst = RectF()
    private val blockRect = RectF()
    private val play = Path()

    /** The id it shows; a finished thumbnail is only taken by the right one. */
    var boundId: String? = null
        private set
    private var bitmap: Bitmap? = null
    private var clip = false

    /** The strip's "✕" in the upper right. */
    var removable = false
        set(v) {
            if (field == v) return
            field = v
            invalidate()
        }

    fun bind(id: String, isClip: Boolean, bmp: Bitmap?) {
        if (boundId == id && clip == isClip && bitmap === bmp) return
        boundId = id
        clip = isClip
        bitmap = bmp
        invalidate()
    }

    fun takePicture(id: String, bmp: Bitmap?) {
        if (id != boundId || bmp === bitmap || bmp == null) return
        bitmap = bmp
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val bh = h * 0.3f
        blockRect.set(0f, h - bh, bh * 1.2f, h.toFloat())
        play.triangle(blockRect.left + bh * 0.35f, blockRect.top + bh * 0.25f, bh * 0.45f, bh * 0.5f)
    }

    override fun onDraw(canvas: Canvas) {
        // With a "✕", the picture leaves room for it in the corner.
        val inset = if (removable) dpf(3f) else 0f
        dst.set(0f, inset, width - inset, height.toFloat())
        val b = bitmap
        if (b != null) canvas.drawBitmap(b, null, dst, picturePaint) else canvas.drawRect(dst, empty)
        if (clip) {
            canvas.drawRect(blockRect, block)
            canvas.drawPath(play, mark)
        }
        if (removable) {
            val r = dpf(7f)
            val cx = width - r
            val cy = r
            canvas.drawCircle(cx, cy, r, badgeFill)
            val a = r * 0.45f
            canvas.drawLine(cx - a, cy - a, cx + a, cy + a, cross)
            canvas.drawLine(cx - a, cy + a, cx + a, cy - a, cross)
        }
    }
}

/**
 * The recording player's progress on its small black screen (spec 0.5.0 section 4): a thin track,
 * the part played in orange, a mark where it is. A tap or a drag seeks: [onSeek] gets 0..1 when the
 * finger lifts. Redraws only when the mark moves by a pixel or more.
 */
class TapeBar @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var onSeek: ((Float) -> Unit)? = null

    private val track = fill(context.getColor(R.color.ink2))
    private val done = fill(context.getColor(R.color.accent))
    private val knob = fill(context.getColor(R.color.display_text))
    private val padX = dpf(8f)
    private val trackH = dpf(3f)
    private val knobW = dpf(3f)
    private val knobH = dpf(12f)
    private val r = RectF()
    private var x = 0f
    private var dragging = false

    /** 0..1 played; ignored while a finger is on it. */
    var fraction = 0f
        set(v) {
            val f = if (v.isNaN()) 0f else v.coerceIn(0f, 1f)
            field = f
            if (!dragging) moveTo(f)
        }

    init {
        isClickable = true
        isFocusable = false
        isSoundEffectsEnabled = false
    }

    private fun span() = (width - 2 * padX).coerceAtLeast(1f)

    private fun moveTo(f: Float) {
        val nx = padX + f * span()
        if (kotlin.math.abs(nx - x) < 1f && x != 0f) return
        x = nx
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        x = padX + fraction * span()
    }

    override fun onDraw(canvas: Canvas) {
        val cy = height / 2f
        r.set(padX, cy - trackH / 2, width - padX, cy + trackH / 2)
        canvas.drawRect(r, track)
        r.set(padX, cy - trackH / 2, x, cy + trackH / 2)
        canvas.drawRect(r, done)
        r.set(x - knobW / 2, cy - knobH / 2, x + knobW / 2, cy + knobH / 2)
        canvas.drawRect(r, knob)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val f = ((e.x - padX) / span()).coerceIn(0f, 1f)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragging = true
                x = padX + f * span()
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                dragging = false
                fraction = f
                onSeek?.invoke(f)
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                moveTo(fraction)
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
