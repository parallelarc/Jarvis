"""One authenticated phone, no queued actions. A receipt only means the Mac accepted the request."""
import asyncio
from collections import OrderedDict
import json
import re
import time

from websockets.exceptions import ConnectionClosed

ID = re.compile(r"[a-zA-Z0-9_-]{8,80}")
ACTIONS = {"start", "submit", "cancel", "interrupt", "status"}
TTL_MS = 15_000
CACHE_SECONDS = 120
MAX_REQUESTS = 256


def now_ms():
    return time.time_ns() // 1_000_000


def validate(data):
    if not isinstance(data, dict) or data.get("type") != "control.request":
        raise ValueError("CONTROL")
    request = data.get("requestId")
    if not isinstance(request, str) or not ID.fullmatch(request):
        raise ValueError("CONTROL")
    action = data.get("action")
    if not isinstance(action, str) or action not in ACTIONS:
        raise ValueError("CONTROL")
    allowed = {"requestId", "action", "type", "issuedAt"}
    if action in {"submit", "cancel", "interrupt"}:
        turn = data.get("turnId")
        if not isinstance(turn, str) or not ID.fullmatch(turn):
            raise ValueError("TURN_REQUIRED")
        allowed.add("turnId")
    flag = {"submit": "partial", "interrupt": "restart"}.get(action)
    if flag:
        if type(data.get(flag, False)) is not bool:
            raise ValueError("CONTROL")
        allowed.add(flag)
    if set(data) - allowed:
        raise ValueError("CONTROL")
    sent = data.get("issuedAt")
    if type(sent) is not int or not -3_000 <= now_ms() - sent <= TTL_MS:
        raise ValueError("EXPIRED")
    return request


def result(request, code, **fields):
    return dict(type="control.result", requestId=request, code=code, **fields)


def safe_state(state):
    """Do not forward phone-side transcripts, error text, device IDs, or audio."""
    if not isinstance(state, dict):
        raise ValueError("CONTROL")
    phase = state.get("phase")
    if phase not in ("idle", "connecting", "recording", "stalled", "submitting", "thinking", "playing", "sent", "cancelled", "error"):
        raise ValueError("CONTROL")
    turn, source, sent = state.get("turnId", ""), state.get("source", ""), state.get("sentMs", 0)
    if (not isinstance(turn, str) or (turn and not ID.fullmatch(turn)) or source not in ("glasses", "phone", "")
            or type(sent) is not int or not 0 <= sent <= 2**31-1):
        raise ValueError("CONTROL")
    if phase in ("recording", "stalled") and (not turn or not source or sent < 400):
        raise ValueError("CONTROL")
    error = state.get("error", "")
    if not isinstance(error, str) or not re.fullmatch("[A-Z_0-9]{0,48}", error):
        raise ValueError("CONTROL")
    return dict(phase=phase, turnId=turn, source=source, sentMs=sent, error=error,
                connected=state.get("connected") is True)


class ControlHub:
    def __init__(self):
        self.phone = None
        self.pending = {}
        self.recent = OrderedDict()

    def disconnect(self, ws):
        if ws is not self.phone:
            return
        self.phone = None
        for request, future in self.pending.items():
            if not future.done():
                future.set_result(result(request, "OFFLINE"))

    async def serve_phone(self, ws):
        # A reconnect supersedes only the old control socket. Audio has its own lifetime.
        previous = self.phone
        if previous is not None:
            self.disconnect(previous)
        self.phone = ws
        try:
            if previous is not None:
                await previous.close(1000)
            if self.phone is not ws:
                return
            await ws.send('{"type":"turn.ready"}')
            async for raw in ws:
                if self.phone is not ws:
                    return
                if not isinstance(raw, str):
                    raise ValueError("CONTROL")
                event = json.loads(raw)
                if not isinstance(event, dict) or event.get("type") != "control.result":
                    raise ValueError("CONTROL")
                request = event.get("requestId")
                if not isinstance(request, str) or not ID.fullmatch(request):
                    raise ValueError("CONTROL")
                waiting = self.pending.get(request)
                if waiting is None or waiting.done():
                    continue
                code = event.get("code")
                if not isinstance(code, str) or not re.fullmatch("[A-Z_0-9]{1,48}", code):
                    raise ValueError("CONTROL")
                state = safe_state(event.get("state"))
                if code == "READY" and (state["phase"] != "recording" or state["source"] != "glasses"
                                         or not state["connected"]):
                    raise ValueError("CONTROL")
                waiting.set_result(result(request, code, state=state))
        finally:
            self.disconnect(ws)

    async def relay(self, data):
        request = validate(data)
        signature = {key: value for key, value in data.items() if key != "issuedAt"}
        now = time.monotonic()
        for key, (_, at, future) in list(self.recent.items()):
            if future.done() and now - at > CACHE_SECONDS:
                self.recent.pop(key)
        if request in self.recent:
            original, _, future = self.recent[request]
            if original != signature:
                return result(request, "ID_CONFLICT")
            # A result is a receipt for a named operation. Use a fresh status request for live state.
            return dict(await asyncio.shield(future), replayed=True)
        ws = self.phone
        if ws is None:
            return result(request, "OFFLINE")
        if len(self.pending) >= 12:
            return result(request, "BUSY")
        while len(self.recent) >= MAX_REQUESTS:
            done = next((key for key, (_, _, fut) in self.recent.items() if fut.done()), None)
            if done is None:
                return result(request, "BUSY")
            self.recent.pop(done)
        future = self.pending[request] = asyncio.get_running_loop().create_future()
        self.recent[request] = signature, now, future
        try:
            await asyncio.wait_for(ws.send(json.dumps(data)), 2)
            await asyncio.wait_for(asyncio.shield(future), 17 if data["action"] in ("start", "interrupt") else 5)
        except (TimeoutError, ConnectionClosed, OSError):
            pass
        finally:
            if not future.done():
                future.set_result(result(request, "UNKNOWN"))
            self.pending.pop(request, None)
        return future.result()

    async def serve_remote(self, ws):
        await ws.send('{"type":"turn.ready"}')
        async for raw in ws:
            if not isinstance(raw, str):
                raise ValueError("CONTROL")
            data = json.loads(raw)
            try:
                request = validate(data)
            except ValueError as error:
                ident = data.get("requestId", "") if isinstance(data, dict) else ""
                ident = ident if isinstance(ident, str) and ID.fullmatch(ident) else ""
                await ws.send(json.dumps(result(ident, str(error))))
                continue
            await ws.send(json.dumps(dict(type="control.accepted", requestId=request)))
            try:
                response = await self.relay(data)
            except ValueError as exc:
                response = result(request, str(exc))
            await ws.send(json.dumps(response, ensure_ascii=False))
