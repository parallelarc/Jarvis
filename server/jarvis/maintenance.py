"""Maintenance for a single user's native Jarvis installation."""
from __future__ import annotations

import contextlib
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile

import hosts
import register_cli
import terminal as ui
from cli_language import tr
from runtime_paths import DEFAULT_DATA, DEFAULT_MODELS, MANAGED_SOURCE, REPO_ROOT, RUNTIME

HOME = Path.home()
ENTRY = HOME / ".local/bin/jarvis"
SCRIPT = REPO_ROOT / "server/jarvis/jarvis.sh"
ORIGINS = ("https://github.com/parallelarc/jarvis", "git@github.com:parallelarc/jarvis",
           "ssh://git@github.com/parallelarc/jarvis")


class MaintenanceError(Exception):
    """Displayable without private paths or command output."""


def _git(*args: str, index: Path | None = None, auth=False) -> str:
    env = dict(os.environ, GIT_TERMINAL_PROMPT="0")
    for key in ("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR"):
        env.pop(key, None)
    if index:
        env["GIT_INDEX_FILE"] = str(index)
    git = ["git", "-C", str(REPO_ROOT)]
    if auth and shutil.which("gh") and subprocess.run(
            ["gh", "auth", "status", "--hostname", "github.com"], capture_output=True, timeout=15).returncode == 0:
        git.extend(["-c", "credential.helper=", "-c", "credential.helper=!gh auth git-credential"])
    result = subprocess.run([*git, *args], env=env, stdin=subprocess.DEVNULL,
                            capture_output=True, timeout=120, check=True)
    return result.stdout.decode(errors="replace").rstrip("\n")


def _checkout() -> str:
    if not (REPO_ROOT / ".git").exists() or Path(_git("rev-parse", "--show-toplevel")) != REPO_ROOT:
        raise MaintenanceError("此副本没有 Git 来源。请用新版安装包更新，或从仓库安装。")
    origin = _git("config", "--get", "remote.origin.url").lower()
    if (origin[:-4] if origin.endswith(".git") else origin) not in ORIGINS:
        raise MaintenanceError("此副本的来源不是 Jarvis 官方仓库，已保留。")
    branch = _git("branch", "--show-current")
    if not branch or (REPO_ROOT != MANAGED_SOURCE and branch != "main"):
        raise MaintenanceError("开发目录仅支持更新 main 分支。当前分支未改动。")
    if _git("status", "--porcelain", "--untracked-files=normal"):
        raise MaintenanceError("源码目录有本地改动，请先保存改动再更新。")
    return branch


def _prepare(revision: str) -> None:
    # Build against the new lock before advancing the live checkout. Do not register a temporary CLI.
    with tempfile.TemporaryDirectory(dir=RUNTIME) as tmp:
        stage = Path(tmp) / "source"
        index = Path(tmp) / "index"
        _git("read-tree", revision, index=index)
        _git("checkout-index", "--all", f"--prefix={stage}/", index=index)
        script = stage / "server/jarvis/jarvis.sh"
        if not script.is_file() or script.is_symlink():
            raise MaintenanceError("新版缺少安装入口，已保留当前版本。")
        try:
            subprocess.run([str(script), "_prepare"], stdin=subprocess.DEVNULL,
                           capture_output=True, check=True, timeout=600)
        except (OSError, subprocess.SubprocessError):
            raise MaintenanceError("新版环境检查失败，代码未切换。请检查网络和可用空间。") from None


def revision() -> str:
    """Capture the checked-out commit at startup, before later updates move HEAD."""
    try:
        return _git("rev-parse", "--verify", "HEAD") if (REPO_ROOT / ".git").exists() else ""
    except (OSError, subprocess.SubprocessError):
        return ""


