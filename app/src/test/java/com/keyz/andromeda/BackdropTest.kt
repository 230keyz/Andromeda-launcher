package com.keyz.andromeda

import org.junit.Assert.*
import org.junit.Test

class BackdropTest {
    private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    /** A 160x90 pink-to-purple card with see-through corners and a white bar (the logo) in the middle. */
    private fun card(): IntArray = IntArray(160 * 90) { i ->
        val x = i % 160
        val y = i / 160
        when {
            (x < 4 || x > 155) && (y < 4 || y > 85) -> 0
            x in 50 until 110 && y in 35 until 55 -> -1
            else -> rgb(240 - x / 2, 60, 120 + x / 2)
        }
    }

    @Test fun clearsAGradientCardAndKeepsTheLogo() {
        val px = card()
        assertTrue(clearCard(px, 160, 90))
        assertEquals(0, px[10 * 160 + 10])
        assertEquals(0, px[80 * 160 + 150])
        assertEquals(-1, px[45 * 160 + 80])
    }

    @Test fun leavesPicturesAlone() {
        val rnd = java.util.Random(1)
        val px = IntArray(160 * 90) { rgb(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256)) }
        val before = px.copyOf()
        assertFalse(clearCard(px, 160, 90))
        assertArrayEquals(before, px)
    }

    @Test fun leavesLogosOnNothingAlone() {
        val px = IntArray(160 * 90) { i -> if (i % 160 in 50 until 110) -1 else 0 }
        assertFalse(clearCard(px, 160, 90))
    }
}
