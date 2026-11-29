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
    if (corners.any { distance(it, ref) > tolerance }) {
        if (clearCard(px, w, h)) bmp.setPixels(px, 0, w, 0, 0, w, h)
        return
    }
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

/**
 * A card behind the logo that isn't one plain colour: a gradient, often with rounded (see-through) corners, like
 * Channelbox's pink one. Flood fill again, but each step only has to be close to the pixel it came from, so a slow
 * fade is followed while the sharp edge of a logo or its text stops it. It starts from the border and from the card's
 * own edge next to the see-through corners. Pictures are left alone: a card covers nearly the whole banner, and the
 * fill has to clear most of it, which a photo's detail stops. True when [px] was changed.
 */
internal fun clearCard(px: IntArray, w: Int, h: Int, step: Int = 10): Boolean {
    fun a(c: Int) = c ushr 24
    fun d(p: Int, q: Int) = maxOf(kotlin.math.abs((p shr 16 and 0xFF) - (q shr 16 and 0xFF)),
        kotlin.math.abs((p shr 8 and 0xFF) - (q shr 8 and 0xFF)), kotlin.math.abs((p and 0xFF) - (q and 0xFF)))
    val n = w * h
    val opaque = px.count { a(it) >= 16 }
    if (opaque < n * 8 / 10) return false
    val orig = px.copyOf()
    val clear = BooleanArray(n)
    val queue = IntArray(n)
    var tail = 0
    fun seed(i: Int) { if (!clear[i] && a(orig[i]) >= 16) { clear[i] = true; queue[tail++] = i } }
    for (x in 0 until w) { seed(x); seed((h - 1) * w + x) }
    for (y in 0 until h) { seed(y * w); seed(y * w + w - 1) }
    for (i in 0 until n) if (a(orig[i]) < 16) {
        val x = i % w
        if (x > 0) seed(i - 1); if (x < w - 1) seed(i + 1); if (i >= w) seed(i - w); if (i + w < n) seed(i + w)
    }
    var head = 0
    while (head < tail) {
        val i = queue[head++]
        val x = i % w
        for (j in intArrayOf(if (x > 0) i - 1 else -1, if (x < w - 1) i + 1 else -1, i - w, i + w)) {
            if (j < 0 || j >= n || clear[j] || a(orig[j]) < 16) continue
            if (d(orig[j], orig[i]) <= step) { clear[j] = true; queue[tail++] = j }
        }
    }
    if (tail < opaque * 6 / 10 || tail > opaque * 97 / 100) return false
    for (i in 0 until n) if (clear[i]) px[i] = 0
    // The logo's edge: partly see-through by how close it is to the card next to it, for a soft outline.
    for (i in 0 until n) if (!clear[i] && a(orig[i]) >= 16) {
        val x = i % w
        var near = Int.MAX_VALUE
        for (j in intArrayOf(if (x > 0) i - 1 else -1, if (x < w - 1) i + 1 else -1, i - w, i + w))
            if (j in 0 until n && clear[j]) near = minOf(near, d(orig[i], orig[j]))
        if (near != Int.MAX_VALUE && near < step * 4) {
            val keep = ((near - step).coerceAtLeast(0)).toFloat() / (step * 3)
            px[i] = (orig[i] and 0xFFFFFF) or ((a(orig[i]) * keep).toInt() shl 24)
        }
    }
    return true
}
