"""Deployment tests use synthetic files and local fakes, never a real agent, account or device."""
from __future__ import annotations

import asyncio
import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import plistlib
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import AsyncMock, Mock, patch

from codex_hub import CodexHub
import manage
import register_cli
from migration import MigrationError, backup, restore, verify
import register_mcp


class CliInstallTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name) / "test home"
        self.home.mkdir()
        self.script = self.home / "Jarvis 'checkout' $tmp" / "jarvis.sh"
        self.script.parent.mkdir()
        self.script.write_text('#!/bin/sh\nprintf "%s\\n" "$PWD" "$@"\n')
        self.script.chmod(0o755)
        self.entry = self.home / ".local/bin/jarvis"
        self.env = {"HOME": str(self.home), "PATH": "/usr/bin:/bin", "SHELL": "/bin/zsh"}
        self.stack = contextlib.ExitStack()
        self.addCleanup(self.stack.close)
        self.stack.enter_context(patch.dict(os.environ, self.env, clear=True))
        self.stack.enter_context(contextlib.redirect_stdout(io.StringIO()))

    def test_register_handles_quoted_paths_preserves_cwd_and_forwards_arguments(self):
        register_cli.register(self.home, self.script)
        args = ["backup", "a b", "$TERM", "--prepare", ""]
        output = subprocess.check_output([self.entry, *args], cwd=self.home, text=True)
        self.assertEqual(output.splitlines(), [str(self.home.resolve()), *args])

    def test_registration_is_idempotent_and_new_zsh_finds_command(self):
        profile = self.home / ".zshrc"
        profile.write_text("# keep existing settings")
        register_cli.register(self.home, self.script)
        register_cli.register(self.home, self.script)
        self.assertTrue(profile.read_text().startswith("# keep existing settings\n"))
        self.assertEqual(profile.read_text().count(register_cli.PATH_LINE), 1)
        if Path("/bin/zsh").exists():
            child = dict(self.env, ZDOTDIR=str(self.home))
            ready = subprocess.check_output(["/bin/zsh", "-ic", "command -v jarvis"], env=child, text=True)
            self.assertEqual(ready.strip(), str(self.entry))

    def test_existing_path_needs_no_profile_change(self):
        os.environ["PATH"] = str(self.entry.parent) + ":/usr/bin:/bin"
        register_cli.register(self.home, self.script)
        register_cli.register(self.home, self.script)
        self.assertFalse((self.home / ".zshrc").exists())

    def test_foreign_entry_and_dangling_link_are_not_overwritten(self):
        self.entry.parent.mkdir(parents=True)
        self.entry.write_bytes(b"other")
        with self.assertRaises(register_cli.Conflict):
            register_cli.register(self.home, self.script)
        self.assertEqual(self.entry.read_bytes(), b"other")
        self.entry.unlink()
        self.entry.symlink_to("missing")
        with self.assertRaises(register_cli.Conflict):
            register_cli.register(self.home, self.script)
        self.assertEqual(os.readlink(self.entry), "missing")
        self.assertFalse((self.home / ".zshrc").exists())

    def test_command_elsewhere_on_path_and_another_checkout_are_protected(self):
        other = self.home / "jarvis"
        other.write_text("#!/bin/sh\n")
        other.chmod(0o755)
        with patch.dict(os.environ, {"PATH": str(self.home)}), self.assertRaises(register_cli.Conflict):
            register_cli.register(self.home, self.script)
        self.assertFalse(self.entry.exists())
        register_cli.register(self.home, self.script)
        before = self.entry.read_bytes()
        with self.assertRaises(register_cli.Conflict):
            register_cli.register(self.home, other)
        self.assertEqual(self.entry.read_bytes(), before)

    def test_linked_profile_is_left_alone(self):
        profile = self.home / ".zshrc"
        profile.symlink_to(self.script)
        before = self.script.read_bytes()
        register_cli.register(self.home, self.script)
        self.assertEqual(self.script.read_bytes(), before)
        self.assertTrue(self.entry.is_file())

    @unittest.skipIf(sys.platform == "linux" and Path("/run/systemd/system").exists(), "Mac user installer")
    def test_cli_only_registers_without_preparing_env_or_running_launchctl(self):
        repo = Path(__file__).resolve().parents[2]
        subprocess.run([repo / "install.sh", "--cli-only"], cwd=self.home, env=self.env,
                       capture_output=True, check=True)
        self.assertTrue(os.access(self.entry, os.X_OK))
        self.assertFalse((self.home / "Library").exists())

    def test_invalid_option_does_not_install_anything(self):
        repo = Path(__file__).resolve().parents[2]
        result = subprocess.run([repo / "install.sh", "--start", "--unknown"], cwd=self.home,
                                env=self.env, capture_output=True)
        self.assertEqual(result.returncode, 2)
        self.assertFalse(self.entry.exists())


class MigrationTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.base = Path(tmp.name)
        self.src = self.base / "source"
        self.folder = self.base / "transfer"
        self.dest = self.base / "target"
        self.prefs = self.base / "old-prefs.json"
        self.prefs.write_text(json.dumps({"ttsMode": "auto"}))
        self.src.mkdir()
        self.master = self.src / "master_thread.json"
        self.master.write_text(json.dumps({"thread_id": "original", "cwd": "/sample"}))
        for name in ("audio_cache/utt_id_1234.wav", "audio_cache/utt_id_1234.context.txt",
                     "audio_cache/utt_id_1234.answer.txt", "audio_cache/utt_id_1234.transcript.txt",
                     "assets/sample.mp4", "assets/sample.heic", "photos/sample.jpg"):
            path = self.src / name
            path.parent.mkdir(exist_ok=True)
            path.write_bytes(name.encode())

    def snapshot(self):
        return backup(self.src, self.folder, self.prefs)

    def test_private_round_trip_keeps_media_and_prefs_without_binding_or_credentials(self):
        for name in ("jarvis.token", "xiaoai/server.json", ".codex/auth.json"):
            path = self.src / name
            path.parent.mkdir(exist_ok=True)
            path.write_bytes(b"excluded")
        original = self.master.read_bytes()
        self.assertEqual(self.snapshot(), 8)
        self.assertNotIn(self.master.name, verify(self.folder)["files"])
        self.assertFalse((self.folder / "data" / self.master.name).exists())
        self.assertEqual(restore(self.folder, self.dest), 8)
        self.assertEqual(self.master.read_bytes(), original)
        self.assertFalse((self.dest / self.master.name).exists())
        self.assertEqual((self.dest / "voice_prefs.json").read_bytes(), self.prefs.read_bytes())
        for folder in (self.folder, self.dest):
            for path in [folder, *folder.rglob("*")]:
                self.assertEqual(path.stat().st_mode & 0o077, 0)
                if path.is_file():
                    self.assertNotIn(b"excluded", path.read_bytes())
        for path in self.dest.glob("*/*"):
            self.assertEqual(path.read_bytes(), (self.src / path.relative_to(self.dest)).read_bytes())

    def test_newer_voice_preferences_take_priority(self):
        (self.src / "voice_prefs.json").write_text('{"ttsMode":"local"}')
        self.snapshot()
        self.assertEqual(json.loads((self.folder / "data/voice_prefs.json").read_text())["ttsMode"], "local")

    def test_changed_missing_and_unlisted_files_rejected_before_restore(self):
        self.snapshot()
        file = self.folder / "data/assets/sample.mp4"
        original = file.read_bytes()
        file.write_bytes(b"x" * len(original))
        with self.assertRaises(MigrationError):
            restore(self.folder, self.dest)
        file.unlink()
        with self.assertRaises(MigrationError):
            restore(self.folder, self.dest)
        file.write_bytes(original)
        (self.folder / "data/assets/extra.mp4").write_bytes(original)
        with self.assertRaises(MigrationError):
            restore(self.folder, self.dest)
        self.assertFalse(self.dest.exists())

    def test_legacy_snapshot_checks_integrity_but_skips_binding(self):
        self.snapshot()
        legacy = self.folder / "data" / self.master.name
        content = self.master.read_bytes()
        legacy.write_bytes(content)
        manifest = self.folder / "manifest.json"
        data = json.loads(manifest.read_text())
        data["files"][legacy.name] = {"size": len(content), "sha256": hashlib.sha256(content).hexdigest()}
        manifest.write_text(json.dumps(data))
        legacy.write_bytes(b"changed")
        with self.assertRaises(MigrationError):
            restore(self.folder, self.dest)
        self.assertFalse(self.dest.exists())
        legacy.write_bytes(content)
        self.assertEqual(restore(self.folder, self.dest), 8)
        self.assertFalse((self.dest / self.master.name).exists())
        self.assertEqual((self.dest / "voice_prefs.json").read_bytes(), self.prefs.read_bytes())
        self.assertEqual(legacy.read_bytes(), content)

    def test_does_not_overwrite_or_merge(self):
        self.snapshot()
        self.dest.mkdir()
        prior = self.dest / "master_thread.json"
        prior.write_bytes(b"existing")
        with self.assertRaises(MigrationError):
            restore(self.folder, self.dest)
        with self.assertRaises(MigrationError):
            self.snapshot()
        self.assertEqual(prior.read_bytes(), b"existing")

    def test_symlinks_and_overlap_are_rejected(self):
        with self.assertRaises(MigrationError):
            backup(self.src, self.src / "nested", self.prefs)
        (self.src / "audio_cache/utt_link.wav").symlink_to(self.prefs)
        with self.assertRaises(MigrationError):
            self.snapshot()
        (self.src / "audio_cache/utt_link.wav").unlink()
        self.snapshot()
        dest_link = self.base / "link"
        dest_link.symlink_to(self.dest)
        with self.assertRaises(MigrationError):
            restore(self.folder, dest_link)
        (self.folder / "data/photos/sneaky.jpg").symlink_to(self.prefs)
        with self.assertRaises(MigrationError):
            restore(self.folder, self.dest)
        self.assertFalse(self.dest.exists())

    def test_failed_copy_leaves_no_partial_backup(self):
        with patch("migration.shutil.copyfileobj", side_effect=OSError("storage")):
            with self.assertRaises(OSError):
                self.snapshot()
        self.assertEqual(set(self.base.iterdir()), {self.src, self.prefs})

    def test_invalid_binding_cannot_be_treated_as_first_install(self):
        for bad in ("", "null", "{}", '{"thread_id":" "}', '{"thread_id":123}'):
            self.master.write_text(bad)
            with self.assertRaises(ValueError):
                CodexHub(state_file=self.master)
            with patch.object(manage, "MASTER_STATE_FILE", self.master), self.assertRaises(manage.Problem):
                manage.binding()
        self.assertEqual(self.snapshot(), 8)

    def test_media_only_restore_creates_local_conversation_once_and_reuses_it(self):
        self.master.unlink()
        self.snapshot()
        restore(self.folder, self.dest)
        local = self.dest / self.master.name
        with patch.object(manage, "MASTER_STATE_FILE", local), patch.object(manage, "APP_SUPPORT", self.dest):
            self.assertIsNone(manage.binding())
            hub = CodexHub(state_file=local)
            hub.conn = AsyncMock()
            hub.conn.call.side_effect = [{"thread": {"id": "mini"}}, {}]
            asyncio.run(hub.ensure_master_thread())
            self.assertEqual([c.args[0] for c in hub.conn.call.await_args_list], ["thread/start", "thread/name/set"])
            self.assertEqual(
                hub.conn.call.await_args_list[0].args[1]["config"],
                {"model_reasoning_effort": "medium"},
            )
            self.assertEqual(manage.binding(), "mini")
            restarted = CodexHub(state_file=local)
            restarted.conn = AsyncMock()
            restarted.conn.call.return_value = {"thread": {"id": "mini"}}
            asyncio.run(restarted.ensure_master_thread())
            restarted.conn.call.assert_awaited_once_with("thread/read", {"threadId": "mini", "includeTurns": False})

    def test_environment_check_does_not_rotate_a_damaged_token(self):
        token = self.base / "broken"
        token.write_bytes(b"incomplete")
        with patch.dict(os.environ, {"JARVIS_TOKEN": ""}), patch.object(manage, "TOKEN_FILE", token), \
                patch.object(manage, "APP_SUPPORT", self.src):
            with self.assertRaisesRegex(manage.Problem, "令牌文件异常"):
                manage.check_environment()
        self.assertEqual(token.read_bytes(), b"incomplete")

    def test_running_service_blocks_backup_and_restore(self):
        with patch.object(manage, "loaded", return_value=True):
            for op in ("backup", "restore"):
                with self.assertRaises(manage.Problem):
                    manage.transfer(op, self.folder)
        self.assertFalse(self.folder.exists())

    def test_restore_does_not_require_codex(self):
        self.snapshot()
        with patch.multiple(manage, APP_SUPPORT=self.dest, loaded=Mock(return_value=False),
                            check_environment=Mock(), inspect_codex=AsyncMock()), contextlib.redirect_stdout(io.StringIO()):
            manage.transfer("restore", self.folder)
            manage.inspect_codex.assert_not_called()
        self.assertFalse((self.dest / self.master.name).exists())
        self.assertTrue((self.dest / "photos/sample.jpg").is_file())

    def test_removed_preflight_is_not_a_cli_action(self):
        with patch.object(sys, "argv", ["jarvis", "preflight", str(self.master)]), contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit) as exc:
                manage.main()
            self.assertEqual(exc.exception.code, 2)


