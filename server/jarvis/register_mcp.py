"""Register the glasses service without changing other Codex settings."""
from __future__ import annotations

import asyncio
import hashlib
import json
from pathlib import Path
import sys

from codex_hub import CodexHub
from device_mcp.glasses import service as glasses
from device_mcp.registry import DeviceService

HERE = Path(__file__).resolve().parent
PYTHON_BIN = Path.home() / "Library/Caches/jarvis-build/p1/venv/bin/python"
SERVICES = {glasses: HERE / "mcp_glasses.py"}


def _revision(script: Path) -> str:
    """The stdio entry point may be unchanged when the imported implementations change."""
    digest = hashlib.sha256(script.read_bytes())
    for source in sorted((HERE / "device_mcp").rglob("*.py")):
        digest.update(source.relative_to(HERE).as_posix().encode())
        digest.update(source.read_bytes())
    return digest.hexdigest()[:16]


def _server_cfg(py: str, script: Path, service: DeviceService) -> dict:
    return {
        "command": py,
        "args": [str(script)],
        "env": {"JARVIS_MCP_REV": _revision(script)},
        "enabled": True,
        # Allow the longest timed capture (120s) and its transfer (335s) to return a receipt.
        "tool_timeout_sec": 480,
        "tools": service.tools,
    }


async def setup_codex_integration() -> dict:
    py = str(PYTHON_BIN if PYTHON_BIN.is_file() else Path(sys.executable))
    edits = [
        {"keyPath": f"mcp_servers.{service.name}", "mergeStrategy": "replace",
         "value": _server_cfg(py, script, service)}
        for service, script in SERVICES.items()
    ]
    hub = CodexHub()
    try:
        await hub.conn.ensure_connected()
        # An upgrade must not leave our obsolete stdio process enabled, nor own someone else's config.
        current = await hub.conn.call("config/read", {"includeLayers": False})
        servers = (current.get("config") or {}).get("mcp_servers") or {}
        legacy = servers.get("jarvis_phone") or {}
        if legacy.get("args") == [str(HERE / "mcp_phone.py")] and legacy.get("enabled") is not False:
            edits.append({"keyPath": "mcp_servers.jarvis_phone.enabled",
                          "mergeStrategy": "replace", "value": False})
        await hub.conn.call("config/batchWrite", {"edits": edits, "reloadUserConfig": True})
        await hub.conn.call("config/mcpServer/reload", {})
        master = await hub.ensure_master_thread()
    finally:
        await hub.conn.close()
    return {
        "ok": True,
        "master_thread": master,
        "mcp_servers": {service.name: list(service.tools) for service in SERVICES},
    }


if __name__ == "__main__":
    result = asyncio.run(setup_codex_integration())
    print(json.dumps({name: len(names) for name, names in result["mcp_servers"].items()}))
