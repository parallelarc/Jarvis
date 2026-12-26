"""Device tools for the glasses microphone, display, camera, settings and virtual band."""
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

mcp = MCPServer("jarvis_glasses")


def _headers() -> dict[str, str]:
    tok = os.getenv("JARVIS_TOKEN", "").strip()
    if not tok:
        p = Path(os.getenv("JARVIS_TOKEN_FILE", str(DEFAULT_TOKEN_FILE)))
        tok = p.read_text().strip() if p.is_file() else ""
    return {"Authorization": f"Bearer {tok}"}


def _base_url() -> str:
    port = int(os.getenv("JARVIS_PORT", str(DEFAULT_PORT)))
    return f"http://127.0.0.1:{port}"


async def _post_json(path: str, payload: dict[str, Any], timeout: float = 15.0) -> dict[str, Any]:
    async with httpx.AsyncClient(timeout=timeout) as client:
        r = await client.post(f"{_base_url()}{path}", headers=_headers(), json=payload)
        return r.json()


@mcp.tool()
async def glasses_status() -> str:
    """查看智能眼镜与手机桥接的实时连接状态、眼镜电量、眼镜盒电量、音量、佩戴状态、虚拟手环状态、固件版本与当前录音/播报状态。"""
    async with httpx.AsyncClient(timeout=6.0) as client:
        r = await client.get(f"{_base_url()}/api/v1/status", headers=_headers())
        r.raise_for_status()
        return json.dumps(r.json(), ensure_ascii=False, indent=2)


@mcp.tool()
async def glasses_listen_again() -> str:
    """用户似乎还没说完或你需要等用户答复时请求续听。当前回答结束后打开较长的眼镜收音窗口，可不作答。返回值仅表示已安排。"""
    return json.dumps(await _post_json("/internal/glasses/listen", {}, timeout=5.0), ensure_ascii=False)


@mcp.tool()
async def glasses_hud_show(text: str, size_sp: int = 28, page: int = 0) -> str:
    """在 Meta Ray-Ban Display 眼镜镜片（原生提词器 HUD）上投送中文提示或长文内容。超长文本会自动按镜片可视宽度分页并显示页码（如 1/3），不会截断末尾内容。"""
    data = await _post_json(
        "/internal/glasses/hud",
        {"text": text, "sizeSp": max(24, min(size_sp, 56)), "page": max(0, int(page)), "paged": True},
        timeout=6.0,
    )
    return json.dumps(data, ensure_ascii=False)


@mcp.tool()
async def glasses_hud_page(action: str = "next", page: int = 0) -> str:
    """控制眼镜镜片 HUD 多页内容的翻页：action 可取 'next'（下一页）、'prev'（上一页）、'first'（第一页）、'last'（最后一页）、'goto'（跳转到 0 基页码 page）或 'close'（关屏）。"""
    clean_act = action.strip().lower()
    if clean_act not in ("next", "prev", "first", "last", "goto", "close"):
        clean_act = "next"
    data = await _post_json(
        "/internal/glasses/hud",
        {"action": clean_act, "page": max(0, int(page))},
        timeout=6.0,
    )
    return json.dumps(data, ensure_ascii=False)


@mcp.tool()
async def glasses_hud_close() -> str:
    """关闭眼镜镜片上的提词器 HUD 显示。"""
    data = await _post_json("/internal/glasses/hud", {"close": True}, timeout=6.0)
    return json.dumps(data, ensure_ascii=False)


@mcp.tool()
async def glasses_speak(text: str, voice_id: str = "") -> str:
    """按佩戴者要求通过眼镜朗读中文。可选传 voice_id ('xiaoxiao'|'xiaoyi'|'yunxi'|'yunjian') 临时指定男女音色。"""
    payload: dict[str, Any] = {"text": text}
    if voice_id.strip():
        payload["voiceId"] = voice_id.strip()
    data = await _post_json("/internal/glasses/speak", payload, timeout=45.0)
    return json.dumps(data, ensure_ascii=False)


