import hashlib
import io
import json
from pathlib import Path
import socket
import struct
import tempfile
from unittest import TestCase, main
from unittest.mock import patch

import direct
import receiver
import drop_progress


class DirectTests(TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        self.meta = dict(direct=1, ssid="DIRECT-CT-012345ab", password="a"*32, port=40400, count=1)
        for mod, name, path in [(direct, "HOME", root/"config"), (direct, "MARK", root/"marker"),
                                (receiver, "STAGING", root/"pending"), (receiver, "PICTURES", root/"photos"), (receiver, "DEST", root/"videos")]:
            p = patch.object(mod, name, path)
            p.start()
            self.addCleanup(p.stop)
        receiver.STAGING.mkdir()
        self.events = []
        notifications = patch.object(drop_progress.panel, "send", side_effect=self.events.append)
        notifications.start()
        self.addCleanup(notifications.stop)

    def test_switch_only_at_home(self):
        with patch.object(direct, "router", return_value="local"), patch.object(direct, "saved", return_value=["Home"]):
            self.assertIsNone(direct.prepare(self.meta))
            direct.enroll("Home")
            for count in [1, 20, 100]:
                self.assertEqual(direct.prepare(dict(self.meta,count=count))[-1],count)
            for override in [dict(ssid="Home"),dict(ssid="-foo"),dict(password=""),dict(port=22),
                             dict(count=-1), dict(count=1001),dict(count=True)]:
                self.assertIsNone(direct.prepare(dict(self.meta, **override)))
            with patch.object(direct, "router", return_value="away"):
                self.assertIsNone(direct.prepare(self.meta))
            direct.MARK.write_text(self.meta["ssid"])
            self.assertIsNone(direct.prepare(self.meta))

    def test_restore_on_failed_connect(self):
        with patch.object(direct, "command", return_value="") as cmd, patch.object(direct, "home", return_value="Home"), \
             patch.object(direct, "address", side_effect=[direct.ipaddress.ip_address("192.168.49.20"),
                       direct.ipaddress.ip_address("192.0.2.20")]), \
             patch.object(socket, "create_connection", side_effect=TimeoutError):
            with self.assertRaises(TimeoutError):
                direct.run(("DIRECT-CT-012345ab", "a"*32, 34000, 1), None, None, None)
            self.assertFalse(direct.MARK.exists())
            self.assertNotIn("a"*32, cmd.call_args_list[0].args)

    def packet(self, meta, payload=b""):
        data=json.dumps(meta).encode()
        left,right=socket.socketpair()
        with left,right:
            left.sendall(struct.pack(">I",len(data))+data+payload)
            left.shutdown(socket.SHUT_WR)
            result=receiver.receive(right,"paired",True)
            right.shutdown(socket.SHUT_WR)
            return result,left.recv(4096)

    def test_unauthorized_does_not_switch(self):
        with patch.object(direct, "prepare") as prepare:
            self.assertEqual(self.packet(dict(self.meta,token="wrong")),(None,b""))
            prepare.assert_not_called()
            self.assertEqual(self.events, [])

    def test_receipt_requires_checksum_and_publish(self):
        data = b"12345678"
        meta = dict(name="sample.jpg", token="paired", size=len(data), prefix="sample")
        self.packet(meta, data + bytes(32))
        self.assertEqual([e["state"] for e in self.events], ["receiving", "verifying", "invalid"])
        self.assertFalse(any("path" in e for e in self.events))
        self.events.clear()
        with patch.object(receiver, "publish", side_effect=OSError("unavailable")):
            with self.assertRaises(OSError):
                self.packet(meta, data + hashlib.sha256(data).digest())
        self.assertEqual(self.events[-1]["state"], "interrupted")
        self.assertFalse(any("path" in e for e in self.events))

    def test_progress_and_resumed_offset(self):
        with patch("drop_progress.time.monotonic", side_effect=[1, 1.1, 1.25, 1.5]):
            with drop_progress.Transfer("movie.mov", 1000, 200) as progress:
                progress.update(240)
                progress.update(450)
                progress.update(700)
        self.assertEqual([e["received"] for e in self.events], [200, 450, 700, 700])
        self.assertEqual(self.events[1]["rate"], 1000)
        self.assertEqual(self.events[-1]["state"], "interrupted")
        self.assertFalse(any("path" in e for e in self.events))

    def test_photo_and_mixed_destinations(self):
        for name in ["photo.HEIC", "图.jpg", "screen.png", "test.webp", "a.avif", "clip.MP4"]:
            destination = receiver.DEST if name.endswith("MP4") else receiver.PICTURES
            meta = dict(name=name, token="paired", size=8, prefix="sample")
            data = b"12345678"
            self.packet(meta, data[:3])
            self.assertFalse((destination / name).exists())
            result, reply = self.packet(meta, data[3:] + hashlib.sha256(data).digest())
            self.assertTrue(result)
            self.assertIn(b'"offset": 3', reply)
            self.assertEqual((destination / name).read_bytes(), data)
        for bad in ["../other.jpg", ".hidden.png", "bad.jpg.sh", "sub/file.gif"]:
            self.assertFalse(self.packet(dict(name=bad, token="paired", size=8, prefix="sample"))[0])
        self.assertEqual(len(list(receiver.PICTURES.iterdir())), 5)
        self.assertEqual(len(list(receiver.DEST.iterdir())), 1)

    def test_resume_and_no_overwrite(self):
        meta=dict(name="video.mp4",token="paired",size=8,prefix="prefix")
        data=b"12345678"
        self.packet(meta,data[:3])
        self.assertFalse((receiver.DEST/"video.mp4").exists())
        result,reply=self.packet(meta,data[3:]+hashlib.sha256(data).digest())
        self.assertIn(b'"offset": 3',reply)
        self.assertTrue(result)
        self.assertEqual((receiver.DEST/"video.mp4").read_bytes(),data)
        for value in [data,b"abcdefgh"]:
            self.assertTrue(self.packet(meta,value+hashlib.sha256(value).digest())[0])
        self.assertEqual(len(list(receiver.DEST.iterdir())),2)
        self.assertEqual(self.events[1]["state"], "interrupted")
        self.assertEqual(self.events[2]["received"], 3)
        self.assertEqual(self.events[-1]["path"], str(receiver.DEST / "video (1).mp4"))
        self.assertNotIn("token", self.events[-1])


if __name__ == "__main__":
    main()
