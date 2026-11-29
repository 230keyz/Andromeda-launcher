package com.keyz.andromeda

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * The selected app's ring when Tile background is None: a white outline on the tile's edge, with a soft white glow
 * spreading [glow] px outside it. The glow is drawn as fading rings, not a blur, so it costs the same on every TV.
 */
internal class GlowRing(private val radius: Float, private val stroke: Float, private val glow: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xFFFFFFFF.toInt() }

    override fun draw(c: Canvas) {
        val b = RectF(bounds)
        val steps = 8
        val step = glow / steps
        for (i in steps downTo 1) { // outermost first and faintest
            val out = i * step
            paint.strokeWidth = step + 1f
            paint.alpha = (70 * (1f - i.toFloat() / (steps + 1)) * (1f - i.toFloat() / (steps + 1))).toInt()
            val r = RectF(b.left - out, b.top - out, b.right + out, b.bottom + out)
            c.drawRoundRect(r, radius + out, radius + out, paint)
        }
        paint.strokeWidth = stroke
        paint.alpha = 255
        val half = stroke / 2
        c.drawRoundRect(RectF(b.left + half, b.top + half, b.right - half, b.bottom - half), radius, radius, paint)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