def update() -> str:
    ui.title(tr("更新"))
    register_cli.check_entry(ENTRY, SCRIPT)
    try:
        with ui.progress(tr("检查版本")):
            branch = _checkout()
            old = _git("rev-parse", "HEAD")
            _git("fetch", "--quiet", "--no-tags", "--no-recurse-submodules", "origin",
                 f"refs/heads/{branch}", auth=True)
            new = _git("rev-parse", "--verify", "FETCH_HEAD^{commit}")
        if old == new:
            ui.done(tr("代码已是最新版本  {revision}", revision=old[:7]))
            return new
        try:
            _git("merge-base", "--is-ancestor", old, new)
        except subprocess.CalledProcessError:
            raise MaintenanceError("本机与远端分支无法快进合并，已保留全部本地提交。") from None
        ui.note(f"{old[:7]} → {new[:7]}")
        with ui.progress(tr("检查新版代码和依赖")):
            _prepare(new)
        if _checkout() != branch or _git("rev-parse", "HEAD") != old:
            raise MaintenanceError("更新期间工作区发生变化，已取消切换。")
        _git("-c", "merge.autoStash=false", "merge", "--ff-only", "--no-overwrite-ignore", new)
    except (OSError, subprocess.SubprocessError):
        raise MaintenanceError("更新未完成，请检查 Git 工作区、网络和 GitHub 仓库权限。") from None
    ui.done(tr("代码已更新  {revision}", revision=new[:7]))
    return new


def restore_update(previous: str, failed: str) -> Path:
    """Undo only our fast-forward, on a still-clean installation. Keep all untracked work."""
    try:
        branch = _checkout()
        if (not re.fullmatch(r"[0-9a-f]{40}", previous) or previous == failed or revision() != failed
                or _git("rev-parse", "--verify", "ORIG_HEAD") != previous):
            raise MaintenanceError("安装状态已变化，未回退代码。")
        _git("merge-base", "--is-ancestor", previous, failed)
        if _checkout() != branch or revision() != failed:
            raise MaintenanceError("安装状态已变化，未回退代码。")
        _git("reset", "--keep", previous)
        digest = hashlib.sha256(SCRIPT.with_name("requirements.txt").read_bytes()).hexdigest()
        return RUNTIME / "venvs" / digest / "bin/python"
    except (OSError, subprocess.SubprocessError):
        raise MaintenanceError("无法安全回退，已保留现有文件。") from None


def choose_uninstall(*, keep: bool, purge: bool, yes: bool) -> bool:
    ui.title(tr("卸载"))
    ui.note(tr("移除本机服务、工具注册、运行环境和命令。"))
    ui.note(tr("保留开发仓库、Codex 登录和 Codex 对话。"))
    if keep:
        return False
    if not ui.interactive() and not (purge and yes):
        raise MaintenanceError("请在终端选择，或使用 --keep-data 保留数据。")
    try:
        if not purge:
            print()
            selection = ui.menu(tr("保留数据  ·  重装可继续使用（默认）"),
                                tr("删除本机数据  ·  重装需重新配置"), default="1")
            if selection in ("", "1"):
                return False
            if selection != "2":
                raise MaintenanceError("已取消卸载。")
        ui.choice("!", tr("将永久删除默认目录中的媒体、偏好和日志。"))
        ui.choice("!", tr("本机绑定、令牌和主机登记也将删除。"))
        if not yes and ui.ask(tr("输入 DELETE 确认，回车取消")) != "DELETE":
            raise MaintenanceError("已取消卸载。")
    except (KeyboardInterrupt, EOFError):
        raise MaintenanceError("已取消卸载。") from None
    return True


def _check_path(path: Path) -> None:
    if path.resolve() != path or path.is_symlink():
        raise MaintenanceError("安装或数据路径含链接，已停止。请先核对目录。")


