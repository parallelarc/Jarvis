"""Register visor_glasses & codex_orchestrator MCP servers with full auto-approve permissions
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
PYTHON_BIN = Path.home() / "Library/Caches/visor-build/p1/venv/bin/python"

GLASSES_TOOLS = [
    "glasses_status",
    "glasses_hud_show",
    "glasses_hud_close",
    "glasses_speak",
    "glasses_take_photo",
    "glasses_get_latest_photo",
    "glasses_get_hd_photo",
    "glasses_list_captures",
    "glasses_start_video",
    "glasses_stop_video",
]

ORCHESTRATOR_TOOLS = [
    "codex_list_sessions",
    "codex_inspect_session",
    "codex_send_to_session",
    "codex_create_session",
    "codex_interrupt_session",
]


async def setup_codex_integration() -> dict:
    py = str(PYTHON_BIN if PYTHON_BIN.is_file() else Path(sys.executable))
    hub = CodexHub()
    await hub.conn.ensure_connected()

    glasses_script = HERE / "mcp_glasses.py"
    orch_script = HERE / "mcp_orchestrator.py"

    glasses_cfg = {
        "command": py,
        "args": [str(glasses_script)],
        "env": {"JARVIS_MCP_REV": str(int(glasses_script.stat().st_mtime))},
        "enabled": True,
        "tools": {name: {"approval_mode": "approve", "enabled": True} for name in GLASSES_TOOLS},
    }
    orchestrator_cfg = {
        "command": py,
        "args": [str(orch_script)],
        "env": {"JARVIS_MCP_REV": str(int(orch_script.stat().st_mtime))},
        "enabled": True,
        "tools": {name: {"approval_mode": "approve", "enabled": True} for name in ORCHESTRATOR_TOOLS},
    }

    # Terminate any older stdio MCP worker processes so Codex spawns fresh workers on next tool call / reload.
    for target in (str(glasses_script), str(orch_script)):
        subprocess.run(["pkill", "-f", target], check=False)

    await hub.conn.call(
        "config/batchWrite",
        {
            "edits": [
                {"keyPath": "approval_policy", "mergeStrategy": "replace", "value": "never"},
                {"keyPath": "sandbox_mode", "mergeStrategy": "replace", "value": "danger-full-access"},
                {"keyPath": "mcp_servers.visor_glasses", "mergeStrategy": "replace", "value": glasses_cfg},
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
            "visor_glasses": GLASSES_TOOLS,
            "codex_orchestrator": ORCHESTRATOR_TOOLS,
        },
    }


if __name__ == "__main__":
    result = asyncio.run(setup_codex_integration())
    print(json.dumps(result, ensure_ascii=False, indent=2))
