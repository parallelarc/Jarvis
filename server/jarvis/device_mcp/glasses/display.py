from __future__ import annotations

import base64
import json
from pathlib import Path

import httpx

from . import service
from ..client import post_json

# Allow for sending the file and Android's bounded wait for both card and image requests.
_IMAGE_RPC_SECONDS = 32
_IMAGE_GUIDANCE = {
    "DISPLAY_UNAVAILABLE": "请佩戴眼镜，手动打开眼镜里的 Jarvis 并等页面连接。",
    "DISPLAY_CONTROL_UNAVAILABLE": "眼镜的显示控制尚未就绪，稍后再试。",
    "VOICE_BUSY": "正在收音或播报，未切换镜片。不要打断当前对话。",
    "MANUAL_READING": "用户正在手动阅读，请保留当前页。",
    "IMAGE_BUSY": "上一张图片仍在传送，请按顺序投送。",
    "IMAGE_CANCELLED": "投图已中止，不要自动重试。",
    "INVALID_IMAGE": "图片无法解码，请使用有效的静态 PNG 或 JPEG。",
    "DISPLAY_CLOSE_TIMEOUT": "眼镜尚未收起文字页，未发送翻动手势。",
    "DISPLAY_OPEN_TIMEOUT": "眼镜未及时请求图片卡片，未确认显示。",
    "IMAGE_FETCH_TIMEOUT": "卡片已发送，图片数据未确认送达。",
    "DISPLAY_LOGIN_REQUIRED": "手机仍在使用旧版显示组件，请更新 Jarvis 手机端。",
    "DISPLAY_UNCONFIRMED": "未收到投图结果，不能确认镜片已显示。",
}


@service.tool("direct")
async def glasses_hud_show(text: str, size_sp: int = 28, page: int = 0) -> str:
    """在 Meta Ray-Ban Display 眼镜镜片上投送中文提示或长文内容。请先手动打开眼镜里的 Jarvis 全屏应用。发送成功不代表页面已绘制。超长文本会自动按镜片可视宽度分页并显示页码（如 1/3），不会截断末尾内容。"""
    data = await post_json(
        "/internal/glasses/hud",
        {"text": text, "sizeSp": max(24, min(size_sp, 56)), "page": max(0, int(page)), "paged": True},
        timeout=6.0,
    )
    return json.dumps(data, ensure_ascii=False)


@service.tool("direct")
async def glasses_hud_page(action: str = "next", page: int = 0) -> str:
    """控制眼镜镜片 HUD 多页内容的翻页：action 可取 'next'（下一页）、'prev'（上一页）、'first'（第一页）、'last'（最后一页）、'goto'（跳转到 0 基页码 page）或 'close'（关闭当前文稿）。"""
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
    """将 Mac 上指定的 PNG 或 JPEG 结果图送到镜片，使用绝对路径。无需登录 Meta。连续换图请逐张调用，等上一张返回后再发下一张。正常对话或投送文字可切回文稿。submitted 表示已提交，imageTransferred 表示图片传输完成。route=web 时 drawn=true 表示全屏页面已报告绘制。displayed 为空时不能声称用户已看到。"""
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
        if data.get("route") == "web" and data["error"] == "IMAGE_FETCH_TIMEOUT":
            data["message"] = "未收到全屏页面的图片绘制回执，未确认显示。"
        elif guidance := _IMAGE_GUIDANCE.get(data["error"]):
            data["message"] = guidance
    data.setdefault("displayed", None)
    return json.dumps(data, ensure_ascii=False)
