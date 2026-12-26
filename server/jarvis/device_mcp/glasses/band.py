from __future__ import annotations

import base64
import json

from mcp.server.mcpserver import Image
from mcp.types import ImageContent, TextContent

from . import service
from ..client import post_json


@service.tool("read")
async def glasses_band_status() -> str:
    """查看内部虚拟手环的连接与手势订阅状态。"""
    data = await post_json("/internal/glasses/band", {"action": "status"}, timeout=10.0)
    return json.dumps(data, ensure_ascii=False, indent=2)


@service.tool("prompt")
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
    data = await post_json(
        "/internal/glasses/band",
        {"action": "gesture", "gesture": gesture, "repeat": max(1, min(int(repeat), 10)), "_timeout": 20.0},
        timeout=22.0,
    )
    return json.dumps(data, ensure_ascii=False)


@service.tool("prompt")
async def glasses_band_open_camera() -> str:
    """通过软件虚拟手环唤醒 Display 镜片屏幕并直接拉起原生相机实时取景器（Viewfinder），方便佩戴者在镜片上取景构图，或配合 glasses_band_gesture('scroll_up'/'select'/'back') 变焦与按快门。"""
    data = await post_json(
        "/internal/glasses/band",
        {"action": "open_camera", "_timeout": 18.0},
        timeout=20.0,
    )
    return json.dumps(data, ensure_ascii=False)


@service.tool("direct")
async def glasses_band_take_photo(high_res: bool = False) -> list[TextContent | ImageContent]:
    """通过手环控制接口请求拍摄第一视角照片。取图可能需要 Wi-Fi，辨认小字可设 high_res=True。"""
    timeout_s = 95.0 if high_res else 35.0
    data = await post_json(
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
