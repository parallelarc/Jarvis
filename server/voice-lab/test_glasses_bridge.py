import asyncio
import base64
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import AsyncMock
from glasses_bridge import GlassesBridge, MCP_PY


class BridgeTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.workspace = tempfile.TemporaryDirectory()
        self.bridge = GlassesBridge()
        await self.bridge.start(Path(self.workspace.name))
        self.path = self.bridge.server.sockets[0].getsockname()
        self.addAsyncCleanup(self.bridge.close)
        self.addCleanup(self.workspace.cleanup)

    async def request(self, tool, **arguments):
        reader, writer = await asyncio.open_unix_connection(self.path)
        writer.write(json.dumps(dict(tool=tool, arguments=arguments)).encode()+b"\n")
        await writer.drain()
        data = json.loads(await reader.readline())
        writer.close()
        await writer.wait_closed()
        return data

    async def test_tool_binding_and_cleanup(self):
        self.assertTrue((await self.request("take_photo"))["error"])
        shutter = AsyncMock(return_value=("preview", b"mock photo"))
        self.bridge.bound = {"take_photo":shutter}
        self.assertTrue((await self.request("get_status"))["error"])
        reply = await self.request("take_photo")
        self.assertEqual(base64.b64decode(reply["jpeg"]), b"mock photo")
        self.bridge.bound = None
        self.assertTrue((await self.request("take_photo"))["error"])
        shutter.assert_awaited_once_with()

    async def test_native_calls_forward_arguments(self):
        device = AsyncMock(return_value=("result", {"value":31}))
        self.bridge.bound = {"call_device_tool":device}
        args = dict(name="display.getVolume", arguments={})
        result = await self.request("call_device_tool", **args)
        device.assert_awaited_once_with(**args)
        self.assertEqual(result["result"]["value"], 31)

    @unittest.skipUnless(MCP_PY.is_file(), "Run setup.py for the stdio integration")
    async def test_mcp_stdio_image_and_discovery(self):
        self.bridge.bound = {"look_at_view":AsyncMock(return_value=("view", b"mock"))}
        script = """
import asyncio, sys
from mcp import ClientSession, StdioServerParameters
from mcp.client.stdio import stdio_client

async def run():
    params = StdioServerParameters(command=sys.executable, args=["glasses_mcp.py",sys.argv[1]])
    async with stdio_client(params) as (reader,writer):
        async with ClientSession(reader,writer) as session:
            await session.initialize()
            tools = {x.name for x in (await session.list_tools()).tools}
            assert tools == {"take_photo","look_at_view","get_status","list_device_tools","call_device_tool"}
            result = await session.call_tool("look_at_view",{})
            assert not result.isError and result.content[1].mimeType == "image/jpeg"
            assert result.content[1].data == "bW9jaw=="
            assert (await session.call_tool("take_photo",{})).isError
asyncio.run(run())
"""
        proc = await asyncio.create_subprocess_exec(str(MCP_PY), "-c", script, self.path,
                                                    cwd=Path(__file__).parent)
        self.assertEqual(await asyncio.wait_for(proc.wait(), 20), 0)
