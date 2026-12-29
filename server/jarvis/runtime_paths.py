"""Per-user paths shared by the bootstrap, daemon and migration tool."""
import json
import os
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
RUNTIME = Path.home() / "Library/Application Support/JarvisServer"
MANAGED_SOURCE = RUNTIME / "source"
DEFAULT_DATA = RUNTIME.parent / "Jarvis"
DEFAULT_MODELS = Path.home() / "Library/Caches/jarvis-build/p1/models"
APP_SUPPORT = Path(os.getenv("JARVIS_APP_SUPPORT", DEFAULT_DATA)).expanduser()
MASTER_STATE_FILE = APP_SUPPORT / "master_thread.json"
DEFAULT_SECRETS = REPO_ROOT / "secrets"
# Existing installations keep their token until the managed checkout is removed.
if REPO_ROOT == MANAGED_SOURCE and not os.path.lexists(DEFAULT_SECRETS / "jarvis.token"):
    DEFAULT_SECRETS = RUNTIME / "secrets"
SECRETS_DIR = Path(os.getenv("JARVIS_SECRETS_DIR", DEFAULT_SECRETS)).expanduser()
TOKEN_FILE = SECRETS_DIR / "jarvis.token"
MODELS_HOME = Path(os.getenv("JARVIS_MODELS_HOME", DEFAULT_MODELS)).expanduser()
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
