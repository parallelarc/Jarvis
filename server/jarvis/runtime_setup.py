"""Shared installer. Only the installed management code runs with privileges on Linux."""
from __future__ import annotations

import fcntl
import hashlib
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile

# The bootstrap runs with -I, so include only the directory of this trusted installer.
if __name__ == "__main__" and sys.flags.isolated:
    sys.path.append(str(Path(__file__).resolve().parent))
from cli_language import tr

VERSION = "0.180.0"
PACKAGES = {
    "aarch64-apple-darwin": "5f97f7d00c22de7823bfd2da5561a0f76c444749b7b0917fd6ffaa33831934b1",
    "x86_64-apple-darwin": "e3f772f590c2faf3bfee44c96b3c24f6491cc5b142356a32a567110afede27de",
    "x86_64-unknown-linux-musl": "2cb8bcc392ab7d5a18e767bbd7350fbd88d499ada25d6ba7baaf33dc10b70cb2",
    "aarch64-unknown-linux-musl": "bb96fb69894e0047233cb116a231cb14048c48245dd3a78cc4133925e5c580d8",
}
TOOLS = ("codex", "codex-code-mode-host", "codex-exec-server")
HERE = Path(__file__).resolve().parent


def works(folder):
    try:
        for name in TOOLS:
            args = ["--version"] if name == "codex" else ["--help"]
            response = subprocess.run([folder / name, *args], check=True, timeout=10, text=True,
                                      stdin=subprocess.DEVNULL, capture_output=True)
            if name == "codex" and response.stdout.strip() != "codex-cli " + VERSION:
                return False
        return True
    except (OSError, subprocess.SubprocessError):
        return False


def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def install_codex(root):
    folder = root / "bin"
    if sys.platform == "darwin":
        desktop = Path.home() / ".codex/packages/app-server-daemon/current/bin"
        if works(desktop):
            return desktop
    if works(folder):
        return repair_companions(folder)
    print(tr("正在准备 Codex CLI 和工具执行器 ") + VERSION, file=sys.stderr, flush=True)
    arch = platform.machine().replace("arm64", "aarch64")
    target = arch + ("-apple-darwin" if sys.platform == "darwin" else "-unknown-linux-musl")
    expected = PACKAGES[target]
    url = f"https://github.com/openai/codex/releases/download/rust-v{VERSION}/codex-package-{target}.tar.gz"
    if not folder.exists():
        folder.mkdir(parents=True, exist_ok=True)
        (folder / ".jarvis-runtime").touch()
    cache = root / "bootstrap"
    cache.mkdir(exist_ok=True)
    package = cache / (expected + ".tgz")
    with tempfile.TemporaryDirectory(dir=root) as tmp:
        stage = Path(tmp)
        if not package.exists() or sha(package) != expected:
            download = stage / "codex.tgz"
            subprocess.run(["curl", "--proto", "=https", "--proto-redir", "=https", "-fsSL",
                            "--retry", "3", "--max-time", "420", url, "-o", download], check=True)
            if sha(download) != expected:
                raise ValueError("Codex 下载校验失败")
            download.replace(package)
        with tarfile.open(package, "r|gz") as archive:
            for member in archive:
                if member.name in {"bin/" + name for name in TOOLS} and member.isfile():
                    binary = stage / Path(member.name).name
                    with archive.extractfile(member) as src, binary.open("xb") as dst:
                        shutil.copyfileobj(src, dst)
                    binary.chmod(0o755)
        if not works(stage):
            raise ValueError("Codex 组件启动失败")
        changed = []
        try:
            for name in reversed(TOOLS):
                dest = folder / name
                if dest.is_file() and os.access(dest, os.X_OK) and sha(dest) == sha(stage / name):
                    continue
                backup = stage / (name + ".old")
                if dest.exists():
                    os.link(dest, backup, follow_symlinks=False)
                (stage / name).replace(dest)
                changed.append((dest, backup))
            if not works(folder):
                raise ValueError("Codex 安装验证失败")
        except BaseException:
            for dest, backup in reversed(changed):
                if backup.exists():
                    backup.replace(dest)
                else:
                    dest.unlink()
            raise
    return repair_companions(folder)


