"""Per-user paths shared by the bootstrap, daemon and migration tool."""
import json
import os
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
APP_SUPPORT = Path(os.getenv("JARVIS_APP_SUPPORT", Path.home() / "Library/Application Support/Jarvis")).expanduser()
MASTER_STATE_FILE = APP_SUPPORT / "master_thread.json"
SECRETS_DIR = Path(os.getenv("JARVIS_SECRETS_DIR", REPO_ROOT / "secrets")).expanduser()
TOKEN_FILE = SECRETS_DIR / "jarvis.token"
MODELS_HOME = Path(os.getenv("JARVIS_MODELS_HOME", Path.home() / "Library/Caches/jarvis-build/p1/models")).expanduser()
LEGACY_PREFS = MODELS_HOME.parent / "voice_prefs.json"
VOICE_PREFS_PATH = APP_SUPPORT / "voice_prefs.json"
if not VOICE_PREFS_PATH.exists() and LEGACY_PREFS.is_file():
    VOICE_PREFS_PATH = LEGACY_PREFS


def read_binding(path: Path) -> dict:
    """An unreadable binding must never become permission to create a new conversation."""
    if path.is_symlink():
        raise ValueError("主对话绑定不能是符号链接")
    data = json.loads(path.read_text(encoding="utf-8"))
    tid = data.get("thread_id") if isinstance(data, dict) else None
    if not isinstance(tid, str) or not tid.strip() or tid != tid.strip():
        raise ValueError("主对话绑定无效")
    return data
