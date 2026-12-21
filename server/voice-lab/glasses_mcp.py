"""The Visor stdio MCP server. No credentials or other network listeners."""
import asyncio
import json
import sys
from mcp.server.fastmcp import FastMCP
from mcp import types

mcp = FastMCP("visor_glasses", log_level="ERROR")


async def request(tool, **args) -> types.CallToolResult:
    reader, writer = await asyncio.open_unix_connection(sys.argv[1], limit=8 * 1024 * 1024)
    try:
        writer.write(json.dumps({"tool": tool, "arguments": args}).encode() + b"\n")
        await writer.drain()
        reply = json.loads(await reader.readline())
    finally:
        writer.close()
        await writer.wait_closed()
    content = [types.TextContent(type="text", text=json.dumps(reply["result"], ensure_ascii=False))]
    if data := reply.get("jpeg"):
        content.append(types.ImageContent(type="image", data=data, mimeType="image/jpeg"))
    return types.CallToolResult(content=content, isError=reply["error"])


@mcp.tool()
async def get_status() -> types.CallToolResult:
    """Read current glasses battery, charging case, volume, camera and storage from the paired phone."""
    return await request("get_status")


@mcp.tool()
async def look_at_view() -> types.CallToolResult:
    """Request a fresh camera image of the wearer's view. Returns JPEG content. No gallery save requested.
    The 3P firmware may return no_image. take_photo uses the separate gallery shutter."""
    return await request("look_at_view")


@mcp.tool()
async def take_photo() -> types.CallToolResult:
    """Press the glasses shutter to save a photo. Returns the matching JPEG preview when available.
    started means shutter acknowledged without a preview. unconfirmed does not rule out a saved photo."""
    return await request("take_photo")


@mcp.tool()
async def list_device_tools() -> types.CallToolResult:
    """Discover native tools and argument schemas advertised by this glasses firmware during the current interaction."""
    return await request("list_device_tools")


@mcp.tool()
async def call_device_tool(name: str, arguments: dict) -> types.CallToolResult:
    """Invoke a native glasses tool using its full name and object arguments from list_device_tools."""
    return await request("call_device_tool", name=name, arguments=arguments)


if __name__ == "__main__":
    mcp.run(transport="stdio")
