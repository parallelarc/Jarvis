#!/usr/bin/python3 -I
"""Operator command for an installed Linux bridge. No credentials in command lines or output."""
import contextlib
import fcntl
import io
import json
import os
from pathlib import Path
import pwd
import re
import shutil
import signal
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.request

ROOT = Path("/opt/jarvis")
MANAGER = ROOT / "manager"
VENV = ROOT / "venv"
if __name__ == "__main__" and sys.flags.isolated:
    sys.path.insert(0, str(MANAGER))
import runtime_setup
from cli_language import CommandParser, tr

BRIDGE = "jarvis-bridge.service"
SERVICE_USER = "jarvis"
SYSTEMCTL = "/usr/bin/systemctl"
COMMAND = "/usr/local/bin/jarvis"
HOME = Path("/var/lib/jarvis")
CURRENT = Path("/opt/jarvis/current")
RELEASES = Path("/opt/jarvis/releases")
ENV = Path("/etc/jarvis/jarvis.env")
CACHE = Path("/etc/jarvis/update/source.git")


def read_local(endpoint, *, authenticated=False):
    req = urllib.request.Request("http://127.0.0.1:18768/api/v1/" + endpoint)
    if authenticated:
        secret = (HOME / "secrets/jarvis.token").read_text().strip()
        req.add_header("Authorization", "Bearer " + secret)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with opener.open(req, timeout=3) as response:
        return json.load(response)


def route_label(state, sockets):
    if not state["device"].get("phoneConnected"):
        return "离线"
    direct = tailnet = False
    for line in sockets.splitlines():
        fields = line.split()
        if len(fields) < 4:
            continue
        local = fields[2]
        # A reset or missing radio link can leave a dead socket in ESTABLISHED.
        # The phone sends a heartbeat after five seconds of idle time.
        last_rx = next((f[8:] for f in fields[4:] if f.startswith("lastrcv:")), "")
        if last_rx.isdecimal() and int(last_rx) > 15_000:
            continue
        direct |= local.startswith("[") and local.endswith("]:18770")
        tailnet |= local.startswith("100.") and local.endswith(":18768")
    if not direct and not tailnet:
        return "近期未收到响应"
    if direct and tailnet:
        return "在线，正在核对线路"
    return "IPv6 加密直连" if direct else "Tailscale"


def active(unit):
    return subprocess.run([SYSTEMCTL, "is-active", "--quiet", unit]).returncode == 0


def run_as_service(action):
    return subprocess.run(["/usr/bin/sudo", "-n", "-H", "-u", SERVICE_USER, "--", COMMAND, action],
                          cwd="/", check=False).returncode


def code_mode_available():
    # A healthy app-server and a registered MCP do not prove that functions.exec can start.
    try:
        return subprocess.run(["/opt/jarvis/bin/codex-code-mode-host", "--help"], cwd=HOME,
                              stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                              stderr=subprocess.DEVNULL, timeout=5).returncode == 0
    except (OSError, subprocess.TimeoutExpired):
        return False


