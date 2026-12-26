"""Stable stdio entry point for the jarvis_phone MCP service."""
from device_mcp.phone import service

mcp = service.mcp

if __name__ == "__main__":
    mcp.run("stdio")
