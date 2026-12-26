package dev.r1reborn.agent0.ui

import android.content.Context
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.core.LevelHistory
import kotlin.math.min

/*
 * The reusable parts of the v2 interface (the 0.2.0 design): keys, lamps, levers, the dial, the
 * reel and the level bars. Rendering limits (spec 3): flat fills, strokes, circles, rounded
 * rectangles and lines only; no animation, shadow, gradient or translucent layer; nothing is
 * allocated in onDraw; a view is only invalidated when what it shows changed.
 */

private fun Resources.dp(v: Float): Float = v * displayMetrics.density

private fun paint(color: Int, stroke: Float = 0f): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    this.color = color
    if (stroke > 0f) {
        style = Paint.Style.STROKE
        strokeWidth = stroke
    }
}

/**
 * A key: a light (or orange) face with a hairline, and its thickness as one solid lower edge of
 * 1.5 dp. Pressed, the face sits down on the edge; disabled, it is flat. The edge is drawn only
 * where the face does not cover it, so a key costs one layer over the page.
 */
class KeyDrawable(res: Resources, accent: Boolean, private val shape: Int) : Drawable() {
    private val edgeH = res.dp(1.5f)
    private val strokeW = res.dp(0.5f)
    private val radius = res.dp(5f)
    private val faceColor = res.getColor(if (accent) R.color.accent else R.color.key, null)
    private val edgeColor = res.getColor(if (accent) R.color.accent_edge else R.color.line, null)
    private val flatColor = res.getColor(R.color.bg, null)
    private val lineColor = res.getColor(R.color.line, null)
    private val face = paint(faceColor)
    private val stroke = paint(edgeColor, strokeW)
    private val edge = paint(edgeColor)
    private val faceRect = RectF()
    private val strokeRect = RectF()
    private val edgePath = Path()
    private var r = radius
    private var pressed = false
    private var enabled = true

    override fun onBoundsChange(bounds: Rect) {
        // The crescent of edge below the face; built here, never in draw().
        val (l, rr, h) = horizontal(bounds)
        val rad = cornerFor(h)
        val below = Path().apply { addRoundRect(l, bounds.top + edgeH, rr, bounds.top + edgeH + h, rad, rad, Path.Direction.CW) }
        val top = Path().apply { addRoundRect(l, bounds.top.toFloat(), rr, bounds.top + h, rad, rad, Path.Direction.CW) }
        edgePath.reset()
        edgePath.op(below, top, Path.Op.DIFFERENCE)
        place()
    }

    private fun horizontal(b: Rect): Triple<Float, Float, Float> {
        val h = (b.height() - edgeH).coerceAtLeast(1f)
        return if (shape == SHAPE_CIRCLE) {
            val d = min(b.width().toFloat(), h)
            Triple(b.exactCenterX() - d / 2, b.exactCenterX() + d / 2, d)
        } else Triple(b.left.toFloat(), b.right.toFloat(), h)
    }

    private fun cornerFor(h: Float): Float = if (shape == SHAPE_RECT) radius else h / 2

    private fun place() {
        val b = bounds
        val (l, rr, h) = horizontal(b)
        r = cornerFor(h)
        val top = b.top + if (pressed && enabled) edgeH else 0f
        faceRect.set(l, top, rr, top + h)
        strokeRect.set(faceRect)
        strokeRect.inset(strokeW / 2, strokeW / 2)
        face.color = if (enabled) faceColor else flatColor
        stroke.color = if (enabled) edgeColor else lineColor
    }

    override fun draw(canvas: Canvas) {
        if (enabled && !pressed) canvas.drawPath(edgePath, edge)
        canvas.drawRoundRect(faceRect, r, r, face)
        canvas.drawRoundRect(strokeRect, r - strokeW / 2, r - strokeW / 2, stroke)
    }

    override fun isStateful() = true

    override fun hasFocusStateSpecified() = false

