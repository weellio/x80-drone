#!/usr/bin/env python3
"""control_test.py

Step 3 for the X80 drone: test every flight control, one at a time.

THIS SCRIPT STARTS THE MOTORS. Take the propellers off, or fix the drone down
so that it cannot move, before you run it.

It walks through the controls one by one. Before each test it says what it
will send and waits for Enter. After each test it asks what the drone did.
Each test runs the motors for about 4 seconds and then stops them.

  Any key during a test  = stop the motors now
  Ctrl+C at any time     = stop the motors and quit

Run on a PC that is joined to the drone's WiFi network.
Needs Python 3.7 or newer on Linux or Mac. Needs no extra packages and no root.
Result: drone_control_report.txt next to this script.
"""

import argparse
import os
import select
import socket
import sys
import termios
import threading
import time
import tty

HERE = os.path.dirname(os.path.abspath(__file__))
REPORT = os.path.join(HERE, "drone_control_report.txt")
LINES = []

DRONE_PORT = 7080      # the drone takes every command on this port
VIDEO_PORT = 7070      # the drone sends video to this port on the PC
CONTROL_PORT = 7080    # the stock app sends stick packets from this port
PERIOD = 0.07          # stick packets go out every 70 ms
COPIES = 2             # the stock app sends each packet more than once

VIDEO_START = bytes.fromhex("cc5a01820236b7")
VIDEO_STOP = bytes.fromhex("cc5a01820237b6")

CENTRE = 0x80
# Flag bits, as the stock X80 app (version 1.0.3) sets them.
F_TAKEOFF, F_STOP, F_CALIBRATE, F_LAND = 0x01, 0x02, 0x04, 0x80


class Abort(Exception):
    pass


def add(text=""):
    LINES.append(str(text))
    print(text, flush=True)


def note(text):
    """Write to the report only."""
    LINES.append(str(text))


def save():
    with open(REPORT, "w", encoding="utf-8") as f:
        f.write("\n".join(LINES) + "\n")


def hexs(data):
    return " ".join("%02x" % b for b in data)


def frame(roll=CENTRE, pitch=CENTRE, thr=CENTRE, yaw=CENTRE, flags=0):
    """20-byte stick packet of the stock X80 app:
    66 14 roll pitch throttle yaw flags mode 00 00 80 80 80 80 00 00 00 00 xor 99.
    The xor covers bytes 2 to 17. Mode is 0x02, plus 0x01 for headless."""
    f = bytearray([0x66, 0x14, roll, pitch, thr, yaw, flags, 0x02, 0, 0,
                   0x80, 0x80, 0x80, 0x80, 0, 0, 0, 0, 0, 0x99])
    for b in f[2:18]:
        f[18] ^= b
    return bytes(f)


def telemetry(data):
    """Battery report from the drone, as text. '' if the packet is something else."""
    n = len(data)
    if n >= 15 and data[n - 15] == 0x66 and data[n - 14] == 0x0F and data[n - 1] == 0x99:
        return "battery %d%%" % data[n - 12]
    if n >= 10 and data[n - 10] == 0x66 and data[n - 9] != 0x0F:
        x = 0
        for b in data[n - 9:n - 1]:
            x ^= b
        if x == data[n - 1]:
            return "battery %.1f V" % (data[n - 9] / 10.0)
    return ""


IDLE = frame()


