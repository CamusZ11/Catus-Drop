"""Single paired phone, Wi-Fi only. Files become visible after verification."""
import direct
from drop_progress import Transfer
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import ssl
import struct
import subprocess
import time

BASE = Path.home() / "Library/Application Support/CatusDrop"
DEST = Path.home() / "Movies/Videos"
PICTURES = Path.home() / "Pictures"
IMAGE = {".jpg", ".jpeg", ".jpe", ".jfif", ".png", ".gif", ".webp", ".bmp", ".heic", ".heif",
         ".avif", ".tif", ".tiff", ".dng", ".jxl", ".hif", ".apng"}
STAGING = BASE / "pending"
PORT = 49623
VIDEO = {".mp4", ".mov", ".m4v", ".avi", ".3gp", ".3g2", ".mkv", ".webm",
         ".ts", ".mts", ".m2ts", ".flv", ".wmv", ".mpeg", ".mpg", ".vob", ".ogv"}
BLOCK = 256 * 1024


def reply(sock, **values):
    body = json.dumps(values, ensure_ascii=False).encode()
    sock.sendall(struct.pack(">I", len(body)) + body)


def publish(part, name, digest, destination):
    source = Path(name)
    for index in range(10000):
        candidate = destination / (name if index == 0 else f"{source.stem} ({index}){source.suffix}")
        try:
            # A hard link creates the final name atomically without replacing another file.
            os.link(part, candidate)
        except FileExistsError:
            if candidate.is_symlink() or not candidate.is_file() or candidate.stat().st_size != part.stat().st_size:
                continue
            with candidate.open("rb") as existing:
                if hashlib.file_digest(existing, "sha256").digest() != digest:
                    continue
        part.unlink()
        return candidate.name
    raise FileExistsError("Too many collisions")


def receive(sock, token, allow_direct=False):
    sock.settimeout(8)
    with sock.makefile("rb") as stream:
        length, = struct.unpack(">I", stream.read(4))
        if length > 4096:
            return
        meta = json.loads(stream.read(length))
        if not isinstance(meta, dict) or not secrets.compare_digest(token, meta["token"]):
            return
        if allow_direct and meta.get("direct")==1:
            request = direct.prepare(meta)
            reply(sock, ready=request is not None)
            return request
        name, size = meta["name"], meta["size"]
        if (not isinstance(name, str) or not name or name.startswith(".") or any(c in name for c in "/\\:\0\r\n")
                or len(name.encode()) > 238 or Path(name).suffix.lower() not in (VIDEO | IMAGE)
                or type(size) is not int or size <= 0):
            reply(sock, error="图片、视频格式或文件名不支持")
            return
        destination = PICTURES if Path(name).suffix.lower() in IMAGE else DEST
        destination.mkdir(parents=True, exist_ok=True)
        key = hashlib.sha256(f"{name}\0{size}\0{meta['prefix']}".encode()).hexdigest()
        part = STAGING / (key + ".partial")
        offset = part.stat().st_size if part.exists() else 0
        if offset > size:
            part.unlink()
            offset = 0
        if shutil.disk_usage(destination).free < size - offset + 1024**3:
            reply(sock, error="Mac 剩余空间不足，请清理后重试")
            return
        sock.settimeout(90 if allow_direct else 18)
        with Transfer(name, size, offset) as progress:
            reply(sock, offset=offset)
            sha = hashlib.sha256()
            with part.open("a+b") as out:
                out.seek(0)
                while chunk := out.read(BLOCK):
                    sha.update(chunk)
                remaining = size - offset
                while remaining:
                    chunk = stream.read(min(BLOCK, remaining))
                    if not chunk:
                        return
                    out.write(chunk)
                    sha.update(chunk)
                    remaining -= len(chunk)
                    progress.update(size - remaining)
                progress.verifying()
                out.flush()
                os.fsync(out.fileno())
            expected = stream.read(32)
            if not expected:
                return
            if not secrets.compare_digest(sha.digest(), expected):
                part.unlink()
                progress.invalid()
                reply(sock, retry=True)
                return
            saved = publish(part, name, expected, destination)
            progress.saved(destination / saved)
            reply(sock, saved=saved)
            return True


def wifi():
    def config(field):
        return subprocess.check_output(
            ["/usr/sbin/ipconfig", field, "en0"], stderr=subprocess.DEVNULL, text=True).strip()
    try:
        address = config("getifaddr")
        mask = subprocess.check_output(
            ["/usr/sbin/ipconfig", "getoption", "en0", "subnet_mask"],
            stderr=subprocess.DEVNULL, text=True).strip()
        network = ipaddress.IPv4Interface(f"{address}/{mask}")
        return network if network.ip.is_private else None
    except (ValueError, subprocess.CalledProcessError):
        return None


def main():
    os.umask(0o077)
    STAGING.mkdir(exist_ok=True)
    token = (BASE / "device").read_text().strip()
    if len(token) < 48:
        raise ValueError("Missing pairing")
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(BASE / "cert.pem", BASE / "key.pem")
    while True:
        for part in STAGING.glob("*.partial"):
            if time.time() - part.stat().st_mtime > 7*86400:
                part.unlink(missing_ok=True)
        direct.restore()
        network = wifi()
        if network is None:
            time.sleep(10)
            continue
        with socket.socket() as server:
            server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            server.bind((str(network.ip), PORT))
            server.listen(6)
            server.settimeout(12)
            while True:
                try:
                    raw, peer = server.accept()
                except socket.timeout:
                    if network != wifi():
                        break
                    continue
                with raw:
                    if ipaddress.ip_address(peer[0]) not in network.network:
                        continue
                    raw.settimeout(6)
                    try:
                        with context.wrap_socket(raw, server_side=True) as sock:
                            request = receive(sock, token, allow_direct=True)
                        if isinstance(request, tuple):
                            direct.run(request, context, token, receive)
                            break
                    except (OSError, ValueError, KeyError, TypeError, struct.error):
                        continue


if __name__ == "__main__":
    main()
