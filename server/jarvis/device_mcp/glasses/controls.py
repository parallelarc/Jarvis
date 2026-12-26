from __future__ import annotations

import json

from . import service
from ..client import post_json


@service.tool("read")
async def glasses_get_volume() -> str:
    """读取眼镜当前音量百分比（0~100）。"""
    data = await post_json("/internal/glasses/control", {"action": "volume_get"}, timeout=10.0)
    return json.dumps(data, ensure_ascii=False)


@service.tool("direct")
async def glasses_set_volume(percent: int) -> str:
    """设置眼镜扬声器与提示音音量百分比（0~100）。"""
    clean = max(0, min(int(percent), 100))
    data = await post_json("/internal/glasses/control", {"action": "volume_set", "percent": clean}, timeout=12.0)
    return json.dumps(data, ensure_ascii=False)


@service.tool("read")
async def glasses_get_brightness() -> str:
    """读取 Meta Ray-Ban Display 镜片屏幕当前亮度百分比与自动亮度状态。"""
    data = await post_json("/internal/glasses/control", {"action": "brightness_get"}, timeout=10.0)
    return json.dumps(data, ensure_ascii=False)


@service.tool("direct")
async def glasses_set_brightness(percent: int = 60, auto: bool = False) -> str:
    """调节 Meta Ray-Ban Display 镜片屏幕亮度（1~100），或设 auto=True 切回自动环境光亮度。"""
    clean = max(1, min(int(percent), 100))
    data = await post_json(
        "/internal/glasses/control",
        {"action": "brightness_set", "percent": clean, "auto": bool(auto)},
        timeout=12.0,
    )
    return json.dumps(data, ensure_ascii=False)


@service.tool("direct")
async def glasses_set_dnd(enabled: bool) -> str:
    """开启或关闭眼镜原生勿扰模式（Do Not Disturb）。"""
    data = await post_json("/internal/glasses/control", {"action": "dnd_set", "enabled": bool(enabled)}, timeout=12.0)
    return json.dumps(data, ensure_ascii=False)


@service.tool("direct")
async def glasses_navigate(destination: str, travel_mode: str = "WALKING") -> str:
    """在 Meta Ray-Ban Display 镜片上启动原生转向导航（travel_mode 可选 WALKING / DRIVING / BICYCLING / TRANSIT）。"""
    data = await post_json(
        "/internal/glasses/control",
        {"action": "display_navigate", "destination": destination, "travelMode": travel_mode, "_timeout": 18.0},
        timeout=20.0,
    )
    return json.dumps(data, ensure_ascii=False)


@service.tool("direct")
async def glasses_stop_navigation() -> str:
    """停止 Display 镜片上正在进行的导航。"""
    data = await post_json("/internal/glasses/control", {"action": "display_stop_navigation"}, timeout=12.0)
    return json.dumps(data, ensure_ascii=False)


@service.tool("prompt")
async def glasses_open_url(url: str) -> str:
    """在 Meta Ray-Ban Display 内置镜片浏览器中打开网页 URL。"""
    data = await post_json("/internal/glasses/control", {"action": "display_open_url", "url": url}, timeout=15.0)
    return json.dumps(data, ensure_ascii=False)
