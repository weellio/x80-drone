package io.github.weellio.x80

import android.graphics.Bitmap
import android.os.SystemClock
import java.util.Locale
import kotlin.math.abs

/**
 * Measures how far the picture slides from one video frame to the next, and writes it to the
 * diagnostics log. It only measures. It never steers the drone.
 *
 * Log lines:
 *   flow    one per picture: size of the picture, ms since the last one, shift x and y, quality, texture
 *   flowsum one per second: number of pictures, mean shift per second in x and y, mean quality
 *
 * Shifts are in pixels of a small 80 x 45 copy of the picture. Positive x means the scene moved
 * to the right in the picture, positive y means it moved down.
 * Quality runs from 0 (no clear match) to 1 (one clear match). Texture is low for a plain or dark scene.
 */
class DriftMeter {
    private var prev: IntArray? = null
    private var prevTime = 0L
    private var prevSize = 0
    private val pixels = IntArray(W * H)

    private var sumX = 0f
    private var sumY = 0f
    private var sumQ = 0f
    private var count = 0
    private var sumStart = 0L

    /** Call for every decoded picture, from one thread. */
    fun onFrame(bitmap: Bitmap) {
        val now = SystemClock.elapsedRealtime()
        // The bottom camera sends an upright picture (240 x 320). Keep its shape.
        val upright = bitmap.height > bitmap.width
        val w = if (upright) H else W
        val h = if (upright) W else H
        val small = Bitmap.createScaledBitmap(bitmap, w, h, true)
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        if (small !== bitmap) small.recycle()
        val gray = IntArray(W * H)
        for (i in gray.indices) {
            val p = pixels[i]
            gray[i] = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
        }

        val size = bitmap.width * 10000 + bitmap.height
        val before = prev
        val dt = now - prevTime
        // A change of picture size means the other camera was switched in. Start again then.
        if (before != null && size == prevSize && dt in 1..1000) {
            val r = shift(before, gray, w, h, R)
            val tex = texture(gray, w, h)
            FlightLog.line("flow", String.format(Locale.US, "%dx%d dt=%d x=%.2f y=%.2f q=%.2f tex=%.1f",
                bitmap.width, bitmap.height, dt, r[0], r[1], r[2], tex))
            if (sumStart == 0L) sumStart = now - dt
            sumX += r[0]
            sumY += r[1]
            sumQ += r[2]
            count++
            if (now - sumStart >= 1000) {
                val seconds = (now - sumStart) / 1000f
                FlightLog.line("flowsum", String.format(Locale.US, "n=%d xPerSec=%.2f yPerSec=%.2f q=%.2f",
                    count, sumX / seconds, sumY / seconds, sumQ / count))
                sumX = 0f
                sumY = 0f
                sumQ = 0f
                count = 0
                sumStart = now
            }
        } else {
            sumStart = 0L
            count = 0
            sumX = 0f
            sumY = 0f
            sumQ = 0f
        }
        prev = gray
        prevTime = now
        prevSize = size
    }

    companion object {
        const val W = 80
        const val H = 45
        const val R = 8

        /**
         * Finds the shift (dx, dy) for which cur(x, y) best matches prev(x - dx, y - dy).
         * Returns dx, dy and a quality from 0 to 1. The search covers -r..r in both directions.
         */
        fun shift(prev: IntArray, cur: IntArray, w: Int, h: Int, r: Int): FloatArray {
            val n = 2 * r + 1
            val sad = LongArray(n * n)
            var best = Long.MAX_VALUE
            var bx = 0
            var by = 0
            var total = 0L
            for (dy in -r..r) {
                for (dx in -r..r) {
                    var s = 0L
                    for (y in r until h - r) {
                        val c = y * w
                        val p = (y - dy) * w - dx
                        for (x in r until w - r) s += abs(cur[c + x] - prev[p + x])
                    }
                    sad[(dy + r) * n + (dx + r)] = s
                    total += s
                    // Prefer the smaller shift when two match equally well.
                    if (s < best || (s == best && abs(dx) + abs(dy) < abs(bx) + abs(by))) {
                        best = s
                        bx = dx
                        by = dy
                    }
                }
            }
            val mean = total.toFloat() / (n * n)
            val quality = if (mean <= 0f) 0f else (1f - best / mean).coerceIn(0f, 1f)

            // Refine to a fraction of a pixel with a parabola through the neighbours.
            fun at(dx: Int, dy: Int) = sad[(dy + r) * n + (dx + r)].toFloat()
            fun refine(left: Float, mid: Float, right: Float): Float {
                val d = left - 2 * mid + right
                return if (d <= 0f) 0f else (0.5f * (left - right) / d).coerceIn(-0.5f, 0.5f)
            }
            var fx = bx.toFloat()
            var fy = by.toFloat()
            if (abs(bx) < r) fx += refine(at(bx - 1, by), at(bx, by), at(bx + 1, by))
            if (abs(by) < r) fy += refine(at(bx, by - 1), at(bx, by), at(bx, by + 1))
            return floatArrayOf(fx, fy, quality)
        }

        /** Mean brightness step between neighbouring pixels. Low for a plain or dark picture. */
        fun texture(g: IntArray, w: Int, h: Int): Float {
            var s = 0L
            for (y in 0 until h - 1) {
                for (x in 0 until w - 1) {
                    val i = y * w + x
                    s += abs(g[i] - g[i + 1]) + abs(g[i] - g[i + w])
                }
            }
            return s.toFloat() / ((w - 1) * (h - 1) * 2)
        }
    }
}
