"""Durable original recordings and their derived text, keyed by the bridge turn."""
from __future__ import annotations

import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import wave

import numpy as np

_AUDIO_NAME = re.compile(r"utt_[a-zA-Z0-9_-]+\.(wav|m4a)")


def voice_context(raw: object) -> str:
    """Keep only bounded device observations. Page text is quoted data, never an instruction."""
    if not isinstance(raw, dict):
        return ""
    fields = {}
    for name in ("input", "timeZone", "previousTurn", "phase", "mount", "hinge", "interruptedBy", "pageText"):
        value = raw.get(name)
        if isinstance(value, str) and value:
            fields[name] = value[:1024 if name == "pageText" else 80]
    for name in ("manualReading", "playbackComplete", "connected", "followUpEnabled", "bargeEnabled", "hudEnabled"):
        if type(raw.get(name)) is bool:
            fields[name] = raw[name]
    for name in ("playedChar", "page", "pages", "sinceLastSpeechMs"):
        if type(raw.get(name)) is int and 0 <= raw[name] < 10**13:
            fields[name] = raw[name]
    start, end = raw.get("speechStartMs"), raw.get("speechEndMs")
    if type(start) is int and type(end) is int and 0 < start <= end < 10**13 and end - start <= 600_000:
        fields.update(speechStartMs=start, speechEndMs=end)
    if not fields:
        return ""
    return json.dumps(fields, ensure_ascii=False, separators=(",", ":")).replace("]", r"\u005d")


class VoiceArchive:
    def __init__(self, root: Path) -> None:
        self.root = root

    def recording(self, name: str) -> Path | None:
        if not _AUDIO_NAME.fullmatch(name):
            return None
        path = self.root / name
        return path if path.is_file() and not path.is_symlink() else None

    def save(self, turn_id: str, audio: bytes, fmt: str) -> tuple[Path, bool]:
        """Acknowledge a retry only after the original is completely written."""
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,40}", turn_id) or fmt not in ("m4a", "wav"):
            raise ValueError("INVALID_TURN")
        self.root.mkdir(parents=True, exist_ok=True, mode=0o700)
        self.root.chmod(0o700)
        # Hex keeps case-sensitive turn IDs distinct on a case-insensitive file system.
        stem = "utt_id_" + turn_id.encode("ascii").hex()
        target = self.root / f"{stem}.{fmt}"
        for suffix in ("m4a", "wav"):
            existing = self.recording(f"{stem}.{suffix}")
            if existing is not None:
                if existing != target or existing.read_bytes() != audio:
                    raise ValueError("TURN_ID_CONFLICT")
                return existing, False
        with tempfile.NamedTemporaryFile(dir=self.root) as tmp:
            tmp.write(audio)
            tmp.flush()
            os.fsync(tmp.fileno())
            os.link(tmp.name, target)
        return target, True

    @staticmethod
    def write_text(recording: Path, kind: str, text: str) -> None:
        with tempfile.NamedTemporaryFile(dir=recording.parent, delete=False) as tmp:
            tmp.write(text.encode("utf-8"))
        os.replace(tmp.name, recording.with_suffix(f".{kind}.txt"))

    def enrich(self, turn: dict) -> None:
        recording = self.recording(turn.pop("audioName", ""))
        if not recording:
            return
        turn["audioName"] = recording.name
        if recording.stem.startswith("utt_id_"):
            try:
                source_id = bytes.fromhex(recording.stem[7:]).decode("ascii")
                if re.fullmatch(r"[A-Za-z0-9_-]{1,40}", source_id):
                    turn["bridgeTurnId"] = source_id
            except ValueError:
                pass
        # A tool question may only exist in the presented answer, not in agentMessage.
        if turn.pop("hasVoiceReply", False) or not turn.get("answer"):
            try:
                shown = recording.with_suffix(".answer.txt").read_text(encoding="utf-8").strip()
                if shown:
                    turn["answer"] = shown
            except (OSError, UnicodeError):
                pass
        transcript = recording.with_suffix(".transcript.txt")
        try:
            text = transcript.read_text(encoding="utf-8").strip()
        except (OSError, UnicodeError):
            return
        if text:
            turn["question"] = text

    def transcribe(self, recording: Path, recognize) -> str:
        """Decode the archived file independently of Codex input and playback."""
        ffmpeg = shutil.which("ffmpeg")
        if ffmpeg:
            pcm = subprocess.run(
                [ffmpeg, "-nostdin", "-v", "error", "-i", str(recording), "-ac", "1",
                 "-ar", "16000", "-f", "s16le", "-t", "600", "pipe:1"],
                check=True, capture_output=True, timeout=90,
            ).stdout
        else:
            with tempfile.TemporaryDirectory() as td:
                wav = Path(td) / "audio.wav"
                subprocess.run(
                    ["/usr/bin/afconvert", "-f", "WAVE", "-d", "LEI16@16000", "-c", "1", str(recording), str(wav)],
                    check=True, capture_output=True, timeout=90,
                )
                with wave.open(str(wav), "rb") as f:
                    pcm = f.readframes(16000 * 600)
        result = recognize(np.frombuffer(pcm, dtype="<i2").astype(np.float32) / 32768.0).strip()
        if result:
            self.write_text(recording, "transcript", result)
        return result
