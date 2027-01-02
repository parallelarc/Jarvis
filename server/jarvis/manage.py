"""User-session service management. Status and diagnostics never send device commands."""
from __future__ import annotations

import argparse
import asyncio
import contextlib
import fcntl
import http.client
import ipaddress
import json
import os
from pathlib import Path
import plistlib
import shutil
import subprocess
import sys
import tempfile
import time

import handoff
import hosts
import ipv6_listener
import maintenance
import register_cli
import terminal as ui
from cli_language import CommandParser, tr
from hosts import HostError
from migration import MigrationError, backup, restore, verify
from runtime_paths import RUNTIME, APP_SUPPORT, LEGACY_PREFS, MASTER_STATE_FILE, MODELS_HOME, REPO_ROOT, TOKEN_FILE, read_binding

HERE = Path(__file__).resolve().parent
HOME = Path.home()
LABEL = "com.parallelarc.jarvisd"
DOMAIN = f"gui/{os.getuid()}"
AGENT = HOME / "Library/LaunchAgents" / f"{LABEL}.plist"
LOGS = HOME / "Library/Logs/Jarvis"
try:
    PORT = int(os.getenv("JARVIS_PORT", "18768"))
except ValueError:
    PORT = 0


class Problem(Exception):
    """Actionable messages with no data from logs, credentials or service responses."""


class Busy(Problem):
    """Only confirmed work in progress is safe to wait on automatically."""


def check_environment() -> None:
    if not 1 <= PORT <= 65535:
        raise Problem("请检查 JARVIS_PORT。")
    if os.environ.get("JARVIS_TOKEN"):
        raise Problem("常驻服务使用本机令牌文件，请取消 JARVIS_TOKEN 环境变量后重试。")
    for key in ("JARVIS_APP_SUPPORT", "JARVIS_SECRETS_DIR", "JARVIS_MODELS_HOME", "JARVIS_CODEX_SOCK"):
        if key in os.environ and not Path(os.environ[key]).is_absolute():
            raise Problem(tr("{key} 必须是绝对路径。", key=key))
    if APP_SUPPORT.resolve().is_relative_to(REPO_ROOT.resolve()) or APP_SUPPORT.is_symlink():
        raise Problem("数据目录必须在仓库外，且不能是链接。")
    if TOKEN_FILE.is_symlink() or (TOKEN_FILE.exists() and (
            not TOKEN_FILE.is_file() or len(TOKEN_FILE.read_text().strip()) < 24)):
        raise Problem("本机桥接令牌文件异常，未覆盖，请先检查本地配置。")
    try:
        import jarvisd
        import register_mcp
        import mcp_glasses
    except (ImportError, OSError):
        raise Problem("Python 依赖不完整，请执行 jarvis.sh install --prepare。") from None


def binding() -> str | None:
    try:
        return read_binding(MASTER_STATE_FILE)["thread_id"]
    except FileNotFoundError:
        return None
    except (OSError, ValueError):
        raise Problem("无法读取本机主对话绑定，请检查本机数据。") from None


async def inspect_codex(thread: str | None, *, startup=False, check_mcp=False, require_idle=False) -> None:
    from codex_hub import CodexDaemonConnection, DEFAULT_DAEMON_SOCK
    from register_mcp import SERVICES, _server_cfg, registration_matches

    # Discovery can start the Codex daemon. Only do that at service startup.
    path = None if startup else Path(os.getenv("JARVIS_CODEX_SOCK", DEFAULT_DAEMON_SOCK))
    conn = CodexDaemonConnection(socket_path=path, client_name="jarvis_check")
    try:
        try:
            account = await conn.call("account/read", {"refreshToken": False}, timeout=8)
        except Exception:
            raise Problem("无法连接 Codex，请打开本机 Codex 并检查共享控制服务。") from None
        if not account.get("account") and account.get("requiresOpenaiAuth") is not False:
            raise Problem("请先在本机登录 Codex。")
        if thread:
            try:
                result = await conn.call("thread/read", {"threadId": thread, "includeTurns": False}, timeout=10)
                found = result.get("thread") or result
            except Exception:
                raise Problem("Codex 无法读取本机主对话，请检查账号及会话可用性。未创建替代对话。") from None
            if found.get("id") != thread or found.get("archived"):
                raise Problem("本机主对话不匹配或已归档，未切换对话。")
            if found.get("cwd") and not Path(found["cwd"]).is_dir():
                raise Problem("本机主对话的工作目录不可用，请先恢复该目录。")
            if require_idle:
                status = found.get("status")
                kind = status.get("type") if isinstance(status, dict) else None
                if kind == "active":
                    raise Busy("Codex 主对话正在执行任务或等待确认，请空闲后再试。")
                if kind not in ("idle", "notLoaded"):
                    raise Problem("无法确认 Codex 主对话空闲，请检查执行任务和待确认操作。")
        if check_mcp:
            config = await conn.call("config/read", {"includeLayers": False}, timeout=8)
            servers = config["config"].get("mcp_servers") or {}
            for service, script in SERVICES.items():
                expected = _server_cfg(sys.executable, script, service)
                actual = servers.get(service.name) or {}
                if not registration_matches(actual, expected):
                    raise Problem("眼镜 MCP 尚未注册或配置过期，请执行 jarvis restart。")
    finally:
        await conn.close()