def _owned_source() -> bool:
    if REPO_ROOT != MANAGED_SOURCE or not (REPO_ROOT / ".git").is_dir():
        return False
    try:
        _check_path(REPO_ROOT / ".git")
        branch = _checkout()
        refs = _git("for-each-ref", "--format=%(refname)", "refs/heads", "refs/stash", "refs/tags")
        extra = {name for name in _git("ls-files", "--others", "-z").split("\0")
                 if name not in ("", "secrets/jarvis.token") and not re.fullmatch(
                     r"server/jarvis/(?:[\w-]+/)*__pycache__/[\w.-]+\.pyc", name)}
        return (not extra and refs == f"refs/heads/{branch}" and
                _git("rev-parse", "HEAD") == _git("rev-parse", f"refs/remotes/origin/{branch}") and
                not (REPO_ROOT / ".git/worktrees").exists())
    except (MaintenanceError, OSError, subprocess.SubprocessError):
        return False


def _mcp_edit():
    """Prove the edit only removes our own TOML tables, preserving unrelated settings verbatim."""
    config = Path(os.environ.get("CODEX_HOME", HOME / ".codex")).expanduser() / "config.toml"
    if not config.exists():
        return None
    _check_path(config)
    raw = config.read_bytes()
    if b"mcp_glasses.py" not in raw and b"mcp_phone.py" not in raw:
        return None
    try:
        import tomllib
        expected = tomllib.loads(raw.decode())
        servers = expected.get("mcp_servers", {})
        owned = []
        for name, filename in (("jarvis_glasses", "mcp_glasses.py"), ("jarvis_phone", "mcp_phone.py")):
            cfg = servers.get(name) or {}
            if cfg.get("args") == [str(SCRIPT.parent / filename)] and "JARVIS_MCP_REV" in cfg.get("env", {}):
                owned.append(name)
                del servers[name]
        if not owned:
            return None
        table = re.compile(r"^\[mcp_servers\.(?:" + "|".join(owned) + r")(?:\.|\])")
        pieces = []
        for part in re.split(r"(?m)(?=^\[)", raw.decode()):
            if table.match(part):
                # Keep neighboring comments, including headings for the following table.
                part = "".join(line for line in part.splitlines(True) if line.lstrip().startswith("#"))
            pieces.append(part)
        edited = "".join(pieces)
        result = tomllib.loads(edited)
        if not servers and "mcp_servers" not in result:
            del expected["mcp_servers"]
        if result != expected:
            raise ValueError
        return config, raw, edited.encode()
    except (ImportError, ValueError, AttributeError):
        raise MaintenanceError("无法安全移除 Jarvis 工具，请检查 Codex 配置和 Python 环境。") from None


def _apply_mcp(edit) -> None:
    if edit is None:
        return
    path, old, new = edit
    with tempfile.TemporaryDirectory(dir=path.parent) as tmp:
        file = Path(tmp) / "config.toml"
        file.write_bytes(new)
        file.chmod(0o600)
        if path.read_bytes() != old or path.is_symlink():
            raise MaintenanceError("Codex 配置已变化，请重试卸载。")
        file.replace(path)


def _purge_files() -> list[Path]:
    from migration import MEDIA
    files = [DEFAULT_DATA / "master_thread.json", DEFAULT_DATA / "voice_prefs.json",
             DEFAULT_MODELS.parent / "voice_prefs.json", REPO_ROOT / "secrets/jarvis.token",
             RUNTIME / "secrets/jarvis.token", RUNTIME / "ipv6.json", RUNTIME / "host.json", RUNTIME / "registry.sqlite3"]
    for logs in (HOME / "Library/Logs/Jarvis", DEFAULT_MODELS.parent):
        files.extend(logs / name for name in ("jarvisd.log", "jarvisd-error.log"))
    for folder, pattern in MEDIA.items():
        directory = DEFAULT_DATA / folder
        _check_path(directory)
        if directory.is_dir():
            files.extend(p for p in directory.iterdir() if pattern.fullmatch(p.name))
    for path in files:
        _check_path(path)
        if path.exists() and not path.is_file():
            raise MaintenanceError("发现非常规数据文件，已停止卸载。")
    return files


