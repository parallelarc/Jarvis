from __future__ import annotations

import base64
import json
from pathlib import Path
from typing import Literal

from mcp.server.mcpserver import Image
from mcp.types import ImageContent, ResourceLink, TextContent

from . import service
from ..client import post_json


def media_result(data: dict) -> list[TextContent | ImageContent | ResourceLink]:
    """Keep the full file locally accessible without passing a movie through the text context."""
    jpeg = data.pop("jpegBase64", None)
    if not data.get("ok") and data.get("captureId"):
        remedy = {
            "WIFI_OFF": "请在手机上打开 Wi-Fi，无需连接路由器。",
            "WIFI_DIRECT_PERMISSION_REQUIRED": "请允许手机上的 Jarvis 使用 Wi-Fi 直连所需权限。",
        }.get(data.get("error"))
        if remedy:
            video = data.get("recording") == "stopped" or "delivered" in data
            tool = "glasses_get_video" if video else "glasses_get_photo"
            data["message"] = "眼镜已有该素材，尚未取回。" + remedy + "之后按原编号读取，不要重新拍摄。"
            data["retry"] = {"tool": tool, "capture_id": data["captureId"]}
    blocks = [TextContent(type="text", text=json.dumps(data, ensure_ascii=False))]
    if not data.get("ok"):
        return blocks
    if jpeg:
        blocks.append(Image(data=base64.b64decode(jpeg), format="jpeg").to_image_content())
    for key, mime in (("videoPath", "video/mp4"), ("originalPath", "image/heic")):
        if data.get(key):
            path = Path(data[key])
            if path.is_absolute() and path.is_file():
                blocks.append(ResourceLink(name=path.name, uri=path.as_uri(), mimeType=mime, size=path.stat().st_size))
    return blocks


@service.tool("direct")
async def glasses_take_photo(high_res: bool = True, original: bool = False) -> list[TextContent | ImageContent | ResourceLink]:
    """按需拍摄当前视角。默认高清拍摄，返回识图 JPEG。需要原件时传 original=true，一并取回可用的 HEIC。originalError 表示未取到原件。失败但有 captureId 时保留编号，后续使用 glasses_get_photo，不要重拍。"""
    data = await post_json(
        "/internal/glasses/camera",
        {"action": "snap", "highRes": high_res or original, "original": original},
        timeout=475.0 if original else 175.0,
    )
    return media_result(data)


@service.tool("read")
async def glasses_get_photo(capture_id: str = "latest", original: bool = False) -> list[TextContent | ImageContent | ResourceLink]:
    """按 capture_id 读取眼镜照片，含已导入手机的资产。latest 表示最新一张。默认只取识图 JPEG。需要原件或核对细节时传 original=true，另取可用的 HEIC，交付情况分别报告。"""
    if not capture_id.strip():
        return media_result({"ok": False, "error": "CAPTURE_ID_REQUIRED"})
    data = await post_json(
        "/internal/glasses/camera",
        {"action": "fetch_hd", "captureId": capture_id, "original": original},
        timeout=475.0 if original else 175.0,
    )
    return media_result(data)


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
async def glasses_record_video(
    action: Literal["timed", "start", "stop"] = "timed", duration_sec: int = 5,
) -> list[TextContent | ImageContent | ResourceLink]:
    """录制第一视角视频。timed 录制 1 至 120 秒。start 开始，stop 只结束本工具开启的录像。不要重复启动。
    recording 说明录制结果，delivered 说明完整文件已到 Mac。按 videoPath 实际核对画面和音轨，可使用本机 FFmpeg。
    分析不依赖特定插件。直接回答已核实的内容，无法判断时说明具体缺失的证据。"""
    if action == "timed" and not 1 <= duration_sec <= 120:
        return media_result({"ok": False, "error": "INVALID_DURATION"})
    seconds = duration_sec if action == "timed" else 0
    data = await post_json("/internal/glasses/camera", {"action": action, "durationSec": seconds},
                           timeout=30 if action == "start" else 335 + seconds)
    return media_result(data)


@service.tool("read")
async def glasses_get_video(capture_id: str) -> list[TextContent | ImageContent | ResourceLink]:
    """按列表的 capture_id 读取历史视频完整 MP4。source 标明原件或相册副本。按 Mac 的 videoPath 实际核对画面和音轨，可使用本机 FFmpeg。
    交付不代表已分析。按实际证据回答，缺少可选分析插件不表示取回失败。"""
    if not capture_id.strip() or capture_id == "latest":
        return media_result({"ok": False, "error": "CAPTURE_ID_REQUIRED"})
    data = await post_json("/internal/glasses/camera", {"action": "video", "captureId": capture_id}, timeout=335)
    return media_result(data)
