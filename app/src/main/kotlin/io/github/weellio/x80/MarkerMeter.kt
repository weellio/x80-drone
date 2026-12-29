package io.github.weellio.x80

import android.graphics.Bitmap
import android.os.SystemClock
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Finds the printed ground marker in the video and logs where it is. It only measures:
 * nothing here steers the drone.
 *
 * The marker (marker/x80_marker.pdf) is a black square frame with a small black square inside
 * it, a little up and to the left of the middle, which gives the direction.
 *
 * Log lines:
 *   mark WxH dt= x= y= side= ang=    marker centre, in marker widths from the picture centre
 *                                    (x right, y down); side as a share of the picture width;
 *                                    ang in degrees
 *   mark WxH dt= none                no marker in this picture
 *   marksum n= seen= x= y= side=     once a second: averages over the pictures with a marker
 */
class MarkerMeter {
    /** A found marker, in pixels of the searched picture. Angle in degrees, 0 = inner square up and left. */
    class Mark(val cx: Float, val cy: Float, val side: Float, val angle: Float)

    @Volatile private var seenAt = 0L
    private var prevTime = 0L
    private var pixels = IntArray(0)
    private var gray = IntArray(0)

    private var n = 0
    private var seen = 0
    private var sumX = 0f
    private var sumY = 0f
    private var sumSide = 0f
    private var sumStart = 0L

    /** True when a marker was found within the last half second. Safe from any thread. */
    fun seenRecently(): Boolean = SystemClock.elapsedRealtime() - seenAt < 500

    /** Call for every decoded picture, from one thread. */
    fun onFrame(bitmap: Bitmap) {
        val now = SystemClock.elapsedRealtime()
        // The bottom camera's 240 x 320 is searched as it is. Bigger pictures are shrunk.
        val scale = max(1, max(bitmap.width, bitmap.height) / MAX_SIDE)
        val w = bitmap.width / scale
        val h = bitmap.height / scale
        val small = if (scale == 1) bitmap else Bitmap.createScaledBitmap(bitmap, w, h, true)
        if (pixels.size != w * h) {
            pixels = IntArray(w * h)
            gray = IntArray(w * h)
        }
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        if (small !== bitmap) small.recycle()
        for (i in 0 until w * h) {
            val p = pixels[i]
            gray[i] = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
        }
        val m = find(gray, w, h)
        val dt = if (prevTime == 0L) 0 else now - prevTime
        prevTime = now
        if (sumStart == 0L) sumStart = now
        n++
        if (m == null) {
            FlightLog.line("mark", String.format(Locale.US, "%dx%d dt=%d none", bitmap.width, bitmap.height, dt))
        } else {
            seenAt = now
            val x = (m.cx - w / 2f) / m.side
            val y = (m.cy - h / 2f) / m.side
            val side = m.side / w
            FlightLog.line("mark", String.format(Locale.US, "%dx%d dt=%d x=%.3f y=%.3f side=%.3f ang=%.0f",
                bitmap.width, bitmap.height, dt, x, y, side, m.angle))
            seen++
            sumX += x
            sumY += y
            sumSide += side
        }
        if (now - sumStart >= 1000) {
            if (seen > 0) {
                FlightLog.line("marksum", String.format(Locale.US, "n=%d seen=%d x=%.3f y=%.3f side=%.3f",
                    n, seen, sumX / seen, sumY / seen, sumSide / seen))
            } else {
                FlightLog.line("marksum", "n=$n seen=0")
            }
            n = 0
            seen = 0
            sumX = 0f
            sumY = 0f
            sumSide = 0f
            sumStart = now
        }
    }