def _check_registry(purge: bool, *, warn=False) -> None:
    db = RUNTIME / "registry.sqlite3"
    if not db.exists():
        return
    local = hosts.identity()
    if local.get("via"):
        raise MaintenanceError("本机登记与登记中心冲突，请先检查主机身份。")
    status = hosts.request("list")
    if status["owner"] and status["owner"] != local["name"]:
        raise MaintenanceError("另一台主机仍在使用本机登记中心。请先让它下线。")
    if len(status["hosts"]) > 1:
        if purge:
            raise MaintenanceError("其他 Mac 仍在此登记。请在它们上面先卸载并删除登记，或选择保留数据。")
        if warn:
            ui.note(tr("卸载期间，其他 Mac 将无法通过此登记中心上线。"))


def _environments() -> list[Path]:
    folder = RUNTIME / "venvs"
    _check_path(folder)
    candidates = [RUNTIME / "bootstrap"]
    if folder.is_dir():
        candidates.extend(p for p in folder.iterdir() if re.fullmatch(r"[0-9a-f]{64}|\.build-[a-z0-9_]+\.old", p.name))
    for p in candidates:
        _check_path(p)
    return [p for p in candidates if (p / "pyvenv.cfg").is_file()]


def uninstall(purge: bool, stop_service) -> None:
    register_cli.check_entry(ENTRY, SCRIPT)
    if not ENTRY.exists():
        raise MaintenanceError("没有找到由这份代码注册的 jarvis 命令。")
    _check_path(RUNTIME)
    _check_path(ENTRY)
    _check_registry(purge, warn=True)
    if purge:
        _purge_files()  # Reject unsafe paths before interrupting an idle service.
    envs = _environments()
    edit = _mcp_edit()
    source = _owned_source()
    old_token, saved_token = REPO_ROOT / "secrets/jarvis.token", RUNTIME / "secrets/jarvis.token"
    save_token = source and not purge and old_token.exists()
    if source:
        _check_path(old_token)
    if save_token:
        _check_path(saved_token)
        if saved_token.exists() or not old_token.is_file():
            raise MaintenanceError("发现多份令牌或路径异常，请先核对。")
    ui.step(tr("检查桥接和主机登记…"))
    stop_service()
    with hosts.service_lock(), hosts.registry_lock(removing=True):
        _check_registry(purge)
        # Include media and logs produced while the bridge was shutting down.
        files = _purge_files() if purge else []
        if purge and (RUNTIME / "host.json").exists():
            local = hosts.identity()
            if local.get("via") and local.get("registry"):
                hosts.request("leave")
        ui.step(tr("移除本机程序和工具注册…"))
        _apply_mcp(edit)
        if save_token:
            saved_token.parent.mkdir(mode=0o700, exist_ok=True)
            old_token.rename(saved_token)
        for path in files:
            _check_path(path)
            path.unlink(missing_ok=True)
        (RUNTIME / "session.plist").unlink(missing_ok=True)
        register_cli.unregister(HOME, SCRIPT)
        for env in envs:
            shutil.rmtree(env)
        for folder in (RUNTIME / "bootstrap", RUNTIME / "bin"):
            if folder.is_dir() and not folder.is_symlink() and (folder / ".jarvis-runtime").is_file():
                shutil.rmtree(folder)
        if source and _owned_source():
            shutil.rmtree(REPO_ROOT)
        elif REPO_ROOT == MANAGED_SOURCE:
            ui.note(tr("源码副本含本地内容或来源未确认，已保留。"))
    for directory in [RUNTIME / "venvs", RUNTIME / "secrets"]:
        with contextlib.suppress(OSError):
            directory.rmdir()
    if purge:
        for folder in ("audio_cache", "photos", "assets", ""):
            with contextlib.suppress(OSError):
                (DEFAULT_DATA / folder).rmdir()
        with contextlib.suppress(OSError):
            (HOME / "Library/Logs/Jarvis").rmdir()
        ui.note(tr("手动安装的模型、外部备份和自定义数据目录保留。"))
    ui.done(tr("卸载完成 · 已清理本机默认数据") if purge else tr("卸载完成 · 已保留本机数据"))
