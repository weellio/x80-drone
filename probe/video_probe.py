#!/usr/bin/env python3
"""video_probe.py

Step 2 probe for the X80 drone. Checks that the drone speaks the "XR872" UDP
protocol that other toy drones at 192.168.28.1 use.

It asks the drone for its firmware name, starts the video stream for a few
seconds, and saves two pictures. It never sends takeoff or stick commands,
so the motors stay off.

Run on a PC that is joined to the drone's WiFi network.
Needs Python 3.7 or newer. Needs no extra packages and no root.
Result: drone_video_report.txt and frame_*.jpg next to this script.
"""

import argparse
import os
import socket
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
REPORT = os.path.join(HERE, "drone_video_report.txt")
LINES = []

DRONE_PORT = 7080      # the drone takes every command on this port
VIDEO_PORT = 7070      # the drone sends video to this port on the PC
QUERY_PORT = 7060      # the stock apps send commands from this port

QUERIES = [
    ("firmware", 0x30),
    ("SSID", 0xA2),
    ("client flag", 0x32),
]


def add(text=""):
    LINES.append(str(text))
    print(text, flush=True)


def save():
    with open(REPORT, "w", encoding="utf-8") as f:
        f.write("\n".join(LINES) + "\n")


def hexs(data, limit=64):
    part = " ".join("%02x" % b for b in data[:limit])
    return part + (" ..." if len(data) > limit else "")


def ascii_of(data):
    return "".join(chr(b) if 32 <= b < 127 else "." for b in data)


def command(cmd, data):
    """Build 'CC 5A seq cmd len data... xor'. xor covers seq through the last data byte."""
    body = bytes([0x01, cmd, len(data) + 1]) + bytes(data)
    x = 0
    for b in body:
        x ^= b
    return b"\xcc\x5a" + body + bytes([x])


VIDEO_START = command(0x82, [0x36])   # cc 5a 01 82 02 36 b7
VIDEO_STOP = command(0x82, [0x37])    # cc 5a 01 82 02 37 b6


