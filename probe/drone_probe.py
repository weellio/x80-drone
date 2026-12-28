#!/usr/bin/env python3
"""drone_probe.py

Finds out how a WiFi toy drone talks, so a new app can be written for it.
Run on a Linux (or Windows or Mac) PC that is joined to the drone's WiFi network.
It only looks and says hello. It never sends takeoff or stick commands.
Needs Python 3.7 or newer. Needs no extra packages and no root.
Result: drone_probe_report.txt next to this script.
"""

import argparse
import asyncio
import datetime
import glob
import os
import platform
import re
import select
import socket
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
REPORT = os.path.join(HERE, "drone_probe_report.txt")
LINES = []

COMMON_TCP = [21, 22, 23, 53, 80, 81, 443, 554, 1234, 1935, 2000, 2001, 3333, 4646, 5000,
              5001, 5555, 5600, 6666, 7000, 7060, 7070, 7080, 7099, 7777, 8000, 8001, 8060,
              8080, 8081, 8088, 8090, 8554, 8800, 8801, 8888, 8889, 8890, 8895, 9000, 9060,
              9090, 10000, 12345, 19798, 20000, 23456, 40000, 50000, 60000]
LISTEN_UDP = [1234, 5000, 5555, 5600, 6666, 7070, 7099, 8000, 8080, 8800, 8801, 8888, 8889,
              8890, 8895, 9000, 10000, 19798, 40000, 50000]
PROBE_UDP = [1234, 2000, 2001, 3333, 4646, 5000, 5010, 5555, 5600, 6000, 6666, 7070, 7080,
             7099, 7777, 8000, 8001, 8080, 8090, 8800, 8801, 8888, 8889, 8890, 8895, 9000,
             9090, 10000, 12345, 19798, 20000, 23456, 25000, 40000, 50000, 60000]
RTSP_PATHS = ["/", "/webcam", "/0", "/1", "/live", "/stream", "/video", "/11",
              "/live/ch00_0", "/cam1/h264", "/h264"]
HELLOS = [
    ("one zero byte", b"\x00"),
    ("ef 00 04 00", b"\xef\x00\x04\x00"),
    ("01 01", b"\x01\x01"),
    ("63 63 01 00..", b"\x63\x63\x01\x00\x00\x00\x00"),
    ("lewei_cmd", b"lewei_cmd" + b"\x00" * 37),
    ("42 76", b"\x42\x76"),
    ("28", b"\x28"),
]


def add(text=""):
    LINES.append(str(text))
    print(text, flush=True)


def save():
    with open(REPORT, "w", encoding="utf-8") as f:
        f.write("\n".join(LINES) + "\n")


def run(cmd, timeout=8):
    """Run a command. Return its text output, or '' if it is missing or fails."""
    try:
        r = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                           timeout=timeout, universal_newlines=True)
        return r.stdout or ""
    except Exception:
        return ""


def fmt(data):
    if not data:
        return "(no data)"
    part = data[:200]
    hexs = " ".join("%02x" % b for b in part)
    asc = "".join(chr(b) if 32 <= b < 127 else "." for b in part)
    return "len=%d\n      hex  : %s\n      ascii: %s" % (len(data), hexs, asc)


# ------------------------------------------------------------------ WiFi facts
def wifi_facts():
    """Return (ssid, my_ip, gateway) for the WiFi link. Empty strings when unknown."""
    ssid = my_ip = gw = ""
    if platform.system() != "Linux":
        add("Not Linux: WiFi details skipped. Use --target if the address is wrong.")
        return ssid, my_ip, gw

    ifaces = [os.path.basename(os.path.dirname(p)) for p in glob.glob("/sys/class/net/*/wireless")]
    if not ifaces:
        add("No WiFi adapter found.")
        return ssid, my_ip, gw

    iface = ifaces[0]
    for cand in ifaces:
        if re.search(r"inet \d", run(["ip", "-4", "addr", "show", "dev", cand])):
            iface = cand
            break
    add("Adapter       : %s" % iface)

    link = run(["iw", "dev", iface, "link"])
    for line in link.splitlines():
        s = line.strip()
        if s.startswith(("Connected to", "SSID:", "freq:", "signal:")):
            add("  " + s)
        m = re.match(r"SSID:\s*(.+)", s)
        if m:
            ssid = m.group(1).strip()
    if not ssid:
        ssid = run(["iwgetid", "-r"]).strip()
    if not ssid:
        for line in run(["nmcli", "-t", "-f", "active,ssid", "dev", "wifi"]).splitlines():
            if line.startswith("yes:"):
                ssid = line[4:].strip()
    add("SSID          : %s" % ssid)

    addr = run(["ip", "-4", "addr", "show", "dev", iface])
    m = re.search(r"inet (\d+\.\d+\.\d+\.\d+)/(\d+)", addr)
    if m:
        my_ip = m.group(1)
        add("My IP         : %s/%s" % (m.group(1), m.group(2)))
    m = re.search(r"default via (\d+\.\d+\.\d+\.\d+)", run(["ip", "route", "show", "default", "dev", iface]))
    if m:
        gw = m.group(1)
    add("Gateway       : %s" % gw)
    return ssid, my_ip, gw


