"""Temporary, locally paired Wi-Fi Direct connection. Never start tethering."""
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import socket
import subprocess
import time

BASE = Path.home() / "Library/Application Support/CatusDrop"
HOME = BASE / "direct-home.json"
MARK = BASE / "reconnect"
GO = "192.168.49.1"
NET = ipaddress.ip_network(GO + "/24", strict=False)
NAME = re.compile(r"DIRECT-CT-[a-f0-9]{8}")
now = time.monotonic


def command(tool, *args, data=None, timeout=5):
    try:
        result = subprocess.run(["/usr/sbin/" + tool, *args], input=data,
                                capture_output=True, timeout=timeout)
        if result.returncode == 0:
            return result.stdout.decode(errors="replace").rstrip("\n")
    except (OSError, subprocess.TimeoutExpired):
        pass
    return ""


def fingerprint(text):
    return hashlib.sha256(text.encode()).hexdigest()


def router():
    gw = command("ipconfig", "getoption", "en0", "router")
    if not re.fullmatch(r"[0-9.]+", gw):
        return None
    local = address()
    if not local or not local.is_private:
        return None
    return fingerprint(gw + " " + str(local))


def saved():
    return [line[1:] for line in command("networksetup", "-listpreferredwirelessnetworks", "en0")
            .splitlines()[1:] if line.startswith("\t")]


def enroll(ssid):
    gateway = router()
    if not gateway or ssid not in saved() or ssid.startswith("DIRECT-"):
        raise ValueError("Join the saved home Wi-Fi on both devices first")
    HOME.write_text(json.dumps(dict(ssid=fingerprint(ssid), router=gateway)))


def home(check=True):
    if HOME.is_file():
        settings = json.loads(HOME.read_text())
        if not check or settings["router"] == router():
            return next((s for s in saved() if fingerprint(s) == settings["ssid"]), None)


def address():
    try:
        return ipaddress.ip_address(command("ipconfig", "getifaddr", "en0"))
    except ValueError:
        return None


def restore():
    if not MARK.is_file():
        return
    temp = MARK.read_text()
    if not NAME.fullmatch(temp):
        return
    original = home(False)
    if temp in saved():
        command("networksetup", "-removepreferredwirelessnetwork", "en0", temp)
    for attempt in range(32):
        ip = address()
        if ip and ip not in NET and not ip.is_link_local:
            if home() or (attempt > 5 and router()):
                MARK.unlink(missing_ok=True)
                return
        elif original and attempt in (2, 9, 20):
            command("networksetup", "-setairportnetwork", "en0", original, timeout=16)
        time.sleep(.45)


def prepare(meta):
    ssid, password = meta.get("ssid"), meta.get("password")
    port, count = meta.get("port"), meta.get("count")
    if (type(ssid) is not str or not NAME.fullmatch(ssid)
            or type(password) is not str or not re.fullmatch(r"[0-9a-f]{32}", password)
            or type(port) is not int or not 1024 <= port <= 65535
            or type(count) is not int or not 1 <= count <= 1000
            or MARK.exists() or not home() or ssid in saved()):
        return None
    return ssid, password, port, count


def run(request, context, token, receive):
    ssid, password, port, count = request
    start = now()
    MARK.write_text(ssid)
    try:
        # Read the temporary passphrase from stdin. It never enters the command line.
        command("networksetup", "-setairportnetwork", "en0", ssid, "-",
                data=(password + "\n").encode(), timeout=15)
        while now() - start < 18:
            ip = address()
            if ip and ip in NET:
                break
            time.sleep(.15)
        else:
            return
        print("Direct connected %.2fs" % (now()-start), flush=True)
        for _ in range(count):
            before = now()
            with socket.create_connection((GO, port), timeout=6, source_address=(str(ip), 0)) as raw:
                raw.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                with context.wrap_socket(raw, server_side=True) as tls:
                    if receive(tls, token) is not True:
                        return
            print("Direct saved %.2fs, batch %.2fs" % (now()-before, now()-start), flush=True)
    finally:
        restore()
        print("Direct restore %s %.2fs" % (not MARK.exists(), now()-start), flush=True)
