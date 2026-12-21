"""Mac-side local control. A timed out action is never replayed automatically."""
import argparse
import asyncio
import hmac
import json
import secrets
import sys

from websockets.asyncio.client import connect
from websockets.exceptions import WebSocketException

from control import now_ms
from server import PORT, TOKEN, proof, send


async def authenticate(ws, key, mode="remote"):
    nonce = secrets.token_hex(16)
    await send(ws, "hello", mode=mode, nonce=nonce)
    challenge = json.loads(await ws.recv())
    if challenge.get("type") != "challenge" or not hmac.compare_digest(
            challenge.get("proof", ""), proof(key, "server", mode, nonce, challenge["nonce"])):
        raise ValueError("AUTH")
    await send(ws, "turn.start", inHz=16000, outHz=24000,
               proof=proof(key, "client", mode, nonce, challenge["nonce"]))
    if json.loads(await ws.recv()).get("type") != "turn.ready":
        raise ValueError("AUTH")


async def command(data, key=None, port=PORT):
    async with asyncio.timeout(24):
        async with connect(f"ws://127.0.0.1:{port}/p1", proxy=None, close_timeout=1, compression=None) as ws:
            await authenticate(ws, TOKEN.read_bytes().strip() if key is None else key)
            await ws.send(json.dumps(data))
            reply = json.loads(await ws.recv())
            if reply.get("type") == "control.accepted":
                if reply.get("requestId") != data["requestId"]:
                    raise ValueError("CONTROL")
                reply = json.loads(await ws.recv())
            if reply.get("type") != "control.result" or reply.get("requestId") != data["requestId"]:
                raise ValueError("CONTROL")
            return reply


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["status", "start", "submit", "cancel", "interrupt"])
    parser.add_argument("--turn")
    parser.add_argument("--request", default=secrets.token_hex(16))
    parser.add_argument("--partial", action="store_true")
    parser.add_argument("--restart", action="store_true")
    args = parser.parse_args()
    if bool(args.turn) != (args.action in {"submit", "cancel", "interrupt"}):
        parser.error("submit, cancel and interrupt require --turn ID")
    if (args.partial and args.action != "submit") or (args.restart and args.action != "interrupt"):
        parser.error("use --partial with submit and --restart with interrupt")
    data = dict(type="control.request", action=args.action, requestId=args.request, issuedAt=now_ms())
    if args.turn:
        data["turnId"] = args.turn
    if args.partial:
        data["partial"] = True
    if args.restart:
        data["restart"] = True
    try:
        reply = asyncio.run(command(data))
    except (ValueError, KeyError, OSError, WebSocketException, TimeoutError) as error:
        print("Authentication failed" if str(error) == "AUTH" else "No confirmed result. Check status.", file=sys.stderr)
        return 2
    print(json.dumps(reply, ensure_ascii=False))
    return 0 if reply["code"] in ("OK", "READY", "CANCELLED", "INTERRUPTED", "SUBMITTING", "ALREADY_SUBMITTED") else 1


if __name__ == "__main__":
    sys.exit(main())