# ------------------------------------------------------------------ TCP
async def tcp_check(ip, port, timeout, sem):
    async with sem:
        try:
            _, w = await asyncio.wait_for(asyncio.open_connection(ip, port), timeout)
        except Exception:
            return None
        try:
            w.close()
        except Exception:
            pass
        return port


async def tcp_scan(ip, ports, timeout, workers=200, progress=False):
    sem = asyncio.Semaphore(workers)
    found = []
    ports = list(ports)
    for i in range(0, len(ports), 5000):
        chunk = ports[i:i + 5000]
        res = await asyncio.gather(*[tcp_check(ip, p, timeout, sem) for p in chunk])
        found += [p for p in res if p]
        if progress:
            print("  ...port %d" % chunk[-1], flush=True)
    return found


def tcp_exchange(ip, port, send, wait):
    """Connect, send optional bytes, return up to 4096 bytes read. None if connect fails."""
    try:
        s = socket.create_connection((ip, port), timeout=1.5)
    except Exception:
        return None
    data = b""
    try:
        s.settimeout(wait)
        if send:
            s.sendall(send)
        while len(data) < 4096:
            chunk = s.recv(4096 - len(data))
            if not chunk:
                break
            data += chunk
    except Exception:
        pass
    finally:
        try:
            s.close()
        except Exception:
            pass
    return data


# ------------------------------------------------------------------ UDP
def udp_listen(seconds):
    socks = {}
    for p in LISTEN_UDP:
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            s.bind(("", p))
            s.setblocking(False)
            socks[s] = p
        except Exception:
            pass
    heard = 0
    end = time.time() + seconds
    while time.time() < end and socks:
        ready, _, _ = select.select(list(socks), [], [], 0.2)
        for s in ready:
            try:
                data, src = s.recvfrom(65535)
            except Exception:
                continue
            if heard < 20:
                add("  heard on my UDP port %d from %s:%d  %s" % (socks[s], src[0], src[1], fmt(data)))
            heard += 1
    for s in socks:
        s.close()
    add("  packets heard: %d" % heard)


