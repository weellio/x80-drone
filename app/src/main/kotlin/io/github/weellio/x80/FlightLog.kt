package io.github.weellio.x80

import android.content.Context
import android.os.Build
import android.os.SystemClock
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Diagnostics log. One text file per app session, in the app's own folder on the phone:
 * Android/data/io.github.weellio.x80/files/logs
 *
 * Every line starts with the milliseconds since the log was opened.
 */
object FlightLog {
    private const val KEEP = 20
    private var writer: BufferedWriter? = null
    private var t0 = 0L
    private var lastFlush = 0L

    var file: File? = null
        private set

    @Synchronized
    fun open(context: Context) {
        if (writer != null) return
        try {
            val dir = context.getExternalFilesDir("logs") ?: File(context.filesDir, "logs")
            dir.mkdirs()
            dir.listFiles()?.sortedBy { it.name }?.dropLast(KEEP - 1)?.forEach { it.delete() }
            val f = File(dir, "x80_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".log")
            writer = BufferedWriter(FileWriter(f))
            file = f
            t0 = SystemClock.elapsedRealtime()
            val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
            line("log", "X80 Pilot $version, ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, " +
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
        } catch (_: Exception) {
            writer = null
        }
    }

    @Synchronized
    fun line(tag: String, text: String) {
        val w = writer ?: return
        try {
            val now = SystemClock.elapsedRealtime()
            w.write((now - t0).toString())
            w.write(" ")
            w.write(tag)
            w.write(" ")
            w.write(text)
            w.newLine()
            if (now - lastFlush > 1000) {
                w.flush()
                lastFlush = now
            }
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun flush() {
        try {
            writer?.flush()
        } catch (_: Exception) {
        }
    }

    fun hex(data: ByteArray, n: Int = data.size): String {
        val sb = StringBuilder(n * 2)
        for (i in 0 until minOf(n, data.size)) sb.append(String.format("%02x", data[i]))
        return sb.toString()
    }
}
