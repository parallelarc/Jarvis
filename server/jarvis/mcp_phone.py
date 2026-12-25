"""Resident jarvis_phone MCP Server.

Exposes the paired Android phone's real-time sensing & actions to Codex over local jarvisd:
- Real-time GPS coordinates & geocoded street address
- Local weather & phone system calendar (with native Display HUD cards)
- Media playback inspection, transport controls (pause/resume/next/previous), and music search/play
- Active phone notifications / chat messages (WeChat, SMS, WhatsApp, Telegram, etc.) and 1-step inline reply
- Phone call history, placing phone/WhatsApp calls, sending SMS, opening phone map directions, and Find My Phone ring.
"""
from __future__ import annotations

import json
import os
from pathlib import Path
from typing import Any

import httpx
from mcp.server.mcpserver import MCPServer

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_TOKEN_FILE = REPO_ROOT / "secrets" / "jarvis.token"
DEFAULT_PORT = 18768

mcp = MCPServer("jarvis_phone")


def _headers() -> dict[str, str]:
    tok = os.getenv("JARVIS_TOKEN", "").strip()
    if not tok:
        p = Path(os.getenv("JARVIS_TOKEN_FILE", str(DEFAULT_TOKEN_FILE)))
        tok = p.read_text().strip() if p.is_file() else ""
    return {"Authorization": f"Bearer {tok}"}


def _base_url() -> str:
    port = int(os.getenv("JARVIS_PORT", str(DEFAULT_PORT)))
    return f"http://127.0.0.1:{port}"


async def _phone_rpc(payload: dict[str, Any], timeout: float = 20.0) -> str:
    body = {**payload, "_timeout": max(5.0, timeout - 2.0)}
    async with httpx.AsyncClient(timeout=timeout) as client:
        r = await client.post(f"{_base_url()}/internal/phone/control", headers=_headers(), json=body)
        return json.dumps(r.json(), ensure_ascii=False, indent=2)


@mcp.tool()
async def phone_status() -> str:
    """查看随身 Android 手机的电量、充电状态、Wi-Fi/5G 网络状态、响铃/静音模式以及局域网和 Tailscale IP。"""
    return await _phone_rpc({"action": "status"}, timeout=10.0)


@mcp.tool()
async def phone_location() -> str:
    """获取佩戴者随身手机的实时 GPS 经纬度坐标、定位精度（米）与当前街道地址（出门找附近餐厅、步行路线或定位时调用）。"""
    return await _phone_rpc({"action": "location"}, timeout=18.0)


@mcp.tool()
async def phone_weather(place: str = "", days: int = 3) -> str:
    """查询当前位置（place 留空自动用手机 GPS）或指定城市的天气预报，并在眼镜屏幕上同步弹出原生天气卡片。"""
    return await _phone_rpc({"action": "weather", "place": place, "days": max(1, min(int(days), 7))}, timeout=18.0)


@mcp.tool()
async def phone_calendar(from_days: int = 0, days: int = 1) -> str:
    """读取手机系统日历中的日程安排（from_days=0 为今天，1 为明天），并在眼镜屏幕上展示日程卡片。"""
    return await _phone_rpc(
        {"action": "calendar", "fromDays": int(from_days), "days": max(1, min(int(days), 14))},
        timeout=15.0,
    )


@mcp.tool()
async def phone_now_playing() -> str:
    """查看手机当前正在播放的音乐/播客 App、曲目名称、歌手与播放状态。"""
    return await _phone_rpc({"action": "media_now_playing"}, timeout=10.0)


@mcp.tool()
async def phone_media_control(control: str) -> str:
    """控制手机媒体播放。control 可选：'pause'（暂停）、'resume'（继续播放）、'next'（下一首）、'previous'（上一首）、'stop'、'restart'。"""
    return await _phone_rpc({"action": "media_control", "control": control}, timeout=12.0)


@mcp.tool()
async def phone_media_play(query: str, app: str = "") -> str:
    """在手机音乐播放器（如 Spotify 等，app 可留空自动选最近播放器）搜索并播放指定歌曲、歌手或歌单。"""
    return await _phone_rpc({"action": "media_play", "query": query, "app": app}, timeout=20.0)


@mcp.tool()
async def phone_notifications_list() -> str:
    """读取手机通知栏当前收到的即时通讯与聊天通知列表（含发送者、App 名称、最近消息内容以及是否支持快捷回复）。"""
    return await _phone_rpc({"action": "notifications_list"}, timeout=12.0)


@mcp.tool()
async def phone_notification_reply(text: str, target: str = "") -> str:
    """直接通过手机通知栏快捷回复消息。target 可传联系人姓名、App 名或会话 key（留空则默认回复最新一条可回复通知）。"""
    return await _phone_rpc({"action": "notifications_reply", "target": target, "text": text}, timeout=15.0)


@mcp.tool()
async def phone_recent_calls(count: int = 10, missed_only: bool = False) -> str:
    """查看手机最近的通话记录（设 missed_only=True 仅查看未接来电）。"""
    return await _phone_rpc(
        {"action": "calls_recent", "count": max(1, min(int(count), 30)), "missedOnly": bool(missed_only)},
        timeout=12.0,
    )


@mcp.tool()
async def phone_place_call(who: str, kind: str = "", whatsapp: bool = False) -> str:
    """用手机拨打电话（或设 whatsapp=True 拨打 WhatsApp 语音）。who 可传通讯录姓名或电话号码。"""
    return await _phone_rpc(
        {"action": "call_place", "who": who, "kind": kind, "whatsApp": bool(whatsapp)},
        timeout=25.0,
    )


@mcp.tool()
async def phone_send_sms(who: str, message: str, kind: str = "") -> str:
    """用手机向通讯录联系人姓名或电话号码发送短信。"""
    return await _phone_rpc(
        {"action": "sms_send", "who": who, "message": message, "kind": kind},
        timeout=25.0,
    )


@mcp.tool()
async def phone_directions(destination: str, mode: str = "walking") -> str:
    """在手机地图 App 中打开前往 destination 的路线导航（mode 可选 walking / driving / bicycling / transit）。"""
    return await _phone_rpc({"action": "directions", "destination": destination, "mode": mode}, timeout=12.0)


@mcp.tool()
async def phone_find_ring(stop: bool = False) -> str:
    """让随身手机最大音量响铃以便找手机（stop=True 停止响铃）。"""
    return await _phone_rpc({"action": "find_phone", "stop": bool(stop)}, timeout=10.0)


if __name__ == "__main__":
    mcp.run("stdio")
