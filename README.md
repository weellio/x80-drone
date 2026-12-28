# X80 drone app

A replacement Android app for the Pallton X80 WiFi camera drone. Work in progress.

## Step 1: probe the drone

The probe finds out how the drone talks over WiFi.
It only looks and says hello. It never sends takeoff or stick commands.

1. Download this repo: **Code > Download ZIP**, then unzip it.
2. Put the drone on the floor and turn it on.
3. Join the drone's WiFi network on a Windows PC.
4. Open the `probe` folder and double-click `RUN_PROBE.bat`.
5. Type the stock app name from the printed card when it asks.
6. Type `Y` when it shows the drone network.
7. Wait about 5 minutes.
8. Keep the file `drone_probe_report.txt` from the same folder.

Windows may warn about a downloaded file. Choose **More info > Run anyway**.

The report lists the drone's address, open ports, and what each port answers.
It also holds your PC's WiFi adapter name and local IP address.
