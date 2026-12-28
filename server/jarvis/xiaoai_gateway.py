"""Optional speaker input. Node owns the listener, jarvisd owns the one CodexHub."""
from __future__ import annotations

import asyncio
import contextlib
import json
import logging
from pathlib import Path

from codex_hub import XIAOAI_NOTE

LOG = logging.getLogger(__name__)
ENTRY = Path(__file__).resolve().parents[1] / "xiaoai" / "gateway.mjs"


async def respond(state, event, write):
    key = event["id"]
    if state.phase != "idle" or state.codex.busy:
        await write({"id": key, "error": "busy"})
        return
    sent = False

    async def delta(text):
        nonlocal sent
        if text:
            sent = True
            await write({"id": key, "delta": text})

    try:
        # Text enters the ordinary turn lock, never the glasses' voice steering queue.
        reply = await state.codex.ask_master(
            XIAOAI_NOTE + event["question"], on_delta=delta, require_completion=True,
        )
        if not sent and reply:
            await delta(reply)
    except Exception as exc:
        LOG.warning("XiaoAI turn unavailable (%s)", type(exc).__name__)
        await write({"id": key, "error": "unknown"})
        return
    await write({"id": key, "done": True})


async def run_gateway(state, directory: Path, ready: asyncio.Future | None = None):
    proc = await asyncio.create_subprocess_exec(
        "node", str(ENTRY), str(directory),
        stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
    )

    async def write(data):
        if not proc.stdin.is_closing():
            with contextlib.suppress(ConnectionError):
                proc.stdin.write((json.dumps(data, ensure_ascii=False) + "\n").encode())
                await proc.stdin.drain()

    try:
        line = await asyncio.wait_for(proc.stdout.readline(), 5)
        hello = json.loads(line)
        if not hello.get("ready"):
            raise RuntimeError("Gateway startup failed")
        if ready is not None and not ready.done():
            ready.set_result(hello["port"])
        LOG.info("XiaoAI gateway ready")
        async for line in proc.stdout:
            await respond(state, json.loads(line), write)
        raise ConnectionError("Gateway closed")
    finally:
        proc.stdin.close()
        try:
            await asyncio.wait_for(proc.wait(), timeout=2)
        except TimeoutError:
            with contextlib.suppress(ProcessLookupError):
                proc.kill()
            await proc.wait()


@contextlib.asynccontextmanager
async def speaker_gateway(state, directory: Path | None):
    if directory is None or not (directory / "server.json").is_file():
        yield
        return

    async def supervise():
        while True:
            try:
                await run_gateway(state, directory)
            except (OSError, ValueError, RuntimeError, TimeoutError) as exc:
                LOG.warning("XiaoAI gateway offline (%s), retrying", type(exc).__name__)
            await asyncio.sleep(15)

    task = asyncio.create_task(supervise(), name="jarvis-xiaoai")
    try:
        yield
    finally:
        task.cancel()
        with contextlib.suppress(asyncio.CancelledError):
            await task
