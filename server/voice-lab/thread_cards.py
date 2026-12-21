"""Privacy-minimized thread summary cards for companion sync."""

from __future__ import annotations
import re
import unicodedata

__all__ = ["card"]

_ID_RE = re.compile(r"[A-Za-z0-9_-]{8,80}")
_BIDI = frozenset("\u061c\u200e\u200f\u202a\u202b\u202c\u202d\u202e\u2066\u2067\u2068\u2069\ufeff\ufff9\ufffa\ufffb")
_PREFIX_RE = re.compile(
    r"^(?:~[^/\\]*(?:[/\\]+|$)"
    r"|/+(?:[Uu]sers/+[^/\\]+|home/+[^/\\]+|root)(?:[/\\]+|$)"
    r"|(?:\\\\[?.]\\)?[A-Za-z]:[/\\]+(?:[Uu]sers|[Dd]ocuments and [Ss]ettings)[/\\]+[^/\\]+(?:[/\\]+|$)"
    r"|(?:\\\\[?.]\\)?[A-Za-z]:[/\\]*|\\\\[^/\\]+(?:[/\\]+[^/\\]+)?(?:[/\\]+|$)|/+)"
)


def _clean(text: str) -> str:
    out: list[str] = []
    for ch in text:
        if ch in _BIDI:
            continue
        cat = unicodedata.category(ch)
        if ch in " \t\n\v\f\r" or cat in ("Zs", "Zl", "Zp"):
            out.append(" ")
        elif cat not in ("Cc", "Cs"):
            out.append(ch)
    return re.sub(r" +", " ", "".join(out)).strip(" ")


def _trim_utf8(text: str, limit: int) -> str:
    raw = text.encode("utf-8")
    if len(raw) <= limit:
        return text
    return raw[: limit - 3].decode("utf-8", "ignore").rstrip(" \u200d") + "…"


def _project(cwd: object) -> str:
    if not isinstance(cwd, str):
        return "—"
    rem = _PREFIX_RE.sub("", _clean(cwd), count=1)
    parts = [p.strip(" ") for p in re.split(r"[/\\]+", rem) if p.strip(" ")]
    return "—" if not parts or parts[-1] in {".", "..", "~"} else _trim_utf8(parts[-1], 45)


def card(item: dict, selected: str | None = None) -> dict:
    if not isinstance(item, dict):
        raise ValueError("item must be a dict")
    raw_id = item.get("id")
    if not isinstance(raw_id, str) or not _ID_RE.fullmatch(raw_id):
        raise ValueError("invalid id")
    name = _clean(item["name"]) if isinstance(item.get("name"), str) else ""
    ts = item.get("updatedAt")
    st = item.get("status")
    return {
        "id": raw_id,
        "title": _trim_utf8(name, 100) if name else "未命名会话",
        "project": _project(item.get("cwd")),
        "updatedAt": ts if isinstance(ts, int) and not isinstance(ts, bool) and ts >= 0 else 0,
        "busy": isinstance(st, dict) and st.get("type") == "active",
        "selected": isinstance(selected, str) and selected == raw_id,
    }
