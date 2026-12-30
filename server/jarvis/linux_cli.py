#!/usr/bin/python3 -I
"""Operator command for an installed Linux bridge. No credentials in command lines or output."""
import argparse
import json
import os
from pathlib import Path
import pwd
import subprocess
import sys
import time
import urllib.request

BRIDGE = "jarvis-bridge.service"
SERVICE_USER = "jarvis"
SYSTEMCTL = "/usr/bin/systemctl"
COMMAND = "/usr/local/bin/jarvis"
HOME = Path("/var/lib/jarvis")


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


def status(action):
    running = active(BRIDGE)
    codex = active("jarvis-codex.service")
    if action == "version":
        print(read_local("health")["version"] if running else "桥接已停止，无法读取运行版本")
        return 0 if running else 1
    if not running:
        print("Jarvis 桥接已停止，可运行 jarvis start 上线。")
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
    phase = {"idle": "空闲", "recording": "收音中", "thinking": "思考中", "speaking": "播报中"}
    print("桥接    ", "任务进行中" if state.get("pendingWork") else phase.get(state["phase"], "运行中"))
    print("Codex   ", "运行中" if codex else "已停止")
    print("手机    ", route_label(state, sockets))
    print("眼镜上报 ", "已连接" if device.get("glassesConnected") and device.get("phoneConnected") else "未连接")
    healthy = bool(health.get("ok") and state.get("ok") and codex)
    if action == "doctor":
        auth = subprocess.run(["/opt/jarvis/bin/codex", "login", "status"], cwd=HOME,
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=10).returncode == 0
        checks = {"Codex 登录": auth, "主对话绑定": bool(state.get("masterThread", {}).get("threadId")),
                  "IPv6 入口": bool(state.get("endpoints", {}).get("ipv6Url")),
                  "隧道过滤": active("jarvis-filter.service")}
        for label, ok in checks.items():
            print(f"{label}    {'正常' if ok else '请检查'}")
        healthy &= all(checks.values())
    else:
        print("\n运行 jarvis --help 查看可用命令。")
    return 0 if healthy else 1


def manage(action):
    if action in ("stop", "restart") and active(BRIDGE) and run_as_service("_idle") != 0:
        print("桥接有任务或暂时无法核实空闲状态，请稍后重试。", file=sys.stderr)
        return 1
    command = {"start": ["enable", "--now"], "stop": ["disable", "--now"], "restart": ["restart"]}[action]
    subprocess.run(["/usr/bin/sudo", "-n", "--", SYSTEMCTL, *command, BRIDGE], check=True, cwd="/")
    if action == "stop":
        print("桥接已下线，登录和主对话已保留。")
        return 0
    # The previous holder's lease can take up to 30 seconds to expire.
    for _ in range(60):
        try:
            if active(BRIDGE) and read_local("health").get("ok"):
                return status("status")
        except (OSError, ValueError):
            pass
        time.sleep(1)
    print("桥接尚未就绪，请检查 systemctl status jarvis-bridge。", file=sys.stderr)
    return 1


def main():
    if sys.argv[1:] == ["_idle"] and os.geteuid() == pwd.getpwnam(SERVICE_USER).pw_uid:
        return status("_idle")
    parser = argparse.ArgumentParser(prog="jarvis", description="Jarvis 云端桥接管理")
    parser.add_argument("action", choices=["status", "doctor", "version", "start", "stop", "restart"],
                        nargs="?", default="status", help="查看状态、诊断、版本、上线、下线或重启")
    parser.add_argument("--version", action="store_true", help="显示运行版本")
    args = parser.parse_args()
    if args.version:
        return status("version")
    if args.action in ("start", "stop", "restart"):
        return manage(args.action)
    return status(args.action)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, KeyError, subprocess.SubprocessError):
        sys.exit("无法完成操作，请检查本机服务状态和管理权限。")
