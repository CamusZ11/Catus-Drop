"""Best-effort AppKit updates. A slow window must never block the receiver."""
import json
import os
from pathlib import Path
import queue
import subprocess
import threading
import time


def install_panel(source, base):
    """Build on this Mac so the receiver can ship as source for both architectures."""
    import tempfile
    with tempfile.TemporaryDirectory(dir=base) as temp:
        output = Path(temp) / "CatusDropProgress"
        subprocess.run(["/usr/bin/xcrun", "swiftc", "-swift-version", "5",
                        str(source / "Progress.swift"), "-o", str(output)], check=True)
        output.chmod(0o700)
        output.replace(base / output.name)


class Panel:
    def __init__(self, executable):
        self.executable = executable
        self.events = queue.Queue(maxsize=4096)
        self.thread = None

    def send(self, event):
        try:
            if self.thread is None or not self.thread.is_alive():
                if not self.executable.is_file():
                    return
                self.thread = threading.Thread(target=self._write, daemon=True)
                self.thread.start()
            self.events.put_nowait(event)
        except (queue.Full, OSError, RuntimeError):
            pass

    def _write(self):
        process = None
        while True:
            try:
                event = self.events.get(timeout=120 if process else None)
            except queue.Empty:
                # Release AppKit resources between sessions, even if the receiver stays up.
                try:
                    process.stdin.close()
                    process.wait(timeout=3)
                except (OSError, subprocess.TimeoutExpired):
                    process.terminate()
                process = None
                continue
            line = (json.dumps(event, ensure_ascii=True) + "\n").encode()
            for _ in range(2):
                try:
                    if process is None or process.poll() is not None:
                        process = subprocess.Popen([str(self.executable)], stdin=subprocess.PIPE,
                                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                    process.stdin.write(line)
                    process.stdin.flush()
                    break
                except OSError:
                    if process is not None:
                        if process.poll() is None:
                            process.terminate()
                        process = None
                    time.sleep(0.4)


panel = Panel(Path(__file__).with_name("CatusDropProgress"))


class Transfer:
    def __init__(self, name, total, offset, notify=None):
        self.name = name
        self.total = total
        self.received = self.previous = offset
        self.notify = notify or panel.send
        self.last = time.monotonic()
        self.rate = 0
        self.finished = False

    def _send(self, state, **extra):
        self.notify(dict(state=state, name=self.name, received=self.received,
                         total=self.total, rate=round(self.rate), **extra))

    def __enter__(self):
        self._send("receiving")
        return self

    def update(self, received):
        self.received = received
        now = time.monotonic()
        interval = now - self.last
        if interval < 0.20 or received == self.total:
            return
        sample = (received - self.previous) / interval
        self.rate = sample if not self.rate else self.rate * 0.6 + sample * 0.4
        self.previous, self.last = received, now
        self._send("receiving")

    def verifying(self):
        self._send("verifying")

    def saved(self, path):
        self.finished = True
        self._send("saved", path=os.fspath(path))

    def invalid(self):
        self.finished = True
        self._send("invalid")

    def __exit__(self, *exc):
        if not self.finished:
            self._send("interrupted")
