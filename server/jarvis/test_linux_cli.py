import unittest
from unittest.mock import patch
from contextlib import redirect_stderr, redirect_stdout
import io

import linux_cli as cli


class OperatorCommandTests(unittest.TestCase):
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
