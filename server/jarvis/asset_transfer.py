"""Receive a requested glasses asset without buffering a video in the bridge process."""
from __future__ import annotations

import base64
import hashlib
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import tempfile


def video_info(path: Path) -> dict:
    """Report stream evidence separately from byte delivery."""
    probe = shutil.which("ffprobe")
    if not probe:
        return {"videoVerified": None, "audioTracks": None}
    try:
        proc = subprocess.run(
            [probe, "-v", "error", "-show_entries", "format=duration:stream=codec_type",
             "-of", "json", str(path)], capture_output=True, check=True, timeout=20,
        )
        parsed = json.loads(proc.stdout)
        kinds = [stream.get("codec_type") for stream in parsed["streams"]]
        if "video" not in kinds:
            return {"videoVerified": False, "audioTracks": None}
        duration = float(parsed.get("format", {}).get("duration", 0))
        return {"videoVerified": True, "audioTracks": kinds.count("audio"),
                "durationMs": round(duration * 1000) if duration > 0 else None}
    except (OSError, subprocess.SubprocessError, KeyError, ValueError, TypeError, OverflowError):
        return {"videoVerified": False, "audioTracks": None}


class AssetReceiver:
    def __init__(self, root: Path, expected: str, video: bool, voice_turn: str):
        root.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.file = tempfile.NamedTemporaryFile(dir=root, suffix=".part", delete=False)
        self.path = Path(self.file.name)
        self.expected = expected
        self.video = video
        self.voice_turn = voice_turn
        self.length = 0
        self.digest = hashlib.sha256()

    def close(self) -> None:
        self.file.close()
        self.path.unlink(missing_ok=True)

    def append(self, event: dict) -> None:
        handle = event.get("captureId")
        if not isinstance(handle, str) or not handle or (self.expected and self.expected != handle):
            raise ValueError("CAPTURE_ID_MISMATCH")
        self.expected = handle
        if event.get("offset") != self.length:
            raise ValueError("ASSET_OFFSET_MISMATCH")
        data = event.get("data")
        if not isinstance(data, str) or not 0 < len(data) <= 256 * 1024:
            raise ValueError("INVALID_ASSET_CHUNK")
        try:
            piece = base64.b64decode(data, validate=True)
        except ValueError as error:
            raise ValueError("INVALID_ASSET_CHUNK") from error
        self.write(piece)

    def write(self, piece: bytes) -> None:
        self.file.write(piece)
        self.length += len(piece)
        self.digest.update(piece)

    def finish(self, receipt: dict) -> dict:
        result = {k: receipt[k] for k in ("captureId", "recording", "recordingTurn", "source", "takenAt")
                  if k in receipt}
        result.update(ok=False, delivered=False, voiceTurn=self.voice_turn)
        if not receipt.get("ok"):
            return dict(result, error=receipt.get("error", "TRANSFER_FAILED"))
        if self.expected and receipt.get("captureId") != self.expected:
            return dict(result, error="CAPTURE_ID_MISMATCH")
        if not self.length or self.length != receipt.get("bytes") or self.digest.hexdigest() != receipt.get("sha256"):
            return dict(result, error="INCOMPLETE_ASSET")
        self.file.flush()
        os.fsync(self.file.fileno())
        self.file.seek(0)
        header = self.file.read(16)
        self.file.close()
        if header[4:8] != b"ftyp":
            return dict(result, error="INVALID_CONTAINER")
        if self.video:
            result.update(video_info(self.path))
            if result["videoVerified"] is False:
                return dict(result, error="VIDEO_UNREADABLE")
        target = self.path.with_name(secrets.token_hex(16) + (".mp4" if self.video else ".heic"))
        os.replace(self.path, target)
        result.update(ok=True, delivered=True, bytes=self.length, sha256=self.digest.hexdigest())
        result["videoPath" if self.video else "originalPath"] = str(target)
        return result