def bound_socket(port):
    """UDP socket on the given local port, or on any free port if that one is taken."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        s.bind(("", port))
    except OSError as e:
        add("  could not bind local port %d (%s). Using a free port." % (port, e))
        s.bind(("", 0))
    return s


def ask(ip):
    add("--- 1. Questions to the drone (UDP %d) ---" % DRONE_PORT)
    s = bound_socket(QUERY_PORT)
    s.settimeout(0.25)
    for name, cmd in QUERIES:
        packet = command(cmd, [0x01])
        got = 0
        for _ in range(3):
            try:
                s.sendto(packet, (ip, DRONE_PORT))
            except OSError as e:
                add("[%s] send failed: %s" % (name, e))
                break
            end = time.time() + 0.4
            while time.time() < end:
                try:
                    data, src = s.recvfrom(2048)
                except socket.timeout:
                    continue
                except OSError:
                    break
                if src[0] != ip:
                    continue
                got += 1
                add("[%s] sent %s" % (name, hexs(packet)))
                add("    reply from port %d, len=%d" % (src[1], len(data)))
                add("    hex  : " + hexs(data))
                add("    ascii: " + ascii_of(data[:64]))
            if got:
                break
        if not got:
            add("[%s] sent %s -> no reply" % (name, hexs(packet)))
    s.close()


def unscramble(packet):
    """Undo the one-byte XOR that some of these drones apply to each video packet."""
    n = len(packet)
    if n <= 8:
        return packet
    pos = ((packet[0] * packet[2] + 10) * 6666) % (n - 8) + 6
    if pos >= n:
        return packet
    out = bytearray(packet)
    out[pos] ^= 0xFF
    return bytes(out)


def jpeg_ok(data):
    """True, False, or None when Pillow is not installed."""
    try:
        import io
        from PIL import Image
    except Exception:
        return None
    try:
        img = Image.open(io.BytesIO(data))
        img.load()
        return True
    except Exception:
        return False


def jpeg_size(data):
    i = 2
    while i + 9 < len(data):
        if data[i] != 0xFF:
            i += 1
            continue
        marker = data[i + 1]
        if marker in (0xC0, 0xC1, 0xC2):
            return "%dx%d" % ((data[i + 7] << 8) | data[i + 8], (data[i + 5] << 8) | data[i + 6])
        if marker in (0xD8, 0x01) or 0xD0 <= marker <= 0xD7:
            i += 2
            continue
        i += 2 + ((data[i + 2] << 8) | data[i + 3])
    return "unknown size"


def video(ip, seconds):
    add("")
    add("--- 2. Video stream (drone sends to my UDP port %d) ---" % VIDEO_PORT)
    s = bound_socket(VIDEO_PORT)
    s.settimeout(0.25)
    add("Start command: " + hexs(VIDEO_START))
    packets = []
    try:
        s.sendto(VIDEO_START, (ip, DRONE_PORT))
        end = time.time() + seconds
        resend = time.time() + 1.0
        while time.time() < end:
            if not packets and time.time() > resend:
                s.sendto(VIDEO_START, (ip, DRONE_PORT))
                resend = time.time() + 1.0
            try:
                data, src = s.recvfrom(65535)
            except socket.timeout:
                continue
            except OSError:
                continue
            if src[0] == ip:
                packets.append((time.time(), src[1], data))
    finally:
        try:
            s.sendto(VIDEO_STOP, (ip, DRONE_PORT))
            add("Stop command : " + hexs(VIDEO_STOP))
        except OSError:
            pass
        s.close()

    add("Packets received: %d" % len(packets))
    if not packets:
        add("No video. The drone did not answer the start command.")
        return

    sizes = {}
    ports = set()
    flags = set()
    for _, port, data in packets:
        sizes[len(data)] = sizes.get(len(data), 0) + 1
        ports.add(port)
        if len(data) > 3:
            flags.add(data[3])
    top = sorted(sizes.items(), key=lambda kv: -kv[1])[:6]
    add("Sent from drone port(s): " + ", ".join(str(p) for p in sorted(ports)))
    add("Packet sizes (size x count): " + ", ".join("%d x %d" % kv for kv in top))
    add("Status byte values (byte 3): " + ", ".join("0x%02x" % f for f in sorted(flags)))
    for f in sorted(flags):
        add("  0x%02x -> model code %d, optical flow %s, remote photo %d, remote record %d"
            % (f, f >> 4, "yes" if f & 0x08 else "no", f & 1, (f >> 1) & 1))
    add("First packets:")
    for _, _, data in packets[:6]:
        add("  len=%d  %s" % (len(data), hexs(data, 24)))

    # Put the packets back together into pictures, two ways: as sent, and unscrambled.
    frames = {"plain": [], "unscrambled": []}
    for kind in frames:
        buf = None
        fid = last = -1
        for _, _, raw in packets:
            if len(raw) < 5:
                continue
            p = unscramble(raw) if kind == "unscrambled" else raw
            if p[2] == 1:
                buf, fid, last = bytearray(), p[0], 0
            if buf is None or p[0] != fid or p[2] != (last + 1) % 256:
                buf = None
                continue
            last = p[2]
            buf += p[4:]
            if p[1] == 1:
                if buf[:2] == b"\xff\xd8" and buf[-2:] == b"\xff\xd9":
                    frames[kind].append(bytes(buf))
                buf = None

    span = packets[-1][0] - packets[0][0]
    for kind, found in frames.items():
        add("")
        add("Pictures rebuilt (%s): %d" % (kind, len(found)))
        if not found:
            continue
        if span > 0:
            add("  about %.1f pictures per second" % (len(found) / span))
        pick = found[len(found) // 2]
        path = os.path.join(HERE, "frame_%s.jpg" % kind)
        with open(path, "wb") as f:
            f.write(pick)
        add("  saved %s (%d bytes, %s)" % (os.path.basename(path), len(pick), jpeg_size(pick)))
        checked = [jpeg_ok(x) for x in found[:20]]
        if checked[0] is None:
            add("  decode check skipped (Pillow is not installed). Open the picture to check it.")
        else:
            add("  decode check: %d of %d pictures decode without error"
                % (sum(1 for c in checked if c), len(checked)))


def main():
    ap = argparse.ArgumentParser(description="Check the X80 drone's video and command protocol. "
                                             "Sends no flight commands.")
    ap.add_argument("--target", default="192.168.28.1", help="drone IP address")
    ap.add_argument("--seconds", type=float, default=5.0, help="how long to record video")
    args = ap.parse_args()

    add("=== DRONE VIDEO PROBE REPORT ===")
    add("Time: " + time.strftime("%Y-%m-%d %H:%M:%S"))
    add("Drone address: " + args.target)
    add("")
    ask(args.target)
    save()
    video(args.target, args.seconds)
    add("")
    add("=== END OF REPORT ===")
    save()
    print("\nDone. Report saved to: " + REPORT)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        add("Stopped by user (Ctrl+C).")
        save()
        sys.exit(1)
