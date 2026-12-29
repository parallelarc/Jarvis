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

import hosts
from hosts import HostError
from migration import MigrationError, backup, restore, verify
from runtime_paths import APP_SUPPORT, LEGACY_PREFS, MASTER_STATE_FILE, MODELS_HOME, REPO_ROOT, TOKEN_FILE, read_binding

HERE = Path(__file__).resolve().parent
HOME = Path.home()
LABEL = "com.parallelarc.jarvisd"
DOMAIN = f"gui/{os.getuid()}"
AGENT = HOME / "Library/LaunchAgents" / f"{LABEL}.plist"
RUNTIME = HOME / "Library/Application Support/JarvisServer"
LOGS = HOME / "Library/Logs/Jarvis"
try:
    PORT = int(os.getenv("JARVIS_PORT", "18768"))
except ValueError:
    PORT = 0


class Problem(Exception):
    """Actionable messages with no data from logs, credentials or service responses."""


def check_environment() -> None:
    if not 1 <= PORT <= 65535:
        raise Problem("请检查 JARVIS_PORT。")
    if os.environ.get("JARVIS_TOKEN"):
        raise Problem("常驻服务使用本机令牌文件，请取消 JARVIS_TOKEN 环境变量后重试。")
    for key in ("JARVIS_APP_SUPPORT", "JARVIS_SECRETS_DIR", "JARVIS_MODELS_HOME", "JARVIS_CODEX_SOCK"):
        if key in os.environ and not Path(os.environ[key]).is_absolute():
            raise Problem(f"{key} 必须是绝对路径。")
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
            if require_idle and (found.get("status") or {}).get("type") not in ("idle", "notLoaded"):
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
        raise Problem(f"launchctl {args[0]} 失败，请在当前用户已登录的 Mac 会话中检查后台项目权限。")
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
                "JARVIS_CODEX_SOCK", "JARVIS_BIND", "JARVIS_VOICE", "JARVIS_TTS_MODE"):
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


async def monitor(session, state, server) -> None:
    while not server.should_exit:
        await asyncio.sleep(hosts.POLL)
        try:
            if not session.valid():
                break
            pending = await asyncio.to_thread(session.renew)
            if not pending:
                continue
            if not state.busy():
                try:
                    await inspect_codex(state.codex.master_thread_id, require_idle=True)
                    current = await asyncio.to_thread(session.call, "check")
                    if current["pending"] != pending:
                        continue
                except Exception:
                    pass
                else:
                    # No awaits between the final idle check and closing admission.
                    if not state.busy():
                        break
            await asyncio.to_thread(session.call, "busy", pending=pending)
        except HostError:
            # A missed heartbeat never extends the local deadline.
            if not session.valid():
                break
        except Exception:
            break
    session.closed = True
    server.should_exit = True


async def run_bridge(session) -> None:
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
    config = uvicorn.Config(jarvisd.create_app(state), host=os.getenv("JARVIS_BIND", "0.0.0.0"),
                            port=PORT, log_level="warning", access_log=False,
                            proxy_headers=False, ws_max_size=16 * 1024 * 1024)
    server = uvicorn.Server(config)
    watcher = asyncio.create_task(monitor(session, state, server))
    try:
        await server.serve()
    finally:
        watcher.cancel()
        with contextlib.suppress(asyncio.CancelledError):
            await watcher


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


def wait_ready() -> dict:
    deadline = time.monotonic() + 35
    while True:
        try:
            return ready()
        except Problem:
            if time.monotonic() >= deadline:
                raise Problem("服务已加载，仍在等待就绪。请用 jarvis doctor 检查，启动失败后请手动重试。")
            time.sleep(1)


def usb_reverse(enable: bool) -> None:
    if os.getenv("JARVIS_SKIP_USB_REVERSE") == "1" or not shutil.which("adb"):
        return
    action = [] if enable else ["--remove"]
    ports = [f"tcp:{PORT}"] * (2 if enable else 1)
    with contextlib.suppress(OSError, subprocess.TimeoutExpired):
        subprocess.run(["adb", "-d", "reverse", *action, *ports], capture_output=True, timeout=5)


def stop(*, restarting: bool = False) -> None:
    if not loaded():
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
    if state and (state.get("phase") != "idle" or state.get("awaitingVoiceAnswer") or state.get("pendingWork")):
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
    for key, label in (("macTailscaleIp", "Tailscale"), ("macLanIp", "局域网")):
        try:
            ip = ipaddress.IPv4Address(endpoints.get(key))
        except ValueError:
            continue
        if not ip.is_loopback and not ip.is_unspecified:
            print(f"手机「Mac 服务地址」（{label}）  http://{ip}:{PORT}")
            return
    print("未找到手机可用的地址。连接 Tailscale 或局域网后，执行 jarvis addresses 查看。")


def start(action: str) -> None:
    check_environment()
    thread = binding()
    running = loaded()
    if running and action == "start":
        state = ready()
        if not (RUNTIME / "session.json").exists():
            raise Problem("旧版桥接正在运行，请先在空闲时停止并完成主机登记。")
        print("本机桥接已在运行。")
        show_phone_address(state)
        return
    asyncio.run(inspect_codex(thread, require_idle=True))
    if not running and action == "start":
        hosts.enroll_on_start()
    hosts.request("list")
    legacy = installed()
    if running:
        stop(restarting=True)
    elif job() is not None:
        launchctl("bootout", f"{DOMAIN}/{LABEL}")
    if legacy:
        AGENT.unlink()
    LOGS.mkdir(parents=True, mode=0o700, exist_ok=True)
    path = RUNTIME / "session.plist"
    write_agent(path, plistlib.dumps(agent_config()))
    session = hosts.prepare_start()
    try:
        launchctl("bootstrap", DOMAIN, str(path))
        launchctl("kickstart", f"{DOMAIN}/{LABEL}")
    except Exception:
        session.release()
        raise
    state = wait_ready()
    usb_reverse(True)
    print("Jarvis 已上线。")
    show_phone_address(state)


