"""Simulated hosts use isolated runtime directories and no real SSH, Codex or launchd."""
from __future__ import annotations

import asyncio
from concurrent.futures import ThreadPoolExecutor
import contextlib
import io
import json
from pathlib import Path
import secrets
import sqlite3
import subprocess
import tempfile
import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock, call, patch

from starlette.testclient import TestClient
from starlette.websockets import WebSocketDisconnect

import hosts
import manage
from codex_hub import CodexDaemonConnection
from jarvisd import JarvisHubState, create_app
from test_jarvis import AUTH, BRIDGE_URL, TEST_TOKEN, FakeCodexHub, FakeSpeechEngine, _upload


class RegistryTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.object(hosts, "ROOT", self.root))
        hosts.enroll("mini")
        self.local = hosts.identity()
        self.peer = dict(self.local, name="other", key=secrets.token_hex(32))
        self.rpc(self.peer, "join")
        self.first, self.second = secrets.token_hex(32), secrets.token_hex(32)

    def rpc(self, client, op, **args):
        return hosts.dispatch(self.root, dict(client, op=op, **args))

    def claim(self, client, session, generation=0, op="claim"):
        return self.rpc(client, op, session=session, generation=generation)

    def test_registration_is_stable_private_and_pins_registry(self):
        hosts.enroll("mini")
        self.assertEqual(hosts.identity(), self.local)
        self.assertEqual((self.root / "host.json").stat().st_mode & 0o777, 0o600)
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            hosts.show()
        self.assertIn("other", output.getvalue())
        for value in ("original", self.local["key"], self.local["registry"]):
            self.assertNotIn(value, output.getvalue())
        with self.assertRaises(hosts.HostError):
            hosts.enroll("another")
        for change in (dict(key="0" * 64), dict(registry="1" * 64)):
            with self.assertRaises(hosts.HostError):
                self.rpc(dict(self.peer, **change), "list")
        with self.assertRaises(hosts.HostError):
            self.rpc(dict(self.peer, name="mini"), "join")

    def test_ssh_uses_stdin_pins_registry_and_fails_closed(self):
        def ssh(argv, **kwargs):
            msg = json.loads(kwargs["input"])
            self.assertNotIn("thread", msg)
            self.assertNotIn(msg["key"], " ".join(argv))
            self.assertIn("-oStrictHostKeyChecking=yes", argv)
            result = hosts.dispatch(self.root, msg)
            return subprocess.CompletedProcess(argv, 0, json.dumps(result).encode())

        with patch.object(hosts, "ROOT", self.root / "laptop"), patch("subprocess.run", side_effect=ssh):
            hosts.enroll("laptop", "fixed")
            self.assertIn("laptop", hosts.request("list")["hosts"])
            with self.assertRaises(hosts.HostError):
                hosts.enroll("laptop")
            session = hosts.Session(hosts.claim())
            self.assertFalse(session.renew())
            session.release()
            with patch("subprocess.run", side_effect=subprocess.TimeoutExpired("ssh", 1)):
                with self.assertRaises(hosts.HostError):
                    hosts.claim()
            self.assertFalse((hosts.ROOT / "registry.sqlite3").exists())
        with patch("subprocess.run") as run, self.assertRaises(hosts.HostError):
            hosts._send("-oProxyCommand=bad", {})
        run.assert_not_called()

    def test_simultaneous_starts_have_one_winner(self):
        def try_start(pair):
            try:
                return self.claim(*pair)["owner"]
            except hosts.HostError:
                return None

        with ThreadPoolExecutor(max_workers=2) as workers:
            winners = list(workers.map(try_start, [(self.local, self.first), (self.peer, self.second)]))
        self.assertCountEqual(winners, [None, hosts.request("list")["owner"]])
        self.assertEqual(hosts.request("list")["generation"], 1)

    def test_handoff_waits_for_exit_and_fences_late_requests(self):
        self.claim(self.local, self.first)
        self.assertTrue(self.claim(self.peer, self.second, 1)["waiting"])
        self.assertTrue(self.claim(self.peer, self.second, op="wait")["waiting"])
        with self.assertRaises(hosts.HostError):
            self.claim(self.local, secrets.token_hex(32), 1)
        old = hosts.Session(self.first)
        self.assertTrue(old.renew())
        old.release()
        self.assertEqual(self.claim(self.peer, self.second, op="wait")["owner"], "other")
        for op in ("tick", "release", "check", "turn"):
            with self.assertRaises(hosts.HostError):
                self.rpc(self.local, op, session=self.first)
        self.assertEqual(hosts.request("list")["owner"], "other")

    def test_legacy_shared_binding_is_removed_without_resetting_owner_or_identity(self):
        self.claim(self.local, self.first)
        with contextlib.closing(sqlite3.connect(self.root / "registry.sqlite3")) as db:
            with db:
                state = json.loads(db.execute("SELECT state FROM registry").fetchone()[0])
                state["thread"] = hosts.digest("previous")
                db.execute("UPDATE registry SET state=?", (json.dumps(state),))
            self.assertTrue(self.claim(self.peer, self.second, 1)["waiting"])
            old = hosts.Session(self.first)
            self.assertTrue(old.renew())
            old.release()
            self.assertEqual(self.claim(self.peer, self.second, op="wait")["owner"], "other")
            saved = json.loads(db.execute("SELECT state FROM registry").fetchone()[0])
            self.assertNotIn("thread", saved)
            self.assertEqual(saved["id"], self.local["registry"])
            self.assertEqual(saved["members"], state["members"])

    def test_interrupted_start_cancels_pending_handoff(self):
        self.claim(self.peer, self.second)
        with patch("hosts.time.sleep", side_effect=KeyboardInterrupt), contextlib.redirect_stdout(io.StringIO()):
            with self.assertRaises(KeyboardInterrupt):
                hosts.claim()
        self.assertFalse(self.rpc(self.peer, "tick", session=self.second)["pending"])
        self.assertEqual(hosts.request("list")["owner"], "other")

    def test_expired_owner_cannot_rejoin_or_release_replacement(self):
        with patch("hosts.time.time", return_value=100):
            self.claim(self.local, self.first)
            old = hosts.Session(self.first)
            old.renew()
            self.assertTrue(old.valid())
        with patch("hosts.time.time", return_value=100 + hosts.LEASE + 1):
            self.assertFalse(old.valid())
            self.assertFalse(hosts.request("list")["owner"])
            self.assertEqual(self.claim(self.peer, self.second, 1)["owner"], "other")
            with self.assertRaises(hosts.HostError):
                old.renew()
            old.release()
            self.assertEqual(hosts.request("list")["owner"], "other")

    def test_manual_ticket_is_single_use_and_is_not_auto_restarted(self):
        session = hosts.prepare_start()
        with hosts.service_lock():
            self.assertEqual(hosts.consume_start().session, session.session)
            with self.assertRaises(hosts.HostError):
                hosts.consume_start()
            with self.assertRaises(hosts.HostError):
                hosts.prepare_start()
        hosts.finish_stop()
        self.assertFalse(hosts.request("list")["owner"])
        self.assertFalse((self.root / "session.json").exists())

    def test_manual_bootstrap_stays_outside_launch_agents(self):
        with patch.multiple(manage, RUNTIME=self.root, LOGS=self.root / "logs", AGENT=self.root / "login.plist",
                            loaded=Mock(return_value=False), job=Mock(return_value=None), check_environment=Mock(),
                            binding=Mock(return_value="original"), inspect_codex=AsyncMock(), wait_ready=Mock(),
                            usb_reverse=Mock(), launchctl=Mock()):
            manage.start("start")
            self.assertFalse(manage.AGENT.exists())
            self.assertEqual(manage.launchctl.call_args_list, [
                call("bootstrap", manage.DOMAIN, str(self.root / "session.plist")),
                call("kickstart", f"{manage.DOMAIN}/{manage.LABEL}")])
            hosts.finish_stop()
            manage.launchctl.side_effect = manage.Problem("failed")
            with self.assertRaises(manage.Problem):
                manage.start("start")
            self.assertFalse(hosts.request("list")["owner"])

    def test_unregistered_or_failed_local_check_cannot_ask_other_host_to_exit(self):
        self.claim(self.peer, self.second)
        with patch.multiple(manage, loaded=Mock(return_value=False), check_environment=Mock(),
                            binding=Mock(return_value="original"), inspect_codex=AsyncMock(side_effect=manage.Problem())):
            with self.assertRaises(manage.Problem):
                manage.start("start")
        with patch.object(hosts, "ROOT", self.root / "empty"), self.assertRaises(hosts.HostError):
            hosts.claim()
        self.assertFalse(self.rpc(self.peer, "tick", session=self.second)["pending"])

    def test_only_quiescent_codex_allows_transfer(self):
        for status in ("active", "systemError", "unknown", "idle", "notLoaded"):
            conn = AsyncMock()
            conn.call.side_effect = [{"account": {"type": "test"}},
                                     {"thread": {"id": "original", "status": {"type": status}}}]
            with patch("codex_hub.CodexDaemonConnection", return_value=conn):
                if status in ("idle", "notLoaded"):
                    asyncio.run(manage.inspect_codex("original", require_idle=True))
                else:
                    with self.assertRaises(manage.Problem):
                        asyncio.run(manage.inspect_codex("original", require_idle=True))

    def test_monitor_rejects_busy_then_drains_idle_owner(self):
        self.claim(self.local, self.first)
        session = hosts.Session(self.first)
        session.renew()
        state = SimpleNamespace(codex=SimpleNamespace(master_thread_id="original"), busy=Mock(return_value=True))
        server = SimpleNamespace(should_exit=False)
        self.claim(self.peer, self.second, 1)

        async def exercise():
            with patch.object(hosts, "POLL", 0.005), patch.object(manage, "inspect_codex", AsyncMock()):
                task = asyncio.create_task(manage.monitor(session, state, server))
                for _ in range(100):
                    await asyncio.sleep(0.01)
                    if not self.rpc(self.local, "tick", session=self.first)["pending"]:
                        break
                with self.assertRaises(hosts.HostError):
                    self.claim(self.peer, self.second, op="wait")
                self.assertFalse(server.should_exit)
                state.busy.return_value = False
                self.assertTrue(self.claim(self.peer, self.second, 1)["waiting"])
                await asyncio.wait_for(task, 2)
                self.assertTrue(server.should_exit)
                self.assertFalse(session.valid())
                self.assertEqual(hosts.request("list")["owner"], "mini")
                session.release()
                self.assertEqual(self.claim(self.peer, self.second, op="wait")["owner"], "other")
        asyncio.run(exercise())

    def test_cross_host_retry_and_conflict_without_shared_media(self):
        self.claim(self.local, self.first)
        one = hosts.Session(self.first)
        one.renew()
        self.assertEqual(asyncio.run(one.record("turn1", b"hello")), "new")
        one.release()
        self.claim(self.peer, self.second, 1)
        for audio, receipt in ((b"hello", "duplicate"), (b"different", "conflict")):
            result = self.rpc(self.peer, "turn", session=self.second, turn=hosts.digest("turn1"),
                              content=hosts.digest(audio.decode()))
            self.assertEqual(result["receipt"], receipt)

    def test_duplicate_phone_upload_on_another_disk_does_not_dispatch_twice(self):
        self.claim(self.local, self.first)
        session = hosts.Session(self.first)
        session.renew()
        payload = _upload("upload")
        for disk, duplicate in (("first", False), ("second", True)):
            state = JarvisHubState(token=TEST_TOKEN, codex=FakeCodexHub(), speech=FakeSpeechEngine(),
                                   session=session, audio_cache_dir=self.root / disk)
            with patch.object(state, "_start_reply") as reply, patch.object(state, "_submit_without_output") as deferred:
                with TestClient(create_app(state)) as client:
                    result = client.post("/api/v1/chat/audio", json=dict(payload, deferred=duplicate), headers=AUTH).json()
                    self.assertTrue(result["ok"])
                    self.assertEqual(result.get("duplicate", False), duplicate)
                self.assertEqual(reply.call_count, 0 if duplicate else 1)
                deferred.assert_not_called()

    def test_stale_process_with_local_time_remaining_is_fenced_before_codex(self):
        self.claim(self.local, self.first)
        old = hosts.Session(self.first)
        old.renew()
        self.rpc(self.local, "release", session=self.first)
        self.claim(self.peer, self.second, 1)
        self.assertTrue(old.valid())
        for method in ("turn/start", "turn/steer", "thread/start"):
            with self.assertRaises(hosts.HostError):
                asyncio.run(old.admit(method))

    def test_temporary_outage_keeps_upload_retryable_without_double_dispatch(self):
        self.claim(self.local, self.first)
        session = hosts.Session(self.first)
        session.renew()
        state = JarvisHubState(token=TEST_TOKEN, codex=FakeCodexHub(), speech=FakeSpeechEngine(),
                               session=session, audio_cache_dir=self.root / "recordings")
        payload = _upload("network")
        with TestClient(create_app(state)) as client, patch.object(state, "_start_reply") as submit:
            with patch.object(session, "record", side_effect=hosts.HostError):
                self.assertEqual(client.post("/api/v1/chat/audio", json=payload, headers=AUTH).status_code, 503)
            submit.assert_not_called()
            self.assertTrue(client.post("/api/v1/chat/audio", json=payload, headers=AUTH).json()["ok"])
            self.assertTrue(client.post("/api/v1/chat/audio", json=payload, headers=AUTH).json()["duplicate"])
            submit.assert_called_once()

    def test_expired_session_closes_existing_socket_and_blocks_http_and_codex(self):
        self.claim(self.local, self.first)
        session = hosts.Session(self.first)
        session.renew()
        state = JarvisHubState(token=TEST_TOKEN, codex=FakeCodexHub(), speech=FakeSpeechEngine(),
                               session=session, audio_cache_dir=self.root / "audio")
        with TestClient(create_app(state)) as client:
            with client.websocket_connect(BRIDGE_URL) as ws:
                self.assertEqual(ws.receive_json()["type"], "bridge.welcome")
                session.deadline = 0
                ws.send_json(_upload("old"))
                with self.assertRaises(WebSocketDisconnect):
                    ws.receive_json()
            self.assertEqual(client.get("/api/v1/health").status_code, 503)
            self.assertEqual(client.post("/api/v1/chat/audio", json=_upload("late"), headers=AUTH).status_code, 503)
            self.assertEqual(client.post("/internal/glasses/control", headers=AUTH).status_code, 503)
            self.assertFalse(state.codex.asked)
        conn = CodexDaemonConnection()
        conn.admission = session.admit
        conn._ws = AsyncMock()
        for method in ("turn/start", "turn/steer"):
            with self.assertRaises(hosts.HostError):
                asyncio.run(conn.call(method, _skip_ensure=True))
        conn._ws.send.assert_not_awaited()