    override fun onStateChange(state: IntArray): Boolean {
        val p = state.contains(android.R.attr.state_pressed)
        val e = state.contains(android.R.attr.state_enabled)
        if (p == pressed && e == enabled) return false
        pressed = p
        enabled = e
        place()
        return true
    }

    override fun setAlpha(alpha: Int) = Unit

    override fun setColorFilter(colorFilter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        const val SHAPE_RECT = 0
        const val SHAPE_PILL = 1
        const val SHAPE_CIRCLE = 2

        /** The Key attributes of [view]: accent, and shape. */
        fun styleOf(view: View, attrs: AttributeSet?): Pair<Boolean, Int> {
            val a = view.context.obtainStyledAttributes(attrs, R.styleable.Key)
            val out = a.getBoolean(R.styleable.Key_keyAccent, false) to a.getInt(R.styleable.Key_keyShape, SHAPE_RECT)
            a.recycle()
            return out
        }

        /** Gives [view] the key background its Key attributes ask for; returns the edge height. */
        fun applyTo(view: View, attrs: AttributeSet?): Int {
            val a = view.context.obtainStyledAttributes(attrs, R.styleable.Key)
            val accent = a.getBoolean(R.styleable.Key_keyAccent, false)
            val shape = a.getInt(R.styleable.Key_keyShape, SHAPE_RECT)
            a.recycle()
            view.background = KeyDrawable(view.resources, accent, shape)
            return view.resources.dp(1.5f).toInt()
        }
    }
}

/** A key with a text label (style Key, Key.Accent, Key.Pill, Key.Round). */
class KeyButton @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : TextView(context, attrs) {
    private val shape: Int
    private var isAccent: Boolean

    init {
        val (accent, keyShape) = KeyDrawable.styleOf(this, attrs)
        isAccent = accent
        shape = keyShape
        val edge = KeyDrawable.applyTo(this, attrs)
        // Center the label on the face, above the lower edge.
        setPadding(paddingLeft, paddingTop, paddingRight, paddingBottom + edge)
    }

    /** Orange or plain, switched in place (a "tap again to confirm" key); only redrawn when it changes. */
    var accent: Boolean
        get() = isAccent
        set(v) {
            if (v == isAccent) return
            isAccent = v
            background = KeyDrawable(resources, v, shape)
        }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
}

/** A key holding other views: an icon, a lamp, a label and a line under it. */
class KeyBox @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {
    init {
        val edge = KeyDrawable.applyTo(this, attrs)
        setPadding(paddingLeft, paddingTop, paddingRight, paddingBottom + edge)
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
}

/**
 * A small round light: orange when lit, grey when off. The wheel's selection is shown with these.
 * A marked lamp is dark when not lit: "there is something here" (the album key's photos).
 */
class Lamp @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val on = context.getColor(R.color.accent)
    private val off = context.getColor(R.color.line)
    private val dark = context.getColor(R.color.ink2)
    private val p = paint(off)

    var lit: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            recolor()
        }

    var marked: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            recolor()
        }

    private fun recolor() {
        p.color = if (lit) on else if (marked) dark else off
        invalidate()
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawCircle(width / 2f, height / 2f, min(width, height) / 2f, p)
    }
}

/**
 * A lever: a grey slot with a round knob that jumps from one end to the other (no animation) and an
 * orange dot in the free end. Two-way (language, lens direction): the dot is always lit. As an
 * on/off switch: right is on, and the dot is grey when off.
 */
