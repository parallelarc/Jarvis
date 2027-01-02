from contextlib import redirect_stderr, redirect_stdout
import io
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import call, patch

import linux_cli as cli


class OperatorCommandTests(unittest.TestCase):
    def test_code_mode_host_must_start_as_the_service_user(self):
        with patch.object(cli.subprocess, "run") as run:
            run.return_value.returncode = 0
            self.assertTrue(cli.code_mode_available())
            self.assertEqual(run.call_args.args[0], ["/opt/jarvis/bin/codex-code-mode-host", "--help"])
            run.return_value.returncode = 1
            self.assertFalse(cli.code_mode_available())
            for error in (FileNotFoundError(), PermissionError(), subprocess.TimeoutExpired("host", 5)):
                run.side_effect = error
                self.assertFalse(cli.code_mode_available())

    @patch.dict("os.environ", {"JARVIS_LANG": "zh"})
    def test_doctor_reports_missing_host_even_when_login_and_binding_work(self):
        state = {"ok": True, "device": {}, "phase": "idle", "masterThread": {"threadId": "bound"},
                 "endpoints": {"ipv6Url": "https://[::1]"}}
        health = {"ok": True, "version": "test"}
        with patch.object(cli, "active", return_value=True), patch.object(cli.pwd, "getpwnam") as account, \
                patch.object(cli, "read_local", side_effect=[health, state]), \
                patch.object(cli.subprocess, "check_output", return_value=""), \
                patch.object(cli.subprocess, "run") as login, patch.object(cli, "code_mode_available", return_value=False), \
                redirect_stdout(io.StringIO()) as out:
            account.return_value.pw_uid = cli.os.geteuid()
            login.return_value.returncode = 0
            self.assertEqual(cli.status("doctor"), 1)
            self.assertIn("codex-code-mode-host    请检查", out.getvalue())

    def test_shows_actual_route_without_disclosing_network_addresses(self):
        state = {"device": {"phoneConnected": True}}
        direct = "0 0 [2001:db8::1]:18770 [2001:db8::3]:48211"
        tail = "0 0 100.64.1.2:18768 100.64.1.5:49182"
        local = "0 0 127.0.0.1:18768 127.0.0.1:40532"
        self.assertEqual("IPv6 加密直连", cli.route_label(state, local + "\n" + direct))
        self.assertEqual("Tailscale", cli.route_label(state, tail))
        self.assertIn("核对", cli.route_label(state, tail + "\n" + direct))
        self.assertEqual("离线", cli.route_label({"device": {}}, direct))
        stale = direct + " lastrcv:34091 retrans:1/5"
        self.assertIn("未收到响应", cli.route_label(state, stale))
        self.assertEqual("Tailscale", cli.route_label(state, stale + "\n" + tail + " lastrcv:904"))

    def test_no_argument_reads_status_without_changing_service(self):
        with patch.object(cli.sys, "argv", ["jarvis"]), patch.object(cli, "status", return_value=0) as status:
            self.assertEqual(0, cli.main())
            status.assert_called_once_with("status")

    def test_busy_or_unverified_service_is_not_interrupted(self):
        with patch.object(cli, "active", return_value=True), patch.object(cli, "run_as_service", return_value=1), \
                patch.object(cli.subprocess, "run") as run, redirect_stderr(io.StringIO()):
            self.assertEqual(1, cli.manage("stop"))
            self.assertEqual(1, cli.manage("restart"))
            run.assert_not_called()

    def test_stop_only_targets_the_bridge(self):
        with patch.object(cli, "active", return_value=True), patch.object(cli, "run_as_service", return_value=0), \
                patch.object(cli.subprocess, "run") as run, redirect_stdout(io.StringIO()):
            self.assertEqual(0, cli.manage("stop"))
            self.assertEqual(run.call_args.args[0][-3:], ["disable", "--now", cli.BRIDGE])


