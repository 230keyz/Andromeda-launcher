package com.keyz.andromeda

import android.graphics.Bitmap
import android.graphics.Color

/**
 * Makes a banner's plain backdrop see-through, in place: the colour its four corners share, and every pixel close to
 * it that touches the edge through more of the same (a flood fill from the border), so a logo of a similar colour
 * in the middle stays. Pixels a little further from that colour fade out partly, for a soft edge. A banner whose
 * corners differ (a photo) is left alone. For Tile background None, where a black box would sit on the wallpaper.
 */
internal fun clearBackdrop(bmp: Bitmap, tolerance: Int = 56) {
    val w = bmp.width
    val h = bmp.height
    if (w < 4 || h < 4 || !bmp.isMutable) return
    val px = IntArray(w * h)
    bmp.getPixels(px, 0, w, 0, 0, w, h)
    val corners = intArrayOf(px[0], px[w - 1], px[(h - 1) * w], px[h * w - 1])
    val ref = corners[0]
    if (corners.any { distance(it, ref) > tolerance }) return
    val done = BooleanArray(px.size)
    val queue = IntArray(px.size)
    var head = 0
    var tail = 0
    fun push(i: Int) {
        if (done[i]) return
        val d = distance(px[i], ref)
        if (d > tolerance * 2) return
        done[i] = true
        if (d <= tolerance) {
            px[i] = 0
            queue[tail++] = i
        } else { // the edge between backdrop and logo: partly see-through
            val keep = (d - tolerance).toFloat() / tolerance
            px[i] = (px[i] and 0xFFFFFF) or ((Color.alpha(px[i]) * keep).toInt() shl 24)
        }
    }
    for (x in 0 until w) { push(x); push((h - 1) * w + x) }
    for (y in 0 until h) { push(y * w); push(y * w + w - 1) }
    while (head < tail) {
        val i = queue[head++]
        val x = i % w
        val y = i / w
        if (x > 0) push(i - 1)
        if (x < w - 1) push(i + 1)
        if (y > 0) push(i - w)
        if (y < h - 1) push(i + w)
    }
    bmp.setPixels(px, 0, w, 0, 0, w, h)
}

/** How far apart two colours are: the largest channel difference, with a transparent pixel counting as far from any. */
private fun distance(a: Int, b: Int): Int {
    if (Color.alpha(a) < 16 || Color.alpha(b) < 16) return if (Color.alpha(a) < 16 && Color.alpha(b) < 16) 0 else 255
    return maxOf(kotlin.math.abs(Color.red(a) - Color.red(b)), kotlin.math.abs(Color.green(a) - Color.green(b)),
        kotlin.math.abs(Color.blue(a) - Color.blue(b)))
}
