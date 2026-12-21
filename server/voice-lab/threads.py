"""Local, authenticated test client for explicit thread selection. No transcript is printed."""
import argparse
import asyncio
import hmac
import json
import secrets
import sys

from websockets.asyncio.client import connect
from websockets.exceptions import WebSocketException

from server import PORT, TOKEN, proof, send


async def auth(ws, key):
    mode = "threads"
    nonce = secrets.token_hex(16)
    await send(ws, "hello", mode=mode, nonce=nonce)
    challenge = json.loads(await ws.recv())
    server = challenge["nonce"]
    if challenge.get("type") != "challenge" or not hmac.compare_digest(
            challenge.get("proof", ""), proof(key, "server", mode, nonce, server)):
        raise ValueError("AUTH")
    await send(ws, "turn.start", inHz=16000, outHz=24000,
               proof=proof(key, "client", mode, nonce, server))
    if json.loads(await ws.recv()).get("type") != "turn.ready":
        raise ValueError("AUTH")


async def request(action, *, key=None, port=PORT, **fields):
    ident = secrets.token_hex(16)
    async with asyncio.timeout(22):
        async with connect(f"ws://127.0.0.1:{port}/p1", proxy=None, close_timeout=1, compression=None) as ws:
            await auth(ws, TOKEN.read_bytes().strip() if key is None else key)
            await send(ws, "threads.request", requestId=ident, action=action, **fields)
            result = json.loads(await ws.recv())
            if result.get("type") != "threads.result" or result.get("requestId") != ident:
                raise ValueError("REQUEST")
            return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    page = commands.add_parser("list")
    page.add_argument("--cursor")
    page.add_argument("--limit", type=int, default=6, choices=range(1, 9))
    commands.add_parser("status")
    for name in ("select", "clear"):
        sub = commands.add_parser(name)
        if name == "select":
            sub.add_argument("id")
        sub.add_argument("--revision", required=True, help="Use the revision returned by list or status")
    args = vars(parser.parse_args())
    try:
        result = asyncio.run(request(**args))
    except (WebSocketException, OSError, TimeoutError, KeyError, TypeError, ValueError):
        sys.exit("Unable to reach or authenticate the local Jarvis server.")
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0 if result["code"] == "OK" else 1


if __name__ == "__main__":
    sys.exit(main())
