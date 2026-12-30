"""Manual Mac-to-Mac takeover on the owner's Tailscale interface only."""
from __future__ import annotations

import asyncio
import contextlib
from dataclasses import dataclass, field
import ipaddress
import json
import re
import secrets
import subprocess

import tailscale_cli
from hosts import HostError

# Independent of the phone's HTTP port. No shell command, token or host identifier is sent.
PORT = 18769
TIMEOUT = 5
PREFIX = b"Jarvis/1 "
NONCE = re.compile(rb"[a-f0-9]{32}")
IPV4 = ipaddress.ip_network("100.64.0.0/10")


@dataclass(frozen=True)
class Network:
    owner: int
    address: str
    peers: frozenset[str]
    phones: frozenset[str] = frozenset()
    # For local display only. Never use names for authorization or routing.
    names: dict[str, str] = field(default_factory=dict, compare=False, repr=False)


def parse_status(raw: str | bytes) -> Network | None:
    status = json.loads(raw)
    if status.get("BackendState") in ("Stopped", "NeedsLogin", "NoState"):
        return None
    me = status.get("Self") or {}
    owner = me.get("UserID")

    def address(node):
        if (type(node.get("UserID")) is not int
                or node["UserID"] != owner or not node.get("ID")
                or node.get("Online") is not True or node.get("Tags") or node.get("AltSharerUserID")
                or node.get("Expired") or node.get("ShareeNode")):
            return None
        for value in node.get("TailscaleIPs") or ():
            ip = ipaddress.ip_address(value)
            if ip in IPV4:
                return str(ip)
        return None

    own = address(me) if me.get("OS") == "macOS" else None
    if status.get("BackendState") != "Running" or type(owner) is not int or owner <= 0 or not own:
        raise HostError("无法核实本机的 Tailscale 账号，请检查连接后重试。")
    names = {}

    def remember(node, ip):
        # The first MagicDNS label disambiguates Macs with equal host names.
        dns = node.get("DNSName")
        label = dns.partition(".")[0] if isinstance(dns, str) else ""
        if re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9-]{0,62}", label):
            names[ip] = label
        else:
            host = node.get("HostName")
            if isinstance(host, str) and host.isprintable() and host.strip():
                names[ip] = host.strip()[:63]

    remember(me, own)
    macs, phones = set(), set()
    for node in (status["Peer"] or {}).values():
        if node.get("ID") == me["ID"] or node.get("OS") not in ("macOS", "android", "Android"):
            continue
        ip = address(node)
        if not ip or ip == own:
            continue
        if node["OS"] == "macOS":
            macs.add(ip)
            remember(node, ip)
        else:
            phones.add(ip)
    return Network(owner, own, frozenset(macs), frozenset(phones), names)


def network() -> Network | None:
    cli = tailscale_cli.find()
    if not cli:
        return None
    try:
        raw = tailscale_cli.output(cli, "status", "--json", timeout=2)
        return parse_status(raw)
    except subprocess.TimeoutExpired:
        raise HostError("读取 Tailscale 状态超时，请确认应用已启动后重试。") from None
    except (OSError, subprocess.SubprocessError):
        raise HostError("无法运行 Tailscale 命令，请检查应用和命令行工具。") from None
    except (KeyError, TypeError, AttributeError, ValueError):
        raise HostError("Tailscale 返回的状态格式异常，请检查命令行工具能否输出 JSON。") from None