class UpdateTests(unittest.TestCase):
    def setUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory())).resolve()
        self.releases = root / "releases"
        self.old = self.releases / "old"
        self.old.mkdir(parents=True)
        self.current = root / "current"
        self.current.symlink_to(self.old)
        self.env = root / "jarvis.env"
        self.before = b"HOME=/unchanged\nJARVIS_VERSION_NAME=old\nPATH=/bin\n"
        self.env.write_bytes(self.before)
        self.env.chmod(0o640)
        self.enterContext(patch.multiple(cli, CURRENT=self.current, RELEASES=self.releases, ENV=self.env))
        self.out = self.enterContext(redirect_stdout(io.StringIO()))
        self.enterContext(redirect_stderr(io.StringIO()))
        self.sha = "a" * 40
        self.version = "main-" + self.sha[:12]
        self.fetch = self.enterContext(patch.object(cli, "fetch_main", return_value=self.sha))
        self.prepare = self.enterContext(patch.object(cli, "prepare_release", return_value=cli.VENV))
        self.runtime = self.enterContext(patch.object(cli, "prepare_runtime", return_value=cli.VENV))
        self.probe = self.enterContext(patch.object(cli, "verify_live"))
        self.service = self.enterContext(patch.object(cli, "service_id", return_value="instance"))
        self.state = dict(ok=True, phase="idle", pendingWork=False, masterThread=dict(threadId="same"))
        self.read = self.enterContext(patch.object(cli, "read_local", return_value=self.state))
        self.restart = self.enterContext(patch.object(cli, "restart_verified"))
        self.sleep = self.enterContext(patch.object(cli.time, "sleep"))

    def test_operator_uses_installed_command_with_no_caller_supplied_arguments(self):
        with patch.object(cli.sys, "argv", ["jarvis", "update"]), patch.object(cli.os, "geteuid", return_value=1000), \
                patch.object(cli.sys.stdin, "isatty", return_value=False), patch.object(cli.subprocess, "run") as run:
            run.return_value.returncode = 1
            self.assertEqual(cli.main(), 1)
            run.assert_called_once_with(["/usr/bin/sudo", "-n", "--", cli.COMMAND, "update"], cwd="/")

    def test_first_install_initializes_release_without_starting(self):
        self.current.unlink()
        self.env.write_bytes(self.before.replace(b"=old", b"=initial"))
        self.service.return_value = ""
        cli.first_release()
        self.assertEqual(self.current.resolve(), self.prepare.call_args.args[0])
        self.assertEqual(self.env.read_bytes(), self.before.replace(b"=old", b"=" + self.version.encode()))
        self.restart.assert_not_called()
        self.probe.assert_not_called()

    def test_first_pair_writes_filter_for_selected_phone(self):
        import json
        from unittest.mock import mock_open
        status = dict(BackendState="Running", Self=dict(UserID=1), Peer={
            "other": dict(ID="no", OS="android", UserID=2, TailscaleIPs=["100.64.0.3"]),
            "mine": dict(ID="yes", OS="android", UserID=1, TailscaleIPs=["100.64.0.4"]),
        })
        with patch.object(cli.subprocess, "run") as run, patch("builtins.open", mock_open(read_data="1\n")), \
                patch.object(cli.os, "chown"):
            run.return_value.stdout = json.dumps(status)
            cli.pair_phone()
            run.reset_mock()
            cli.pair_phone()
            run.assert_not_called()
        config = self.env.parent
        self.assertEqual(json.loads((config / "phone.json").read_text()), {"id": "yes", "ip": "100.64.0.4"})
        lines = (config / "jarvis.nft").read_text().splitlines()
        self.assertIn('  iifname "tailscale0" ip saddr 100.64.0.4 tcp dport 18768 accept', lines)
        self.assertIn('  iifname != "lo" tcp dport 18768 drop', lines)

    def test_update_waits_for_playback_background_work_and_question(self):
        self.read.side_effect = [dict(self.state, phase="speaking"), dict(self.state, pendingWork=True),
                                 dict(self.state, awaitingVoiceAnswer=True), self.state]
        cli.update_locked()
        self.assertEqual(self.sleep.call_count, 3)
        self.assertEqual(self.current.resolve(), self.prepare.call_args.args[0])
        self.assertEqual(self.env.read_bytes(), self.before.replace(b"=old", b"=" + self.version.encode()))
        self.assertEqual(self.env.stat().st_mode & 0o777, 0o640)
        self.assertTrue(self.old.is_dir())
        self.restart.assert_called_once_with(self.version, "same")

    def test_offline_and_stopped_during_checks_are_never_started(self):
        for initial in ("", "instance"):
            self.service.side_effect = [initial, "", ""]
            cli.update_locked()
            self.assertNotEqual(self.current.resolve(), self.old)
        self.read.assert_not_called()
        self.restart.assert_not_called()

    def test_same_commit_does_not_prepare_or_restart(self):
        (self.old / ".revision").write_text(self.sha)
        self.read.return_value = dict(ok=True, version=self.version)
        cli.update_locked()
        self.fetch.assert_called_once_with(self.sha)
        self.prepare.assert_not_called()
        self.runtime.assert_called_once()
        self.probe.assert_called_once()
        self.restart.assert_not_called()
        self.read.return_value = dict(ok=True, version="wrong")
        with self.assertRaises(cli.UpdateError):
            cli.update_locked()

    def test_bad_state_or_replaced_process_preserves_installation(self):
        self.read.return_value = dict(self.state, pendingWork=None)
        with self.assertRaises(cli.UpdateError):
            cli.update_locked()
        self.service.side_effect = ["instance", "different"]
        with self.assertRaises(cli.UpdateError):
            cli.update_locked()
        self.assertEqual(list(self.releases.iterdir()), [self.old])
        self.assertEqual(self.env.read_bytes(), self.before)
        self.restart.assert_not_called()

    def test_test_failure_does_not_change_service(self):
        self.prepare.side_effect = cli.UpdateError("failed")
        with self.assertRaises(cli.UpdateError):
            cli.update_locked()
        self.restart.assert_not_called()
        self.assertEqual(self.current.resolve(), self.old)
        self.assertEqual(list(self.releases.iterdir()), [self.old])

    def test_failed_health_check_restores_old_release_and_exact_environment(self):
        self.restart.side_effect = [cli.UpdateError("failed"), None]
        with self.assertRaisesRegex(cli.UpdateError, "已恢复"):
            cli.update_locked()
        self.assertEqual(self.current.resolve(), self.old)
        self.assertEqual(self.env.read_bytes(), self.before)
        self.assertEqual(self.restart.call_args_list, [call(self.version, "same"), call("old", "same")])

    def test_live_probe_failure_rolls_back_code_and_environment(self):
        self.probe.side_effect = cli.UpdateError("MCP")
        with self.assertRaisesRegex(cli.UpdateError, "已恢复"):
            cli.update_locked()
        self.assertEqual(self.current.resolve(), self.old)
        self.assertEqual(self.env.read_bytes(), self.before)
        self.restart.assert_called_with("old", "same")

    def test_repair_transaction_restores_original_directory_or_link(self):
        root = self.old
        new = root / "prepared"
        new.mkdir()
        active = root / "venv"
        active.mkdir()
        (active / "old").touch()
        with patch.multiple(cli, ROOT=root, VENV=active):
            with self.assertRaises(cli.UpdateError):
                with cli.use_environment(new):
                    self.assertEqual(active.resolve(), new)
                    raise cli.UpdateError()
            self.assertTrue((active / "old").exists())
            with cli.use_environment(new):
                pass
            self.assertEqual(active.resolve(), new)

    def test_running_start_always_verifies_without_capturing(self):
        with patch.object(cli, "pair_phone"), patch.object(cli, "manage", return_value=0), \
                patch.object(cli.Path, "is_file", return_value=True):
            cli.ensure_current("start", "instance")
        self.runtime.assert_called_once()
        self.probe.assert_called_once()

    def test_already_current_but_damaged_environment_waits_for_idle(self):
        new = self.old / "new"
        new.mkdir()
        self.runtime.return_value = new
        self.read.side_effect = [dict(self.state, pendingWork=True), self.state, {"version": self.version}]
        with patch.multiple(cli, ROOT=self.old, VENV=self.old / "venv"):
            cli.ensure_current("update", "instance")
            self.assertEqual(cli.VENV.resolve(), new)
        self.restart.assert_called_once_with(self.version, "same")
        self.probe.assert_called_once()
        self.sleep.assert_called_once()

    def test_duplicate_update_cannot_start(self):
        with (self.current.parent / ".update.lock").open("a") as lock, patch.object(cli.os, "geteuid", return_value=0):
            cli.fcntl.flock(lock, cli.fcntl.LOCK_EX)
            self.assertEqual(cli.update(), 1)
            self.fetch.assert_not_called()


