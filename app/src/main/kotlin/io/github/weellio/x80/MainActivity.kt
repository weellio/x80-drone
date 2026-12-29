package io.github.weellio.x80

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.MediaStore
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One screen: the drone's video behind two sticks, with every in-flight button on the
 * left and right edges next to the thumbs. The top middle holds what is used on the ground.
 * Nothing that is needed in the air sits in a menu.
 *
 * Left stick: up/down = throttle, left/right = turn (yaw).
 * Right stick: up/down = forward/back (pitch), left/right = slide (roll).
 * "Swap sticks" exchanges the two.
 */
class MainActivity : Activity(), DroneLink.Listener, SensorEventListener {

    private lateinit var prefs: SharedPreferences
    private lateinit var link: DroneLink
    private lateinit var video: VideoView
    private lateinit var status: TextView
    private lateinit var left: JoystickView
    private lateinit var right: JoystickView
    private lateinit var setupPanel: View
    private lateinit var recordButton: Button
    private lateinit var speedButton: Button

    private val rates = floatArrayOf(0.3f, 0.6f, 1.0f)
    private var rateIndex = 1
    private val rate get() = rates[rateIndex]

    private var swapSticks = false
    private var tiltSteer = false
    private var tiltBase: FloatArray? = null
    private val gravity = FloatArray(3)

    private var lastBitmap: Bitmap? = null
    private var recorder: VideoRecorder? = null
    private var lastStatus = "Starting…"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        FlightLog.open(applicationContext)

        // Test builds can point the app at a drone simulator on another address.
        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        val ip = intent.getStringExtra("drone_ip")?.takeIf { debuggable } ?: Protocol.DRONE_IP
        link = DroneLink(applicationContext, this, ip)
        if (debuggable) link.camCopies = intent.getIntExtra("cam_copies", link.camCopies)
        // Measure-only: logs how the picture slides, for working out an automatic trim later.
        val drift = DriftMeter()
        link.analyzer = {
            drift.onFrame(it)
            marker.onFrame(it)
        }

