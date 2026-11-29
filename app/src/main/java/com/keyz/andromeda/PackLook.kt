package com.keyz.andromeda

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Plain pixels (ARGB ints, row by row), so the style reading below needs no Android graphics and can be tested. */
internal class Pixels(val w: Int, val h: Int, val px: IntArray) {
    fun at(fx: Float, fy: Float): Int = px[(fy * (h - 1)).toInt().coerceIn(0, h - 1) * w + (fx * (w - 1)).toInt().coerceIn(0, w - 1)]
}

/**
 * The house style an icon pack draws in, read from a handful of its icons: is the art banner-shaped, does each logo
 * sit on a filled shape (and how round its corners are), is that shape the same colour (or gradient) on every icon,
 * and are the logos one plain colour (white, usually). Used to draw a matching icon for an app the pack doesn't
 * cover, from that app's own logo, so it looks as if it came with the pack.
 */
internal data class PackLook(
    val wide: Boolean,
    val backed: Boolean,
    val radius: Float, // corner radius as a share of the short side: 0 square, .5 round
    val fill: Int?, // the backing every icon shares; null when each has its own colour
    val gradient: Int?, // the bottom colour, when that shared backing fades top to bottom
    val mono: Boolean,
    val glyph: Int,
    val scale: Float, // how much of the short side the logo takes up
) {
    companion object {
        fun read(samples: List<Pixels>): PackLook? {
            val usable = samples.filter { it.w >= 16 && it.h >= 16 }
            if (usable.size < 3) return null
            val wide = usable.count { it.w * 10 >= it.h * 14 } * 2 > usable.size
            val backedOnes = usable.filter { s -> listOf(.5f to .04f, .5f to .96f, .04f to .5f, .96f to .5f).all { (x, y) -> alpha(s.at(x, y)) > 200 } }
            val backed = backedOnes.size * 2 > usable.size
            val radius = if (!backed) 0f else median(backedOnes.map { s ->
                val side = min(s.w, s.h)
                var i = 0
                while (i < side / 2 && alpha(s.px[i * s.w + i]) <= 128) i++
                (i / (1 - .7071f) / side).coerceIn(0f, .5f)
            })
            var fill: Int? = null
            var gradient: Int? = null
            if (backed) {
                val tops = backedOnes.map { it.at(.5f, .06f) }
                val top = medianColour(tops)
                if (tops.count { distance(it, top) < 48 } * 4 >= tops.size * 3) {
                    fill = top
                    val bottom = medianColour(backedOnes.map { it.at(.5f, .94f) })
                    if (distance(top, bottom) > 32) gradient = bottom
                }
            }
            val glyphs = usable.map { s -> glyphPixels(s, backed) }
            val mono = glyphs.count { g -> g.isNotEmpty() && g.count { saturation(it) < 40 } * 100 >= g.size * 85 } * 2 > usable.size
            val glyph = if (mono) medianColour(glyphs.flatMap { g -> g.filterIndexed { i, _ -> i % 7 == 0 } }.ifEmpty { listOf(-1) }) or (0xFF shl 24)
                else -1
            val scale = median(usable.zip(glyphs).mapNotNull { (s, _) -> extent(s, backed) }).takeIf { it > 0 } ?: .6f
            return PackLook(wide, backed, radius, fill, gradient, mono, glyph, scale.coerceIn(.35f, .8f))
        }

        private fun glyphPixels(s: Pixels, backed: Boolean): List<Int> {
            val back = s.at(.5f, .06f)
            val out = ArrayList<Int>()
            for (y in s.h / 10 until s.h * 9 / 10 step 2) for (x in s.w / 10 until s.w * 9 / 10 step 2) {
                val p = s.px[y * s.w + x]
                if (alpha(p) > 128 && (!backed || distance(p, back) > 60)) out += p
            }
            return out
        }

        /** The logo's size as a share of the short side; null when nothing stands out. */
        private fun extent(s: Pixels, backed: Boolean): Float? {
            val back = s.at(.5f, .06f)
            var x0 = s.w; var y0 = s.h; var x1 = -1; var y1 = -1
            for (y in s.h / 12 until s.h - s.h / 12) for (x in s.w / 12 until s.w - s.w / 12) {
                val p = s.px[y * s.w + x]
                if (alpha(p) > 128 && (!backed || distance(p, back) > 60)) {
                    x0 = min(x0, x); x1 = max(x1, x); y0 = min(y0, y); y1 = max(y1, y)
                }
            }
            if (x1 < 0) return null
            val side = min(s.w, s.h).toFloat()
            return if (s.w * 10 >= s.h * 14) (y1 - y0 + 1) / side else max(x1 - x0 + 1, y1 - y0 + 1) / side
        }

        internal fun alpha(c: Int) = c ushr 24
        private fun r(c: Int) = c shr 16 and 0xFF
        private fun g(c: Int) = c shr 8 and 0xFF
        private fun b(c: Int) = c and 0xFF
        internal fun distance(a: Int, b: Int) = abs(r(a) - r(b)) + abs(g(a) - g(b)) + abs(b(a) - b(b))
        private fun saturation(c: Int) = max(r(c), max(g(c), b(c))) - min(r(c), min(g(c), b(c)))
        private fun median(v: List<Float>) = if (v.isEmpty()) 0f else v.sorted()[v.size / 2]
        internal fun medianColour(c: List<Int>): Int {
            fun m(f: (Int) -> Int) = c.map(f).sorted()[c.size / 2]
            return (0xFF shl 24) or (m(::r) shl 16) or (m(::g) shl 8) or m(::b)
        }

        /** The colour a logo is mostly, skipping see-through, near-white and near-black pixels. */
        internal fun brand(px: IntArray): Int {
            val picked = px.filterIndexed { i, p -> i % 3 == 0 && alpha(p) > 160 && saturation(p) > 50 }
            return if (picked.size < 20) 0xFF3C4043.toInt() else medianColour(picked)
        }
    }

    /** Draws [app]'s logo in this style. Null when the logo can't be cut out (a full picture, not a mark). */
    fun make(app: Drawable, banner: Drawable?): Bitmap? {
        val w = if (wide) 320 else 160
        val h = if (wide) 180 else 160
        val mark = cutOut(banner, wide) ?: cutOut(app, false) ?: return null
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val side = min(w, h).toFloat()
        if (backed) {
            val px = IntArray(mark.width * mark.height).also { mark.getPixels(it, 0, mark.width, 0, 0, mark.width, mark.height) }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                val top = fill ?: brand(px)
                if (gradient != null && fill != null) shader = LinearGradient(0f, 0f, 0f, h.toFloat(), top, gradient, Shader.TileMode.CLAMP)
                else color = top
            }
            canvas.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), radius * side, radius * side, paint)
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            if (mono || (backed && fill == null)) colorFilter = PorterDuffColorFilter(if (mono) glyph else -1, PorterDuff.Mode.SRC_IN)
        }
        val boxW = if (wide) w * .7f else side * scale
        val boxH = side * scale
        val k = min(boxW / mark.width, boxH / mark.height)
        val dw = mark.width * k
        val dh = mark.height * k
        canvas.drawBitmap(mark, Rect(0, 0, mark.width, mark.height), RectF((w - dw) / 2, (h - dh) / 2, (w + dw) / 2, (h + dh) / 2), paint)
        mark.recycle()
        return out
    }

    /** The logo alone: drawn, its plain backing cleared, trimmed to what is left. */
    private fun cutOut(d: Drawable?, wide: Boolean): Bitmap? {
        d ?: return null
        val art = if (d is AdaptiveIconDrawable) d.foreground ?: return null else d
        val w = if (wide) 320 else 192
        val h = if (wide) 180 else 192
        if (wide && d.intrinsicWidth * 10 < d.intrinsicHeight * 14) return null
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        art.setBounds(0, 0, w, h)
        art.draw(Canvas(bmp))
        clearBackdrop(bmp)
        val px = IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h) }
        var x0 = w; var y0 = h; var x1 = -1; var y1 = -1; var solid = 0
        for (y in 0 until h) for (x in 0 until w) if (alpha(px[y * w + x]) > 40) {
            solid++
            x0 = min(x0, x); x1 = max(x1, x); y0 = min(y0, y); y1 = max(y1, y)
        }
        if (x1 < 0 || solid > w * h * 7 / 10) { bmp.recycle(); return null }
        val trimmed = Bitmap.createBitmap(bmp, x0, y0, x1 - x0 + 1, y1 - y0 + 1)
        if (trimmed !== bmp) bmp.recycle()
        return trimmed
    }
}