class Link:
    """Sends the current stick packet every 40 ms and listens to the drone."""

    def __init__(self, ip, control_port=CONTROL_PORT, idle=IDLE):
        self.ip = ip
        self.lock = threading.Lock()
        self.packet = idle
        self.sending = True
        self.running = True
        self.sent = 0
        self.send_errors = 0
        self.video_packets = 0
        self.status = None
        self.events = []
        self.last_reply = None
        self.battery = ""
        self.ctl = self._sock(control_port)
        self.vid = self._sock(VIDEO_PORT)
        self.threads = [threading.Thread(target=self._send_loop, daemon=True),
                        threading.Thread(target=self._video_loop, daemon=True)]
        for t in self.threads:
            t.start()

    @staticmethod
    def _sock(port):
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            s.bind(("", port))
        except OSError as e:
            add("Could not bind local port %d (%s). Using a free port." % (port, e))
            s.bind(("", 0))
        s.settimeout(0.02)
        return s

    def set(self, packet):
        with self.lock:
            self.packet = packet

    def _event(self, text):
        with self.lock:
            if len(self.events) < 200:
                self.events.append("%s  %s" % (time.strftime("%H:%M:%S"), text))

    def _send_loop(self):
        nxt = time.time()
        while self.running:
            with self.lock:
                packet, sending = self.packet, self.sending
            if sending:
                try:
                    for _ in range(COPIES):
                        self.ctl.sendto(packet, (self.ip, DRONE_PORT))
                        self.sent += 1
                except OSError:
                    self.send_errors += 1
            # Anything the drone says back on the control port is worth keeping.
            try:
                data, src = self.ctl.recvfrom(2048)
                if src[0] == self.ip and data != self.last_reply:
                    self.last_reply = data
                    info = telemetry(data)
                    if info:
                        self.battery = info
                    self._event("drone -> control port, from %d: %s  %s" % (src[1], hexs(data[:48]), info))
            except OSError:
                pass
            nxt += PERIOD
            delay = nxt - time.time()
            if delay > 0:
                time.sleep(delay)
            else:
                nxt = time.time()

    def _video_loop(self):
        # The stock apps start the video before they send stick packets.
        last_start = 0.0
        last_packet = 0.0
        while self.running:
            now = time.time()
            if now - last_packet > 1.0 and now - last_start > 1.0:
                try:
                    self.vid.sendto(VIDEO_START, (self.ip, DRONE_PORT))
                except OSError:
                    pass
                last_start = now
            try:
                data, src = self.vid.recvfrom(65535)
            except OSError:
                continue
            if src[0] != self.ip or len(data) < 4:
                continue
            last_packet = time.time()
            self.video_packets += 1
            if data[3] != self.status:
                self.status = data[3]
                self._event("video status byte is now 0x%02x" % data[3])

    def take_events(self):
        with self.lock:
            out, self.events = self.events, []
        return out

    def close(self):
        self.running = False
        for t in self.threads:
            t.join(timeout=1.0)
        try:
            self.vid.sendto(VIDEO_STOP, (self.ip, DRONE_PORT))
        except OSError:
            pass
        self.ctl.close()
        self.vid.close()


# ------------------------------------------------------------------ timing and keys
def hold(seconds, watch_keys=True):
    """Wait. A key press raises Abort."""
    end = time.time() + seconds
    while True:
        left = end - time.time()
        if left <= 0:
            return
        if not watch_keys:
            time.sleep(min(left, 0.05))
            continue
        ready, _, _ = select.select([sys.stdin], [], [], min(left, 0.02))
        if ready:
            os.read(sys.stdin.fileno(), 64)
            raise Abort()


class RawKeys:
    """Read single key presses while a test runs."""

    def __enter__(self):
        self.fd = sys.stdin.fileno()
        self.old = termios.tcgetattr(self.fd)
        tty.setcbreak(self.fd)
        return self

    def __exit__(self, *exc):
        termios.tcflush(self.fd, termios.TCIFLUSH)
        termios.tcsetattr(self.fd, termios.TCSADRAIN, self.old)
        return False


def ask(question):
    answer = input(question + " ").strip()
    note("Q: %s" % question)
    note("A: %s" % answer)
    save()
    return answer


def yes(question):
    while True:
        a = ask(question + " [y/n]").lower()
        if a.startswith("y"):
            return True
        if a.startswith("n"):
            return False


# ------------------------------------------------------------------ motor stops
STOP_METHODS = [
    ("stop", "emergency stop flag 0x02", frame(flags=F_STOP), 1.0),
    ("land", "land flag 0x80", frame(flags=F_LAND), 1.5),
    ("throttle", "throttle stick fully down", frame(thr=0x00), 3.0),
]


