"""Transcribe speech and create Markdown notes in a local directory."""
from datetime import timedelta
from array import array
import hashlib
import json
from pathlib import Path
import re
import subprocess
import os
import shutil
import wave

import requests
import yaml

ROOT = Path(__file__).resolve().parent
NOTES = Path(os.environ["NOTES_DIR"]).expanduser().resolve()
if not NOTES.is_dir():
    raise RuntimeError("Create NOTES_DIR first")
FFMPEG = shutil.which("ffmpeg")
if not FFMPEG:
    raise RuntimeError("Install ffmpeg and add it to PATH")
API = os.getenv("OPENAI_BASE_URL", "https://api.openai.com/v1").rstrip("/")
HEADERS = {"Authorization": "Bearer " + os.environ["OPENAI_API_KEY"]}
TRANSCRIBE_MODEL = os.getenv("TRANSCRIBE_MODEL", "gpt-4o-transcribe")
POLISH_MODEL = os.environ["POLISH_MODEL"]


class NoSpeech(Exception):
    pass


def write(path, value):
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(value, encoding="utf-8")
    tmp.replace(path)


def stamp(seconds):
    return str(timedelta(seconds=int(seconds))).removeprefix("0:")


def split_audio(work):
    source = work / "audio.m4a"
    # Only read audio from the uploaded container. Never resolve remote playlists.
    args = [str(FFMPEG), "-nostdin", "-loglevel", "error", "-y", "-protocol_whitelist",
            "file,pipe", "-f", "mov", "-i", str(source), "-map", "0:a:0", "-vn",
            "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le", "-f", "s16le", "pipe:1"]
    rate = 32000  # mono 16-bit PCM at 16 kHz, bytes per second
    size = rate * 90
    for stale in work.glob("part*.wav"):
        stale.unlink()
    with subprocess.Popen(args, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as proc:
        pending = b""
        index = 0
        try:
            while True:
                pending += proc.stdout.read(size - len(pending))
                if not pending:
                    break
                end = len(pending)
                if end == size:
                    # Cut at the quietest 100 ms near the end of the segment.
                    step = rate // 10
                    def energy(pos):
                        return sum(v*v for v in array("h", pending[pos:pos+step]))
                    end = min(range(size-step, size-10*rate, -step), key=energy) + step//2
                with wave.open(str(work / f"part{index:05d}.wav"), "wb") as out:
                    out.setparams((1, 2, 16000, 0, "NONE", ""))
                    out.writeframes(pending[:end])
                pending = pending[end:]
                index += 1
            if proc.wait(timeout=20):
                raise subprocess.CalledProcessError(proc.returncode, args)
        finally:
            if proc.poll() is None:
                proc.kill()


def transcribe(work):
    if not (work / "ready").exists():
        split_audio(work)
        (work / "ready").touch()
    parts = []
    start = 0
    for wav in sorted(work.glob("part*.wav")):
        with wave.open(str(wav)) as data:
            end = start + data.getnframes() / data.getframerate()
            samples = array("h", data.readframes(data.getnframes()))
        if not samples or max(samples) - min(samples) < 24:
            start = end
            continue
        txt = wav.with_suffix(".txt")
        if not txt.exists():
            with wav.open("rb") as stream:
                result = requests.post(API + "/audio/transcriptions", headers=HEADERS,
                                       files={"file": ("clip.wav", stream, "audio/wav")},
                                       data={"model": TRANSCRIBE_MODEL}, timeout=(15, 200))
            result.raise_for_status()
            write(txt, result.json()["text"].strip())
        text = txt.read_text()
        if text:
            parts.append(f"**{stamp(start)}–{stamp(end)}**　{text}")
        start = end
    if not parts:
        raise NoSpeech()
    write(work / "raw.md", "\n\n".join(parts))


def polish(raw, prompt, model):
    response = requests.post(API + "/responses", headers=HEADERS, timeout=(15, 360),
        json={"model": model, "instructions": prompt, "input": "请按指定的 JSON 格式整理以下转写稿。\n" + raw, "store": False,
              "text": {"format": {"type": "json_object"}}})
    response.raise_for_status()
    payload = response.json()
    if payload.get("status") != "completed":
        raise ValueError("Incomplete response")
    data = json.loads("".join(p["text"] for o in payload["output"]
                              for p in o.get("content", []) if p["type"] == "output_text"))
    if not data["content"].strip():
        raise NoSpeech()
    if not data["title"].strip():
        raise ValueError("Invalid polish response")
    return data


def prepare(work, job):
    audio = job["source_type"] == "audio"
    media = "录音" if audio else "视频"
    time_field = "录音时间" if audio else "拍摄时间"
    raw = (work / "raw.md").read_text()
    if not (work / "prompt.txt").exists():
        template = (ROOT / "prompt.txt").read_text()
        write(work / "prompt.txt", template.replace("{来源类型}", media))
    prompt = (work / "prompt.txt").read_text()
    model = POLISH_MODEL
    blocks, pending = [], []
    for line in raw.split("\n\n"):
        if pending and sum(map(len, pending)) + len(line) > 6500:
            blocks.append("\n\n".join(pending))
            pending = []
        pending.append(line)
    blocks.append("\n\n".join(pending))
    edits = []
    for index, block in enumerate(blocks):
        cache = work / f"polish-{index}.json"
        if not cache.exists():
            write(cache, json.dumps(polish(block, prompt, model), ensure_ascii=False))
        edits.append(json.loads(cache.read_text()))
    title = re.sub(r'[\\/:*?"<>|#\[\]\x00-\x1f^]', "", edits[0]["title"]).strip(" .")[:48]
    if not title:
        title = media + "转写"
    fields = {time_field: job["captured"], "原始文件": job["filename"], "来源": "Catus Drop",
              "转写模型": TRANSCRIBE_MODEL, "润色模型": model,
              "提示词版本": hashlib.sha256(prompt.encode()).hexdigest()[:10],
              "转写任务": job["id"], "tags": [media + "转写"]}
    doc = "---\n" + yaml.safe_dump(fields, allow_unicode=True, sort_keys=False) + "---\n\n"
    doc += "\n\n".join(e["content"].strip() for e in edits) + "\n"
    write(work / "note.md", doc)
    write(work / "title", title)


def save(work, job):
    """Publish atomically, even across volumes. Reuse only this exact job on retry."""
    import tempfile
    stem = job["captured"][2:10].replace("-", "") + "-" + (work / "title").read_text()
    body = (work / "note.md").read_bytes()
    with tempfile.NamedTemporaryFile(dir=NOTES, prefix=".drop-", delete=False) as temp:
        path = Path(temp.name)
        try:
            temp.write(body)
            temp.flush()
            os.fsync(temp.fileno())
            for index in range(10000):
                title = stem if not index else f"{stem} ({index})"
                target = NOTES / (title + ".md")
                try:
                    os.link(path, target)
                except FileExistsError:
                    if (not target.is_symlink() and target.is_file()
                            and target.stat().st_size == len(body) and target.read_bytes() == body):
                        return title
                    continue
                return title
            raise FileExistsError("Too many note name conflicts")
        finally:
            path.unlink(missing_ok=True)
