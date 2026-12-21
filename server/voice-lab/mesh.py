"""Tailscale mesh bind-address validation and verification for macOS."""

from dataclasses import dataclass
import ipaddress
import os
import re
import shutil
import subprocess

__all__ = ["normalize", "address"]

ENV_VAR = "VISOR_MESH_IP"
TAILSCALE_FALLBACK = "/Applications/Tailscale.app/Contents/MacOS/Tailscale"
IFCONFIG_PATH = "/sbin/ifconfig"
SUBPROCESS_TIMEOUT = 2.0
_CGNAT_NET = ipaddress.IPv4Network("100.64.0.0/10")
_EXCLUDED = frozenset({_CGNAT_NET.network_address, _CGNAT_NET.broadcast_address, ipaddress.IPv4Address("100.100.100.100")})
_HEADER_RE = re.compile(r"^([^\s:]+):\s+flags=(?:0x)?[0-9a-fA-F]+<([^>]*)>")
_UTUN_RE = re.compile(r"^utun(?:0|[1-9]\d*)\Z")


@dataclass
class _Interface:
    name: str
    up: bool
    hits: int = 0


def normalize(value: str) -> str:
    """Return canonical usable Tailscale IPv4 or raise ValueError."""
    if not isinstance(value, str):
        raise ValueError("IPv4 address must be a string")
    try:
        ip = ipaddress.IPv4Address(value)
    except ValueError:
        raise ValueError("Invalid canonical IPv4 address") from None
    if str(ip) != value or ip not in _CGNAT_NET or ip in _EXCLUDED:
        raise ValueError("IPv4 address outside usable Tailscale range")
    return str(ip)


def _run(cmd: list[str]) -> str | None:
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, check=False, shell=False, timeout=SUBPROCESS_TIMEOUT)
    except (OSError, subprocess.SubprocessError, ValueError):
        return None
    return proc.stdout if proc.returncode == 0 and isinstance(proc.stdout, str) else None


def _confirmed_on_utun(ifconfig_text: str, target: str) -> bool:
    current = _Interface("", False)
    interfaces = [current]
    for line in ifconfig_text.splitlines():
        if not (parts := line.split()):
            continue
        if not line[0].isspace():
            match = _HEADER_RE.match(line)
            if match is None and target in parts:
                return False
            flags = {f.strip() for f in match.group(2).split(",") if f.strip()} if match else set()
            current = _Interface(match.group(1) if match else "", "UP" in flags)
            interfaces.append(current)
        elif len(parts) >= 2 and parts[0] == "status:" and parts[1] != "active":
            current.up = False
        elif len(parts) >= 2 and parts[0] == "inet":
            current.hits += int(parts[1] == target)
            for idx in range(2, len(parts) - 1):
                if parts[idx] in ("-->", "broadcast") and parts[idx + 1] != parts[1] and parts[idx + 1] == target:
                    return False
    if sum(iface.hits for iface in interfaces) != 1:
        return False
    owner = next(iface for iface in interfaces if iface.hits)
    return owner.up and bool(_UTUN_RE.match(owner.name)) and sum(i.name == owner.name for i in interfaces) == 1


def address() -> str | None:
    """Return VISOR_MESH_IP only when Tailscale CLI and ifconfig confirm an up utunN."""
    try:
        target = normalize(os.environ.get(ENV_VAR, ""))
    except ValueError:
        return None
    cli = shutil.which("tailscale") or TAILSCALE_FALLBACK
    if (cli_out := _run([cli, "ip", "-4"])) is None or cli_out.split() != [target]:
        return None
    if (ifconfig_out := _run([IFCONFIG_PATH, "-a"])) is None:
        return None
    return target if _confirmed_on_utun(ifconfig_out, target) else None
