package com.keyz.andromeda

import org.junit.Assert.*
import org.junit.Test

class PackLookTest {
    /** A [size] square icon: a rounded [back] shape (corner radius [r] px) with a [mark] coloured square in the middle. */
    private fun icon(back: Int, mark: Int, size: Int = 64, r: Int = 16): Pixels {
        val px = IntArray(size * size) { i ->
            val x = i % size
            val y = i / size
            val cx = if (x < r) r - x else if (x >= size - r) x - (size - r - 1) else 0
            val cy = if (y < r) r - y else if (y >= size - r) y - (size - r - 1) else 0
            when {
                cx * cx + cy * cy > r * r -> 0
                x in size / 3 until size * 2 / 3 && y in size / 3 until size * 2 / 3 -> mark
                else -> back
            }
        }
        return Pixels(size, size, px)
    }

    @Test fun readsASharedBackingAndWhiteMarks() {
        val navy = 0xFF1A2440.toInt()
        val look = PackLook.read(List(6) { icon(navy, -1) })!!
        assertTrue(look.backed)
        assertFalse(look.wide)
        assertEquals(navy, look.fill)
        assertNull(look.gradient)
        assertTrue(look.mono)
        assertEquals(-1, look.glyph)
        assertEquals(.25f, look.radius, .08f)
        assertEquals(.35f, look.scale, .05f)
    }

    @Test fun brandColouredPacksKeepEachAppsOwnColour() {
        val colours = listOf(0xFFE50914, 0xFF1DB954, 0xFF0F79AF, 0xFFFFC107, 0xFF8E24AA, 0xFF00BCD4).map { it.toInt() }
        val look = PackLook.read(colours.map { icon(it, -1) })!!
        assertTrue(look.backed)
        assertNull(look.fill)
        assertTrue(look.mono)
    }

    @Test fun marksWithNoBackingAreReadAsBare() {
        val look = PackLook.read(List(5) { icon(0, -1, r = 40).let { s -> Pixels(s.w, s.h, IntArray(s.px.size) { i -> if (s.px[i] == -1) -1 else 0 }) } })!!
        assertFalse(look.backed)
        assertTrue(look.mono)
    }

    @Test fun tooFewIconsGiveNoStyle() {
        assertNull(PackLook.read(List(2) { icon(-16777216, -1) }))
    }
}