def status(action):
    running = active(BRIDGE)
    codex = active("jarvis-codex.service")
    if action == "version":
        print(read_local("health")["version"] if running else tr("桥接已停止，无法读取运行版本"))
        return 0 if running else 1
    if not running:
        print(tr("Jarvis 桥接已停止，可运行 jarvis start 上线。"))
        return 0 if action == "status" else 1
    if os.geteuid() != pwd.getpwnam(SERVICE_USER).pw_uid:
        return run_as_service(action)
    health = read_local("health")
    state = read_local("status", authenticated=True)
    if action == "_idle":
        return 0 if state.get("phase") == "idle" and state.get("pendingWork") is False else 1
    device = state.get("device") or {}
    sockets = subprocess.check_output(["/usr/bin/ss", "-HtnOi", "state", "established"], text=True, timeout=4)
    print(f"Jarvis  ·  {os.uname().nodename.split('.')[0]}  ·  {health['version']}")
    phase = {"idle": tr("空闲"), "recording": tr("收音中"), "thinking": tr("思考中"), "speaking": tr("播报中")}
    print(tr("桥接    "), tr("任务进行中") if state.get("pendingWork") else phase.get(state["phase"], tr("运行中")))
    print("Codex   ", tr("运行中") if codex else tr("已停止"))
    print(tr("手机    "), tr(route_label(state, sockets)))
    print(tr("眼镜上报 "), tr("已连接") if device.get("glassesConnected") and device.get("phoneConnected") else tr("未连接"))
    healthy = bool(health.get("ok") and state.get("ok") and codex)
    if action == "doctor":
        auth = subprocess.run(["/opt/jarvis/bin/codex", "login", "status"], cwd=HOME,
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=10).returncode == 0
        checks = {tr("Codex 登录"): auth, tr("工具执行器 codex-code-mode-host"): code_mode_available(),
                  tr("主对话绑定"): bool(state.get("masterThread", {}).get("threadId")),
                  tr("隧道过滤"): active("jarvis-filter.service")}
        if os.path.isfile(ENV.parent / "tls/address"):
            checks[tr("IPv6 入口")] = bool(state.get("endpoints", {}).get("ipv6Url"))
        for label, ok in checks.items():
            print(tr("{label}    {health}", label=label, health=tr("正常") if ok else tr("请检查")))
        healthy &= all(checks.values())
    else:
        print(tr("\n运行 jarvis --help 查看可用命令。"))
    return 0 if healthy else 1


def manage(action):
    if action in ("stop", "restart") and active(BRIDGE) and run_as_service("_idle") != 0:
        print(tr("桥接有任务或暂时无法核实空闲状态，请稍后重试。"), file=sys.stderr)
        return 1
    command = {"start": ["enable", "--now"], "stop": ["disable", "--now"], "restart": ["restart"]}[action]
    subprocess.run(["/usr/bin/sudo", "-n", "--", SYSTEMCTL, *command, BRIDGE], check=True, cwd="/")
    if action == "stop":
        print(tr("桥接已下线，登录和主对话已保留。"))
        return 0
    # The previous holder's lease can take up to 30 seconds to expire.
    for _ in range(60):
        try:
            if active(BRIDGE) and read_local("health").get("ok"):
                return status("status")
        except (OSError, ValueError):
            pass
        time.sleep(1)
    print(tr("桥接尚未就绪，请检查 systemctl status jarvis-bridge。"), file=sys.stderr)
    return 1


class UpdateError(Exception):
    """Safe to display without exposing command output, credentials or conversation data."""


def git(*args):
    env = {"PATH": "/usr/bin:/bin", "HOME": "/root", "GIT_TERMINAL_PROMPT": "0",
           "GIT_SSH_COMMAND": "/usr/bin/ssh -F /dev/null -o BatchMode=yes -o StrictHostKeyChecking=yes "
                              "-o UserKnownHostsFile=/etc/jarvis/update/known_hosts -o IdentitiesOnly=yes "
                              "-i /etc/jarvis/update/id_ed25519"}
    return subprocess.run(["/usr/bin/git", "--git-dir", str(CACHE), *args], env=env, cwd="/",
                          capture_output=True, stdin=subprocess.DEVNULL, check=True, timeout=180).stdout


def fetch_main(previous):
    try:
        source = git("remote", "get-url", "origin").decode().strip()
        if source == "https://github.com/parallelarc/Jarvis.git":
            uid = int(os.environ.get("SUDO_UID", os.getuid()))
            gh = ["/usr/bin/sudo", "-H", "-u", f"#{uid}", "--", "/usr/bin/gh", "auth"]
            if subprocess.run([*gh, "status", "--hostname", "github.com"], capture_output=True).returncode:
                subprocess.run([*gh, "login", "--hostname", "github.com", "--web", "--git-protocol", "https"],
                               check=True)
            helper = "!/usr/bin/sudo -H -u '#%d' -- /usr/bin/gh auth git-credential" % uid
            git("-c", "credential.helper=", "-c", "credential.helper=" + helper, "fetch", "--quiet",
                "--no-tags", "--no-recurse-submodules", "origin", "refs/heads/main")
        elif source == "git@github.com:parallelarc/Jarvis.git":
            git("fetch", "--quiet", "--no-tags", "--no-recurse-submodules", "origin", "refs/heads/main")
        else:
            raise UpdateError("更新来源无效，请检查 Jarvis 更新仓库。")
        revision = git("rev-parse", "--verify", "FETCH_HEAD^{commit}").decode().strip()
        if not re.fullmatch("[0-9a-f]{40}", revision):
            raise UpdateError("无法确认 main 提交。")
    except (OSError, subprocess.SubprocessError):
        raise UpdateError("获取 main 失败，请检查更新来源、网络和仓库读取权限。") from None
    if previous:
        if not re.fullmatch("[0-9a-f]{40}", previous):
            raise UpdateError("原版本提交记录无效。")
        try:
            git("merge-base", "--is-ancestor", previous, revision)
        except subprocess.CalledProcessError:
            raise UpdateError("main 无法从当前版本快进，已保留原版本。") from None
    return revision


