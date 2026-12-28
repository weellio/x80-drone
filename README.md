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

## The report

The report lists the drone's address, open ports, and what each port answers.
It also holds your PC's WiFi adapter name and local IP address.
