"""Native maintenance tests use local Git fixtures and synthetic home directories."""
from __future__ import annotations

import contextlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import AsyncMock, Mock, patch

import hosts
import maintenance as life
import manage
import register_cli
import terminal as ui


class LifecycleTests(unittest.TestCase):
    def setUp(self):
        self.home = Path(self.enterContext(tempfile.TemporaryDirectory())).resolve() / "test home"
        self.runtime = self.home / "Library/Application Support/JarvisServer"
        self.source = self.runtime / "source"
        self.root = self.home / "remote"
        self.root.mkdir(parents=True)
        self.script = self.source / "server/jarvis/jarvis.sh"
        self.data = self.runtime.parent / "Jarvis"
        self.entry = self.home / ".local/bin/jarvis"
        self.output = self.enterContext(contextlib.redirect_stdout(io.StringIO()))
        self.enterContext(patch.dict(os.environ, {
            "HOME": str(self.home), "SHELL": "/bin/zsh", "PATH": "/usr/bin:/bin",
            "GIT_CONFIG_NOSYSTEM": "1", "GIT_ALLOW_PROTOCOL": "file", "NO_COLOR": "1",
            "GIT_AUTHOR_NAME": "Test", "GIT_COMMITTER_NAME": "Test",
            "GIT_AUTHOR_EMAIL": "test@example.invalid", "GIT_COMMITTER_EMAIL": "test@example.invalid",
        }, clear=True))
        self.enterContext(patch.multiple(life, HOME=self.home, RUNTIME=self.runtime, MANAGED_SOURCE=self.source,
                                         REPO_ROOT=self.source, DEFAULT_DATA=self.data, ENTRY=self.entry,
                                         DEFAULT_MODELS=self.home / "cache/models", SCRIPT=self.script))
        self.enterContext(patch.object(hosts, "ROOT", self.runtime))
        self.enterContext(patch.object(manage, "RUNTIME", self.runtime))
        self.git("init", "-b", "main")
        self.publish()
        self.git("clone", "--no-tags", "--depth", "1", self.root.as_uri(), str(self.source))
        origin = "https://github.com/parallelarc/Jarvis.git"
        self.git("remote", "set-url", "origin", origin, src=True)
        self.git("config", "url." + self.root.as_uri() + ".insteadOf", origin, src=True)
        self.original = self.git("rev-parse", "HEAD", src=True)
        register_cli.register(self.home, self.script)
        self.stop = Mock()
        self.enterContext(patch.object(manage, "check_tools"))

    def git(self, *args, src=False):
        return subprocess.check_output(["git", *args], cwd=self.source if src else self.root,
                                       text=True, stderr=subprocess.PIPE).strip()

    def publish(self, code=0):
        script = self.root / "server/jarvis/jarvis.sh"
        script.parent.mkdir(parents=True, exist_ok=True)
        script.write_text('#!/bin/sh\ntest "$1" = _prepare || exit 9\nexit ' + str(code) + '\n')
        script.chmod(0o755)
        (self.root / ".gitignore").write_text("secrets/\n*.local\n")
        self.git("add", ".")
        self.git("commit", "--allow-empty", "-m", "fixture")

    def put(self, path, content="test"):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)
        return path

    def test_offline_shallow_update_verifies_first_and_never_starts_a_service(self):
        self.publish()
        self.put(self.data / "master_thread.json")
        with patch.object(manage, "job", return_value="-"), patch.object(os, "execv") as execute, \
                patch.object(sys, "argv", ["jarvis", "update"]):
            self.assertEqual(manage.main(), 0)
            execute.assert_not_called()
        self.assertIn("保持离线", self.output.getvalue())
        self.assertEqual(self.git("rev-parse", "HEAD", src=True), self.git("rev-parse", "HEAD"))
        self.assertEqual((self.data / "master_thread.json").read_text(), "test")
        with patch.object(life, "_prepare") as prepare:
            life.update()
            prepare.assert_not_called()
        self.assertIn("已是最新版本", self.output.getvalue())
        self.assertTrue(life._owned_source())

    def test_online_update_reenters_new_bootstrap_once_and_can_resume_after_interruption(self):
        self.publish()
        new = self.git("rev-parse", "HEAD")
        self.assertEqual(life.revision(), self.original)

        def reenter(script, args):
            self.assertEqual(script, str(self.script))
            self.assertEqual(args, [script, "_apply_update", "123", new])
            self.assertEqual(life.revision(), new)
            with manage.exclusive():  # The old process cannot hold the lock across exec.
                pass

        with patch.object(manage, "job", return_value="123"), patch.object(os, "execv", side_effect=reenter) as execute, \
                patch.object(hosts, "start_report", return_value={"revision": self.original}) as report:
            manage.update_command()
            self.assertEqual(execute.call_count, 1)
            manage.update_command()  # Code advanced, but the running process is still stale.
            self.assertEqual(execute.call_count, 2)
            report.return_value = {"revision": new}
            manage.update_command()
            self.assertEqual(execute.call_count, 2)
            self.assertIn("无需重启", self.output.getvalue())

    def test_service_replaced_during_update_is_left_alone(self):
        self.publish()
        with patch.object(manage, "job", side_effect=["123", "456"]), patch.object(os, "execv") as execute:
            manage.update_command()
            execute.assert_not_called()
        self.assertIn("跳过自动重启", self.output.getvalue())

    def test_failed_prepare_and_local_edits_do_not_modify_installation(self):
        self.publish(2)
        with self.assertRaisesRegex(life.MaintenanceError, "新版环境"):
            life.update()
        self.assertEqual(self.git("rev-parse", "HEAD", src=True), self.original)
        self.script.write_text("my edits")
        with self.assertRaisesRegex(life.MaintenanceError, "本地改动"):
            life.update()
        self.assertEqual(self.script.read_text(), "my edits")

    def test_rollback_requires_an_unchanged_fast_forward(self):
        (self.root / "server/jarvis/requirements.txt").write_text("example==1.0")
        self.publish()
        prior = life.update()
        self.publish()
        failed = life.update()
        self.put(self.source / "keep-untracked-work")
        with self.assertRaises(life.MaintenanceError):
            life.restore_update(prior, failed)
        self.assertEqual(life.revision(), failed)
        (self.source / "keep-untracked-work").unlink()
        self.assertEqual(life.restore_update(prior, failed).name, "python")
        self.assertEqual(life.revision(), prior)

    def test_update_rejects_divergence_or_unexpected_remote(self):
        self.publish()
        self.git("commit", "--allow-empty", "-m", "unpublished", src=True)
        tip = self.git("rev-parse", "HEAD", src=True)
        with self.assertRaisesRegex(life.MaintenanceError, "快进"):
            life.update()
        self.assertEqual(self.git("rev-parse", "HEAD", src=True), tip)
        self.git("remote", "set-url", "origin", "https://example.invalid/fork", src=True)
        with self.assertRaisesRegex(life.MaintenanceError, "来源"):
            life.update()

    def test_keep_uninstalls_program_and_preserves_identity_media_and_legacy_token(self):
        hosts.enroll("main")
        identity = hosts.identity()
        binding = self.put(self.data / "master_thread.json")
        clip = self.put(self.data / "audio_cache/utt_one.wav")
        self.put(self.source / "secrets/jarvis.token")
        env = self.put(self.runtime / "venvs" / ("a" * 64) / "pyvenv.cfg")
        profile = self.home / ".zshrc"
        profile.write_text("# preserve\n" + profile.read_text() + "# custom\n")
        config = self.put(self.home / ".codex/config.toml",
                          '[mcp_servers.jarvis_glasses]\nargs = [' + json.dumps(str(self.script.with_name("mcp_glasses.py"))) +
                          ']\n[mcp_servers.jarvis_glasses.env]\nJARVIS_MCP_REV = "fixture"\n')
        life.uninstall(False, self.stop)
        self.stop.assert_called_once()
        self.assertFalse(self.entry.exists() or self.source.exists() or env.exists())
        self.assertEqual(profile.read_text(), "# preserve\n# custom\n")
        self.assertEqual(config.read_text(), "")
        self.assertEqual(hosts.identity(), identity)
        self.assertTrue(binding.is_file() and clip.is_file())
        self.assertEqual((self.runtime / "secrets/jarvis.token").read_text(), "test")

    def test_purge_removes_jarvis_files_and_preserves_unrelated_data(self):
        hosts.enroll("main")
        remove = [self.put(self.data / name) for name in
                  ("photos/img.jpg", "assets/video.mp4", "audio_cache/utt_a.wav", "master_thread.json", "voice_prefs.json")]
        remove.append(self.put(self.runtime / "secrets/jarvis.token"))
        remove.append(self.put(self.home / "Library/Logs/Jarvis/jarvisd.log"))
        keep = [self.put(self.data / "projects/info.txt"), self.put(self.data / "audio_cache/private.txt"),
                self.put(self.home / ".codex/auth.json"), self.put(self.source / "my.local"),
                self.put(self.home / ".codex/config.toml", '[mcp_servers.jarvis_glasses]\nargs=["other/mcp_glasses.py"]\n')]
        self.stop.side_effect = lambda: remove.append(self.put(self.data / "audio_cache/utt_last.wav"))
        life.uninstall(True, self.stop)
        self.assertFalse(any(p.exists() for p in remove))
        self.assertTrue(all(p.exists() for p in keep))
        self.assertFalse((self.runtime / "host.json").exists())
        self.assertFalse((self.runtime / "registry.sqlite3").exists())
        self.assertTrue(self.source.exists())

    def test_developer_checkout_and_other_installations_are_never_removed(self):
        with patch.object(life, "MANAGED_SOURCE", self.home / "elsewhere"):
            life.uninstall(True, self.stop)
        self.assertTrue(self.script.is_file())
        self.entry.write_text("another checkout")
        with self.assertRaises(register_cli.Conflict):
            life.uninstall(True, self.stop)
        self.assertEqual(self.entry.read_text(), "another checkout")
        self.stop.assert_called_once()

    def test_busy_service_or_unsafe_path_stops_before_deletion(self):
        clip = self.put(self.home / "private/utt_a.wav")
        self.data.mkdir()
        (self.data / "audio_cache").symlink_to(clip.parent)
        with self.assertRaisesRegex(life.MaintenanceError, "链接"):
            life.uninstall(True, self.stop)
        self.stop.assert_not_called()
        self.assertTrue(clip.exists())
        with patch.multiple(manage, installed=Mock(return_value=False), loaded=Mock(return_value=True),
                            ready=Mock(return_value={"phase": "idle", "awaitingVoiceAnswer": True}), stop=Mock()):
            with self.assertRaises(manage.Problem):
                life.uninstall(False, manage.stop_for_uninstall)
            manage.stop.assert_not_called()
        self.assertTrue(self.entry.exists() and self.source.exists())

    def test_registry_with_peers_is_protected_and_joiner_can_leave(self):
        hosts.enroll("main")
        peer = dict(hosts.identity(), key="a" * 64, name="laptop")
        hosts.dispatch(self.runtime, dict(peer, op="join"))
        with self.assertRaisesRegex(life.MaintenanceError, "其他 Mac"):
            life.uninstall(True, self.stop)
        self.stop.assert_not_called()
        hosts.dispatch(self.runtime, dict(peer, op="leave"))
        self.assertEqual(hosts.request("list")["hosts"], ["main"])
        with self.assertRaises(hosts.HostError):
            hosts.dispatch(self.runtime, dict(peer, op="list"))

    def test_registry_cannot_be_uninstalled_when_peer_is_online(self):
        hosts.enroll("main")
        peer = dict(hosts.identity(), key="a" * 64, name="laptop")
        state = hosts.dispatch(self.runtime, dict(peer, op="join"))
        hosts.dispatch(self.runtime, dict(peer, op="claim", session="b" * 64, generation=state["generation"]))
        for purge in (False, True):
            with self.assertRaisesRegex(life.MaintenanceError, "另一台主机"):
                life.uninstall(purge, self.stop)
        self.stop.assert_not_called()
        self.assertEqual(hosts.request("list")["owner"], "laptop")

    def test_joiner_leaves_registry_only_on_purge(self):
        remote = self.home / "registry"
        remote.mkdir()
        with patch.object(hosts, "ROOT", remote):
            hosts.enroll("main")
        with patch.object(hosts, "_send", side_effect=lambda via, msg: hosts.dispatch(remote, msg)):
            hosts.enroll("laptop", "mini")
            self.put(self.source / "notes.local")
            life.uninstall(False, self.stop)
            self.assertIn("laptop", hosts.request("list")["hosts"])
            register_cli.register(self.home, self.script)
            life.uninstall(True, self.stop)
            with patch.object(hosts, "ROOT", remote):
                self.assertEqual(hosts.request("list")["hosts"], ["main"])


