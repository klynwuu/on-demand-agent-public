package dev.r1reborn.agent0.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.core.Box
import dev.r1reborn.agent0.core.Crop
import dev.r1reborn.agent0.core.CropGeometry
import dev.r1reborn.agent0.core.CropRatio
import dev.r1reborn.agent0.core.Finder

/*
 * Frames drawn over pictures (spec 0.4.0 sections 4 and 4.2): static overlays, recomputed only when
 * the picture's size or the frame changes, never per preview frame. Nothing animates.
 */

private fun View.px(dp: Float): Float = dp * resources.displayMetrics.density

private fun View.sp(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

/**
 * The camera's guide frames: a centred square and a centred 9:16 inside the picture as the finder
 * shows it (FIT_CENTER). Thin and faint: a 1 px half-white line with a fainter dark line beside it,
 * so it shows on light and dark scenes alike; "1:1" and "9:16" in small type. Only the edges that
 * fall inside the picture are drawn (on a 3:4 picture: the square's top and bottom, the 9:16's sides).
 */
class FinderGuides @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val light = Paint().apply {
        color = 0x80FFFFFF.toInt()
        strokeWidth = 1f
    }
    private val dark = Paint().apply {
        color = 0x40000000
        strokeWidth = 1f
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99FFFFFF.toInt()
        textSize = sp(9f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        setShadowLayer(px(1f), 0f, 0f, 0x80000000.toInt())
    }
    private val lines = FloatArray(32)
    private var lineCount = 0
    private var squareLabelX = 0f
    private var squareLabelY = 0f
    private var tallLabelX = 0f
    private var tallLabelY = 0f
    private var showSquare = false
    private var showTall = false

    private var picW = 0
    private var picH = 0

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** The upright size of what is recorded; null hides the guides (not known yet). */
    fun setPicture(size: Pair<Int, Int>?) {
        val w = size?.first ?: 0
        val h = size?.second ?: 0
        if (w == picW && h == picH) return
        picW = w
        picH = h
        layoutLines(width, height)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = layoutLines(w, h)

    private fun layoutLines(w: Int, h: Int) {
        lineCount = 0
        showSquare = false
        showTall = false
        if (picW <= 0 || picH <= 0 || w <= 0 || h <= 0) return
        val pic = Finder.fit(picW, picH, w, h)
        val sq = Finder.guide(CropRatio.SQUARE, pic)
        val tall = Finder.guide(CropRatio.PORTRAIT, pic)
        val pad = px(3f)
        if (sq.top > pic.top) {
            addLine(sq.left.toFloat(), sq.top.toFloat(), sq.right.toFloat(), sq.top.toFloat())
            addLine(sq.left.toFloat(), sq.bottom.toFloat() - 1, sq.right.toFloat(), sq.bottom.toFloat() - 1)
            showSquare = true
            // At the left end of the top line: the keys float at the top right and along the bottom.
            squareLabelX = sq.left + pad
            squareLabelY = sq.top + pad - text.ascent()
        } else if (sq.left > pic.left) {
            addLine(sq.left.toFloat(), sq.top.toFloat(), sq.left.toFloat(), sq.bottom.toFloat())
            addLine(sq.right.toFloat() - 1, sq.top.toFloat(), sq.right.toFloat() - 1, sq.bottom.toFloat())
            showSquare = true
            squareLabelX = sq.left + pad
            squareLabelY = sq.bottom - pad - text.descent()
        }
        if (tall.left > pic.left) {
            addLine(tall.left.toFloat(), tall.top.toFloat(), tall.left.toFloat(), tall.bottom.toFloat())
            addLine(tall.right.toFloat() - 1, tall.top.toFloat(), tall.right.toFloat() - 1, tall.bottom.toFloat())
            showTall = true
            tallLabelX = tall.left + pad
            // Halfway down its own line, clear of the keys at the top and the bottom.
            tallLabelY = (tall.top + tall.bottom) / 2f - (text.ascent() + text.descent()) / 2f
        }
    }

    private fun addLine(x0: Float, y0: Float, x1: Float, y1: Float) {
        if (lineCount + 4 > lines.size) return
        lines[lineCount++] = x0
        lines[lineCount++] = y0
        lines[lineCount++] = x1
        lines[lineCount++] = y1
    }

    override fun onDraw(canvas: Canvas) {
        if (lineCount == 0) return
        canvas.save()
        canvas.translate(1f, 1f)
        canvas.drawLines(lines, 0, lineCount, dark)
        canvas.restore()
        canvas.drawLines(lines, 0, lineCount, light)
        if (showSquare) canvas.drawText(SQUARE, squareLabelX, squareLabelY, text)
        if (showTall) canvas.drawText(TALL, tallLabelX, tallLabelY, text)
    }

    private companion object {
        const val SQUARE = "1:1"
        const val TALL = "9:16"
    }
}

/**
 * A crop over a picture in the album. Viewing: what is outside the frame is black (the picture is
 * shown framed), with the ratio in small type. Editing: outside is darkened, the frame is a thin
 * light line, and dragging moves it ([onMove] gets the move in fractions of the picture).
 */
class CropFrame @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var onMove: ((dx: Double, dy: Double) -> Unit)? = null
    var onTap: (() -> Unit)? = null

    /** The ratio label stays below this (px): the viewer's bar floats over the top of the picture. */
    var labelTop = 0
        set(v) {
            if (field == v) return
            field = v
            invalidate()
        }

    private val shade = Paint().apply { color = context.getColor(R.color.ink) }
    private val dim = Paint().apply { color = 0xB3000000.toInt() }
    private val line = Paint().apply {
        color = 0xE6FFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = px(1f)
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.display_text)
        textSize = sp(10f)
    }
    private val labelBack = Paint().apply { color = 0x99000000.toInt() }

    private var picW = 0
    private var picH = 0
    private var crop: Crop = Crop.NONE
    private var editing = false
    private var labelText = ""
    private var pic = Box(0, 0, 0, 0)
    private var frame = Box(0, 0, 0, 0)

    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var moved = false

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** Shows [c] over an upright [w] x [h] picture; [edit] for the crop editor. Redraws only on change. */
    fun set(w: Int, h: Int, c: Crop, edit: Boolean, ratioLabel: String) {
        if (w == picW && h == picH && c == crop && edit == editing && ratioLabel == labelText) return
        picW = w
        picH = h
        crop = c
        editing = edit
        labelText = ratioLabel
        place(width, height)
        // Editing takes the touches (drag to move); viewing leaves them to the picture underneath.
        isClickable = edit
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = place(w, h)

    private fun place(w: Int, h: Int) {
        pic = Finder.fit(picW, picH, w, h)
        frame = if (crop.original) pic else CropGeometry.onScreen(crop, pic)
    }

    override fun onDraw(canvas: Canvas) {
        if (picW <= 0 || (crop.original && !editing)) return
        val p = if (editing) dim else shade
        val l = frame.left.toFloat()
        val t = frame.top.toFloat()
        val r = frame.right.toFloat()
        val b = frame.bottom.toFloat()
        if (!crop.original) {
            canvas.drawRect(pic.left.toFloat(), pic.top.toFloat(), pic.right.toFloat(), t, p)
            canvas.drawRect(pic.left.toFloat(), b, pic.right.toFloat(), pic.bottom.toFloat(), p)
            canvas.drawRect(pic.left.toFloat(), t, l, b, p)
            canvas.drawRect(r, t, pic.right.toFloat(), b, p)
        }
        if (editing) {
            val half = line.strokeWidth / 2
            canvas.drawRect(l + half, t + half, r - half, b - half, line)
        }
        if (labelText.isNotEmpty()) {
            val pad = px(4f)
            val tw = label.measureText(labelText)
            // At the frame's top left, under the viewer's bar (a clip's volume bar covers the bottom).
            val x = l + pad
            val y = (if (editing) t else maxOf(t, labelTop.toFloat())) + pad - label.ascent()
            canvas.drawRect(x - pad / 2, y + label.ascent() - pad / 2, x + tw + pad / 2, y + label.descent() + pad / 2, labelBack)
            canvas.drawText(labelText, x, y, label)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!editing) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = e.x
                lastY = e.y
                downX = e.x
                downY = e.y
                moved = false
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (pic.width > 0 && pic.height > 0) {
                    val dx = (e.x - lastX).toDouble() / pic.width
                    val dy = (e.y - lastY).toDouble() / pic.height
                    if (moved || kotlin.math.abs(e.x - downX) + kotlin.math.abs(e.y - downY) > px(4f)) {
                        moved = true
                        lastX = e.x
                        lastY = e.y
                        onMove?.invoke(dx, dy)
                    }
                }
            }
            MotionEvent.ACTION_UP -> if (!moved) performClick()
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        onTap?.invoke()
        return true
    }
}