class UpdateSourceTests(unittest.TestCase):
    def test_only_main_from_official_source_with_no_tags_or_history_rewrite(self):
        sha = b"a" * 40
        with patch.object(cli, "git", return_value=b"untrusted") as git:
            with self.assertRaises(cli.UpdateError):
                cli.fetch_main("")
            self.assertEqual(git.call_count, 1)
        with patch.object(cli, "git", side_effect=[b"git@github.com:parallelarc/Jarvis.git", b"", sha,
                                                   subprocess.CalledProcessError(1, "merge-base")]) as git:
            with self.assertRaisesRegex(cli.UpdateError, "快进"):
                cli.fetch_main("b" * 40)
            git.assert_any_call("fetch", "--quiet", "--no-tags", "--no-recurse-submodules", "origin", "refs/heads/main")
            git.assert_called_with("merge-base", "--is-ancestor", "b" * 40, sha.decode())

    def test_restart_rejects_a_different_master_thread(self):
        with patch.object(cli.subprocess, "run"), patch.object(cli, "active", return_value=True), \
                patch.object(cli.time, "sleep"), patch.object(cli, "read_local", return_value={
                    "ok": True, "version": "new", "masterThread": {"threadId": "other"}}):
            with self.assertRaises(cli.UpdateError):
                cli.restart_verified("new", "original")