def installed() -> bool:
    if not AGENT.exists() and not AGENT.is_symlink():
        return False
    if AGENT.is_symlink():
        raise Problem("登录项是链接，未修改。")
    saved = plistlib.loads(AGENT.read_bytes())
    if saved.get("Label") != LABEL or saved.get("EnvironmentVariables", {}).get("JARVIS_AGENT") != "1":
        raise Problem("存在同名的其他登录项，请先核对。")
    return True


def launchctl(*args: str) -> str:
    result = subprocess.run(["launchctl", *args], capture_output=True, timeout=15)
    if result.returncode:
        raise Problem(tr("launchctl {command} 失败，请在当前用户已登录的 Mac 会话中检查后台项目权限。", command=args[0]))
    return result.stdout.decode(errors="replace")


def job() -> str | None:
    for line in launchctl("list").splitlines():
        fields = line.split()
        if fields[-1:] == [LABEL]:
            return fields[0]
    return None


def loaded() -> bool:
    return job() not in (None, "-")


def agent_config() -> dict:
    # Do not copy the caller's environment (especially credentials) to the plist.
    env = {
        "HOME": str(HOME), "JARVIS_MANUAL_START": "1", "JARVIS_PORT": str(PORT),
        "PATH": f"{HOME}/.local/bin:/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin",
        "PYTHONNOUSERSITE": "1", "PYTHONDONTWRITEBYTECODE": "1",
    }
    for key in ("JARVIS_APP_SUPPORT", "JARVIS_SECRETS_DIR", "JARVIS_MODELS_HOME",
                "JARVIS_CODEX_SOCK", "JARVIS_CODEX_BIN", "JARVIS_BIND", "JARVIS_VOICE", "JARVIS_TTS_MODE"):
        if key in os.environ:
            env[key] = os.environ[key]
    return {
        "Label": LABEL,
        "ProgramArguments": [sys.executable, "-u", str(HERE / "manage.py"), "_serve"],
        "WorkingDirectory": str(HERE),
        "EnvironmentVariables": env,
        # Loading this job alone must never take ownership.
        "RunAtLoad": False, "KeepAlive": False,
        "StandardOutPath": str(LOGS / "jarvisd.log"),
        "StandardErrorPath": str(LOGS / "jarvisd-error.log"),
        "Umask": 0o077,
    }


def write_agent(path: Path, content: bytes) -> None:
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=path.parent) as tmp:
        file = Path(tmp) / "agent.plist"
        file.write_bytes(content)
        file.chmod(0o600)
        file.replace(path)


async def monitor(session, server, group=None) -> None:
    while not server.should_exit:
        await asyncio.sleep(hosts.POLL)
        try:
            if not session.valid():
                break
            if group:
                await group.refresh()
                if not session.valid():
                    break
            pending = await asyncio.to_thread(session.renew)
            if not pending:
                continue
            # Fence the bridge even during a turn. Never send an interrupt to Codex.
            current = await asyncio.to_thread(session.call, "check")
            if current["pending"] == pending:
                break
        except HostError:
            # A missed heartbeat never extends the local deadline.
            if not session.valid():
                break
        except Exception:
            break
    session.closed = True
    server.should_exit = True


def local_mac_name(net: handoff.Network | None) -> str:
    """Use the same display name on the phone and in jarvis status, without a DNS lookup."""
    if net and (name := net.names.get(net.address)):
        return name
    name = os.uname().nodename.removesuffix(".local").strip()
    return name[:63] if name.isprintable() and name.lower() != "localhost" else ""


