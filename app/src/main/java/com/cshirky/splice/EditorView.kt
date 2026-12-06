package com.cshirky.splice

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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Shows the image with pinch-zoom / pan, and lets the user drag either
 * - the four edges of a trim rectangle (Mode.TRIM), or
 * - two lines bounding a band of rows (Mode.CUT_ROWS) or columns (Mode.CUT_COLS) to delete.
 *
 * Selection state is kept in image-pixel coordinates; the view transform is
 * screen = image * scale + (tx, ty).
 */
class EditorView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    enum class Mode { TRIM, CUT_ROWS, CUT_COLS }

    /** Called whenever the selection changes, so the host can update its labels. */
    var onSelectionChanged: (() -> Unit)? = null

    var mode = Mode.TRIM
        set(value) {
            field = value
            showSelection = true
            resetSelection()
        }

    /**
     * Whether the trim/cut overlay is shown and editable. Turned off after an edit is
     * applied, so the result is shown clean; choosing a mode (setting [mode]) turns it back on.
     * While off, touches only zoom and pan.
     */
    var showSelection = true
        set(value) {
            field = value
            notifyChanged()
        }

    var image: Bitmap? = null
        private set

    // ---- what we actually draw (may be downsampled and/or tiled for huge images) ----
    private var drawFactor = 1f                 // draw-bitmap px per image px
    private val tiles = ArrayList<Pair<Bitmap, Rect>>() // bitmap + its position in draw px

    // ---- selection, image px ----
    private var trimL = 0f
    private var trimT = 0f
    private var trimR = 0f
    private var trimB = 0f
    private var cutA = 0f
    private var cutB = 0f

    // ---- view transform ----
    private var scale = 1f
    private var tx = 0f
    private var ty = 0f

    private val dp = resources.displayMetrics.density
    private val pad = 20 * dp
    private val slop = 28 * dp

    private val trimColor = Color.rgb(0x4F, 0xC3, 0xF7)
    private val cutColor = Color.rgb(0xFF, 0x52, 0x52)

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dimPaint = Paint().apply { color = Color.argb(0xA0, 0, 0, 0) }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2 * dp
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bandPaint = Paint().apply { color = Color.argb(0x70, 0xFF, 0x30, 0x30) }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 14 * dp; textAlign = Paint.Align.CENTER
        setShadowLayer(3 * dp, 0f, 0f, Color.BLACK)
    }

    // ------------------------------------------------------------------ public API

    /**
     * Show a new bitmap. If [keepView] is true the current zoom is kept and the content is
     * shifted by ([shiftX], [shiftY]) image px — so after trimming the top-left away, the
     * remaining picture stays where it was on screen instead of jumping.
     */
    fun setImage(bmp: Bitmap, keepView: Boolean = false, shiftX: Int = 0, shiftY: Int = 0) {
        image = bmp
        buildTiles(bmp)
        if (keepView && width > 0) {
            tx += shiftX * scale
            ty += shiftY * scale
            clampTransform()
        } else {
            fit()
        }
        resetSelection()
    }

    /** Integer trim rectangle, or null if it covers the whole image. */
    fun trimRect(): Rect? {
        if (!showSelection || mode != Mode.TRIM) return null
        val img = image ?: return null
        val r = Rect(trimL.roundToInt(), trimT.roundToInt(), trimR.roundToInt(), trimB.roundToInt())
        r.intersect(0, 0, img.width, img.height)
        if (r.width() < 1 || r.height() < 1) return null
        if (r.left == 0 && r.top == 0 && r.right == img.width && r.bottom == img.height) return null
        return r
    }

    /** Integer [start, end) band to delete, or null if empty / the whole image. */
    fun cutRange(): IntRange? {
        if (!showSelection || mode == Mode.TRIM) return null
        val img = image ?: return null
        val limit = if (mode == Mode.CUT_ROWS) img.height else img.width
        val a = cutA.roundToInt().coerceIn(0, limit)
        val b = cutB.roundToInt().coerceIn(0, limit)
        if (b - a < 1 || b - a >= limit) return null
        return a until b
    }

    fun describe(): String {
        val img = image ?: return "Open an image to begin"
        if (!showSelection) return "Choose Trim edges, Horizontal or Vertical for another edit"
        return when (mode) {
            Mode.TRIM -> {
                val r = trimRect()
                if (r == null) "Drag the edges inward to trim"
                else "Trim to ${r.width()} × ${r.height()}"
            }
            Mode.CUT_ROWS, Mode.CUT_COLS -> {
                val r = cutRange()
                val horiz = mode == Mode.CUT_ROWS
                if (r == null) "Drag the two lines around the part to remove"
                else {
                    val n = r.last - r.first + 1
                    val left = (if (horiz) img.height else img.width) - n
                    val band = if (horiz) "horizontal" else "vertical"
                    val dim = if (horiz) "tall" else "wide"
                    "Cut $band band ${r.first}–${r.last + 1} ($n px) → $left px $dim"
                }
            }
        }
    }

    fun resetSelection() {
        val img = image
        if (img == null) {
            notifyChanged(); return
        }
        trimL = 0f; trimT = 0f; trimR = img.width.toFloat(); trimB = img.height.toFloat()
        when (mode) {
            Mode.TRIM -> {}
            Mode.CUT_ROWS -> {
                // Default band: a slice in the middle of what's currently on screen.
                val top = max(0f, (0 - ty) / scale)
                val bot = min(img.height.toFloat(), (height - ty) / scale)
                val c = (top + bot) / 2
                val half = max(1f, (bot - top) / 10)
                cutA = (c - half).coerceIn(0f, img.height.toFloat())
                cutB = (c + half).coerceIn(0f, img.height.toFloat())
            }
            Mode.CUT_COLS -> {
                val l = max(0f, (0 - tx) / scale)
                val r = min(img.width.toFloat(), (width - tx) / scale)
                val c = (l + r) / 2
                val half = max(1f, (r - l) / 10)
                cutA = (c - half).coerceIn(0f, img.width.toFloat())
                cutB = (c + half).coerceIn(0f, img.width.toFloat())
            }
        }
        notifyChanged()
    }

    // ------------------------------------------------------------------ drawing

    private fun buildTiles(bmp: Bitmap) {
        tiles.clear()
        // Hardware-accelerated canvases refuse bitmaps over ~100 MB and textures over the
        // GPU's max size, so very large images (long scrolling screenshots) are drawn from
        // tiles, downsampled only if they are truly enormous.
        val maxBytes = 120L * 1024 * 1024
        val bytes = bmp.width.toLong() * bmp.height * 4
        drawFactor = if (bytes > maxBytes) sqrt(maxBytes.toDouble() / bytes).toFloat() else 1f
        val src = if (drawFactor < 1f) Bitmap.createScaledBitmap(
            bmp, max(1, (bmp.width * drawFactor).toInt()), max(1, (bmp.height * drawFactor).toInt()), true
        ) else bmp

        val tileSize = 2048
        if (src.width <= tileSize && src.height <= tileSize) {
            tiles.add(src to Rect(0, 0, src.width, src.height))
            return
        }
        var y = 0
        while (y < src.height) {
            val h = min(tileSize, src.height - y)
            var x = 0
            while (x < src.width) {
                val w = min(tileSize, src.width - x)
                tiles.add(Bitmap.createBitmap(src, x, y, w, h) to Rect(x, y, x + w, y + h))
                x += w
            }
            y += h
        }
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.rgb(0x12, 0x12, 0x12))
        val img = image ?: return

        // Image
        canvas.save()
        canvas.translate(tx, ty)
        val s = scale / drawFactor
        canvas.scale(s, s)
        // Crisp pixels when zoomed in, smooth when zoomed out.
        bitmapPaint.isFilterBitmap = s < 2f
        val visL = -tx / s; val visT = -ty / s
        val visR = (width - tx) / s; val visB = (height - ty) / s
        for ((bmp, r) in tiles) {
            if (r.right < visL || r.left > visR || r.bottom < visT || r.top > visB) continue
            canvas.drawBitmap(bmp, r.left.toFloat(), r.top.toFloat(), bitmapPaint)
        }
        canvas.restore()

        val il = tx
        val it = ty
        val ir = tx + img.width * scale
        val ib = ty + img.height * scale

        if (!showSelection) return
        when (mode) {
            Mode.TRIM -> drawTrim(canvas, il, it, ir, ib)
            Mode.CUT_ROWS -> drawCutRows(canvas, il, ir)
            Mode.CUT_COLS -> drawCutCols(canvas, it, ib)
        }
    }

    private fun drawTrim(c: Canvas, il: Float, it: Float, ir: Float, ib: Float) {
        val l = sx(trimL); val t = sy(trimT); val r = sx(trimR); val b = sy(trimB)
        c.drawRect(il, it, ir, t, dimPaint)
        c.drawRect(il, b, ir, ib, dimPaint)
        c.drawRect(il, t, l, b, dimPaint)
        c.drawRect(r, t, ir, b, dimPaint)

        linePaint.color = trimColor
        c.drawRect(l, t, r, b, linePaint)

        handlePaint.color = trimColor
        val hl = 28 * dp; val hw = 6 * dp
        val cx = (l + r) / 2; val cy = (t + b) / 2
        // Edge handles: bars at the middle of each edge
        c.drawRoundRect(RectF(cx - hl / 2, t - hw / 2, cx + hl / 2, t + hw / 2), hw, hw, handlePaint)
        c.drawRoundRect(RectF(cx - hl / 2, b - hw / 2, cx + hl / 2, b + hw / 2), hw, hw, handlePaint)
        c.drawRoundRect(RectF(l - hw / 2, cy - hl / 2, l + hw / 2, cy + hl / 2), hw, hw, handlePaint)
        c.drawRoundRect(RectF(r - hw / 2, cy - hl / 2, r + hw / 2, cy + hl / 2), hw, hw, handlePaint)
        // Corner dots
        for (x in floatArrayOf(l, r)) for (y in floatArrayOf(t, b)) c.drawCircle(x, y, 6 * dp, handlePaint)
    }

    private fun drawCutRows(c: Canvas, il: Float, ir: Float) {
        val a = sy(cutA); val b = sy(cutB)
        c.drawRect(il, a, ir, b, bandPaint)
        linePaint.color = cutColor
        c.drawLine(0f, a, width.toFloat(), a, linePaint)
        c.drawLine(0f, b, width.toFloat(), b, linePaint)
        val hx = width / 2f
        drawPill(c, hx, a, horizontal = true)
        drawPill(c, hx, b, horizontal = true)
        cutRange()?.let { r ->
            if (b - a > labelPaint.textSize * 1.5f) {
                c.drawText("✂ ${r.last - r.first + 1} px", hx, (a + b) / 2 + labelPaint.textSize / 3, labelPaint)
            }
        }
    }

    private fun drawCutCols(c: Canvas, it: Float, ib: Float) {
        val a = sx(cutA); val b = sx(cutB)
        c.drawRect(a, it, b, ib, bandPaint)
        linePaint.color = cutColor
        c.drawLine(a, 0f, a, height.toFloat(), linePaint)
        c.drawLine(b, 0f, b, height.toFloat(), linePaint)
        val hy = height / 2f
        drawPill(c, a, hy, horizontal = false)
        drawPill(c, b, hy, horizontal = false)
        cutRange()?.let { r ->
            if (b - a > 60 * dp) {
                c.drawText("✂ ${r.last - r.first + 1} px", (a + b) / 2, hy + 30 * dp, labelPaint)
            }
        }
    }

    private fun drawPill(c: Canvas, x: Float, y: Float, horizontal: Boolean) {
        val long = 44 * dp; val short = 14 * dp
        val rect = if (horizontal) RectF(x - long / 2, y - short / 2, x + long / 2, y + short / 2)
        else RectF(x - short / 2, y - long / 2, x + short / 2, y + long / 2)
        handlePaint.color = cutColor
        c.drawRoundRect(rect, short / 2, short / 2, handlePaint)
        handlePaint.color = Color.WHITE
        val g = 3 * dp
        for (i in -1..1) {
            if (horizontal) c.drawCircle(x + i * 3 * g, y, g / 2.2f, handlePaint)
            else c.drawCircle(x, y + i * 3 * g, g / 2.2f, handlePaint)
        }
    }

    private fun sx(ix: Float) = tx + ix * scale
    private fun sy(iy: Float) = ty + iy * scale
    private fun ix(sx: Float) = (sx - tx) / scale
    private fun iy(sy: Float) = (sy - ty) / scale

    // ------------------------------------------------------------------ transform

    private fun fitScale(): Float {
        val img = image ?: return 1f
        val aw = max(1f, width - 2 * pad); val ah = max(1f, height - 2 * pad)
        return min(aw / img.width, ah / img.height)
    }

    private fun maxScale() = max(fitScale() * 30f, 8f)

    private fun fit() {
        val img = image ?: return
        if (width == 0) return
        scale = fitScale()
        tx = (width - img.width * scale) / 2
        ty = (height - img.height * scale) / 2
        invalidate()
    }

    private fun clampTransform() {
        val img = image ?: return
        scale = scale.coerceIn(fitScale(), maxScale())
        val iw = img.width * scale; val ih = img.height * scale
        tx = if (iw <= width - 2 * pad) (width - iw) / 2 else tx.coerceIn(width - pad - iw, pad)
        ty = if (ih <= height - 2 * pad) (height - ih) / 2 else ty.coerceIn(height - pad - ih, pad)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (image != null) {
            fit()
            if (mode != Mode.TRIM) resetSelection()
        }
    }

    // ------------------------------------------------------------------ touch

    private enum class Grab { NONE, PAN, L, T, R, B, LT, RT, LB, RB, A, B_, BAND }

    private var grab = Grab.NONE
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var startA = 0f
    private var startB = 0f
    private var multiTouch = false

    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private var fx = 0f
            private var fy = 0f

            override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                fx = d.focusX; fy = d.focusY
                return image != null
            }

            override fun onScale(d: ScaleGestureDetector): Boolean {
                val ns = (scale * d.scaleFactor).coerceIn(fitScale(), maxScale())
                val k = ns / scale
                tx = d.focusX - (d.focusX - tx) * k + (d.focusX - fx)
                ty = d.focusY - (d.focusY - ty) * k + (d.focusY - fy)
                fx = d.focusX; fy = d.focusY
                scale = ns
                clampTransform()
                invalidate()
                return true
            }
        })

    private val gestureDetector = GestureDetector(context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val img = image ?: return false
                val fs = fitScale()
                if (scale > fs * 1.05f) {
                    fit()
                } else {
                    // Zoom so the image's narrow side fills the screen (good for long screenshots),
                    // keeping the tapped point under the finger.
                    val target = max(
                        fs * 2.5f,
                        if (img.height > img.width) (width - 2 * pad) / img.width
                        else (height - 2 * pad) / img.height
                    ).coerceAtMost(maxScale())
                    val k = target / scale
                    tx = e.x - (e.x - tx) * k
                    ty = e.y - (e.y - ty) * k
                    scale = target
                    clampTransform()
                    invalidate()
                }
                return true
            }
        })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (image == null) return true
        scaleDetector.onTouchEvent(e)
        if (grab == Grab.NONE || grab == Grab.PAN) gestureDetector.onTouchEvent(e)

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                multiTouch = false
                downX = e.x; downY = e.y
                lastX = e.x; lastY = e.y
                grab = hitTest(e.x, e.y)
                startA = cutA; startB = cutB
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                multiTouch = true
                grab = Grab.NONE
            }
            MotionEvent.ACTION_MOVE -> {
                if (!multiTouch && !scaleDetector.isInProgress) {
                    when (grab) {
                        Grab.NONE, Grab.PAN -> {
                            tx += e.x - lastX
                            ty += e.y - lastY
                            clampTransform()
                            invalidate()
                        }
                        else -> dragTo(e.x, e.y)
                    }
                }
                lastX = e.x; lastY = e.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                grab = Grab.NONE
                multiTouch = false
            }
        }
        return true
    }

    private fun hitTest(x: Float, y: Float): Grab {
        if (!showSelection) return Grab.PAN
        when (mode) {
            Mode.TRIM -> {
                val l = sx(trimL); val t = sy(trimT); val r = sx(trimR); val b = sy(trimB)
                val inY = y in (t - slop)..(b + slop)
                val inX = x in (l - slop)..(r + slop)
                val dl = abs(x - l); val dr = abs(x - r); val dt = abs(y - t); val db = abs(y - b)
                val h = when {
                    !inY -> null
                    dl < slop && (dl <= dr) -> 'L'
                    dr < slop -> 'R'
                    else -> null
                }
                val v = when {
                    !inX -> null
                    dt < slop && (dt <= db) -> 'T'
                    db < slop -> 'B'
                    else -> null
                }
                return when {
                    h == 'L' && v == 'T' -> Grab.LT
                    h == 'R' && v == 'T' -> Grab.RT
                    h == 'L' && v == 'B' -> Grab.LB
                    h == 'R' && v == 'B' -> Grab.RB
                    h == 'L' -> Grab.L
                    h == 'R' -> Grab.R
                    v == 'T' -> Grab.T
                    v == 'B' -> Grab.B
                    else -> Grab.PAN
                }
            }
            Mode.CUT_ROWS, Mode.CUT_COLS -> {
                val p = if (mode == Mode.CUT_ROWS) y else x
                val a = if (mode == Mode.CUT_ROWS) sy(cutA) else sx(cutA)
                val b = if (mode == Mode.CUT_ROWS) sy(cutB) else sx(cutB)
                val da = abs(p - a); val db = abs(p - b)
                return when {
                    da < slop || db < slop -> when {
                        da < db -> Grab.A
                        db < da -> Grab.B_
                        // Lines on top of each other: pick by which side the finger is on.
                        p < a -> Grab.A
                        else -> Grab.B_
                    }
                    p > a && p < b -> Grab.BAND
                    else -> Grab.PAN
                }
            }
        }
    }

    private fun dragTo(x: Float, y: Float) {
        val img = image ?: return
        val w = img.width.toFloat(); val h = img.height.toFloat()
        val minSize = 1f
        val px = ix(x); val py = iy(y)
        when (grab) {
            Grab.L, Grab.LT, Grab.LB -> trimL = px.coerceIn(0f, trimR - minSize)
            Grab.R, Grab.RT, Grab.RB -> trimR = px.coerceIn(trimL + minSize, w)
            else -> {}
        }
        when (grab) {
            Grab.T, Grab.LT, Grab.RT -> trimT = py.coerceIn(0f, trimB - minSize)
            Grab.B, Grab.LB, Grab.RB -> trimB = py.coerceIn(trimT + minSize, h)
            else -> {}
        }
        val limit = if (mode == Mode.CUT_ROWS) h else w
        val p = if (mode == Mode.CUT_ROWS) py else px
        when (grab) {
            Grab.A -> cutA = p.coerceIn(0f, cutB)
            Grab.B_ -> cutB = p.coerceIn(cutA, limit)
            Grab.BAND -> {
                val delta = if (mode == Mode.CUT_ROWS) (y - downY) / scale else (x - downX) / scale
                val d = delta.coerceIn(-startA, limit - startB)
                cutA = startA + d; cutB = startB + d
            }
            else -> {}
        }
        notifyChanged()
    }

    private fun notifyChanged() {
        invalidate()
        onSelectionChanged?.invoke()
    }
}
