# X80 drone app

A replacement Android app for the Pallton X80 WiFi camera drone. Work in progress.

## Step 1: probe the drone

The probe finds out how the drone talks over WiFi.
It only looks and says hello. It never sends takeoff or stick commands.

Download this repo first, because the drone's WiFi has no internet.

### Linux

Needs Python 3.7 or newer. Needs no extra packages and no root.

1. Download the repo:
   ```
   git clone https://github.com/weellio/x80-drone.git
   ```
2. Put the drone on the floor and turn it on.
3. Join the drone's WiFi network.
4. Run the probe:
   ```
   python3 x80-drone/probe/drone_probe.py
   ```
5. Type the stock app name from the printed card when it asks.
6. Type `Y` when it shows the drone network.
7. Wait about 5 minutes.
8. Keep the file `x80-drone/probe/drone_probe_report.txt`.

If the probe picks the wrong address, give it the drone's address:

```
python3 x80-drone/probe/drone_probe.py --target 192.168.0.1
```

### Windows

1. Click **Code > Download ZIP**, then unzip it.
2. Put the drone on the floor and turn it on.
3. Join the drone's WiFi network.
4. Open the `probe` folder and double-click `RUN_PROBE.bat`.
5. Answer the two questions, then wait about 5 minutes.
6. Keep the file `drone_probe_report.txt` from the same folder.

Windows may warn about a downloaded file. Choose **More info > Run anyway**.

## Step 2: check the video (Linux)

The video probe asks the drone for its firmware name and records 5 seconds of video.
It never sends takeoff or stick commands, so the motors stay off.

1. Put the drone on the floor and turn it on.
2. Join the drone's WiFi network.
3. Close the stock app on every phone that is joined to the drone.
4. Run the probe:
   ```
   python3 x80-drone/probe/video_probe.py
   ```
5. Keep `drone_video_report.txt` and the `frame_*.jpg` pictures from the `probe` folder.

## Step 3: test the flight controls (Linux)

**This test starts the motors.** Take the propellers off, or fix the drone down so it cannot move.

The test runs each control alone for about 4 seconds and then stops the motors.
It asks what the drone did after each one.

1. Secure the drone and turn it on.
2. Join the drone's WiFi network.
3. Close the stock app on every phone that is joined to the drone.
4. Run the test in a terminal:
   ```
   python3 x80-drone/probe/control_test.py
   ```
5. Press any key during a test to stop the motors. Press Ctrl+C to stop the motors and quit.
6. Keep `drone_control_report.txt` from the `probe` folder.

## Build the app

The app is called X80 Pilot. It needs Android 8 or newer.
The build needs JDK 17 and the Android SDK (platform 34, build-tools 34.0.0).

```
./gradlew assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

The app sends the same packets as the stock X80 DRONE app, version 1.0.3.

What the app does:

- Live video, photos and video recording (saved on the phone under Pictures and Movies, in `X80 Pilot`).
- Two touch sticks, Calibrate, Take off, Land and STOP.
  Take off asks for a calibration first: an uncalibrated drone can flip over on takeoff.
- Speed: 30%, 60% or 100% stick range.
- Cam: switch between the front and the bottom camera.
- Trim arrows beside the sticks, as on an RC transmitter: turn under the throttle stick,
  slide under the direction stick, forward/back beside it.
- Learn trim: hold the drone still with the sticks for 8 seconds and the app saves the average as trim.
- Cam shows which camera is on ("Cam: front" or "Cam: down") and keeps trying until the picture
  really changes: the drone often ignores the switch back to the front camera.
- **Setup** page, on the ground only: headless mode, tilt steering, camera up/down, light,
  flip the video, swap the sticks, reset trim.

Everything needed in the air is on the main screen and always in the same place, so it can be found by feel:

| Place | Buttons |
|---|---|
| Left edge, top to bottom | LAND, Learn trim, Cam |
| Right edge, top to bottom | STOP, Photo, Record |
| Top middle | Calibrate, Take off, Speed, Setup |
| Volume down key | Land |
| Volume up key | Learn trim |

The phone buzzes on every in-flight button: two short buzzes for Land, one long for STOP.

Confirmed on a real X80: video, photo, recording, camera switch, Take off and STOP.
Land does not stop the motors while the drone is held down. Use STOP for that.

Not confirmed on a real X80 yet: Light, camera up/down, headless mode, tilt steering and the stick directions under trim.

### Diagnostics log

The app writes one log file per session on the phone. It holds every stick packet that changed,
the send timing, everything the drone sends back, and the video rate.

Pull the logs to the `logs` folder with the phone on USB (USB debugging on):

```
adb pull /sdcard/Android/data/io.github.weellio.x80/files/logs/. logs/
```

The log also holds drift measurements (`flow` and `flowsum` lines): how far the picture slides
between video frames. The app only measures this. It does not steer with it.

### Ground marker

Print [marker/x80_marker.pdf](marker/x80_marker.pdf) at 100% and lay it flat on a plain, light floor.
When the app finds the marker in the video, the status line shows "Marker ✓" and the log gets
`mark` and `marksum` lines: where the marker is in the picture, how big, and which way it is turned.
Use the bottom camera (Cam) when flying over it. The app only measures this. It does not steer with it.

"Mark log" on the Setup page puts a marker line in the log, for example at the moment the drone drifts.

## The report

The report lists the drone's address, open ports, and what each port answers.
It also holds your PC's WiFi adapter name and local IP address.
