"""Exercise listener lifetime without opening any LAN or VPN socket."""
import unittest
from unittest.mock import AsyncMock, Mock, patch

import lan
from listeners import PrivateListener


class ListenerTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.patch("listeners.lan.CERT").is_file.return_value = True
        self.patch("listeners.lan.KEY").is_file.return_value = True
        self.tls = self.patch("listeners.lan.tls")
        self.serve = self.patch("listeners.serve", new_callable=AsyncMock)
        self.resolve = Mock(return_value="100.85.21.5")
        self.handler = AsyncMock()
        self.listener = PrivateListener("Mesh", self.resolve, self.handler, {"compression": None})

    def patch(self, path, **kwargs):
        p = patch(path, **kwargs)
        self.addCleanup(p.stop)
        return p.start()

    async def test_revoke_drops_only_mesh_connections_and_later_revalidates(self):
        vpn, wifi = Mock(wait_closed=AsyncMock()), Mock(wait_closed=AsyncMock())
        self.serve.side_effect = [vpn, wifi, OSError(), vpn]
        local = PrivateListener("Wi-Fi", lambda: "192.168.1.2", self.handler, {})
        await self.listener.refresh()
        self.serve.assert_awaited_once_with(self.listener._accept, "100.85.21.5", lan.PORT,
                                           ssl=self.tls.return_value, compression=None)
        await self.listener.refresh()
        await local.refresh()
        self.resolve.return_value = None
        await self.listener.refresh()
        vpn.close.assert_called_once()
        vpn.wait_closed.assert_awaited_once()
        wifi.close.assert_not_called()
        self.assertEqual(self.serve.await_count, 2)
        self.resolve.return_value = "100.104.74.23"
        await self.listener.refresh()
        self.assertIsNone(self.listener.bound)
        await self.listener.refresh()
        self.assertEqual(self.listener.bound, self.resolve.return_value)
        lan.KEY.is_file.return_value = False
        await self.listener.refresh()
        self.assertIsNone(self.listener.bound)
        self.assertEqual(vpn.close.call_count, 2)
        await local.close()

    async def test_no_bind_to_wildcard_public_dns_or_other_route(self):
        for address in ("", None, "::", "0.0.0.0", "1.1.1.1", "10.0.0.8", "localhost"):
            self.resolve.return_value = address
            await self.listener.refresh()
        self.serve.assert_not_awaited()

    async def test_mesh_rejects_non_mesh_peers(self):
        for address in ("127.0.0.1", "192.168.0.12", "203.0.113.5", "100.100.100.100"):
            ws = Mock(remote_address=(address, 1234), close=AsyncMock())
            await self.listener._accept(ws)
            ws.close.assert_awaited_once()
        self.handler.assert_not_awaited()
        ws = Mock(remote_address=("100.86.32.1", 1234))
        await self.listener._accept(ws)
        self.handler.assert_awaited_once_with(ws)
