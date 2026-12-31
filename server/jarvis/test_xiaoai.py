"""Exercise the real speaker transport against an in-memory Codex peer, never a speaker."""
import asyncio
import contextlib
import json
import os
from pathlib import Path
import shutil
import ssl
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, patch

import httpx

from codex_hub import CodexHub, XIAOAI_NOTE, strip_system_context_notes
from xiaoai_gateway import ENTRY, respond, run_gateway, speaker_gateway


class SpeakerTests(unittest.IsolatedAsyncioTestCase):
    async def test_unpaired_does_not_launch_node(self):
        with tempfile.TemporaryDirectory() as folder, patch("asyncio.create_subprocess_exec") as start:
            async with speaker_gateway(None, Path(folder)):
                await asyncio.sleep(0)
            start.assert_not_called()

    async def test_busy_glasses_and_busy_master(self):
        state = SimpleNamespace(phase="recording", codex=SimpleNamespace(busy=False, ask_master=AsyncMock()))
        send = AsyncMock()
        event = {"id": "one", "question": "请查一下"}
        await respond(state, event, send)
        state.phase = "idle"
        state.codex.busy = True
        await respond(state, event, send)
        state.codex.ask_master.assert_not_awaited()
        self.assertEqual(send.await_count, 2)
        send.assert_awaited_with({"id": "one", "error": "busy"})

    async def test_final_only_or_failed_daemon(self):
        state = SimpleNamespace(phase="idle", codex=SimpleNamespace(busy=False, ask_master=AsyncMock(
            side_effect=["完整回答", ConnectionError("private detail")])))
        send = AsyncMock()
        for key in ("first", "next"):
            await respond(state, {"id": key, "question": "问题"}, send)
        self.assertEqual([c.args[0] for c in send.await_args_list], [
            {"id": "first", "delta": "完整回答"}, {"id": "first", "done": True},
            {"id": "next", "error": "unknown"},
        ])


class Peer:
    def __init__(self):
        self.start = asyncio.Event()
        self.inputs = []
        self.release = asyncio.Event()
        self.status = "completed"

    def subscribe(self, callback):
        self.notify = callback
        return lambda: None

    async def ensure_connected(self):
        pass

    async def call(self, method, params, **kwargs):
        assert params["threadId"] == "master"
        if method == "thread/read":
            return {"thread": {"id": "master", "name": "master"}}
        if method == "thread/resume":
            return {}
        assert method == "turn/start"
        self.inputs.append(params["input"])
        self.start.set()
        await self.release.wait()
        for delta in ("十", "一。下", "一句"):
            self.notify({"method": "item/agentMessage/delta", "params": {
                "threadId": "master", "turnId": "test", "delta": delta,
            }})
        turn = {"id": "test", "status": self.status}
        self.notify({"method": "turn/completed", "params": {"threadId": "master", "turn": turn}})
        return {"turn": turn}


@unittest.skipUnless(shutil.which("node") and shutil.which("openssl"), "needs Node.js and openssl")
class GatewayFixture(unittest.IsolatedAsyncioTestCase):
    pairing_args = ()

    async def asyncSetUp(self):
        folder = self.enterContext(tempfile.TemporaryDirectory())
        directory = Path(folder) / "xiaoai"
        pair = await asyncio.create_subprocess_exec(
            "node", str(ENTRY.with_name("pair.mjs")), "127.0.0.1", *self.pairing_args,
            env={**os.environ, "JARVIS_APP_SUPPORT": folder}, stdout=asyncio.subprocess.DEVNULL,
        )
        self.assertEqual(await pair.wait(), 0)
        config = directory / "server.json"
        settings = json.loads(config.read_text())
        settings["port"] = 0
        config.write_text(json.dumps(settings))
        self.peer = Peer()
        hub = CodexHub(state_file=Path(folder) / "thread.json")
        hub.master_thread_id = hub.master_name = "master"
        hub.conn = self.peer
        self.state = SimpleNamespace(phase="idle", codex=hub)
        ready = asyncio.get_running_loop().create_future()
        task = asyncio.create_task(run_gateway(self.state, directory, ready))

        async def cleanup():
            task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await task

        self.addAsyncCleanup(cleanup)
        port = await asyncio.wait_for(ready, 6)
        self.url = f"https://127.0.0.1:{port}/utterance"
        self.fixture = directory / "speaker.json"
        device = json.loads(self.fixture.read_text())
        device["url"] = self.url
        self.fixture.write_text(json.dumps(device))
        tls = ssl.create_default_context(cafile=str(directory / "server.crt"))
        self.client = await self.enterAsyncContext(httpx.AsyncClient(verify=tls, trust_env=False))
        self.auth = {"Authorization": "Bearer " + device["secret"]}