async def run_bridge(session) -> None:
    revision = maintenance.revision()
    import jarvisd
    import uvicorn
    from codex_hub import CodexHub
    from register_mcp import setup_codex_integration
    thread = binding()
    await asyncio.to_thread(session.renew)
    await inspect_codex(thread, startup=True, require_idle=True)
    await asyncio.to_thread(session.renew)
    token = jarvisd.load_or_create_token()
    result = await asyncio.wait_for(setup_codex_integration(session), timeout=60)
    thread = result["master_thread"]["thread_id"]
    await asyncio.to_thread(session.renew)
    state = jarvisd.JarvisHubState(token=token, codex=CodexHub(), session=session)
    if state.codex.master_thread_id != thread:
        raise Problem("主对话绑定发生变化，未启动桥接。")
    state.codex.conn.admission = session.admit
    config = uvicorn.Config(jarvisd.create_app(state, speaker_dir=APP_SUPPORT / "xiaoai"), host=os.getenv("JARVIS_BIND", "0.0.0.0"),
                            port=PORT, log_level="warning", access_log=False,
                            proxy_headers=False, ws_max_size=16 * 1024 * 1024)

    def retire():
        session.closed = True
        server.should_exit = True

    # Reserve the HTTP port before displacing any other independently installed Mac.
    with config.bind_socket() as listener, ipv6_listener.bridge_server(config, state, ipv6_listener.read()) as server:
        try:
            async with handoff.coordinate(retire) as group:
                if session.resume == "tailnet" and not group:
                    raise HostError("Tailscale 连接已断开，更新后未重新上线。")
                took_over = await group.claim(takeover=not session.resume) if group else False
                state.mac_name = lambda: local_mac_name(group.local if group else None)
                if group:
                    state.phone_discovery = lambda ip: not group.closed and ip in group.local.phones
                if not session.valid():
                    raise HostError("接管期间上线许可已失效，请重试。")
                hosts.report_start(session, takeover=took_over, coordinated=bool(group), revision=revision)
                watcher = asyncio.create_task(monitor(session, server, group))
                try:
                    await server.serve(sockets=[listener])
                finally:
                    watcher.cancel()
                    with contextlib.suppress(asyncio.CancelledError):
                        await watcher
        except HostError as exc:
            hosts.report_start(session, failure=str(exc))
            raise


def serve() -> None:
    with hosts.service_lock():
        session = hosts.consume_start()
        try:
            check_environment()
            asyncio.run(run_bridge(session))
        finally:
            # Never acknowledge handoff until the listener and all clients have exited.
            session.release()


def api(route: str) -> dict:
    headers = {}
    if route == "status":
        headers["Authorization"] = "Bearer " + TOKEN_FILE.read_text().strip()
    conn = http.client.HTTPConnection("127.0.0.1", PORT, timeout=2)
    try:
        conn.request("GET", "/api/v1/" + route, headers=headers)
        response = conn.getresponse()
        if response.status != 200:
            raise Problem("桥接接口不可用，请检查端口和本机令牌。")
        return json.loads(response.read())
    finally:
        conn.close()


def health() -> dict:
    try:
        report = api("health")
        if report.get("service") != "jarvisd" or report.get("ok") is not True:
            raise Problem("端口上的服务不是可用的 Jarvis 桥接。")
        state = api("status")
        if state.get("ok") is not True:
            raise Problem("无法确认桥接服务状态。")
        return state
    except (OSError, ValueError, http.client.HTTPException):
        raise Problem("桥接尚未就绪，请检查服务、端口和本机令牌。") from None


def ready() -> dict:
    state = health()
    current = (state.get("masterThread") or {}).get("threadId")
    if not current or current != binding():
        raise Problem("桥接与本机主对话绑定不一致。")
    return state


def check_tools():
    from mcp_check import live
    try:
        asyncio.run(live())
    except Exception:
        raise Problem("眼镜 MCP 自检失败，未确认桥接可用。请检查 Codex 和连接状态。") from None


def wait_ready() -> dict:
    deadline = time.monotonic() + 35
    while True:
        failure = hosts.start_report().get("failure")
        if failure:
            raise Problem(failure)
        try:
            state = ready()
        except Problem:
            if time.monotonic() >= deadline:
                raise Problem("服务已加载，仍在等待就绪。请用 jarvis doctor 检查，启动失败后请手动重试。")
            time.sleep(1)
            continue
        check_tools()
        return state


def usb_reverse(enable: bool) -> None:
    if os.getenv("JARVIS_SKIP_USB_REVERSE") == "1" or not shutil.which("adb"):
        return
    action = [] if enable else ["--remove"]
    ports = [f"tcp:{PORT}"] * (2 if enable else 1)
    with contextlib.suppress(OSError, subprocess.TimeoutExpired):
        subprocess.run(["adb", "-d", "reverse", *action, *ports], capture_output=True, timeout=5)


def check_idle(state: dict) -> None:
    if state.get("phase") not in {"idle", "starting", "listening", "recording", "thinking", "speaking"}:
        raise Problem("无法核实桥接状态，未重启。请执行 jarvis doctor。")
    if not all(isinstance(state.get(key), bool) for key in ("awaitingVoiceAnswer", "pendingWork")):
        raise Problem("桥接未报告完整任务状态，未重启。请执行 jarvis doctor。")
    if state["phase"] != "idle" or state["awaitingVoiceAnswer"] or state["pendingWork"]:
        raise Busy("正在对话、传输或等待确认，请空闲后再试。")


