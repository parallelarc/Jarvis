import asyncio
import json
import secrets
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch

from websockets.asyncio.server import serve
from websockets.exceptions import WebSocketException

from agent import TargetError, VoiceAgent
from server import Turn, handle
from threads import request


def message(action, **fields):
    return dict(type="threads.request", requestId=secrets.token_hex(12), action=action, **fields)


class DirectoryTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.marker = Path(self.temp.name) / "remember-choice"
        self.voice = VoiceAgent(marker=self.marker)
        self.voice.start = AsyncMock()
        self.voice._call = AsyncMock(side_effect=self.rpc)
        self.speech = SimpleNamespace(agent=self.voice)
        self.d = self.voice.directory
        self.a = dict(id="test-case-A", name="同名", cwd=self.temp.name, status={"type": "idle"},
                      updatedAt=12, preview="must not appear", ephemeral=False)
        self.b = dict(self.a, id="test-case-B", updatedAt=10)
        self.items = [self.a, self.b]
        self.archived = []
        self.running = False
        self.wrong = None

    async def rpc(self, method, params):
        if method == "thread/list":
            self.assertIs(params["currentAccountOnly"], True)
            self.assertEqual(params["modelProviders"], [])
            pool = self.archived if params["archived"] else self.items
            wanted = params.get("includedThreadIds")
            return dict(data=[x for x in pool if wanted is None or x["id"] in wanted][:params["limit"]])
        if method == "thread/turns/list":
            self.assertEqual(params["itemsView"], "notLoaded")
            return dict(data=[dict(status="inProgress" if self.running else "completed")])
        if method == "thread/resume":
            self.assertTrue(params["excludeTurns"])
            return dict(thread=self.wrong or self.a)
        self.fail(f"unexpected RPC {method}")

    async def choose(self, row):
        return await self.voice.threads(message("select", id=row["id"], revision=self.d.target.revision))

    async def test_authenticated_round_trip_and_bad_key(self):
        key = b"fixture-only"
        async with serve(lambda ws: handle(ws, self.speech, key), "127.0.0.1", 0) as host:
            port = host.sockets[0].getsockname()[1]
            with self.assertRaises((ValueError, WebSocketException)):
                await request("list", key=b"no", port=port)
            self.voice.start.assert_not_awaited()
            result = await request("list", key=key, port=port)
            self.assertNotIn("must not appear", json.dumps(result))
            self.assertEqual(len(result["items"]), 2)
            selected = await request("select", key=key, port=port, id=self.b["id"], revision=result["revision"])
            self.assertEqual(selected["selected"]["id"], self.b["id"])
            stale = await request("clear", key=key, port=port, revision=result["revision"])
            self.assertEqual(stale["code"], "STALE")
            self.assertEqual(stale["selected"], selected["selected"])

    async def test_restart_requires_a_choice_without_storing_any_identifier(self):
        await self.choose(self.a)
        self.assertEqual(self.marker.read_bytes(), b"")
        other = VoiceAgent(marker=self.marker)
        result = await other.threads(message("status"))
        self.assertTrue(result["reselect"])
        other.start = AsyncMock()
        with self.assertRaisesRegex(TargetError, "RESELECT"):
            await other.ask("question", lambda _: None, lambda _: None)
        cleared = await other.threads(message("clear", revision=result["revision"]))
        self.assertFalse(cleared["reselect"])
        self.assertFalse(self.marker.exists())
        other.start.assert_not_awaited()

    async def test_does_not_switch_target_during_audio(self):
        await self.choose(self.a)
        started = Turn(None, self.speech, "button")
        await self.choose(self.b)
        later = Turn(None, self.speech, "partner")
        self.assertEqual(started.destination.thread_id, self.a["id"])
        self.assertEqual(later.destination.thread_id, self.b["id"])
        self.assertNotEqual(started.destination.revision, later.destination.revision)
        self.assertIsNone(Turn(None, self.speech, "mock").destination)

    async def test_busy_or_in_progress_turn_refuses_change(self):
        await self.choose(self.a)
        self.b["status"] = dict(type="active")
        self.assertEqual((await self.choose(self.b))["code"], "THREAD_BUSY")
        self.b["status"] = dict(type="notLoaded")
        self.running = True
        self.assertEqual((await self.choose(self.b))["code"], "THREAD_BUSY")
        self.assertEqual(self.d.target.thread_id, self.a["id"])
        async with self.voice.lock:
            self.assertEqual((await self.voice.threads(message("list")))["code"], "BUSY")

    async def test_no_fallback_if_deleted_archived_moved_or_wrong_resume(self):
        await self.choose(self.a)
        self.items = [self.b]
        async def fails(code):
            with self.assertRaisesRegex(TargetError, code):
                await self.voice.ask("test", lambda _: None, lambda _: None)
            self.assertEqual(self.d.target.thread_id, self.a["id"])
        await fails("MISSING")
        self.archived = [self.a]
        await fails("ARCHIVED")
        self.archived = []
        self.items = [self.a, self.b]
        self.wrong = self.b
        await fails("UNAVAILABLE")
        self.wrong = dict(self.a, cwd="/")
        await fails("WORKSPACE")
        self.wrong = None
        self.a["cwd"] = self.temp.name + "/absent"
        await fails("WORKSPACE")
        self.a["status"] = dict(type="active")
        await fails("THREAD_BUSY")
        methods = [x.args[0] for x in self.voice._call.await_args_list]
        self.assertNotIn("thread/start", methods)
        self.assertNotIn("turn/start", methods)

    async def test_archived_selection_allows_recovery_without_sending_its_label(self):
        await self.choose(self.a)
        self.items, self.archived = [self.b], [self.a]
        status = await self.voice.threads(message("status"))
        self.assertTrue(status["reselect"])
        self.assertEqual(status["code"], "ARCHIVED")
        self.assertIsNone(status["selected"])
        rows = await self.voice.threads(message("list"))
        self.assertEqual(rows["problem"], "ARCHIVED")
        self.assertEqual([item["id"] for item in rows["items"]], [self.b["id"]])
        self.assertEqual((await self.choose(self.b))["code"], "OK")

    async def test_unrelated_tool_approval_cannot_prompt_or_trigger_a_turn(self):
        origin = dict(threadId="foreign-1", turnId="turn-aaaa")
        reader = asyncio.StreamReader()
        for event in (dict(id=44, method="item/permissions/requestApproval", params=origin), dict(id=10)):
            reader.feed_data(json.dumps(event).encode() + b"\n")
        self.voice.proc = SimpleNamespace(stdout=reader)
        self.voice._write = AsyncMock()
        with patch("agent.respond") as approval:
            item = await self.voice._read(owner=("thread-A", "turn-aaaa"))
            self.assertEqual(item["id"], 10)
            self.assertEqual(self.voice._write.await_args.args[0]["id"], 44)
            approval.assert_not_called()

    async def test_reject_extra_fields_bad_ids_and_unbounded_requests_before_rpc(self):
        for req in [None, {}, message("select", id="../secret", revision="0123456789"),
                    message("clear"), message("list", limit=True), message("list", limit=90),
                    message("list", cursor="c" * 513), message("status", cwd="private"),
                    message("list", preview=True), message("select", id="a" * 81, revision=self.d.target.revision)]:
            self.assertNotEqual((await self.voice.threads(req))["code"], "OK")
        self.voice.start.assert_not_awaited()
