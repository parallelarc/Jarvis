"""Exercise the isolated pairing protocol without a phone or glasses."""
import unittest

from aiohttp import WSMsgType, WSServerHandshakeError
from aiohttp.test_utils import TestClient, TestServer

from serve import lab


class RelayTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.root = "/lab/test/"
        self.events = []
        self.client = TestClient(TestServer(lab(self.root, report=self.events.append)))
        await self.client.start_server()
        self.addAsyncCleanup(self.client.close)
        self.origin = str(self.client.make_url("/").origin())

    async def lens(self):
        return await self.client.ws_connect(self.root + "lens", origin=self.origin)

    async def phone(self):
        return await self.client.ws_connect(self.root + "phone")

    async def check(self, sock, kind, **kwargs):
        self.assertEqual(await sock.receive_json(timeout=2), {"type": kind, **kwargs})

    async def test_local_page_has_no_network_message_routes(self):
        root = "/lab/" + "a" * 24 + "/local/"
        async with TestClient(TestServer(lab(root, local=True))) as c:
            page = await c.get(root)
            self.assertEqual(page.status, 200)
            self.assertIn("connect-src 'none'", page.headers["Content-Security-Policy"])
            for role in ["phone", "lens"]:
                with self.assertRaises(WSServerHandshakeError) as err:
                    await c.ws_connect(root + role)
                self.assertEqual(err.exception.status, 404)

    async def test_page_and_routes(self):
        page = await self.client.get(self.root)
        self.assertEqual(page.status, 200)
        self.assertEqual(page.headers["Cache-Control"], "no-store")
        self.assertIn("new WebSocket", await page.text())
        self.assertEqual(self.events, ["page_requested"])
        for path in ["/", "/lab/else/", self.root + "control", "/ws/bridge"]:
            self.assertEqual((await self.client.get(path)).status, 404)
        self.assertEqual((await self.client.get(self.root + "phone")).status, 400)
        await self.phone()

    async def test_two_directions_and_loss_of_phone(self):
        lens = await self.lens()
        await self.check(lens, "offline")
        phone = await self.phone()
        await self.check(phone, "sync")
        await phone.send_json({"type": "state", "revision": 1})
        await self.check(lens, "state", revision=1)
        for kind in ["drawn", "step", "sync"]:
            await lens.send_json({"type": kind, "revision": 1})
            await self.check(phone, kind, revision=1)
        self.assertEqual(self.events, ["lens_connected", "phone_connected", "state_forwarded",
                                       "drawn_forwarded", "step_forwarded", "sync_forwarded"])
        await phone.close()
        await self.check(lens, "offline")
        await lens.send_json({"type": "step"})
        phone = await self.phone()
        await self.check(phone, "sync")
        await lens.send_json({"type": "sync"})
        await self.check(phone, "sync")

    async def test_refresh_requires_new_snapshot(self):
        phone = await self.phone()
        lens = await self.lens()
        await self.check(phone, "sync")
        await lens.close()
        await self.check(phone, "offline")
        await phone.send_json({"type": "state", "revision": 2})
        await phone.close()
        phone = await self.phone()
        lens = await self.lens()
        await self.check(phone, "sync")
        await phone.send_json({"type": "state", "revision": 3})
        await self.check(lens, "state", revision=3)

    async def test_roles_origins_and_duplicates(self):
        for role in ["lens", "phone"]:
            with self.assertRaises(WSServerHandshakeError) as err:
                await self.client.ws_connect(self.root + role, origin="https://unrelated.invalid")
            self.assertEqual(err.exception.status, 403)
        await self.phone()
        await self.lens()
        for connect in [self.phone, self.lens]:
            with self.assertRaises(WSServerHandshakeError) as err:
                await connect()
            self.assertEqual(err.exception.status, 409)

    async def test_invalid_frames_not_forwarded(self):
        phone = await self.phone()
        for raw in ['{"type":"state"}', '{"type":"wake"}', 'null', '[', 'x' * 8193]:
            lens = await self.lens()
            await self.check(phone, "sync")
            await lens.send_str(raw)
            self.assertEqual((await lens.receive(timeout=2)).type, WSMsgType.CLOSE)
            await self.check(phone, "offline")
        lens = await self.lens()
        await self.check(phone, "sync")
        await phone.send_json({"type": "step"})
        await self.check(lens, "offline")