def stop(*, restarting: bool = False, update_pid: str = "") -> None:
    if not update_pid and not loaded():
        if job() is not None:
            launchctl("bootout", f"{DOMAIN}/{LABEL}")
        hosts.finish_stop()
        return
    try:
        state = health()
    except Problem:
        if restarting:
            raise Problem("无法核实旧服务是否空闲，未重启。请先执行 jarvis doctor。") from None
        # A failed startup has no HTTP server. An explicit stop must still work.
        state = None
    if update_pid:
        check_idle(state)
        if job() != update_pid:
            raise Problem("本机服务已变化，未自动重启。")
    elif state and (state.get("phase") != "idle" or state.get("awaitingVoiceAnswer") or state.get("pendingWork")):
        raise Problem("正在对话或等待确认，请空闲后再试。")
    launchctl("bootout", f"{DOMAIN}/{LABEL}")
    for _ in range(50):
        if not loaded():
            usb_reverse(False)
            hosts.finish_stop()
            return
        time.sleep(0.1)
    raise Problem("旧进程尚未退出，未启动第二个服务。")


def show_phone_address(state: dict) -> None:
    # Use the running bridge's network snapshot. Keep private addresses out of redirected logs.
    if not sys.stdout.isatty():
        return
    endpoints = state.get("endpoints") or {}
    if endpoints.get("ipv6Url"):
        ui.note(tr("IPv6 直连  ") + endpoints["ipv6Url"])
    for key, label in (("macTailscaleIp", "Tailscale"), ("macLanIp", tr("局域网"))):
        try:
            ip = ipaddress.IPv4Address(endpoints.get(key))
        except ValueError:
            continue
        if not ip.is_loopback and not ip.is_unspecified:
            print("\n  " + ui.paint(tr("手机连接"), "1") + f"  ·  {label}")
            print("  " + ui.paint(f"http://{ip}:{PORT}", "1;36"))
            if key == "macTailscaleIp" and PORT == 18768:
                ui.note(tr("手机登录同一 Tailscale 账号即可自动连接。"))
            else:
                ui.note(tr("在手机「Mac 连接 → 高级网络设置」中填写直连地址和访问令牌。"))
            return
    if not endpoints.get("ipv6Url"):
        ui.note(tr("连接 Tailscale 或局域网后，用 jarvis addresses 查看地址。"))


def start(action: str) -> None:
    if not os.getenv("JARVIS_SETUP_TITLE"):
        ui.title(tr("启动") if action == "start" else tr("重启"))
    with ui.progress(tr("检查本机环境和 Codex 连接")):
        check_environment()
        endpoint = ipv6_listener.read()
        if endpoint:
            endpoint.tls()
        thread = binding()
        running = loaded()
        if not running or action != "start":
            asyncio.run(inspect_codex(thread, startup=not running, require_idle=True))
    if running and action == "start":
        state = ready()
        check_tools()
        if not (RUNTIME / "session.json").exists():
            raise Problem("旧版桥接正在运行，请先在空闲时停止并完成主机登记。")
        report = hosts.start_report()
        takeover = False
        if report.get("coordinated"):
            with ui.progress(tr("确认其他 Mac 已下线")):
                takeover = asyncio.run(handoff.reassert())
                state = ready()
        if "coordinated" not in report:
            ui.note(tr("运行中的旧版桥接尚未启用自动接管，空闲时请用 jarvis restart。"))
        elif not report["coordinated"]:
            ui.note(tr("本机启动时未连接 Tailscale。连接后用 jarvis restart 启用自动接管。"))
        ui.done(tr("本机已接管 Jarvis，其他主机已下线") if takeover else tr("本机已上线"))
        show_phone_address(state)
        return
    ui.done(tr("Codex 已连接"))
    if not running and action == "start":
        hosts.enroll_on_start()
    hosts.request("list")
    legacy = installed()
    if running:
        stop(restarting=True)
    elif job() is not None:
        launchctl("bootout", f"{DOMAIN}/{LABEL}")
    launch(legacy)


def launch(legacy: bool, *, resume: str = "", interpreter=None) -> None:
    if legacy:
        AGENT.unlink()
    LOGS.mkdir(parents=True, mode=0o700, exist_ok=True)
    path = RUNTIME / "session.plist"
    config = agent_config()
    if interpreter:
        config["ProgramArguments"][0] = str(interpreter)
    write_agent(path, plistlib.dumps(config))
    session = hosts.prepare_start(resume=resume)
    try:
        with ui.progress(tr("启动桥接")):
            launchctl("bootstrap", DOMAIN, str(path))
            launchctl("kickstart", f"{DOMAIN}/{LABEL}")
    except Exception:
        session.release()
        raise
    with ui.progress(tr("等待桥接就绪")):
        state = wait_ready()
        usb_reverse(True)
    report = hosts.start_report()
    if report["session"] != session.session:
        raise Problem("启动期间上线状态已变化，请查看 jarvis status。")
    if session.takeover or report.get("takeover"):
        ui.done(tr("本机已接管 Jarvis，其他主机已下线"))
    else:
        ui.done(tr("Jarvis 已在本机上线"))
    if report.get("coordinated") is False:
        ui.note(tr("未连接 Tailscale，无法自动切换其他独立安装的 Mac。"))
    show_phone_address(state)


