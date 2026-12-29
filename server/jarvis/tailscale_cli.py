"""Run Tailscale the same way from an interactive shell and a macOS background job."""
from __future__ import annotations

import os
from pathlib import Path
import shutil
import subprocess


def candidates():
    paths = (
        "/Applications/Tailscale.app/Contents/MacOS/Tailscale",
        "/usr/local/bin/tailscale",
        "/opt/homebrew/bin/tailscale",
        shutil.which("tailscale"),
    )
    for path in dict.fromkeys(paths):
        if path and os.path.isfile(path) and os.access(path, os.X_OK):
            yield path


def find() -> str:
    return next(candidates(), "")


def output(cli: str, *args: str, timeout: float) -> str:
    # The app bundle uses one executable for the GUI and CLI. Under launchd it can
    # exit successfully without printing JSON unless CLI mode is explicit.
    env = dict(os.environ, TAILSCALE_BE_CLI="1")
    env.setdefault("HOME", str(Path.home()))
    return subprocess.check_output([cli, *args], env=env, stdin=subprocess.DEVNULL,
                                   stderr=subprocess.DEVNULL, text=True, timeout=timeout)
