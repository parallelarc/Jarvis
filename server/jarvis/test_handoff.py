"""Use synthetic Tailscale status and loopback sockets. Never contact a real peer."""
from __future__ import annotations

import asyncio
import ipaddress
import json
import os
import subprocess
import unittest
from unittest.mock import AsyncMock, Mock, patch

import handoff
from hosts import HostError


class NetworkTests(unittest.TestCase):
    def setUp(self):
        self.me = dict(ID="local", OS="macOS", UserID=7, Online=True, TailscaleIPs=["100.64.0.1"])
        self.other = dict(self.me, ID="another", TailscaleIPs=["100.64.0.2"])
        self.status = dict(BackendState="Running", Self=self.me, Peer={"other": self.other})

    def parse(self):
        return handoff.parse_status(json.dumps(self.status).encode())

    def test_background_job_forces_cli_only_in_the_subprocess(self):
        def command(args, *, env, **kwargs):
            self.assertEqual(args, ["test", "status", "--json"])
            return json.dumps(self.status) if env.get("TAILSCALE_BE_CLI") == "1" else "GUI"

        with patch.dict(os.environ, {"HOME": "/sample"}, clear=True), \
                patch("tailscale_cli.find", return_value="test"), patch("subprocess.check_output", side_effect=command):
            self.assertEqual(handoff.network(), self.parse())
            self.assertNotIn("TAILSCALE_BE_CLI", os.environ)

    def test_unusable_output_and_timeout_do_not_bypass_handoff_or_log_details(self):
        with patch("tailscale_cli.find", return_value="test"), patch("subprocess.check_output") as command:
            command.return_value = "unexpected-private-output"
            with self.assertRaisesRegex(HostError, "状态格式异常") as error:
                handoff.network()
            self.assertNotIn("unexpected-private-output", str(error.exception))
            command.side_effect = subprocess.TimeoutExpired("test", 2)
            with self.assertRaisesRegex(HostError, "超时"):
                handoff.network()

    def test_only_the_owners_online_personal_macs_are_eligible(self):
        self.assertEqual(self.parse().peers, {"100.64.0.2"})
        for fields in (dict(UserID=8), dict(Online=False), dict(Tags=["tag:server"]),
                       dict(OS="iOS"), dict(OS="linux"), dict(AltSharerUserID=8),
                       dict(Expired=True), dict(ID="local"), dict(TailscaleIPs=["192.0.2.2"])):
            with self.subTest(fields=fields):
                self.status["Peer"]["other"] = dict(self.other, **fields)
                self.assertFalse(self.parse().peers)

    def test_display_names_are_limited_to_eligible_macs_and_exclude_control_characters(self):
        self.me.update(HostName="My Mac")
        self.other.update(DNSName="mini.example.invalid.", HostName="unsafe\nname")
        self.status["Peer"]["foreign"] = dict(self.other, ID="foreign", UserID=8, HostName="other",
                                              TailscaleIPs=["100.64.0.3"])
        self.assertEqual(self.parse().names, {"100.64.0.1": "My Mac", "100.64.0.2": "mini"})
        self.other["DNSName"] = None
        self.assertEqual(self.parse().names, {"100.64.0.1": "My Mac"})

    def test_discovery_phones_never_gain_mac_takeover_rights(self):
        phone = dict(self.other, ID="phone", OS="android", TailscaleIPs=["100.64.0.3"])
        self.status["Peer"]["phone"] = phone
        self.assertEqual(self.parse().phones, {"100.64.0.3"})
        self.assertEqual(self.parse().peers, {"100.64.0.2"})
        for fields in (dict(UserID=9), dict(Online=False), dict(Tags=["tag:other"]),
                       dict(AltSharerUserID=8), dict(Expired=True), dict(ShareeNode=True)):
            with self.subTest(fields=fields):
                self.status["Peer"]["phone"] = dict(phone, **fields)
                self.assertFalse(self.parse().phones)

    def test_missing_owner_and_unverified_network_cannot_start_a_handoff(self):
        for changes in (dict(UserID=None), dict(Tags=["tag:shared"]), dict(Online=False)):
            self.status["Self"] = dict(self.me, **changes)
            with self.assertRaises(HostError):
                self.parse()
        with patch("tailscale_cli.find", return_value="test"), \
                patch("subprocess.check_output", side_effect=OSError), self.assertRaises(HostError):
            handoff.network()


class TakeoverTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        # Both ends of the socket represent different Macs on the same test interface.
        self.ip = "127.0.0.1"
        self.local = handoff.Network(7, self.ip, frozenset([self.ip]))
        self.enterContext(patch.object(handoff, "IPV4", ipaddress.ip_network("127.0.0.0/8")))
        self.network = self.enterContext(patch.object(handoff, "network", return_value=self.local))
        self.enterContext(patch.object(handoff, "PORT", 0))
        self.retire = Mock()
        self.old = await self.enterAsyncContext(handoff.coordinate(self.retire))
        self.old.starting = False
        self.new = handoff.Handoff(self.local, Mock())
        self.new.port = self.old.port

    async def test_receiver_closes_admission_before_acknowledging(self):
        self.assertTrue(await self.new.claim())
        self.retire.assert_called_once_with()
        self.assertTrue(self.old.closed)
        self.assertFalse(self.new.closed)
        self.assertFalse(self.new.starting)

    async def test_update_never_asks_a_new_owner_to_exit(self):
        with self.assertRaisesRegex(HostError, "保持离线"):
            await self.new.claim(takeover=False)
        self.retire.assert_not_called()
        self.assertFalse(self.old.closed)
        self.assertFalse(self.new.starting)

    async def test_update_can_resume_without_another_listener(self):
        with patch("asyncio.open_connection", side_effect=ConnectionRefusedError):
            self.assertFalse(await self.new.claim(takeover=False))
        self.assertFalse(self.new.starting)

    async def test_changed_account_cannot_displace_current_owner(self):
        self.network.return_value = handoff.Network(9, self.ip, self.local.peers)
        with self.assertRaises(HostError):
            await self.new.claim()
        self.retire.assert_not_called()
        with self.assertRaises(HostError):
            await self.old.refresh()

    async def test_stale_challenge_and_unknown_peer_do_not_stop_the_bridge(self):
        reader, writer = await asyncio.open_connection(self.ip, self.old.port)
        try:
            greeting = await reader.readline()
            self.assertTrue(greeting.startswith(handoff.PREFIX))
            writer.write(b"START " + b"0" * 32 + b" " + b"f" * 32 + b"\n")
            self.assertFalse(await asyncio.wait_for(reader.readline(), 1))
        finally:
            writer.close()
        self.old.local = self.network.return_value = handoff.Network(7, self.ip, frozenset())
        with self.assertRaises(HostError):
            await self.new.claim()
        self.retire.assert_not_called()

    async def test_simultaneous_starts_use_one_winner(self):
        self.old.starting = True
        self.old.ticket, self.new.ticket = b"b" * 32, b"a" * 32
        with self.assertRaises(HostError):
            await self.new.claim()
        self.retire.assert_not_called()
        self.new.ticket = b"c" * 32
        self.assertTrue(await self.new.claim())
        self.retire.assert_called_once()

    async def test_two_listeners_start_at_once(self):
        self.old.starting = True
        async with handoff.coordinate(Mock()) as other:
            self.old.ticket, other.ticket = b"a" * 32, b"b" * 32
            self.old.port, other.port = other.port, self.old.port
            results = await asyncio.gather(self.old.claim(), other.claim(), return_exceptions=True)
            self.assertIsInstance(results[0], HostError)
            self.assertIs(results[1], True)
            self.assertTrue(self.old.closed)
            self.assertFalse(other.closed)

    async def test_contact_all_and_fail_closed_on_uncertain_response(self):
        self.new.local = handoff.Network(7, self.ip, frozenset(["one", "two", "three"]))
        self.new._contact = AsyncMock(side_effect=[True, True, TimeoutError()])
        with self.assertRaises(HostError):
            await self.new.claim()
        self.assertEqual(self.new._contact.await_count, 3)
        self.assertTrue(self.new.starting)

    async def test_no_listener_means_no_takeover_notification(self):
        with patch("asyncio.open_connection", side_effect=ConnectionRefusedError):
            self.assertFalse(await self.new.claim())

    async def test_no_tailscale_keeps_standalone_use_local(self):
        self.network.return_value = None
        with patch("asyncio.start_server") as listen:
            async with handoff.coordinate(self.retire) as group:
                self.assertIsNone(group)
            listen.assert_not_called()
