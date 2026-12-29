package io.github.weellio.x80

/**
 * Wire protocol of the X80 drone (XR872 board, drone at 192.168.28.1), as the
 * stock X80 DRONE app version 1.0.3 speaks it.
 *
 * Everything goes to the drone on UDP 7080.
 * Stick packets are sent from local port 7080. The drone reports its battery back to that port.
 * Video is requested from local port 7070, and the drone streams JPEG pictures back to it.
 */
object Protocol {
    const val DRONE_IP = "192.168.28.1"
    const val DRONE_PORT = 7080
    const val CONTROL_PORT = 7080
    const val VIDEO_PORT = 7070

    /** The stock app sends four copies every 140 ms. Two copies every 70 ms is the same load, with newer data. */
    const val PERIOD_MS = 70L
    const val COPIES = 2

    const val CENTRE = 0x80

    const val FLAG_TAKEOFF = 0x01
    const val FLAG_STOP = 0x02
    const val FLAG_CALIBRATE = 0x04
    const val FLAG_FLIP = 0x08
    const val FLAG_LIGHT = 0x10
    const val FLAG_LAND = 0x80

    const val MODE_BASE = 0x02
    const val MODE_HEADLESS = 0x01
    const val MODE_CAMERA_UP = 0x10
    const val MODE_CAMERA_DOWN = 0x20

    /** Switches between the front and the bottom camera. The stock app sends it three times. */
    val SWITCH_CAMERA: ByteArray = byteArrayOf(0xCC.toByte(), 0x5A, 0x03, 0x04, 0x02, 0x00, 0x05)

    /** How long the stock app holds a flag before it clears it. */
    const val FLAG_PULSE_MS = 1000L

    val VIDEO_START: ByteArray = command(0x82, 0x36)   // cc 5a 01 82 02 36 b7
    val VIDEO_STOP: ByteArray = command(0x82, 0x37)    // cc 5a 01 82 02 37 b6

    /** `CC 5A seq cmd len data... xor`. The xor covers seq through the last data byte. */
    fun command(cmd: Int, vararg data: Int): ByteArray {
        val out = ByteArray(data.size + 6)
        out[0] = 0xCC.toByte()
        out[1] = 0x5A
        out[2] = 0x01
        out[3] = cmd.toByte()
        out[4] = (data.size + 1).toByte()
        for (i in data.indices) out[5 + i] = data[i].toByte()
        var x = 0
        for (i in 2 until out.size - 1) x = x xor out[i].toInt()
        out[out.size - 1] = x.toByte()
        return out
    }

    /**
     * 20-byte stick packet:
     * `66 14 roll pitch throttle yaw flags mode 00 00 80 80 80 80 00 00 00 00 xor 99`.
     * Every stick is 0..255 with 0x80 as centre. The xor covers bytes 2 to 17.
     * Mode is 0x02, plus 0x01 for headless, 0x10 for camera up and 0x20 for camera down.
     */
    fun controlFrame(roll: Int, pitch: Int, throttle: Int, yaw: Int, flags: Int, mode: Int = MODE_BASE): ByteArray {
        val f = ByteArray(20)
        f[0] = 0x66
        f[1] = 0x14
        f[2] = roll.coerceIn(0, 255).toByte()
        f[3] = pitch.coerceIn(0, 255).toByte()
        f[4] = throttle.coerceIn(0, 255).toByte()
        f[5] = yaw.coerceIn(0, 255).toByte()
        f[6] = flags.toByte()
        f[7] = mode.toByte()
        for (i in 10..13) f[i] = 0x80.toByte()
        var x = 0
        for (i in 2..17) x = x xor f[i].toInt()
        f[18] = x.toByte()
        f[19] = 0x99.toByte()
        return f
    }

    /** Stick position -1..1 to the byte the drone wants. */
    fun stick(value: Float, rate: Float): Int =
        (CENTRE + Math.round(value.coerceIn(-1f, 1f) * rate * 127f)).coerceIn(0, 255)

    /**
     * Battery report from the drone. Returns volts (for example 3.8), a percentage as a
     * negative number (-75 means 75%), or null when the packet is something else.
     */
    fun battery(p: ByteArray, n: Int): Float? {
        if (n >= 15 && p[n - 15] == 0x66.toByte() && p[n - 14] == 0x0F.toByte() && p[n - 1] == 0x99.toByte()) {
            var x = 0
            for (i in n - 13..n - 3) x = x xor p[i].toInt()
            if (x.toByte() == p[n - 2]) return -(p[n - 12].toInt() and 0xFF).toFloat()
        }
        if (n >= 10 && p[n - 10] == 0x66.toByte() && p[n - 9] != 0x0F.toByte()) {
            var x = 0
            for (i in n - 9..n - 2) x = x xor p[i].toInt()
            if (x.toByte() == p[n - 1]) return (p[n - 9].toInt() and 0xFF) / 10f
        }
        return null
    }
}

/**
 * Puts video packets back together into JPEG pictures.
 *
 * Packet: `[frameId, isLast, seq (starts at 1), status, JPEG bytes...]`.
 * A picture with a missing packet is thrown away.
 */
class VideoAssembler(private val maxFrame: Int = 400_000) {
    private var buf = ByteArray(128 * 1024)
    private var len = 0
    private var open = false
    private var frameId = -1
    private var lastSeq = 0

    var framesOk = 0L
        private set
    var framesDropped = 0L
        private set

    /** Byte 3 of the last packet. */
    var status = 0
        private set

    /** Feed one UDP packet. Returns a complete JPEG, or null. */
    fun push(p: ByteArray, n: Int): ByteArray? {
        if (n < 5) return null
        val id = p[0].toInt() and 0xFF
        val last = p[1].toInt() == 1
        val seq = p[2].toInt() and 0xFF
        status = p[3].toInt() and 0xFF

        if (seq == 1) {
            if (open) framesDropped++
            open = true
            frameId = id
            lastSeq = 0
            len = 0
        }
        if (!open) return null
        if (id != frameId || seq != ((lastSeq + 1) and 0xFF)) {
            open = false
            framesDropped++
            return null
        }
        lastSeq = seq

        val add = n - 4
        if (len + add > maxFrame) {
            open = false
            framesDropped++
            return null
        }
        if (len + add > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + add))
        System.arraycopy(p, 4, buf, len, add)
        len += add
        if (!last) return null

        open = false
        val ok = len >= 4 &&
            buf[0] == 0xFF.toByte() && buf[1] == 0xD8.toByte() &&
            buf[len - 2] == 0xFF.toByte() && buf[len - 1] == 0xD9.toByte()
        if (!ok) {
            framesDropped++
            return null
        }
        framesOk++
        return buf.copyOf(len)
    }
}