def repair_companions(folder):
    # A running shared Mac daemon searches beside its own executable. Only fill absent
    # companion files if its binary is identical and the directory belongs to this account.
    if sys.platform == "darwin":
        desktop = (Path.home() / ".codex/packages/app-server-daemon/current/bin").resolve()
        if ((desktop / "codex").is_file() and desktop.stat().st_uid == os.getuid()
                and sha(desktop / "codex") == sha(folder / "codex")):
            for name in TOOLS[1:]:
                if not os.path.lexists(desktop / name):
                    with tempfile.TemporaryDirectory(dir=desktop) as tmp:
                        ready = Path(tmp) / name
                        shutil.copy2(folder / name, ready)
                        os.link(ready, desktop / name)
            if works(desktop):
                return desktop
    return folder


# Run this check as the eventual unprivileged interpreter, never import release code as root.
CHECK = """import sys
from importlib.metadata import version
from pathlib import Path
assert sys.version_info[:2] == (3,12)
for entry in Path('requirements.txt').read_text().splitlines():
    if entry.strip() and not entry.startswith('#'):
        name, pinned = entry.strip().split('==')
        if version(name) != pinned:
            raise SystemExit(1)
import jarvisd, register_mcp, mcp_glasses
if sys.platform == "linux":
    import linux_bridge
"""


def usable(env, source):
    py = env / "bin/python"
    if not py.is_file():
        return False
    args = [str(py), "-B", "-c", CHECK]
    if os.geteuid() == 0:
        args = ["/usr/bin/systemd-run", "--quiet", "--pipe", "--wait", "--collect",
                "-p", "DynamicUser=yes", "-p", "PrivateNetwork=yes", "-p", "ProtectHome=yes",
                "-p", "PrivateTmp=yes", "-p", "NoNewPrivileges=yes", "-p", "RuntimeMaxSec=45",
                "-E", "HOME=/tmp", "--working-directory", str(source), *args]
    try:
        return subprocess.run(args, cwd=source, timeout=50, capture_output=True,
                              stdin=subprocess.DEVNULL).returncode == 0
    except (OSError, subprocess.TimeoutExpired):
        return False


def prepare_python(root, source, current=None):
    lock = source / "requirements.txt"
    pins = [line.strip() for line in lock.read_text().splitlines() if line.strip() and not line.startswith("#")]
    if not pins or not all(re.fullmatch(r"[a-zA-Z0-9_.-]+==[a-zA-Z0-9.+_-]+", line) for line in pins):
        raise ValueError("依赖清单必须使用精确版本")
    env = root / "venvs" / sha(lock)
    if current and usable(current, source):
        return current
    if usable(env, source):
        return env
    print(tr("正在准备 Python 3.12 和桥接依赖…"), file=sys.stderr, flush=True)
    python = subprocess.check_output(["/bin/bash", HERE / "bootstrap.sh", root], text=True, timeout=480).strip()
    uv = [root / "bootstrap/uv", "--no-config"]
    env.parent.mkdir(parents=True, exist_ok=True)
    # A running interpreter may still use an old, damaged tree. Build alongside it.
    stage = Path(tempfile.mkdtemp(dir=env.parent, prefix=".build-"))
    try:
        stage.chmod(0o755)
        subprocess.run([*uv, "venv", "--no-project", "--python", python, "--relocatable", stage],
                       check=True, timeout=90, stdout=sys.stderr)
        subprocess.run([*uv, "pip", "install", "--only-binary", ":all:", "--no-deps",
                        "--python", stage / "bin/python", *pins], check=True, timeout=600, stdout=sys.stderr)
        subprocess.run([*uv, "pip", "check", "--python", stage / "bin/python"],
                       check=True, timeout=60, stdout=sys.stderr)
        if not usable(stage, source):
            raise ValueError("Python 运行环境检查失败")
        (stage / ".ready").touch()
        if current and current.is_symlink() and current.resolve() == env:
            # The active service must keep its interpreter until the idle check.
            candidate = stage.with_suffix(".ready")
            stage.rename(candidate)
            return candidate
        old = stage.with_suffix(".old")
        if env.exists():
            env.rename(old)
        try:
            stage.rename(env)
        except BaseException:
            if old.exists():
                old.rename(env)
            raise
    finally:
        if stage.exists():
            shutil.rmtree(stage)
    return env


if __name__ == "__main__":
    root = Path(sys.argv[1])
    with (root / ".prepare.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        try:
            prepare_python(root, HERE)
            print(install_codex(root))
        except (ValueError, OSError, subprocess.SubprocessError) as exc:
            message = tr("无法准备 Jarvis 运行环境，请检查网络、磁盘及文件权限。")
            if isinstance(exc, ValueError):
                message += " " + tr(str(exc))
            sys.exit(message)