class Lever @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val twoWay: Boolean
    private val inset = resources.dp(2f)
    private val dotR = resources.dp(2.5f)
    private val track = paint(context.getColor(R.color.line))
    private val knob = paint(context.getColor(R.color.key))
    private val ring = paint(context.getColor(R.color.knob_edge), resources.dp(0.5f))
    private val dot = paint(context.getColor(R.color.accent))
    private val dotOn = context.getColor(R.color.accent)
    private val dotOff = context.getColor(R.color.knob_edge)
    private val rect = RectF()

    init {
        val a = context.obtainStyledAttributes(attrs, R.styleable.Lever)
        twoWay = a.getBoolean(R.styleable.Lever_leverTwoWay, false)
        a.recycle()
        updateDot()
    }

    /** Knob at the right end (switch: on; language: english; lens: facing you). */
    var right: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            updateDot()
            invalidate()
        }

    private fun updateDot() {
        dot.color = if (twoWay || right) dotOn else dotOff
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, h / 2, h / 2, track)
        val kr = h / 2 - inset
        val kx = if (right) w - inset - kr else inset + kr
        canvas.drawCircle(w - kx, h / 2, dotR, dot)
        canvas.drawCircle(kx, h / 2, kr, knob)
        canvas.drawCircle(kx, h / 2, kr - ring.strokeWidth / 2, ring)
    }

    override fun getAccessibilityClassName(): CharSequence = Switch::class.java.name

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isCheckable = true
        info.isChecked = right
    }
}

/**
 * The big round control: on the home screen the record dial (needle and inner ring), in the camera
 * the shutter (a round orange button, or an orange square while a clip is filmed).
 */