def send_stop(link, method):
    for name, text, packet, seconds in STOP_METHODS:
        if name == method:
            note("  send %.1f s: %s  (%s)" % (seconds, hexs(packet), text))
            link.set(packet)
            hold(seconds, watch_keys=False)
    link.set(IDLE)


def panic(link):
    """Try every way to stop the motors, one after the other."""
    for name, _, _, _ in STOP_METHODS:
        send_stop(link, name)


def run_test(link, title, steps, stop_method):
    """steps: list of (seconds, packet, text). Then stop. Returns False if a key stopped it."""
    add("")
    add("=== " + title + " ===")
    for seconds, packet, text in steps:
        add("  will send %.1f s: %s  (%s)" % (seconds, hexs(packet), text))
    if stop_method:
        add("  then stop the motors (%s)" % stop_method)
    a = input("Press Enter to run it.  s = skip   q = quit : ").strip().lower()
    if a.startswith("q"):
        raise KeyboardInterrupt()
    if a.startswith("s"):
        add("  skipped")
        return None
    link.take_events()
    ok = True
    try:
        with RawKeys():
            print("  running... press any key to stop the motors", flush=True)
            for seconds, packet, text in steps:
                link.set(packet)
                hold(seconds)
            link.set(IDLE)
    except Abort:
        ok = False
        add("  STOPPED by key press. Sending every stop command.")
        panic(link)
    else:
        if stop_method:
            send_stop(link, stop_method)
    finally:
        link.set(IDLE)
    for e in link.take_events()[:15]:
        add("  seen: " + e)
    save()
    return ok


def find_stop_method(link):
    """Called right after the first motor start. Finds a stop command that works."""
    for name, text, _, _ in STOP_METHODS:
        note("Trying to stop the motors with: " + text)
        send_stop(link, name)
        if yes("Sent '%s'. Are the motors stopped now?" % text):
            add("Stop method that works: " + name)
            return name
    return None


def stick_tests():
    hi, lo = 0xC0, 0x40
    return [
        ("Throttle up", frame(thr=hi), "all four motors speed up"),
        ("Throttle down", frame(thr=lo), "all four motors slow down"),
        ("Pitch forward", frame(pitch=hi), "the two BACK motors speed up, the nose tips down"),
        ("Pitch backward", frame(pitch=lo), "the two FRONT motors speed up, the nose tips up"),
        ("Roll right", frame(roll=hi), "the two LEFT motors speed up, the drone tips right"),
        ("Roll left", frame(roll=lo), "the two RIGHT motors speed up, the drone tips left"),
        ("Yaw right", frame(yaw=hi), "the drone tries to turn clockwise, seen from above"),
        ("Yaw left", frame(yaw=lo), "the drone tries to turn anticlockwise, seen from above"),
    ]


