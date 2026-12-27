"""Exercise the actual upload, worker and note writer with offline model responses."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from unittest import IsolatedAsyncioTestCase, main
from unittest.mock import Mock, patch
import uuid

from aiohttp.test_utils import TestClient, TestServer
from aiohttp import web


class TestInbox(IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.notes = Path(temp.name) / "notes"
        self.notes.mkdir()
        for name in ("pipeline.py", "server.py", "prompt.txt"):
            shutil.copy(Path(__file__).with_name(name), temp.name)
        with patch.dict(os.environ, NOTES_DIR=str(self.notes), OPENAI_API_KEY="offline", POLISH_MODEL="offline"), \
                patch.object(sys, "path", [temp.name, *sys.path]), patch.dict(sys.modules):
            sys.modules.pop("server", None)
            sys.modules.pop("pipeline", None)
            import server
        self.addCleanup(server.db.close)
        self.server = server
        app = web.Application(middlewares=[server.auth])
        app.add_routes([web.post("/jobs", server.upload), web.get("/jobs/{key}", server.status)])
        self.client = TestClient(TestServer(app))
        await self.client.start_server()
        self.addAsyncCleanup(self.client.close)

    async def test_media(self):
        s = self.server
        self.assertEqual((await self.client.post("/jobs")).status, 401)
        audio = subprocess.check_output(["ffmpeg", "-nostdin", "-loglevel", "error", "-f", "lavfi",
            "-i", "sine=duration=0.2", "-c:a", "aac", "-movflags", "frag_keyframe+empty_moov",
            "-f", "mp4", "pipe:1"])
        raw = "RAW_SENTINEL"
        clean = "我明天会去开会。"

        def offline(url, **kwargs):
            response = Mock()
            if url.endswith("/audio/transcriptions"):
                response.json.return_value = {"text": raw}
            else:
                self.assertTrue(url.endswith("/responses"))
                self.assertIn(raw, kwargs["json"]["input"])
                output = json.dumps({"title": "同名", "content": clean})
                response.json.return_value = {"status": "completed", "output": [
                    {"content": [{"type": "output_text", "text": output}]}]}
            return response

        headers = {"Authorization": "Bearer " + s.TOKEN, "X-Captured-At": "2026-01-02T10:00:00Z"}
        for kind, field in [("audio", "录音时间"), ("video", "拍摄时间")]:
            headers.update({"X-Request-Id": str(uuid.uuid4()), "X-Source-Type": kind})
            async def upload():
                result = await self.client.post("/jobs", data=audio, headers=headers)
                return (await result.json())["id"]
            key = await upload()
            self.assertEqual(key, await upload())
            row = s.db.execute("SELECT * FROM jobs WHERE id=?", (key,)).fetchone()
            with patch.object(s.pipeline.requests, "post", side_effect=offline):
                await s.process(row)
            result = await self.client.get("/jobs/" + key, headers=headers)
            job = await result.json()
            self.assertEqual(job["status"], "done")
            text = (self.notes / (job["title"] + ".md")).read_text()
            self.assertIn(field, text)
            self.assertEqual(text.split("---\n\n", 1)[1], clean + "\n")
            self.assertFalse((s.DATA / key).exists())
        self.assertEqual(len(list(self.notes.glob("*.md"))), 2)


if __name__ == "__main__":
    main()
