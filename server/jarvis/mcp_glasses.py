"""Resident visor_glasses MCP Server.

Connects to local jarvisd over 127.0.0.1:18768 so ANY Codex session on this Mac
(including the Jarvis Master Thread or desktop keyboard sessions) can inspect glasses battery,
display text on the 28sp Teleprompter HUD, speak notifications, snap photos, and pull full-res HD originals.
"""
from __future__ import annotations

import base64
import json
import os
from pathlib import Path
from typing import Any

import httpx
from mcp.server.mcpserver import Image, MCPServer
from mcp.types import ImageContent, TextContent

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_TOKEN_FILE = REPO_ROOT / "secrets" / "jarvis.token"
DEFAULT_PORT = 18768

mcp = MCPServer("visor_glasses")


def _headers() -> dict[str, str]:
    tok = os.getenv("JARVIS_TOKEN", "").strip()
    if not tok:
        p = Path(os.getenv("JARVIS_TOKEN_FILE", str(DEFAULT_TOKEN_FILE)))
        tok = p.read_text().strip() if p.is_file() else ""
    return {"Authorization": f"Bearer {tok}"}


def _base_url() -> str:
    port = int(os.getenv("JARVIS_PORT", str(DEFAULT_PORT)))
    return f"http://127.0.0.1:{port}"


@mcp.tool()
async def glasses_status() -> str:
    """查看智能眼镜与手机桥接的实时连接状态、眼镜电量、眼镜盒电量、固件版本与当前录音/播报状态。"""
    async with httpx.AsyncClient(timeout=6.0) as client:
        r = await client.get(f"{_base_url()}/api/v1/status", headers=_headers())
        r.raise_for_status()
        return json.dumps(r.json(), ensure_ascii=False, indent=2)


@mcp.tool()
async def glasses_hud_show(text: str, size_sp: int = 28) -> str:
    """在 Meta Ray-Ban Display 眼镜镜片（原生提词器 HUD）上投送中文提示或要点卡片（建议 2~4 行短句）。"""
    async with httpx.AsyncClient(timeout=6.0) as client:
        r = await client.post(
            f"{_base_url()}/internal/glasses/hud",
            headers=_headers(),
            json={"text": text, "sizeSp": max(24, min(size_sp, 56)), "paged": True},
        )
        return json.dumps(r.json(), ensure_ascii=False)


@mcp.tool()
async def glasses_hud_close() -> str:
    """关闭眼镜镜片上的提词器 HUD 显示。"""
    async with httpx.AsyncClient(timeout=6.0) as client:
        r = await client.post(
            f"{_base_url()}/internal/glasses/hud",
            headers=_headers(),
            json={"close": True},
        )
        return json.dumps(r.json(), ensure_ascii=False)


@mcp.tool()
async def glasses_speak(text: str) -> str:
    """通过本机 Serena 音色向眼镜耳机主动播报一句简短中文语音通知。"""
    async with httpx.AsyncClient(timeout=45.0) as client:
        r = await client.post(
            f"{_base_url()}/internal/glasses/speak",
            headers=_headers(),
            json={"text": text},
        )
        return json.dumps(r.json(), ensure_ascii=False)


@mcp.tool()
async def glasses_take_photo(high_res: bool = False) -> list[TextContent | ImageContent]:
    """触发眼镜拍照（优先使用实体快门，若固件未开启 Robusta 则自动走实时相机抓拍并存入手机相册），直接返回当前视角图像与 captureId；若需读取极小文字可设 high_res=True 或随后调用 glasses_get_hd_photo。"""
    async with httpx.AsyncClient(timeout=95.0 if high_res else 80.0) as client:
        r = await client.post(
            f"{_base_url()}/internal/glasses/camera",
            headers=_headers(),
            json={"action": "snap", "highRes": high_res},
        )
        data = r.json()
        b64 = data.pop("jpegBase64", None)
        summary = json.dumps(data, ensure_ascii=False)
        if b64:
            return [
                TextContent(type="text", text=summary),
                Image(data=base64.b64decode(b64), format="jpeg").to_image_content(),
            ]
        return [TextContent(type="text", text=summary)]


@mcp.tool()
async def glasses_get_latest_photo(high_res: bool = False) -> list[TextContent | ImageContent]:
    """零快门等待读取最近一张照片（自动取刚按眼镜实体快门经蓝牙秒传过来的最新照片、或手机相册里最新一张照片/截屏）。若需阅读极小字可设 high_res=True 拉取 1200 万像素原图。"""
    async with httpx.AsyncClient(timeout=95.0 if high_res else 20.0) as client:
        r = await client.post(
            f"{_base_url()}/internal/glasses/camera",
            headers=_headers(),
            json={"action": "latest_phone", "highRes": high_res},
        )
        data = r.json()
        b64 = data.pop("jpegBase64", None)
        summary = json.dumps(data, ensure_ascii=False)
        if b64:
            return [
                TextContent(type="text", text=summary),
                Image(data=base64.b64decode(b64), format="jpeg").to_image_content(),
            ]
        return [TextContent(type="text", text=summary)]


@mcp.tool()
async def glasses_get_hd_photo(capture_id: str = "latest") -> list[TextContent | ImageContent]:
    """按 capture_id（或传 'latest' 获取最新一张）拉取全分辨率高清图像（支持蓝牙抓拍原图与 Airship 机内原图），适合阅读屏幕报错、小字标签或电路细节。"""
    async with httpx.AsyncClient(timeout=95.0) as client:
        r = await client.post(
            f"{_base_url()}/internal/glasses/camera",
            headers=_headers(),
            json={"action": "fetch_hd", "captureId": capture_id},
        )
        data = r.json()
        b64 = data.pop("jpegBase64", None)
        summary = json.dumps(data, ensure_ascii=False)
        if b64:
            return [
                TextContent(type="text", text=summary),
                Image(data=base64.b64decode(b64), format="jpeg").to_image_content(),
            ]
        return [TextContent(type="text", text=summary)]


@mcp.tool()
async def glasses_list_captures(limit: int = 5) -> str:
    """列出眼镜存储中最近的拍照/录像记录及其 captureId、时间戳和是否已缓存高清原图。"""
    async with httpx.AsyncClient(timeout=15.0) as client:
        r = await client.post(
            f"{_base_url()}/internal/glasses/camera",
            headers=_headers(),
            json={"action": "list", "limit": max(1, min(limit, 20))},
        )
        return json.dumps(r.json(), ensure_ascii=False, indent=2)


@mcp.tool()
async def glasses_start_video(hyperlapse: bool = False) -> str:
    """控制眼镜开始录制视频（默认普通视频，hyperlapse=True 为延时摄影）。"""
    async with httpx.AsyncClient(timeout=15.0) as client:
        r = await client.post(
            f"{_base_url()}/internal/glasses/camera",
            headers=_headers(),
            json={"action": "video_start", "hyperlapse": hyperlapse},
        )
        return json.dumps(r.json(), ensure_ascii=False)


@mcp.tool()
async def glasses_stop_video() -> str:
    """控制眼镜停止当前正在录制的视频。"""
    async with httpx.AsyncClient(timeout=15.0) as client:
        r = await client.post(
            f"{_base_url()}/internal/glasses/camera",
            headers=_headers(),
            json={"action": "video_stop"},
        )
        return json.dumps(r.json(), ensure_ascii=False)


if __name__ == "__main__":
    mcp.run("stdio")