def service_to_update(pid: str, revision: str) -> dict | None:
    if job() != pid:
        ui.note(tr("原服务已下线或已被替换，跳过自动重启。"))
        return None
    report = hosts.start_report()
    if report.get("revision") == revision:
        check_tools()
        ui.done(tr("桥接已运行最新版本，无需重启。"))
        return None
    return report


def apply_update(pid: str, revision: str) -> None:
    """Run in the updated interpreter. Leave the management lock free between checks."""
    check_environment()
    waiting = False
    while True:
        try:
            with exclusive():
                report = service_to_update(pid, revision)
                if report is None:
                    return
                check_idle(ready())
                if maintenance.revision() != revision:
                    raise Problem("等待期间代码已变化，未重启。请重新执行 jarvis update。")
                if hosts.Session(report["session"]).call("check")["pending"]:
                    ui.note(tr("其他主机正在接管，跳过自动重启。"))
                    return
                resume = "tailnet" if report.get("coordinated") else "local"
                if resume == "tailnet" and not handoff.network():
                    raise Problem("无法确认 Tailscale 连接，未重启。请恢复连接后重新执行 jarvis update。")
                legacy = installed()
                asyncio.run(inspect_codex(binding(), require_idle=True))
                stop(restarting=True, update_pid=pid)
                try:
                    launch(legacy, resume=resume)
                    if hosts.start_report().get("revision") != revision:
                        raise Problem("无法确认桥接已加载新版，请执行 jarvis doctor。")
                except (Problem, HostError) as failure:
                    previous = os.getenv("JARVIS_PREVIOUS_REVISION")
                    if not previous or previous != report.get("revision") or previous == revision:
                        raise
                    if loaded():
                        check_idle(ready())
                        asyncio.run(inspect_codex(binding(), require_idle=True))
                        stop(restarting=True)
                    elif job() is not None:
                        launchctl("bootout", f"{DOMAIN}/{LABEL}")
                    python = maintenance.restore_update(previous, revision)
                    launch(False, resume=resume, interpreter=python)
                    if hosts.start_report().get("revision") != previous:
                        raise Problem("旧版启动后未通过版本核对。") from failure
                    raise Problem("新版未通过启动验收，已恢复原版本。") from failure
                ui.done(tr("更新完成，桥接已运行新版  {revision}", revision=revision[:7]))
                return
        except Busy:
            if not waiting:
                ui.step(tr("等待桥接和 Codex 空闲，随后自动重启。按 Ctrl+C 可取消等待。"))
                waiting = True
            time.sleep(2)


def update_command() -> None:
    with exclusive():
        pid = job()
        previous = maintenance.revision()
        revision = maintenance.update()
        if pid in (None, "-"):
            ui.note(tr("服务保持离线。下次 jarvis start 将使用新版。"))
            return
        if service_to_update(pid, revision) is None:
            return
    # The dependency lock and Python modules may have changed. Re-enter through the new
    # bootstrap after releasing management.lock, without exporting session secrets.
    script = str(maintenance.SCRIPT)
    try:
        os.environ["JARVIS_PREVIOUS_REVISION"] = previous
        os.execv(script, [script, "_apply_update", pid, revision])
    finally:
        os.environ.pop("JARVIS_PREVIOUS_REVISION", None)


async def peer_status(net: handoff.Network) -> dict[str, str]:
    """Query only the existing anonymous health endpoint. Never contact the takeover port."""
    if not net.peers:
        return {}
    try:
        import aiohttp
    except ImportError:  # Offline CLI can still run under the system Python.
        return dict.fromkeys(net.peers, "未确认")

    async def check(ip: str) -> str:
        try:
            async with client.get(f"http://{ip}:{PORT}/api/v1/health", allow_redirects=False) as response:
                if response.status != 200 or not 0 < (response.content_length or 0) <= 4096:
                    return "未确认"
                data = json.loads(await response.read())
                if isinstance(data, dict) and data.get("service") == "jarvisd" and data.get("ok") is True:
                    return "在线"
        except aiohttp.ClientConnectorError as exc:
            if isinstance(exc.os_error, ConnectionRefusedError):
                return "未监听"
        except (aiohttp.ClientError, OSError, asyncio.TimeoutError, ValueError, RecursionError):
            pass
        return "未确认"

    connector = aiohttp.TCPConnector(local_addr=(net.address, 0), limit=12)
    async with aiohttp.ClientSession(connector=connector, timeout=aiohttp.ClientTimeout(total=2),
                                     auto_decompress=False, cookie_jar=aiohttp.DummyCookieJar()) as client:
        peers = sorted(net.peers)
        return dict(zip(peers, await asyncio.gather(*(check(ip) for ip in peers))))


