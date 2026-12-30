"""Single Linux appliance. Accept only the pinned Android node over Tailscale."""
from __future__ import annotations

import asyncio
import contextlib
import ipaddress
import json
from pathlib import Path
import socket
import subprocess

import uvicorn

from codex_hub import CodexHub
import hosts
from hosts import HostError
import jarvisd
import ipv6_listener
from register_mcp import setup_codex_integration
from runtime_paths import SECRETS_DIR
import tailscale_cli


def addresses(status: dict, pin: dict) -> tuple[str, str]:
    """A recycled IP, shared node or second device on the same account cannot pair."""
    me = status.get("Self") or {}
    owner = me.get("UserID")
    if (status.get("BackendState") != "Running" or type(owner) is not int
            or owner <= 0 or me.get("Online") is not True):
        raise HostError("无法核实本机 Tailscale 账号。")

    def address(node: dict) -> str:
        if (not node.get("ID") or node.get("UserID") != owner or node.get("Tags")
                or node.get("AltSharerUserID") or node.get("ShareeNode") or node.get("Expired")):
            raise HostError("Tailscale 设备身份无效。")
        for raw in node.get("TailscaleIPs") or ():
            if ipaddress.ip_address(raw) in ipaddress.ip_network("100.64.0.0/10"):
                return str(ipaddress.IPv4Address(raw))
        raise HostError("设备缺少 Tailscale IPv4 地址。")

    local = address(me)
    for node in (status.get("Peer") or {}).values():
        if node.get("ID") == pin["id"] and node.get("OS") in ("android", "Android"):
            phone = address(node)
            if phone == pin["ip"] and phone != local:
                # An offline Android can wake and reconnect without restarting the bridge.
                return local, phone
    raise HostError("未能核实已绑定的 Android 手机。")


def network() -> tuple[str, str] | None:
    pin = json.loads(Path("/etc/jarvis/phone.json").read_text())
    try:
        status = json.loads(tailscale_cli.output("tailscale", "status", "--json", timeout=3))
    except (OSError, subprocess.SubprocessError, ValueError):
        return None
    if status.get("BackendState") != "Running" or not (status.get("Self") or {}).get("Online"):
        return None
    return addresses(status, pin)


def direct_endpoint(root=Path("/etc/jarvis/tls")):
    if not (root / "address").exists():
        return None
    ip = ipaddress.IPv6Address((root / "address").read_text().strip())
    if not ip.is_global or ip.is_multicast or ip.ipv4_mapped:
        raise HostError("需要公网 IPv6 地址。")
    return ipv6_listener.Endpoint.parse(str(ip), ipv6_listener.DEFAULT_PORT,
                                        str(root / "phone.pem"), str(root / "phone.key"))


class LinuxState(jarvisd.JarvisHubState):
    pairing: dict | None = None

    async def send_json(self, msg_type: str, **fields) -> bool:
        # Never include credentials in a snapshot, history, or an Internet-facing welcome.
        ws = self.bridge_ws
        if (msg_type == "bridge.welcome" and self.pairing and ws and ws.client
                and ws.headers.get("x-jarvis-pair-ipv6") == "1"
                and ws.headers.get("x-jarvis-discovery") == "1"
                and "origin" not in ws.headers and self.phone_discovery(ws.client.host)):
            fields["ipv6Pairing"] = self.pairing
        return await super().send_json(msg_type, **fields)


async def watch(session, server, state, expected):
    try:
        while not server.should_exit:
            await asyncio.sleep(hosts.POLL)
            if not session.valid():
                raise HostError("主机授权已失效。")
            current = await asyncio.to_thread(network)
            if current != expected:
                state.trusted_tailnet_ips = set()
                ws = state.bridge_ws
                if ws and ws.client and expected and ws.client.host == expected[1]:
                    await ws.close(code=1012)
                if current and not state.busy() and not ws:
                    raise HostError("Tailscale 地址变更，重新绑定。")
            elif current:
                state.trusted_tailnet_ips = {current[1]}
            if await asyncio.to_thread(session.renew):
                raise HostError("主机需要交接。")
    finally:
        session.closed = True
        server.should_exit = True


async def serve(session):
    pair = await asyncio.to_thread(network)
    endpoint = direct_endpoint()
    if not pair and not endpoint:
        raise HostError("没有可用的手机连接路径。")
    await asyncio.to_thread(session.renew)
    codex = CodexHub()
    codex.conn.admission = session.admit
    try:
        info = await codex.conn.call("account/read", {"refreshToken": False})
        if (info.get("account") or {}).get("type") != "chatgpt":
            raise HostError("请先使用 ChatGPT 账号登录 Codex。")
        token = jarvisd.load_or_create_token()
        async with asyncio.timeout(20):
            registered = await setup_codex_integration(session)
    finally:
        await codex.conn.close()

    codex = CodexHub()
    if codex.master_thread_id != registered["master_thread"]["thread_id"]:
        raise HostError("主对话绑定已变更。")
    codex.conn.admission = session.admit
    await asyncio.to_thread(session.renew)
    state = LinuxState(token=token, codex=codex, session=session,
                       trusted_tailnet_ips={pair[1]} if pair else set())
    state.mac_name = lambda: socket.gethostname().partition(".")[0]
    state.phone_discovery = lambda ip: session.valid() and state.is_trusted_tailnet_peer(ip)
    config = uvicorn.Config(jarvisd.create_app(state), ws="websockets-sansio", log_level="warning",
                            access_log=False, proxy_headers=False, ws_max_size=16 * 1024 * 1024)
    with contextlib.ExitStack() as stack:
        mobile = None
        if endpoint:
            mobile = jarvisd.load_or_create_token(SECRETS_DIR / "ipv6-phone.token")
            if mobile == token:
                raise HostError("直连凭据必须与本地凭据隔离。")
            state.pairing = dict(url=endpoint.url, token=mobile, certificate=Path(endpoint.cert).read_text())
        try:
            server = stack.enter_context(ipv6_listener.bridge_server(config, state, endpoint, phone_token=mobile))
        except ipv6_listener.IPv6Error:
            if not pair:
                raise
            print("IPv6 暂不可用，保留 Tailscale。", flush=True)
            state.pairing = None
            server = uvicorn.Server(config)
        listeners = []
        for host in (["127.0.0.1", pair[0]] if pair else ["127.0.0.1"]):
            sock = stack.enter_context(socket.socket(socket.AF_INET, socket.SOCK_STREAM))
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.bind((host, jarvisd.PORT))
            listeners.append(sock)
        watcher = asyncio.create_task(watch(session, server, state, pair))
        try:
            await server.serve(sockets=listeners)
        finally:
            watcher.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await watcher


def main():
    hosts.enroll_on_start()
    with hosts.service_lock():
        session = hosts.claim()
        try:
            asyncio.run(serve(session))
        finally:
            session.release()


if __name__ == "__main__":
    main()
