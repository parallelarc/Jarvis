"""Register the glasses service without changing other Codex settings."""
from __future__ import annotations

import asyncio
import hashlib
import os
from pathlib import Path
import sys

from codex_hub import CodexHub
from runtime_paths import TOKEN_FILE
from device_mcp.glasses import service as glasses
from device_mcp.registry import DeviceService

HERE = Path(__file__).resolve().parent
SERVICES = {glasses: HERE / "mcp_glasses.py"}


def _revision(script: Path) -> str:
    """The stdio entry point may be unchanged when the imported implementations change."""
    digest = hashlib.sha256(script.read_bytes())
    for source in sorted((HERE / "device_mcp").rglob("*.py")):
        digest.update(source.relative_to(HERE).as_posix().encode())
        digest.update(source.read_bytes())
    return digest.hexdigest()[:16]


def _server_cfg(py: str, script: Path, service: DeviceService) -> dict:
    env = {"JARVIS_MCP_REV": _revision(script)}
    if os.environ.get("JARVIS_PORT", "18768") != "18768":
        env["JARVIS_PORT"] = os.environ["JARVIS_PORT"]
    if "JARVIS_SECRETS_DIR" in os.environ or TOKEN_FILE != HERE.parents[1] / "secrets/jarvis.token":
        env["JARVIS_TOKEN_FILE"] = str(TOKEN_FILE)
    return {
        "command": py,
        "args": [str(script)],
        "env": env,
        "enabled": True,
        # Allow the longest timed capture (120s) and its transfer (335s) to return a receipt.
        "tool_timeout_sec": 480,
        "tools": service.tools,
    }


def registration_matches(actual: dict, expected: dict) -> bool:
    if any(actual.get(k) != expected[k] for k in ("command", "args", "env", "tool_timeout_sec")):
        return False
    # config/read omits enabled=true on individual tools.
    tools = actual.get("tools") or {}
    return (actual.get("enabled") is not False and tools.keys() == expected["tools"].keys()
            and all(tools[k].get("enabled") is not False
                    and tools[k].get("approval_mode") == v["approval_mode"]
                    for k, v in expected["tools"].items()))


async def setup_codex_integration(session) -> dict:
    # Keep the virtualenv path. Resolving its symlink would select the base interpreter.
    py = sys.executable
    edits = [
        {"keyPath": f"mcp_servers.{service.name}", "mergeStrategy": "replace",
         "value": _server_cfg(py, script, service)}
        for service, script in SERVICES.items()
    ]
    hub = CodexHub()
    hub.conn.admission = session.admit
    try:
        await hub.conn.ensure_connected()
        # An upgrade must not leave our obsolete stdio process enabled, nor own someone else's config.
        current = await hub.conn.call("config/read", {"includeLayers": False})
        servers = (current.get("config") or {}).get("mcp_servers") or {}
        edits = [edit for edit in edits if not registration_matches(
            servers.get(edit["keyPath"].split(".")[-1]) or {}, edit["value"])]
        legacy = servers.get("jarvis_phone") or {}
        if legacy.get("args") == [str(HERE / "mcp_phone.py")] and legacy.get("enabled") is not False:
            edits.append({"keyPath": "mcp_servers.jarvis_phone.enabled",
                          "mergeStrategy": "replace", "value": False})
        if edits:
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
    from cli_language import tr
    raise SystemExit(tr("请使用 jarvis start，只有上线的主机可以注册眼镜工具。"))
