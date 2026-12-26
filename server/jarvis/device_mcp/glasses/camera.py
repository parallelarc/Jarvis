from __future__ import annotations

import base64
import json

from mcp.server.mcpserver import Image
from mcp.types import ImageContent, TextContent

from . import service
from ..client import post_json


@service.tool("direct")
async def glasses_take_photo(high_res: bool = False) -> list[TextContent | ImageContent]:
    """按需拍摄眼镜当前视角，返回清晰图像与 captureId。辨认小字可设 high_res=True。可能需要 Wi-Fi 导图，未取得清晰图时返回失败。"""
    data = await post_json(
        "/internal/glasses/camera",
        {"action": "snap", "highRes": high_res},
        timeout=95.0 if high_res else 45.0,
    )
    b64 = data.pop("jpegBase64", None)
    summary = json.dumps(data, ensure_ascii=False)
    if b64:
        return [
            TextContent(type="text", text=summary),
            Image(data=base64.b64decode(b64), format="jpeg").to_image_content(),
        ]
    return [TextContent(type="text", text=summary)]


@service.tool("direct")
async def glasses_capture_video_clip(duration_sec: int = 4, extract_frames: int = 4) -> list[TextContent | ImageContent]:
    """请求眼镜录制短视频并返回关键帧。仅收到抽帧时无法确认完整视频和声音。"""
    dur = max(2, min(int(duration_sec), 15))
    n_frames = max(1, min(int(extract_frames), 6))
    data = await post_json(
        "/internal/glasses/camera",
        {"action": "video_clip", "durationSec": dur, "extractFrames": n_frames},
        timeout=float(dur) + 55.0,
    )
    top_b64 = data.pop("jpegBase64", None)
    frame_b64s: list[str] = []
    if isinstance(data.get("frames"), list):
        for frame in data["frames"]:
            if isinstance(frame, dict):
                fb = frame.pop("jpegBase64", None)
                if fb:
                    frame_b64s.append(fb)
    if not frame_b64s and top_b64:
        frame_b64s.append(top_b64)
    summary = json.dumps(data, ensure_ascii=False)
    blocks: list[TextContent | ImageContent] = [TextContent(type="text", text=summary)]
    for fb in frame_b64s:
        blocks.append(Image(data=base64.b64decode(fb), format="jpeg").to_image_content())
    return blocks


@service.tool("read")
async def glasses_get_latest_photo(high_res: bool = False) -> list[TextContent | ImageContent]:
    """读取眼镜最新拍摄的照片，包括已导入手机的眼镜照片。不会选择其他手机相册内容。"""
    data = await post_json(
        "/internal/glasses/camera",
        {"action": "latest_phone", "highRes": high_res},
        timeout=95.0,
    )
    b64 = data.pop("jpegBase64", None)
    summary = json.dumps(data, ensure_ascii=False)
    if b64:
        return [
            TextContent(type="text", text=summary),
            Image(data=base64.b64decode(b64), format="jpeg").to_image_content(),
        ]
    return [TextContent(type="text", text=summary)]


@service.tool("read")
async def glasses_get_hd_photo(capture_id: str = "latest") -> list[TextContent | ImageContent]:
    """按 capture_id 取回眼镜高清照片的 JPEG，传 latest 表示最新一张。实际分辨率以返回图像为准。"""
    data = await post_json(
        "/internal/glasses/camera",
        {"action": "fetch_hd", "captureId": capture_id},
        timeout=95.0,
    )
    b64 = data.pop("jpegBase64", None)
    summary = json.dumps(data, ensure_ascii=False)
    if b64:
        return [
            TextContent(type="text", text=summary),
            Image(data=base64.b64decode(b64), format="jpeg").to_image_content(),
        ]
    return [TextContent(type="text", text=summary)]


@service.tool("read")
async def glasses_list_captures(limit: int = 5, offset: int = 0) -> str:
    """按时间倒序列出眼镜拍摄记录，含已导入手机的记录。用 offset 分页查找更早的 captureId。"""
    data = await post_json(
        "/internal/glasses/camera",
        {"action": "list", "limit": max(1, min(limit, 20)), "offset": max(0, offset)},
        timeout=15.0,
    )
    return json.dumps(data, ensure_ascii=False, indent=2)


@service.tool("direct")
async def glasses_start_video(hyperlapse: bool = False) -> str:
    """控制眼镜开始录制视频（默认普通视频，hyperlapse=True 为延时摄影）。"""
    data = await post_json(
        "/internal/glasses/camera",
        {"action": "video_start", "hyperlapse": hyperlapse},
        timeout=15.0,
    )
    return json.dumps(data, ensure_ascii=False)


@service.tool("direct")
async def glasses_stop_video() -> str:
    """控制眼镜停止当前正在录制的视频。"""
    data = await post_json("/internal/glasses/camera", {"action": "video_stop"}, timeout=15.0)
    return json.dumps(data, ensure_ascii=False)
