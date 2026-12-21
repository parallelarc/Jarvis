"""Bind the Codex stdio server to the authenticated phone turn that owns the microphone."""
import asyncio
import base64
import contextlib
import json
from pathlib import Path
import tempfile

HERE = Path(__file__).resolve().parent
MCP_PY = Path.home() / "Library/Caches/visor-build/p1/mcp-venv/bin/python"


class GlassesBridge:
    def __init__(self):
        self.tmp = None
        self.server = None
        self.bound = None
        self.lock = asyncio.Lock()

    async def start(self, work):
        # One private socket per Codex process. No LAN or localhost TCP endpoint.
        self.tmp = tempfile.TemporaryDirectory(prefix="visor-", dir="/tmp")
        path = str(Path(self.tmp.name) / "mcp.sock")
        self.server = await asyncio.start_unix_server(self.handle, path=path)
        skills = work / ".agents/skills"
        skills.mkdir(parents=True, exist_ok=True)
        for source in (HERE / "skills").glob("visor-*"):
            target = skills / source.name
            if not target.exists() and not target.is_symlink():
                target.symlink_to(source, target_is_directory=True)
        args = [str(HERE / "glasses_mcp.py"), path]
        return ["-c", "mcp_servers.visor_glasses.command=" + json.dumps(str(MCP_PY)),
                "-c", "mcp_servers.visor_glasses.args=" + json.dumps(args),
                "-c", "mcp_servers.visor_glasses.required=true",
                "-c", 'mcp_servers.visor_glasses.tools.get_status.approval_mode="approve"',
                "-c", 'mcp_servers.visor_glasses.tools.list_device_tools.approval_mode="approve"',
                "-c", 'mcp_servers.visor_glasses.tools.look_at_view.approval_mode="approve"',
                "-c", 'mcp_servers.visor_glasses.tools.take_photo.approval_mode="approve"']

    async def close(self):
        self.bound = None
        if self.server:
            self.server.close()
            await self.server.wait_closed()
            self.server = None
        if self.tmp:
            self.tmp.cleanup()
            self.tmp = None

    async def handle(self, reader, writer):
        bound = self.bound
        try:
            message = json.loads(await asyncio.wait_for(reader.readline(), 4))
            tool, args = message["tool"], message["arguments"]
            async with self.lock:
                if not bound or bound is not self.bound or tool not in bound:
                    reply = dict(result={"status":"unavailable_for_this_turn"}, error=True)
                else:
                    status, data = await bound[tool](**args)
                    if status in ("result", "device_error"):
                        reply = dict(result=data, error=status=="device_error")
                    else:
                        reply = dict(result={"status":status}, error=status not in ("started","view","preview"))
                        if data:
                            reply["jpeg"] = base64.b64encode(data).decode("ascii")
            writer.write(json.dumps(reply).encode()+b"\n")
            await writer.drain()
        except (OSError, ValueError, TimeoutError, KeyError, TypeError, RuntimeError):
            with contextlib.suppress(OSError):
                writer.write(b'{"error":true,"result":{"status":"bridge_error"}}\n')
                await writer.drain()
        finally:
            writer.close()
            with contextlib.suppress(OSError):
                await writer.wait_closed()
