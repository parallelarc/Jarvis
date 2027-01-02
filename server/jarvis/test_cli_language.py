"""Exercise the same operator commands without contacting a real service or account."""
import ast
import contextlib
import io
import os
from pathlib import Path
import shutil
import string
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import cli_language
from cli_language import tr
import linux_cli


HERE = Path(__file__).resolve().parent


class CliLanguageTests(unittest.TestCase):
    def test_bootstrap_and_python_follow_the_same_language(self):
        for settings, expected in (
            ({}, "zh"), ({"LANG": "C.UTF-8"}, "zh"), ({"LANG": "en_US.UTF-8"}, "en"),
            ({"LANG": "zh-Hans"}, "zh"), ({"LANG": "fr_FR.UTF-8"}, "en"),
            ({"LC_MESSAGES": "en", "LANG": "zh"}, "en"),
            ({"LC_ALL": "C", "LC_MESSAGES": "en"}, "zh"),
            ({"LANGUAGE": "zh:en", "LANG": "en"}, "zh"),
            ({"JARVIS_LANG": "auto", "LANG": "zh"}, "zh"),
            ({"JARVIS_LANG": "zh", "LANGUAGE": "en"}, "zh"),
            ({"JARVIS_LANG": "en", "LC_ALL": "C"}, "en"),
        ):
            with self.subTest(settings=settings), patch.dict(os.environ, settings, clear=True):
                self.assertEqual("en" if cli_language.english() else "zh", expected)
                result = subprocess.run(["/bin/bash", "-eu", "-c", 'source ./cli_language.sh; jarvis_message zh en'],
                                        cwd=HERE, text=True, capture_output=True, check=True)
                self.assertEqual(result.stdout.strip(), expected)

    def test_catalog_covers_messages_and_preserves_interpolation(self):
        def fields(value):
            return sorted(k for _, k, _, _ in string.Formatter().parse(value) if k)

        for message, translation in cli_language._EN.items():
            self.assertNotRegex(translation, r"[一-龥]")
            self.assertEqual(fields(message), fields(translation), message)
        for name in ("linux_cli", "manage", "maintenance", "hosts", "handoff", "terminal", "register_cli",
                     "register_mcp", "runtime_setup", "mcp_check", "migration", "runtime_paths", "ipv6_listener"):
            tree = ast.parse((HERE / (name + ".py")).read_text(encoding="utf-8"))
            for node in ast.walk(tree):
                if isinstance(node, ast.Constant) and isinstance(node.value, str) and any("一" <= c <= "龥" for c in node.value):
                    self.assertIn(node.value, cli_language._EN, f"{name}:{node.lineno} {node.value}")

    @patch.dict(os.environ, {"JARVIS_LANG": "en"})
    def test_names_and_unknown_errors_are_literal(self):
        self.assertEqual(tr("{name}  ·  {role}（本机）", name="在线{code}", role="Standby"),
                         "在线{code}  ·  Standby (local)")
        self.assertEqual(tr("test {name}"), "test {name}")
        self.assertEqual(tr("更新完成  {version}  ", version="local-{app}"), "Updated to local-{app}  ·  ")

    def test_subcommands_switch_help_and_keep_exit_status(self):
        for language, usage in (("zh", "用法"), ("en", "Usage")):
            for command in (["manage.py", "ipv6", "enable"], ["manage.py", "hosts", "join"],
                            ["manage.py", "uninstall"], ["linux_cli.py"]):
                with self.subTest(language=language, command=command):
                    env = dict(os.environ, JARVIS_LANG=language)
                    result = subprocess.run([sys.executable, "-B", *command, "--help"], cwd=HERE, env=env,
                                            text=True, capture_output=True, check=True)
                    self.assertEqual(result.stdout.count(usage), 1, result.stdout)
                    self.assertIn("显示帮助并退出" if language == "zh" else "Show this help and exit", result.stdout)
                    if language == "en":
                        self.assertNotRegex(result.stdout, r"[一-龥]")
            invalid = subprocess.run([sys.executable, "-B", "manage.py", "ipv6", "enable"], cwd=HERE,
                                     env=env, capture_output=True, text=True)
            self.assertEqual(invalid.returncode, 2)
            self.assertIn("--host", invalid.stderr)
            self.assertIn("缺少必填参数" if language == "zh" else "required", invalid.stderr)

    def test_isolated_first_install_reports_unpinned_requirements_before_network_use(self):
        with tempfile.TemporaryDirectory() as root:
            for name in ("cli_language.py", "runtime_setup.py"):
                shutil.copyfile(HERE / name, Path(root) / name)
            (Path(root) / "requirements.txt").write_text("unpinned\n")
            result = subprocess.run([sys.executable, "-IB", str(Path(root) / "runtime_setup.py"), root],
                                    cwd=root, env=dict(os.environ, JARVIS_LANG="en"), text=True, capture_output=True)
            self.assertEqual(result.returncode, 1)
            self.assertIn("Dependency versions must be pinned", result.stderr)
            self.assertNotIn("Traceback", result.stderr)

    @patch.dict(os.environ, {"JARVIS_LANG": "en"})
    def test_linux_status_omits_addresses_and_preserves_idle_check(self):
        state = dict(ok=True, phase="idle", pendingWork=False, device=dict(phoneConnected=True, glassesConnected=True))
        health = dict(ok=True, version="demo")
        with patch.object(linux_cli, "active", return_value=True), patch.object(linux_cli.pwd, "getpwnam") as account, \
                patch.object(linux_cli, "read_local", side_effect=[health, state, health, state]), \
                patch.object(linux_cli.subprocess, "check_output", return_value="0 0 [2001:db8::1]:18770 [::1]:42"), \
                patch.object(linux_cli.os, "uname") as uname, contextlib.redirect_stdout(io.StringIO()) as output:
            account.return_value.pw_uid = os.geteuid()
            uname.return_value.nodename = "desk"
            self.assertEqual(linux_cli.status("_idle"), 0)
            self.assertEqual(output.getvalue(), "")
            self.assertEqual(linux_cli.status("status"), 0)
            self.assertIn("Direct IPv6 (TLS)", output.getvalue())
            self.assertIn("Connected", output.getvalue())
            self.assertNotIn("2001:db8", output.getvalue())
            self.assertNotRegex(output.getvalue(), r"[一-龥]")
