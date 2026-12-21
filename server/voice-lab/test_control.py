"""Synthetic clients talk to the actual server on an ephemeral loopback port."""
import asyncio
import json
import secrets
import unittest

from websockets.asyncio.client import connect
from websockets.asyncio.server import serve

import control
from remote import authenticate, command
from server import handle


def request(action="status", **fields):
    return dict(type="control.request", requestId=secrets.token_hex(12), issuedAt=control.now_ms(),
                action=action) | fields


def state(**fields):
    return dict(phase="recording", turnId="test-recording", source="glasses", sentMs=400, connected=True) | fields


class Contract(unittest.TestCase):
    def test_strict_input_and_age(self):
        for change in (dict(action="unknown"), dict(issuedAt=0), dict(issuedAt=control.now_ms()+8000),
                       dict(issuedAt=True), dict(requestId=" "), dict(turnId="unauthorized"),
                       dict(audio="bytes"), dict(partial=True), dict(restart=False)):
            with self.subTest(change=change), self.assertRaises(ValueError):
                control.validate(request() | change)
        for name in ("cancel", "interrupt", "submit"):
            with self.assertRaisesRegex(ValueError, "TURN_REQUIRED"):
                control.validate(request(name))
            control.validate(request(name, turnId="valid-turn"))
        with self.assertRaises(ValueError):
            control.validate(request("submit", turnId="valid-turn", partial="yes"))

    def test_status_removes_private_fields_and_rejects_bad_states(self):
        cleaned = control.safe_state(state(transcript="private", answer="private", device="private"))
        self.assertNotIn("private", str(cleaned))
        for fields in (dict(sentMs=0), dict(sentMs=399), dict(sentMs=True), dict(phase="open"),
                       dict(turnId=""), dict(source="auto"), dict(error="private text")):
            with self.assertRaises(ValueError):
                control.safe_state(state(**fields))


class Loopback(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.hub = control.ControlHub()
        self.key = secrets.token_hex(32).encode()
        async def handler(ws):
            await handle(ws, None, self.key, self.hub)
        self.server = await serve(handler, "127.0.0.1", 0, compression=None, max_size=4096, close_timeout=1)
        self.port = self.server.sockets[0].getsockname()[1]

    async def asyncTearDown(self):
        self.server.close()
        await self.server.wait_closed()
        self.assertFalse(self.hub.pending)

    def socket(self):
        return connect(f"ws://127.0.0.1:{self.port}/p1", proxy=None, compression=None, close_timeout=1)

    def call(self, data):
        return asyncio.create_task(command(data, self.key, self.port))

    async def test_offline_wrong_key_expired_and_turn_required(self):
        self.assertEqual((await self.call(request("start")))["code"], "OFFLINE")
        with self.assertRaisesRegex(ValueError, "AUTH"):
            await command(request("start"), b"wrong", self.port)
        self.assertEqual((await self.call(request("start", issuedAt=0)))["code"], "EXPIRED")
        self.assertEqual((await self.call(request("submit")))["code"], "TURN_REQUIRED")
        self.assertFalse(self.hub.recent)

    async def test_accepted_precedes_audio_and_status_can_overtake_start(self):
        async with self.socket() as phone, self.socket() as remote:
            await authenticate(phone, self.key, "phone-control")
            await authenticate(remote, self.key)
            start = request("start")
            await remote.send(json.dumps(start))
            self.assertEqual(json.loads(await remote.recv())["type"], "control.accepted")
            self.assertEqual(json.loads(await phone.recv()), start)
            status = request()
            check = self.call(status)
            self.assertEqual(json.loads(await phone.recv()), status)
            await phone.send(json.dumps(control.result(status["requestId"], "OK",
                state=state(phase="connecting", sentMs=0, transcript="private"))))
            answer = await check
            self.assertEqual(answer["state"]["phase"], "connecting")
            self.assertNotIn("private", str(answer))
            await phone.send(json.dumps(control.result(start["requestId"], "READY", state=state())))
            self.assertEqual(json.loads(await remote.recv())["code"], "READY")

    async def test_duplicate_requests_share_a_single_operation(self):
        async with self.socket() as phone:
            await authenticate(phone, self.key, "phone-control")
            data = request("submit", turnId="one-recording")
            first = self.call(data)
            self.assertEqual(json.loads(await phone.recv()), data)
            second = self.call(data)
            conflict = await self.call(data | {"action": "cancel"})
            self.assertEqual(conflict["code"], "ID_CONFLICT")
            await phone.send(json.dumps(control.result(data["requestId"], "SUBMITTING",
                state=state(phase="submitting", turnId=data["turnId"]))))
            self.assertEqual((await first)["code"], "SUBMITTING")
            self.assertTrue((await second)["replayed"])
            self.assertTrue((await self.call(data))["replayed"])
            with self.assertRaises(asyncio.TimeoutError):
                await asyncio.wait_for(phone.recv(), .06)

    async def test_phone_reconnect_invalidates_inflight_no_reissue(self):
        async with self.socket() as old, self.socket() as replacement:
            await authenticate(old, self.key, "phone-control")
            start = self.call(request("start"))
            await old.recv()
            await authenticate(replacement, self.key, "phone-control")
            self.assertEqual((await start)["code"], "OFFLINE")
            status = request()
            query = self.call(status)
            self.assertEqual(json.loads(await replacement.recv()), status)
            await replacement.send(json.dumps(control.result(status["requestId"], "OK",
                state=state(phase="idle", turnId="", sentMs=0))))
            self.assertEqual((await query)["state"]["phase"], "idle")

    async def test_reject_false_ready_even_if_phone_sent_it(self):
        for fields in (dict(phase="connecting"), dict(connected=False), dict(source="phone"), dict(sentMs=200)):
            with self.subTest(fields=fields):
                async with self.socket() as phone:
                    await authenticate(phone, self.key, "phone-control")
                    start = self.call(request("start"))
                    cmd = json.loads(await phone.recv())
                    await phone.send(json.dumps(control.result(cmd["requestId"], "READY", state=state(**fields))))
                    self.assertNotEqual((await start)["code"], "READY")
