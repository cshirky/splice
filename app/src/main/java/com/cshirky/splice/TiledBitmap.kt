package com.cshirky.splice

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * A bitmap prepared for on-screen drawing. Hardware-accelerated canvases refuse bitmaps over
 * ~100 MB and textures over the GPU's max size, so very large images (long scrolling
 * screenshots) are drawn from tiles, downsampled only if they are truly enormous.
 */
class TiledBitmap(bmp: Bitmap) {

    private val drawFactor: Float                       // draw-bitmap px per image px
    private val tiles = ArrayList<Pair<Bitmap, Rect>>() // bitmap + its position in draw px
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    init {
        val maxBytes = 120L * 1024 * 1024
        val bytes = bmp.width.toLong() * bmp.height * 4
        drawFactor = if (bytes > maxBytes) sqrt(maxBytes.toDouble() / bytes).toFloat() else 1f
        val src = if (drawFactor < 1f) Bitmap.createScaledBitmap(
            bmp, max(1, (bmp.width * drawFactor).toInt()), max(1, (bmp.height * drawFactor).toInt()), true
        ) else bmp

        val tileSize = 2048
        if (src.width <= tileSize && src.height <= tileSize) {
            tiles.add(src to Rect(0, 0, src.width, src.height))
        } else {
            for (y in 0 until src.height step tileSize) for (x in 0 until src.width step tileSize) {
                val w = min(tileSize, src.width - x)
                val h = min(tileSize, src.height - y)
                tiles.add(Bitmap.createBitmap(src, x, y, w, h) to Rect(x, y, x + w, y + h))
            }
        }
    }

    /**
     * Draw with the image's top-left at screen ([left], [top]) and [scale] screen px per image
     * px, skipping tiles outside a [viewW] × [viewH] view.
     */
    fun draw(canvas: Canvas, left: Float, top: Float, scale: Float, viewW: Int, viewH: Int) {
        canvas.save()
        canvas.translate(left, top)
        val s = scale / drawFactor
        canvas.scale(s, s)
        // Crisp pixels when zoomed in, smooth when zoomed out.
        paint.isFilterBitmap = s < 2f
        val visL = -left / s; val visT = -top / s
        val visR = (viewW - left) / s; val visB = (viewH - top) / s
        for ((bmp, r) in tiles) {
            if (r.right < visL || r.left > visR || r.bottom < visT || r.top > visB) continue
            canvas.drawBitmap(bmp, r.left.toFloat(), r.top.toFloat(), paint)
        }
        canvas.restore()
    }
}
