import contextlib
import io
import sys
import unittest
from unittest.mock import call, patch

import band_open as lab


class BandProbeTest(unittest.TestCase):
    def run_action(self, args, **flags):
        state = " ".join(f"{k}={v}" for k, v in {**lab.READY, **flags}.items())
        with patch.object(lab, "probe", return_value=state), patch.object(lab, "send") as send, \
             patch.object(sys, "argv", ["probe", *args]), \
             contextlib.redirect_stderr(io.StringIO()), patch.object(lab.time, "sleep"):
            try:
                lab.main()
            except SystemExit:
                self.assertFalse(send.called)
                raise
            return send.call_args_list

    def test_no_click_without_focus(self):
        with self.assertRaises(SystemExit):
            self.run_action(["select"])

    def test_stop_if_not_idle(self):
        for key, value in (("worn", "DOFF"), ("sleep", "true"), ("link", "LOST"), ("band", "false"),
                           ("phase", "RECORDING"), ("hud", "SHOWING"), ("image", "true"),
                           ("labIndex", "-1"), ("reading", "true"), ("appPending", "true")):
            with self.subTest(key=key), self.assertRaises(SystemExit):
                self.run_action(["select", "--focus-confirmed"], **{key: value})

    def test_single_action(self):
        self.assertEqual(self.run_action(["apps"]), [call("apps")])
        self.assertEqual(self.run_action(["select", "--focus-confirmed"]), [call("select")])
        self.assertEqual(self.run_action(["exit", "--page-confirmed"]), [call("back"), call("back")])


if __name__ == "__main__":
    unittest.main()
