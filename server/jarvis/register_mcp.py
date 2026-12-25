"""Register jarvis_glasses, jarvis_phone & codex_orchestrator MCP servers with full auto-approve permissions
into the live Codex daemon, set unrestricted approval/sandbox defaults, hot-reload MCP configuration,
and ensure the persistent 'Jarvis · 眼镜主控' Master Thread is ready.
"""
from __future__ import annotations

import asyncio
import json
from pathlib import Path
import subprocess
import sys

from codex_hub import CodexHub

HERE = Path(__file__).resolve().parent
PYTHON_BIN = Path.home() / "Library/Caches/jarvis-build/p1/venv/bin/python"

GLASSES_TOOLS = [
    "glasses_status",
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
    "glasses_timer_list",
    "glasses_timer_set",
    "glasses_timer_cancel",
    "glasses_captions_start",
    "glasses_captions_stop",
    "glasses_captions_read",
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

ORCHESTRATOR_TOOLS = [
    "codex_list_sessions",
    "codex_inspect_session",
    "codex_send_to_session",
    "codex_create_session",
    "codex_interrupt_session",
]


def _prune_legacy_visor_mcp_from_toml() -> None:
    cfg_path = Path.home() / ".codex/config.toml"
    if not cfg_path.is_file():
        return
    lines = cfg_path.read_text(encoding="utf-8").splitlines(keepends=True)
    out: list[str] = []
    skip = False
    for line in lines:
        stripped = line.strip()
        if stripped.startswith("[") and stripped.endswith("]"):
            header = stripped[1:-1].strip()
            skip = header.startswith("mcp_servers.visor_glasses") or header.startswith("mcp_servers.visor_phone")
        if not skip:
            out.append(line)
    new_text = "".join(out)
    if new_text != "".join(lines):
        cfg_path.write_text(new_text, encoding="utf-8")


def _server_cfg(py: str, script: Path, tools: list[str]) -> dict:
    return {
        "command": py,
        "args": [str(script)],
        "env": {"JARVIS_MCP_REV": str(int(script.stat().st_mtime))},
        "enabled": True,
        "tools": {name: {"approval_mode": "approve", "enabled": True} for name in tools},
    }


async def setup_codex_integration() -> dict:
    py = str(PYTHON_BIN if PYTHON_BIN.is_file() else Path(sys.executable))
    _prune_legacy_visor_mcp_from_toml()
    hub = CodexHub()
    await hub.conn.ensure_connected()

    glasses_script = HERE / "mcp_glasses.py"
    phone_script = HERE / "mcp_phone.py"
    orch_script = HERE / "mcp_orchestrator.py"

    glasses_cfg = _server_cfg(py, glasses_script, GLASSES_TOOLS)
    phone_cfg = _server_cfg(py, phone_script, PHONE_TOOLS)
    orchestrator_cfg = _server_cfg(py, orch_script, ORCHESTRATOR_TOOLS)

    # Terminate any older stdio MCP worker processes so Codex spawns fresh workers on next tool call / reload.
    for target in (str(glasses_script), str(phone_script), str(orch_script)):
        subprocess.run(["pkill", "-f", target], check=False)

    await hub.conn.call(
        "config/batchWrite",
        {
            "edits": [
                {"keyPath": "approval_policy", "mergeStrategy": "replace", "value": "never"},
                {"keyPath": "sandbox_mode", "mergeStrategy": "replace", "value": "danger-full-access"},
                {"keyPath": "mcp_servers.jarvis_glasses", "mergeStrategy": "replace", "value": glasses_cfg},
                {"keyPath": "mcp_servers.jarvis_phone", "mergeStrategy": "replace", "value": phone_cfg},
                {"keyPath": "mcp_servers.codex_orchestrator", "mergeStrategy": "replace", "value": orchestrator_cfg},
            ],
            "reloadUserConfig": True,
        },
    )
    await hub.conn.call("config/mcpServer/reload", {})
    master = await hub.ensure_master_thread()
    await hub.conn.close()
    return {
        "ok": True,
        "approval_policy": "never",
        "sandbox_mode": "danger-full-access",
        "master_thread": master,
        "mcp_servers": {
            "jarvis_glasses": GLASSES_TOOLS,
            "jarvis_phone": PHONE_TOOLS,
            "codex_orchestrator": ORCHESTRATOR_TOOLS,
        },
    }


if __name__ == "__main__":
    result = asyncio.run(setup_codex_integration())
    print(json.dumps(result, ensure_ascii=False, indent=2))
