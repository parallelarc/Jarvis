"""Register the two device MCP servers without changing global Codex policy or unrelated servers.
"""
from __future__ import annotations

import asyncio
import json
from pathlib import Path
import sys

from codex_hub import CodexHub

HERE = Path(__file__).resolve().parent
PYTHON_BIN = Path.home() / "Library/Caches/jarvis-build/p1/venv/bin/python"

GLASSES_TOOLS = [
    "glasses_status",
    "glasses_listen_again",
    "glasses_hud_show",
    "glasses_hud_page",
    "glasses_hud_close",
    "glasses_speak",
    "glasses_take_photo",
    "glasses_capture_video_clip",
    "glasses_get_latest_photo",
    "glasses_get_hd_photo",
    "glasses_list_captures",
    "glasses_start_video",
    "glasses_stop_video",
    "glasses_get_volume",
    "glasses_set_volume",
    "glasses_get_brightness",
    "glasses_set_brightness",
    "glasses_set_dnd",
    "glasses_navigate",
    "glasses_stop_navigation",
    "glasses_open_url",
    "glasses_band_status",
    "glasses_band_gesture",
    "glasses_band_open_camera",
    "glasses_band_take_photo",
]

PHONE_TOOLS = [
    "phone_status",
    "phone_location",
    "phone_weather",
    "phone_calendar",
    "phone_now_playing",
    "phone_media_control",
    "phone_media_play",
    "phone_notifications_list",
    "phone_notification_reply",
    "phone_recent_calls",
    "phone_place_call",
    "phone_send_sms",
    "phone_directions",
    "phone_find_ring",
]

READ_ONLY_TOOLS = frozenset({
    "glasses_status", "glasses_get_latest_photo", "glasses_get_hd_photo",
    "glasses_list_captures", "glasses_get_volume", "glasses_get_brightness",
    "glasses_band_status",
    "phone_status", "phone_location", "phone_weather", "phone_calendar",
    "phone_now_playing", "phone_notifications_list", "phone_recent_calls",
})


# Capture tools are requested by Codex in the active glasses interaction. Sending content remains separate.
DIRECT_DEVICE_TOOLS = frozenset({
    "glasses_listen_again", "glasses_take_photo", "glasses_capture_video_clip",
    "glasses_start_video", "glasses_stop_video", "glasses_band_take_photo",
    "glasses_hud_show", "glasses_hud_close", "glasses_hud_page", "glasses_set_brightness",
    "glasses_set_volume", "glasses_set_dnd", "glasses_navigate", "glasses_stop_navigation",
    "phone_media_control", "phone_media_play",
})


def _server_cfg(py: str, script: Path, tools: list[str]) -> dict:
    return {
        "command": py,
        "args": [str(script)],
        "env": {"JARVIS_MCP_REV": str(int(script.stat().st_mtime))},
        "enabled": True,
        "tools": {
            name: {"approval_mode": "approve" if name in READ_ONLY_TOOLS | DIRECT_DEVICE_TOOLS else "prompt", "enabled": True}
            for name in tools
        },
    }


async def setup_codex_integration() -> dict:
    py = str(PYTHON_BIN if PYTHON_BIN.is_file() else Path(sys.executable))
    hub = CodexHub()
    await hub.conn.ensure_connected()

    glasses_script = HERE / "mcp_glasses.py"
    phone_script = HERE / "mcp_phone.py"

    glasses_cfg = _server_cfg(py, glasses_script, GLASSES_TOOLS)
    phone_cfg = _server_cfg(py, phone_script, PHONE_TOOLS)

    await hub.conn.call(
        "config/batchWrite",
        {
            "edits": [
                {"keyPath": "mcp_servers.jarvis_glasses", "mergeStrategy": "replace", "value": glasses_cfg},
                {"keyPath": "mcp_servers.jarvis_phone", "mergeStrategy": "replace", "value": phone_cfg},
            ],
            "reloadUserConfig": True,
        },
    )
    await hub.conn.call("config/mcpServer/reload", {})
    master = await hub.ensure_master_thread()
    await hub.conn.close()
    return {
        "ok": True,
        "master_thread": master,
        "mcp_servers": {
            "jarvis_glasses": GLASSES_TOOLS,
            "jarvis_phone": PHONE_TOOLS,
        },
    }


if __name__ == "__main__":
    result = asyncio.run(setup_codex_integration())
    print(json.dumps({name: len(names) for name, names in result["mcp_servers"].items()}))
