"""Stable stdio entry point for the jarvis_glasses MCP service."""
from device_mcp.glasses import service

mcp = service.mcp

if __name__ == "__main__":
    mcp.run("stdio")