class Handoff:
    def __init__(self, local: Network, retire):
        self.local = local
        self.retire = retire
        self.port = PORT
        self.ticket = secrets.token_hex(16).encode()
        self.starting = True
        self.closed = False

    def _same_host(self, current: Network | None) -> bool:
        return current is not None and (current.owner, current.address) == (self.local.owner, self.local.address)

    async def _receive(self, reader, writer):
        # Determine the caller from the actual TCP connection, never from its payload.
        peer = writer.get_extra_info("peername")
        if not peer or self.closed or peer[0] not in self.local.peers:
            return
        ip = peer[0]
        challenge = secrets.token_hex(16).encode()
        writer.write(PREFIX + challenge + b"\n")
        await writer.drain()
        line = await reader.readline()
        prefix = b"START " + challenge + b" "
        if not line.startswith(prefix) or not line.endswith(b"\n"):
            return
        ticket = line[len(prefix):-1]
        if not NONCE.fullmatch(ticket):
            return
        current = await asyncio.to_thread(network)
        if not self._same_host(current) or ip not in current.peers or self.closed:
            return
        # A later manual start always displaces a serving Mac. Break simultaneous starts
        # by a per-launch ticket, so neither clocks nor permanent device IDs decide.
        if self.starting and ticket <= self.ticket:
            writer.write(b"BUSY\n")
        else:
            self.closed = True
            self.retire()  # Synchronously close admission before acknowledging.
            writer.write(b"OFFLINE\n")
        await writer.drain()

    async def receive(self, reader, writer):
        try:
            await asyncio.wait_for(self._receive(reader, writer), TIMEOUT)
        except (HostError, OSError, ValueError, asyncio.TimeoutError):
            pass
        finally:
            writer.close()

    async def _contact(self, ip: str, *, takeover: bool) -> bool:
        try:
            reader, writer = await asyncio.open_connection(
                ip, self.port, local_addr=(self.local.address, 0), limit=128)
        except ConnectionRefusedError:
            return False  # No Jarvis listener on this Mac.
        try:
            if not takeover:
                # An update can only resume this Mac. Never send START to another listener.
                raise HostError("其他 Mac 已上线或正在启动，本机更新后保持离线。")
            line = await reader.readline()
            challenge = line[len(PREFIX):-1]
            if not line.startswith(PREFIX) or not line.endswith(b"\n") or not NONCE.fullmatch(challenge):
                raise HostError("其他 Mac 的接管服务未就绪，请检查 Jarvis 版本。")
            if self.closed:
                raise HostError("另一台 Mac 已接管，本机未上线。")
            writer.write(b"START " + challenge + b" " + self.ticket + b"\n")
            await writer.drain()
            reply = await reader.readline()
            if reply == b"BUSY\n":
                raise HostError("另一台 Mac 正在启动，本机未上线。")
            if reply != b"OFFLINE\n":
                raise HostError("未收到其他 Mac 的下线确认，本机未上线。")
            return True
        finally:
            writer.close()

    async def claim(self, *, takeover: bool = True) -> bool:
        if not takeover:
            self.starting = False  # An explicit start elsewhere always wins over an update.
        try:
            results = await asyncio.wait_for(asyncio.gather(
                *(self._contact(ip, takeover=takeover) for ip in self.local.peers), return_exceptions=True), TIMEOUT)
            for result in results:
                if isinstance(result, BaseException):
                    raise result
        except (OSError, ValueError, asyncio.TimeoutError):
            raise HostError("无法确认其他 Mac 已下线，请检查 Tailscale 连接。") from None
        if self.closed:
            raise HostError("另一台 Mac 已接管，本机未上线。")
        self.starting = False
        return any(results)

    async def refresh(self):
        current = await asyncio.to_thread(network)
        if not self._same_host(current):
            self.closed = True
            self.retire()
            raise HostError("本机 Tailscale 连接已变化。")
        self.local = current


async def reassert() -> bool:
    """An explicit start on an already serving Mac can resolve a previous network split."""
    local = await asyncio.to_thread(network)
    if not local:
        raise HostError("本机已失去 Tailscale 连接，无法确认接管。")
    return await Handoff(local, None).claim()


@contextlib.asynccontextmanager
async def coordinate(retire):
    local = await asyncio.to_thread(network)
    if not local:
        yield None
        return
    group = Handoff(local, retire)
    try:
        listener = await asyncio.start_server(group.receive, local.address, PORT, limit=128)
    except OSError:
        raise HostError("无法在本机 Tailscale 地址上启动接管服务。") from None
    group.port = listener.sockets[0].getsockname()[1]
    async with listener:
        try:
            yield group
        finally:
            group.closed = True
