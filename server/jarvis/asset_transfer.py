"""Receive a requested glasses asset without buffering a video in the bridge process."""
from __future__ import annotations

import base64
import hashlib
import json
import os
from pathlib import Path
import secrets
import time
import re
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


# Phone files are short-lived local inputs. They never enter the glasses media archive.
MAX_PHONE_PART = 256 * 1024 * 1024


def expire_phone_files(root: Path) -> None:
    cutoff = time.time() - 3600
    if not root.is_dir() or root.is_symlink():
        return
    for path in root.iterdir():
        if not re.fullmatch(r"(?:[a-f0-9]{32}\.[a-z0-9]{1,16}|tmp[\w-]+\.part)", path.name):
            continue
        try:
            if not path.is_symlink() and path.stat().st_mtime < cutoff:
                path.unlink()
        except OSError:
            continue


class PhoneFileReceiver(AssetReceiver):
    def __init__(self, root: Path, file_id: str, offset: int, count: int):
        super().__init__(root, file_id, False, "")
        self.offset = offset
        self.count = count

    def write(self, piece: bytes) -> None:
        if self.length + len(piece) > self.count:
            raise ValueError("FILE_RANGE_EXCEEDED")
        super().write(piece)

    def finish(self, receipt: dict) -> dict:
        if not receipt.get("ok"):
            return {"ok": False, "error": receipt.get("error", "PHONE_FILE_UNAVAILABLE")}
        total = receipt.get("totalBytes")
        if (receipt.get("captureId") != self.expected or receipt.get("offset") != self.offset
                or type(total) is not int or total < self.offset or self.length != min(total - self.offset, self.count)
                or self.length != receipt.get("bytes") or self.digest.hexdigest() != receipt.get("sha256")):
            return {"ok": False, "error": "INCOMPLETE_ASSET"}
        self.file.flush()
        os.fsync(self.file.fileno())
        self.file.close()
        ext = str(receipt.get("extension", "")).lower()
        complete = self.offset == 0 and self.length == total
        suffix = ext if complete and re.fullmatch("[a-z0-9]{1,16}", ext) else "bin"
        target = self.path.with_name(secrets.token_hex(16) + "." + suffix)
        os.replace(self.path, target)
        result = dict(ok=True, fileId=self.expected, offset=self.offset, bytes=self.length,
                      totalBytes=total, complete=complete, sha256=self.digest.hexdigest(), localPath=str(target))
        if self.offset + self.length < total:
            result["nextOffset"] = self.offset + self.length
        return result