def status(*, require_local=False) -> None:
    ui.title(tr("运行状态"))
    if installed():
        ui.note(tr("发现旧登录项，请用 jarvis disable 清理。"))
    registered = (hosts.ROOT / "host.json").exists()
    try:
        net = handoff.network()
    except HostError as exc:
        ui.note(tr(str(exc)))
        net = None
    peers = asyncio.run(peer_status(net)) if net else {}
    running = loaded()
    state = None
    problem = None
    if running:
        try:
            state = ready()
        except Problem as exc:
            problem = exc

    local = local_mac_name(net)
    if running:
        role = tr("在线") if state else tr("未就绪")
    else:
        role = tr("备用") if registered else tr("未登记")
    ui.note(tr("{name}  ·  {role}（本机）", name=local or tr("此 Mac"), role=role))
    for index, (ip, result) in enumerate(peers.items(), 1):
        name = net.names.get(ip) or tr("未命名 Mac {index}", index=index)
        ui.note(tr("{name}  ·  {result}（远程）", name=name, result=tr(result)))
    if not net:
        ui.note(tr("未能通过 Tailscale 核实其他 Mac。"))
    elif "未确认" in peers.values():
        ui.note(tr("部分 Mac 的桥接状态未确认，请检查网络和服务端口。"))
    count = int(state is not None) + sum(result == "在线" for result in peers.values())
    if count > 1:
        ui.error(tr("检测到多台 Mac 的桥接同时在线，请核对主机。"))
    if registered:
        try:
            hosts.show(shared_only=True)
        except HostError as exc:
            ui.note(tr("登记状态未确认。{error}", error=tr(str(exc))))
            if require_local:
                raise
    if problem:
        raise problem
    if not state:
        if count and not require_local:
            ui.done(tr("远程桥接在线，本机桥接未启动。"))
            return
        raise Problem("本机桥接未启动。")
    device = state["device"]
    ui.done(tr("桥接在线  ·  已绑定本机主对话"))
    phase = {"idle": tr("空闲"), "listening": tr("正在听"), "thinking": tr("思考中"), "speaking": tr("朗读中")}
    ui.note(tr("状态  ") + phase.get(state["phase"], tr("处理中")))
    phone = tr("已连接") if device.get("phoneConnected") else tr("未连接")
    glasses = tr("已连接") if device.get("glassesConnected") else tr("未连接")
    ui.note(tr("手机 {phone}    眼镜 {glasses}", phone=phone, glasses=glasses))
    show_phone_address(state)


def addresses() -> None:
    from jarvisd import detect_mac_endpoints
    for kind, url in detect_mac_endpoints(PORT).items():
        if kind.endswith("Url") and url:
            print(kind, url)


async def list_tools() -> None:
    from register_mcp import SERVICES
    for service in SERVICES:
        names = sorted(tool.name for tool in await service.mcp.list_tools())
        if names != sorted(service.tools):
            raise Problem("本地工具与 MCP 注册表不一致。")
        print(service.name, len(names))
        for name in names:
            print(name, service.tools[name]["approval_mode"])


def doctor() -> bool:
    ok = True
    try:
        check_environment()
        print(tr("Python 依赖正常"))
        thread = binding()
        asyncio.run(inspect_codex(thread, check_mcp=True))
        print(tr("Codex 可连接，眼镜 MCP 配置匹配"))
        if loaded():
            check_tools()
        if thread:
            print(tr("本机主对话可读取"))
        else:
            raise Problem("尚无本机主对话，请执行 jarvis start 手动上线。")
    except (Problem, HostError) as exc:
        print(tr(str(exc)))
        ok = False
    try:
        status(require_local=True)
    except (Problem, HostError) as exc:
        print(tr(str(exc)))
        ok = False
    try:
        print("Tailscale", tr("已运行，已核实本机账号") if handoff.network() else tr("未检测到在线状态，可使用局域网"))
    except HostError as exc:
        print(tr(str(exc)))
        ok = False
    if not any(MODELS_HOME.glob("sherpa-onnx-sense-voice-*/model.int8.onnx")):
        print(tr("未找到可选的离线转写模型。"))
    return ok


def transfer(action: str, folder: Path) -> None:
    if action == "verify":
        count = len(verify(folder)["files"])
    else:
        if loaded():
            raise Problem("请先在空闲时执行 jarvis stop，避免迁移期间继续写入数据。")
        if action == "backup":
            count = backup(APP_SUPPORT, folder, LEGACY_PREFS)
        else:
            check_environment()
            count = restore(folder, APP_SUPPORT)
    print(tr("{action} 完成，已校验 {count} 个文件。", action=action, count=count))