class OnlineUpdateTests(unittest.TestCase):
    """Exercise real single-use sessions and the CLI without touching launchd or Codex."""
    def setUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.object(hosts, "ROOT", root))
        self.output = self.enterContext(contextlib.redirect_stdout(io.StringIO()))
        self.idle = dict(phase="idle", pendingWork=False, awaitingVoiceAnswer=False)
        self.enterContext(patch.multiple(
            manage, RUNTIME=root, AGENT=root / "login.plist", LOGS=root / "logs", job=Mock(return_value="123"),
            check_environment=Mock(), binding=Mock(return_value="test"), inspect_codex=AsyncMock(), check_tools=Mock(),
            ready=Mock(return_value=self.idle), health=Mock(return_value=self.idle),
            launchctl=Mock(side_effect=self.control), usb_reverse=Mock(), wait_ready=Mock(return_value={})))
        self.sleep = self.enterContext(patch("manage.time.sleep"))
        self.network = self.enterContext(patch("handoff.network", return_value=Mock()))
        self.revision = self.enterContext(patch.object(life, "revision", return_value="new"))
        hosts.enroll("main")
        hosts.prepare_start()
        self.old = hosts.consume_start()
        hosts.report_start(self.old, coordinated=True, revision="old")

    def control(self, action, *args):
        if action == "bootout":
            manage.job.return_value = None
        if action == "kickstart":
            self.replacement = hosts.consume_start()
            hosts.report_start(self.replacement, coordinated=True, revision="new")
            manage.job.return_value = "456"

    @patch.dict("os.environ", {"JARVIS_LANG": "zh"})
    def test_waits_for_bridge_upload_confirmation_codex_and_last_moment_work(self):
        def sleep(seconds):
            with manage.exclusive():  # Manual stop is still available while waiting.
                pass

        self.sleep.side_effect = sleep
        manage.ready.side_effect = [dict(self.idle, phase="recording"), dict(self.idle, pendingWork=True),
                                    dict(self.idle, awaitingVoiceAnswer=True), self.idle, self.idle, self.idle]
        manage.inspect_codex.side_effect = [manage.Busy(), None, None]
        manage.health.side_effect = [dict(self.idle, phase="speaking"), self.idle]
        with patch.object(sys, "argv", ["jarvis", "_apply_update", "123", "new"]):
            self.assertEqual(manage.main(), 0)
        self.assertEqual(self.sleep.call_count, 5)
        self.assertEqual(self.output.getvalue().count("等待桥接和 Codex 空闲"), 1)
        self.assertEqual([call.args[0] for call in manage.launchctl.call_args_list],
                         ["bootout", "bootstrap", "kickstart"])
        self.assertEqual(self.replacement.resume, "tailnet")
        self.assertIn("更新完成", self.output.getvalue())
        self.assertNotIn(self.old.session, self.output.getvalue())
        self.assertNotIn(self.replacement.session, self.output.getvalue())

    def test_stop_or_handoff_while_waiting_cannot_restart_the_old_host(self):
        manage.ready.return_value = dict(self.idle, phase="thinking")
        self.sleep.side_effect = lambda _: setattr(manage.job, "return_value", "-")
        manage.apply_update("123", "new")
        manage.launchctl.assert_not_called()

    def test_cancel_and_incomplete_status_do_not_stop_the_service(self):
        manage.ready.return_value = dict(self.idle, phase="thinking")
        self.sleep.side_effect = KeyboardInterrupt
        with self.assertRaises(KeyboardInterrupt):
            manage.apply_update("123", "new")
        manage.ready.return_value = {"phase": "idle"}
        with self.assertRaises(manage.Problem):
            manage.apply_update("123", "new")
        manage.launchctl.assert_not_called()

    def test_unconfirmed_network_codex_or_revision_cannot_trigger_restart(self):
        self.network.return_value = None
        with self.assertRaisesRegex(manage.Problem, "Tailscale"):
            manage.apply_update("123", "new")
        self.network.return_value = Mock()
        manage.inspect_codex.side_effect = manage.Problem("unknown")
        with self.assertRaisesRegex(manage.Problem, "unknown"):
            manage.apply_update("123", "new")
        self.revision.return_value = "later"
        with self.assertRaisesRegex(manage.Problem, "代码已变化"):
            manage.apply_update("123", "new")
        manage.launchctl.assert_not_called()

    def test_pending_registry_handoff_or_changed_pid_prevents_restart(self):
        with patch.object(hosts.Session, "call", return_value={"pending": "requested"}):
            manage.apply_update("123", "new")
        manage.job.side_effect = ["123", "456"]
        with self.assertRaisesRegex(manage.Problem, "服务已变化"):
            manage.apply_update("123", "new")
        manage.launchctl.assert_not_called()

    def test_failed_start_does_not_report_completion(self):
        manage.wait_ready.side_effect = manage.Problem("failed")
        with self.assertRaisesRegex(manage.Problem, "failed"):
            manage.apply_update("123", "new")
        self.assertNotIn("更新完成", self.output.getvalue())

    def test_legacy_service_without_a_revision_reloads_once(self):
        hosts.report_start(self.old, coordinated=False)
        manage.apply_update("123", "new")
        self.assertEqual(self.replacement.resume, "local")
        self.network.assert_not_called()
        manage.launchctl.reset_mock()
        manage.apply_update("456", "new")
        manage.launchctl.assert_not_called()

    def test_wrong_loaded_commit_is_not_success(self):
        def unexpected_start():
            hosts.report_start(self.replacement, revision="stale")
            return {}

        manage.wait_ready.side_effect = unexpected_start
        with self.assertRaisesRegex(manage.Problem, "无法确认桥接已加载新版"):
            manage.apply_update("123", "new")
        self.assertNotIn("更新完成", self.output.getvalue())


