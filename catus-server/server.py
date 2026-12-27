import asyncio
import hashlib
import logging
import os
import secrets
import shutil
import sqlite3
import subprocess
import tempfile
import time
import uuid
from datetime import datetime
from pathlib import Path
from urllib.parse import unquote_plus


from aiohttp import web
import pipeline

os.umask(0o077)
ROOT = pipeline.ROOT
DATA = ROOT / "data"
DATA.mkdir(exist_ok=True, mode=0o700)
pairing = DATA / "device.token"
if not pairing.exists():
    with pairing.open("x") as new:
        new.write(secrets.token_urlsafe(48))
    pairing.chmod(0o600)
TOKEN = pairing.read_text().strip()
if len(TOKEN) < 32:
    raise RuntimeError("Pairing required")
db = sqlite3.connect(DATA / "jobs.db")
db.row_factory = sqlite3.Row
db.executescript("""
CREATE TABLE IF NOT EXISTS jobs(
 id TEXT PRIMARY KEY, digest TEXT UNIQUE, filename TEXT, captured TEXT, status TEXT,
 title TEXT DEFAULT '', error TEXT DEFAULT '', attempts INTEGER DEFAULT 0,
 due REAL DEFAULT 0, finished REAL DEFAULT 0,
 source_type TEXT NOT NULL DEFAULT 'video');
CREATE TABLE IF NOT EXISTS requests(request_id TEXT PRIMARY KEY, id TEXT);
""")
if "source_type" not in {row["name"] for row in db.execute("PRAGMA table_info(jobs)")}:
    db.execute("ALTER TABLE jobs ADD COLUMN source_type TEXT NOT NULL DEFAULT 'video'")

AUDIO_EXTENSIONS = {
    ".m4a", ".aac", ".wav", ".wave", ".mp3", ".amr", ".awb", ".flac", ".ogg",
    ".opus", ".oga", ".wma", ".aiff", ".aif", ".caf", ".mka", ".m4b", ".weba",
}


def source_type(headers, filename):
    kind = headers.get("X-Source-Type", "").strip().lower()
    if kind in {"audio", "video"}:
        return kind
    return "audio" if Path(filename).suffix.lower() in AUDIO_EXTENSIONS else "video"


def update(key, **values):
    fields = ", ".join(k + "=?" for k in values)
    with db:
        db.execute("UPDATE jobs SET " + fields + " WHERE id=?", (*values.values(), key))


def answer(key):
    row = db.execute("SELECT id,status,title,error FROM jobs WHERE id=?", (key,)).fetchone()
    if not row:
        raise web.HTTPNotFound()
    return web.json_response(dict(row))


@web.middleware
async def auth(request, handler):
    supplied = request.headers.get("Authorization", "").encode()
    if not secrets.compare_digest(supplied, ("Bearer " + TOKEN).encode()):
        raise web.HTTPUnauthorized()
    return await handler(request)


async def upload(request):
    try:
        rid = str(uuid.UUID(request.headers["X-Request-Id"]))
        when = datetime.fromisoformat(request.headers["X-Captured-At"].replace("Z", "+00:00"))
        if when.tzinfo is None:
            raise ValueError()
        captured = when.isoformat(timespec="seconds")
    except (ValueError, KeyError):
        raise web.HTTPBadRequest()
    name = unquote_plus(request.headers.get("X-Filename", ""))
    kind = source_type(request.headers, name)
    name = name or ("录音" if kind == "audio" else "视频")
    digest = hashlib.sha256()
    tmp = tempfile.NamedTemporaryFile(dir=DATA, prefix="incoming-", delete=False)
    try:
        with tmp:
            async for chunk in request.content.iter_chunked(256 * 1024):
                if tmp.tell() + len(chunk) > 512 * 1024**2:
                    raise web.HTTPRequestEntityTooLarge(max_size=512 * 1024**2, actual_size=tmp.tell()+len(chunk))
                digest.update(chunk)
                tmp.write(chunk)
            if tmp.tell() < 32:
                raise web.HTTPBadRequest()
        # Legacy video keys are bare digests. An exported recording may have identical bytes.
        sha = ("audio:" if kind == "audio" else "") + digest.hexdigest()
        existing = db.execute("SELECT id,digest FROM jobs JOIN requests USING(id) WHERE request_id=?", (rid,)).fetchone()
        if existing:
            if existing["digest"] != sha:
                raise web.HTTPConflict()
            return answer(existing["id"])
        duplicate = db.execute("SELECT id FROM jobs WHERE digest=?", (sha,)).fetchone()
        with db:
            if duplicate:
                key = duplicate["id"]
            else:
                key = str(uuid.uuid4())
                work = DATA / key
                work.mkdir(mode=0o700)
                os.replace(tmp.name, work / "audio.m4a")
                db.execute("INSERT INTO jobs(id,digest,filename,captured,source_type,status) "
                           "VALUES(?,?,?,?,?,'queued')", (key, sha, name, captured, kind))
            db.execute("INSERT INTO requests VALUES(?,?)", (rid, key))
        return answer(key)
    finally:
        Path(tmp.name).unlink(missing_ok=True)


async def status(request):
    return answer(request.match_info["key"])


async def retry(request):
    key = request.match_info["key"]
    with db:
        db.execute("UPDATE jobs SET status='queued',attempts=0,due=0,error='' WHERE id=? AND status='failed'", (key,))
    return answer(key)


async def process(job):
    key = job["id"]
    work = DATA / key
    try:
        if not (work / "raw.md").exists():
            update(key, status="transcribing")
            await asyncio.to_thread(pipeline.transcribe, work)
        if not (work / "title").exists():
            update(key, status="polishing")
            await asyncio.to_thread(pipeline.prepare, work, job)
        update(key, status="saving")
        title = await asyncio.to_thread(pipeline.save, work, job)
        update(key, status="done", title=title, error="", finished=time.time())
        shutil.rmtree(work, ignore_errors=True)
    except Exception as exc:
        logging.warning("Job %s: %s", key, type(exc).__name__)
        count = job["attempts"] + 1
        error = "处理暂时失败，点按重试可接着处理"
        if isinstance(exc, pipeline.NoSpeech):
            error = "没有识别出可辨认的语音"
            count = 4
        if isinstance(exc, subprocess.CalledProcessError):
            error = "无法读取录音，请检查原文件" if job["source_type"] == "audio" else "无法读取音频，请检查源视频"
            count = 4
        update(key, status="failed" if count >= 4 else "queued", attempts=count,
               due=time.time() + 15 * count**2, error=error)


async def worker():
    while True:
        row = db.execute("SELECT * FROM jobs WHERE status NOT IN ('done','failed') AND due<=? ORDER BY rowid LIMIT 1",
                         (time.time(),)).fetchone()
        if row:
            await process(row)
        else:
            await asyncio.sleep(1)


async def background(app):
    for tmp in DATA.glob("incoming-*"):
        tmp.unlink()
    for row in db.execute("SELECT id FROM jobs WHERE status='done'"):
        shutil.rmtree(DATA / row["id"], ignore_errors=True)
    tasks = [asyncio.create_task(worker())]
    yield
    for task in tasks:
        task.cancel()
    await asyncio.gather(*tasks, return_exceptions=True)


if __name__ == "__main__":
    app = web.Application(middlewares=[auth])
    app.add_routes([web.post("/jobs", upload), web.get("/jobs/{key}", status),
                    web.post("/jobs/{key}/retry", retry)])
    app.cleanup_ctx.append(background)
    web.run_app(app, host="127.0.0.1", port=int(os.getenv("PORT", "19147")), access_log=None)
