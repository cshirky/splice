package com.cshirky.splice

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** An image picked for joining, with what's needed to name and encode the result. */
class JoinImage(val bitmap: Bitmap, val name: String, val isJpeg: Boolean)

/** Where one image sits: its size multiplier, and its start along the seam in output px. */
data class Placement(val scale: Float = 1f, val offset: Float = 0f)

/** Everything needed to reopen the join screen as it was. */
class JoinState(val images: List<JoinImage?>, val vertical: Boolean, val placements: List<Placement>)

/** Output size, and the output rectangle each image is drawn into. */
class JoinPlan(val width: Int, val height: Int, val dst: List<Rect>)

/**
 * Positions two images against each other along a shared seam. Vertical: the bottom edge of
 * image 1 meets the top edge of image 2. Horizontal: the right edge of image 1 meets the left
 * edge of image 2. The seam always stays closed: dragging an image slides it along the seam,
 * and pinching it resizes it away from the seam.
 *
 * Layout coordinates are output pixels with the seam at 0 on the "main" axis (across the seam);
 * "cross" is the axis along the seam. The view transform is screen = layout * viewScale + (tx, ty).
 */
class JoinView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    /** Called whenever the images or their placement change. */
    var onChanged: (() -> Unit)? = null

    var vertical = true
        set(value) {
            if (field == value) return
            field = value
            resetPlacement()
        }

    private val images = arrayOfNulls<JoinImage>(2)
    private val tiled = arrayOfNulls<TiledBitmap>(2)
    private val placed = arrayOf(Placement(), Placement())

    val isReady get() = images.all { it != null }
    val isEmpty get() = images.all { it == null }

    // ---- view transform ----
    private var viewScale = 1f
    private var tx = 0f
    private var ty = 0f
    /** True while the view shows everything; it then refits itself after each gesture. */
    private var fitted = true
    private var animator: ValueAnimator? = null

    private val dp = resources.displayMetrics.density
    private val pad = 20 * dp
    private val hitSlop = 28 * dp
    private val snapDistance = 6 * dp
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val gapPaint = Paint().apply { color = Color.WHITE }
    private val backPaint = Paint().apply { color = BACKGROUND }
    private val seamPaint = Paint().apply { color = Color.rgb(0xBA, 0x68, 0xC8); strokeWidth = 2 * dp }

    // ------------------------------------------------------------------ public API

    fun image(i: Int): JoinImage? = images[i]

    fun setImage(i: Int, img: JoinImage) {
        images[i] = img
        tiled[i] = TiledBitmap(img.bitmap)
        resetPlacement()
    }

    fun state() = JoinState(images.toList(), vertical, placed.toList())

    fun restore(s: JoinState) {
        vertical = s.vertical
        for (i in 0..1) {
            images[i] = s.images[i]
            tiled[i] = s.images[i]?.let { TiledBitmap(it.bitmap) }
            placed[i] = s.placements[i]
        }
        fit()
        changed()
    }

    fun clear() {
        images.fill(null)
        tiled.fill(null)
        resetPlacement()
    }

    /** Both images the same size along the seam; the smaller is enlarged so no detail is lost. */
    fun resetPlacement() {
        val target = images.maxOf { it?.let { img -> cross(img.bitmap) } ?: 0 }.toFloat()
        for (i in 0..1) {
            placed[i] = Placement(images[i]?.let { target / cross(it.bitmap) } ?: 1f, 0f)
        }
        fit()
        changed()
    }

    /** Whole-pixel layout of the result, or null until both images are chosen. */
    fun plan(): JoinPlan? {
        if (!isReady) return null
        val b = bounds()
        // Keep the result within the same pixel budget as loading, and JPEG's 65535 px side limit.
        val k = min(
            1.0, min(
                sqrt(MAX_PIXELS / (b.width().toDouble() * b.height())),
                MAX_SIDE / max(b.width(), b.height()).toDouble()
            )
        )
        val crossMin = if (vertical) b.left else b.top
        fun px(v: Double) = max(1, (v * k).roundToInt())
        val main = (0..1).map { px(main(images[it]!!.bitmap) * placed[it].scale.toDouble()) }
        val dst = (0..1).map { i ->
            // Round start and size separately so an image at 100% is copied pixel for pixel.
            val c0 = ((placed[i].offset - crossMin) * k).roundToInt()
            val c1 = c0 + px(cross(images[i]!!.bitmap) * placed[i].scale.toDouble())
            val m0 = if (i == 0) 0 else main[0]
            val m1 = m0 + main[i]
            if (vertical) Rect(c0, m0, c1, m1) else Rect(m0, c0, m1, c1)
        }
        return JoinPlan(dst.maxOf { it.right }, dst.maxOf { it.bottom }, dst)
    }

    fun describe(): String {
        if (isEmpty) return "Choose two images to join"
        val p = plan() ?: return "Now choose image ${if (images[0] == null) 1 else 2}"
        val pct = placed.map { (it.scale * 100).roundToInt() }
        return "Image 1: ${pct[0]}%  ·  Image 2: ${pct[1]}%  →  ${p.width} × ${p.height}"
    }

    // ------------------------------------------------------------------ geometry

    private fun cross(b: Bitmap) = if (vertical) b.width else b.height
    private fun main(b: Bitmap) = if (vertical) b.height else b.width
    private fun crossSize(i: Int) = cross(images[i]!!.bitmap) * placed[i].scale

    private fun imageRect(i: Int): RectF? {
        val img = images[i] ?: return null
        val c0 = placed[i].offset
        val c1 = c0 + crossSize(i)
        val m = main(img.bitmap) * placed[i].scale
        val m0 = if (i == 0) -m else 0f
        val m1 = if (i == 0) 0f else m
        return if (vertical) RectF(c0, m0, c1, m1) else RectF(m0, c0, m1, c1)
    }

    private fun bounds(): RectF {
        val r = RectF()
        for (i in 0..1) imageRect(i)?.let { if (r.isEmpty) r.set(it) else r.union(it) }
        return r
    }

    private fun toScreen(r: RectF) = RectF(
        tx + r.left * viewScale, ty + r.top * viewScale, tx + r.right * viewScale, ty + r.bottom * viewScale
    )

    /** Place image [i], snapping to the other image's size and edges and keeping them touching. */
    private fun place(i: Int, scale: Float, offset: Float) {
        val other = 1 - i
        val oSize = crossSize(other)
        val o0 = placed[other].offset
        val own = cross(images[i]!!.bitmap)
        val snap = snapDistance / viewScale

        val s = if (abs(own * scale - oSize) < snap) oSize / own else scale
        val size = own * s
        val touch = min(size, oSize) / 10
        val off = offset.coerceIn(o0 + touch - size, o0 + oSize - touch)
        val target = floatArrayOf(o0, o0 + oSize - size, o0 + (oSize - size) / 2).minByOrNull { abs(it - off) }!!
        placed[i] = Placement(s, if (abs(target - off) < snap) target else off)
        changed()
    }

    // ------------------------------------------------------------------ drawing

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(BACKGROUND)
        if (isEmpty) return
        val all = toScreen(bounds())
        // Uncovered corners come out white in the result, so show them white here.
        if (isReady) canvas.drawRect(all, gapPaint)
        for (i in 0..1) {
            val r = toScreen(imageRect(i) ?: continue)
            if (images[i]!!.bitmap.hasAlpha()) canvas.drawRect(r, backPaint)
            tiled[i]!!.draw(canvas, r.left, r.top, placed[i].scale * viewScale, width, height)
        }
        // Mark the seam only beside the images, so it doesn't hide the join itself.
        if (vertical) {
            canvas.drawLine(0f, ty, all.left, ty, seamPaint)
            canvas.drawLine(all.right, ty, width.toFloat(), ty, seamPaint)
        } else {
            canvas.drawLine(tx, 0f, tx, all.top, seamPaint)
            canvas.drawLine(tx, all.bottom, tx, height.toFloat(), seamPaint)
        }
    }

    // ------------------------------------------------------------------ transform

    private fun fitScale(): Float {
        val b = bounds()
        if (b.isEmpty) return 1f
        return min(max(1f, width - 2 * pad) / b.width(), max(1f, height - 2 * pad) / b.height())
    }

    private fun maxScale() = max(fitScale() * 30f, 8f)

    private fun fit() {
        animator?.cancel()
        fitted = true
        viewScale = fitScale()
        clampX(); clampY()
        invalidate()
    }

    private fun clampX() {
        val b = bounds()
        tx = clampAxis(tx, b.left * viewScale, b.width() * viewScale, width)
    }

    private fun clampY() {
        val b = bounds()
        ty = clampAxis(ty, b.top * viewScale, b.height() * viewScale, height)
    }

    /** Center the content if it fits in the view, otherwise keep it from being panned away. */
    private fun clampAxis(t: Float, start: Float, size: Float, view: Int): Float =
        if (size <= view - 2 * pad + 0.5f) (view - size) / 2 - start
        else (t + start).coerceIn(view - pad - size, pad) - start

    private fun zoomView(scale: Float, x: Float, y: Float) {
        val ns = scale.coerceIn(fitScale(), maxScale())
        val k = ns / viewScale
        tx = x - (x - tx) * k
        ty = y - (y - ty) * k
        viewScale = ns
        fitted = ns <= fitScale() * 1.01f
        clampX(); clampY()
        invalidate()
    }

    /** After a gesture, glide back to showing everything, or at least to a valid position. */
    private fun settle() {
        val s0 = viewScale; val x0 = tx; val y0 = ty
        viewScale = if (fitted) fitScale() else viewScale.coerceIn(fitScale(), maxScale())
        clampX(); clampY()
        val s1 = viewScale; val x1 = tx; val y1 = ty
        if (s0 == s1 && x0 == x1 && y0 == y1) return
        viewScale = s0; tx = x0; ty = y0
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180
            addUpdateListener {
                val f = it.animatedValue as Float
                viewScale = s0 + (s1 - s0) * f
                tx = x0 + (x1 - x0) * f
                ty = y0 + (y1 - y0) * f
                invalidate()
            }
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fit()
    }

    // ------------------------------------------------------------------ touch

    private var active = NONE       // image being dragged or pinched; NONE moves the view
    private var rawScale = 1f       // where the fingers have put it, before snapping
    private var rawOffset = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false
    private var ignoreMoves = false // a second finger or a double-tap ends one-finger dragging

    private fun grab(x: Float, y: Float) {
        active = hitTest(x, y)
        if (active != NONE) {
            rawScale = placed[active].scale
            rawOffset = placed[active].offset
        }
    }

    private fun hitTest(x: Float, y: Float): Int {
        if (!isReady) return NONE
        val rects = (0..1).map { toScreen(imageRect(it)!!) }
        val inside = rects.indexOfFirst { it.contains(x, y) }
        if (inside >= 0) return inside
        // Just outside an image still counts, so thin ones can be grabbed.
        fun distance(r: RectF) = hypot(
            max(0f, max(r.left - x, x - r.right)), max(0f, max(r.top - y, y - r.bottom))
        )
        return (0..1).minByOrNull { distance(rects[it]) }!!.takeIf { distance(rects[it]) < hitSlop } ?: NONE
    }

    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private var fx = 0f
            private var fy = 0f

            override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                fx = d.focusX; fy = d.focusY
                grab(fx, fy)
                return true
            }

            override fun onScale(d: ScaleGestureDetector): Boolean {
                if (active == NONE) {
                    tx += d.focusX - fx
                    ty += d.focusY - fy
                    zoomView(viewScale * d.scaleFactor, d.focusX, d.focusY)
                } else {
                    // Keep the point between the fingers under them, along the seam.
                    val before = if (vertical) (fx - tx) / viewScale else (fy - ty) / viewScale
                    val now = if (vertical) (d.focusX - tx) / viewScale else (d.focusY - ty) / viewScale
                    val same = crossSize(1 - active) / cross(images[active]!!.bitmap)
                    val ns = (rawScale * d.scaleFactor).coerceIn(same / 20, same * 20)
                    rawOffset = now - (before - rawOffset) * (ns / rawScale)
                    rawScale = ns
                    place(active, rawScale, rawOffset)
                }
                fx = d.focusX; fy = d.focusY
                return true
            }
        }).apply { isQuickScaleEnabled = false }

    private val gestureDetector = GestureDetector(context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                ignoreMoves = true
                // Zoom to actual output pixels, for lining things up exactly; or back out.
                if (fitted) zoomView(max(fitScale() * 3f, 1f), e.x, e.y) else fit()
                return true
            }
        })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isEnabled || isEmpty) return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                animator?.cancel()
                dragging = false
                ignoreMoves = false
                lastX = e.x; lastY = e.y
                grab(e.x, e.y)
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_POINTER_DOWN -> ignoreMoves = true
        }
        scaleDetector.onTouchEvent(e)
        gestureDetector.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> if (!ignoreMoves) {
                val dx = e.x - lastX
                val dy = e.y - lastY
                if (dragging || hypot(dx, dy) > touchSlop) {
                    // The first move only arms the drag, so the image doesn't jump by the slop.
                    if (dragging) drag(dx, dy)
                    dragging = true
                    lastX = e.x; lastY = e.y
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> settle()
        }
        return true
    }

    private fun drag(dx: Float, dy: Float) {
        if (active == NONE) {
            tx += dx; ty += dy
            clampX(); clampY()
        } else {
            rawOffset += (if (vertical) dx else dy) / viewScale
            place(active, rawScale, rawOffset)
            // Across the seam the images can't move, so that part of the drag pans the view.
            if (vertical) { ty += dy; clampY() } else { tx += dx; clampX() }
        }
        invalidate()
    }

    private fun changed() {
        invalidate()
        onChanged?.invoke()
    }

    private companion object {
        const val NONE = -1
        const val MAX_PIXELS = 80_000_000.0
        const val MAX_SIDE = 65_000.0
        val BACKGROUND = Color.rgb(0x12, 0x12, 0x12)
    }
}
