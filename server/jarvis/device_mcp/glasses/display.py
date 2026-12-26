from __future__ import annotations

import base64
import json
from pathlib import Path

import httpx

from . import service
from ..client import post_json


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
async def glasses_hud_close() -> str:
    """关闭眼镜镜片上的提词器 HUD 显示。"""
    data = await post_json("/internal/glasses/hud", {"close": True}, timeout=6.0)
    return json.dumps(data, ensure_ascii=False)


@service.tool("direct")
async def glasses_show_image(path: str) -> str:
    """将 Mac 上指定的 PNG 或 JPEG 结果图送到镜片，使用绝对路径。返回文字按钮可关闭图片。displayed 为空表示未确认实际显示。"""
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
            "_timeout": 22,
        }, timeout=25)
    except httpx.HTTPError:
        data = {"ok": False, "error": "DISPLAY_UNCONFIRMED"}
    data.setdefault("displayed", None)
    return json.dumps(data, ensure_ascii=False)