class Dial @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val ringW = resources.dp(1f)
    private val disc = paint(context.getColor(R.color.key))
    private val discDown = context.getColor(R.color.bg)
    private val discUp = context.getColor(R.color.key)
    private val outer = paint(context.getColor(R.color.line), ringW)
    private val inner = paint(context.getColor(R.color.line), resources.dp(0.5f))
    private val needle = paint(context.getColor(R.color.ink))
    private val button = paint(context.getColor(R.color.accent))
    private val buttonRing = paint(context.getColor(R.color.ink), 1f)
    private val rect = RectF()

    var mode: Int = HOME
        set(v) {
            if (field == v) return
            field = v
            invalidate()
        }

    private val buttonOn = context.getColor(R.color.accent)
    private val buttonOff = context.getColor(R.color.line)

    /** Pressed: the disc goes grey. Disabled (camera not ready, lens turning): the button goes grey. */
    override fun drawableStateChanged() {
        super.drawableStateChanged()
        val c = if (isPressed) discDown else discUp
        val b = if (isEnabled) buttonOn else buttonOff
        if (disc.color != c || button.color != b) {
            disc.color = c
            button.color = b
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val rOut = min(width, height) / 2f
        canvas.drawCircle(cx, cy, rOut - ringW, disc)
        canvas.drawCircle(cx, cy, rOut - ringW / 2, outer)
        val unit = rOut / 69f // the home dial is 138 dp across; everything scales with it
        if (mode == HOME) {
            canvas.drawCircle(cx, cy, rOut - 10 * unit, inner)
            val nw = 1.5f * unit
            rect.set(cx - nw / 2, cy - rOut + 15 * unit, cx + nw / 2, cy - rOut + 35 * unit)
            canvas.drawRoundRect(rect, nw / 2, nw / 2, needle)
            drawButton(canvas, cx, cy, 28 * unit, 3 * unit, round = true)
        } else {
            val u = rOut / 38f // the shutter is 76 dp across
            if (mode == SHUTTER_STOP) drawButton(canvas, cx, cy, 13 * u, 2.5f * u, round = false)
            else drawButton(canvas, cx, cy, 21 * u, 2.5f * u, round = true)
        }
    }

    /** Orange face with an ink ring drawn just outside it (no layer under the orange). */
    private fun drawButton(canvas: Canvas, cx: Float, cy: Float, half: Float, ring: Float, round: Boolean) {
        buttonRing.strokeWidth = ring
        if (round) {
            canvas.drawCircle(cx, cy, half, button)
            canvas.drawCircle(cx, cy, half + ring / 2, buttonRing)
        } else {
            val cr = half / 4
            rect.set(cx - half, cy - half, cx + half, cy + half)
            canvas.drawRoundRect(rect, cr, cr, button)
            rect.inset(-ring / 2, -ring / 2)
            canvas.drawRoundRect(rect, cr + ring / 2, cr + ring / 2, buttonRing)
        }
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    companion object {
        const val HOME = 0
        const val SHUTTER = 1
        const val SHUTTER_STOP = 2
    }
}

/**
 * The recording reel. The whole view is turned by its rotation property (one step a second), which
 * moves the needle and the photo marks without redrawing; the rings and the hub are round, so
 * turning them changes nothing. Marks are only redrawn when one is added.
 */
class ReelView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val ringW = resources.dp(1f)
    private val disc = paint(context.getColor(R.color.key))
    private val outer = paint(context.getColor(R.color.line), ringW)
    private val inner = paint(context.getColor(R.color.line), resources.dp(0.5f))
    private val ink = paint(context.getColor(R.color.ink))
    private val hubRing = paint(context.getColor(R.color.ink), 1f)
    private val accent = paint(context.getColor(R.color.accent))
    private val markRing = paint(context.getColor(R.color.ink), resources.dp(0.5f))
    private val rect = RectF()
    private var marks = FloatArray(8)
    private var markCount = 0

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** Degrees of each mark in the reel's frame (see core.Reel). Redraws only if they changed. */
    fun setMarks(degrees: FloatArray, count: Int) {
        if (count == markCount && (0 until count).all { marks[it] == degrees[it] }) return
        if (marks.size < count) marks = FloatArray(count * 2)
        System.arraycopy(degrees, 0, marks, 0, count)
        markCount = count
        invalidate()
    }

    /** The reel's turn; a property change only (no redraw). */
    fun setTurn(degrees: Float) {
        if (rotation != degrees) rotation = degrees
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val rOut = min(width, height) / 2f
        val u = rOut / 53f // 106 dp across
        canvas.drawCircle(cx, cy, rOut - ringW, disc)
        canvas.drawCircle(cx, cy, rOut - ringW / 2, outer)
        canvas.drawCircle(cx, cy, rOut - 11 * u, inner)
        val nw = 1.5f * u
        rect.set(cx - nw / 2, cy - rOut + 13 * u, cx + nw / 2, cy - rOut + 30 * u)
        canvas.drawRoundRect(rect, nw / 2, nw / 2, ink)
        // Hub: an ink annulus round an orange centre, so the centre has one layer under it.
        canvas.drawCircle(cx, cy, 5 * u, accent)
        hubRing.strokeWidth = 12 * u
        canvas.drawCircle(cx, cy, 11 * u, hubRing)
        val mr = 3.5f * u
        val dist = rOut - 5.5f * u
        for (i in 0 until markCount) {
            val a = Math.toRadians(marks[i].toDouble() - 90.0)
            val x = cx + dist * Math.cos(a).toFloat()
            val y = cy + dist * Math.sin(a).toFloat()
            canvas.drawCircle(x, y, mr, accent)
            canvas.drawCircle(x, y, mr + markRing.strokeWidth / 2, markRing)
        }
    }
}

/**
 * Level bars on the small black screen: a short history of the input level, loud parts in orange.
 * [push] redraws this view only.
 */
class LevelBars @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val history = LevelHistory(34)
    private val calm = paint(context.getColor(R.color.display_text))
    private val hot = paint(context.getColor(R.color.accent))
    private val barW = resources.dp(3f)
    private val minH = resources.dp(2.5f)

    private var lastStep = -1
    private var sameRun = 0

    /**
     * Adds a level. When the whole visible history is one and the same value (silence, a muted
     * mic) nothing on screen would change, so the view is not redrawn.
     */
    fun push(level: Float) {
        history.push(level)
        val step = (level.coerceIn(0f, 1f) * 64).toInt()
        sameRun = if (step == lastStep) sameRun + 1 else 0
        lastStep = step
        if (sameRun < history.size) invalidate()
    }

    fun clear() {
        history.clear()
        lastStep = -1
        sameRun = 0
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val n = history.size
        val h = height.toFloat()
        val step = (width - barW) / (n - 1)
        for (i in 0 until n) {
            val v = history[i]
            val bh = minH + (h - minH) * v
            val x = i * step
            canvas.drawRect(x, h - bh, x + barW, h, if (v > LevelHistory.HOT) hot else calm)
        }
    }
}
