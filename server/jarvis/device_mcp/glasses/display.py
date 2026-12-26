from __future__ import annotations

import base64
import json
from pathlib import Path

import httpx

from . import service
from ..client import post_json

# Leave room for Android first-use approval, install and display startup.
_IMAGE_RPC_SECONDS = 375
_IMAGE_GUIDANCE = {
    "DISPLAY_LOGIN_REQUIRED": "请在手机 Jarvis 的「我的 → 眼镜 → Meta 账户」检查登录，登录后重新请求显示图片。",
    "DISPLAY_SETUP_NETWORK": "显示组件无法连接 Meta，请检查手机网络后重试。",
    "DISPLAY_COMPONENT_UNAVAILABLE": "Meta 未向当前账户和眼镜提供显示组件。",
    "DISPLAY_SETUP_DECLINED": "用户未允许设置，停止本次投图。",
    "DISPLAY_CONFIRMATION_TIMEOUT": "手机确认超时。重新请求时，请在手机上确认首次设置。",
    "DISPLAY_SETUP_FAILED": "图片显示设置失败，请查看手机提示并检查眼镜连接。",
    "DISPLAY_OPEN_TIMEOUT": "图片显示请求超时，未确认画面。",
    "DISPLAY_SESSION_FAILED": "未能连接眼镜显示组件，请检查佩戴和连接。",
    "DISPLAY_COMPONENT_NOT_READY": "眼镜显示组件尚未就绪。",
    "DISPLAY_UNCONFIRMED": "未收到投图结果，不能确认镜片已显示。",
}


@service.tool("direct")
async def glasses_hud_show(text: str, size_sp: int = 28, page: int = 0) -> str:
    """在 Meta Ray-Ban Display 眼镜镜片（原生提词器 HUD）上投送中文提示或长文内容。超长文本会自动按镜片可视宽度分页并显示页码（如 1/3），不会截断末尾内容。"""
    data = await post_json(
        "/internal/glasses/hud",
        {"text": text, "sizeSp": max(24, min(size_sp, 56)), "page": max(0, int(page)), "paged": True},
        timeout=6.0,
    )
    return json.dumps(data, ensure_ascii=False)


@service.tool("direct")
async def glasses_hud_page(action: str = "next", page: int = 0) -> str:
    """控制眼镜镜片 HUD 多页内容的翻页：action 可取 'next'（下一页）、'prev'（上一页）、'first'（第一页）、'last'（最后一页）、'goto'（跳转到 0 基页码 page）或 'close'（关屏）。"""
    clean_act = action.strip().lower()
    if clean_act not in ("next", "prev", "first", "last", "goto", "close"):
        return json.dumps({"ok": False, "error": "INVALID_PAGE_ACTION"})
    data = await post_json(
        "/internal/glasses/hud",
        {"action": clean_act, "page": max(0, int(page))},
        timeout=6.0,
    )
    return json.dumps(data, ensure_ascii=False)


@service.tool("direct")
async def glasses_show_image(path: str) -> str:
    """将 Mac 上指定的 PNG 或 JPEG 结果图送到镜片，使用绝对路径。首次设置可能需要佩戴者在手机上确认。返回文字按钮可关闭图片。displayed 为空表示未确认实际显示。"""
    file = Path(path)
    try:
        if not file.is_absolute() or not file.is_file():
            return json.dumps({"ok": False, "error": "LOCAL_FILE_REQUIRED"})
        with file.open("rb") as source:
            raw = source.read(8 * 1024 * 1024 + 1)
    except OSError:
        return json.dumps({"ok": False, "error": "IMAGE_UNREADABLE"})
    if len(raw) > 8 * 1024 * 1024:
        return json.dumps({"ok": False, "error": "IMAGE_TOO_LARGE"})
    if not raw.startswith((b"\x89PNG\r\n\x1a\n", b"\xff\xd8\xff")):
        return json.dumps({"ok": False, "error": "UNSUPPORTED_IMAGE"})
    try:
        data = await post_json("/internal/glasses/control", {
            "action": "show_image", "imageBase64": base64.b64encode(raw).decode("ascii"),
            "_timeout": _IMAGE_RPC_SECONDS,
        }, timeout=_IMAGE_RPC_SECONDS + 10)
    except httpx.HTTPError:
        data = {"ok": False, "error": "DISPLAY_UNCONFIRMED"}
    if not data.get("ok"):
        if not data.get("error"):
            data["error"] = "DISPLAY_UNCONFIRMED"
        if guidance := _IMAGE_GUIDANCE.get(data["error"]):
            data["message"] = guidance
    data.setdefault("displayed", None)
    return json.dumps(data, ensure_ascii=False)
