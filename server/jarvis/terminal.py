"""Small, line-oriented terminal UI shared by the installer and management commands."""
from __future__ import annotations

import contextlib
import os
import re
import select
import shutil
import subprocess
import sys
import termios
import threading
import time
import tty
import unicodedata

from cli_language import tr


def interactive() -> bool:
    return sys.stdin.isatty() and sys.stdout.isatty()


def width() -> int:
    return max(16, min(shutil.get_terminal_size().columns - 2, 60))


def cells(text: str) -> int:
    return sum(2 if unicodedata.east_asian_width(c) in "WF" else 1 for c in text)


def paint(text: str, code: str, stream=None) -> str:
    if ((stream or sys.stdout).isatty() and "NO_COLOR" not in os.environ
            and os.getenv("TERM") != "dumb"):
        return f"\033[{code}m{text}\033[0m"
    return text


def title(section: str) -> None:
    brand = paint("◉  JARVIS", "1;36")
    print(f"\n  {brand}  {paint('╱', '2')}  {paint(section, '1')}")
    print("  " + paint("─" * width(), "2;36"), flush=True)


def _line(icon: str, text: str, color: str, stream=None) -> None:
    stream = stream or sys.stdout
    prefix = "  " + paint(icon, color, stream) + "  "
    # Count wide CJK glyphs in terminal cells. Keep shell commands and URLs copyable.
    limit = width() - 4
    line, used = "", 0
    for c in re.findall(r"[!-~]+|.", text):
        size = cells(c)
        if used and used + size > limit:
            print(prefix + line.rstrip(), file=stream)
            prefix, line, used = "     ", "", 0
        if used or not c.isspace():
            line += c
            used += size
    print(prefix + line.rstrip(), file=stream, flush=True)


def step(text: str) -> None:
    _line("›", text, "1;36")


@contextlib.contextmanager
def progress(text: str):
    """Show elapsed time only while a quiet operation owns the output line."""
    if (not sys.stdout.isatty() or os.getenv("TERM", "dumb") == "dumb"
            or "NO_COLOR" in os.environ or width() < cells(text) + 15):
        step(text + "…")
        yield
        return
    start = time.monotonic()
    finished = threading.Event()

    def render():
        frames = "⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏"
        while not finished.is_set():
            elapsed = time.monotonic() - start
            icon = paint(frames[int(elapsed * 10) % len(frames)], "1;36")
            timer = paint(f"{int(elapsed)}s", "2")
            print(f"\r  {icon}  {text}…  {timer}", end="", flush=True)
            finished.wait(0.1)

    animation = threading.Thread(target=render, daemon=True)
    animation.start()
    try:
        yield
    finally:
        finished.set()
        animation.join()
        print("\r\033[2K", end="", flush=True)


def done(text: str) -> None:
    _line("✓", text, "1;32")


def note(text: str) -> None:
    _line("·", text, "2")


def error(text: str) -> None:
    _line("!", text, "1;31", sys.stderr)


def choice(key: str, text: str) -> None:
    _line(key, text, "1;36" if key != "!" else "1;31")


def ask(text: str) -> str:
    return input("  " + paint("›", "1;36") + "  " + text + "  ").strip()


def menu(first: str, second: str, *, default="") -> str:
    """Two choices, with a line-input fallback for narrow or non-ANSI terminals."""
    options = {"1": first, "2": second}
    try:
        fd = sys.stdin.fileno()
    except (AttributeError, OSError):
        fd = None
    if (not isinstance(fd, int) or not os.isatty(fd) or width() < 48
            or not interactive() or os.getenv("TERM", "dumb") == "dumb" or "NO_COLOR" in os.environ):
        for number, option in options.items():
            choice(number, option)
        return ask(tr("选择 1 / 2，输入 q 取消") if default else tr("选择 1 / 2，回车取消")) or default
    original = termios.tcgetattr(fd)
    selected = default
    try:
        tty.setcbreak(fd)
        while True:
            for number, option in options.items():
                active = selected == number
                label = ("❯ " if active else "  ") + number + "  " + option
                print("  " + paint(label, "1;36" if active else "0"))
            hint = tr("↑ ↓ 或 1 / 2 选择    回车确认    q 取消")
            print("  " + paint(hint, "2"), end="", flush=True)
            key = os.read(fd, 1)
            if key in (b"\r", b"\n", b"q", b"Q", b"\x04", b""):
                result = selected if key in (b"\r", b"\n") else "q"
                print("\r\033[2A\033[J", end="")
                if result in options:
                    print("  " + paint("❯  " + options[result], "1;36"), end="")
                return result
            if key == b"\x1b":
                if not select.select([fd], [], [], 0.15)[0]:
                    return "q"
                key += os.read(fd, 2)
            if key in (b"1", b"2"):
                selected = key.decode()
            elif key in (b"\x1b[A", b"\x1b[B"):
                if not selected:
                    selected = "1" if key.endswith(b"B") else "2"
                else:
                    selected = "2" if selected == "1" else "1"
            print("\r\033[2A\033[J", end="")
    finally:
        termios.tcsetattr(fd, termios.TCSADRAIN, original)
        print()


if __name__ == "__main__":
    if sys.argv[1] == "run":
        try:
            with progress(sys.argv[2]):
                result = subprocess.run(sys.argv[3:], stdin=subprocess.DEVNULL, stderr=subprocess.PIPE)
        except KeyboardInterrupt:
            error(tr("操作已中断。"))
            sys.exit(130)
        if result.returncode:
            sys.stderr.buffer.write(result.stderr)
            sys.exit(1)
    else:
        {"title": title, "step": step, "done": done, "note": note, "error": error}[sys.argv[1]](sys.argv[2])