@mcp.tool()
async def glasses_take_photo(high_res: bool = False) -> list[TextContent | ImageContent]:
    """按需拍摄眼镜当前视角，返回清晰图像与 captureId。辨认小字可设 high_res=True。可能需要 Wi-Fi 导图，未取得清晰图时返回失败。"""
    data = await _post_json(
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


@mcp.tool()
async def glasses_capture_video_clip(duration_sec: int = 4, extract_frames: int = 4) -> list[TextContent | ImageContent]:
    """请求眼镜录制短视频并返回关键帧。仅收到抽帧时无法确认完整视频和声音。"""
    dur = max(2, min(int(duration_sec), 15))
    n_frames = max(1, min(int(extract_frames), 6))
    data = await _post_json(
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


@mcp.tool()
async def glasses_get_latest_photo(high_res: bool = False) -> list[TextContent | ImageContent]:
    """读取眼镜最新拍摄的照片，包括已导入手机的眼镜照片。不会选择其他手机相册内容。"""
    data = await _post_json(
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


@mcp.tool()
async def glasses_get_hd_photo(capture_id: str = "latest") -> list[TextContent | ImageContent]:
    """按 capture_id 取回眼镜高清照片的 JPEG，传 latest 表示最新一张。实际分辨率以返回图像为准。"""
    data = await _post_json(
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


@mcp.tool()
async def glasses_list_captures(limit: int = 5, offset: int = 0) -> str:
    """按时间倒序列出眼镜拍摄记录，含已导入手机的记录。用 offset 分页查找更早的 captureId。"""
    data = await _post_json(
        "/internal/glasses/camera",
        {"action": "list", "limit": max(1, min(limit, 20)), "offset": max(0, offset)},
        timeout=15.0,
    )
    return json.dumps(data, ensure_ascii=False, indent=2)


@mcp.tool()
async def glasses_start_video(hyperlapse: bool = False) -> str:
    """控制眼镜开始录制视频（默认普通视频，hyperlapse=True 为延时摄影）。"""
    data = await _post_json(
        "/internal/glasses/camera",
        {"action": "video_start", "hyperlapse": hyperlapse},
        timeout=15.0,
    )
    return json.dumps(data, ensure_ascii=False)


@mcp.tool()
async def glasses_stop_video() -> str:
    """控制眼镜停止当前正在录制的视频。"""
    data = await _post_json("/internal/glasses/camera", {"action": "video_stop"}, timeout=15.0)
    return json.dumps(data, ensure_ascii=False)


# ---------------- Native Glasses Hardware Controls ----------------


@mcp.tool()
async def glasses_get_volume() -> str:
    """读取眼镜当前音量百分比（0~100）。"""
    data = await _post_json("/internal/glasses/control", {"action": "volume_get"}, timeout=10.0)
    return json.dumps(data, ensure_ascii=False)


@mcp.tool()
async def glasses_set_volume(percent: int) -> str:
    """设置眼镜扬声器与提示音音量百分比（0~100）。"""
    clean = max(0, min(int(percent), 100))
    data = await _post_json("/internal/glasses/control", {"action": "volume_set", "percent": clean}, timeout=12.0)
    return json.dumps(data, ensure_ascii=False)


@mcp.tool()
async def glasses_get_brightness() -> str:
    """读取 Meta Ray-Ban Display 镜片屏幕当前亮度百分比与自动亮度状态。"""
    data = await _post_json("/internal/glasses/control", {"action": "brightness_get"}, timeout=10.0)
    return json.dumps(data, ensure_ascii=False)


@mcp.tool()
async def glasses_set_brightness(percent: int = 60, auto: bool = False) -> str:
    """调节 Meta Ray-Ban Display 镜片屏幕亮度（1~100），或设 auto=True 切回自动环境光亮度。"""
    clean = max(1, min(int(percent), 100))
    data = await _post_json(
        "/internal/glasses/control",
        {"action": "brightness_set", "percent": clean, "auto": bool(auto)},
        timeout=12.0,
    )
    return json.dumps(data, ensure_ascii=False)


@mcp.tool()
async def glasses_set_dnd(enabled: bool) -> str:
    """开启或关闭眼镜原生勿扰模式（Do Not Disturb）。"""
    data = await _post_json("/internal/glasses/control", {"action": "dnd_set", "enabled": bool(enabled)}, timeout=12.0)
    return json.dumps(data, ensure_ascii=False)


@mcp.tool()
async def glasses_navigate(destination: str, travel_mode: str = "WALKING") -> str:
    """在 Meta Ray-Ban Display 镜片上启动原生转向导航（travel_mode 可选 WALKING / DRIVING / BICYCLING / TRANSIT）。"""
    data = await _post_json(
        "/internal/glasses/control",
        {"action": "display_navigate", "destination": destination, "travelMode": travel_mode, "_timeout": 18.0},
        timeout=20.0,
    )
    return json.dumps(data, ensure_ascii=False)


@mcp.tool()
async def glasses_stop_navigation() -> str:
    """停止 Display 镜片上正在进行的导航。"""
    data = await _post_json("/internal/glasses/control", {"action": "display_stop_navigation"}, timeout=12.0)
    return json.dumps(data, ensure_ascii=False)


@mcp.tool()
async def glasses_open_url(url: str) -> str:
    """在 Meta Ray-Ban Display 内置镜片浏览器中打开网页 URL。"""
    data = await _post_json("/internal/glasses/control", {"action": "display_open_url", "url": url}, timeout=15.0)
    return json.dumps(data, ensure_ascii=False)


# ---------------- Software Virtual Neural Band Controls ----------------


@mcp.tool()
async def glasses_band_status() -> str:
    """查看软件「虚拟 Neural Band」手环模拟器的连接与手势订阅状态（用于替代损坏的物理手环操控 Display HUD）。"""
    data = await _post_json("/internal/glasses/band", {"action": "status"}, timeout=10.0)
    return json.dumps(data, ensure_ascii=False, indent=2)


@mcp.tool()
async def glasses_band_gesture(gesture: str, repeat: int = 1) -> str:
    """通过软件虚拟手环向 Display 眼镜注入原生 HUD 控制手势。
    gesture 可选值：
    - 'wake'：双击唤醒或休眠镜片屏幕
    - 'apps'：长按打开应用抽屉
    - 'select'：单击确认当前选中项（在相机取景器内为按下快门）
    - 'back'：返回上一级（在相机取景器内为退出相机）
    - 'scroll_up' / 'scroll_down' / 'scroll_left' / 'scroll_right'：四向滑动浏览菜单（在取景器内上下滑为变焦）
    - 'assistant'：唤醒眼镜机内助手
    """
    data = await _post_json(
        "/internal/glasses/band",
        {"action": "gesture", "gesture": gesture, "repeat": max(1, min(int(repeat), 10)), "_timeout": 20.0},
        timeout=22.0,
    )
    return json.dumps(data, ensure_ascii=False)


@mcp.tool()
async def glasses_band_open_camera() -> str:
    """通过软件虚拟手环唤醒 Display 镜片屏幕并直接拉起原生相机实时取景器（Viewfinder），方便佩戴者在镜片上取景构图，或配合 glasses_band_gesture('scroll_up'/'select'/'back') 变焦与按快门。"""
    data = await _post_json(
        "/internal/glasses/band",
        {"action": "open_camera", "_timeout": 18.0},
        timeout=20.0,
    )
    return json.dumps(data, ensure_ascii=False)


@mcp.tool()
async def glasses_band_take_photo(high_res: bool = False) -> list[TextContent | ImageContent]:
    """通过手环控制接口请求拍摄第一视角照片。取图可能需要 Wi-Fi，辨认小字可设 high_res=True。"""
    timeout_s = 95.0 if high_res else 35.0
    data = await _post_json(
        "/internal/glasses/band",
        {
            "action": "take_photo",
            "highRes": bool(high_res),
            "_timeout": timeout_s,
        },
        timeout=timeout_s + 5.0,
    )
    b64 = data.pop("jpegBase64", None)
    summary = json.dumps(data, ensure_ascii=False)
    if b64:
        return [
            TextContent(type="text", text=summary),
            Image(data=base64.b64decode(b64), format="jpeg").to_image_content(),
        ]
    return [TextContent(type="text", text=summary)]


if __name__ == "__main__":
    mcp.run("stdio")