def verify_live():
    # The Codex control socket resolves under the services' private /tmp mount.
    try:
        subprocess.run(["/usr/bin/systemd-run", "--quiet", "--wait", "--pipe", "--collect",
                        "--uid=jarvis", "--gid=jarvis", "-p", "BindPaths=/var/lib/jarvis/tmp:/tmp",
                        "-p", "ProtectHome=yes", "-p", "ProtectSystem=strict", "-p", "NoNewPrivileges=yes",
                        "-p", "RuntimeMaxSec=50", "/opt/jarvis/bin/jarvis-run", str(VENV / "bin/python"),
                        "-B", str(MANAGER / "mcp_check.py")], check=True, timeout=55,
                       stdin=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    except (OSError, subprocess.SubprocessError):
        raise UpdateError("无法通过 Codex 调用眼镜 MCP，未确认桥接就绪。") from None


def prepare_runtime(source, *, test=False):
    try:
        tools = runtime_setup.install_codex(ROOT)
        env = runtime_setup.prepare_python(ROOT, source, VENV)
    except (OSError, ValueError, subprocess.SubprocessError):
        raise UpdateError("运行环境准备失败，请检查网络、磁盘空间和依赖版本。") from None
    sandbox = ["/usr/bin/systemd-run", "--quiet", "--pipe", "--wait", "--collect",
               "-p", "DynamicUser=yes", "-p", "PrivateNetwork=yes", "-p", "ProtectHome=yes",
               "-p", "PrivateTmp=yes", "-p", "NoNewPrivileges=yes", "-p", "RuntimeMaxSec=300",
               "-E", "HOME=/tmp", "-E", "PATH=/opt/jarvis/bin:/usr/bin:/bin",
               "--working-directory", str(source), str(env / "bin/python"), "-B"]
    checks = [([str(MANAGER / "mcp_check.py"), str(tools / "codex")], tr("Codex 工具执行器自检"))]
    if test:
        tests = ["test_linux_bridge", "test_linux_cli", "test_ipv6_listener", "test_jarvis",
                 "test_media_upload", "test_portal_probe"]
        if (source / "test_runtime_setup.py").is_file():
            tests.append("test_runtime_setup")
        checks.append((["-m", "unittest", *tests], tr("桥接测试")))
    for args, label in checks:
        try:
            subprocess.run(sandbox + args, capture_output=True, stdin=subprocess.DEVNULL, check=True, timeout=320)
        except (OSError, subprocess.SubprocessError):
            raise UpdateError(tr("{label}失败，未切换版本。", label=label)) from None
    return env


@contextlib.contextmanager
def use_environment(env):
    """Keep systemd's interpreter path stable, including upgrades from a real venv directory."""
    if env == VENV:
        yield
        return
    with tempfile.TemporaryDirectory(dir=ROOT) as tmp:
        link = Path(tmp) / "next"
        link.symlink_to(env)
        backup = ROOT / ("previous-" + Path(tmp).name)
        if os.path.lexists(VENV):
            VENV.rename(backup)
        try:
            link.replace(VENV)
            yield
        except BaseException:
            if VENV.is_symlink():
                VENV.unlink()
            if os.path.lexists(backup):
                backup.replace(VENV)
            raise


def prepare_release(stage, revision):
    # Only unpack regular tracked files. Never execute repository code with administrator privileges.
    data = git("archive", "--format=tar", revision, "server/jarvis", ".githooks")
    with tarfile.open(fileobj=io.BytesIO(data)) as archive:
        if any(not (member.isfile() or member.isdir()) for member in archive):
            raise UpdateError("新版包含不受支持的文件类型。")
        archive.extractall(stage, filter="data")
    source = stage / "server/jarvis"
    if not (source / "linux_bridge.py").is_file():
        raise UpdateError("新版缺少 Linux 桥接入口。")
    stage.chmod(0o755)
    env = prepare_runtime(source, test=True)
    (stage / ".revision").write_text(revision + "\n")
    return env


def service_id():
    info = subprocess.check_output([SYSTEMCTL, "show", BRIDGE, "-p", "ActiveState", "-p", "InvocationID"],
                                   text=True, timeout=10)
    props = dict(line.split("=", 1) for line in info.splitlines())
    if props.get("ActiveState") == "inactive":
        return ""
    if props.get("ActiveState") != "active" or not props.get("InvocationID"):
        raise UpdateError("无法确认桥接运行状态，请稍后重试。")
    return props["InvocationID"]


def wait_idle(original):
    announced = False
    while True:
        current = service_id()
        if not current:
            return None
        if current != original:
            raise UpdateError("桥接进程已更换，请重新执行更新。")
        state = read_local("status", authenticated=True)
        thread = (state.get("masterThread") or {}).get("threadId")
        if not state.get("ok") or not thread or not state.get("phase") or type(state.get("pendingWork")) is not bool:
            raise UpdateError("无法核实任务和主对话状态，未切换版本。")
        if state["phase"] == "idle" and not state["pendingWork"] and not state.get("awaitingVoiceAnswer"):
            return thread
        if not announced:
            print(tr("正在等待桥接空闲，可按 Ctrl+C 取消。"), flush=True)
            announced = True
        time.sleep(2)


def restart_verified(version, thread):
    subprocess.run([SYSTEMCTL, "restart", BRIDGE], check=True, timeout=120)
    for _ in range(60):
        try:
            health = read_local("health")
            if health.get("ok") and health.get("version") == version and active(BRIDGE):
                state = read_local("status", authenticated=True)
                if state.get("ok") and (state.get("masterThread") or {}).get("threadId") == thread:
                    return
        except (OSError, ValueError):
            pass
        time.sleep(1)
    raise UpdateError("桥接未就绪或版本、主对话不匹配。")


def activate(release, env):
    # Both replacements are on the destination filesystem. Preserve the service group's read access.
    attrs = ENV.stat()
    with tempfile.TemporaryDirectory(dir=ENV.parent) as tmp:
        config = Path(tmp) / "jarvis.env"
        config.write_bytes(env)
        os.chown(config, attrs.st_uid, attrs.st_gid)
        config.chmod(attrs.st_mode & 0o777)
        config.replace(ENV)
    with tempfile.TemporaryDirectory(dir=CURRENT.parent) as tmp:
        link = Path(tmp) / "current"
        link.symlink_to(release)
        link.replace(CURRENT)


def install_release(old, before, release, version, original, env):
    matches = list(re.finditer(rb"(?m)^JARVIS_VERSION_NAME=([^\r\n]+)", before))
    if len(matches) != 1:
        raise UpdateError("无法核实原版本配置。")
    value = matches[0]
    prior = value[1].decode().strip("\"'")
    after = before[:value.start(1)] + version.encode() + before[value.end(1):]
    thread = wait_idle(original)
    if CURRENT.resolve(strict=True) != old or ENV.read_bytes() != before or service_id() != (original if thread else ""):
        raise UpdateError("等待期间安装状态已变化，未切换版本。")
    # Do not leave a half-switched release if the SSH terminal closes during restart.
    signals = {signal.SIGINT, signal.SIGHUP, signal.SIGTERM}
    mask = signal.pthread_sigmask(signal.SIG_BLOCK, signals)
    try:
        try:
            with use_environment(env):
                activate(release, after)
                if thread:
                    restart_verified(version, thread)
                    verify_live()
        except Exception:
            try:
                activate(old, before)
                if thread:
                    restart_verified(prior, thread)
            except Exception:
                raise UpdateError("升级失败，回滚未能验证，请立即检查 jarvis-bridge 服务。") from None
            raise UpdateError("升级失败，已恢复原版本。") from None
    finally:
        signal.pthread_sigmask(signal.SIG_SETMASK, mask)
    print(tr("更新完成  {version}  ", version=version) + (tr("已验证运行版本和主对话") if thread else tr("桥接保持离线，下次启动生效")))


def update_locked():
    old = CURRENT.resolve(strict=True)
    if not CURRENT.is_symlink() or old.parent != RELEASES:
        raise UpdateError("当前安装目录无效，未更新。")
    before = ENV.read_bytes()
    original = service_id()
    marker = old / ".revision"
    previous = marker.read_text().strip() if marker.exists() else ""
    print(tr("正在检查 Jarvis main …"), flush=True)
    revision = fetch_main(previous)
    version = "main-" + revision[:12]
    if revision == previous:
        if original and read_local("health").get("version") != version:
            raise UpdateError("已安装最新版，但运行版本不同，请检查 jarvis doctor。")
        ensure_current("update", original)
        print(tr("已是最新版本  {version}", version=version) + ("" if original else tr("  桥接保持离线")))
        return
    print(tr("正在检查依赖并测试  {version}", version=version), flush=True)
    stage = Path(tempfile.mkdtemp(prefix=version + "-", dir=RELEASES))
    try:
        env = prepare_release(stage, revision)
        install_release(old, before, stage, version, original, env)
    finally:
        if CURRENT.resolve() != stage:
            shutil.rmtree(stage)


def pair_phone():
    """First boot only. Pin the selected same-owner phone before opening the listener."""
    config = ENV.parent
    pin = config / "phone.json"
    if pin.exists():
        return
    import ipaddress
    subprocess.run([SYSTEMCTL, "enable", "--now", "tailscaled.service"], check=True)
    cmd = ["/usr/bin/tailscale"]
    def status_json():
        return json.loads(subprocess.run([*cmd, "status", "--json"], capture_output=True, timeout=10).stdout)
    status = status_json()
    if status.get("BackendState") != "Running":
        subprocess.run([*cmd, "up"], check=True)
        status = status_json()
    owner = status["Self"]["UserID"]
    devices = []
    for peer in status.get("Peer", {}).values():
        if (not owner or peer.get("UserID") != owner or not peer.get("ID")
                or peer.get("OS", "").lower() != "android" or peer.get("Tags")
                or peer.get("Expired") or peer.get("AltSharerUserID") or peer.get("ShareeNode")):
            continue
        for ip in peer.get("TailscaleIPs", []):
            if ipaddress.ip_address(ip) in ipaddress.ip_network("100.64.0.0/10"):
                devices.append((peer.get("HostName", "Android"), {"ip": ip, "id": peer["ID"]}))
    if not devices:
        raise UpdateError("请让 Android 手机登录同一 Tailscale 账号，再运行 jarvis start。")
    with open("/dev/tty", "w") as tty, open("/dev/tty") as reader:
        for n, (name, _) in enumerate(devices, 1):
            print(n, "".join(c for c in name if c.isprintable()), file=tty)
        print(tr("首次配对，请选择本人手机编号："), end="", file=tty, flush=True)
        choice = reader.readline().strip()
    if not choice.isdecimal() or not 1 <= int(choice) <= len(devices):
        raise UpdateError("未确认手机，未启动。")
    selected = devices[int(choice) - 1][1]
    rules = config / "jarvis.nft"
    if rules.exists():
        raise UpdateError("已有过滤配置，请核对原有手机绑定。")
    rules.write_text('table inet jarvis {\n chain input {\n  type filter hook input priority -10; policy accept;\n'
                     f'  iifname "tailscale0" ip saddr {selected["ip"]} tcp dport 18768 accept\n'
                     '  iifname != "lo" tcp dport 18768 drop\n }\n}\n')
    rules.chmod(0o600)
    with tempfile.TemporaryDirectory(dir=config) as tmp:
        path = Path(tmp) / "phone.json"
        path.write_text(json.dumps(selected))
        os.chown(path, 0, ENV.stat().st_gid)
        path.chmod(0o640)
        path.replace(pin)


def first_release():
    if service_id() or os.path.lexists(CURRENT):
        raise UpdateError("现有安装路径异常，未覆盖。")
    revision = fetch_main("")
    version = "main-" + revision[:12]
    stage = Path(tempfile.mkdtemp(prefix=version + "-", dir=RELEASES))
    try:
        env = prepare_release(stage, revision)
        with use_environment(env):
            before = ENV.read_bytes()
            if b"JARVIS_VERSION_NAME=initial\n" not in before:
                raise UpdateError("原有安装缺少 current，未覆盖。")
            activate(stage, before.replace(b"JARVIS_VERSION_NAME=initial\n",
                                           f"JARVIS_VERSION_NAME={version}\n".encode()))
    finally:
        if CURRENT.resolve() != stage:
            shutil.rmtree(stage)


def ensure_current(action, original):
    env = prepare_runtime(CURRENT.resolve(strict=True) / "server/jarvis")
    if env != VENV and original:
        thread = wait_idle(original)
        if thread:
            version = read_local("health")["version"]
            if service_id() != original:
                raise UpdateError("准备依赖期间桥接已变化，请重试。")
            try:
                with use_environment(env):
                    restart_verified(version, thread)
                    verify_live()
            except Exception:
                restart_verified(version, thread)
                raise UpdateError("运行环境验证失败，已恢复原环境。") from None
            return
        original = ""
    with use_environment(env):
        if action in ("start", "restart"):
            if not original:
                pair_phone()
            if not original and not (HOME / ".codex/auth.json").is_file():
                subprocess.run(["/usr/bin/sudo", "-H", "-u", SERVICE_USER, "--",
                                "/opt/jarvis/bin/jarvis-run", "/opt/jarvis/bin/codex", "login", "--device-auth"],
                               check=True)
            if manage(action):
                raise UpdateError("桥接未能启动。")
            verify_live()
        elif original and service_id() == original:
            verify_live()
        else:
            print(tr("运行环境已就绪，桥接保持离线。"))


def update(action="update"):
    if os.geteuid() != 0:
        flags = [] if sys.stdin.isatty() else ["-n"]
        return subprocess.run(["/usr/bin/sudo", *flags, "--", COMMAND, action], cwd="/").returncode
    try:
        with (CURRENT.parent / ".update.lock").open("a") as lock:
            try:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                raise UpdateError("另一项 Jarvis 更新正在进行。") from None
            if not os.path.lexists(CURRENT):
                first_release()
                if action in ("start", "restart"):
                    ensure_current(action, "")
                else:
                    print(tr("安装完成，桥接保持离线。"))
            elif action == "update":
                update_locked()
            else:
                ensure_current(action, service_id())
        return 0
    except UpdateError as exc:
        print(tr(str(exc)), file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print(tr("已取消更新。"), file=sys.stderr)
        return 130


def main():
    if sys.argv[1:] == ["_idle"] and os.geteuid() == pwd.getpwnam(SERVICE_USER).pw_uid:
        return status("_idle")
    parser = CommandParser(prog="jarvis", description=tr("Jarvis 云端桥接管理"))
    parser.add_argument("action", choices=["status", "doctor", "version", "start", "stop", "restart", "update", "install"],
                        nargs="?", default="status", help=tr("查看状态、诊断、版本、上线、下线、重启、更新或安装桥接"))
    parser.add_argument("--version", action="store_true", help=tr("显示运行版本"))
    args = parser.parse_args()
    if args.version:
        return status("version")
    if args.action in ("install", "start", "restart", "update"):
        return update(args.action)
    if args.action == "stop":
        return manage(args.action)
    return status(args.action)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, KeyError, tarfile.TarError, subprocess.SubprocessError):
        sys.exit(tr("无法完成操作，请检查本机服务状态和管理权限。"))
