package io.github.weellio.x80

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.view.Surface
import java.io.File

/**
 * Records the pictures from the drone into an MP4 file on the phone.
 * The drone sends single JPEG pictures, so the video is encoded here.
 */
class VideoRecorder(private val file: File, private val width: Int, private val height: Int) {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val surface: Surface
    private val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = Rect(0, 0, width, height)
    private val thread: Thread
    @Volatile private var samples = 0
    private var stopped = false
    private var frames = 0
    private var errors = 0

    val startedAt = System.currentTimeMillis()

    init {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 15)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        surface = codec.createInputSurface()
        codec.start()
        thread = Thread({ drain() }, "x80-recorder").also { it.start() }
    }

    /** Add one picture. Call from one thread only. */
    @Synchronized
    fun addFrame(bitmap: Bitmap) {
        if (stopped) return
        try {
            val canvas = surface.lockHardwareCanvas()
            try {
                canvas.drawBitmap(bitmap, null, dst, paint)
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
            frames++
        } catch (e: Exception) {
            if (errors++ == 0) FlightLog.line("rec", "addFrame failed: $e")
        }
    }

    private fun drain() {
        val info = MediaCodec.BufferInfo()
        var track = -1
        var firstPts = -1L
        try {
            while (true) {
                val i = codec.dequeueOutputBuffer(info, 10_000)
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                } else if (i >= 0) {
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (info.size > 0 && track >= 0 && !config) {
                        if (firstPts < 0) firstPts = info.presentationTimeUs
                        info.presentationTimeUs -= firstPts
                        muxer.writeSampleData(track, codec.getOutputBuffer(i)!!, info)
                        samples++
                    }
                    codec.releaseOutputBuffer(i, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } catch (e: Exception) {
            FlightLog.line("rec", "encoder output failed: $e")
        }
    }

    /** Finish the file. Returns true if it holds at least one picture. */
    fun stop(): Boolean {
        synchronized(this) {
            if (stopped) return samples > 0
            stopped = true
        }
        try {
            codec.signalEndOfInputStream()
        } catch (_: Exception) {
        }
        thread.join(3000)
        var ok = samples > 0
        FlightLog.line("rec", "frames drawn=$frames, draw errors=$errors, samples written=$samples, " +
            "encoder thread alive=${thread.isAlive}")
        try {
            muxer.stop()
        } catch (e: Exception) {
            FlightLog.line("rec", "muxer stop failed: $e")
            ok = false
        }
        try {
            muxer.release()
            codec.stop()
            codec.release()
            surface.release()
        } catch (_: Exception) {
        }
        if (!ok) file.delete()
        return ok
    }
}