@contextlib.contextmanager
def exclusive():
    if RUNTIME.is_symlink() or (RUNTIME / "management.lock").is_symlink():
        raise Problem("管理目录或锁文件是链接，请先核对 JarvisServer 目录。")
    RUNTIME.mkdir(parents=True, mode=0o700, exist_ok=True)
    with (RUNTIME / "management.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise Problem("已有管理操作进行中，请稍后再试。") from None
        yield


def stop_for_uninstall() -> None:
    legacy = installed()
    if loaded():
        state = ready()
        if state.get("phase") != "idle" or state.get("pendingWork") or state.get("awaitingVoiceAnswer"):
            raise Problem("桥接仍有任务，未卸载。请空闲后重试。")
        asyncio.run(inspect_codex(binding(), require_idle=True))
    stop(restarting=True)
    if legacy:
        AGENT.unlink()


def maintenance_command(action: str) -> int:
    parser = CommandParser(prog=f"jarvis {action}", allow_abbrev=False)
    if action == "uninstall":
        mode = parser.add_mutually_exclusive_group()
        mode.add_argument("--keep-data", action="store_true", help=tr("保留数据并卸载"))
        mode.add_argument("--purge", action="store_true", help=tr("删除默认目录中的 Jarvis 数据"))
        parser.add_argument("--yes", action="store_true", help=tr("与 --purge 一起使用，跳过删除确认"))
    args = parser.parse_args(sys.argv[2:])
    if action == "update":
        update_command()
    else:
        if args.yes and not args.purge:
            parser.error(tr("--yes 仅适用于 --purge"))
        purge = maintenance.choose_uninstall(keep=args.keep_data, purge=args.purge, yes=args.yes)
        with exclusive():
            maintenance.uninstall(purge, stop_for_uninstall)
    return 0


def ipv6_command(args: list[str]) -> None:
    parser = CommandParser(prog="jarvis ipv6", description=tr("配置独立的 IPv6 HTTPS 和 WSS 入口。"))
    sub = parser.add_subparsers(dest="operation")
    enable = sub.add_parser("enable", help=tr("配置加密直连，下一次启动生效"))
    enable.add_argument("--host", required=True, help=tr("证书覆盖的域名或 IPv6 地址"))
    enable.add_argument("--port", type=int, default=ipv6_listener.DEFAULT_PORT)
    enable.add_argument("--cert", required=True, help=tr("PEM 格式完整证书链的路径"))
    enable.add_argument("--key", required=True, help=tr("PEM 私钥文件的路径"))
    sub.add_parser("disable", help=tr("下次启动时关闭独立监听"))
    sub.add_parser("status", help=tr("查看配置和当前监听状态"))
    options = parser.parse_args(args)
    if options.operation in ("enable", "disable"):
        with exclusive():
            endpoint = None
            if options.operation == "enable":
                endpoint = ipv6_listener.Endpoint.parse(options.host, options.port, options.cert, options.key)
            ipv6_listener.save(endpoint)
        ui.done(tr("已保存 IPv6 配置") if endpoint else tr("已清除 IPv6 配置"))
        ui.note(tr("仅下次启动生效。正在运行时请在空闲时执行 jarvis restart。"))
    else:
        endpoint = ipv6_listener.read()
        if endpoint:
            endpoint.tls()
        ui.note(tr("已配置 IPv6") if endpoint else tr("未配置 IPv6"))
        active = (api("status").get("endpoints") or {}).get("ipv6Url") if loaded() else None
        ui.note(tr("当前 IPv6 监听已开启") if active else tr("当前 IPv6 监听未开启"))
        if sys.stdout.isatty() and active:
            ui.note(tr("当前连接地址  ") + active)
    if sys.stdout.isatty() and endpoint:
        ui.note(tr("配置地址  ") + endpoint.url)


def main() -> int:
    if not 1 <= PORT <= 65535:
        raise Problem("JARVIS_PORT 必须为 1 到 65535 的整数。")
    if sys.argv[1:] == ["_registry"]:
        hosts.registry_rpc()
        return 0
    if sys.argv[1:] == ["_serve"] and os.getenv("JARVIS_MANUAL_START") == "1":
        serve()
        return 0
    if len(sys.argv) == 4 and sys.argv[1] == "_apply_update" and sys.argv[2].isdigit():
        apply_update(sys.argv[2], sys.argv[3])
        return 0
    if len(sys.argv) > 1 and sys.argv[1] in ("update", "uninstall"):
        return maintenance_command(sys.argv[1])
    if sys.argv[1:2] == ["ipv6"]:
        ipv6_command(sys.argv[2:])
        return 0
    if sys.argv[1:2] == ["hosts"]:
        parser = CommandParser(prog="jarvis hosts", description=tr("查看登记主机，初始化登记中心或通过 SSH 加入。"))
        sub = parser.add_subparsers(dest="operation")
        sub.add_parser("init", help=tr("在固定 Mac 上创建唯一登记中心")).add_argument("name")
        join = sub.add_parser("join", help=tr("加入已有登记中心"))
        join.add_argument("ssh_alias")
        join.add_argument("name")
        options = parser.parse_args(sys.argv[2:])
        if options.operation:
            with exclusive():
                if options.operation == "join" and not options.ssh_alias:
                    raise Problem("请提供固定 Mac 的 SSH 别名。")
                hosts.enroll(options.name, getattr(options, "ssh_alias", ""))
        hosts.show()
        return 0
    if sys.argv[1:] in (["help"], ["--help"], ["-h"], ["help", "--all"]):
        ui.title(tr("命令"))
        for cmd, detail in (("start", tr("本机上线，其他主机下线")),
                            ("stop", tr("下线，保留本机数据")),
                            ("status", tr("查看在线 Mac 与本机设备状态")),
                            ("update", tr("更新版本，在线时等空闲后自动重启")),
                            ("uninstall", tr("卸载并选择是否保留数据"))):
            if ui.width() >= 19 + ui.cells(detail):
                print("  " + ui.paint(f"jarvis {cmd}".ljust(19), "1;36") + detail)
            else:
                print("  " + ui.paint(f"jarvis {cmd}", "1;36"))
                ui.note(detail)
        if "--all" not in sys.argv:
            print()
            ui.note(tr("更多命令  jarvis help --all"))
            return 0
        print(tr("""
维护与排查
  restart       空闲时重启        doctor        检查环境和连接
  addresses     列出连接地址      logs          查看服务日志
  hosts         查看主机，登记选项见 jarvis hosts --help
  ipv6          查看或配置 IPv6 直连，详见 jarvis ipv6 --help
  disable       下线并清理旧登录项
  backup 目录   备份资料          verify 目录   校验备份
  restore 目录  恢复到空目录
  install       准备运行环境并注册命令，保留离线状态
  register      仅注册命令        test / tools  测试服务或检查工具
  promote / demote  兼容旧脚本，分别等同 start / stop"""))
        return 0
    parser = CommandParser(prog="jarvis", usage=tr("jarvis [命令]"),
                           epilog=tr("查看全部命令请用 jarvis help --all。"))
    parser.add_argument("action", nargs="?", metavar=tr("命令名称"), help=argparse.SUPPRESS, default="status", choices=(
        "hosts", "promote", "demote", "start", "stop", "restart", "disable", "status", "doctor",
        "addresses", "tools", "logs", "backup", "verify", "restore", "help"))
    parser.add_argument("path", nargs="?", type=Path, help=argparse.SUPPRESS)
    args = parser.parse_args()
    op = {"promote": "start", "demote": "stop"}.get(args.action, args.action)
    if (op in {"backup", "verify", "restore"}) != (args.path is not None):
        parser.error(tr("backup、verify 和 restore 需要指定目录。"))
    if op == "help":
        parser.error(tr("请使用 jarvis help 或 jarvis help --all。"))
    elif op == "status":
        status()
    elif op == "doctor":
        return 0 if doctor() else 1
    elif op == "addresses":
        addresses()
    elif op == "tools":
        asyncio.run(list_tools())
    elif op == "logs":
        base = LOGS if LOGS.is_dir() else HOME / "Library/Caches/jarvis-build/p1"
        os.execlp("tail", "tail", "-n", "50", "-f", str(base / "jarvisd.log"), str(base / "jarvisd-error.log"))
    elif op == "verify":
        transfer(op, args.path)
    else:
        with exclusive():
            if op in {"start", "restart"}:
                start(op)
            elif op in {"backup", "restore"}:
                transfer(op, args.path)
            else:
                remove = op == "disable" and installed()
                stop()
                if remove:
                    AGENT.unlink()
                ui.done(tr("Jarvis 已下线"))
    return 0


if __name__ == "__main__":
    os.umask(0o077)
    try:
        sys.exit(main())
    except (Problem, MigrationError, HostError, ipv6_listener.IPv6Error, maintenance.MaintenanceError, register_cli.Conflict) as exc:
        ui.error(tr(str(exc)))
    except KeyboardInterrupt:
        ui.error(tr("操作已中断。"))
    except Exception as exc:
        # Never print API payloads, private file names or a traceback in launchd logs.
        ui.error(tr("操作未完成（{kind}），请检查环境和数据格式。", kind=type(exc).__name__))
    sys.exit(1)
