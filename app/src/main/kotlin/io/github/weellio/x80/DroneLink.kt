package io.github.weellio.x80

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Talks to the drone: sends the stick packet every 70 ms and receives the video.
 *
 * The drone's WiFi has no internet, so Android would send our packets over
 * mobile data. Every socket is therefore bound to the WiFi network.
 */
class DroneLink(
    context: Context,
    private val listener: Listener,
    private val droneIp: String = Protocol.DRONE_IP,
) {

    interface Listener {
        /** Called on the main thread for every picture. */
        fun onFrame(bitmap: Bitmap)
        /** Called on the main thread about once a second. */
        fun onStatus(status: Status)
    }

    data class Status(
        val onDroneWifi: Boolean,
        val videoFps: Float,
        val framesDropped: Long,
        val sendErrors: Long,
        /** Volts, or a percentage as a negative number, or null when the drone has not reported it. */
        val battery: Float?,
    )

    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val main = Handler(Looper.getMainLooper())
    private val subnet = droneIp.substringBeforeLast('.') + "."

    // Sticks, 0..255 with 0x80 as centre. Written by the UI thread.
    @Volatile var roll = Protocol.CENTRE
    @Volatile var pitch = Protocol.CENTRE
    @Volatile var throttle = Protocol.CENTRE
    @Volatile var yaw = Protocol.CENTRE

    // Trim: a fixed offset added to a stick, to cancel a steady drift.
    @Volatile var rollTrim = 0
    @Volatile var pitchTrim = 0
    @Volatile var yawTrim = 0

    /** Headless mode: the sticks work relative to the pilot, not to the drone's nose. */
    @Volatile var headless = false
    @Volatile var cameraUp = false
    @Volatile var cameraDown = false

    @Volatile private var battery: Float? = null
    @Volatile private var batteryTime = 0L

    @Volatile private var pulseFlags = 0
    @Volatile private var pulseUntil = 0L

    /** Sees every decoded picture, on the decoding thread, before it is shown. */
    @Volatile var analyzer: ((Bitmap) -> Unit)? = null

    /** One-off commands, sent from the control socket. */
    private val commands = ConcurrentLinkedQueue<ByteArray>()

    /** The last complete JPEG, for the photo button. */
    @Volatile var lastJpeg: ByteArray? = null
        private set

    @Volatile private var session: Session? = null
    private var callback: ConnectivityManager.NetworkCallback? = null

    /** Send a flag (takeoff, land, stop, calibrate) for one second. It replaces any flag still active. */
    fun pulse(flags: Int, ms: Long = Protocol.FLAG_PULSE_MS) {
        pulseFlags = flags
        pulseUntil = SystemClock.elapsedRealtime() + ms
        FlightLog.line("pulse", String.format("flags=0x%02x ms=%d", flags, ms))
    }

    /** How many copies of the camera command go out per tap. */
    @Volatile var camCopies = 3

    fun switchCamera() {
        repeat(camCopies) { commands.add(Protocol.SWITCH_CAMERA) }
    }

    fun centreSticks() {
        roll = Protocol.CENTRE
        pitch = Protocol.CENTRE
        throttle = Protocol.CENTRE
        yaw = Protocol.CENTRE
    }

    private fun currentFlags(): Int =
        if (SystemClock.elapsedRealtime() < pulseUntil) pulseFlags else 0

    private fun currentMode(): Int {
        var m = Protocol.MODE_BASE
        if (headless) m = m or Protocol.MODE_HEADLESS
        if (cameraUp) m = m or Protocol.MODE_CAMERA_UP
        if (cameraDown) m = m or Protocol.MODE_CAMERA_DOWN
        return m
    }

    private fun currentFrame(): ByteArray =
        Protocol.controlFrame(roll + rollTrim, pitch + pitchTrim, throttle, yaw + yawTrim, currentFlags(), currentMode())

    fun start() {
        if (callback != null) return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // The addresses are not always known yet at this point.
                main.postDelayed({ if (callback === this) open(network) }, 300)
            }

            override fun onLost(network: Network) {
                FlightLog.line("net", "wifi lost")
                if (session?.network == network) close(land = false)
            }
        }
        callback = cb
        cm.requestNetwork(request, cb)
        main.post(statusTick)
    }

    /** Stops everything. With [land], the land flag is sent for half a second first. */
    fun stop(land: Boolean) {
        main.removeCallbacks(statusTick)
        callback?.let {
            try {
                cm.unregisterNetworkCallback(it)
            } catch (_: Exception) {
            }
        }
        callback = null
        close(land)
    }

    @Synchronized
    private fun open(network: Network) {
        session?.shutdown(false)
        val onDrone = cm.getLinkProperties(network)?.linkAddresses
            ?.any { it.address.hostAddress?.startsWith(subnet) == true } ?: false
        FlightLog.line("net", "wifi available, onDrone=$onDrone, addresses=" +
            cm.getLinkProperties(network)?.linkAddresses?.joinToString(",") { it.address.hostAddress ?: "?" })
        session = Session(network, onDrone).also { if (onDrone) it.begin() }
    }

    @Synchronized
    private fun close(land: Boolean) {
        session?.shutdown(land)
        session = null
    }

    private val statusTick = object : Runnable {
        private var lastOk = 0L
        private var lastTime = 0L

        override fun run() {
            val s = session
            val now = SystemClock.elapsedRealtime()
            val ok = s?.assembler?.framesOk ?: 0L
            val fps = if (lastTime == 0L || ok < lastOk) 0f else (ok - lastOk) * 1000f / (now - lastTime)
            lastOk = ok
            lastTime = now
            if (s != null && s.onDrone) {
                FlightLog.line("video", String.format(java.util.Locale.US,
                    "fps=%.1f ok=%d dropped=%d statusByte=0x%02x battery=%s",
                    fps, ok, s.assembler.framesDropped, s.assembler.status, battery?.toString() ?: "none"))
            }
            listener.onStatus(
                Status(
                    onDroneWifi = s?.onDrone == true,
                    videoFps = fps,
                    framesDropped = s?.assembler?.framesDropped ?: 0L,
                    sendErrors = s?.sendErrors ?: 0L,
                    battery = if (s != null && now - batteryTime < 5000) battery else null,
                )
            )
            main.postDelayed(this, 1000)
        }
    }

    /** One connection to one WiFi network. */
    private inner class Session(val network: Network, val onDrone: Boolean) {
        val assembler = VideoAssembler()
        @Volatile var sendErrors = 0L
        @Volatile private var running = false
        @Volatile private var landOnExit = false
        private var videoSocket: DatagramSocket? = null
        private val drone = InetSocketAddress(InetAddress.getByName(droneIp), Protocol.DRONE_PORT)

        fun begin() {
            running = true
            Thread({ controlLoop() }, "x80-control").start()
            Thread({ videoLoop() }, "x80-video").start()
            Thread({ decodeLoop() }, "x80-decode").start()
        }

        fun shutdown(land: Boolean) {
            landOnExit = land
            running = false
            // Unblocks the video thread at once.
            videoSocket?.close()
        }

        private fun socket(port: Int): DatagramSocket {
            val s = DatagramSocket(null)
            s.reuseAddress = true
            try {
                s.bind(InetSocketAddress(port))
            } catch (_: Exception) {
                s.bind(InetSocketAddress(0))
            }
            network.bindSocket(s)
            return s
        }

        private fun controlLoop() {
            val s = try {
                socket(Protocol.CONTROL_PORT)
            } catch (_: Exception) {
                sendErrors++
                return
            }
            try {
                val buf = ByteArray(1024)
                val reply = DatagramPacket(buf, buf.size)
                var next = SystemClock.elapsedRealtime()
                // Diagnostics: packets that change, and once a second the counts and the longest gap.
                var lastTx = ByteArray(0)
                var lastRx = ByteArray(0)
                var lastSend = 0L
                var maxGap = 0L
                var sent = 0
                var received = 0
                var statAt = next + 1000
                FlightLog.line("ctl", "control socket on local port ${s.localPort}")
                while (running) {
                    while (true) {
                        val c = commands.poll() ?: break
                        send(s, c)
                        FlightLog.line("cmd", FlightLog.hex(c))
                    }
                    val frame = currentFrame()
                    repeat(Protocol.COPIES) { send(s, frame) }
                    val t = SystemClock.elapsedRealtime()
                    if (lastSend != 0L) maxGap = maxOf(maxGap, t - lastSend)
                    lastSend = t
                    sent += Protocol.COPIES
                    if (!frame.contentEquals(lastTx)) {
                        lastTx = frame
                        FlightLog.line("tx", FlightLog.hex(frame))
                    }
                    if (t >= statAt) {
                        FlightLog.line("txstat", "sent=$sent received=$received maxGapMs=$maxGap errors=$sendErrors")
                        sent = 0
                        received = 0
                        maxGap = 0
                        statAt = t + 1000
                    }
                    next += Protocol.PERIOD_MS
                    // Read the drone's battery reports until the next packet is due.
                    while (running) {
                        val wait = next - SystemClock.elapsedRealtime()
                        if (wait <= 0) break
                        try {
                            s.soTimeout = wait.toInt().coerceAtLeast(1)
                            reply.setData(buf, 0, buf.size)
                            s.receive(reply)
                            received++
                            val rx = buf.copyOf(reply.length)
                            if (!rx.contentEquals(lastRx)) {
                                lastRx = rx
                                FlightLog.line("rx", FlightLog.hex(rx))
                            }
                            Protocol.battery(buf, reply.length)?.let {
                                battery = it
                                batteryTime = SystemClock.elapsedRealtime()
                            }
                        } catch (_: SocketTimeoutException) {
                        }
                    }
                    if (SystemClock.elapsedRealtime() - next > 500) next = SystemClock.elapsedRealtime()
                }
                if (landOnExit) {
                    val c = Protocol.CENTRE
                    val land = Protocol.controlFrame(c, c, c, c, Protocol.FLAG_LAND, Protocol.MODE_BASE)
                    repeat(8) {
                        repeat(Protocol.COPIES) { send(s, land) }
                        Thread.sleep(Protocol.PERIOD_MS)
                    }
                }
            } catch (_: Exception) {
            } finally {
                s.close()
            }
        }

        private fun send(s: DatagramSocket, data: ByteArray) {
            try {
                s.send(DatagramPacket(data, data.size, drone))
            } catch (_: Exception) {
                sendErrors++
            }
        }

        private val decodeLock = Object()
        private var pendingJpeg: ByteArray? = null

        /** Decodes the newest picture. If pictures arrive faster than it can decode, older ones are skipped. */
        private fun decodeLoop() {
            while (running) {
                val jpeg = synchronized(decodeLock) {
                    if (pendingJpeg == null) decodeLock.wait(200)
                    pendingJpeg.also { pendingJpeg = null }
                } ?: continue
                val bitmap = try {
                    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                } catch (_: Throwable) {
                    null
                } ?: continue
                try {
                    analyzer?.invoke(bitmap)
                } catch (_: Throwable) {
                }
                main.post { listener.onFrame(bitmap) }
            }
        }

        private fun videoLoop() {
            val s = try {
                socket(Protocol.VIDEO_PORT)
            } catch (_: Exception) {
                return
            }
            videoSocket = s
            val buf = ByteArray(2048)
            val packet = DatagramPacket(buf, buf.size)
            var lastPacket = 0L
            var lastStart = 0L
            var lastStatus = -1
            try {
                s.receiveBufferSize = 1 shl 20
                s.soTimeout = 200
                FlightLog.line("video", "socket on local port ${s.localPort}, receive buffer ${s.receiveBufferSize}")
                while (running) {
                    val now = SystemClock.elapsedRealtime()
                    // Ask for the stream again until pictures flow.
                    if (now - lastPacket > 1000 && now - lastStart > 1000) {
                        send(s, Protocol.VIDEO_START)
                        FlightLog.line("vstart", "asked for video")
                        lastStart = now
                    }
                    try {
                        packet.setData(buf, 0, buf.size)
                        s.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    lastPacket = SystemClock.elapsedRealtime()
                    if (packet.length > 3 && (buf[3].toInt() and 0xFF) != lastStatus) {
                        lastStatus = buf[3].toInt() and 0xFF
                        FlightLog.line("vstatus", String.format("0x%02x", lastStatus))
                    }
                    val jpeg = assembler.push(buf, packet.length) ?: continue
                    lastJpeg = jpeg
                    // Decoding is slow, so another thread does it. This one must keep reading packets.
                    synchronized(decodeLock) {
                        pendingJpeg = jpeg
                        decodeLock.notify()
                    }
                }
            } catch (_: Exception) {
                // Socket closed by shutdown(), or the network went away.
            } finally {
                try {
                    if (!s.isClosed) send(s, Protocol.VIDEO_STOP)
                } catch (_: Exception) {
                }
                s.close()
            }
        }
    }
}