def status() -> None:
    print("发现旧登录项，请用 jarvis disable 清理。" if installed() else "启动方式：手动")
    if (hosts.ROOT / "host.json").exists():
        hosts.show()
    else:
        print("本机未登记。")
    if not loaded():
        raise Problem("桥接未启动，请执行 jarvis start。")
    state = ready()
    device = state["device"]
    print("桥接正常，主对话已绑定，当前状态", state["phase"])
    print("手机", "已连接" if device.get("phoneConnected") else "未连接",
          "  眼镜", "已连接" if device.get("glassesConnected") else "未连接")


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
        print("Python 依赖正常")
        thread = binding()
        asyncio.run(inspect_codex(thread, check_mcp=True))
        print("Codex 可连接，眼镜 MCP 配置匹配")
        if thread:
            print("本机主对话可读取")
        else:
            raise Problem("尚无本机主对话，请执行 jarvis start 手动上线。")
    except (Problem, HostError) as exc:
        print(exc)
        ok = False
    try:
        status()
    except (Problem, HostError) as exc:
        print(exc)
        ok = False
    cli = shutil.which("tailscale") or "/Applications/Tailscale.app/Contents/MacOS/Tailscale"
    online = False
    with contextlib.suppress(OSError, ValueError, subprocess.TimeoutExpired):
        ts = subprocess.run([cli, "status", "--json"], capture_output=True, timeout=5)
        online = ts.returncode == 0 and json.loads(ts.stdout).get("BackendState") == "Running"
    print("Tailscale", "已运行" if online else "未检测到在线状态，可使用局域网")
    if not any(MODELS_HOME.glob("sherpa-onnx-sense-voice-*/model.int8.onnx")):
        print("未找到可选的离线转写模型。")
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
    print(f"{action} 完成，已校验 {count} 个文件。")


@contextlib.contextmanager
def exclusive():
    RUNTIME.mkdir(parents=True, mode=0o700, exist_ok=True)
    with (RUNTIME / "management.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise Problem("已有管理操作进行中，请稍后再试。") from None
        yield


def main() -> int:
    if not 1 <= PORT <= 65535:
        raise Problem("JARVIS_PORT 必须为 1 到 65535 的整数。")
    if sys.argv[1:] == ["_registry"]:
        hosts.registry_rpc()
        return 0
    if sys.argv[1:] == ["_serve"] and os.getenv("JARVIS_MANUAL_START") == "1":
        serve()
        return 0
    if sys.argv[1:2] == ["hosts"]:
        parser = argparse.ArgumentParser(prog="jarvis hosts", description="查看登记主机，初始化登记中心或通过 SSH 加入。")
        sub = parser.add_subparsers(dest="operation")
        sub.add_parser("init", help="在固定 Mac 上创建唯一登记中心").add_argument("name")
        join = sub.add_parser("join", help="加入已有登记中心")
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
    help_text = """常用命令
  jarvis start    手动上线，首次引导登记，显示手机连接地址
  jarvis stop     下线并保留本机数据
  jarvis status   查看运行状态和设备连接（也可直接输入 jarvis）"""
    if sys.argv[1:] == ["help", "--all"]:
        print(help_text)
        print("""
维护与排查
  restart       空闲时重启        doctor        检查环境和连接
  addresses     列出连接地址      logs          查看服务日志
  hosts         查看主机，登记选项见 jarvis hosts --help
  disable       下线并清理旧登录项
  backup 目录   备份资料          verify 目录   校验备份
  restore 目录  恢复到空目录
  install       准备运行环境并注册命令，保留离线状态
  register      仅注册命令        test / tools  测试服务或检查工具
  promote / demote  兼容旧脚本，分别等同 start / stop""")
        return 0
    parser = argparse.ArgumentParser(prog="jarvis", usage="jarvis [命令]", description=help_text,
                                     formatter_class=argparse.RawDescriptionHelpFormatter,
                                     epilog="查看全部命令请用 jarvis help --all。")
    parser.add_argument("action", nargs="?", metavar="命令", help=argparse.SUPPRESS, default="status", choices=(
        "hosts", "promote", "demote", "start", "stop", "restart", "disable", "status", "doctor",
        "addresses", "tools", "logs", "backup", "verify", "restore", "help"))
    parser.add_argument("path", nargs="?", type=Path, help=argparse.SUPPRESS)
    args = parser.parse_args()
    op = {"promote": "start", "demote": "stop"}.get(args.action, args.action)
    if (op in {"backup", "verify", "restore"}) != (args.path is not None):
        parser.error("backup、verify 和 restore 需要指定目录。")
    if op == "help":
        parser.print_help()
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
                print("桥接已停止。")
    return 0


if __name__ == "__main__":
    os.umask(0o077)
    try:
        sys.exit(main())
    except (Problem, MigrationError, HostError) as exc:
        print(exc, file=sys.stderr)
    except Exception as exc:
        # Never print API payloads, private file names or a traceback in launchd logs.
        print(f"操作未完成（{type(exc).__name__}），请检查环境和数据格式。", file=sys.stderr)
    sys.exit(1)
