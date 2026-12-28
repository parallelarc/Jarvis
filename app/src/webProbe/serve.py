"""Loopback-only test relay. No Jarvis routes, saved messages or external tunnels."""
import argparse
import asyncio
import json
import os
from pathlib import Path
import secrets
from urllib.parse import urlsplit

from aiohttp import WSMsgType, web

PAGE = Path(__file__).with_name("assets").joinpath("lens.html").read_bytes()
HEADERS = {
    "Cache-Control": "no-store",
    "Content-Security-Policy": "default-src 'none'; connect-src 'self'; img-src data:; "
                               "script-src 'unsafe-inline'; style-src 'unsafe-inline'; frame-ancestors 'none'",
    "Referrer-Policy": "no-referrer",
}


def lab(root, origin=None, report=lambda event: None, *, local=False):
    peers = {}

    async def page(request):
        report("page_requested")
        headers = HEADERS.copy()
        if local:
            headers["Content-Security-Policy"] = headers["Content-Security-Policy"].replace(
                "connect-src 'self'", "connect-src 'none'")
        return web.Response(body=PAGE, content_type="text/html", charset="utf-8", headers=headers)

    async def connect(request):
        role = request.match_info["role"]
        other = "lens" if role == "phone" else "phone"
        if role == "lens" and request.headers.get("Origin") != (origin or "http://" + request.host):
            raise web.HTTPForbidden()
        if role == "phone" and "Origin" in request.headers:
            raise web.HTTPForbidden()
        if role in peers:
            raise web.HTTPConflict()
        ws = web.WebSocketResponse(heartbeat=12, max_msg_size=8192)
        if not ws.can_prepare(request).ok:
            raise web.HTTPBadRequest()
        # Reserve the slot without forwarding to a half-open socket.
        peers[role] = None
        try:
            await ws.prepare(request)
            peers[role] = ws
            report(role + "_connected")
            phone, lens = peers.get("phone"), peers.get("lens")
            if phone and lens:
                await phone.send_json({"type": "sync"})
            elif lens:
                await lens.send_json({"type": "offline"})
            async for msg in ws:
                if msg.type != WSMsgType.TEXT:
                    break
                try:
                    data = json.loads(msg.data)
                except (ValueError, RecursionError):
                    break
                allowed = ("state",) if role == "phone" else ("drawn", "step", "sync")
                if not isinstance(data, dict) or data.get("type") not in allowed:
                    break
                peer = peers.get(other)
                if peer is not None and not peer.closed:
                    await peer.send_str(msg.data)
                    report(data["type"] + "_forwarded")
                elif role == "lens" and data.get("type") == "sync":
                    await ws.send_json({"type": "offline"})
        except ConnectionResetError:
            pass
        finally:
            was_connected = peers.pop(role, None) is ws
            if was_connected:
                report(role + "_disconnected")
            peer = peers.get(other)
            if was_connected and peer is not None and not peer.closed:
                try:
                    await peer.send_json({"type": "offline"})
                except ConnectionResetError:
                    pass
            await ws.close()
        return ws

    async def stop(app):
        await asyncio.gather(*(ws.close(code=1001) for ws in list(peers.values()) if ws is not None),
                             return_exceptions=True)

    app = web.Application()
    app.router.add_get(root, page)
    if not local:
        app.router.add_get(root + "{role:phone|lens}", connect)
        app.on_shutdown.append(stop)
    return app


async def start(args):
    root = "/lab/" + secrets.token_hex(12) + "/"
    if args.local:
        root += "local/"
    app = lab(root, args.origin, lambda event: print(event, flush=True), local=args.local)
    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    await web.TCPSite(runner, "127.0.0.1", args.port).start()
    port = runner.addresses[0][1]
    origin = args.origin or f"http://127.0.0.1:{port}"
    try:
        with os.fdopen(os.open(args.endpoint, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "w") as out:
            out.write(origin + root)
        print(f"Listening on loopback port {port}", flush=True)
        await asyncio.Event().wait()
    finally:
        await runner.cleanup()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--local", action="store_true", help="Serve only the static page for on-device messaging")
    parser.add_argument("--port", type=int, default=0)
    parser.add_argument("--endpoint", required=True, type=Path)
    parser.add_argument("--origin", help="Existing private HTTPS origin forwarding to this loopback port")
    options = parser.parse_args()
    if options.origin:
        url = urlsplit(options.origin)
        if (url.scheme != "https" or not url.hostname or url.username is not None or
                options.origin != "https://" + url.netloc or not options.port):
            parser.error("Use an HTTPS origin without path or credentials and an explicit port")
    try:
        asyncio.run(start(options))
    except KeyboardInterrupt:
        pass
