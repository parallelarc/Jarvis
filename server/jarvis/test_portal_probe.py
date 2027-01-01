"""In-memory checks for the paired lens and calibration page origin bridge."""
import asyncio
import base64
import unittest
from unittest.mock import AsyncMock, MagicMock, patch
from uuid import uuid4

from portal_probe import PortalProbe, _origin


class PortalTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.sent = asyncio.Queue()
        self.reader = asyncio.StreamReader()
        self.writer = MagicMock()
        self.writer.drain = AsyncMock()
        self.ident = str(uuid4())

        async def send(kind, **message):
            await self.sent.put((kind, message))
            return True

        self.portal = PortalProbe(send)
        self.addAsyncCleanup(self.portal.close)

    def dispatch(self, op, kind="lens.portal", **fields):
        self.portal.handle(dict(type=kind, op=op, id=self.ident, **fields))

    async def response(self, expected_kind="lens.portal"):
        kind, message = await asyncio.wait_for(self.sent.get(), 1)
        self.assertEqual(kind, expected_kind)
        self.assertEqual(message["id"], self.ident)
        return message

    @patch("portal_probe._origin")
    async def test_no_ready_until_connected_and_only_root_request(self, origin):
        gate = asyncio.Event()

        async def connect():
            await gate.wait()
            return self.reader, self.writer, 404

        origin.side_effect = connect
        root = b"HTTP/1.1 204 No Content\r\n\r\n"
        self.reader.feed_data(root)
        self.reader.feed_eof()
        self.dispatch("open")
        self.dispatch("open")
        self.dispatch("CONNECT")
        await asyncio.sleep(0)
        self.assertTrue(self.sent.empty())
        with patch("builtins.print") as log:
            gate.set()
            self.assertEqual((await self.response())["op"], "ready")
            log.assert_not_called()
        self.dispatch("get", url="https://other.invalid/")
        self.assertEqual(base64.b64decode((await self.response())["data"]), root)
        self.writer.write.assert_called_once_with(b"GET / HTTP/1.1\r\nHost: portal.fb.com\r\nConnection: close\r\n\r\n")
        origin.assert_awaited_once_with()

    @patch("portal_probe._origin")
    async def test_calibration_page_keeps_its_reply_type(self, origin):
        origin.return_value = self.reader, self.writer, 404
        self.dispatch("open", "lab.portal")
        self.assertEqual((await self.response("lab.portal"))["op"], "ready")
        self.dispatch("close", "lab.portal")
        await self.portal.close()
        self.writer.close.assert_called_once()

    @patch("portal_probe._origin")
    async def test_replaced_bridge_closes_pending_origin(self, origin):
        origin.return_value = self.reader, self.writer, 404
        self.dispatch("open")
        self.assertEqual((await self.response())["op"], "ready")
        await self.portal.close()
        self.writer.close.assert_called_once()
        self.assertFalse(self.portal.calls)

    @patch("portal_probe._origin", side_effect=ConnectionError)
    async def test_no_success_on_error(self, origin):
        self.dispatch("open")
        self.assertEqual((await self.response())["op"], "end")

    @patch("portal_probe.getproxies", return_value={})
    @patch("portal_probe.asyncio.open_connection")
    async def test_ignores_unrelated_response(self, dial, proxies):
        dial.return_value = self.reader, self.writer
        self.reader.feed_data(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
        with self.assertRaises(ConnectionError):
            await _origin()
        self.writer.close.assert_called_once()
