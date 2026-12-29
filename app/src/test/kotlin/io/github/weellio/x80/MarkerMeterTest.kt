package io.github.weellio.x80

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class MarkerMeterTest {
    private val w = 240
    private val h = 320

    /** Marker colour at a point given in marker units, centre at 0, side 1. Null outside the sheet. */
    private fun marker(u: Float, v: Float): Int? {
        val a = maxOf(abs(u), abs(v))
        if (a > 0.6f) return null                                   // beyond the white paper edge
        if (a > 0.5f) return 235                                    // paper margin
        if (a > 0.35f) return 25                                    // black frame
        if (u in -0.22f..-0.02f && v in -0.22f..-0.02f) return 25   // inner square, up and left
        return 235
    }

    /** A grey floor with some pattern, and the marker at (cx, cy), [side] pixels wide, turned by [deg]. */
    private fun picture(cx: Float, cy: Float, side: Float, deg: Float, withMarker: Boolean = true): IntArray {
        val c = cos(Math.toRadians(deg.toDouble())).toFloat()
        val s = sin(Math.toRadians(deg.toDouble())).toFloat()
        return IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            val floor = (120 + 40 * sin(x * 0.21f + y * 0.13f) + 30 * sin(y * 0.4f - x * 0.05f)).toInt()
            if (!withMarker) return@IntArray floor
            // 3 x 3 samples per pixel, for soft edges as a camera gives.
            var sum = 0
            for (sy in 0..2) for (sx in 0..2) {
                val px = x + (sx - 1) / 3f - cx
                val py = y + (sy - 1) / 3f - cy
                val u = (px * c + py * s) / side
                val v = (-px * s + py * c) / side
                sum += marker(u, v) ?: floor
            }
            sum / 9
        }
    }

    private fun check(cx: Float, cy: Float, side: Float, deg: Float) {
        val m = MarkerMeter.find(picture(cx, cy, side, deg), w, h)
        assertNotNull("marker at $cx,$cy side $side turned $deg", m)
        assertEquals(cx, m!!.cx, 1.0f)
        assertEquals(cy, m.cy, 1.0f)
        assertEquals(side, m.side, side * 0.08f)
        var d = m.angle - deg
        while (d > 180) d -= 360
        while (d < -180) d += 360
        assertEquals(0f, d, 8f)
    }

    @Test
    fun straightInTheMiddle() = check(120f, 160f, 80f, 0f)

    @Test
    fun offCentreAndTurned() {
        check(70.4f, 211.7f, 60f, 30f)
        check(160f, 90f, 90f, -120f)
        check(100f, 200f, 70f, 45f)
        check(130f, 150f, 110f, 170f)
    }

    @Test
    fun smallFromHighUp() = check(150.3f, 120.6f, 28f, 15f)

    @Test
    fun noMarker() {
        assertNull(MarkerMeter.find(picture(0f, 0f, 1f, 0f, withMarker = false), w, h))
        assertNull(MarkerMeter.find(IntArray(w * h) { 128 }, w, h))
    }

    @Test
    fun markerCutOffByTheEdgeIsIgnored() {
        assertNull(MarkerMeter.find(picture(20f, 160f, 80f, 0f), w, h))
    }
}