def udp_port_closed(ip, port):
    """True when the drone answers 'port closed' to one zero byte."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect((ip, port))
        s.settimeout(0.2)
        s.send(b"\x00")
        try:
            s.recv(2048)
        except socket.timeout:
            return False
        s.send(b"\x00")
        s.recv(2048)
        return False
    except (ConnectionRefusedError, ConnectionResetError):
        return True
    except Exception:
        return False
    finally:
        s.close()


def udp_hello(ip, port):
    if udp_port_closed(ip, port):
        add("[UDP %d] closed" % port)
        return
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    replies = 0
    closed = False
    try:
        s.bind(("", 0))
        s.settimeout(0.05)
        for name, data in HELLOS:
            try:
                s.sendto(data, (ip, port))
            except Exception:
                pass
            end = time.time() + 0.22
            while time.time() < end:
                try:
                    got, src = s.recvfrom(65535)
                except socket.timeout:
                    continue
                except (ConnectionRefusedError, ConnectionResetError):
                    closed = True
                    break
                except Exception:
                    break
                replies += 1
                if replies <= 4:
                    add("[UDP %d] reply after '%s' from %s:%d  %s" % (port, name, src[0], src[1], fmt(got)))
            if closed:
                break
    finally:
        s.close()
    if replies > 4:
        add("[UDP %d] total replies: %d" % (port, replies))
    elif replies == 0 and closed:
        add("[UDP %d] closed" % port)
    elif replies == 0:
        add("[UDP %d] no reply (open or silent)" % port)


# ------------------------------------------------------------------ main
def main():
    ap = argparse.ArgumentParser(description="Probe a WiFi toy drone. Sends no flight commands.")
    ap.add_argument("--target", default="", help="drone IP address, if auto-detect is wrong")
    ap.add_argument("--app-name", default="", help="stock app name from the printed card")
    ap.add_argument("--yes", action="store_true", help="do not ask questions")
    ap.add_argument("--quick", action="store_true", help="skip the full TCP port sweep")
    args = ap.parse_args()

    add("=== DRONE PROBE REPORT ===")
    add("Time: " + datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S"))
    add("System: %s %s, Python %s" % (platform.system(), platform.release(), platform.python_version()))

    app = args.app_name
    if not app and not args.yes:
        app = input("Type the stock app name from the printed card (or press Enter to skip): ").strip()
    add("Stock app name (typed by user): " + app)

    add("")
    add("--- 1. WiFi link ---")
    ssid, my_ip, gw = wifi_facts()
    target = args.target or gw
    if not target and my_ip:
        target = re.sub(r"\.\d+$", ".1", my_ip)
    if not target:
        add("STOP: no drone address found. Join the drone WiFi first, then run this again.")
        save()
        return 1
    add("Drone address used for the probe: " + target)

    if not args.yes:
        print("\nWiFi network: '%s'   Drone address: %s" % (ssid, target))
        if not input("Is this the drone WiFi network? Type Y to go on: ").strip().lower().startswith("y"):
            add("Stopped by user: wrong network.")
            save()
            return 1

    add("")
    add("--- 2. Ping and hardware address ---")
    if platform.system() == "Windows":
        ping = run(["ping", "-n", "3", "-w", "1000", target], timeout=15)
    else:
        ping = run(["ping", "-c", "3", "-W", "1", target], timeout=15)
    for line in ping.splitlines():
        if re.search(r"ttl=|loss|Lost|rtt|Average|nreachable|timed out", line, re.I):
            add(line.strip())
    if platform.system() == "Linux":
        for line in run(["ip", "neigh", "show", target]).splitlines():
            add("Neighbour: " + line.strip())
    else:
        for line in run(["arp", "-a"]).splitlines():
            if re.search(re.escape(target) + r"\s", line):
                add("ARP: " + line.strip())

    add("")
    add("--- 3. Listening 5 seconds for packets the drone sends by itself ---")
    udp_listen(5)

    add("")
    add("--- 4. TCP ports ---")
    loop = asyncio.new_event_loop()
    asyncio.set_event_loop(loop)
    opened = set(loop.run_until_complete(tcp_scan(target, COMMON_TCP, 1.5)))
    add("Common ports open: " + ", ".join(str(p) for p in sorted(opened)))
    if not args.quick:
        print("Full sweep of all 65535 TCP ports. This takes 1 to 4 minutes...", flush=True)
        opened |= set(loop.run_until_complete(tcp_scan(target, range(1, 65536), 0.5, progress=True)))
        add("All TCP ports open: " + ", ".join(str(p) for p in sorted(opened)))
    else:
        add("(Quick mode: full sweep skipped)")
    loop.close()
    opened = sorted(opened)
    if not opened:
        add("No open TCP ports found.")
    save()

    add("")
    add("--- 5. What each open TCP port says ---")
    for p in opened:
        add("[TCP %d]" % p)
        r = tcp_exchange(target, p, None, 1.5)
        if r is None:
            add("  connect failed on second try")
            continue
        add("  says on connect: " + fmt(r))
        r = tcp_exchange(target, p, ("GET / HTTP/1.0\r\nHost: %s\r\n\r\n" % target).encode(), 1.5)
        if r is not None:
            add("  answer to HTTP GET: " + fmt(r))
        r = tcp_exchange(target, p, ("OPTIONS rtsp://%s:%d/ RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: probe\r\n\r\n"
                                     % (target, p)).encode(), 1.5)
        if r:
            add("  answer to RTSP OPTIONS: " + fmt(r))
        if r and r.startswith(b"RTSP/"):
            for path in RTSP_PATHS:
                d = tcp_exchange(target, p, ("DESCRIBE rtsp://%s:%d%s RTSP/1.0\r\nCSeq: 2\r\n"
                                             "Accept: application/sdp\r\nUser-Agent: probe\r\n\r\n"
                                             % (target, p, path)).encode(), 1.5)
                if d:
                    txt = d.decode("ascii", "replace")
                    first = txt.split("\r\n")[0]
                    add("  RTSP DESCRIBE %s -> %s" % (path, first))
                    if " 200 " in first:
                        add("    " + txt.replace("\r\n", "\n    "))
        save()

    add("")
    add("--- 6. UDP hello packets (no flight commands) ---")
    for p in PROBE_UDP:
        udp_hello(target, p)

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
