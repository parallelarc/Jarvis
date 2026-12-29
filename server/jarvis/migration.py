"""Offline transfer of Jarvis media and voice preferences. Codex bindings stay local."""
from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import tempfile

from runtime_paths import REPO_ROOT


class MigrationError(Exception):
    """Only constant, non-sensitive messages may be shown by the CLI."""


# Only files written by the bridge. Never unpack names supplied by a manifest.
MEDIA = {
    "audio_cache": re.compile(r"utt_[a-zA-Z0-9_-]+\.(?:wav|m4a|(?:context|transcript|answer)\.txt)"),
    "photos": re.compile(r"[^/]+\.(?:jpg|jpeg|png)", re.I),
    "assets": re.compile(r"[^/]+\.(?:heic|mp4)", re.I),
}
LEGACY_BINDING = "master_thread.json"
PREFS = "voice_prefs.json"


def _outside_repository(path: Path) -> Path:
    if path.is_symlink() or path.resolve().is_relative_to(REPO_ROOT.resolve()):
        raise MigrationError("数据目录不能是链接，也不能放在代码仓库内。")
    return path.resolve()


def _paths(source: Path, dest: Path) -> tuple[Path, Path]:
    source, dest = map(_outside_repository, (source, dest))
    if source.is_relative_to(dest) or dest.is_relative_to(source):
        raise MigrationError("源目录和目标目录不能相互包含。")
    if dest.exists() and (not dest.is_dir() or any(dest.iterdir())):
        raise MigrationError("目标目录已有内容，已保留原数据。请使用新的空目录。")
    return source, dest


def _files(root: Path, *, snapshot: bool, legacy_prefs: Path | None = None) -> dict[str, Path]:
    if root.is_symlink() or not root.is_dir():
        raise MigrationError("缺少可读取的数据目录。")
    files: dict[str, Path] = {}
    if snapshot:
        for path in root.iterdir():
            if path.name == LEGACY_BINDING:
                # Check the original manifest of older backups without importing the binding.
                files[path.name] = path
            elif path.name not in {*MEDIA, PREFS, ".DS_Store"}:
                raise MigrationError("备份包含未知内容。")
    prefs = root / PREFS
    if not prefs.is_symlink() and not prefs.exists() and legacy_prefs:
        prefs = legacy_prefs
    if prefs.exists() or prefs.is_symlink():
        files[PREFS] = prefs
    for folder, pattern in MEDIA.items():
        directory = root / folder
        if directory.is_symlink():
            raise MigrationError("媒体目录包含链接。")
        if not directory.exists():
            continue
        for path in directory.iterdir():
            if path.name == ".DS_Store":
                continue
            if not pattern.fullmatch(path.name):
                raise MigrationError("存在未完成或未知格式的媒体文件，请先检查归档。")
            files[f"{folder}/{path.name}"] = path
    if any(p.is_symlink() or not p.is_file() for p in files.values()):
        raise MigrationError("数据包含链接或非常规文件。")
    if PREFS in files:
        prefs_data = json.loads(files[PREFS].read_text(encoding="utf-8"))
        if not isinstance(prefs_data, dict) or prefs_data.keys() - {"voiceId", "ttsMode", "updatedAt"}:
            raise MigrationError("语音偏好格式不符合预期。")
    return files


def _inventory(files: dict[str, Path]) -> dict:
    entries = {}
    for name, path in files.items():
        with path.open("rb") as file:
            entries[name] = {"size": path.stat().st_size, "sha256": hashlib.file_digest(file, "sha256").hexdigest()}
    return {"format": 1, "files": entries}


def _copy(files: dict[str, Path], target: Path) -> None:
    if sum(p.stat().st_size for p in files.values()) > shutil.disk_usage(target).free:
        raise MigrationError("可用空间不足。")
    for name, path in files.items():
        dest = target / name
        dest.parent.mkdir(mode=0o700, exist_ok=True)
        with path.open("rb") as source, dest.open("xb") as out:
            os.fchmod(out.fileno(), 0o600)
            shutil.copyfileobj(source, out, length=1024 * 1024)


def verify(folder: Path) -> dict:
    folder = _outside_repository(folder)
    manifest = folder / "manifest.json"
    if manifest.is_symlink() or not manifest.is_file():
        raise MigrationError("缺少备份清单或清单是链接。")
    expected = json.loads(manifest.read_text(encoding="utf-8"))
    actual = _inventory(_files(folder / "data", snapshot=True))
    if expected != actual:
        raise MigrationError("备份内容与清单不一致。")
    return actual


def backup(source: Path, dest: Path, legacy_prefs: Path) -> int:
    source, dest = _paths(source, dest)
    files = _files(source, snapshot=False, legacy_prefs=legacy_prefs)
    inventory = _inventory(files)
    dest.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=dest.parent) as tmp:
        stage = Path(tmp) / "backup"
        (stage / "data").mkdir(mode=0o700, parents=True)
        stage.chmod(0o700)
        _copy(files, stage / "data")
        manifest = stage / "manifest.json"
        manifest.write_text(json.dumps(inventory, ensure_ascii=False, indent=2), encoding="utf-8")
        manifest.chmod(0o600)
        verify(stage)
        stage.rename(dest)
    return len(files)


def restore(source: Path, dest: Path) -> int:
    source, dest = _paths(source, dest)
    inventory = verify(source)
    files = _files(source / "data", snapshot=True)
    files.pop(LEGACY_BINDING, None)
    inventory["files"].pop(LEGACY_BINDING, None)
    dest.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=dest.parent) as tmp:
        stage = Path(tmp) / "restore"
        stage.mkdir(mode=0o700)
        _copy(files, stage)
        if _inventory(_files(stage, snapshot=True)) != inventory:
            raise MigrationError("复制后校验失败，未启用迁移数据。")
        stage.rename(dest)
    return len(files)
