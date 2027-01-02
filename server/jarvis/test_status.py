"""Read-only Mac discovery. All sockets here stay on loopback."""
from __future__ import annotations

import asyncio
import contextlib
import io
from pathlib import Path
import tempfile
import unittest
from unittest.mock import AsyncMock, patch

import handoff
import hosts
import manage


class HealthTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.ip = "127.0.0.1"
        self.net = handoff.Network(7, self.ip, frozenset([self.ip]))
        self.reply = b'{"ok":true,"service":"jarvisd"}'
        self.code = b"200 OK"
        self.requests = []

        async def handle(reader, writer):
            try:
                self.requests.append(await reader.readuntil(b"\r\n\r\n"))
                if self.reply is None:
                    await reader.read()
                    return
                writer.write(b"HTTP/1.1 " + self.code + b"\r\nLocation: /redirect\r\nContent-Length: "
                             + str(len(self.reply)).encode() + b"\r\n\r\n" + self.reply)
                await writer.drain()
            finally:
                writer.close()
                await writer.wait_closed()

        self.server = await self.enterAsyncContext(await asyncio.start_server(handle, self.ip, 0))
        self.enterContext(patch.object(manage, "PORT", self.server.sockets[0].getsockname()[1]))

    async def test_anonymous_health_only(self):
        self.assertEqual(await manage.peer_status(self.net), {self.ip: "在线"})
        request, = self.requests
        self.assertTrue(request.startswith(b"GET /api/v1/health HTTP/1.1\r\n"))
        self.assertNotIn(b"authorization", request.lower())
        self.assertNotIn(b"cookie", request.lower())

    async def test_bad_responses_are_not_online_and_no_redirect_is_followed(self):
        self.code = b"302 Found"
        self.assertEqual(await manage.peer_status(self.net), {self.ip: "未确认"})
        self.assertEqual(len(self.requests), 1)
        self.code = b"200 OK"
        for body in [b'{"ok":true}', b'{"service":"jarvisd","ok":false}', b'[]', b'invalid', self.reply + b' '*4096]:
            self.reply = body
            self.assertEqual(await manage.peer_status(self.net), {self.ip: "未确认"})

    async def test_timeout_is_distinct_from_refused(self):
        self.reply = None
        self.assertEqual(await asyncio.wait_for(manage.peer_status(self.net), 4), {self.ip: "未确认"})
        self.server.close()
        await self.server.wait_closed()
        self.assertEqual(await manage.peer_status(self.net), {self.ip: "未监听"})


class StatusTests(unittest.TestCase):
    def test_local_name_prefers_this_mac_and_works_without_tailscale(self):
        net = handoff.Network(7, "local", frozenset(["other"]),
                              names={"local": "studio-mini", "other": "other-mac"})
        with patch("manage.os.uname") as uname:
            self.assertEqual(manage.local_mac_name(net), "studio-mini")
            uname.assert_not_called()
            uname.return_value.nodename = "书房-Mac.local"
            self.assertEqual(manage.local_mac_name(None), "书房-Mac")
            for invalid in ("localhost", "bad\nname", "  "):
                uname.return_value.nodename = invalid
                self.assertEqual(manage.local_mac_name(None), "")

    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.object(hosts, "ROOT", self.root))
        self.enterContext(patch.object(manage, "installed", return_value=False))
        self.loaded = self.enterContext(patch.object(manage, "loaded", return_value=False))
        self.ready = self.enterContext(patch.object(manage, "ready", return_value={"phase": "idle", "device": {}}))
        net = handoff.Network(7, "local", frozenset(["remote"]), names={"local": "laptop", "remote": "mini"})
        self.network = self.enterContext(patch.object(handoff, "network", return_value=net))
        self.query = self.enterContext(patch.object(manage, "peer_status", AsyncMock(return_value={"remote": "在线"})))
        self.output = self.enterContext(contextlib.redirect_stdout(io.StringIO()))
        self.enterContext(contextlib.redirect_stderr(self.output))
        self.enterContext(patch.object(handoff.Handoff, "claim", side_effect=AssertionError))
        self.enterContext(patch.object(manage, "start", side_effect=AssertionError))

    @patch.dict("os.environ", {"JARVIS_LANG": "en"})
    def test_english_status_keeps_remote_identity_and_detects_multiple_owners(self):
        self.loaded.return_value = True
        self.ready.return_value = {"phase": "thinking", "device": {"phoneConnected": True}}
        self.network.return_value.names["remote"] = "书房-Mac"
        manage.status()
        output = self.output.getvalue()
        self.assertIn("laptop  ·  Online (local)", output)
        self.assertIn("书房-Mac  ·  Online (remote)", output)
        self.assertIn("Multiple Mac bridges", output)
        self.assertIn("Status  Thinking", output)
        self.assertIn("Phone Connected    Glasses Disconnected", output)
        self.assertNotIn("在线", output)

    @patch.dict("os.environ", {"JARVIS_LANG": "zh"})
    def test_independent_standby_sees_owner_without_claiming(self):
        hosts.enroll("main")
        manage.status()
        output = self.output.getvalue()
        self.assertIn("laptop  ·  备用（本机）", output)
        self.assertIn("mini  ·  在线（远程）", output)
        self.assertNotIn("当前没有主机在线", output)
        self.assertNotIn("jarvis start", output)
        self.assertFalse(hosts.request("list")["owner"])
        self.ready.assert_not_called()
        with self.assertRaises(manage.Problem):
            manage.status(require_local=True)

    @patch.dict("os.environ", {"JARVIS_LANG": "zh"})
    def test_new_install_can_query_without_registering(self):
        manage.status()
        self.assertIn("mini  ·  在线（远程）", self.output.getvalue())
        self.assertFalse(list(self.root.iterdir()))

    @patch.dict("os.environ", {"JARVIS_LANG": "zh"})
    def test_simultaneous_owners_are_visible_without_takeover(self):
        self.loaded.return_value = True
        manage.status()
        output = self.output.getvalue()
        self.assertIn("laptop  ·  在线（本机）", output)
        self.assertIn("mini  ·  在线（远程）", output)
        self.assertIn("同时在线", output)

    @patch.dict("os.environ", {"JARVIS_LANG": "zh"})
    def test_no_false_global_offline_when_uncertain(self):
        self.query.return_value = {"remote": "未确认"}
        with self.assertRaisesRegex(manage.Problem, "本机桥接未启动"):
            manage.status()
        self.assertIn("mini  ·  未确认", self.output.getvalue())
        self.assertNotIn("当前没有主机在线", self.output.getvalue())

    @patch.dict("os.environ", {"JARVIS_LANG": "zh"})
    def test_unavailable_tailscale_does_not_hide_local_state(self):
        self.network.side_effect = hosts.HostError("读取超时")
        self.loaded.return_value = True
        manage.status()
        self.query.assert_not_called()
        self.assertIn("读取超时", self.output.getvalue())
        self.assertIn("桥接在线", self.output.getvalue())

    @patch.dict("os.environ", {"JARVIS_LANG": "zh"})
    def test_local_failure_does_not_hide_remote(self):
        self.loaded.return_value = True
        self.ready.side_effect = manage.Problem("桥接尚未就绪")
        with self.assertRaisesRegex(manage.Problem, "桥接尚未就绪"):
            manage.status()
        self.assertIn("mini  ·  在线（远程）", self.output.getvalue())
        self.assertNotIn("在线（本机）", self.output.getvalue())
