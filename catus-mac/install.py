"""Install the signed-in user's receiver, then pair the verified APK over local ADB."""
from pathlib import Path
import json
import os
import ipaddress
import re
import direct
import plistlib
import secrets
import shutil
import subprocess
import sys

from receiver import BASE, DEST, PORT

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "catus-server"))
from pair import verify_app, device, APP, ADB

LABEL = "io.catusdrop.receiver"
PLIST = Path.home() / "Library/LaunchAgents" / (LABEL + ".plist")


def install():
    os.umask(0o077)
    BASE.mkdir(parents=True, exist_ok=True)
    DEST.mkdir(parents=True, exist_ok=True)
    if not (BASE / "device").exists():
        (BASE / "device").write_text(secrets.token_urlsafe(48))
    if not (BASE / "key.pem").exists():
        subprocess.run(["/usr/bin/openssl", "req", "-x509", "-newkey", "rsa:3072", "-nodes",
                        "-keyout", "key.pem", "-out", "cert.pem", "-subj", "/CN=Catus Mac",
                        "-days", "3650"], cwd=BASE, stderr=subprocess.DEVNULL, check=True)
    for name in ("direct.py", "receiver.py"):
        shutil.copyfile(ROOT / "catus-mac" / name, BASE / name)
    PLIST.parent.mkdir(parents=True, exist_ok=True)
    PLIST.write_bytes(plistlib.dumps({
        "Label": LABEL, "ProgramArguments": [sys.executable, str(BASE / "receiver.py")],
        "KeepAlive": True, "RunAtLoad": True, "ThrottleInterval": 10,
        "StandardErrorPath": str(BASE / "receiver.log"),
        "StandardOutPath": str(BASE / "receiver.log")
    }))
    domain = f"gui/{os.getuid()}"
    subprocess.run(["launchctl", "bootout", domain + "/" + LABEL], stderr=subprocess.DEVNULL)
    subprocess.run(["launchctl", "bootstrap", domain, str(PLIST)], check=True)


def pair():
    verify_app()
    hostname = subprocess.check_output(["scutil", "--get", "LocalHostName"], text=True).strip()
    address = subprocess.check_output(["ipconfig", "getifaddr", "en0"], text=True).strip()
    data = json.dumps({"host": hostname + ".local", "address": address, "port": PORT,
                       "token": (BASE / "device").read_text().strip(),
                       "cert": (BASE / "cert.pem").read_text()}).encode()
    cmd = ('run-as ' + APP + ' sh -c "umask 077 && mkdir -p files && '
           'cat > files/mac.tmp && mv files/mac.tmp files/mac.json"')
    subprocess.run(ADB + ["shell", "-T", cmd], input=data, timeout=15, check=True)
    if device("exec-out", "run-as", APP, "cat", "files/mac.json") != data:
        raise RuntimeError("Mac pairing verification failed")
    print("Mac pairing verified")
    try:
        status = device("shell", "cmd", "wifi", "status").decode(errors="replace")
        phone = device("shell", "ip", "-4", "-o", "addr", "show", "wlan0").decode()
    except subprocess.SubprocessError:
        print("Wi-Fi Direct not detected. Ordinary Wi-Fi transfer remains available.")
        return
    ssid = re.search(r'SSID: "([^"]+)"', status)
    from receiver import wifi
    lan = wifi()
    if ssid and lan and any(ipaddress.ip_address(x) in lan.network for x in re.findall(r"inet ([0-9.]+)/", phone)):
        try:
            direct.enroll(ssid[1])
            print("Direct transfer enabled on the current home network")
            return
        except ValueError:
            pass
    print("Direct transfer not enrolled. Ordinary Wi-Fi transfer remains available.")


if __name__ == "__main__":
    if sys.argv[1:] == ["--pair"]:
        pair()
    elif not sys.argv[1:]:
        install()
    else:
        sys.exit("Usage: python3 install.py [--pair]")
