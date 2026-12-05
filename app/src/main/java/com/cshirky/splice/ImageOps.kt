package com.cshirky.splice

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect

/** Pure bitmap operations. All coordinates are in image pixels; ranges are [start, end). */
object ImageOps {

    fun crop(src: Bitmap, r: Rect): Bitmap =
        Bitmap.createBitmap(src, r.left, r.top, r.width(), r.height())

    /** Delete rows [a, b) and join the part above to the part below. */
    fun removeRows(src: Bitmap, a: Int, b: Int): Bitmap {
        val w = src.width
        val h = src.height
        val out = blank(src, w, h - (b - a))
        val c = Canvas(out)
        if (a > 0) c.drawBitmap(src, Rect(0, 0, w, a), Rect(0, 0, w, a), null)
        if (b < h) c.drawBitmap(src, Rect(0, b, w, h), Rect(0, a, w, out.height), null)
        return out
    }

    /** Delete columns [a, b) and join the part on the left to the part on the right. */
    fun removeCols(src: Bitmap, a: Int, b: Int): Bitmap {
        val w = src.width
        val h = src.height
        val out = blank(src, w - (b - a), h)
        val c = Canvas(out)
        if (a > 0) c.drawBitmap(src, Rect(0, 0, a, h), Rect(0, 0, a, h), null)
        if (b < w) c.drawBitmap(src, Rect(b, 0, w, h), Rect(a, 0, out.width, h), null)
        return out
    }

    private fun blank(src: Bitmap, w: Int, h: Int): Bitmap =
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
            it.density = src.density
            it.setHasAlpha(src.hasAlpha())
        }
}
