package io.github.weellio.x80

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/** Shows the newest picture from the drone, scaled to fit. */
class VideoView(context: Context) : View(context) {
    private var bitmap: Bitmap? = null
    private val dst = RectF()

    /** Turn the picture upside down, for a camera that is mounted the other way. */
    var rotate180 = false
        set(value) {
            field = value
            invalidate()
        }
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    fun show(b: Bitmap) {
        bitmap = b
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val b = bitmap ?: return
        val scale = min(width.toFloat() / b.width, height.toFloat() / b.height)
        val w = b.width * scale
        val h = b.height * scale
        dst.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
        if (rotate180) canvas.rotate(180f, width / 2f, height / 2f)
        canvas.drawBitmap(b, null, dst, paint)
    }
}

/**
 * A round touch stick that springs back to the centre when released.
 * Reports x and y from -1 to 1. Right and up are positive.
 */
class JoystickView(context: Context, label: String) : View(context) {
    var onMove: ((x: Float, y: Float) -> Unit)? = null

    var label: String = label
        set(value) {
            field = value
            invalidate()
        }

    /** While false, touches are ignored and [display] moves the knob. */
    var touchEnabled = true

    /** Show a position without reporting it. Used for tilt steering. */
    fun display(x: Float, y: Float) {
        knobX = x.coerceIn(-1f, 1f)
        knobY = y.coerceIn(-1f, 1f)
        invalidate()
    }

    private var knobX = 0f
    private var knobY = 0f
    private var pointer = -1

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * resources.displayMetrics.density
        color = Color.argb(170, 255, 255, 255)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(60, 0, 0, 0) }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 79, 195, 247) }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 255, 255, 255)
        textAlign = Paint.Align.CENTER
        textSize = 11f * resources.displayMetrics.scaledDensity
    }

    private fun radius() = min(width, height) / 2f * 0.72f
    private fun knobRadius() = min(width, height) / 2f * 0.26f

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = radius()
        canvas.drawCircle(cx, cy, r, fill)
        canvas.drawCircle(cx, cy, r, ring)
        canvas.drawCircle(cx + knobX * r, cy - knobY * r, knobRadius(), knob)
        canvas.drawText(label, cx, cy + r + text.textSize * 1.2f, text)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!touchEnabled) return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointer = e.getPointerId(0)
                update(e.x, e.y)
            }
            MotionEvent.ACTION_MOVE -> {
                val i = e.findPointerIndex(pointer)
                if (i >= 0) update(e.getX(i), e.getY(i))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> release()
        }
        return true
    }

    private fun update(px: Float, py: Float) {
        val r = radius()
        var x = (px - width / 2f) / r
        var y = -(py - height / 2f) / r
        val d = hypot(x, y)
        if (d > 1f) {
            x /= d
            y /= d
        }
        set(x, y)
    }

    fun release() {
        pointer = -1
        set(0f, 0f)
    }

    private fun set(x: Float, y: Float) {
        knobX = x
        knobY = y
        invalidate()
        onMove?.invoke(deadZone(x), deadZone(y))
    }

    private fun deadZone(v: Float): Float {
        val dead = 0.08f
        if (abs(v) < dead) return 0f
        return (v - dead * Math.signum(v)) / (1f - dead)
    }
}