class LegacyPairingTests(GatewayFixture):
    pairing_args = ("贾维斯",)

    async def test_pairing_keeps_its_original_scope(self):
        self.peer.release.set()
        for text, status in (("普通小爱对话", 400), ("贾维斯，检查构建", 200)):
            res = await self.client.post(self.url, headers=self.auth, json={"id": "a" * 32, "text": text})
            self.assertEqual(res.status_code, status)
        self.assertEqual(self.peer.inputs, [[{"type": "text", "text": XIAOAI_NOTE + "检查构建"}]])


class LoopbackTests(GatewayFixture):
    async def test_filter_duplicate_busy_and_followup(self):
        body = {"id": "a" * 32, "text": "八加三等于几"}
        self.assertEqual((await self.client.post(self.url, json=body)).status_code, 401)

        async def post(**changes):
            return await self.client.post(self.url, headers=self.auth, json={**body, **changes})

        self.assertEqual((await post(text=" ，。")).status_code, 400)
        self.assertFalse(self.peer.inputs)
        first = asyncio.create_task(post())
        await asyncio.wait_for(self.peer.start.wait(), 2)
        self.assertTrue(self.state.codex.busy)
        self.assertEqual((await post(id="b" * 32)).status_code, 429)
        self.peer.release.set()
        response = await first
        self.assertEqual([json.loads(line) for line in response.text.splitlines()], [
            {"say": "十一。"}, {"say": "下一句"}, {"done": True},
        ])
        self.assertEqual((await post()).status_code, 409)
        self.assertEqual((await post(id="c" * 32, text="再加六呢")).status_code, 200)
        self.assertEqual(len(self.peer.inputs), 2)
        for inputs, question in zip(self.peer.inputs, ("八加三等于几", "再加六呢")):
            self.assertEqual(inputs, [{"type": "text", "text": XIAOAI_NOTE + question}])
            self.assertEqual(strip_system_context_notes(inputs[0]["text"]), (question, True))
        self.assertFalse(self.state.codex.busy)

    @unittest.skipUnless(shutil.which("go"), "needs Go for device loopback")
    async def test_go_device_to_js_to_codex_and_back(self):
        self.peer.release.set()
        child = await asyncio.create_subprocess_exec(
            "go", "test", "-count=1", "-run", "^TestLoopback$", ".",
            cwd=ENTRY.parent / "device", env={**os.environ, "JARVIS_SPEAKER_FIXTURE": str(self.fixture)},
        )
        self.assertEqual(await child.wait(), 0)
        self.assertEqual(self.peer.inputs, [[{"type": "text", "text": XIAOAI_NOTE + "八加三等于几"}]])

    async def test_partial_response_is_not_success(self):
        self.peer.release.set()
        self.peer.status = "failed"
        response = await self.client.post(
            self.url, headers=self.auth, json={"id": "d" * 32, "text": "请检查进度"},
        )
        self.assertEqual([json.loads(line) for line in response.text.splitlines()], [
            {"say": "十一。"}, {"error": "unknown"},
        ])