def main():
    ap = argparse.ArgumentParser(description="Test the X80 drone's flight controls. STARTS THE MOTORS.")
    ap.add_argument("--target", default="192.168.28.1", help="drone IP address")
    args = ap.parse_args()

    if not sys.stdin.isatty():
        print("Run this in a terminal. It needs the keyboard to stop the motors.")
        return 1

    add("=== DRONE CONTROL TEST REPORT ===")
    add("Time: " + time.strftime("%Y-%m-%d %H:%M:%S"))
    add("Drone address: " + args.target)

    probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        probe.connect((args.target, DRONE_PORT))
        my_ip = probe.getsockname()[0]
    except OSError:
        my_ip = ""
    finally:
        probe.close()
    add("My address: " + my_ip)
    if my_ip.rsplit(".", 1)[0] != args.target.rsplit(".", 1)[0]:
        add("STOP: this PC is not on the drone's network. Join the drone WiFi first.")
        save()
        return 1

    print("""
THIS TEST STARTS THE MOTORS.
  1. Take the propellers off, or fix the drone down so it cannot move.
  2. Keep hands, hair and cables away from the propellers.
  3. Close the stock app on every phone that is joined to the drone.
  4. Keep a hand near the drone's power switch.
During a test, any key stops the motors. Ctrl+C stops the motors and quits.
""")
    if input("Type YES when the drone is secured: ").strip().upper() != "YES":
        add("Stopped by user before any test.")
        save()
        return 1

    link = Link(args.target)
    stop_method = "stop"
    try:
        # ---- 1. link
        add("")
        add("=== 1. Link ===")
        add("Sending the idle packet every 70 ms: " + hexs(IDLE))
        hold(2.0, watch_keys=False)
        add("  stick packets sent: %d, send errors: %d, video packets received: %d"
            % (link.sent, link.send_errors, link.video_packets))
        for e in link.take_events()[:15]:
            add("  seen: " + e)
        add("  drone battery report: " + (link.battery or "none received"))
        ask("Did anything change on the drone, such as its lights? Describe it, or type 'no':")
        if yes("Are the motors still off?") is False:
            add("Motors run on the idle packet. Sending every stop command.")
            panic(link)
            ask("What are the motors doing now?")

        # ---- 2. calibrate
        if run_test(link, "2. Gyro calibration (motors should stay off)",
                    [(1.0, frame(flags=F_CALIBRATE), "calibrate flag 0x04")], None) is not None:
            ask("What did the drone do? Lights that flash mean it worked:")

        # ---- 3. motor start and stop
        started = False
        r = run_test(link, "3. Takeoff flag (motors should start)",
                     [(1.0, frame(flags=F_TAKEOFF), "takeoff flag 0x01"),
                      (1.5, IDLE, "idle")], None)
        if r is not None:
            if yes("Are the motors running now?"):
                started = True
                start_packets = [(1.0, frame(flags=F_TAKEOFF), "takeoff flag 0x01"), (1.0, IDLE, "idle")]
                stop_method = find_stop_method(link)
            elif yes("Did the motors run for a moment and then stop by themselves?"):
                started = True
                start_packets = [(1.0, frame(flags=F_TAKEOFF), "takeoff flag 0x01"), (1.0, IDLE, "idle")]
                ask("How long did they run, about?")
        if not started:
            r = run_test(link, "3b. Other way to start: throttle stick up, no flag",
                         [(2.0, frame(thr=0xBF), "throttle 0xBF"), (1.0, IDLE, "idle")], None)
            if r is not None and yes("Are the motors running now?"):
                started = True
                start_packets = [(2.0, frame(thr=0xBF), "throttle 0xBF"), (1.0, IDLE, "idle")]
                stop_method = find_stop_method(link)
        if not started:
            add("")
            add("The motors did not start with either method. Stopping here.")
            return 0
        if stop_method is None:
            link.sending = False
            add("")
            add("NO STOP COMMAND WORKED. All packets are now off. Switch the drone off by hand.")
            ask("Did the motors stop when the packets stopped? Describe what happened:")
            return 0

        # ---- 4. land flag
        if stop_method != "land":
            r = run_test(link, "4. Land flag", start_packets + [(1.5, frame(flags=F_LAND), "land flag 0x80")],
                         None)
            if r is not None:
                if not yes("Are the motors stopped now?"):
                    send_stop(link, stop_method)
                    add("Land flag did not stop the motors.")
                else:
                    ask("Did they stop at once, or slow down first?")

        # ---- 5. sticks
        n = 5
        for name, packet, expect in stick_tests():
            r = run_test(link, "%d. %s" % (n, name), start_packets + [(1.5, packet, name.lower())], stop_method)
            n += 1
            if r is None:
                continue
            print("  Expected: " + expect)
            ask("What happened?  m = as expected   o = the opposite   n = no change   or describe it:")

        add("")
        add("All tests done.")
        return 0
    finally:
        try:
            if link.sending:
                panic(link)
        except BaseException:
            pass
        link.close()
        add("")
        add("Stick packets sent: %d, send errors: %d, video packets received: %d"
            % (link.sent, link.send_errors, link.video_packets))
        add("Last battery report: " + (link.battery or "none received"))
        add("=== END OF REPORT ===")
        save()
        print("\nReport saved to: " + REPORT)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        print("\nStopped by user. Stop commands were sent.")
        sys.exit(1)