class TerminalTests(unittest.TestCase):
    def test_menu_arrows_confirm_and_restore_terminal_even_on_interrupt(self):
        output = io.StringIO()
        master, fd = os.openpty()
        self.addCleanup(os.close, master)
        stdin = self.enterContext(os.fdopen(fd))

        def terminal_settings():
            attrs = ui.termios.tcgetattr(fd)
            # macOS may set PENDIN when switching back to canonical input.
            attrs[3] &= ~getattr(ui.termios, "PENDIN", 0)
            return attrs

        saved = terminal_settings()
        with contextlib.redirect_stdout(output), patch.dict(os.environ, {"TERM": "xterm", "COLUMNS": "80"}, clear=True), \
                patch.object(output, "isatty", return_value=True), patch.object(sys, "stdin", stdin), \
                patch.object(ui.select, "select", return_value=([fd], [], [])):
            with patch.object(ui.os, "read", side_effect=[b"\x1b", b"[B", b"\r"]):
                self.assertEqual(ui.menu("保留", "清理", default="1"), "2")
            self.assertEqual(terminal_settings(), saved)
            with patch.object(ui.os, "read", side_effect=KeyboardInterrupt), self.assertRaises(KeyboardInterrupt):
                ui.menu("保留", "清理", default="1")
            self.assertEqual(terminal_settings(), saved)

    def test_narrow_window_uses_plain_progress_and_line_input(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output), patch.dict(os.environ, {"TERM": "xterm", "COLUMNS": "24"}, clear=True), \
                patch.object(output, "isatty", return_value=True), patch("builtins.input", return_value="2"):
            with ui.progress("准备 Python 3.12 和运行依赖"):
                pass
            self.assertEqual(ui.menu("保留", "清理", default="1"), "2")
            self.assertIn("Python", output.getvalue())
            self.assertNotIn("\r", output.getvalue())

    def test_uninstall_default_cancel_and_explicit_confirmation(self):
        with patch.object(ui, "interactive", return_value=True), patch.dict(os.environ, {"NO_COLOR": "1"}), \
                contextlib.redirect_stdout(io.StringIO()):
            for answers, result in (([""], False), (["1"], False), (["2", "DELETE"], True)):
                with patch("builtins.input", side_effect=answers):
                    self.assertEqual(life.choose_uninstall(keep=False, purge=False, yes=False), result)
            for answers in (["q"], ["2", ""], ["2", "wrong"], [KeyboardInterrupt], [EOFError]):
                with patch("builtins.input", side_effect=answers), self.assertRaises(life.MaintenanceError):
                    life.choose_uninstall(keep=False, purge=False, yes=False)

    def test_noninteractive_uninstall_requires_explicit_mode(self):
        with patch.object(ui, "interactive", return_value=False), contextlib.redirect_stdout(io.StringIO()):
            for args in ([], ["--purge"]):
                with patch.object(sys, "argv", ["jarvis", "uninstall", *args]), self.assertRaises(life.MaintenanceError):
                    manage.main()
            self.assertFalse(life.choose_uninstall(keep=True, purge=False, yes=False))
            self.assertTrue(life.choose_uninstall(keep=False, purge=True, yes=True))

    def test_redirects_and_no_color_never_emit_escape_sequences(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out), patch.dict(os.environ, {"TERM": "xterm", "COLUMNS": "33"}):
            ui.title("安装")
            ui.done("运行环境已就绪")
            with patch.object(out, "isatty", return_value=True), patch.dict(os.environ, {"NO_COLOR": "1"}):
                ui.step("启动")
        self.assertNotIn("\x1b", out.getvalue())
        self.assertIn("JARVIS", out.getvalue())