        rateIndex = prefs.getInt("rate", 1).coerceIn(0, rates.size - 1)
        swapSticks = prefs.getBoolean("swap", false)
        link.rollTrim = prefs.getInt("trimRoll", 0)
        link.pitchTrim = prefs.getInt("trimPitch", 0)
        link.yawTrim = prefs.getInt("trimYaw", 0)
        setContentView(buildUi())
        video.rotate180 = prefs.getBoolean("rotate", false)
        FlightLog.line("settings", "rate=$rate swap=$swapSticks trimRoll=${link.rollTrim} " +
            "trimPitch=${link.pitchTrim} trimYaw=${link.yawTrim} droneIp=$ip")
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        link.centreSticks()
        link.start()
        FlightLog.line("app", "resume")
    }

    override fun onPause() {
        super.onPause()
        // The app can no longer steer once it is in the background, so tell the drone to land.
        cancelLearnTrim()
        setTiltSteer(false)
        left.release()
        right.release()
        link.cameraUp = false
        link.cameraDown = false
        stopRecording()
        link.stop(land = true)
        FlightLog.line("app", "pause")
        FlightLog.flush()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    // ------------------------------------------------------------------ drone events
    override fun onFrame(bitmap: Bitmap) {
        lastBitmap = bitmap
        video.show(bitmap)
        // The bottom camera sends an upright picture, the front camera a wide one.
        val down = bitmap.height > bitmap.width
        lastFrameAt = SystemClock.elapsedRealtime()
        if (down != camDown) {
            camDown = down
            camButton?.text = camLabel()
            FlightLog.line("cam", if (down) "bottom camera showing" else "front camera showing")
        }
        recorder?.addFrame(bitmap)
    }

    override fun onStatus(status: DroneLink.Status) {
        // A new connection to the drone needs a new calibration.
        if (!status.onDroneWifi) {
            calibratedAt = 0L
            flying = false
        }
        lastStatus = when {
            !status.onDroneWifi -> "Not on the drone's WiFi. Join the network named X80 DRONE…"
            status.videoFps <= 0f -> "On the drone's WiFi. Waiting for video…"
            else -> String.format(
                Locale.US, "Video %.0f fps   lost %d%s",
                status.videoFps, status.framesDropped,
                if (status.sendErrors > 0) "   send errors ${status.sendErrors}" else ""
            )
        } + batteryText(status.battery) + if (marker.seenRecently()) "   Marker ✓" else ""
        this.status.text = lastStatus
        recorder?.let {
            val s = (System.currentTimeMillis() - it.startedAt) / 1000
            recordButton.text = String.format(Locale.US, "■ %d:%02d", s / 60, s % 60)
        }
    }

    private fun batteryText(b: Float?): String = when {
        b == null -> ""
        b < 0 -> String.format(Locale.US, "   Battery %.0f%%", -b)
        else -> String.format(Locale.US, "   Battery %.1f V", b)
    }

    // ------------------------------------------------------------------ sticks
    /** The stick that turns and climbs. */
    private fun onThrottleStick(x: Float, y: Float) {
        link.yaw = Protocol.stick(x, rate)
        // The stock app sends the throttle at full range at every speed.
        link.throttle = Protocol.stick(y, 1f)
    }

    /** The stick that moves the drone forward, back and sideways. */
    private fun onDirectionStick(x: Float, y: Float) {
        link.roll = Protocol.stick(x, rate)
        link.pitch = Protocol.stick(y, rate)
    }

    private fun directionStick() = if (swapSticks) left else right

    private fun applyStickLayout() {
        val throttleLabel = "Up / down · Turn"
        val directionLabel = if (tiltSteer) "Tilt the phone to steer" else "Forward / back · Slide"
        left.label = if (swapSticks) directionLabel else throttleLabel
        right.label = if (swapSticks) throttleLabel else directionLabel
        left.onMove = { x, y -> if (swapSticks) onDirectionStick(x, y) else onThrottleStick(x, y) }
        right.onMove = { x, y -> if (swapSticks) onThrottleStick(x, y) else onDirectionStick(x, y) }
        left.touchEnabled = true
        right.touchEnabled = true
        directionStick().touchEnabled = !tiltSteer
    }

    // ------------------------------------------------------------------ calibrate and take off
    /** When Calibrate was last tapped on this connection to the drone. 0 = not yet. */
    private var calibratedAt = 0L
    private var takeOffWarnedAt = 0L

    private fun calibrate() {
        link.centreSticks()
        link.pulse(Protocol.FLAG_CALIBRATE)
        calibratedAt = SystemClock.elapsedRealtime()
        toast("Calibrating. Keep the drone level and still for 3 seconds.")
    }

    /**
     * Take off, but not straight after a calibration, and not without one unless the pilot asks twice.
     * A drone that takes off with an uncalibrated gyro can flip over.
     */
    private fun takeOff() {
        val now = SystemClock.elapsedRealtime()
        if (calibratedAt != 0L && now - calibratedAt < CALIBRATE_MS) {
            toast("Still calibrating. Wait a moment.")
            return
        }
        if (calibratedAt == 0L && now - takeOffWarnedAt > TAKEOFF_CONFIRM_MS) {
            takeOffWarnedAt = now
            FlightLog.line("ui", "take off held back: not calibrated")
            toast("Not calibrated yet. Set the drone level and tap Calibrate. To fly anyway, tap Take off again.")
            return
        }
        link.pulse(Protocol.FLAG_TAKEOFF)
        flying = true
        handler.removeCallbacks(landed)
        setupPanel.visibility = View.GONE
    }

    // ------------------------------------------------------------------ camera switch
    // The drone has one command that flips between its cameras, and it often ignores it when
    // going from the bottom camera back to the front. The picture shape tells which camera is
    // on, so keep sending the command until the picture changes.
    /** Measure-only: logs where the printed ground marker is in the picture. */
    private val marker = MarkerMeter()

    private var camButton: Button? = null
    private var camDown: Boolean? = null
    private var camWant: Boolean? = null
    private var camTries = 0
    private var lastFrameAt = 0L

    private fun camLabel(): String = when {
        camWant != null && camWant != camDown -> "Cam …"
        camDown == true -> "Cam: down"
        camDown == false -> "Cam: front"
        else -> "Cam"
    }

    private val camCheck = object : Runnable {
        override fun run() {
            val want = camWant ?: return
            val fresh = SystemClock.elapsedRealtime() - lastFrameAt < 1000
            if (camDown == want || camTries >= CAM_TRIES) {
                if (camDown != want) {
                    FlightLog.line("cam", "gave up after $camTries tries")
                    toast("The camera did not switch. Tap Cam again.")
                    buzz(60, 80, 60, 80, 60)
                }
                camWant = null
                camButton?.text = camLabel()
                return
            }
            // Without a fresh picture there is no telling which camera is on: wait, do not flip.
            if (fresh) {
                camTries++
                FlightLog.line("cam", "retry $camTries")
                link.switchCamera()
            }
            handler.postDelayed(this, CAM_WAIT_MS)
        }
    }

    private fun switchCam() {
        val now = camDown
        link.switchCamera()
        if (now == null) return
        // A tap while a switch is still being tried means: go back.
        camWant = !(camWant ?: now)
        camTries = 1
        camButton?.text = camLabel()
        handler.removeCallbacks(camCheck)
        handler.postDelayed(camCheck, CAM_WAIT_MS)
    }

    private fun land() {
        link.pulse(Protocol.FLAG_LAND)
        // Two buzzes: the land command went out.
        buzz(60, 80, 60)
        handler.removeCallbacks(landed)
        handler.postDelayed(landed, LANDING_MS)
    }

    private fun stopMotors() {
        left.release()
        right.release()
        link.pulse(Protocol.FLAG_STOP)
        buzz(400)
        if (learnTick != null) {
            cancelLearnTrim()
            FlightLog.line("learn", "cancelled by STOP")
        }
        handler.removeCallbacks(landed)
        flying = false
    }

    /**
     * True from Take off until STOP, or a few seconds after Land. The drone reports nothing back,
     * so this is only the app's own record of what the pilot asked for.
     */
    private var flying = false
    private val landed = Runnable { flying = false }

    // ------------------------------------------------------------------ feel and hardware keys
    /** Vibrate, so the pilot knows a tap registered without looking at the phone. On, off, on, ... in ms. */
    private fun buzz(vararg pattern: Long) {
        try {
            val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            if (pattern.size == 1) {
                v.vibrate(VibrationEffect.createOneShot(pattern[0], VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                v.vibrate(VibrationEffect.createWaveform(longArrayOf(0) + pattern, -1))
            }
        } catch (_: Exception) {
        }
    }

    /** Volume down = Land. Volume up = Learn trim. These are the only keys that can be found by feel. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (event.repeatCount == 0) {
                    FlightLog.line("ui", "key volume down: Land")
                    land()
                }
                return true
            }
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (event.repeatCount == 0) {
                    FlightLog.line("ui", "key volume up: Learn trim")
                    learnButton?.let { toggleLearnTrim(it) }
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) return true
        return super.onKeyUp(keyCode, event)
    }

    // ------------------------------------------------------------------ learn trim
    private val handler = Handler(Looper.getMainLooper())
    private var learnTick: Runnable? = null
    private var learnButton: Button? = null

    private fun cancelLearnTrim() {
        learnTick?.let { handler.removeCallbacks(it) }
        learnTick = null
        learnButton?.text = LEARN_LABEL
    }

    /**
     * Works out the trim from the pilot's own corrections. After a 3 second countdown the pilot
     * holds the drone still for 8 seconds. The average stick position over that time, on top of
     * the trim already set, becomes the new trim.
     */
    private fun toggleLearnTrim(button: Button) {
        learnButton = button
        if (learnTick != null) {
            cancelLearnTrim()
            FlightLog.line("learn", "cancelled")
            return
        }
        val start = SystemClock.elapsedRealtime()
        var sumRoll = 0L
        var sumPitch = 0L
        var sumYaw = 0L
        var n = 0
        FlightLog.line("learn", "started")
        val tick = object : Runnable {
            override fun run() {
                val t = SystemClock.elapsedRealtime() - start
                when {
                    t < LEARN_READY_MS -> button.text = "Ready ${(LEARN_READY_MS - t) / 1000 + 1}"
                    t < LEARN_READY_MS + LEARN_HOLD_MS -> {
                        button.text = "Hold ${(LEARN_READY_MS + LEARN_HOLD_MS - t) / 1000 + 1}"
                        // One long buzz: start holding the drone still now.
                        if (n == 0) buzz(250)
                        sumRoll += link.roll - Protocol.CENTRE + link.rollTrim
                        sumPitch += link.pitch - Protocol.CENTRE + link.pitchTrim
                        sumYaw += link.yaw - Protocol.CENTRE + link.yawTrim
                        n++
                    }
                    else -> {
                        learnTick = null
                        button.text = LEARN_LABEL
                        if (n > 0) {
                            link.rollTrim = Math.round(sumRoll.toFloat() / n).coerceIn(-40, 40)
                            link.pitchTrim = Math.round(sumPitch.toFloat() / n).coerceIn(-40, 40)
                            link.yawTrim = Math.round(sumYaw.toFloat() / n).coerceIn(-40, 40)
                            prefs.edit().putInt("trimRoll", link.rollTrim).putInt("trimPitch", link.pitchTrim)
                                .putInt("trimYaw", link.yawTrim).apply()
                            trimValues.forEach { it() }
                            FlightLog.line("learn", "done samples=$n trimRoll=${link.rollTrim} " +
                                "trimPitch=${link.pitchTrim} trimYaw=${link.yawTrim}")
                            // Three buzzes: done, let go of the sticks.
                            buzz(80, 80, 80, 80, 80)
                            toast("Trim learned. Let go of the sticks.")
                        }
                        return
                    }
                }
                handler.postDelayed(this, 70)
            }
        }
        learnTick = tick
        handler.post(tick)
    }

    // ------------------------------------------------------------------ tilt steering
    private fun setTiltSteer(on: Boolean) {
        if (on == tiltSteer) return
        val sm = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        if (on) {
            val sensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (sensor == null) {
                toast("This phone has no tilt sensor")
                return
            }
            tiltBase = null
            sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        } else {
            sm.unregisterListener(this)
        }
        tiltSteer = on
        left.release()
        right.release()
        applyStickLayout()
        onDirectionStick(0f, 0f)
        FlightLog.line("ui", "tiltSteer=$on")
    }

    override fun onSensorChanged(e: SensorEvent) {
        if (!tiltSteer) return
        // Smooth the readings a little. The first reading is taken as it is.
        if (tiltBase == null && gravity.all { it == 0f }) e.values.copyInto(gravity, 0, 0, 3)
        for (i in 0..2) gravity[i] = gravity[i] * 0.8f + e.values[i] * 0.2f
        @Suppress("DEPRECATION")
        val rotation = windowManager.defaultDisplay.rotation
        // Turn the phone's axes into the screen's axes for the way the phone is held.
        val sx: Float
        val sy: Float
        when (rotation) {
            Surface.ROTATION_90 -> { sx = -gravity[1]; sy = gravity[0] }
            Surface.ROTATION_270 -> { sx = gravity[1]; sy = -gravity[0] }
            Surface.ROTATION_180 -> { sx = -gravity[0]; sy = -gravity[1] }
            else -> { sx = gravity[0]; sy = gravity[1] }
        }
        // The position of the phone when tilt steering was switched on counts as "level".
        val base = tiltBase ?: floatArrayOf(sx, sy).also { tiltBase = it }
        val full = 4.0f   // m/s², about 25 degrees of tilt for full stick
        // Right edge down gives a negative x reading. Top edge down gives a negative y reading.
        val x = (-(sx - base[0]) / full).coerceIn(-1f, 1f)
        val y = (-(sy - base[1]) / full).coerceIn(-1f, 1f)
        directionStick().display(x, y)
        onDirectionStick(x, y)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ------------------------------------------------------------------ photo and video files
    private fun hasStoragePermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return true
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) return true
        requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
        toast("Allow storage access, then tap the button again")
        return false
    }

    /** Put a finished file where the phone's gallery shows it. */
    private fun publish(name: String, mime: String, video: Boolean, write: (java.io.OutputStream) -> Unit) {
        val folder = (if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/X80 Pilot")
            }
            val collection = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val uri = contentResolver.insert(collection, values) ?: throw IllegalStateException("no place to save")
            contentResolver.openOutputStream(uri)!!.use(write)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(folder), "X80 Pilot")
            dir.mkdirs()
            val file = File(dir, name)
            file.outputStream().use(write)
            MediaScannerConnection.scanFile(this, arrayOf(file.path), arrayOf(mime), null)
        }
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun savePhoto() {
        val jpeg = link.lastJpeg
        if (jpeg == null) {
            toast("No picture yet")
            return
        }
        if (!hasStoragePermission()) return
        try {
            publish("X80_${stamp()}.jpg", "image/jpeg", false) { it.write(jpeg) }
            toast("Saved to Pictures/X80 Pilot")
            FlightLog.line("ui", "photo saved")
        } catch (e: Exception) {
            toast("Could not save the photo: ${e.message}")
        }
    }

    private fun toggleRecording() {
        if (recorder != null) {
            stopRecording()
            return
        }
        val b = lastBitmap
        if (b == null) {
            toast("No video yet")
            return
        }
        if (!hasStoragePermission()) return
        try {
            recorder = VideoRecorder(File(cacheDir, "recording.mp4"), b.width and 1.inv(), b.height and 1.inv())
            recordButton.text = "■ 0:00"
            FlightLog.line("ui", "recording started ${b.width}x${b.height}")
        } catch (e: Exception) {
            recorder = null
            toast("Could not start recording: ${e.message}")
        }
    }

    private fun stopRecording() {
        val r = recorder ?: return
        recorder = null
        recordButton.text = "Record"
        val name = "X80_${stamp()}.mp4"
        Thread {
            val temp = File(cacheDir, "recording.mp4")
            val message = try {
                if (r.stop()) {
                    publish(name, "video/mp4", true) { out -> temp.inputStream().use { it.copyTo(out) } }
                    "Saved to Movies/X80 Pilot"
                } else {
                    "The recording was empty"
                }
            } catch (e: Exception) {
                "Could not save the video: ${e.message}"
            }
            temp.delete()
            FlightLog.line("ui", "recording stopped: $message")
            runOnUiThread { toast(message) }
        }.start()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------------ layout
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private val grey = Color.argb(200, 55, 71, 79)
    private val blue = Color.argb(225, 21, 101, 192)
    private val red = Color.argb(235, 198, 40, 40)
    private val green = Color.argb(215, 46, 125, 50)
    private val orange = Color.argb(215, 230, 126, 0)

    /** A button. [feel] is the buzz it gives when tapped; 0 for none. */
    private fun button(text: String, color: Int = grey, feel: Long = 25, onClick: (Button) -> Unit): Button =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            textSize = 14f
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(color)
            }
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(4), 0, dp(4), 0)
            setOnClickListener {
                FlightLog.line("ui", "tap ${this.text}")
                if (feel > 0) buzz(feel)
                onClick(this)
            }
        }

    /** A button that acts for as long as it is held down. */
    @SuppressLint("ClickableViewAccessibility")
    private fun holdButton(text: String, onHold: (Boolean) -> Unit): Button = button(text) {}.apply {
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { FlightLog.line("ui", "hold $text"); onHold(true) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> onHold(false)
            }
            false
        }
    }

    private fun label(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = 13f
    }

    private val trimValues = ArrayList<() -> Unit>()

    /** The two buttons and the number for one trim. Each tap moves the trim by 2. */
    private fun trimParts(minus: String, plus: String, key: String,
                          get: () -> Int, set: (Int) -> Unit): Triple<Button, TextView, Button> {
        val value = label(get().toString()).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
        }
        fun change(delta: Int) {
            val v = (get() + delta).coerceIn(-40, 40)
            set(v)
            value.text = v.toString()
            prefs.edit().putInt(key, v).apply()
            FlightLog.line("ui", "$key=$v")
        }
        trimValues.add { value.text = get().toString() }
        return Triple(button(minus, feel = 15) { change(-2) }, value, button(plus, feel = 15) { change(2) })
    }

    private companion object {
        const val LEARN_LABEL = "Learn trim"
        const val LEARN_READY_MS = 3000L
        const val LEARN_HOLD_MS = 8000L
        const val CALIBRATE_MS = 3000L
        const val TAKEOFF_CONFIRM_MS = 6000L
        const val LANDING_MS = 8000L

        // Sizes in dp.
        const val CAM_WAIT_MS = 2500L
        const val CAM_TRIES = 8
        const val EDGE = 6          // gap to the screen edge
        const val COL_W = 84        // width of the two edge columns
        const val BTN_H = 48
        const val BIG_H = 60        // Land and STOP
        const val GAP = 6
        const val STICK = 200
        const val TRIM_H = 42       // the trim row under each stick
    }

    /** The set-once choices. Only opens while the drone is on the ground. */
    private fun buildSetupPanel(): View {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        fun row(vararg views: View) = column.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            for (v in views) {
                addView(v, LinearLayout.LayoutParams(0, dp(42), 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
            }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        row(
            button(if (swapSticks) "Sticks: swapped" else "Sticks: normal") {
                swapSticks = !swapSticks
                prefs.edit().putBoolean("swap", swapSticks).apply()
                FlightLog.line("ui", "swap=$swapSticks")
                // The trim buttons belong to their stick, so the screen is laid out again.
                rebuildUi(setupOpen = true)
            },
            button(if (video.rotate180) "Video: flipped" else "Video: normal") {
                video.rotate180 = !video.rotate180
                prefs.edit().putBoolean("rotate", video.rotate180).apply()
                it.text = if (video.rotate180) "Video: flipped" else "Video: normal"
            },
        )
        row(
            button(if (link.headless) "Headless: on" else "Headless: off") {
                link.headless = !link.headless
                it.text = if (link.headless) "Headless: on" else "Headless: off"
            },
            button(if (tiltSteer) "Tilt steer: on" else "Tilt steer: off") {
                setTiltSteer(!tiltSteer)
                it.text = if (tiltSteer) "Tilt steer: on" else "Tilt steer: off"
            },
        )
        row(
            holdButton("Camera ▲") { link.cameraUp = it },
            holdButton("Camera ▼") { link.cameraDown = it },
            button("Light") { link.pulse(Protocol.FLAG_LIGHT) },
        )
        row(
            button("Reset trim") {
                link.rollTrim = 0
                link.pitchTrim = 0
                link.yawTrim = 0
                prefs.edit().putInt("trimRoll", 0).putInt("trimPitch", 0).putInt("trimYaw", 0).apply()
                trimValues.forEach { it() }
            },
            button("Mark log") {
                FlightLog.line("mark", "marked by the pilot")
                toast("Marked in the diagnostics log")
            },
        )
        column.addView(label("Volume down = Land.  Volume up = Learn trim.\nDiagnostics log: " +
            (FlightLog.file?.name ?: "off")).apply {
            setPadding(dp(6), dp(4), dp(6), dp(4))
            textSize = 11f
        })

        return ScrollView(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.argb(225, 20, 28, 34))
            }
            visibility = View.GONE
            addView(column)
        }
    }

    private fun toggleSetup() {
        if (setupPanel.visibility == View.VISIBLE) {
            setupPanel.visibility = View.GONE
        } else if (flying) {
            buzz(40, 60, 40, 60, 40)
            toast("Setup opens on the ground. Tap Land or STOP first.")
        } else {
            setupPanel.visibility = View.VISIBLE
        }
    }

    private fun rebuildUi(setupOpen: Boolean) {
        cancelLearnTrim()
        left.release()
        right.release()
        link.centreSticks()
        val flipped = video.rotate180
        setContentView(buildUi())
        video.rotate180 = flipped
        lastBitmap?.let { video.show(it) }
        if (setupOpen) setupPanel.visibility = View.VISIBLE
    }

    private fun buildUi(): View {
        trimValues.clear()
        val root = FrameLayout(this)
        val match = FrameLayout.LayoutParams.MATCH_PARENT
        val wrap = FrameLayout.LayoutParams.WRAP_CONTENT

        /** Put a view at a fixed place, measured in dp from the edges that [gravity] names. */
        fun place(v: View, gravity: Int, w: Int, h: Int, x: Int, y: Int) {
            root.addView(v, FrameLayout.LayoutParams(dp(w), dp(h), gravity).apply {
                if (gravity and Gravity.END == Gravity.END) rightMargin = dp(x) else leftMargin = dp(x)
                if (gravity and Gravity.BOTTOM == Gravity.BOTTOM) bottomMargin = dp(y) else topMargin = dp(y)
            })
        }

        video = VideoView(this)
        root.addView(video, FrameLayout.LayoutParams(match, match))

        // ---- left edge: used in the air with the left thumb
        val tl = Gravity.TOP or Gravity.START
        var y = EDGE
        place(button("LAND", blue, feel = 0) { land() }.apply { textSize = 17f }, tl, COL_W, BIG_H, EDGE, y)
        y += BIG_H + GAP
        val learn = button(LEARN_LABEL) { toggleLearnTrim(it) }
        learnButton = learn
        place(learn, tl, COL_W, BTN_H, EDGE, y)
        y += BTN_H + GAP
        val cam = button(camLabel()) { switchCam() }
        camButton = cam
        place(cam, tl, COL_W, BTN_H, EDGE, y)

        // ---- right edge: used in the air with the right thumb
        val tr = Gravity.TOP or Gravity.END
        y = EDGE
        place(button("STOP", red, feel = 0) { stopMotors() }.apply { textSize = 17f }, tr, COL_W, BIG_H, EDGE, y)
        y += BIG_H + GAP
        place(button("Photo") { savePhoto() }, tr, COL_W, BTN_H, EDGE, y)
        y += BTN_H + GAP
        recordButton = button("Record") { toggleRecording() }
        place(recordButton, tr, COL_W, BTN_H, EDGE, y)

        // ---- top middle: used on the ground
        speedButton = button("Speed ${(rate * 100).toInt()}%") {
            rateIndex = (rateIndex + 1) % rates.size
            prefs.edit().putInt("rate", rateIndex).apply()
            it.text = "Speed ${(rate * 100).toInt()}%"
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            fun add(v: View, w: Int) = addView(v, LinearLayout.LayoutParams(dp(w), dp(BTN_H)).apply {
                setMargins(dp(4), 0, dp(4), 0)
            })
            add(button("Calibrate", orange) { calibrate() }, 96)
            add(button("Take off", green) { takeOff() }, 90)
            add(speedButton, 100)
            add(button("Setup") { toggleSetup() }, 76)
        }
        root.addView(top, FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(EDGE)
        })

        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            gravity = Gravity.CENTER
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
            text = lastStatus
        }
        root.addView(status, FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(EDGE + BTN_H + 4)
        })

        // ---- sticks, each with its trim right beside it, as on a model aircraft transmitter
        val stickX = EDGE + COL_W + 4
        val stickY = TRIM_H + 4
        val bl = Gravity.BOTTOM or Gravity.START
        val br = Gravity.BOTTOM or Gravity.END
        left = JoystickView(this, "")
        right = JoystickView(this, "")
        applyStickLayout()
        place(left, bl, STICK, STICK, stickX, stickY)
        place(right, br, STICK, STICK, stickX, stickY)

        /** Left/right trim under a stick: [◀] number [▶]. */
        fun trimUnder(gravity: Int, parts: Triple<Button, TextView, Button>) {
            val w = 70
            place(parts.first, gravity, w, TRIM_H - 4, stickX + (if (gravity == bl) 0 else STICK - w), 2)
            place(parts.second, gravity, STICK - 2 * w, TRIM_H - 4, stickX + w, 2)
            place(parts.third, gravity, w, TRIM_H - 4, stickX + (if (gravity == bl) STICK - w else 0), 2)
        }
        val turn = trimParts("◀", "▶", "trimYaw", { link.yawTrim }, { link.yawTrim = it })
        val slide = trimParts("◀", "▶", "trimRoll", { link.rollTrim }, { link.rollTrim = it })
        val pitch = trimParts("▼", "▲", "trimPitch", { link.pitchTrim }, { link.pitchTrim = it })
        trimUnder(if (swapSticks) br else bl, turn)
        trimUnder(if (swapSticks) bl else br, slide)

        // Forward/back trim on the outer edge beside the direction stick: [▲] number [▼].
        val side = if (swapSticks) bl else br
        val h = 50
        place(pitch.third, side, COL_W, h, EDGE, stickY + STICK - h - 24)
        place(pitch.second, side, COL_W, 24, EDGE, stickY + STICK - h - 24 - 26)
        place(pitch.first, side, COL_W, h, EDGE, stickY + STICK - 2 * h - 24 - 28)

        // ---- Setup, in the middle. It is for the ground only, so it may cover the middle of the screen.
        setupPanel = buildSetupPanel()
        root.addView(setupPanel, FrameLayout.LayoutParams(dp(290), match, Gravity.CENTER_HORIZONTAL).apply {
            setMargins(0, dp(EDGE + BTN_H + 26), 0, dp(8))
        })
        return root
    }
}
