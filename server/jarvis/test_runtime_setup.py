"""Deployment checks without network, launchd, real accounts, or device commands."""
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import AsyncMock, patch

import mcp_check
import runtime_setup as setup


class RuntimeTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.source = self.root / "src"
        self.source.mkdir()
        self.lock = self.source / "requirements.txt"
        self.lock.write_text("example==1.0\n")

    def test_valid_environment_is_reused_even_without_network(self):
        with patch.object(setup, "usable", return_value=True), patch.object(subprocess, "run") as run:
            self.assertEqual(setup.prepare_python(self.root, self.source, self.root / "live"), self.root / "live")
        run.assert_not_called()

    def test_installer_rejects_unpinned_and_command_line_requirements(self):
        for entry in ("--index-url https://example.invalid", "-r foo", "name", "x>=1", "url @ git+https://example.invalid"):
            self.lock.write_text(entry)
            with self.assertRaises(ValueError):
                setup.prepare_python(self.root, self.source)

    def test_dependency_failure_preserves_previous_environment(self):
        env = self.root / "venvs" / setup.sha(self.lock)
        env.mkdir(parents=True)
        (env / ".ready").touch()
        with patch.object(setup, "usable", return_value=False), patch.object(subprocess, "check_output", return_value="python"), \
                patch.object(subprocess, "run", side_effect=subprocess.CalledProcessError(1, "uv")):
            with self.assertRaises(subprocess.CalledProcessError):
                setup.prepare_python(self.root, self.source)
        self.assertTrue((env / ".ready").exists())
        self.assertEqual(list(env.parent.iterdir()), [env])

    def test_codex_checksum_failure_never_overwrites_running_program(self):
        folder = self.root / "bin"
        folder.mkdir()
        old = folder / "codex"
        old.write_bytes(b"old")

        def download(command, **kwargs):
            Path(command[-1]).write_bytes(b"wrong")

        with patch.object(setup, "works", return_value=False), patch.object(subprocess, "run", side_effect=download):
            with self.assertRaisesRegex(ValueError, "校验"):
                setup.install_codex(self.root)
        self.assertEqual(old.read_bytes(), b"old")

    def test_all_codex_companions_required(self):
        with patch.object(subprocess, "run") as run:
            run.return_value.stdout = "codex-cli " + setup.VERSION
            self.assertTrue(setup.works(self.root))
            self.assertEqual([c.args[0][0].name for c in run.call_args_list], list(setup.TOOLS))
            run.side_effect = [run.return_value, FileNotFoundError()]
            self.assertFalse(setup.works(self.root))


class ProbeTests(unittest.IsolatedAsyncioTestCase):
    async def probe(self, reply, tools=("glasses_status", "glasses_take_photo")):
        conn = AsyncMock()
        conn.call.side_effect = [{"data": [{"name": "jarvis_glasses", "tools": dict.fromkeys(tools)}]}, reply]
        result = await mcp_check.verify_tools(conn, "bound", ["glasses_status", "glasses_take_photo"])
        self.assertEqual(conn.call.await_count, 2)
        conn.call.assert_awaited_with("mcpServer/tool/call", {"server": "jarvis_glasses", "threadId": "bound",
                                                             "tool": "glasses_status", "arguments": {}})
        return result

    async def test_live_tool_reply_and_explicit_offline_are_distinct(self):
        import json
        for connected, error, label in [
            (True, None, "手机已响应"), (False, "PHONE_OFFLINE", "手机离线"),
            (True, "GLASSES_OFFLINE", "手机已响应，眼镜暂不可用"),
            (True, "NO_DEVICE_RECEIPT", "手机暂未回执"),
        ]:
            status = dict(phase="idle", lastReported=dict(phoneConnected=connected),
                          runtimeError=error, runtime=None if error else {})
            self.assertEqual(await self.probe({"content": [{"text": json.dumps(status)}]}), label)
        for attr, label in [({"hinge": "CLOSED"}, "眼镜已折叠"), ({"mount": "DOFF"}, "眼镜未佩戴")]:
            device = dict(phoneConnected=True, glassesConnected=True, **attr)
            status = dict(phase="idle", lastReported=device, runtimeError="GLASSES_OFFLINE")
            self.assertEqual(await self.probe({"content": [{"text": json.dumps(status)}]}), "手机已响应，" + label)

    async def test_registration_or_http_health_alone_never_passes(self):
        with self.assertRaises(RuntimeError):
            await self.probe({}, tools=["glasses_status"])
        with self.assertRaises(RuntimeError):
            await self.probe({"isError": True})
        with self.assertRaises(RuntimeError):
            await self.probe({"content": [{"text": '{"phase":"idle","lastReported":{"phoneConnected":true},"runtimeError":"UNSUPPORTED"}'}]})
        with self.assertRaises((RuntimeError, KeyError)):
            await self.probe({"content": [{"text": '{"ok":true}'}]})
