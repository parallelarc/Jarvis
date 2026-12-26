"""Keep each MCP tool's Codex registration next to its implementation."""
from __future__ import annotations

from typing import Callable, Literal

from mcp.server.mcpserver import MCPServer


class DeviceService:
    def __init__(self, name: str) -> None:
        self.name = name
        self.mcp = MCPServer(name)
        self.tools: dict[str, dict] = {}

    def tool(self, access: Literal["read", "direct", "prompt"] = "prompt") -> Callable:
        """Only explicitly classified reads and device actions skip the Codex prompt."""
        def register(fn: Callable) -> Callable:
            name = fn.__name__
            if name in self.tools:
                raise ValueError(f"Duplicate tool {self.name}.{name}")
            registered = self.mcp.tool()(fn)
            self.tools[name] = {
                "approval_mode": "approve" if access in ("read", "direct") else "prompt",
                "enabled": True,
            }
            return registered

        return register