    companion object {
        const val MAX_SIDE = 320

        // Shape of the marker, as shares of its outer side.
        // The frame is 0.15 thick. The inner square is 0.2 wide, centred 0.12 left of and 0.12
        // above the middle, so 0.17 from it.
        const val RING_SHARE = 0.51f      // black area of the frame: 1 - 0.7 * 0.7

        /**
         * Finds the marker in a gray picture (0..255 per pixel). Returns null when there is none,
         * or when it touches the edge of the picture.
         */
        fun find(g: IntArray, w: Int, h: Int): Mark? {
            val size = w * h
            val t = threshold(g, size)
            if (t < 0) return null
            val label = IntArray(size)          // 0 = light or not visited, else blob number
            val stack = IntArray(size)
            // Per blob: area, sum x, sum y, min x, max x, min y, max y.
            var blobs = IntArray(7 * 64)
            var count = 0
            for (start in 0 until size) {
                if (g[start] >= t || label[start] != 0) continue
                count++
                if (count * 7 + 7 > blobs.size) blobs = blobs.copyOf(blobs.size * 2)
                var area = 0
                var sx = 0L
                var sy = 0L
                var x0 = w
                var x1 = -1
                var y0 = h
                var y1 = -1
                var top = 0
                stack[top++] = start
                label[start] = count
                while (top > 0) {
                    val p = stack[--top]
                    val x = p % w
                    val y = p / w
                    area++
                    sx += x
                    sy += y
                    if (x < x0) x0 = x
                    if (x > x1) x1 = x
                    if (y < y0) y0 = y
                    if (y > y1) y1 = y
                    if (x > 0 && label[p - 1] == 0 && g[p - 1] < t) { label[p - 1] = count; stack[top++] = p - 1 }
                    if (x < w - 1 && label[p + 1] == 0 && g[p + 1] < t) { label[p + 1] = count; stack[top++] = p + 1 }
                    if (y > 0 && label[p - w] == 0 && g[p - w] < t) { label[p - w] = count; stack[top++] = p - w }
                    if (y < h - 1 && label[p + w] == 0 && g[p + w] < t) { label[p + w] = count; stack[top++] = p + w }
                }
                val b = count * 7
                blobs[b] = area
                // Centres are kept in tenths of a pixel.
                blobs[b + 1] = (sx * 10 / area).toInt()
                blobs[b + 2] = (sy * 10 / area).toInt()
                blobs[b + 3] = x0
                blobs[b + 4] = x1
                blobs[b + 5] = y0
                blobs[b + 6] = y1
            }

            var best: Mark? = null
            var bestArea = 0
            for (r in 1..count) {
                val b = r * 7
                val area = blobs[b]
                if (area < 120 || area <= bestArea) continue
                val x0 = blobs[b + 3]
                val x1 = blobs[b + 4]
                val y0 = blobs[b + 5]
                val y1 = blobs[b + 6]
                if (x0 <= 0 || y0 <= 0 || x1 >= w - 1 || y1 >= h - 1) continue
                val bw = x1 - x0 + 1
                val bh = y1 - y0 + 1
                if (bw * 10 < bh * 7 || bh * 10 < bw * 7) continue
                val fill = area.toFloat() / (bw * bh)
                if (fill < 0.2f || fill > 0.65f) continue
                val cx = blobs[b + 1] / 10f
                val cy = blobs[b + 2] / 10f
                val side = sqrt(area / RING_SHARE)
                // The inner square: a small dark blob inside the frame, at the right distance.
                var found = false
                var angle = 0f
                for (d in 1..count) {
                    if (d == r) continue
                    val e = d * 7
                    val a = blobs[e]
                    if (a * 40 < area || a * 5 > area) continue
                    val dx = blobs[e + 1] / 10f - cx
                    val dy = blobs[e + 2] / 10f - cy
                    val dist = sqrt(dx * dx + dy * dy) / side
                    if (dist < 0.09f || dist > 0.26f) continue
                    found = true
                    // 0 degrees when the inner square is up and to the left.
                    var deg = Math.toDegrees(atan2(dy, dx).toDouble()).toFloat() + 135f
                    while (deg > 180f) deg -= 360f
                    while (deg <= -180f) deg += 360f
                    angle = deg
                    break
                }
                if (!found) continue
                best = Mark(cx, cy, side, angle)
                bestArea = area
            }
            return best
        }

        /** Otsu's threshold between dark and light, or -1 for a picture with too little contrast. */
        fun threshold(g: IntArray, size: Int): Int {
            val hist = IntArray(256)
            var lo = 255
            var hi = 0
            for (i in 0 until size) {
                val v = min(255, max(0, g[i]))
                hist[v]++
                if (v < lo) lo = v
                if (v > hi) hi = v
            }
            if (hi - lo < 40) return -1
            var sumAll = 0.0
            for (v in 0..255) sumAll += v.toDouble() * hist[v]
            var sumB = 0.0
            var nB = 0
            var bestVar = -1.0
            var bestT = -1
            for (v in 0..255) {
                nB += hist[v]
                if (nB == 0) continue
                val nF = size - nB
                if (nF == 0) break
                sumB += v.toDouble() * hist[v]
                val mB = sumB / nB
                val mF = (sumAll - sumB) / nF
                val between = nB.toDouble() * nF * (mB - mF) * (mB - mF)
                if (between > bestVar) {
                    bestVar = between
                    bestT = v + 1
                }
            }
            return bestT
        }
    }
}
