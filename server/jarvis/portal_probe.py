"""On-demand connectivity verification for the paired Display browser."""
from __future__ import annotations

import asyncio
import base64
from collections.abc import Awaitable, Callable
import contextlib
import re
import time
from urllib.parse import urlsplit
from urllib.request import getproxies

_HOST = "portal.fb.com"
_LIMIT = 65536


async def _origin():
    # Follow only the Mac's own loopback HTTP proxy. The bridge supplies neither
    # an address nor a URL, headers, cookies, or user content.
    proxy = urlsplit((await asyncio.to_thread(getproxies)).get("http", ""))
    tunnel = proxy.hostname in ("127.0.0.1", "::1", "localhost") and proxy.port and not proxy.username
    target = (proxy.hostname, proxy.port) if tunnel else (_HOST, 80)
    reader, writer = await asyncio.open_connection(*target, limit=16384)
    try:
        if tunnel:
            writer.write(b"CONNECT portal.fb.com:80 HTTP/1.1\r\nHost: portal.fb.com:80\r\n\r\n")
            await writer.drain()
            if (await reader.readuntil(b"\r\n\r\n")).split()[1] != b"200":
                raise ConnectionError("proxy refused")
        writer.write(b"HEAD / HTTP/1.1\r\nHost: portal.fb.com\r\nConnection: keep-alive\r\n\r\n")
        await writer.drain()
        header = await reader.readuntil(b"\r\n\r\n")
        status = int(header.split()[1])
        if (not 200 <= status < 500 or b"\r\nx-fb-" not in header.lower()
                or b"\r\nconnection: close" in header.lower() or reader.at_eof()):
            raise ConnectionError("no usable response from origin")
        return reader, writer, status
    except BaseException:
        writer.close()
        raise


class PortalProbe:
    """Every task belongs to one authenticated phone connection."""

    def __init__(self, send: Callable[..., Awaitable[bool]]):
        self.send = send
        self.calls: dict[str, tuple[asyncio.Task, asyncio.Future]] = {}

    def handle(self, event: dict) -> None:
        key, op = event.get("id"), event.get("op")
        if not isinstance(key, str) or not re.fullmatch(r"[a-f0-9-]{36}", key):
            return
        if op == "open" and key not in self.calls and len(self.calls) < 4:
            method = asyncio.get_running_loop().create_future()
            task = asyncio.create_task(self._check(key, method, "lab.portal" if event.get("type") == "lab.portal" else "lens.portal"))
            self.calls[key] = task, method
            task.add_done_callback(lambda _: self.calls.pop(key, None))
        elif key in self.calls:
            task, method = self.calls[key]
            if op == "close":
                task.cancel()
            elif op in ("get", "head") and not method.done():
                method.set_result(op.upper())

    async def close(self) -> None:
        tasks = [task for task, _ in self.calls.values()]
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)

    async def _check(self, key: str, method: asyncio.Future, kind: str) -> None:
        writer = None
        start = time.monotonic()
        try:
            reader, writer, status = await asyncio.wait_for(_origin(), 5)
            ms = round((time.monotonic() - start) * 1000)
            print(f"[lens-portal] origin={status} elapsedMs={ms}", flush=True)
            if not await self.send(kind, id=key, op="ready"):
                return
            # A TCP-only reachability check normally closes here. If the glasses
            # also ask for the root resource, serve the actual origin response.
            verb = await asyncio.wait_for(method, 9)
            async with asyncio.timeout(4):
                writer.write(f"{verb} / HTTP/1.1\r\nHost: {_HOST}\r\nConnection: close\r\n\r\n".encode())
                await writer.drain()
                response = bytearray()
                while part := await reader.read(8192):
                    response.extend(part)
                    if len(response) > _LIMIT:
                        raise ValueError("oversize")
                if not response.startswith(b"HTTP/"):
                    raise ValueError("missing response")
            await self.send(kind, id=key, op="reply", data=base64.b64encode(response).decode("ascii"))
        except Exception as exc:
            print(f"[lens-portal] end={type(exc).__name__}", flush=True)
            with contextlib.suppress(Exception):
                await self.send(kind, id=key, op="end")
        finally:
            if writer is not None:
                writer.close()
