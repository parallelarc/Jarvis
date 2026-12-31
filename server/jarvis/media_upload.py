"""One authenticated HTTP upload per camera RPC. Only the command travels over the voice socket."""
from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import secrets

from asset_transfer import AssetReceiver

MAX_CHUNK = 512 * 1024
MAX_IMAGES = 16 * 1024 * 1024


def carries_media(kind: str, fields: dict) -> bool:
    return (kind in ("camera.snap", "camera.fetch_hd", "camera.phone_photo", "camera.phone_read", "camera.latest_phone", "camera.video_clip")
            or (kind == "camera.asset" and fields.get("action") != "start")
            or (kind == "band.control" and fields.get("action") in ("take_photo", "video_clip")))


class MediaUpload:
    """Keep the last block idempotent if the HTTP response was lost. Never buffer a movie in memory."""

    def __init__(self, peer: object, asset: AssetReceiver | None, capture_id: str = ""):
        self.peer = peer
        self.ticket = secrets.token_urlsafe(32)
        self.lock = asyncio.Lock()
        self.asset = asset
        self.expected = "" if capture_id == "latest" else capture_id
        self.images: list[bytearray] = []
        self.last: tuple[int, int, bytes] | None = None

    def append(self, index: int, offset: int, data: bytes) -> None:
        if not 0 < len(data) <= MAX_CHUNK:
            raise ValueError("INVALID_ASSET_CHUNK")
        if self.last == (index, offset, data):
            return
        if self.asset:
            if index != 0 or offset != self.asset.length:
                raise ValueError("ASSET_OFFSET_MISMATCH")
            self.asset.write(data)
        else:
            if not 0 <= index < 6 or index not in (len(self.images) - 1, len(self.images)):
                raise ValueError("IMAGE_INDEX_MISMATCH")
            if sum(map(len, self.images)) + len(data) > MAX_IMAGES:
                raise ValueError("IMAGE_TOO_LARGE")
            if index == len(self.images) and offset == 0:
                self.images.append(bytearray())
            if index >= len(self.images) or offset != len(self.images[index]):
                raise ValueError("ASSET_OFFSET_MISMATCH")
            self.images[index].extend(data)
        self.last = (index, offset, data)

    def receipt(self, raw: bytes) -> dict:
        result = json.loads(raw)
        if not isinstance(result, dict) or result.get("ok") is not True:
            raise ValueError("INVALID_MEDIA_RECEIPT")
        handle = result.get("captureId")
        if not isinstance(handle, str) or not handle or (self.expected and handle != self.expected):
            raise ValueError("CAPTURE_ID_MISMATCH")
        if self.asset:
            # AssetReceiver.finish verifies the whole file before publication.
            return result
        parts = result.get("frames", [result])
        if not isinstance(parts, list) or not parts or len(parts) != len(self.images):
            raise ValueError("INCOMPLETE_IMAGE")
        for part, data in zip(parts, self.images):
            if (not isinstance(part, dict) or part.get("bytes") != len(data)
                    or part.get("sha256") != hashlib.sha256(data).hexdigest()):
                raise ValueError("INCOMPLETE_IMAGE")
            part["jpegBase64"] = base64.b64encode(data).decode("ascii")
        return result
