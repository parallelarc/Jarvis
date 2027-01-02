"""Opt-in IPv6 HTTPS/WSS for the phone. The normal IPv4 service owns the ASGI lifespan."""
from __future__ import annotations

import asyncio
import contextlib
import hmac
from dataclasses import asdict, dataclass
import ipaddress
import json
from pathlib import Path
import re
import socket
import ssl
import tempfile

from runtime_paths import RUNTIME

SETTINGS = RUNTIME / "ipv6.json"
DEFAULT_PORT = 18770


class IPv6Error(Exception):
    pass


@dataclass(frozen=True)
class Endpoint:
    host: str
    port: int
    cert: str
    key: str

    @property
    def url(self) -> str:
        host = f"[{self.host}]" if ":" in self.host else self.host
        return f"https://{host}:{self.port}"

    @classmethod
    def parse(cls, host: str, port: int, cert: str, key: str) -> Endpoint:
        if type(port) is not int or not 1 <= port <= 65535 or not all(isinstance(v, str) and v for v in (host, cert, key)):
            raise IPv6Error("请检查 IPv6 主机、端口和证书设置。")
        host = host.strip().lower()
        if host.startswith("[") and host.endswith("]"):
            host = host[1:-1]
        if ":" in host:
            try:
                addr = ipaddress.IPv6Address(host)
                if addr.ipv4_mapped or addr.is_unspecified or addr.is_multicast or addr.is_link_local or "%" in host:
                    raise ValueError
                host = addr.compressed
            except ValueError:
                raise IPv6Error("请填写有效的 IPv6 地址，不含端口或接口名。") from None
        elif (len(host) > 253 or "." not in host or host.split(".")[-1].isdigit()
              or not all(re.fullmatch(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", label) for label in host.split("."))):
            raise IPv6Error("请填写有 AAAA 记录的域名或 IPv6 地址，不含协议和路径。")
        return cls(host, port, str(Path(cert).expanduser().absolute()), str(Path(key).expanduser().absolute()))

    def tls(self) -> ssl.SSLContext:
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.minimum_version = ssl.TLSVersion.TLSv1_2
        try:
            context.load_cert_chain(self.cert, self.key, password=lambda: "")
        except (OSError, ValueError):
            raise IPv6Error("无法加载 TLS 证书链和私钥，请核对文件权限、配对和 PEM 格式。") from None
        return context


def read() -> Endpoint | None:
    if SETTINGS.is_symlink():
        raise IPv6Error("IPv6 配置文件是链接，请先检查。")
    if not SETTINGS.exists():
        return None
    try:
        return Endpoint.parse(**json.loads(SETTINGS.read_text()))
    except (ValueError, TypeError, OSError):
        raise IPv6Error("IPv6 配置不可读，请重新配置或关闭 IPv6 监听。") from None


def save(endpoint: Endpoint | None) -> None:
    if SETTINGS.is_symlink():
        raise IPv6Error("IPv6 配置文件是链接，未修改。")
    if endpoint is None:
        SETTINGS.unlink(missing_ok=True)
        return
    endpoint.tls()
    SETTINGS.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=SETTINGS.parent) as tmp:
        path = Path(tmp) / "ipv6.json"
        path.write_text(json.dumps(asdict(endpoint)))
        path.chmod(0o600)
        path.replace(SETTINGS)


def phone_only(app, state, *, phone_token: str | None = None):
    """Never expose localhost controls, query credentials or token-free discovery via this listener."""
    from starlette.responses import Response

    # Scoped to this listener. Never derive identity from a client-supplied header.
    paired_phone = object()
    get_paths = {"/api/v1/health", "/api/v1/status", "/api/v1/history", "/api/v1/media"}
    post_paths = {"/api/v1/media", "/api/v1/hud/page", "/api/v1/chat/audio", "/api/v1/master-thread/reset"}

    async def gate(scope, receive, send):
        headers = dict(scope["headers"])
        auth = headers.get(b"authorization", b"")
        path = scope["path"]
        websocket = scope["type"] == "websocket"
        if websocket:
            allowed = path == "/ws/bridge"
        elif scope["method"] == "GET":
            allowed = path in get_paths or path.startswith(("/api/v1/photos/", "/api/v1/recordings/"))
        else:
            allowed = scope["method"] == "POST" and path in post_paths
        if phone_token is None:
            authorized = auth.isascii() and state.check_auth(auth.decode(), "")
        else:
            authorized = bool(phone_token) and hmac.compare_digest(auth, b"Bearer " + phone_token.encode())
        if not (allowed and b"origin" not in headers and authorized):
            if websocket:
                await send({"type": "websocket.close", "code": 4401})
            else:
                await Response(status_code=401)(scope, receive, send)
            return
        if phone_token is not None:
            # Only translate a phone credential after checking the public route allowlist.
            clean = [(k, v) for k, v in scope["headers"] if k != b"authorization"]
            scope = dict(scope, jarvis_paired_phone=paired_phone, headers=clean + [(b"authorization", b"Bearer " + state.token.encode())])
        await app(scope, receive, send)

    return gate


@contextlib.contextmanager
def bridge_server(config, state, endpoint: Endpoint | None, *, phone_token: str | None = None):
    """Reserve the optional socket before host handoff. Share shutdown, tasks and application state."""
    import uvicorn
    if endpoint is None:
        yield uvicorn.Server(config)
        return

    tls = endpoint.tls()
    with socket.socket(socket.AF_INET6, socket.SOCK_STREAM) as sock:
        try:
            sock.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 1)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.bind((endpoint.host if ":" in endpoint.host else "::", endpoint.port))
        except OSError:
            raise IPv6Error("IPv6 端口无法绑定，请检查 IPv6 支持和端口占用。") from None
        secured = uvicorn.Config(phone_only(config.app, state, phone_token=phone_token), lifespan="off", proxy_headers=False,
                                 log_level="warning", access_log=False, ws_max_size=config.ws_max_size)
        secured.load()

        class Server(uvicorn.Server):
            async def startup(self, sockets=None):
                await super().startup(sockets=sockets)
                if self.should_exit:
                    return
                loop = asyncio.get_running_loop()
                listener = await loop.create_server(
                    lambda: secured.http_protocol_class(config=secured, server_state=self.server_state,
                                                       app_state=self.lifespan.state, _loop=loop),
                    sock=sock, ssl=tls, ssl_handshake_timeout=10, ssl_shutdown_timeout=3,
                )
                self.servers.append(listener)
                state.ipv6_url = endpoint.url

        yield Server(config)
