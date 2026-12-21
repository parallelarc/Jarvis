"""Independent private TLS listeners. USB loopback remains available if either link disappears."""
import asyncio
import ipaddress

from websockets.asyncio.server import serve

import lan
import mesh


class PrivateListener:
    def __init__(self, name, resolve, handler, opts):
        self.name = name
        self.resolve = resolve
        self.handler = handler
        self.opts = opts
        self.bound = self.server = None

    def _private(self, addr):
        try:
            if self.name == "Mesh":
                return mesh.normalize(addr) == addr
            ip = ipaddress.IPv4Address(addr)
            return self.name == "Wi-Fi" and any(ip in network for network in lan.LOCAL)
        except ValueError:
            return False

    async def _accept(self, ws):
        if not ws.remote_address or not self._private(ws.remote_address[0]):
            await ws.close(1008, "NETWORK")
            return
        await self.handler(ws)

    async def close(self):
        server, self.bound, self.server = self.server, None, None
        if server is not None:
            server.close()
            await server.wait_closed()

    async def refresh(self):
        current = None
        if lan.CERT.is_file() and lan.KEY.is_file():
            try:
                current = await asyncio.to_thread(self.resolve)
            except (OSError, ValueError):
                pass
        if not self._private(current):
            current = None
        if current == self.bound:
            return
        await self.close()
        if current:
            try:
                self.server = await serve(self._accept, current, lan.PORT, ssl=lan.tls(), **self.opts)
                self.bound = current
                print(f"ready {self.name} TLS {lan.PORT}", flush=True)
            except (OSError, ValueError) as exc:
                print(f"{self.name} unavailable", type(exc).__name__, flush=True)

    async def run(self):
        while True:
            await self.refresh()
            await asyncio.sleep(10)