class DeploymentTests(unittest.TestCase):
    def test_doctor_reports_the_same_network_failure_as_startup(self):
        import hosts
        output = io.StringIO()
        with patch.object(manage, "check_environment"), patch.object(manage, "binding", return_value="test"), \
                patch.object(manage, "inspect_codex", AsyncMock()), patch.object(manage, "status"), \
                patch("handoff.network", side_effect=hosts.HostError("状态格式异常")) as network, \
                contextlib.redirect_stdout(output):
            self.assertFalse(manage.doctor())
        network.assert_called_once_with()
        self.assertIn("状态格式异常", output.getvalue())

    def test_help_shows_lifecycle_commands_but_keeps_advanced_options_separate(self):
        for args in (["help"], ["--help"], ["help", "--all"]):
            output = io.StringIO()
            with patch.object(sys, "argv", ["jarvis", *args]), contextlib.redirect_stdout(output):
                self.assertEqual(manage.main(), 0)
            for action in ("start", "stop", "status", "update", "uninstall"):
                self.assertIn(f"jarvis {action}", output.getvalue())
            self.assertEqual("backup" in output.getvalue(), "--all" in args)

    def test_matching_registration_tolerates_implicit_enabled_but_not_changed_permissions(self):
        service, script = next(iter(register_mcp.SERVICES.items()))
        expected = register_mcp._server_cfg(sys.executable, script, service)
        actual = json.loads(json.dumps(expected))
        for cfg in actual["tools"].values():
            del cfg["enabled"]
        self.assertTrue(register_mcp.registration_matches(actual, expected))
        actual["tools"]["glasses_status"]["approval_mode"] = "prompt"
        self.assertFalse(register_mcp.registration_matches(actual, expected))

    def test_session_job_is_manual_and_does_not_capture_credentials(self):
        with patch.dict(os.environ, {"JARVIS_TOKEN": "not-for-the-plist", "JARVIS_SECRETS_DIR": "/sample"}):
            plist = plistlib.dumps(manage.agent_config())
        cfg = plistlib.loads(plist)
        self.assertEqual(cfg["ProgramArguments"], [sys.executable, "-u", str(manage.HERE / "manage.py"), "_serve"])
        self.assertFalse(cfg["RunAtLoad"])
        self.assertFalse(cfg["KeepAlive"])
        self.assertNotIn("JARVIS_AGENT", cfg["EnvironmentVariables"])
        self.assertEqual(cfg["EnvironmentVariables"]["JARVIS_MANUAL_START"], "1")
        self.assertNotIn(b"not-for-the-plist", plist)
        self.assertEqual(cfg["EnvironmentVariables"]["JARVIS_SECRETS_DIR"], "/sample")
        self.assertEqual(cfg["Umask"], 0o077)

    def test_another_agents_plist_is_never_replaced(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(manage, "AGENT", Path(tmp) / "same.plist"):
            manage.write_agent(manage.AGENT, plistlib.dumps({"Label": manage.LABEL}))
            with self.assertRaises(manage.Problem):
                manage.installed()
            self.assertEqual(plistlib.loads(manage.AGENT.read_bytes()), {"Label": manage.LABEL})

    def test_custom_mcp_uses_the_active_venv_and_no_token_value(self):
        service, script = next(iter(register_mcp.SERVICES.items()))
        with patch.dict(os.environ, {"JARVIS_TOKEN": "not-for-registration", "JARVIS_PORT": "21000",
                                     "JARVIS_SECRETS_DIR": "/isolated"}), \
                patch.object(register_mcp, "TOKEN_FILE", Path("/isolated/jarvis.token")):
            cfg = register_mcp._server_cfg(sys.executable, script, service)
        self.assertEqual(cfg["command"], sys.executable)
        self.assertEqual(cfg["env"]["JARVIS_PORT"], "21000")
        self.assertEqual(cfg["env"]["JARVIS_TOKEN_FILE"], "/isolated/jarvis.token")
        self.assertNotIn("not-for-registration", json.dumps(cfg))

    def test_bound_thread_mismatch_and_archival_do_not_create_a_new_conversation(self):
        for thread in ({"id": "wrong"}, {"id": "original", "archived": True}, {}):
            conn = AsyncMock()
            conn.call.side_effect = [{"account": {"type": "test"}}, {"thread": thread}]
            with patch("codex_hub.CodexDaemonConnection", return_value=conn):
                with self.assertRaises(manage.Problem):
                    asyncio.run(manage.inspect_codex("original"))
            self.assertEqual([c.args[0] for c in conn.call.await_args_list], ["account/read", "thread/read"])
            self.assertFalse(conn.call.await_args_list[1].args[1]["includeTurns"])
            conn.close.assert_awaited_once()

    def test_failed_local_codex_check_preserves_existing_service(self):
        with patch.object(manage, "check_environment"), patch.object(manage, "binding", return_value="bound"), \
                patch.object(manage, "installed", return_value=True), patch.object(manage, "loaded", return_value=True), \
                patch("codex_hub.CodexDaemonConnection") as constructor, patch.object(manage, "stop") as stop:
            constructor.return_value = AsyncMock()
            constructor.return_value.call.return_value = {"account": None, "requiresOpenaiAuth": True}
            with self.assertRaisesRegex(manage.Problem, "登录"):
                manage.start("restart")
            stop.assert_not_called()

    def test_only_confirmed_active_codex_work_is_retryable(self):
        for kind in ("active", "idle", "notLoaded", "systemError", None):
            conn = AsyncMock()
            conn.call.side_effect = [{"account": {"type": "test"}},
                                     {"thread": {"id": "bound", "status": {"type": kind}}}]
            with self.subTest(kind=kind), patch("codex_hub.CodexDaemonConnection", return_value=conn):
                if kind in ("idle", "notLoaded"):
                    asyncio.run(manage.inspect_codex("bound", require_idle=True))
                else:
                    with self.assertRaises(manage.Problem) as caught:
                        asyncio.run(manage.inspect_codex("bound", require_idle=True))
                    self.assertEqual(isinstance(caught.exception, manage.Busy), kind == "active")
                conn.close.assert_awaited_once()

    def test_healthy_http_alone_is_not_sufficient(self):
        with patch.object(manage, "binding", return_value="bound"), \
                patch.object(manage, "api", side_effect=[{"ok": True, "service": "jarvisd"},
                                                        {"ok": True, "masterThread": {"threadId": "other"}}]):
            with self.assertRaises(manage.Problem):
                manage.ready()

    def test_active_turn_and_pending_confirmation_protect_against_shutdown(self):
        with patch.object(manage, "loaded", return_value=True), patch.object(manage, "launchctl") as ctl:
            for phase, pending in (("speaking", False), ("idle", True)):
                with patch.object(manage, "health", return_value={"phase": phase, "awaitingVoiceAnswer": pending}):
                    with self.assertRaises(manage.Problem):
                        manage.stop()
            ctl.assert_not_called()

    def test_unknown_health_does_not_allow_restart(self):
        with patch.object(manage, "loaded", return_value=True), patch.object(manage, "launchctl") as ctl, \
                patch.object(manage, "health", side_effect=manage.Problem("unreachable")):
            with self.assertRaises(manage.Problem):
                manage.stop(restarting=True)
            ctl.assert_not_called()

    @patch.dict("os.environ", {"JARVIS_LANG": "zh"})
    def test_status_does_not_display_private_fields(self):
        output = io.StringIO()
        state = {"phase": "idle", "device": {"phoneConnected": True, "glassesConnected": False},
                 "turnId": "private", "transcript": "private", "masterThread": {"threadId": "private"}}
        with patch.object(manage, "ready", return_value=state), patch.object(manage, "loaded", return_value=True), \
                patch.object(manage, "installed", return_value=True), patch("hosts.show"), \
                patch("handoff.network", return_value=None), contextlib.redirect_stdout(output):
            manage.status()
        self.assertNotIn("private", output.getvalue())
        self.assertIn("手机 已连接", output.getvalue())
        self.assertIn("眼镜 未连接", output.getvalue())


if __name__ == "__main__":
    unittest.main()
