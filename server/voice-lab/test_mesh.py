"""Deterministic unit tests for mesh."""

import io
import subprocess
import unittest
from unittest.mock import MagicMock, patch

import mesh

VALID_IP = "100.88.42.17"
IFCONFIG_OK = (
    "lo0: flags=8049<UP,LOOPBACK,RUNNING,MULTICAST> mtu 16384\n\tinet 127.0.0.1 netmask 0xff000000\n"
    "en0: flags=8863<UP,BROADCAST,SMART,RUNNING,SIMPLEX,MULTICAST> mtu 1500\n"
    "\tinet 192.168.1.42 netmask 0xffffff00 broadcast 192.168.1.255\n\tstatus: active\n"
    f"utun3: flags=8051<UP,POINTOPOINT,RUNNING,MULTICAST> mtu 1280\n\tinet {VALID_IP} --> {VALID_IP} netmask 0xffffffff\n"
)


def _proc(stdout: str = "", code: int = 0) -> subprocess.CompletedProcess[str]:
    return subprocess.CompletedProcess(args=[], returncode=code, stdout=stdout, stderr="local-err")


class MeshTests(unittest.TestCase):
    def _invoke(self, runs: list[object], ip: str | None = VALID_IP, which: str | None = "tailscale") -> tuple[str | None, MagicMock, MagicMock, str]:
        env = {} if ip is None else {"VISOR_MESH_IP": ip}
        out, err = io.StringIO(), io.StringIO()
        with (
            patch.dict("os.environ", env, clear=True), patch("shutil.which", return_value=which) as m_which,
            patch("subprocess.run", side_effect=runs) as m_run, patch("sys.stdout", out), patch("sys.stderr", err),
        ):
            return mesh.address(), m_which, m_run, out.getvalue() + err.getvalue()

    def test_normalize(self) -> None:
        for ip in ("100.64.0.1", VALID_IP, "100.64.0.255", "100.100.100.99", "100.127.255.254"):
            self.assertEqual(mesh.normalize(ip), ip)
        for bad in (
            "", " 100.64.0.1 ", "100.064.0.1", "100.64.1", "100.64.0.1/32", "host.ts.net", "100.64.0.0",
            "100.127.255.255", "100.100.100.100", "100.63.255.255", "100.128.0.0", "127.0.0.1", "0.0.0.0",
            "192.168.1.42", "fd7a:115c:a1e0::1", "::ffff:100.64.0.1", 1681915905, None,
        ):
            with self.subTest(bad=bad):
                with self.assertRaises(ValueError) as ctx:
                    mesh.normalize(bad)  # type: ignore[arg-type]
                if isinstance(bad, str) and bad.strip():
                    self.assertNotIn(bad.strip(), str(ctx.exception))

    def test_address_valid_with_which_and_fallback(self) -> None:
        for which_val, cli in (("/opt/homebrew/bin/tailscale", "/opt/homebrew/bin/tailscale"), (None, mesh.TAILSCALE_FALLBACK)):
            res, m_which, m_run, leaked = self._invoke([_proc(f"{VALID_IP}\n"), _proc(IFCONFIG_OK)], which=which_val)
            self.assertEqual((res, leaked), (VALID_IP, ""))
            m_which.assert_called_once_with("tailscale")
            self.assertEqual([c.args[0] for c in m_run.call_args_list], [[cli, "ip", "-4"], ["/sbin/ifconfig", "-a"]])
            for call in m_run.call_args_list:
                self.assertEqual((call.kwargs.get("shell", False), call.kwargs.get("capture_output")), (False, True))
                self.assertAlmostEqual(call.kwargs["timeout"], 2.0, delta=0.5)

    def test_address_fails_closed_on_config_and_cli_failures(self) -> None:
        for bad_ip in (None, "", "100.100.100.100", "192.168.1.2", " 100.88.42.17 "):
            res, _, m_run, leaked = self._invoke([], ip=bad_ip)
            self.assertEqual((res, m_run.call_count, leaked), (None, 0, ""))
        for seq in (
            [FileNotFoundError("no cli")], [subprocess.TimeoutExpired(cmd=["tailscale", "ip", "-4"], timeout=2.0)],
            [_proc("", code=1)], [_proc("100.88.42.99\n")], [_proc(f"{VALID_IP}\n100.88.42.99\n")],
            [_proc(f"{VALID_IP}\n"), _proc("", code=1)],
            [_proc(f"{VALID_IP}\n"), subprocess.TimeoutExpired(cmd=["/sbin/ifconfig", "-a"], timeout=2.0)],
        ):
            with self.subTest(seq=seq):
                self.assertEqual(self._invoke(seq)[::3], (None, ""))

    def test_address_rejects_en0_down_and_ambiguous_interfaces(self) -> None:
        for text in (
            f"en0: flags=8863<UP,RUNNING> mtu 1500\n\tinet {VALID_IP} netmask 0xffffff00\n",
            IFCONFIG_OK.replace("192.168.1.42", VALID_IP),
            f"utun3: flags=8050<POINTOPOINT,RUNNING> mtu 1280\n\tinet {VALID_IP} --> {VALID_IP} netmask 0xffffffff\n",
            IFCONFIG_OK + "\tstatus: inactive\n",
            IFCONFIG_OK + f"utun4: flags=8051<UP> mtu 1280\n\tinet {VALID_IP} --> {VALID_IP} netmask 0xffffffff\n",
            IFCONFIG_OK + f"utun4: flags=8050<POINTOPOINT> mtu 1280\n\tinet {VALID_IP} netmask 0xffffffff\n",
            f"utun3: flags=8051<UP> mtu 1280\n\tinet 10.0.0.2 --> {VALID_IP} netmask 0xffffffff\n",
            f"utun01: flags=8051<UP> mtu 1280\n\tinet {VALID_IP} --> {VALID_IP} netmask 0xffffffff\n",
            "utun3: flags=8051<UP,POINTOPOINT> mtu 1280\n\tinet 100.64.0.2 --> 100.64.0.2 netmask 0xffffffff\n",
        ):
            with self.subTest(text=text):
                self.assertEqual(self._invoke([_proc(f"{VALID_IP}\n"), _proc(text)])[::3], (None, ""))


if __name__ == "__main__":
    unittest.main()
