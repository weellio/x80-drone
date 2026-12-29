package io.github.weellio.x80

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class DriftMeterTest {
    private val w = DriftMeter.W
    private val h = DriftMeter.H

    /** A smooth but irregular scene, sampled at any position. */
    private fun scene(x: Float, y: Float): Int =
        (128 + 60 * sin(x * 0.37f + y * 0.11f) + 50 * sin(y * 0.53f - x * 0.07f) + 15 * sin(x * 1.3f + y * 0.9f)).toInt()

    /** The scene moved by (dx, dy): what was at (x - dx, y - dy) is now at (x, y). */
    private fun frame(dx: Float, dy: Float) = IntArray(w * h) { i -> scene(i % w - dx, i / w - dy) }

    @Test
    fun noMovement() {
        val r = DriftMeter.shift(frame(0f, 0f), frame(0f, 0f), w, h, DriftMeter.R)
        assertEquals(0f, r[0], 0.01f)
        assertEquals(0f, r[1], 0.01f)
        assertTrue(r[2] > 0.9f)
    }

    @Test
    fun wholePixelShift() {
        val r = DriftMeter.shift(frame(0f, 0f), frame(3f, -2f), w, h, DriftMeter.R)
        assertEquals(3f, r[0], 0.1f)
        assertEquals(-2f, r[1], 0.1f)
    }

    @Test
    fun partPixelShift() {
        val r = DriftMeter.shift(frame(0f, 0f), frame(-1.5f, 0.4f), w, h, DriftMeter.R)
        assertEquals(-1.5f, r[0], 0.3f)
        assertEquals(0.4f, r[1], 0.3f)
    }

    @Test
    fun plainSceneHasNoQualityAndNoTexture() {
        val flat = IntArray(w * h) { 100 }
        val r = DriftMeter.shift(flat, flat, w, h, DriftMeter.R)
        assertEquals(0f, r[0], 0.01f)
        assertEquals(0f, r[1], 0.01f)
        assertEquals(0f, r[2], 0.01f)
        assertEquals(0f, DriftMeter.texture(flat, w, h), 0.01f)
        assertTrue(DriftMeter.texture(frame(0f, 0f), w, h) > 3f)
    }
}
