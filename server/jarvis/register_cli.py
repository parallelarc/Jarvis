"""Install the per-user command without importing the bridge or changing its state."""
from __future__ import annotations

import os
from pathlib import Path
import shlex
import shutil
import sys
import tempfile


class Conflict(Exception):
    pass


PATH_LINE = 'case ":$PATH:" in *":$HOME/.local/bin:"*) ;; *) export PATH="$PATH:$HOME/.local/bin" ;; esac'


def shell_profile(home: Path) -> Path | None:
    shell = Path(os.environ.get("SHELL", "")).name
    if shell == "zsh":
        return Path(os.environ.get("ZDOTDIR") or home) / ".zshrc"
    if shell == "bash":
        # Creating .bash_profile would mask an existing .bash_login or .profile.
        for name in (".bash_profile", ".bash_login", ".profile"):
            path = home / name
            if path.exists() or path.is_symlink():
                return path
        return home / ".bash_profile"
    return None


def configure_path(home: Path, entry: Path) -> None:
    if shutil.which("jarvis") == str(entry):
        return
    profile = shell_profile(home)
    if profile is not None and not profile.is_symlink() and (not profile.exists() or profile.is_file()):
        try:
            if not profile.exists() or PATH_LINE.encode() not in profile.read_bytes().splitlines():
                with profile.open("a", encoding="utf-8") as out:
                    out.write(f"\n# Jarvis CLI\n{PATH_LINE}\n")
            print(f"已检查 {profile.name}，新开终端即可使用 jarvis。")
            return
        except OSError:
            print("未能写入终端配置，请把下面一行加入 PATH 配置。")
    else:
        print("未修改终端配置，请把下面一行加入 PATH 配置。")
    print('当前终端可直接使用 ~/.local/bin/jarvis，或执行 export PATH="$PATH:$HOME/.local/bin"')


def register(home: Path, script: Path) -> None:
    entry = home / ".local/bin/jarvis"
    current = shutil.which("jarvis")
    if current and Path(current).absolute() != entry:
        raise Conflict("PATH 中已有其他 jarvis 命令，未覆盖。请检查 command -v jarvis。")
    if not script.is_file() or not os.access(script, os.X_OK):
        raise Conflict("找不到可执行的 Jarvis 管理脚本。")
    # An absolute launcher preserves the caller's working directory and forwards each argument.
    content = f'#!/bin/sh\n# Jarvis CLI\nexec {shlex.quote(str(script))} "$@"\n'.encode()
    entry.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=entry.parent) as tmp:
        launcher = Path(tmp) / "jarvis"
        launcher.write_bytes(content)
        launcher.chmod(0o755)
        try:
            os.link(launcher, entry)
        except FileExistsError:
            if (entry.is_symlink() or not entry.is_file() or entry.stat().st_size != len(content)
                    or entry.read_bytes() != content or not os.access(entry, os.X_OK)):
                raise Conflict("~/.local/bin/jarvis 已被占用或指向另一份代码，未覆盖。") from None
    print("已注册当前用户命令 ~/.local/bin/jarvis。")
    configure_path(home, entry)


if __name__ == "__main__":
    try:
        register(Path.home(), Path(__file__).resolve().with_name("jarvis.sh"))
    except Conflict as exc:
        sys.exit(str(exc))
    except OSError:
        sys.exit("无法写入 Jarvis 命令，请检查 ~/.local/bin 的权限。")
