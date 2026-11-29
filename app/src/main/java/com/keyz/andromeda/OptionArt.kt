package com.keyz.andromeda

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * A small picture of a settings choice, drawn in the panel's [ink]: the apps row at each Size ("size", 12, 10, 8, 6 or 4 tiles
 * across) or at each Position ("position", left, centre or right). The picked one ([on]) gets a stronger frame, stronger still while its row has [focused].
 */
internal class OptionArt(private val kind: String, private val index: Int, private val density: Float) : Drawable() {
    var ink = 0xFF000000.toInt()
    var on = false
    var focused = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun ink(a: Float) = (ink and 0xFFFFFF) or ((a * 255).toInt() shl 24)

    override fun draw(c: Canvas) {
        val b = RectF(bounds).apply { inset(density, density) }
        val r = b.height() * 0.16f
        paint.style = Paint.Style.FILL
        paint.color = ink(if (on) .12f else .06f)
        c.drawRoundRect(b, r, r, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = density * if (on) 1.5f else 1f
        paint.color = ink(if (on) (if (focused) .9f else .5f) else .2f)
        c.drawRoundRect(b, r, r, paint)
        paint.style = Paint.Style.FILL
        val tile = ink(if (on) .85f else .45f)
        when (kind) {
            "size" -> {
                val n = intArrayOf(12, 10, 8, 6, 4)[index]
                val m = b.width() * 0.1f
                val gap = b.width() * 0.025f
                val w = (b.width() - 2 * m - (n - 1) * gap) / n
                val h = b.height() * 0.4f // one height for all three, so only the tiles' width and count change
                val top = b.centerY() - h / 2
                paint.color = tile
                for (i in 0 until n) c.drawRoundRect(b.left + m + i * (w + gap), top, b.left + m + i * (w + gap) + w, top + h, h * .18f, h * .18f, paint)
            }
            "position" -> {
                val w = b.width() * 0.15f
                val gap = b.width() * 0.03f
                val group = 3 * w + 2 * gap
                val m = b.width() * 0.1f
                val left = when (index) { 0 -> b.left + m; 1 -> b.centerX() - group / 2; else -> b.right - m - group }
                val h = w * 0.75f
                val top = b.centerY() - h / 2
                paint.color = tile
                for (i in 0 until 3) c.drawRoundRect(left + i * (w + gap), top, left + i * (w + gap) + w, top + h, h * .18f, h * .18f, paint)
            }
            "height" -> { // the row near the top, in the middle, or at the bottom
                val n = 5
                val m = b.width() * 0.1f
                val gap = b.width() * 0.03f
                val w = (b.width() - 2 * m - (n - 1) * gap) / n
                val h = b.height() * 0.22f
                val v = b.height() * 0.14f
                val top = when (index) { 0 -> b.top + v; 1 -> b.centerY() - h / 2; else -> b.bottom - v - h }
                paint.color = tile
                for (i in 0 until n) c.drawRoundRect(b.left + m + i * (w + gap), top, b.left + m + i * (w + gap) + w, top + h, h * .18f, h * .18f, paint)
            }
            "back", "fade" -> { // four tiles: framed or bare ("back"), even or trailing off from the middle ("fade")
                val n = 4
                val gap = b.width() * 0.04f
                val w = b.width() * 0.13f
                val group = n * w + (n - 1) * gap
                val left = b.centerX() - group / 2
                val h = w * 0.75f
                val top = b.centerY() - h / 2
                for (i in 0 until n) {
                    val x = left + i * (w + gap)
                    val far = if (i == 1) 0 else if (i == 0 || i == 2) 1 else 2
                    val k = if (kind == "fade" && index == 1) floatArrayOf(1f, .55f, .3f)[far] else 1f
                    paint.color = (tile and 0xFFFFFF) or (((tile ushr 24) * k).toInt() shl 24)
                    if (kind == "back" && index == 1) { // bare: a small mark, and only the selected tile framed
                        val m = h * .3f
                        c.drawRoundRect(x + m, top + m, x + w - m, top + h - m, h * .1f, h * .1f, paint)
                        if (i == 1) {
                            paint.style = Paint.Style.STROKE
                            c.drawRoundRect(x, top, x + w, top + h, h * .18f, h * .18f, paint)
                            paint.style = Paint.Style.FILL
                        }
                    } else c.drawRoundRect(x, top, x + w, top + h, h * .18f, h * .18f, paint)
                }
            }
            "spacing" -> { // the same four tiles, tight, normal or roomy
                val n = 4
                val gap = b.width() * floatArrayOf(0.01f, 0.04f, 0.08f)[index]
                val w = b.width() * 0.13f
                val group = n * w + (n - 1) * gap
                val left = b.centerX() - group / 2
                val h = w * 0.75f
                val top = b.centerY() - h / 2
                paint.color = tile
                for (i in 0 until n) c.drawRoundRect(left + i * (w + gap), top, left + i * (w + gap) + w, top + h, h * .18f, h * .18f, paint)
            }
        }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
