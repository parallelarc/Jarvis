"""Register visor_glasses & codex_orchestrator MCP servers into the live Codex daemon,
hot-reload MCP configuration, and ensure the persistent 'Jarvis · 眼镜主控' Master Thread is ready.
"""
from __future__ import annotations

import asyncio
import json
from pathlib import Path
import sys

from codex_hub import CodexHub

HERE = Path(__file__).resolve().parent
PYTHON_BIN = Path.home() / "Library/Caches/visor-build/p1/venv/bin/python"


async def setup_codex_integration() -> dict:
    py = str(PYTHON_BIN if PYTHON_BIN.is_file() else Path(sys.executable))
    hub = CodexHub()
    await hub.conn.ensure_connected()

    glasses_cfg = {
        "command": py,
        "args": [str(HERE / "mcp_glasses.py")],
        "enabled": True,
    }
    orchestrator_cfg = {
        "command": py,
        "args": [str(HERE / "mcp_orchestrator.py")],
        "enabled": True,
    }

    await hub.conn.call(
        "config/batchWrite",
        {
            "edits": [
                {"keyPath": "mcp_servers.visor_glasses", "mergeStrategy": "replace", "value": glasses_cfg},
                {"keyPath": "mcp_servers.codex_orchestrator", "mergeStrategy": "replace", "value": orchestrator_cfg},
            ],
            "reloadUserConfig": True,
        },
    )
    await hub.conn.call("config/mcpServer/reload", {})
    master = await hub.ensure_master_thread()
    await hub.conn.close()
    return {"ok": True, "master_thread": master, "mcp_servers": ["visor_glasses", "codex_orchestrator"]}


if __name__ == "__main__":
    result = asyncio.run(setup_codex_integration())
    print(json.dumps(result, ensure_ascii=False, indent=2))
