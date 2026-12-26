from __future__ import annotations

import base64
import json

from mcp.server.mcpserver import Image
from mcp.types import ImageContent, TextContent

from . import service
from ..client import post_json


@service.tool("direct")
async def glasses_take_photo(high_res: bool = True) -> list[TextContent | ImageContent]:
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
async def glasses_get_photo(capture_id: str = "latest") -> list[TextContent | ImageContent]:
    """按 capture_id 读取眼镜照片，包括已导入手机的资产。latest 表示最新一张。返回识图 JPEG，实际分辨率以回执为准。"""
    if not capture_id.strip():
        return [TextContent(type="text", text='{"ok":false,"error":"CAPTURE_ID_REQUIRED"}')]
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
async def glasses_list_captures(
    limit: int = 5, offset: int = 0, media_type: str = "all",
    from_ms: int | None = None, until_ms: int | None = None,
) -> str:
    """按时间倒序查眼镜媒体元数据。media_type 取 photo、video、all。时间为 Unix 毫秒，含起点不含终点。先筛选再分页，不附文件。"""
    if (media_type not in ("photo", "video", "all")
            or any(t is not None and not 0 <= t < 10**13 for t in (from_ms, until_ms))
            or (from_ms is not None and until_ms is not None and from_ms >= until_ms)):
        return '{"ok":false,"error":"INVALID_CAPTURE_FILTER"}'
    data = await post_json("/internal/glasses/camera", {
        "action": "list", "limit": max(1, min(limit, 20)), "offset": max(0, offset),
        "mediaType": media_type, "fromMs": from_ms, "untilMs": until_ms,
    }, timeout=15.0)
    return json.dumps(data, ensure_ascii=False)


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
