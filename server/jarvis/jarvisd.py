"""Forward glasses input, Codex replies and device requests through a single Android bridge.

The phone sends complete recordings and receives text for speech and display.
Streaming PCM and server-side speech synthesis are compatibility paths for older bridges."""
from __future__ import annotations

import asyncio
import base64
from concurrent.futures import ThreadPoolExecutor
import contextlib
import hmac
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
from threading import Event
import time
import wave
from typing import Any, Callable

from starlette.applications import Starlette
from starlette.requests import Request
from starlette.responses import JSONResponse, Response
from starlette.routing import Route, WebSocketRoute
from starlette.websockets import WebSocket, WebSocketDisconnect

import tailscale_cli
from hosts import HostError, Session
from runtime_paths import APP_SUPPORT, REPO_ROOT, TOKEN_FILE
from codex_hub import (
    DEFAULT_REASONING_EFFORT,
    RETRY_ACTIVITY,
    VALID_REASONING_EFFORTS,
    VOICE_DIRECT_NOTE,
    VOICE_TURN_LABEL,
    CodexHub,
    ContextConflict,
    normalize_reasoning_effort,
    resolve_jarvis_version,
)
from voice_archive import VoiceArchive, voice_context
from asset_transfer import AssetReceiver, MAX_PHONE_PART, PhoneFileReceiver, expire_phone_files
from media_upload import MAX_CHUNK, MediaUpload, carries_media
from portal_probe import PortalProbe
from voice_questions import QUESTION_HINT, LensChoice, PendingRecording, Prompt
from xiaoai_gateway import speaker_gateway
from speech_engine import (
    SpeechEngine,
    SpeechTurnSession,
    count_speakable_chars,
    format_hud_page,
    is_genuine_barge_in,
    paginate_for_hud,
    phrase_boundary,
    strip_wake_prefix,
    summarize_for_hud,
)

PORT = int(os.getenv("JARVIS_PORT", "18768"))
# Includes camera import. Leave room for the optional original within the 480 s MCP budget.
IMAGE_TRANSFER_SECONDS = 165.0


def resolve_audio_cache_dir(app_support: Path = APP_SUPPORT) -> Path:
    """Phone voice uploads are user audio: they live under Application Support, never inside the repository."""
    base_in_repo = True
    try:
        base = app_support.expanduser().resolve()
        repo = REPO_ROOT.resolve()
        base_in_repo = base == repo or repo in base.parents
    except Exception:
        pass
    if base_in_repo:
        return Path.home() / "Library/Application Support/Jarvis/audio_cache"
    return app_support.expanduser() / "audio_cache"


AUDIO_CACHE_DIR = resolve_audio_cache_dir()
PHOTO_CACHE_DIR = AUDIO_CACHE_DIR.parent / "photos"

# Only advertise the dialect when the actual phone can render it. A reply stays readable verbatim.
CONTENT_HINT = (
    "Jarvis 内容 v1。先用一句话回答，必要时用 Markdown 标题、加粗与列表。"
    "天气、日程、价格、指标适合卡片；有真实同单位数据才画趋势或对比。"
    "卡片或图表独立一段，首行写 ### 类型 · 标题，类型只取天气、日程、价格、指标、趋势、对比之一。"
    "接着每行写 - 标签：值，标签和值用纯文字，卡片优先三项。趋势按时间、对比按类别，2 到 24 行，"
    "值用十进制数字加相同单位。段后空一行。不要放进代码块。"
    "结合照片讲解时，只用本轮成功回执里的 imageRef，单独一行写 ![简短图注](imageRef)，括号中替换为原值。"
    "不用本地路径或外链，不为排版发起拍摄或投图。"
)

MAX_VOICE_UPLOAD_BYTES = 6 * 1024 * 1024
# A phone-owned turn is capped at 120 s on the phone; past this the phone is considered gone and the hub resets.
DIRECT_TURN_WATCHDOG_SEC = 135.0
_QUESTION_REPLY_RE = re.compile(r"qa_[0-9a-f]{32}")
_VOICE_TURN_ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,40}$")

_ANSWER_ASKS_QUESTION_RE = re.compile(r"[?？][\s\"'”’）)]*$")


def image_min_side(path: str | Path) -> int:
    """Fast pure-Python JPEG header parser returning `min(width, height)` (or 0 if unreadable/non-JPEG)."""
    try:
        data = Path(path).read_bytes()
    except Exception:
        return 0
    n = len(data)
    if n < 12 or data[0] != 0xFF or data[1] != 0xD8:
        return 0
    i = 2
    sof_markers = {0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF}
    while i < n:
        if data[i] != 0xFF:
            i += 1
            continue
        while i < n and data[i] == 0xFF:
            i += 1
        if i >= n:
            break
        marker = data[i]
        i += 1
        if marker == 0xD9 or marker == 0xDA:
            break
        if marker == 0xD8 or 0xD0 <= marker <= 0xD7:
            continue
        if i + 2 > n:
            break
        seg_len = (data[i] << 8) | data[i + 1]
        if seg_len < 2 or i + seg_len > n:
            break
        if marker in sof_markers and seg_len >= 7:
            h = (data[i + 3] << 8) | data[i + 4]
            w = (data[i + 5] << 8) | data[i + 6]
            return min(w, h) if (w > 0 and h > 0) else 0
        i += seg_len
    return 0


def _vision_result(result: dict[str, Any]) -> dict[str, Any]:
    """Guard camera and band RPC responses, including every frame and the top-level poster."""
    paths = result.get("savedPaths") or [result.get("savedPath")]
    if not result.get("ok") or not all(path and image_min_side(path) >= 480 for path in paths):
        return {
            "ok": False,
            "captureId": result.get("captureId", ""),
            "error": result.get("error") or "HD_IMAGE_UNAVAILABLE",
        }
    if isinstance(result.get("frames"), list) and result["frames"]:
        # A video may include a low-resolution poster alongside usable keyframes.
        result.pop("jpegBase64", None)
        if any(not isinstance(frame, dict) or not frame.get("savedPath") for frame in result["frames"]):
            return {"ok": False, "error": "HD_IMAGE_UNAVAILABLE"}
    return result


_ENDPOINT_CACHE: dict[int, tuple[float, dict[str, Any]]] = {}


def detect_mac_endpoints(port: int = PORT, *, ttl_sec: float = 30.0) -> dict[str, Any]:
    """Runs subprocesses on cache miss. Call only from outside the bridge event loop."""
    now = time.monotonic()
    cached = _ENDPOINT_CACHE.get(port)
    if cached is not None and (now - cached[0]) < ttl_sec:
        return dict(cached[1])
    lan_ip = ""
    for iface in ("en0", "en1"):
        with contextlib.suppress(Exception):
            out = subprocess.check_output(["ipconfig", "getifaddr", iface], text=True, timeout=0.35).strip()
            if out:
                lan_ip = out
                break
    ts_ip = ""
    for bin_path in tailscale_cli.candidates():
        with contextlib.suppress(OSError, ValueError, subprocess.SubprocessError):
            out = tailscale_cli.output(bin_path, "ip", "-4", timeout=0.35).strip()
            first_line = out.splitlines()[0].strip() if out else ""
            if first_line and is_tailscale_ip(first_line):
                ts_ip = first_line
                break
    result = {
        "port": port,
        "macLanIp": lan_ip or "127.0.0.1",
        "macTailscaleIp": ts_ip or None,
        "lanUrl": f"http://{lan_ip or '127.0.0.1'}:{port}",
        "tailscaleUrl": f"http://{ts_ip}:{port}" if ts_ip else None,
        "usbUrl": f"http://127.0.0.1:{port}",
    }
    _ENDPOINT_CACHE[port] = (now, result)
    return dict(result)


_TAILSCALE_IPV4_NET = ipaddress.ip_network("100.64.0.0/10")
_TAILSCALE_IPV6_NET = ipaddress.ip_network("fd7a:115c:a1e0::/48")
_TAILNET_PEER_CACHE: tuple[float, frozenset[str]] | None = None


def _normalize_ip(host: str) -> ipaddress.IPv4Address | ipaddress.IPv6Address | None:
    """Parse `host` into a canonical IPv4/IPv6 address, stripping `::ffff:` mapping, brackets, and `%zone` suffix."""
    raw = (host or "").strip()
    if not raw:
        return None
    if raw.startswith("[") and raw.endswith("]"):
        raw = raw[1:-1].strip()
    if "%" in raw:
        raw = raw.split("%", 1)[0].strip()
    if raw.lower().startswith("::ffff:"):
        with contextlib.suppress(ValueError):
            return ipaddress.IPv4Address(raw[7:].strip())
    try:
        addr = ipaddress.ip_address(raw)
    except ValueError:
        return None
    if isinstance(addr, ipaddress.IPv6Address) and addr.ipv4_mapped is not None:
        return addr.ipv4_mapped
    return addr


def is_tailscale_ip(host: str) -> bool:
    """Return True when `host` is inside Tailscale CGNAT IPv4 `100.64.0.0/10` or Tailscale ULA IPv6 `fd7a:115c:a1e0::/48`."""
    addr = _normalize_ip(host)
    if addr is None:
        return False
    if isinstance(addr, ipaddress.IPv4Address):
        return addr in _TAILSCALE_IPV4_NET
    return addr in _TAILSCALE_IPV6_NET


def _parse_tailscale_status_ips(raw_json: str) -> frozenset[str] | None:
    """Extract normalized Self + Peer Tailscale IPs from `tailscale status --json` output."""
    try:
        data = json.loads(raw_json)
    except Exception:
        return None
    if not isinstance(data, dict):
        return None
    backend_state = str(data.get("BackendState") or "")
    if backend_state != "Running":
        return frozenset()
    found: set[str] = set()
    self_node = data.get("Self")
    if isinstance(self_node, dict):
        for raw_ip in self_node.get("TailscaleIPs") or ():
            addr = _normalize_ip(str(raw_ip))
            if addr is not None and is_tailscale_ip(str(addr)):
                found.add(str(addr))
    peers = data.get("Peer")
    if isinstance(peers, dict):
        for peer in peers.values():
            if not isinstance(peer, dict):
                continue
            for raw_ip in peer.get("TailscaleIPs") or ():
                addr = _normalize_ip(str(raw_ip))
                if addr is not None and is_tailscale_ip(str(addr)):
                    found.add(str(addr))
    return frozenset(found) if found else None


def _verified_tailnet_ips(*, ttl_sec: float = 60.0) -> frozenset[str]:
    """Only a running node with a verified peer list can authorize token-free access."""
    global _TAILNET_PEER_CACHE
    now = time.monotonic()
    if _TAILNET_PEER_CACHE is not None and (now - _TAILNET_PEER_CACHE[0]) < ttl_sec:
        return _TAILNET_PEER_CACHE[1]

    peer_ips: frozenset[str] | None = None
    cli = tailscale_cli.find()
    if cli:
        with contextlib.suppress(OSError, ValueError, subprocess.SubprocessError):
            out = tailscale_cli.output(cli, "status", "--json", timeout=0.35)
            parsed = _parse_tailscale_status_ips(out)
            if parsed:
                peer_ips = parsed

    # A local tunnel address says nothing about the caller. Retry transient failures promptly.
    if not peer_ips:
        return frozenset()
    _TAILNET_PEER_CACHE = (now, peer_ips)
    return peer_ips


def load_or_create_token(path: Path = TOKEN_FILE) -> str:
    env_tok = os.getenv("JARVIS_TOKEN", "").strip()
    if env_tok:
        return env_tok
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    if path.is_file():
        tok = path.read_text().strip()
        if len(tok) >= 24:
            os.chmod(path, 0o600)
            return tok
    tok = secrets.token_urlsafe(24)
    with tempfile.NamedTemporaryFile(mode="w", dir=path.parent, delete=False) as tmp:
        tmp.write(tok + "\n")
    os.replace(tmp.name, path)
    return tok


_IMA_INDEX_TABLE: tuple[int, ...] = (
    -1, -1, -1, -1, 2, 4, 6, 8,
    -1, -1, -1, -1, 2, 4, 6, 8,
)
_IMA_STEP_TABLE: tuple[int, ...] = (
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
    19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
    50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
    130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
    337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
    876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
    2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
    5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
    15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
)


def encode_ima_adpcm_frame(pcm16_le: bytes, state: list[int] | None = None) -> bytes:
    """Encode 16-bit LE mono PCM into a self-synchronizing 4-bit IMA-ADPCM `JADP` frame (4:1 wire reduction)."""
    n_samples = len(pcm16_le) // 2
    if n_samples == 0:
        return b""
    st = state if state is not None else [0, 0]
    pred = int(st[0])
    idx = max(0, min(88, int(st[1])))
    init_pred = max(-32768, min(32767, pred))
    init_idx = idx
    odd_flag = 1 if (n_samples & 1) else 0

    samples = memoryview(pcm16_le).cast("h")
    out = bytearray(8 + (n_samples + 1) // 2)
    out[0:4] = b"JADP"
    out[4:6] = int(init_pred).to_bytes(2, "little", signed=True)
    out[6] = init_idx
    out[7] = odd_flag

    step_tbl = _IMA_STEP_TABLE
    idx_tbl = _IMA_INDEX_TABLE
    pos = 8
    low_nibble = -1

    for i in range(n_samples):
        s = samples[i]
        step = step_tbl[idx]
        diff = s - pred
        nib = 0
        if diff < 0:
            nib = 8
            diff = -diff
        vpdiff = step >> 3
        if diff >= step:
            nib |= 4
            diff -= step
            vpdiff += step
        half = step >> 1
        if diff >= half:
            nib |= 2
            diff -= half
            vpdiff += half
        if diff >= (step >> 2):
            nib |= 1
            vpdiff += step >> 2
        if nib & 8:
            pred -= vpdiff
        else:
            pred += vpdiff
        if pred > 32767:
            pred = 32767
        elif pred < -32768:
            pred = -32768
        idx += idx_tbl[nib]
        if idx < 0:
            idx = 0
        elif idx > 88:
            idx = 88

        if low_nibble < 0:
            low_nibble = nib
        else:
            out[pos] = low_nibble | (nib << 4)
            pos += 1
            low_nibble = -1

    if low_nibble >= 0:
        out[pos] = low_nibble

    st[0] = pred
    st[1] = idx
    return bytes(out)


def split_batches_for_pipelined_tts(text: str) -> list[str]:
    """Split arbitrary-length text into a snappy ~10..24-char Batch 0 plus <=74-char coalesced follow-up batches."""
    cleaned = text.strip()
    if not cleaned:
        return []
    if len(cleaned) <= 26:
        return [cleaned]

    # 1. Extract snappy first clause (8..26 chars) for fast ~1.2s TTFA
    first_cut = 0
    for i, ch in enumerate(cleaned[:32]):
        if ch in "。！？!?…；;\n" and i + 1 >= 6:
            if ch == "…" and i + 1 < len(cleaned) and cleaned[i + 1] == "…":
                continue
            first_cut = i + 1
            break
        if ch in "，,：:、" and i + 1 >= 10:
            if ch == "," and i > 0 and cleaned[i - 1].isdigit():
                continue
            first_cut = i + 1
            break
    if first_cut == 0:
        first_cut = min(22, len(cleaned))

    batches: list[str] = [cleaned[:first_cut].strip()]
    rest = cleaned[first_cut:].strip()
    if not rest:
        return [b for b in batches if b]

    # 2. Split remainder at natural sentence/clause boundaries into <= 88-char batches so Edge never hits 3.2s stall
    clauses: list[str] = []
    buf = rest
    while buf:
        if len(buf) <= 74:
            clauses.append(buf.strip())
            break
        # Only the next 88 characters are offered to the boundary finder, which bounds every batch.
        cut = phrase_boundary(buf[:88], first_chunk=False)
        if cut <= 0:
            cut = 74
        piece = buf[:cut].strip()
        if piece:
            clauses.append(piece)
        buf = buf[cut:].strip()

    cur = ""
    for cl in clauses:
        if not cur:
            cur = cl
        elif len(cur) + 1 + len(cl) <= 74:
            cur = f"{cur} {cl}"
        else:
            batches.append(cur)
            cur = cl
    if cur:
        batches.append(cur)
    return [b for b in batches if b]


_SENTENCE_END_CHARS = "。！？!?…"
_CLAUSE_END_CHARS = "；;：:"
_COMMA_CHARS = "，,、"
PhoneClause = tuple[int, str, int, int]


def _markdown_span_mask(text: str, *, max_open: int = 120) -> list[bool]:
    """Mark every character that sits inside a Markdown span: a link, a bold run or a backtick run.

    A span that has not closed yet may still be streaming, so it stays protected too, but never for more than
    `max_open` characters: a stray bracket or a long code block must not block clause boundaries for the whole answer.
    """
    n = len(text)
    mask = [False] * n
    i = 0
    while i < n:
        ch = text[i]
        if ch == "`":
            j = i
            while j < n and text[j] == "`":
                j += 1
            close = text.find(text[i:j], j)
            end = n if close < 0 else close + (j - i)
        elif text.startswith("**", i):
            close = text.find("**", i + 2)
            end = n if close < 0 else close + 2
        elif ch == "[":
            close = text.find("]", i + 1)
            if close < 0 or not text.startswith("](", close):
                # A checkbox or citation bracket is not a link: nothing after it needs protection.
                end = i + 1
            else:
                paren = text.find(")", close + 2)
                end = n if paren < 0 else paren + 1
        else:
            i += 1
            continue
        if end - i > max_open:
            end = i + max_open
        for k in range(i, end):
            mask[k] = True
        i = end
    return mask


def next_phone_clause_end(buf: str, *, first: bool, eof: bool) -> int:
    """Length of the next raw-text clause to hand to the phone, or 0 while the buffer should keep growing.

    The first clause is short so the first audio starts quickly; later clauses pack whole sentences within a bound
    that keeps the on-phone synthesizer from stalling. No clause ever ends inside a Markdown span.
    """
    n = len(buf)
    if n == 0:
        return 0
    # Keep a streaming caption and its opaque image reference in one clause, even across the usual hard cap.
    # Bound incomplete syntax so a stray "![" cannot stall the rest of a reply.
    figure = re.search(r"(?m)^[ \t]*!\[", buf[:120])
    if figure:
        start = figure.start()
        if start and buf[:start].strip() and start <= (34 if first else 88):
            return start
        if not buf[:start].strip():
            block = buf[figure.end():]
            end = block.find(")", block.find("](")) if "](" in block else -1
            if end < 0 and not eof and "\n" not in block and len(block) <= 116:
                return 0
            if 0 <= end <= 116 and re.fullmatch(r"[^\]\n]{1,100}\]\(图[0-9a-f]{12}", block[:end]):
                return figure.end() + end + 1
    mask = _markdown_span_mask(buf)
    target = 26 if first else 82
    hard = 34 if first else 88
    pack = 8 if first else 24
    sentence_ends: list[int] = []
    clause_ends: list[int] = []
    for i, ch in enumerate(buf):
        pos = i + 1
        if pos > hard:
            break
        if mask[i]:
            continue
        if ch in _SENTENCE_END_CHARS:
            if pos >= 2 and buf[:pos - 1].strip():
                sentence_ends.append(pos)
        elif ch == "." and i > 0 and i + 1 < n and buf[i + 1].isspace() and not buf[i - 1].isdigit():
            sentence_ends.append(pos)
        elif ch == "\n":
            # End of a heading, bullet or paragraph: a block boundary reads as naturally as a full stop.
            if pos >= (6 if first else 4) and buf[i - 1] not in "\n ":
                sentence_ends.append(pos)
        elif ch in _CLAUSE_END_CHARS:
            digit_pair = i > 0 and i + 1 < n and buf[i - 1].isdigit() and buf[i + 1].isdigit()
            if pos >= (10 if first else 12) and not digit_pair:
                clause_ends.append(pos)
        elif ch in _COMMA_CHARS and not (ch == "," and i > 0 and buf[i - 1].isdigit()):
            if pos >= (14 if first else 24):
                clause_ends.append(pos)

    sentence_in_target = [p for p in sentence_ends if p <= target]
    if sentence_in_target and (first or sentence_in_target[-1] >= pack or n >= pack or eof):
        return sentence_in_target[-1]
    if n < target and not eof:
        return 0
    weak_in_target = [p for p in clause_ends if p <= target]
    if weak_in_target:
        return weak_in_target[-1]
    if n < hard and not eof:
        return 0
    strong_in_hard = [p for p in sentence_ends if p <= hard]
    if strong_in_hard:
        return strong_in_hard[-1]
    weak_in_hard = [p for p in clause_ends if p <= hard]
    if weak_in_hard:
        return weak_in_hard[-1]
    if eof:
        return n
    # No punctuation at all: break on the last space outside a span, else at the cap (never inside a backtick run).
    for i in range(hard - 1, pack - 1, -1):
        if buf[i] == " " and not mask[i]:
            return i
    cut = hard
    while 0 < cut < n and buf[cut - 1] == "`" and buf[cut] == "`":
        cut -= 1
    return cut


class PhoneClauseStream:
    """Cut a streaming answer into raw-text clauses, each tagged with its character range in the final answer.

    Those ranges share their coordinate space with jarvisd `tts.clause` offsets and with the lens deck the phone
    paginates from the same answer, which is what lets playback drive page flips.
    """

    def __init__(self) -> None:
        self.pending = ""
        self.offset = 0
        self.index = 0

    def feed(self, delta: str) -> list[PhoneClause]:
        if self.index == 0 and self.offset == 0:
            # The final answer is stripped, so leading whitespace of the stream is not part of its coordinate space.
            self.pending = (self.pending + delta).lstrip()
        else:
            self.pending += delta
        out: list[PhoneClause] = []
        while self.pending:
            cut = next_phone_clause_end(self.pending, first=self.index == 0, eof=False)
            if cut <= 0:
                break
            out.append(self._take(cut))
        return out

    def flush(self, *, final: bool = True) -> list[PhoneClause]:
        out: list[PhoneClause] = []
        body = self.pending.rstrip()
        while body:
            cut = next_phone_clause_end(body, first=self.index == 0, eof=True)
            if cut <= 0:
                cut = len(body)
            out.append(self._take(cut))
            body = body[cut:]
        if final:
            self.pending = ""
        return out

    def _take(self, cut: int) -> PhoneClause:
        piece = self.pending[:cut]
        self.pending = self.pending[cut:]
        start = self.offset
        self.offset += cut
        idx = self.index
        self.index += 1
        return (idx, piece, start, start + len(piece))


def split_phone_clauses(text: str) -> list[PhoneClause]:
    """Split a complete answer into `(index, raw clause, charStart, charEnd)` tuples for on-phone synthesis."""
    stream = PhoneClauseStream()
    return stream.feed(text) + stream.flush()


class VoiceTiming:
    """Offsets from audio arrival on this Mac. Phone intervals have their own clock."""

    def __init__(self, turn_id: str = "", received: float = 0.0):
        self.turn_id = turn_id
        self.received = received
        self.marks: dict[str, int] = {}

    def mark(self, turn_id: str, name: str) -> None:
        if turn_id and turn_id == self.turn_id and name not in self.marks:
            self.marks[name] = int((time.monotonic() - self.received) * 1000)

    def receipt(self, turn_id: str, phone: object) -> dict:
        if not turn_id or turn_id != self.turn_id:
            return {}
        keys = ("uploadAckMs", "uploadToPlaybackMs", "clauseToPcmMs", "clauseToPlaybackMs",
                "voiceEndToUploadMs", "uploadToTextMs", "uploadToWebDrawMs")
        intervals = {}
        if isinstance(phone, dict):
            for key in keys:
                value = phone.get(key)
                if type(value) is int and 0 <= value <= 86_400_000:
                    intervals[key] = value
        return {"mac": self.marks.copy(), "phone": intervals}


class JarvisHubState:
    """Single source of truth for device connection, active voice turn, HUD, and camera requests."""

    def __init__(
        self,
        *,
        token: str,
        speech: SpeechEngine | None = None,
        codex: CodexHub | None = None,
        session: Session | None = None,
        audio_cache_dir: Path | None = None,
        trusted_tailnet_ips: set[str] | None = None,
    ) -> None:
        self.token = token
        self.phone_discovery: Callable[[str], bool] = lambda ip: False
        self.mac_name: Callable[[], str] = lambda: ""
        self.trusted_tailnet_ips: set[str] | None = set(trusted_tailnet_ips) if trusted_tailnet_ips is not None else None
        self.speech = speech or SpeechEngine(load_models=True)
        self.codex = codex or CodexHub()
        self.session = session
        self.bridge_ws: WebSocket | None = None
        self.ws_send_lock = asyncio.Lock()
        # Created lazily on the first voice upload so constructing the hub never touches the user's disk.
        self.audio_cache_dir: Path = Path(audio_cache_dir) if audio_cache_dir is not None else AUDIO_CACHE_DIR

        # Device hardware state reported by Android
        self.device: dict[str, Any] = {
            "phoneConnected": False,
            "glassesConnected": False,
            "battery": None,
            "caseBattery": None,
            "volume": None,
            "hinge": None,
            "mount": None,
            "virtualBandReady": False,
            "customWakePhrase": "",
            "phoneTailscaleIp": None,
            "model": "",
            "firmware": "",
            # "phone_edge" = the phone synthesizes and plays answers; "codex_direct" = it owns the microphone too;
            # continuousFollowUp: None = legacy bridge; True/False = phone-driven 8s multi-turn follow-up capability.
            "ttsEngine": None,
            "ttsBackend": None,
            "voiceQuestions": False,
            "conversationEnd": False,
            "fullDuplexBargeIn": None,
            "audioInput": None,
            "continuousFollowUp": None,
            "updatedAt": 0.0,
        }

        # Voice state machine: idle | starting | recording | thinking | speaking
        self.phase: str = "idle"
        self.turn_id: str = ""
        self.turn_source: str = "glasses"
        self.turn_hands_free: bool = False
        self.turn_auto_endpoint: bool = False
        self.turn_follow_up: bool = False
        self.turn_no_speech_timeout: float = 7.5
        self.turn_custom_wake_phrase: str = ""
        self.auto_endpoint_triggered: bool = False
        self.awaiting_followup_for_turn: str = ""
        self.speech_turn: SpeechTurnSession | None = None
        self.mic_ready_event: asyncio.Event | None = None
        self.mic_error: str = ""
        self.last_hud_push: float = 0.0
        self.last_transcript: str = ""
        self.last_answer: str = ""
        self.streaming_answer: str = ""
        self.active_activity: str = ""
        self.last_error: str = ""
        self.rollover_count: int = 0

        self.tts_cancel = Event()
        self.tts_executor = ThreadPoolExecutor(max_workers=3, thread_name_prefix="jarvis-tts")
        self.active_tts_text: str = ""
        self.tts_done_turn_id: str = ""
        self.tts_done_event: asyncio.Event | None = None
        self.tts_abort_event: asyncio.Event | None = None
        self.phone_tts_done_base_timeout_sec: float = 20.0
        self.barge_turn: SpeechTurnSession | None = None
        self.barge_speaking_tid: str = ""
        self.active_turn_task: asyncio.Task | None = None
        self.pending_rpc: dict[str, asyncio.Future] = {}
        self.asset_receivers: dict[str, AssetReceiver] = {}
        self.media_uploads: dict[str, MediaUpload] = {}
        self.media_downloads: dict[str, tuple[object, str, bytes]] = {}
        self.archive = VoiceArchive(self.audio_cache_dir)
        self._upload_lock = asyncio.Lock()
        self._awaiting_registry: set[str] = set()
        self._background: set[asyncio.Task] = set()
        self._listen_after: str = ""
        self.question: PendingRecording | None = None
        self.content_turn = ""
        self.content_images: list[dict[str, Any]] = []
        self.last_playback: dict | None = None
        self.endpoints: dict[str, Any] = {}
        self.ipv6_url: str | None = None
        self.voice_timing = VoiceTiming()
        self.direct_turn_watchdog: asyncio.Task | None = None
        self.direct_turn_watchdog_sec: float = DIRECT_TURN_WATCHDOG_SEC

        # Multi-page Display HUD state (persists across transient "正在听" prompts so voice "下一页" works hands-free!)
        self.hud_active: bool = False
        self.hud_showing_deck: bool = False
        self.hud_pages: list[str] = []
        self.hud_page_offsets: list[int] = [0]
        self.hud_page_index: int = 0
        self.hud_size_sp: int = 28
        self.hud_manual_override: bool = False
        # Turn whose answer the current deck shows, so a phone-rendered deck can be addressed by navigation commands.
        self.hud_turn_id: str = ""
        PHOTO_CACHE_DIR.mkdir(parents=True, exist_ok=True, mode=0o700)

    def check_auth(self, header_val: str, query_tok: str = "") -> bool:
        candidate = ""
        if header_val.lower().startswith("bearer "):
            candidate = header_val[7:].strip()
        elif query_tok:
            candidate = query_tok.strip()
        return bool(candidate) and hmac.compare_digest(candidate, self.token)

    def is_trusted_tailnet_peer(self, client_host: str) -> bool:
        """Verify that `client_host` is an authenticated Tailnet peer of this Mac."""
        addr = _normalize_ip(client_host)
        if addr is None or not is_tailscale_ip(client_host):
            return False
        norm = str(addr)
        if self.trusted_tailnet_ips is not None:
            allowed = {
                str(parsed)
                for raw in self.trusted_tailnet_ips
                if (parsed := _normalize_ip(raw)) is not None and is_tailscale_ip(str(parsed))
            }
            return norm in allowed
        return norm in _verified_tailnet_ips()

    def check_request_auth(
        self,
        *,
        auth_header: str = "",
        query_token: str = "",
        client_host: str = "",
        origin_header: str = "",
    ) -> bool:
        """Authenticate via Bearer/query token, or via verified Tailnet peer IP when no browser `Origin` is present."""
        if self.check_auth(auth_header, query_token):
            return True
        if (origin_header or "").strip():
            return False
        return self.is_trusted_tailnet_peer(client_host)

    def pending_work(self) -> bool:
        # Stopping presentation does not necessarily finish a Codex turn or a deferred upload.
        return (self._upload_lock.locked() or any(not task.done() for task in self._background)
                or bool(self.pending_rpc or self.asset_receivers or getattr(self.codex, "active_turn_id", None)))

    def busy(self) -> bool:
        return (self.phase != "idle" or bool(self.question and not self.question.result.done())
                or self.pending_work())

    def online(self) -> bool:
        return self.session is None or self.session.valid()

    def get_reasoning_effort(self) -> str:
        return normalize_reasoning_effort(getattr(self.codex, "reasoning_effort", DEFAULT_REASONING_EFFORT))

    def set_reasoning_effort(self, effort: Any) -> str:
        return self.codex.set_reasoning_effort(effort)

    def snapshot(self) -> dict[str, Any]:
        rec_sec = round(self.speech_turn.duration_sec, 1) if self.speech_turn else 0.0
        live_text = self.speech_turn.preview_text if self.speech_turn else self.last_transcript
        effort = self.get_reasoning_effort()
        return {
            "ok": True,
            "phase": self.phase,
            "turnId": self.turn_id,
            "source": self.turn_source,
            "recordingSec": rec_sec,
            "rolloverCount": self.rollover_count,
            "transcript": live_text,
            "streamingAnswer": self.streaming_answer if self.phase in ("thinking", "speaking") else "",
            "activeActivity": self.active_activity if self.phase == "thinking" else "",
            "lastAnswerSummary": summarize_for_hud(self.last_answer) if self.last_answer else "",
            "lastPlayback": self.last_playback,
            "awaitingVoiceAnswer": bool(self.question and not self.question.result.done()),
            "lastError": self.last_error,
            "hud": {
                "active": self.hud_active,
                "showingDeck": self.hud_showing_deck,
                "pageIndex": self.hud_page_index,
                "pageCount": len(self.hud_pages),
            },
            "voice": self.speech.get_voice_config(),
            "reasoningEffort": effort,
            "device": dict(self.device),
            "endpoints": dict(self.endpoints, ipv6Url=self.ipv6_url) if self.ipv6_url else dict(self.endpoints),
            "masterThread": {
                "threadId": self.codex.master_thread_id,
                "name": self.codex.master_name,
                "cwd": self.codex.master_cwd,
                "reasoningEffort": effort,
            },
        }

    async def send_json(self, msg_type: str, **fields: Any) -> bool:
        ws = self.bridge_ws
        if ws is None:
            return False
        payload = json.dumps({"type": msg_type, **fields}, ensure_ascii=False)
        async with self.ws_send_lock:
            if ws is not self.bridge_ws or not self.online():
                return False
            try:
                await ws.send_text(payload)
                return True
            except Exception:
                return False

    async def send_bytes(self, data: bytes) -> bool:
        ws = self.bridge_ws
        if ws is None or self.phone_owns_tts():
            return False
        async with self.ws_send_lock:
            if ws is not self.bridge_ws or not self.online() or self.phone_owns_tts():
                return False
            try:
                await ws.send_bytes(data)
                return True
            except Exception:
                return False

    def use_adpcm_wire(self) -> bool:
        return str(self.device.get("ttsCodec") or "").lower() == "adpcm"

    def phone_owns_tts(self) -> bool:
        """The phone synthesizes, plays and lens-syncs answers itself: jarvisd sends text clauses, never audio bytes."""
        return str(self.device.get("ttsEngine") or "") == "phone_edge"

    def glasses_available(self) -> bool:
        return bool(self.device.get("glassesConnected") and self.device.get("mount") != "DOFF"
                    and self.device.get("hinge") != "CLOSED")

    def phone_owns_voice_input(self) -> bool:
        """The phone opens, segments and encodes each voice turn itself: no microphone PCM ever reaches jarvisd."""
        return str(self.device.get("audioInput") or "") == "codex_direct"

    async def send_tts_pcm_buffered(
        self,
        pcm: bytes,
        buf: bytearray,
        adpcm_state: list[int],
        *,
        first_frame_sent: bool,
        flush: bool = False,
    ) -> bool:
        """Coalesce outgoing 24kHz PCM16 into 120ms (first) / 240ms frames and compress 4:1 via JADP when supported."""
        if pcm:
            buf.extend(pcm)
        if not buf:
            return first_frame_sent
        use_adpcm = self.use_adpcm_wire()
        # First frame goes out after 120ms (5,760B) for crisp onset; subsequent frames coalesce 240ms (11,520B)
        # to cut WebSocket packet overhead by 3x over 5G Tailscale DERP relays.
        threshold = 5_760 if not first_frame_sent else (11_520 if use_adpcm else 7_680)
        while len(buf) >= threshold or (flush and len(buf) > 0):
            take = len(buf) if flush else min(len(buf), threshold)
            # Keep sample alignment (2 bytes per int16 sample)
            take -= take % 2
            if take <= 0:
                break
            chunk = bytes(buf[:take])
            del buf[:take]
            wire = encode_ima_adpcm_frame(chunk, adpcm_state) if use_adpcm else chunk
            if wire:
                await self.send_bytes(wire)
                first_frame_sent = True
            threshold = 11_520 if use_adpcm else 7_680
        return first_frame_sent

    async def push_hud(self, text: str, *, size_sp: int = 28, paged: bool = True) -> bool:
        self.hud_active = True
        self.hud_showing_deck = False
        return await self.send_json("hud.show", text=text, sizeSp=size_sp, paged=paged)

    async def present_hud_document(
        self,
        text: str,
        *,
        size_sp: int = 28,
        page_index: int = 0,
        speaking: bool = False,
        turn_id: str = "",
        render: bool = True,
    ) -> dict[str, Any]:
        """Paginate `text` for Display's 28sp waveguide and render `page_index` without clipping long answers.

        With `render=False` only the server-side deck is built: a phone that paginates this answer itself paints the
        lens, while jarvisd keeps the pages that REST and MCP page navigation address.
        """
        pages, offsets = paginate_for_hud(text)
        self.hud_pages = pages
        self.hud_page_offsets = offsets
        self.hud_size_sp = max(24, min(int(size_sp), 56))
        self.hud_page_index = max(0, min(int(page_index), len(pages) - 1))
        rich_document = render and not turn_id and self.device.get("contentVersion") == 1
        self.hud_turn_id = turn_id or ("doc_" + secrets.token_hex(8) if rich_document else "")
        self.hud_active = True
        self.hud_showing_deck = True
        if not render:
            return {
                "ok": True,
                "active": self.hud_active,
                "pageIndex": self.hud_page_index,
                "pageCount": len(self.hud_pages),
                "shown": "",
            }
        rendered = format_hud_page(self.hud_pages, self.hud_page_index, speaking=speaking)
        ok = await self.send_json(
            "hud.show",
            text=rendered,
            sizeSp=self.hud_size_sp,
            paged=True,
            pageIndex=self.hud_page_index,
            pageCount=len(self.hud_pages),
            turnId=self.hud_turn_id,
            pageAction="show", manual=False,
            **({"document": text, "contentVersion": 1, "requestedPage": page_index} if rich_document else {}),
        )
        return {
            "ok": ok,
            "active": self.hud_active,
            "pageIndex": self.hud_page_index,
            "pageCount": len(self.hud_pages),
            "shown": rendered,
        }

    def adopt_hud_cursor(self, page_index: int, page_count: int = 0, pages: Any = None) -> bool:
        """The phone sends the finished deck once. Subsequent flips need only the cursor."""
        if pages is not None:
            if not (isinstance(pages, list) and len(pages) == page_count > 0
                    and 0 <= page_index < page_count
                    and all(isinstance(p, str) and p.strip() and len(p.split("\n")) <= 7 for p in pages)):
                return False
            self.hud_pages = pages
            # Only local playback has the mapping from these lines to the original speech.
            self.hud_page_offsets = []
        if self.hud_pages:
            self.hud_page_index = max(0, min(int(page_index), len(self.hud_pages) - 1))
        if page_count:
            self.hud_active = True
            self.hud_showing_deck = int(page_count) > 1
        return True

    def clear_hud(self) -> None:
        self.hud_active = False
        self.hud_showing_deck = False
        self.hud_pages = []
        self.hud_page_offsets = [0]
        self.hud_page_index = 0
        self.hud_turn_id = ""

    async def navigate_hud_page(
        self,
        action: str = "next",
        *,
        page: int | None = None,
        speaking: bool = False,
        manual: bool = True,
        sync_state: bool = True,
    ) -> dict[str, Any]:
        """Flip or close the multi-page Display HUD deck (`next`|`prev`|`first`|`last`|`goto`|`refresh`|`close`)."""
        act = (action or "next").strip().lower()
        if act == "close":
            if manual and self.phase in ("speaking", "thinking"):
                await self.stop_presentation()
            self.clear_hud()
            ok = await self.send_json("hud.close", manual=manual)
            if sync_state:
                await self.send_json("state.sync", state=self.snapshot())
            return {"ok": ok, "active": False, "changed": True, "pageIndex": 0, "pageCount": 0, "shown": ""}

        total = len(self.hud_pages)
        if total == 0:
            return {"ok": False, "error": "NO_HUD_CONTENT", "active": self.hud_active, "changed": False, "pageIndex": 0, "pageCount": 0}

        cur = max(0, min(self.hud_page_index, total - 1))
        if act == "next":
            nxt = min(total - 1, cur + 1)
        elif act == "prev":
            nxt = max(0, cur - 1)
        elif act == "first":
            nxt = 0
        elif act == "last":
            nxt = total - 1
        elif act == "goto" and page is not None:
            nxt = max(0, min(int(page), total - 1))
        else:
            nxt = cur

        if manual and self.phase in ("speaking", "thinking"):
            await self.stop_presentation()
        changed = (nxt != cur) or (not self.hud_showing_deck)
        self.hud_page_index = nxt
        self.hud_active = True
        self.hud_showing_deck = True
        if manual:
            self.hud_manual_override = True
        rendered = format_hud_page(self.hud_pages, nxt, speaking=speaking)
        # `pageAction` + `turnId` let a phone that paginated this deck itself follow the cursor on its own pages.
        ok = await self.send_json(
            "hud.show",
            text=rendered,
            sizeSp=self.hud_size_sp,
            paged=True,
            pageIndex=nxt,
            pageCount=total,
            turnId=self.hud_turn_id,
            pageAction=act, manual=manual,
        )
        if sync_state:
            await self.send_json("state.sync", state=self.snapshot())
        return {
            "ok": ok,
            "active": True,
            "changed": changed,
            "pageIndex": nxt,
            "pageCount": total,
            "shown": rendered,
        }

    # ---------------- Voice Turn Lifecycle ----------------

    async def start_recording(
        self,
        source: str = "glasses",
        wait_ready_sec: float = 4.0,
        *,
        hands_free: bool = False,
        auto_endpoint: bool = False,
        no_speech_timeout_sec: float = 7.5,
        earcon: str = "",
        prompt_hud: str = "",
    ) -> dict[str, Any]:
        if self.bridge_ws is None:
            self.last_error = "PHONE_OFFLINE"
            return {**self.snapshot(), "ok": False, "error": "PHONE_OFFLINE", "message": "Android 手机未连接 jarvisd"}
        if source != "glasses" or not self.glasses_available():
            self.last_error = "GLASSES_OFFLINE"
            return {**self.snapshot(), "ok": False, "error": "GLASSES_OFFLINE", "message": "眼镜蓝牙尚未就绪"}

        self.cancel_question()
        self.awaiting_followup_for_turn = ""
        if self.phase in ("speaking", "thinking"):
            await self.stop_presentation()

        if self.phase in ("starting", "recording"):
            return self.snapshot()

        self.turn_id = secrets.token_hex(4)
        self.turn_source = source
        self.turn_hands_free = hands_free
        self.turn_auto_endpoint = auto_endpoint
        self.turn_follow_up = earcon == "followup"
        self.turn_no_speech_timeout = no_speech_timeout_sec
        self.turn_custom_wake_phrase = str(self.device.get("customWakePhrase") or "")
        self.auto_endpoint_triggered = False
        self.phase = "starting"
        self.last_error = ""
        self.mic_error = ""
        self.rollover_count = 0
        self.speech_turn = None if self.phone_owns_voice_input() else self.speech.new_turn()
        self.last_transcript = ""
        ready_ev = asyncio.Event()
        start_tid = self.turn_id
        self.mic_ready_event = ready_ev

        mic_payload: dict[str, Any] = {
            "turnId": self.turn_id,
            "source": source,
            # Turn parameters for a phone that opens and segments the microphone itself; older bridges ignore them.
            "handsFree": hands_free,
            "autoEndpoint": auto_endpoint,
            "noSpeechTimeoutSec": no_speech_timeout_sec,
            "promptHud": prompt_hud,
        }
        if earcon:
            mic_payload["earcon"] = earcon
        sent = await self.send_json("mic.start", **mic_payload)
        if not sent:
            self.phase = "idle"
            self.speech_turn = None
            self.last_error = "PHONE_OFFLINE"
            return {**self.snapshot(), "ok": False, "error": "PHONE_OFFLINE"}

        if self.phone_owns_voice_input():
            self._arm_direct_turn_watchdog(self.turn_id)
        try:
            await asyncio.wait_for(ready_ev.wait(), timeout=wait_ready_sec)
            if self.turn_id != start_tid or (self.phase != "recording" and not self.mic_error):
                return {**self.snapshot(), "ok": False, "error": "MIC_CANCELLED"}
        except TimeoutError:
            if self.turn_id != start_tid or self.phase != "starting":
                return {**self.snapshot(), "ok": False, "error": "MIC_CANCELLED"}
            await self.send_json("mic.cancel", turnId=self.turn_id)
            self._release_direct_turn_watchdog()
            self.phase = "idle"
            self.speech_turn = None
            self.last_error = "MIC_TIMEOUT"
            return {**self.snapshot(), "ok": False, "error": "MIC_TIMEOUT", "message": "等待眼镜麦克风首帧超时"}

        if self.mic_error:
            err = self.mic_error
            self._release_direct_turn_watchdog()
            self.phase = "idle"
            self.speech_turn = None
            self.last_error = err
            return {**self.snapshot(), "ok": False, "error": err}

        self.last_hud_push = time.monotonic()
        if self.phone_owns_voice_input():
            # The phone draws its own live "正在听" prompt straight from real microphone frames, so jarvisd never
            # paints a listening prompt for this turn.
            return self.snapshot()

        if prompt_hud:
            await self.push_hud(prompt_hud)
        else:
            await self.push_hud("● 正在听 00:00\n请直接说话…")
        return self.snapshot()

    async def prepare_hardware_wake_turn(
        self,
        interaction_id: str,
        turn_id: str = "",
        custom_wake_phrase: str = "",
    ) -> dict[str, Any]:
        """Prepare a hands-free hardware wake turn while Android dismisses Meta's overlay and opens the continuous mic.

        Crucially, this stays in `phase = "starting"` and NEVER displays "请直接说话" until `mic.started` confirms
        real 16 kHz audio packets are flowing, eliminating any dead-mic speech loss window.
        """
        self.cancel_question()
        self.awaiting_followup_for_turn = ""
        if self.phase in ("speaking", "thinking"):
            await self.stop_presentation()
        elif self.phase in ("starting", "recording"):
            old_tid = self.turn_id
            self.speech_turn = None
            await self.send_json("mic.cancel", turnId=old_tid)

        clean_tid = turn_id if _VOICE_TURN_ID_RE.fullmatch(turn_id) else secrets.token_hex(12)
        self.turn_id = clean_tid
        self.turn_source = "glasses"
        self.turn_hands_free = True
        self.turn_auto_endpoint = True
        self.turn_no_speech_timeout = 8.5
        self.turn_custom_wake_phrase = (custom_wake_phrase or str(self.device.get("customWakePhrase") or "")).strip()
        self.auto_endpoint_triggered = False
        self.phase = "starting"
        self.last_error = ""
        self.mic_error = ""
        self.rollover_count = 0
        self.speech_turn = None if self.phone_owns_voice_input() else self.speech.new_turn()
        self.last_transcript = ""
        self.mic_ready_event = None
        if self.phone_owns_voice_input():
            self._arm_direct_turn_watchdog(clean_tid)
        res = self.snapshot()
        await self.send_json("state.sync", state=res)
        return res

    async def start_hardware_wake_turn(self, interaction_id: str, custom_wake_phrase: str = "") -> dict[str, Any]:
        """Begin ingesting a direct on-glasses hardware wake-word / right-temple-hold s0 PCM stream."""
        self.awaiting_followup_for_turn = ""
        if self.phase in ("speaking", "thinking"):
            await self.stop_presentation()
        elif self.phase in ("starting", "recording"):
            old_tid = self.turn_id
            self.speech_turn = None
            await self.send_json("mic.cancel", turnId=old_tid)

        self.turn_id = (interaction_id or secrets.token_hex(4))[:8]
        self.turn_source = "glasses"
        self.turn_hands_free = True
        self.turn_auto_endpoint = False  # Initial s0 stream is endpointed by glasses DSP (wake.stream_end)
        self.turn_no_speech_timeout = 8.0
        self.turn_custom_wake_phrase = (custom_wake_phrase or str(self.device.get("customWakePhrase") or "")).strip()
        self.auto_endpoint_triggered = False
        self.phase = "recording"
        self.last_error = ""
        self.mic_error = ""
        self.rollover_count = 0
        self.speech_turn = self.speech.new_turn()
        await self.push_hud("● 已唤醒\n请直接说话…")
        self.last_hud_push = time.monotonic()
        res = self.snapshot()
        await self.send_json("state.sync", state=res)
        return res

    async def finish_hardware_wake_stream(
        self,
        *,
        wake_word: str = "",
        wake_word_only: bool = False,
    ) -> dict[str, Any]:
        """Handle end of initial hardware wake-word s0 stream: submit immediately if command spoken, else seamlessly continue listening."""
        if self.phase != "recording" or self.speech_turn is None:
            return self.snapshot()

        tid = self.turn_id
        turn_session = self.speech_turn
        t_stop = time.monotonic()
        raw_transcript = await asyncio.to_thread(turn_session.finalize)
        asr_ms = int((time.monotonic() - t_stop) * 1000)
        cleaned = strip_wake_prefix(raw_transcript, self.turn_custom_wake_phrase or wake_word)

        # Case 1: User only spoke the wake phrase ("Hey Jarvis" / "Hey Meta") and paused -> seamlessly open continuous auto-endpointing mic!
        if not cleaned or (wake_word_only and len(cleaned) <= 1):
            self.speech_turn = self.speech.new_turn()
            self.turn_hands_free = True
            self.turn_auto_endpoint = True
            self.turn_no_speech_timeout = 8.0
            self.auto_endpoint_triggered = False
            ready_ev = asyncio.Event()
            self.mic_ready_event = ready_ev
            self.phase = "starting"
            sent = await self.send_json("mic.start", turnId=tid, source="glasses", earcon="ready")
            if not sent:
                self.phase = "idle"
                self.speech_turn = None
                return self.snapshot()
            try:
                await asyncio.wait_for(ready_ev.wait(), timeout=4.5)
            except TimeoutError:
                await self.send_json("mic.cancel", turnId=tid)
                self.phase = "idle"
                self.speech_turn = None
                await self.send_json("state.sync", state=self.snapshot())
                return self.snapshot()
            await self.push_hud("● 我在听，请直接说…")
            self.last_hud_push = time.monotonic()
            res = self.snapshot()
            await self.send_json("state.sync", state=res)
            return res

        self.speech_turn = None
        await self.send_json("earcon.play", kind="submit")
        res = await self._dispatch_finalized_transcript(tid, cleaned, t_stop, asr_ms, hands_free=True)
        await self.send_json("state.sync", state=res)
        return res

    async def _dispatch_finalized_transcript(
        self,
        tid: str,
        transcript: str,
        t_stop: float,
        asr_ms: int,
        *,
        hands_free: bool = False,
    ) -> dict[str, Any]:
        self.phase = "thinking"
        self.last_transcript = transcript
        preview_q = transcript if len(transcript) <= 28 else ("…" + transcript[-27:])
        await self.push_hud(f"◐ Jarvis 思考中\n「{preview_q}」")
        self._start_reply(tid, transcript, t_stop=t_stop, asr_ms=asr_ms, hands_free=hands_free)
        return self.snapshot()

    async def stop_and_submit(self) -> dict[str, Any]:
        if self.phase not in ("recording", "starting") or (self.speech_turn is None and not self.phone_owns_voice_input()):
            return {**self.snapshot(), "ok": False, "error": "NOT_RECORDING"}

        tid = self.turn_id
        was_hands_free = self.turn_hands_free
        custom_wake = self.turn_custom_wake_phrase
        turn_session = self.speech_turn
        self.speech_turn = None
        self.turn_auto_endpoint = False
        if self.phone_owns_voice_input():
            # The phone holds the utterance: `mic.stop` makes it encode and upload the turn, and `mic.audio` resumes
            # the flow from there. Nothing can be finalized on this side because no PCM ever arrived.
            await self.send_json("mic.stop", turnId=tid)
            return self.snapshot()

        self.phase = "thinking"
        t_stop = time.monotonic()
        await self.send_json("mic.stop", turnId=tid)
        await self.push_hud("◐ 正在整理语音…")

        raw_transcript = await asyncio.to_thread(turn_session.finalize)
        asr_ms = int((time.monotonic() - t_stop) * 1000)
        transcript = strip_wake_prefix(raw_transcript, custom_wake) if was_hands_free else raw_transcript.strip()
        if not transcript:
            self.phase = "idle"
            self.last_error = "NO_SPEECH"
            await self.push_hud("○ 未检测到清晰语音")
            return {**self.snapshot(), "ok": False, "error": "NO_SPEECH", "message": "未识别到语音内容"}

        return await self._dispatch_finalized_transcript(tid, transcript, t_stop, asr_ms, hands_free=was_hands_free)

    async def cancel_recording(self) -> dict[str, Any]:
        tid = self.turn_id
        self.cancel_question()
        self.awaiting_followup_for_turn = ""
        self.turn_auto_endpoint = False
        self.speech_turn = None
        if self.phase in ("starting", "recording"):
            self.phase = "idle"
            self._release_direct_turn_watchdog()
            await self.send_json("mic.cancel", turnId=tid)
            if self.phone_owns_voice_input():
                # The phone shows its own short "已取消" notice once it has dropped the capture.
                return self.snapshot()
            await self.push_hud("○ 已取消本轮收音")
        elif self.phase in ("thinking", "speaking"):
            await self.stop_presentation()
        return self.snapshot()

    async def register_local_voice_turn(
        self,
        turn_id: str,
        *,
        source: str = "glasses",
        hands_free: bool = True,
        auto_endpoint: bool = True,
        barge: bool = False,
        follow_up: bool = False,
    ) -> dict[str, Any]:
        """Track a voice turn the phone opened itself: jarvisd only learns when the mic is live and when audio lands."""
        if source != "glasses" or not self.glasses_available():
            await self.send_json("mic.rejected", turnId=turn_id, error="GLASSES_REQUIRED")
            return {**self.snapshot(), "ok": False, "error": "GLASSES_REQUIRED"}
        clean_tid = turn_id if _VOICE_TURN_ID_RE.fullmatch(turn_id) else secrets.token_hex(12)
        self.awaiting_followup_for_turn = ""
        answering = bool(
            self.question and follow_up and not barge and self.device.get("continuousFollowUp")
            and self.question.start(self.turn_id, clean_tid)
        )
        if not answering and _QUESTION_REPLY_RE.fullmatch(clean_tid):
            await self.send_json("mic.cancel", turnId=clean_tid)
            return {**self.snapshot(), "ok": False, "error": "QUESTION_EXPIRED"}
        if not answering:
            self.cancel_question()
        if not answering and follow_up and self.phase == "speaking" and self.tts_done_event is not None and self.tts_done_event.is_set():
            finishing = self.active_turn_task
            if finishing is not None and finishing is not asyncio.current_task() and not finishing.done():
                with contextlib.suppress(Exception):
                    await asyncio.wait_for(asyncio.shield(finishing), timeout=0.5)
        if not answering and self.phase in ("speaking", "thinking"):
            await self.stop_presentation()
        elif self.phase in ("starting", "recording") and self.turn_id != clean_tid:
            # A local turn that was never finished (or a stale server-driven one) is dropped without a round trip.
            self.speech_turn = None
            if not self.phone_owns_voice_input():
                await self.send_json("mic.cancel", turnId=self.turn_id)
        self.turn_id = clean_tid
        self.turn_source = "glasses"
        self.turn_hands_free = hands_free
        self.turn_auto_endpoint = auto_endpoint
        self.turn_follow_up = follow_up
        self.turn_no_speech_timeout = 8.0 if follow_up else 7.5
        self.turn_custom_wake_phrase = str(self.device.get("customWakePhrase") or "")
        self.auto_endpoint_triggered = False
        self.last_error = ""
        self.mic_error = ""
        self.rollover_count = 0
        self.speech_turn = None if self.phone_owns_voice_input() else self.speech.new_turn()
        self.last_transcript = ""
        self.mic_ready_event = None
        # A promoted barge-in reuses a microphone that is already live; otherwise `mic.started` confirms the first frame.
        self.phase = "recording" if barge else "starting"
        self.last_hud_push = time.monotonic()
        self._arm_direct_turn_watchdog(clean_tid)
        res = self.snapshot()
        await self.send_json("state.sync", state=res)
        return res

    def cancel_question(self) -> None:
        if self.question:
            self.question.cancel()

    def _arm_direct_turn_watchdog(self, turn_id: str) -> None:
        """No PCM flows for a phone-owned turn, so a phone that vanishes mid-turn is only noticed by this timer."""
        if self.direct_turn_watchdog is not None and not self.direct_turn_watchdog.done():
            self.direct_turn_watchdog.cancel()
        self.direct_turn_watchdog = asyncio.create_task(self._direct_turn_watchdog(turn_id))

    def _release_direct_turn_watchdog(self) -> None:
        task, self.direct_turn_watchdog = self.direct_turn_watchdog, None
        if task is not None and not task.done():
            task.cancel()

    async def _direct_turn_watchdog(self, turn_id: str) -> None:
        await asyncio.sleep(max(0.0, self.direct_turn_watchdog_sec))
        if self.turn_id != turn_id or self.phase not in ("starting", "recording"):
            return
        self.speech_turn = None
        self.phase = "idle"
        self.cancel_question()
        self.last_error = "MIC_TIMEOUT"
        await self.send_json("mic.cancel", turnId=turn_id)
        await self.send_json("state.sync", state=self.snapshot())

    def _track(self, coroutine) -> asyncio.Task:
        task = asyncio.create_task(coroutine)
        self._background.add(task)
        task.add_done_callback(self._background.discard)
        return task

    async def _transcribe(self, recording: Path) -> None:
        try:
            text = await asyncio.to_thread(self.archive.transcribe, recording, self.speech.transcribe_offline)
            if text:
                await self.send_json("history.updated", audioName=recording.name)
        except (OSError, ValueError, EOFError, wave.Error, subprocess.SubprocessError, RuntimeError):
            # A missing decoder or failed recognition must not drop the original or block the conversation.
            return

    def _start_reply(self, *args, **kwargs) -> None:
        self.tts_cancel = Event()
        self._listen_after = ""
        self.active_turn_task = self._track(self._run_codex_and_speak(*args, cancelled=self.tts_cancel, **kwargs))

    async def submit_audio_utterance(self, audio_b64: str, **options) -> dict[str, Any]:
        # Remain busy through the asynchronous context write and task scheduling too.
        async with self._upload_lock:
            return await self._submit_recording(audio_b64, **options)

    async def _submit_recording(
        self,
        audio_b64: str,
        *,
        turn_id: str = "",
        fmt: str = "",
        duration_ms: int = 0,
        barge: bool = False,
        follow_up: bool = False,
        played_char: int | None = None,
        voice_metadata: object = None,
        deferred: bool = False,
        hands_free: bool = True,
        speak: bool = True,
        push_hud: bool = False,
    ) -> dict[str, Any]:
        """Submit original audio independently of any background transcription."""
        received = time.monotonic()
        if turn_id and not _VOICE_TURN_ID_RE.fullmatch(turn_id):
            return {**self.snapshot(), "ok": False, "error": "INVALID_TURN"}
        tid = turn_id or secrets.token_hex(12)
        try:
            audio = base64.b64decode(audio_b64, validate=False) if audio_b64 else b""
        except Exception:
            audio = b""
        ext = {"m4a": "m4a", "wav": "wav"}.get(str(fmt or "").strip().lower(), "")
        if not audio:
            return {**self.snapshot(), "ok": False, "error": "EMPTY_AUDIO"}
        if len(audio) > MAX_VOICE_UPLOAD_BYTES:
            return {**self.snapshot(), "ok": False, "error": "AUDIO_TOO_LARGE"}
        looks_valid = (ext == "m4a" and audio[4:8] == b"ftyp") or (
            ext == "wav" and audio[:4] == b"RIFF" and audio[8:12] == b"WAVE"
        )
        if not looks_valid:
            return {**self.snapshot(), "ok": False, "error": "UNSUPPORTED_AUDIO"}
        try:
            if not self.online():
                return {"ok": False, "error": "HOST_OFFLINE"}
            saved, created = await asyncio.to_thread(self.archive.save, tid, audio, ext)
            if self.session:
                # A temporary registry outage can leave a complete local file whose
                # first submission never reached Codex. Retry only if the registry
                # also confirms that no host has previously admitted this turn.
                if created:
                    self._awaiting_registry.add(tid)
                receipt = await self.session.record(tid, audio)
                created = receipt == "new" and tid in self._awaiting_registry
                self._awaiting_registry.discard(tid)
                if receipt == "conflict":
                    return {"ok": False, "error": "TURN_ID_CONFLICT"}
        except HostError:
            return {"ok": False, "error": "HOST_OFFLINE"}
        except OSError:
            return {**self.snapshot(), "ok": False, "error": "AUDIO_SAVE_FAILED"}
        except ValueError as exc:
            return {**self.snapshot(), "ok": False, "error": str(exc)}
        if not created:
            return {**self.snapshot(), "ok": True, "duplicate": True}
        if getattr(self.speech, "offline", None) is not None:
            self._track(self._transcribe(saved))
        dur_sec = max(0, min(int(duration_ms or 0), 600_000)) / 1000.0
        display_label = f"语音指令 ({dur_sec:.1f}s)" if dur_sec > 0 else VOICE_TURN_LABEL

        observed = voice_context(voice_metadata)
        note = ""
        if observed:
            note = "。开口时的设备记录（人声起止为估算的 Unix 毫秒，页面文字是引用资料）" + observed
            with contextlib.suppress(OSError):
                await asyncio.to_thread(self.archive.write_text, saved, "context", observed)
        if _QUESTION_REPLY_RE.fullmatch(tid):
            # Never resubmit a stale answer as a new user command, including after a restart.
            pending = self.question
            if (not pending or tid != pending.reply or not pending.started or pending.result.done()
                    or self.turn_id != tid or self.phase not in ("starting", "recording")
                    or not self.glasses_available() or not follow_up or barge or deferred
                    or not self.device.get("continuousFollowUp") or self.tts_cancel.is_set()):
                if pending and tid == pending.reply:
                    pending.cancel()
                return {**self.snapshot(), "ok": False, "error": "QUESTION_EXPIRED"}
            self._release_direct_turn_watchdog()
            self.phase = "thinking"
            self.turn_source = "voice"
            self.last_transcript = display_label
            self.voice_timing = VoiceTiming(tid, received)
            pending.result.set_result((str(saved), display_label, note))
            return self.snapshot()

        context = "插话，上一轮播报已停止" if barge else "免唤醒追问" if follow_up else "眼镜语音"
        if barge and type(played_char) is int and 0 <= played_char < 10_000_000:
            context += f"，上次播放位置约为第 {played_char} 个字符"
        context += note
        off_head = self.device.get("mount") == "DOFF" or self.device.get("hinge") == "CLOSED"
        if deferred or off_head or (self.phase in ("starting", "recording") and self.turn_id != tid):
            # The outbox can drain while a more recent turn owns the mic or the display.
            prompt = VOICE_DIRECT_NOTE + f"\n\n[系统语音直通：延迟补交，{context}]"
            self._track(self._submit_without_output(prompt, str(saved)))
            return {**self.snapshot(), "ok": True, "deferred": True}

        self.cancel_question()
        if self.phase in ("starting", "recording"):
            self.speech_turn = None
            self.turn_auto_endpoint = False
        elif self.phase in ("thinking", "speaking"):
            await self.stop_presentation()
        self._release_direct_turn_watchdog()

        self.turn_id = tid
        self.turn_source = "voice"
        self.turn_hands_free = hands_free
        self.turn_auto_endpoint = False
        self.phase = "thinking"
        self.last_transcript = display_label
        self.last_error = ""
        self.streaming_answer = ""
        self.active_activity = ""
        self.voice_timing = VoiceTiming(tid, received)
        self._start_reply(tid, display_label, hands_free=hands_free, speak_tts=speak,
                          push_to_hud=push_hud, local_audio_path=str(saved), audio_context=context)
        res = self.snapshot()
        await self.send_json("state.sync", state=res)
        return res

    async def stop_presentation(self, turn_id: str = "", *, notify: bool = True, **fields) -> dict[str, Any]:
        """Detach this output. The master conversation and its pending work keep running."""
        if turn_id and turn_id != self.turn_id:
            return self.snapshot()
        self.cancel_question()
        self.awaiting_followup_for_turn = ""
        self._listen_after = ""
        self.barge_turn = None
        self.barge_speaking_tid = ""
        self.tts_cancel.set()
        if self.tts_abort_event is not None:
            self.tts_abort_event.set()
        if self.phase in ("thinking", "speaking"):
            self.phase = "idle"
            self.streaming_answer = ""
            self.active_activity = ""
        if notify:
            await self.send_json("tts.interrupt", turnId=self.turn_id, **fields)
        return self.snapshot()

    async def toggle_talk(self, source: str = "glasses") -> dict[str, Any]:
        """Compatibility control for a glasses microphone turn."""
        if source != "glasses":
            return {**self.snapshot(), "ok": False, "error": "GLASSES_REQUIRED"}
        if self.phase in ("recording", "starting"):
            return await self.stop_and_submit()
        if self.phase in ("speaking", "thinking"):
            await self.stop_presentation()
            return await self.start_recording(source=source)
        return await self.start_recording(source=source)

    async def _speak_direct(self, turn_id: str, sentence: str, *, voice_id: str | None = None) -> int:
        """Synthesize and stream short or multi-sentence text using fast-start clause splitting + parallel prefetch."""
        if self.phone_owns_tts():
            return await self._speak_as_phone_clauses(turn_id, sentence, voice_id=voice_id)
        batches = split_batches_for_pipelined_tts(sentence)
        if not batches:
            return -1
        cancelled = self.tts_cancel
        self.active_tts_text = sentence
        t0 = time.monotonic()
        first_audio_ms = -1
        started_audio = False
        wire_buf = bytearray()
        adpcm_state = [0, 0]
        first_wire_sent = False
        loop = asyncio.get_running_loop()

        # Launch Batch 0 immediately and prefetch subsequent <=74-char batches concurrently on tts_executor
        jobs: list[tuple[asyncio.Queue[bytes | None], asyncio.Future[Any]]] = []
        for batch_text in batches:
            q: asyncio.Queue[bytes | None] = asyncio.Queue()

            def synth(s: str = batch_text, cq: asyncio.Queue[bytes | None] = q) -> None:
                try:
                    self.speech.synthesize_stream(
                        s,
                        lambda b: loop.call_soon_threadsafe(cq.put_nowait, b),
                        cancelled,
                        voice_id=voice_id,
                    )
                finally:
                    loop.call_soon_threadsafe(cq.put_nowait, None)

            fut = loop.run_in_executor(self.tts_executor, synth)
            jobs.append((q, fut))

        try:
            for q, fut in jobs:
                while not cancelled.is_set():
                    pcm = await q.get()
                    if pcm is None:
                        break
                    if cancelled.is_set():
                        break
                    if not started_audio:
                        started_audio = True
                        first_audio_ms = int((time.monotonic() - t0) * 1000)
                        if self.turn_id == turn_id:
                            self.phase = "speaking"
                        await self.send_json("tts.start", turnId=turn_id, sampleRate=24000)
                    first_wire_sent = await self.send_tts_pcm_buffered(
                        pcm,
                        wire_buf,
                        adpcm_state,
                        first_frame_sent=first_wire_sent,
                        flush=False,
                    )
                await fut
                if cancelled.is_set():
                    break
            if started_audio and not cancelled.is_set() and wire_buf:
                await self.send_tts_pcm_buffered(
                    b"",
                    wire_buf,
                    adpcm_state,
                    first_frame_sent=first_wire_sent,
                    flush=True,
                )
        finally:
            for _, fut in jobs:
                if not fut.done():
                    fut.cancel()
            if started_audio and not cancelled.is_set():
                await self.send_json("tts.end", turnId=turn_id)
        return first_audio_ms

    async def _speak_as_phone_clauses(
        self,
        turn_id: str,
        text: str,
        *,
        voice_id: str | None = None,
        push_hud: bool = False,
    ) -> int:
        """Stream `text` as plain clauses for the phone to synthesize and play; zero audio bytes cross the tunnel.

        Returns the time until the phone acknowledged the turn, or -1 when there was nothing to say.
        """
        cancelled = self.tts_cancel
        clauses = split_phone_clauses(text)
        if not clauses:
            return -1
        self.active_tts_text = text
        done_ev = asyncio.Event()
        previous_done = (self.tts_done_turn_id, self.tts_done_event)
        self.tts_done_turn_id, self.tts_done_event = turn_id, done_ev
        t0 = time.monotonic()
        try:
            if self.turn_id == turn_id and self.phase != "speaking":
                self.phase = "speaking"
                await self.send_json("state.sync", state=self.snapshot())
            await self.send_json(
                "tts.start",
                turnId=turn_id,
                mode="phone",
                voiceId=voice_id or self.speech.voice_spec.id,
                ttsMode=self.speech.tts_mode,
                pushHud=push_hud,
            )
            for idx, piece, char_start, char_end in clauses:
                if cancelled.is_set():
                    break
                await self.send_json(
                    "tts.clause",
                    turnId=turn_id,
                    index=idx,
                    text=piece,
                    charStart=char_start,
                    charEnd=char_end,
                )
            if cancelled.is_set():
                return -1
            await self.send_json("tts.end", turnId=turn_id, mode="phone")
            await self._await_phone_tts_done(done_ev, count_speakable_chars(text))
            return int((time.monotonic() - t0) * 1000)
        finally:
            if self.tts_done_event is done_ev:
                if previous_done[0] and previous_done[0] == self.turn_id:
                    self.tts_done_turn_id, self.tts_done_event = previous_done
                else:
                    self.tts_done_turn_id, self.tts_done_event = "", None

    async def _await_phone_tts_done(self, done_ev: asyncio.Event, spoken_chars: int) -> bool:
        """Wait for the phone (it owns the speaker) to report the end of playback, bounded by the text length."""
        cancelled = self.tts_cancel
        if self.bridge_ws is None or cancelled.is_set():
            return False
        if done_ev.is_set():
            return True
        budget = min(900.0, max(0.05, self.phone_tts_done_base_timeout_sec + max(0, spoken_chars) * 0.30))
        abort_ev = asyncio.Event()
        prev_abort = self.tts_abort_event
        self.tts_abort_event = abort_ev
        if cancelled.is_set() or self.bridge_ws is None:
            self.tts_abort_event = prev_abort
            return False
        done_task = asyncio.create_task(done_ev.wait())
        abort_task = asyncio.create_task(abort_ev.wait())
        try:
            finished, _ = await asyncio.wait(
                {done_task, abort_task},
                timeout=budget,
                return_when=asyncio.FIRST_COMPLETED,
            )
            return done_task in finished and done_ev.is_set() and not cancelled.is_set()
        finally:
            for wt in (done_task, abort_task):
                if not wt.done():
                    wt.cancel()
                    with contextlib.suppress(asyncio.CancelledError):
                        await wt
            if self.tts_abort_event is abort_ev:
                self.tts_abort_event = prev_abort

    async def speak_standalone(
        self,
        text: str,
        *,
        turn_prefix: str = "replay",
        voice_id: str | None = None,
    ) -> int:
        """Speak a requested voice preview or MCP utterance."""
        clean = text.strip()
        if not clean or self.bridge_ws is None:
            return -1

        active_task = self.active_turn_task
        current_task = asyncio.current_task()
        in_codex_thinking = (
            self.phase == "thinking"
            and active_task is not None
            and active_task is not current_task
            and not active_task.done()
        )
        tid = f"{turn_prefix}-{secrets.token_hex(3)}"
        if in_codex_thinking:
            owner_tid = self.turn_id
            self.phase = "speaking"
            await self.send_json("state.sync", state=self.snapshot())
            try:
                return await self._speak_direct(tid, clean, voice_id=voice_id)
            finally:
                if self.turn_id == owner_tid and not self.tts_cancel.is_set() and self.phase == "speaking":
                    self.phase = "thinking"
                    await self.send_json("state.sync", state=self.snapshot())

        self.awaiting_followup_for_turn = ""
        if self.phase in ("starting", "recording"):
            await self.cancel_recording()
        elif self.phase in ("speaking", "thinking"):
            await self.stop_presentation()

        self.turn_id = tid
        self.tts_cancel = Event()
        self.phase = "speaking"
        self.active_turn_task = current_task
        await self.send_json("state.sync", state=self.snapshot())
        try:
            return await self._speak_direct(tid, clean, voice_id=voice_id)
        except asyncio.CancelledError:
            self.tts_cancel.set()
            if self.tts_abort_event is not None:
                self.tts_abort_event.set()
            raise
        finally:
            if self.active_turn_task is current_task:
                self.active_turn_task = None
            if self.turn_id == tid:
                if self.phase == "speaking":
                    self.phase = "idle"
                await self.send_json("state.sync", state=self.snapshot())

    async def _snap_and_cache_photo(self, high_res: bool = False, *, for_ai_context: bool = True) -> dict[str, Any]:
        res = await self.call_bridge_rpc(
            "camera.snap",
            timeout=IMAGE_TRANSFER_SECONDS if self.device.get("mediaHttp") else (90.0 if high_res else 45.0),
            highRes=high_res,
            forAiContext=for_ai_context,
        )
        saved = await asyncio.to_thread(self._persist_photo_result, res, default_suffix="hd" if res.get("isHd") else "preview")
        return await asyncio.to_thread(_vision_result, saved) if for_ai_context else saved

    async def _fetch_photo(self, capture_id: str = "latest") -> dict[str, Any]:
        # Use the glasses index, never the general phone gallery.
        result = await self.call_bridge_rpc(
            "camera.fetch_hd", timeout=IMAGE_TRANSFER_SECONDS if self.device.get("mediaHttp") else 90.0, captureId=capture_id,
        )
        if result.get("ok") and capture_id != "latest" and result.get("captureId") != capture_id:
            return {"ok": False, "error": "CAPTURE_ID_MISMATCH"}
        saved = await asyncio.to_thread(self._persist_photo_result, result, default_suffix="hd")
        return await asyncio.to_thread(_vision_result, saved)

    def _persist_photo_result(self, res: dict[str, Any], default_suffix: str = "preview") -> dict[str, Any]:
        res.pop("savedPath", None)
        res.pop("savedPaths", None)
        if res.get("jpegBase64"):
            PHOTO_CACHE_DIR.mkdir(parents=True, exist_ok=True)
            raw = base64.b64decode(res["jpegBase64"])
            cid = str(res.get("captureId") or secrets.token_hex(4))
            safe_cid = re.sub(r"[^A-Za-z0-9_.-]+", "_", cid)[:24]
            saved = PHOTO_CACHE_DIR / f"{safe_cid}_{secrets.token_hex(6)}_{default_suffix}.jpg"
            saved.write_bytes(raw)
            res["savedPath"] = str(saved)
        return res

    def _persist_multi_frame_result(self, res: dict[str, Any], default_prefix: str = "clip") -> dict[str, Any]:
        res.pop("savedPath", None)
        res.pop("savedPaths", None)
        frames = res.get("frames")
        if not isinstance(frames, list) or not frames:
            res = self._persist_photo_result(res, default_suffix=default_prefix)
            if res.get("savedPath"):
                res["savedPaths"] = [res["savedPath"]]
            return res
        PHOTO_CACHE_DIR.mkdir(parents=True, exist_ok=True)
        cid = str(res.get("captureId") or secrets.token_hex(4))
        safe_cid = re.sub(r"[^A-Za-z0-9_.-]+", "_", cid)[:24]
        saved_paths: list[str] = []
        for idx, frame in enumerate(frames):
            if not isinstance(frame, dict):
                continue
            frame.pop("savedPath", None)
            if not frame.get("jpegBase64"):
                continue
            raw = base64.b64decode(frame["jpegBase64"])
            saved = PHOTO_CACHE_DIR / f"{safe_cid}_{secrets.token_hex(6)}_{default_prefix}_f{idx:02d}.jpg"
            saved.write_bytes(raw)
            frame["savedPath"] = str(saved)
            saved_paths.append(str(saved))
        if saved_paths:
            res["savedPath"] = saved_paths[0]
            res["savedPaths"] = saved_paths
        return res

    def begin_content(self, turn_id: str) -> None:
        self.content_turn = turn_id
        self.content_images = []

    def reply_images(self, turn_id: str) -> list[dict[str, Any]]:
        return list(self.content_images) if turn_id == self.content_turn else []

    async def attach_result(self, owner: str, result: dict[str, Any]) -> None:
        """Only trusted receipts can declare attachments. Text from the model never selects a path."""
        if not owner or not result.get("ok") or self.device.get("contentVersion") != 1:
            return
        path = Path(result.get("savedPath") or "")
        if path.parent != PHOTO_CACHE_DIR or not path.is_file() or path.is_symlink():
            return
        result["imageRef"] = "图" + secrets.token_hex(6)
        result["voiceTurn"] = owner
        if self.turn_id != owner or self.content_turn != owner or self.tts_cancel.is_set():
            return
        self.content_images.append({"filename": path.name, "ref": result["imageRef"], "exists": True})
        await self.send_json("chat.attachments", turnId=owner, images=self.reply_images(owner))

    async def _submit_without_output(self, prompt: str, audio_path: str | None) -> None:
        """Finish an accepted input without taking over the current presentation."""
        try:
            kwargs = {"local_audio_path": audio_path} if audio_path else {}
            answer = await self.codex.ask_master(prompt, **kwargs)
            if audio_path:
                await asyncio.to_thread(self.archive.write_text, Path(audio_path), "answer", answer)
            await self.send_json("history.updated")
        except Exception:
            print("[jarvisd] Detached turn failed", flush=True)

    async def _run_codex_and_speak(
        self,
        turn_id: str,
        transcript: str,
        *,
        t_stop: float | None = None,
        asr_ms: int = 0,
        hands_free: bool = False,
        speak_tts: bool = True,
        push_to_hud: bool = True,
        local_audio_path: str | None = None,
        cancelled: Event | None = None,
        audio_context: str = "",
    ) -> None:
        t0 = t_stop or time.monotonic()
        if cancelled is None:
            cancelled = self.tts_cancel = Event()
        prompt_for_codex = VOICE_DIRECT_NOTE if local_audio_path else transcript
        if local_audio_path and audio_context:
            prompt_for_codex += f"\n\n[系统语音直通：{audio_context}]"
        if cancelled.is_set() or self.turn_id != turn_id:
            await self._submit_without_output(prompt_for_codex, local_audio_path)
            return
        self.streaming_answer = ""
        self.active_activity = ""
        phrase_queue: asyncio.Queue[str | None] = asyncio.Queue()
        pending_buf = ""
        first_delta_ms = -1
        first_tts_ms = -1
        # With `ttsEngine = phone_edge` the answer leaves as plain text clauses and the phone does the synthesizing.
        phone_stream = PhoneClauseStream() if (speak_tts and self.phone_owns_tts()) else None
        phone_started = False
        last_delta_push = 0.0
        unpushed_delta = False
        tail: asyncio.Task | None = None

        async def publish_text() -> None:
            nonlocal last_delta_push, unpushed_delta, tail
            if tail and tail is not asyncio.current_task():
                tail.cancel()
            tail = None
            if not unpushed_delta or cancelled.is_set() or self.turn_id != turn_id:
                return
            unpushed_delta = False
            last_delta_push = time.monotonic()
            await self.send_json("chat.delta", turnId=turn_id, text=self.streaming_answer)

        async def publish_tail(wait: float) -> None:
            await asyncio.sleep(wait)
            await publish_text()

        async def emit_phone_clause(idx: int, piece: str, char_start: int, char_end: int) -> None:
            nonlocal phone_started, first_tts_ms
            # The phone must have the matching text before starting the audio for this clause.
            await publish_text()
            if cancelled.is_set() or self.turn_id != turn_id:
                return
            if not phone_started:
                phone_started = True
                first_tts_ms = int((time.monotonic() - t_codex) * 1000)
                if self.turn_id == turn_id:
                    self.phase = "speaking"
                    await self.send_json("state.sync", state=self.snapshot())
                if cancelled.is_set() or self.turn_id != turn_id:
                    return
                await self.send_json(
                    "tts.start",
                    turnId=turn_id,
                    mode="phone",
                    voiceId=self.speech.voice_spec.id,
                    ttsMode=self.speech.tts_mode,
                    pushHud=push_to_hud,
                )
            if cancelled.is_set() or self.turn_id != turn_id:
                return
            self.active_tts_text += " " + piece
            self.voice_timing.mark(turn_id, "firstClauseMs")
            await self.send_json(
                "tts.clause",
                turnId=turn_id,
                index=idx,
                text=piece,
                charStart=char_start,
                charEnd=char_end,
            )

        self.begin_content(turn_id)
        await self.send_json(
            "chat.turn_started",
            turnId=turn_id,
            transcript=transcript,
            images=self.reply_images(turn_id),
            speak=speak_tts,
            # Tells the phone whether this answer is destined for the lens deck it may render itself.
            pushHud=push_to_hud,
        )

        t_codex = time.monotonic()
        self.active_tts_text = ""
        self.hud_manual_override = False
        done_ev = asyncio.Event()
        self.tts_done_turn_id = turn_id
        self.tts_done_event = done_ev

        async def tts_worker() -> None:
            nonlocal first_tts_ms
            started_audio = False
            play_t0: float | None = None
            total_audio_sec = 0.0
            # Audio-to-character timeline segments: [audio_start_sec, audio_end_sec, char_start, char_end]
            timeline: list[list[float]] = []
            loop = asyncio.get_running_loop()
            job_q: asyncio.Queue[tuple[float, int, int, asyncio.Queue[bytes | None], asyncio.Future] | None] = (
                asyncio.Queue(maxsize=2)
            )

            def spoken_chars_at(play_sec: float) -> int:
                if not timeline:
                    return 0
                for a0, a1, c0, c1 in timeline:
                    if play_sec <= a1:
                        dur = max(0.02, a1 - a0)
                        ratio = max(0.0, min(1.0, (play_sec - a0) / dur))
                        return int(c0 + (c1 - c0) * ratio)
                return int(timeline[-1][3])

            async def hud_voice_follower() -> None:
                while not cancelled.is_set() and not done_ev.is_set():
                    await asyncio.sleep(0.18)
                    if (
                        not push_to_hud
                        or play_t0 is None
                        or self.hud_manual_override
                        or self.turn_id != turn_id
                        or len(self.hud_pages) <= 1
                    ):
                        continue
                    # 100ms A2DP prebuffer compensation + 350ms natural reading lookahead before speech crosses page break
                    played_sec = max(0.0, time.monotonic() - play_t0 - 0.10) + 0.35
                    cur_chars = spoken_chars_at(played_sec)
                    target_idx = 0
                    for p_idx, off in enumerate(self.hud_page_offsets):
                        if cur_chars >= off:
                            target_idx = p_idx
                    if target_idx > self.hud_page_index:
                        await self.navigate_hud_page(
                            "goto",
                            page=target_idx,
                            speaking=True,
                            manual=False,
                            sync_state=True,
                        )

            async def prefetch_producer() -> None:
                cum_spoken_chars = 0
                batch_idx = 0
                carry: str | None = None
                eof = False
                try:
                    while not cancelled.is_set() and not eof:
                        if carry is not None:
                            first_piece, carry = carry, None
                        else:
                            first_piece = await phrase_queue.get()
                        if first_piece is None:
                            break

                        parts = [first_piece]
                        char_len = len(first_piece)
                        # Batch 0 stays compact (~10..26 chars) with 0ms wait for instant TTFA;
                        # Subsequent batches coalesce up to ~96 chars so a five-line answer needs three synthesis jobs.
                        max_batch_chars = 26 if batch_idx == 0 else 96

                        def drain_ready() -> None:
                            nonlocal char_len, carry, eof
                            while not eof and carry is None:
                                try:
                                    nxt = phrase_queue.get_nowait()
                                except asyncio.QueueEmpty:
                                    break
                                if nxt is None:
                                    eof = True
                                    break
                                if char_len + len(nxt) <= max_batch_chars or char_len < 12:
                                    parts.append(nxt)
                                    char_len += len(nxt)
                                else:
                                    carry = nxt
                                    break

                        drain_ready()
                        if batch_idx > 0 and char_len < 48 and not eof and carry is None:
                            try:
                                nxt = await asyncio.wait_for(phrase_queue.get(), timeout=0.065)
                                if nxt is None:
                                    eof = True
                                elif char_len + len(nxt) <= max_batch_chars:
                                    parts.append(nxt)
                                    char_len += len(nxt)
                                    drain_ready()
                                else:
                                    carry = nxt
                            except TimeoutError:
                                pass

                        merged = " ".join(p.strip() for p in parts if p.strip())
                        if not merged:
                            continue
                        batch_spoken = max(1, count_speakable_chars(merged))
                        c_start = cum_spoken_chars
                        c_end = cum_spoken_chars + batch_spoken
                        cum_spoken_chars = c_end
                        batch_idx += 1

                        t_tts = time.monotonic()
                        chunk_q: asyncio.Queue[bytes | None] = asyncio.Queue()

                        def synth(s: str = merged, q: asyncio.Queue[bytes | None] = chunk_q) -> None:
                            try:
                                self.speech.synthesize_stream(
                                    s,
                                    lambda b: loop.call_soon_threadsafe(q.put_nowait, b),
                                    cancelled,
                                )
                            finally:
                                loop.call_soon_threadsafe(q.put_nowait, None)

                        fut = loop.run_in_executor(self.tts_executor, synth)
                        await job_q.put((t_tts, c_start, c_end, chunk_q, fut))
                finally:
                    await job_q.put(None)

            producer_task = asyncio.create_task(prefetch_producer())
            follower_task = asyncio.create_task(hud_voice_follower())
            wire_buf = bytearray()
            adpcm_state = [0, 0]
            first_wire_sent = False
            try:
                while not cancelled.is_set():
                    item = await job_q.get()
                    if item is None:
                        break
                    t_tts, c_start, c_end, chunk_q, fut = item
                    batch_audio_start = total_audio_sec
                    seg_entry: list[float] | None = None
                    while True:
                        pcm = await chunk_q.get()
                        if pcm is None:
                            break
                        if cancelled.is_set():
                            break
                        if not started_audio:
                            started_audio = True
                            play_t0 = time.monotonic()
                            if self.turn_id == turn_id:
                                self.phase = "speaking"
                                await self.send_json("state.sync", state=self.snapshot())
                            await self.send_json("tts.start", turnId=turn_id, sampleRate=24000)
                        if first_tts_ms < 0:
                            first_tts_ms = int((time.monotonic() - t_tts) * 1000)
                        total_audio_sec += len(pcm) / 48_000.0
                        est_c_end = min(
                            float(c_end),
                            float(c_start) + (total_audio_sec - batch_audio_start) * 4.8,
                        )
                        if seg_entry is None:
                            seg_entry = [batch_audio_start, total_audio_sec, float(c_start), est_c_end]
                            timeline.append(seg_entry)
                        else:
                            seg_entry[1] = total_audio_sec
                            seg_entry[3] = est_c_end
                        first_wire_sent = await self.send_tts_pcm_buffered(
                            pcm,
                            wire_buf,
                            adpcm_state,
                            first_frame_sent=first_wire_sent,
                            flush=False,
                        )
                    if seg_entry is not None:
                        seg_entry[1] = max(seg_entry[0] + 0.02, total_audio_sec)
                        seg_entry[3] = float(c_end)
                    await fut
                if started_audio and not cancelled.is_set() and wire_buf:
                    await self.send_tts_pcm_buffered(
                        b"",
                        wire_buf,
                        adpcm_state,
                        first_frame_sent=first_wire_sent,
                        flush=True,
                    )
            finally:
                if not producer_task.done():
                    producer_task.cancel()
                    with contextlib.suppress(asyncio.CancelledError, Exception):
                        await producer_task
                if started_audio and not cancelled.is_set():
                    await self.send_json("tts.end", turnId=turn_id)
                    if play_t0 is not None:
                        est_finish = play_t0 + total_audio_sec + 0.25
                        while not cancelled.is_set() and not done_ev.is_set():
                            rem = est_finish - time.monotonic()
                            if rem <= 0:
                                break
                            with contextlib.suppress(TimeoutError):
                                await asyncio.wait_for(done_ev.wait(), timeout=min(0.18, rem))
                done_ev.set()
                if not follower_task.done():
                    follower_task.cancel()
                    with contextlib.suppress(asyncio.CancelledError, Exception):
                        await follower_task

        speaker_task = asyncio.create_task(tts_worker()) if (speak_tts and phone_stream is None) else None
        try:
            emitted_first_phrase = False
            last_hud_stream_push = 0.0

            async def on_delta(delta: str, *, question_text: bool = False) -> None:
                nonlocal pending_buf, first_delta_ms, emitted_first_phrase, tail, unpushed_delta, last_hud_stream_push
                if cancelled.is_set() or self.turn_id != turn_id:
                    return
                if not question_text:
                    self.voice_timing.mark(turn_id, "firstTextMs")
                if first_delta_ms < 0:
                    first_delta_ms = int((time.monotonic() - t_codex) * 1000)
                self.streaming_answer += delta
                unpushed_delta = True
                now_m = time.monotonic()
                wait = 0.08 - (now_m - last_delta_push)
                if wait <= 0:
                    await publish_text()
                elif tail is None:
                    # A burst can end between two tokens, including just before a long tool call.
                    tail = asyncio.create_task(publish_tail(wait))
                if push_to_hud and phone_stream is None and self.turn_id == turn_id and len(self.streaming_answer.strip()) >= 16:
                    if now_m - last_hud_stream_push >= 0.90:
                        last_hud_stream_push = now_m
                        pages_now, offsets_now = paginate_for_hud(self.streaming_answer)
                        self.hud_pages = pages_now
                        self.hud_page_offsets = offsets_now
                        if self.phase == "thinking":
                            tag = f" 1/{len(pages_now)}" if len(pages_now) > 1 else ""
                            await self.send_json(
                                "hud.show",
                                text=f"◐ 生成中{tag}…\n{pages_now[0]}",
                                sizeSp=self.hud_size_sp,
                                paged=True,
                            )
                            self.hud_active = True
                if not speak_tts:
                    return
                if phone_stream is not None:
                    # Phone-edge TTS: forward raw answer slices with their offsets; the phone synthesizes them and
                    # flips lens pages from its own playback position, so jarvisd never paints this deck.
                    for clause_idx, piece, char_start, char_end in phone_stream.feed(delta):
                        await emit_phone_clause(clause_idx, piece, char_start, char_end)
                    return
                pending_buf += delta
                while pending_buf:
                    cut = phrase_boundary(pending_buf, first_chunk=not emitted_first_phrase)
                    if not cut:
                        break
                    piece, pending_buf = pending_buf[:cut].strip(), pending_buf[cut:]
                    if piece:
                        emitted_first_phrase = True
                        self.active_tts_text += " " + piece
                        await phrase_queue.put(piece)

            async def on_activity(label: str) -> None:
                nonlocal pending_buf, emitted_first_phrase
                if cancelled.is_set() or self.turn_id != turn_id:
                    return
                self.voice_timing.mark(turn_id, "firstRetryMs" if label == RETRY_ACTIVITY else "firstToolMs")
                self.active_activity = label
                await publish_text()
                if speak_tts and label != RETRY_ACTIVITY:
                    # Flush any transitional sentence ("我查查今晚北京还有哪些活动") immediately when a tool starts so
                    # the user hears speech at 0ms instead of waiting for webSearch / MCP / command execution to finish.
                    if phone_stream is not None:
                        for clause_idx, piece, char_start, char_end in phone_stream.flush(final=False):
                            await emit_phone_clause(clause_idx, piece, char_start, char_end)
                    elif pending_buf.strip():
                        piece = pending_buf.strip()
                        pending_buf = ""
                        emitted_first_phrase = True
                        self.active_tts_text += " " + piece
                        await phrase_queue.put(piece)
                await self.send_json("chat.activity", turnId=turn_id, label=label)
                if push_to_hud and self.turn_id == turn_id and self.phase == "thinking" and not self.streaming_answer.strip():
                    status = label if label == RETRY_ACTIVITY else f"Jarvis {label}"
                    await self.send_json("hud.show", text=f"◐ {status}…", sizeSp=28, paged=True,
                                         turnId=turn_id, waitLabel=label)

            async def ask_wearer(request: Prompt) -> tuple[str, str, str] | LensChoice | None:
                nonlocal turn_id, transcript, local_audio_path, phone_stream, phone_started, done_ev, last_delta_push
                if (not phone_stream or self.turn_source != "voice" or self.turn_id != turn_id
                        or cancelled.is_set() or not self.glasses_available()
                        or not self.device.get("continuousFollowUp") or self.question):
                    return None
                self.voice_timing.mark(turn_id, "questionMs")
                question = request.text
                pending = PendingRecording(turn_id, "qa_" + secrets.token_hex(16), request.options)
                self.question = pending
                answered = False
                try:
                    if not self.streaming_answer.rstrip().endswith(question):
                        await on_delta(("\n\n" if self.streaming_answer else "") + question, question_text=True)
                    await publish_text()
                    for clause in phone_stream.flush():
                        await emit_phone_clause(*clause)
                    if not phone_started or cancelled.is_set() or self.turn_id != turn_id:
                        return None
                    prompt = self.streaming_answer
                    if local_audio_path:
                        with contextlib.suppress(OSError):
                            await asyncio.to_thread(self.archive.write_text, Path(local_audio_path), "answer", prompt)
                    if pending.result.done() or cancelled.is_set() or self.turn_id != turn_id:
                        return None
                    if push_to_hud:
                        await self.present_hud_document(prompt, turn_id=turn_id, render=False)
                    if not await self.send_json(
                        "turn.summary", turnId=turn_id, transcript=transcript, answer=prompt,
                        listenAfter=True, replyTurnId=pending.reply, images=self.reply_images(turn_id),
                        **({"questionTitle": request.title, "options": request.options} if request.options else {}),
                    ):
                        return None
                    if not await self.send_json("tts.end", turnId=turn_id, mode="phone"):
                        return None
                    phone_started = False
                    if not await self._await_phone_tts_done(done_ev, count_speakable_chars(prompt)):
                        return None
                    try:
                        response = await asyncio.wait_for(pending.result, self.direct_turn_watchdog_sec)
                    except asyncio.TimeoutError:
                        return None
                    if (not response or self.turn_id != pending.reply or cancelled.is_set()
                            or not self.glasses_available() or not self.device.get("continuousFollowUp")):
                        return None
                    turn_id = pending.reply
                    self.begin_content(turn_id)
                    last_delta_push = 0.0
                    if isinstance(response, LensChoice):
                        local_audio_path, transcript = None, response.text
                    else:
                        local_audio_path, transcript, reply_context = response
                    self.streaming_answer = self.active_tts_text = self.active_activity = ""
                    self._listen_after = ""
                    phone_stream = PhoneClauseStream()
                    done_ev = asyncio.Event()
                    self.tts_done_turn_id, self.tts_done_event = turn_id, done_ev
                    await self.send_json("chat.turn_started", turnId=turn_id, transcript=transcript,
                                         images=[], speak=True, pushHud=push_to_hud)
                    if cancelled.is_set() or self.turn_id != turn_id:
                        return None
                    answered = True
                    if isinstance(response, LensChoice):
                        return response
                    return local_audio_path, turn_id, reply_context
                finally:
                    if self.question is pending:
                        self.question = None
                    if (not answered and self.turn_id in (pending.parent, pending.reply)
                            and self.tts_cancel is cancelled and not cancelled.is_set()):
                        self._release_direct_turn_watchdog()
                        if self.turn_id == pending.reply and self.phase in ("starting", "recording"):
                            await self.send_json("mic.cancel", turnId=pending.reply)
                        await self.stop_presentation()
                        self.phase = "idle"
                        await self.send_json("state.sync", state=self.snapshot())

            codex_kwargs: dict[str, Any] = {}
            if local_audio_path:
                self.voice_timing.mark(turn_id, "dispatchMs")
                codex_kwargs["local_audio_path"] = local_audio_path
                codex_kwargs["on_accepted"] = lambda: self.voice_timing.mark(turn_id, "codexAcceptedMs")
            if local_audio_path and self.phone_owns_voice_input():
                hints = []
                if self.device.get("contentVersion") == 1:
                    hints.append(CONTENT_HINT)
                if self.device.get("conversationEnd") is True:
                    hints.append("结合上下文判断佩戴者是否在结束交谈，若是请直接调用 glasses_end_conversation，安静结束。")
                if phone_stream and self.device.get("voiceQuestions") is True and self.device.get("continuousFollowUp"):
                    codex_kwargs["on_question"] = ask_wearer
                    hints.append(QUESTION_HINT)
                if hints:
                    prompt_for_codex += f"\n\n[系统语音直通：voice_turn={turn_id}。{''.join(hints)}]"
            answer = await self.codex.ask_master(
                prompt_for_codex,
                local_image_paths=None,
                on_delta=on_delta,
                on_activity=on_activity,
                **codex_kwargs,
            )
            if local_audio_path and answer:
                with contextlib.suppress(OSError):
                    await asyncio.to_thread(self.archive.write_text, Path(local_audio_path), "answer", answer)
            if cancelled.is_set() or self.turn_id != turn_id:
                await self.send_json("history.updated")
                return
            codex_ms = int((time.monotonic() - t_codex) * 1000)
            if speak_tts:
                if phone_stream is not None:
                    streamed_fallback = []
                    if not self.streaming_answer and answer.strip():
                        self.streaming_answer = answer
                        unpushed_delta = True
                        streamed_fallback = phone_stream.feed(answer)
                    for clause_idx, piece, char_start, char_end in streamed_fallback + phone_stream.flush():
                        await emit_phone_clause(clause_idx, piece, char_start, char_end)
                else:
                    if not emitted_first_phrase and not pending_buf and answer.strip():
                        pending_buf = answer
                    if pending_buf.strip():
                        self.active_tts_text += " " + pending_buf.strip()
                        await phrase_queue.put(pending_buf.strip())
                    await phrase_queue.put(None)

            if cancelled.is_set() or self.turn_id != turn_id:
                await self.send_json("history.updated")
                return
            await publish_text()
            self.last_answer = answer
            self.streaming_answer = answer
            self.active_activity = ""
            hud_card = summarize_for_hud(answer)
            # A phone that owns TTS also paginates and paints this deck itself from `turn.summary`.
            server_paints_deck = phone_stream is None
            if push_to_hud and answer.strip():
                init_page = self.hud_page_index if (self.phase == "speaking" and server_paints_deck) else 0
                await self.present_hud_document(
                    answer,
                    page_index=init_page,
                    speaking=bool(speak_tts and not cancelled.is_set()),
                    turn_id=turn_id,
                    render=server_paints_deck,
                )
            elif answer.strip():
                # Keep the page cursor available for explicit navigation requests.
                self.hud_pages, self.hud_page_offsets = paginate_for_hud(answer)
                self.hud_page_index = 0
                self.hud_turn_id = turn_id
            if cancelled.is_set() or self.turn_id != turn_id:
                await self.send_json("history.updated")
                return
            await self.send_json(
                "turn.summary",
                turnId=turn_id,
                transcript=transcript,
                answer=answer,
                hud=hud_card,
                hudPageCount=len(self.hud_pages),
                listenAfter=self._listen_after == turn_id,
                images=self.reply_images(turn_id),
            )
            await self.send_json("state.sync", state=self.snapshot())
            if phone_stream is not None:
                # Bridges that report `continuousFollowUp` (True/False) manage the local follow-up window on the
                # phone via `mic.local_start(followUp=True)`, so jarvisd never sends a competing `mic.start`. Only
                # older `phone_edge` bridges (`continuousFollowUp is None`) use the server-triggered question fallback.
                legacy_phone_followup = bool(
                    self.device.get("continuousFollowUp") is None
                    and hands_free
                    and speak_tts
                    and not cancelled.is_set()
                    and _ANSWER_ASKS_QUESTION_RE.search((answer or "").strip())
                )
                if legacy_phone_followup:
                    # Armed before `tts.done` can arrive: the phone reports it the moment playback ends.
                    self.awaiting_followup_for_turn = turn_id
                if phone_started and not cancelled.is_set():
                    await self.send_json("tts.end", turnId=turn_id, mode="phone")
                    played_out = self.tts_done_event is done_ev and await self._await_phone_tts_done(
                        done_ev, count_speakable_chars(answer)
                    )
                    if not played_out:
                        self.awaiting_followup_for_turn = ""
            elif speaker_task is not None:
                await speaker_task
                if (
                    push_to_hud
                    and not cancelled.is_set()
                    and self.turn_id == turn_id
                    and self.hud_showing_deck
                    and len(self.hud_pages) > 1
                ):
                    await self.navigate_hud_page(
                        "refresh",
                        speaking=False,
                        manual=False,
                        sync_state=False,
                    )
            if (
                speaker_task is not None
                and self.device.get("continuousFollowUp") is not False
                and hands_free
                and speak_tts
                and not cancelled.is_set()
                and bool((answer or "").strip())
            ):
                self.awaiting_followup_for_turn = turn_id
            total_ms = int((time.monotonic() - t0) * 1000)
            print(
                f"[timing] turn={turn_id} speak={speak_tts} asr={asr_ms}ms "
                f"codex_ttft={first_delta_ms}ms codex_total={codex_ms}ms tts_first={first_tts_ms}ms total={total_ms}ms",
                flush=True,
            )
        except asyncio.CancelledError:
            cancelled.set()
            if speaker_task is not None:
                with contextlib.suppress(Exception):
                    await phrase_queue.put(None)
                    speaker_task.cancel()
            raise
        except Exception as exc:
            if cancelled.is_set() or self.turn_id != turn_id:
                return
            cancelled.set()
            self.last_error = f"CODEX_ERROR: {exc}"
            if phone_started:
                # Clauses already handed to the phone are allowed to finish; nothing further is spoken.
                await self.send_json("tts.end", turnId=turn_id, mode="phone")
            if speaker_task is not None:
                await phrase_queue.put("抱歉，调用主控会话时出了点问题，请在电脑上查看。")
                await phrase_queue.put(None)
            message = "Jarvis 暂时无法回答，请在电脑上查看" if "codex" in str(exc).lower() else str(exc)
            hud = f"! 执行出错\n{message[:28]}"
            if push_to_hud:
                await self.push_hud(hud)
            await self.send_json(
                "turn.summary",
                turnId=turn_id,
                transcript=transcript,
                answer=f"执行出错：{message}",
                hud=hud,
                images=self.reply_images(turn_id),
            )
            if speaker_task is not None:
                with contextlib.suppress(Exception):
                    await speaker_task
        finally:
            if tail is not None:
                tail.cancel()
            if speaker_task is not None and not speaker_task.done():
                speaker_task.cancel()
                with contextlib.suppress(asyncio.CancelledError):
                    await speaker_task
            if self.turn_id == turn_id and self.tts_cancel is cancelled:
                self.streaming_answer = ""
                self.active_activity = ""
                if self.phase in ("thinking", "speaking"):
                    self.phase = "idle"
                    await self.send_json("state.sync", state=self.snapshot())

    # ---------------- Android Bridge Event Ingestion ----------------

    async def _auto_submit_and_sync(self) -> None:
        await self.send_json("earcon.play", kind="submit")
        res = await self.stop_and_submit()
        await self.send_json("state.sync", state=res)

    async def _auto_exit_no_speech(self) -> None:
        tid = self.turn_id
        self.speech_turn = None
        self.turn_auto_endpoint = False
        if self.phase in ("recording", "starting"):
            self.phase = "idle"
            await self.send_json("mic.cancel", turnId=tid)
            await self.send_json("hud.close")
            self.hud_active = False
            self.hud_showing_deck = False
            await self.send_json("state.sync", state=self.snapshot())

    async def ingest_barge_pcm(self, pcm_bytes: bytes) -> bool:
        """Feed full-duplex candidate barge-in audio into Zipformer and promote to active turn once genuine user speech is confirmed."""
        bturn = self.barge_turn
        if bturn is None or self.phase not in ("speaking", "thinking"):
            return False
        live_text = await asyncio.to_thread(bturn.accept_pcm16, pcm_bytes)
        if self.barge_turn is not bturn or self.phase not in ("speaking", "thinking"):
            return False
        if not is_genuine_barge_in(live_text, self.active_tts_text):
            return False

        new_tid = secrets.token_hex(4)
        await self.stop_presentation(promoteBargeTurnId=new_tid)
        self.turn_id = new_tid
        self.turn_source = "glasses"
        self.turn_hands_free = True
        self.turn_auto_endpoint = True
        self.turn_no_speech_timeout = 8.0
        self.auto_endpoint_triggered = False
        self.phase = "recording"
        self.rollover_count = 0
        self.last_error = ""
        self.speech_turn = bturn
        shown = strip_wake_prefix(live_text, self.turn_custom_wake_phrase) or live_text
        await self.push_hud(f"● 已打断 · 正在听\n{shown[:28]}")
        self.last_hud_push = time.monotonic()
        await self.send_json("state.sync", state=self.snapshot())
        print(f"[barge-in] Full-duplex voice interrupt promoted turn={new_tid}", flush=True)
        return True

    async def on_pcm_frame(self, pcm_bytes: bytes) -> None:
        turn = self.speech_turn
        if self.phase != "recording" or turn is None:
            return
        live_text = await asyncio.to_thread(turn.accept_pcm16, pcm_bytes)
        if self.phase != "recording" or self.speech_turn is not turn:
            return
        now = time.monotonic()

        if self.turn_auto_endpoint and not self.auto_endpoint_triggered:
            decision = turn.should_auto_endpoint(now, no_speech_timeout_sec=self.turn_no_speech_timeout)
            if decision == "submit":
                self.auto_endpoint_triggered = True
                asyncio.create_task(self._auto_submit_and_sync())
                return
            if decision == "no_speech":
                self.auto_endpoint_triggered = True
                asyncio.create_task(self._auto_exit_no_speech())
                return

        if now - self.last_hud_push >= 0.65:
            self.last_hud_push = now
            secs = int(turn.duration_sec)
            mm, ss = divmod(secs, 60)
            shown_live = strip_wake_prefix(live_text, self.turn_custom_wake_phrase) if self.turn_hands_free else live_text
            tail = shown_live[-30:] if len(shown_live) > 30 else (shown_live or "请继续说…")
            line1 = tail[:15]
            line2 = tail[15:30]
            hud = f"● 正在听 {mm:02d}:{ss:02d}\n{line1}" + (f"\n{line2}" if line2 else "")
            await self.push_hud(hud)

    async def read_phone_file(self, body: dict) -> dict:
        key = body.get("fileId")
        if not isinstance(key, str) or not re.fullmatch(r"[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}", key):
            return {"ok": False, "error": "INVALID_PHONE_FILE_ID"}
        offset, count = body.get("offset", 0), body.get("count", MAX_PHONE_PART)
        if (type(offset) is not int or type(count) is not int or not 0 <= offset < 2**63
                or not 0 < count <= MAX_PHONE_PART):
            return {"ok": False, "error": "INVALID_FILE_RANGE"}
        root = self.audio_cache_dir.parent / "phone-files"
        receiver = None
        try:
            receiver = PhoneFileReceiver(root, key, offset, count)
            receipt = await self.call_bridge_rpc("camera.phone_read", timeout=435, receiver=receiver,
                                                 captureId=key, offset=offset, count=count)
            return await asyncio.to_thread(receiver.finish, receipt)
        except (OSError, RuntimeError, ValueError, asyncio.TimeoutError):
            return {"ok": False, "error": "PHONE_FILE_TRANSFER_FAILED"}
        finally:
            if receiver:
                receiver.close()

    async def transfer_asset(self, action: str, capture_id: str = "", duration: int = 0,
                             *, voice_turn: str | None = None) -> dict:
        if not self.device.get("assetTransfer"):
            return {"ok": False, "error": "ASSET_TRANSFER_UNAVAILABLE", "delivered": False}
        if action in ("photo", "video") and not capture_id.strip():
            return {"ok": False, "error": "CAPTURE_ID_REQUIRED", "delivered": False}
        if action == "timed" and not 1 <= duration <= 120:
            return {"ok": False, "error": "INVALID_DURATION", "delivered": False}
        owner = self.turn_id if voice_turn is None else voice_turn
        receiver = None
        try:
            if action != "start":
                receiver = AssetReceiver(self.audio_cache_dir.parent / "assets", capture_id, action != "photo", owner)
            receipt = await self.call_bridge_rpc(
                "camera.asset", timeout=20 if action == "start" else 300 + duration,
                receiver=receiver, action=action, captureId=capture_id, durationSec=duration, voiceTurn=owner,
            )
            if receiver is None:
                return {"ok": bool(receipt.get("ok") and receipt.get("recording") == "started"),
                        "recording": receipt.get("recording"), "error": receipt.get("error"),
                        "voiceTurn": owner, "delivered": False}
            return await asyncio.to_thread(receiver.finish, receipt)
        except (OSError, RuntimeError, ValueError, asyncio.TimeoutError):
            return {"ok": False, "error": "TRANSFER_UNCONFIRMED", "delivered": False}
        finally:
            if receiver:
                receiver.close()

    async def call_bridge_rpc(self, msg_type: str, timeout: float = 35.0,
                              *, receiver: AssetReceiver | None = None, **fields: Any) -> dict[str, Any]:
        if self.bridge_ws is None:
            raise RuntimeError("Android 手机未连接 jarvisd")
        image = None
        if self.device.get("mediaHttp") and msg_type == "glasses.control" and fields.get("action") == "show_image":
            owner = self.bridge_ws
            image = await asyncio.to_thread(base64.b64decode, fields.pop("imageBase64"), validate=True)
            if self.bridge_ws is not owner or not 0 < len(image) <= 8 * 1024 * 1024:
                return {"ok": False, "error": "IMAGE_CANCELLED"}
        req_id = secrets.token_hex(6)
        fut: asyncio.Future = asyncio.get_running_loop().create_future()
        self.pending_rpc[req_id] = fut
        upload = None
        if image is not None:
            peer = _media_peer(self.bridge_ws)
            fields["mediaTicket"] = secrets.token_urlsafe(32)
            fields["imageBytes"] = len(image)
            self.media_downloads[req_id] = (peer, fields["mediaTicket"], image)
        elif self.device.get("mediaHttp") and carries_media(msg_type, fields):
            peer = _media_peer(self.bridge_ws)
            upload = MediaUpload(peer, receiver, fields.get("captureId", ""))
            self.media_uploads[req_id] = upload
            fields["mediaTicket"] = upload.ticket
        elif receiver is not None:
            # Older phones still use the original WebSocket protocol.
            self.asset_receivers[req_id] = receiver
        try:
            ok = await self.send_json(msg_type, requestId=req_id, **fields)
            if not ok:
                raise RuntimeError("发送指令到 Android 失败")
            try:
                return await asyncio.wait_for(fut, timeout=timeout)
            except asyncio.TimeoutError:
                if upload:
                    failure = {"ok": False, "error": "MEDIA_UPLOAD_TIMEOUT"}
                    if upload.expected:
                        failure["captureId"] = upload.expected
                    return failure
                raise
        finally:
            self.pending_rpc.pop(req_id, None)
            self.media_downloads.pop(req_id, None)
            self.asset_receivers.pop(req_id, None)
            if upload:
                self.media_uploads.pop(req_id, None)
                # Never close the destination under a worker writing the last block.
                async with upload.lock:
                    pass


def _media_peer(connection: Request | WebSocket) -> object:
    # Only the paired HTTPS/WSS listener authenticates a dedicated phone credential.
    # A new TCP connection may choose a different IPv6 address from the control socket.
    return connection.scope.get("jarvis_paired_phone") or (connection.client.host if connection.client else "")


def create_app(state: JarvisHubState, *, speaker_dir: Path | None = None) -> Starlette:

    def require_auth(request: Request) -> JSONResponse | None:
        if not state.online():
            return JSONResponse({"ok": False, "error": "HOST_OFFLINE"}, status_code=503)
        client_host = request.client.host if request.client else ""
        if not state.check_request_auth(
            auth_header=request.headers.get("authorization", ""),
            query_token=request.query_params.get("token", ""),
            client_host=client_host,
            origin_header=request.headers.get("origin", ""),
        ):
            return JSONResponse({"ok": False, "error": "UNAUTHORIZED"}, status_code=401)
        return None

    def require_localhost(request: Request) -> JSONResponse | None:
        if not state.online():
            return JSONResponse({"ok": False, "error": "HOST_OFFLINE"}, status_code=503)
        client_host = request.client.host if request.client else ""
        if client_host not in ("127.0.0.1", "::1", "testclient"):
            return JSONResponse({"ok": False, "error": "LOCAL_ONLY"}, status_code=403)
        if not state.check_auth(request.headers.get("authorization", ""), request.query_params.get("token", "")):
            return JSONResponse({"ok": False, "error": "UNAUTHORIZED"}, status_code=401)
        return None

    async def media_transfer(request: Request) -> Response:
        # Only the authenticated peer that received the command can use its short-lived ticket.
        req_id = request.headers.get("x-jarvis-request", "")
        ticket = request.headers.get("x-jarvis-ticket", "")
        future = state.pending_rpc.get(req_id)
        upload = state.media_uploads.get(req_id) if request.method == "POST" else None
        download = state.media_downloads.get(req_id) if request.method == "GET" else None
        if not (upload or download) or not future or future.done():
            return JSONResponse({"error": "TRANSFER_NOT_ACTIVE"}, status_code=404)
        peer, expected = (upload.peer, upload.ticket) if upload else download[:2]
        if (not request.client or peer != _media_peer(request) or not ticket.isascii()
                or not secrets.compare_digest(ticket, expected)):
            return JSONResponse({"error": "TRANSFER_NOT_ACTIVE"}, status_code=404)
        if err := await asyncio.to_thread(require_auth, request):
            return err
        if download:
            try:
                offset = int(request.headers["x-jarvis-offset"])
            except (KeyError, ValueError):
                offset = -1
            if not 0 <= offset < len(download[2]) or future.done():
                return JSONResponse({"error": "INVALID_OFFSET"}, status_code=416)
            return Response(download[2][offset:offset + MAX_CHUNK], media_type="application/octet-stream",
                            headers={"Cache-Control": "no-store"})
        part = request.headers.get("x-jarvis-part", "")
        done = part == "done"
        limit = 64 * 1024 if done else MAX_CHUNK
        raw = bytearray()
        async for block in request.stream():
            if len(raw) + len(block) > limit:
                return JSONResponse({"error": "BLOCK_TOO_LARGE"}, status_code=413)
            raw.extend(block)
        async with upload.lock:
            if future.done() or state.media_uploads.get(req_id) is not upload:
                return JSONResponse({"error": "UPLOAD_NOT_ACTIVE"}, status_code=404)
            try:
                if done:
                    work = asyncio.to_thread(upload.receipt, bytes(raw))
                else:
                    work = asyncio.to_thread(upload.append, int(part), int(request.headers["x-jarvis-offset"]), bytes(raw))
                task = asyncio.create_task(work)
                try:
                    result = await asyncio.shield(task)
                except asyncio.CancelledError:
                    await task
                    raise
            except (KeyError, ValueError, OSError, RecursionError) as exc:
                code = str(exc) if isinstance(exc, ValueError) and re.fullmatch("[A-Z_]+", str(exc)) else "INVALID_UPLOAD"
                return JSONResponse({"error": code}, status_code=409)
            if done and not future.done():
                future.set_result(result)
            return JSONResponse({"ok": True})

    async def health(request: Request) -> JSONResponse:
        if not state.online():
            return JSONResponse({"ok": False, "error": "HOST_OFFLINE"}, status_code=503)
        result = {"ok": True, "service": "jarvisd", "version": resolve_jarvis_version(), "phase": state.phase}
        if request.headers.get("x-jarvis-discovery") == "1":
            result["phoneDiscovery"] = state.phone_discovery(request.client.host if request.client else "")
        return JSONResponse(result, headers={"Cache-Control": "no-store"})

    async def get_status(request: Request) -> JSONResponse:
        if err := require_auth(request):
            return err
        return JSONResponse({**state.snapshot(), "pendingWork": state.pending_work() or bool(getattr(state.codex, "busy", False))})

    async def post_toggle(request: Request) -> JSONResponse:
        if err := require_auth(request):
            return err
        body: dict[str, Any] = {}
        with contextlib.suppress(Exception):
            body = await request.json()
        source = body.get("source", "glasses") if isinstance(body, dict) else "glasses"
        res = await state.toggle_talk(source=source if source in ("glasses", "phone") else "glasses")
        return JSONResponse(res)

    async def post_start(request: Request) -> JSONResponse:
        if err := require_auth(request):
            return err
        body: dict[str, Any] = {}
        with contextlib.suppress(Exception):
            body = await request.json()
        source = body.get("source", "glasses") if isinstance(body, dict) else "glasses"
        return JSONResponse(await state.start_recording(source=source if source in ("glasses", "phone") else "glasses"))

    async def post_stop(request: Request) -> JSONResponse:
        if err := require_auth(request):
            return err
        return JSONResponse(await state.stop_and_submit())

    async def post_cancel(request: Request) -> JSONResponse:
        if err := require_auth(request):
            return err
        return JSONResponse(await state.cancel_recording())

    async def post_interrupt(request: Request) -> JSONResponse:
        if err := require_auth(request):
            return err
        return JSONResponse(await state.stop_presentation())

    async def master_thread_endpoint(request: Request) -> JSONResponse:
        if err := require_auth(request):
            return err
        info = await state.codex.ensure_master_thread()
        return JSONResponse({"ok": True, "masterThread": info})

    async def reset_context(request: Request) -> JSONResponse:
        if err := require_auth(request):
            return err
        if "origin" in request.headers or "token" in request.query_params:
            return JSONResponse({"ok": False, "error": "UNAUTHORIZED"}, status_code=403)
        try:
            body = await request.json()
        except ValueError:
            body = None
        expected = body.get("expectedThreadId") if isinstance(body, dict) else None
        if not isinstance(expected, str) or not expected.strip():
            return JSONResponse({"ok": False, "error": "MISSING_THREAD"}, status_code=400)
        try:
            tid = await state.codex.reset_context(expected, lambda: state.online() and not state.busy())
        except ContextConflict as exc:
            return JSONResponse({"ok": False, "error": str(exc)}, status_code=409)
        except Exception:
            return JSONResponse({"ok": False, "error": "CONTEXT_RESET_FAILED"}, status_code=502)
        state.turn_id = state.awaiting_followup_for_turn = state._listen_after = ""
        state.last_answer = state.last_transcript = state.streaming_answer = state.active_activity = ""
        state.last_error = state.active_tts_text = ""
        state.last_playback = None
        state.rollover_count = 0
        state.begin_content("")
        state.clear_hud()
        state.hud_manual_override = False
        await state.send_json("state.sync", state=state.snapshot())
        await state.send_json("history.updated")
        return JSONResponse({"ok": True, "threadId": tid})

    async def apply_voice_change(voice_id: str | None, tts_mode: str | None, *, preview: bool = False) -> dict[str, Any]:
        cfg = state.speech.set_voice_config(voice_id=voice_id, tts_mode=tts_mode)
        await state.send_json("state.sync", state=state.snapshot())
        if preview and state.bridge_ws is not None and state.glasses_available() and state.phase == "idle":
            short_name = str(cfg.get("shortLabel", "贾维斯")).split()[0]
            mode_note = "纯本机离线音色" if cfg.get("ttsMode") == "local" else "高拟真神经音色"
            greeting = f"你好，我是{short_name}，已为你切换到{mode_note}。"
            asyncio.create_task(state.speak_standalone(greeting, turn_prefix="preview"))
        return cfg

    async def apply_reasoning_change(effort: Any, *, from_mac: bool = False) -> str:
        raw = str(effort).strip().lower() if effort is not None else ""
        if raw not in VALID_REASONING_EFFORTS:
            raise ValueError(f"INVALID_REASONING_EFFORT:{raw or 'empty'}")
        applied = state.set_reasoning_effort(raw)
        await state.send_json("state.sync", state=state.snapshot(), reasoningChanged=from_mac)
        return applied

    async def reasoning_endpoint(request: Request) -> JSONResponse:
        if err := require_auth(request):
            return err
        if request.method == "GET":
            return JSONResponse({
                "ok": True,
                "effort": state.get_reasoning_effort(),
                "defaultEffort": DEFAULT_REASONING_EFFORT,
                "supportedEfforts": list(VALID_REASONING_EFFORTS),
            })
        body: dict[str, Any] = {}
        with contextlib.suppress(Exception):
            parsed = await request.json()
            if isinstance(parsed, dict):
                body = parsed
        try:
            applied = await apply_reasoning_change(body.get("effort"), from_mac=True)
        except ValueError:
            return JSONResponse({"ok": False, "error": "INVALID_REASONING_EFFORT"}, status_code=400)
        return JSONResponse({"ok": True, "effort": applied})

    async def voice_endpoint(request: Request) -> JSONResponse:
        if err := require_auth(request):
            return err
        if request.method == "GET":
            return JSONResponse({"ok": True, "voice": state.speech.get_voice_config()})
        body = await request.json()
        cfg = await apply_voice_change(
            body.get("voiceId"),
            body.get("ttsMode"),
            preview=bool(body.get("preview", False)),
        )
        return JSONResponse({"ok": True, "voice": cfg})

    async def history_endpoint(request: Request) -> JSONResponse:
        if err := require_auth(request):
            return err
        try:
            limit = int(request.query_params.get("limit", "80"))
        except ValueError:
            limit = 80
        try:
            hist = await state.codex.read_master_history(limit=limit)
            for turn in hist.get("turns", []):
                state.archive.enrich(turn)
                for video in turn.get("videos", []):
                    name = video.get("filename", "")
                    video["exists"] = bool(re.fullmatch(r"[0-9a-f]{32}\.mp4", name)
                                           and (state.audio_cache_dir.parent / "assets" / name).is_file())
                for image in turn.get("images", []):
                    name = image.get("filename", "")
                    image["exists"] = bool(name and Path(name).name == name and (
                        (PHOTO_CACHE_DIR / name).is_file() or (Path(tempfile.gettempdir()) / "jarvis-photos" / name).is_file()
                    ))
            active = (
                {
                    "turnId": state.turn_id,
                    "phase": state.phase,
                    "transcript": state.speech_turn.preview_text if state.speech_turn else state.last_transcript,
                    "streamingAnswer": state.streaming_answer,
                    "activity": state.active_activity,
                    "images": state.reply_images(state.turn_id),
                }
                if state.phase != "idle"
                else None
            )
            return JSONResponse({"ok": True, **hist, "activeTurn": active})
        except Exception as exc:
            return JSONResponse({"ok": False, "error": str(exc), "turns": []}, status_code=502)

    async def recording_endpoint(request: Request) -> Response:
        if err := require_auth(request):
            return err
        path = state.archive.recording(request.path_params["name"])
        if path is None:
            return JSONResponse({"ok": False, "error": "NOT_FOUND"}, status_code=404)
        return Response(await asyncio.to_thread(path.read_bytes),
                        media_type="audio/mp4" if path.suffix == ".m4a" else "audio/wav",
                        headers={"Cache-Control": "private, no-store"})

    async def photo_endpoint(request: Request) -> Response:
        if err := require_auth(request):
            return err
        raw_name = str(request.path_params.get("name") or "")
        safe_name = Path(raw_name).name
        if not safe_name or safe_name != raw_name or not re.match(r"^[A-Za-z0-9_.-]+\.(?:jpg|jpeg|png)$", safe_name, re.IGNORECASE):
            return JSONResponse({"ok": False, "error": "INVALID_FILENAME"}, status_code=400)
        cache_root = PHOTO_CACHE_DIR.resolve()
        if not (cache_root / safe_name).exists():
            cache_root = (Path(tempfile.gettempdir()) / "jarvis-photos").resolve()
        candidate = (cache_root / safe_name).resolve()
        if candidate.parent != cache_root or not candidate.is_file():
            return JSONResponse({"ok": False, "error": "NOT_FOUND"}, status_code=404)
        media_type = "image/png" if safe_name.lower().endswith(".png") else "image/jpeg"
        return Response(
            content=candidate.read_bytes(),
            media_type=media_type,
            headers={"Cache-Control": "private, max-age=86400"},
        )

    async def chat_audio_endpoint(request: Request) -> JSONResponse:
        """Upload one finished, phone-encoded voice utterance when the bridge WebSocket cannot carry it."""
        if err := require_auth(request):
            return err
        body: dict[str, Any] = {}
        with contextlib.suppress(Exception):
            body = await request.json()
        if not isinstance(body, dict):
            return JSONResponse({"ok": False, "error": "INVALID_JSON"}, status_code=400)
        try:
            duration_ms = int(body.get("durationMs") or 0)
        except (TypeError, ValueError):
            duration_ms = 0
        # HTTP can deliver a file before the phone reconnects. Never infer legacy playback from a missing bridge.
        can_present = state.bridge_ws is not None and state.glasses_available() and state.phone_owns_tts()
        res = await state.submit_audio_utterance(
            str(body.get("audioBase64") or ""),
            turn_id=str(body.get("turnId") or ""),
            fmt=str(body.get("format") or ""),
            duration_ms=duration_ms,
            barge=bool(body.get("barge")), follow_up=bool(body.get("followUp")),
            voice_metadata=body.get("voiceContext"),
            played_char=body.get("playedChar"), deferred=bool(body.get("deferred")),
            hands_free=bool(body.get("handsFree", True)),
            speak=can_present and bool(body.get("speak", True)),
            push_hud=can_present and bool(body.get("pushHud", False)),
        )
        if res.get("error") == "HOST_OFFLINE":
            return JSONResponse(res, status_code=503)
        return JSONResponse(res, status_code=200 if res.get("ok") else 400)

    async def hud_page_endpoint(request: Request) -> JSONResponse:
        if err := require_auth(request):
            return err
        body: dict[str, Any] = {}
        with contextlib.suppress(Exception):
            body = await request.json()
        action = str(body.get("action") or "next")
        page = body.get("page")
        res = await state.navigate_hud_page(action, page=int(page) if page is not None else None, manual=True)
        return JSONResponse(res, status_code=200 if res.get("ok") or action == "close" else 400)

    # ---------------- Localhost Internal Endpoints for jarvis_glasses MCP ----------------

    async def internal_ask(request: Request) -> JSONResponse:
        if err := require_localhost(request):
            return err
        body = await request.json()
        question = body.get("question") if isinstance(body, dict) else None
        if not isinstance(question, str) or not question.strip():
            return JSONResponse({"ok": False, "error": "QUESTION_REQUIRED"})
        options = body.get("options", [])
        if not isinstance(options, list) or any(not isinstance(o, str) or not o.strip() for o in options):
            return JSONResponse({"ok": False, "error": "INVALID_OPTIONS"})
        session = getattr(state.codex.conn, "voice_questions", None)
        turn = state.codex.active_turn_id
        if (not session or not turn or body.get("voiceTurn") != state.turn_id
                or state.phase not in ("thinking", "speaking") or state.turn_source != "voice"
                or not state.glasses_available() or not state.device.get("continuousFollowUp")
                or state.tts_cancel.is_set()):
            return JSONResponse({"ok": False, "error": "QUESTION_UNAVAILABLE"})
        prompt = Prompt(question.strip(), tuple(o.strip() for o in options))
        return JSONResponse(await session.ask_device(prompt, turn, state.turn_id))

    async def internal_end_conversation(request: Request) -> JSONResponse:
        if err := require_localhost(request):
            return err
        body = await request.json()
        tid = body.get("voiceTurn") if isinstance(body, dict) else None
        if (not tid or tid != state.turn_id or state.turn_source != "voice"
                or state.phase not in ("thinking", "speaking") or state.tts_cancel.is_set()
                or not state.glasses_available() or state.device.get("conversationEnd") is not True):
            return JSONResponse({"ok": False, "error": "VOICE_TURN_UNAVAILABLE"})

        # Detach the current output before waiting for the phone. Never interrupt the Codex task.
        await state.stop_presentation(tid, notify=False)
        try:
            receipt = await state.call_bridge_rpc("conversation.end", turnId=tid, timeout=5.0)
        except (RuntimeError, ConnectionError, asyncio.TimeoutError):
            return JSONResponse({"ok": False, "error": "END_UNCONFIRMED"})
        if receipt.get("turnId") != tid or receipt.get("ok") is not True:
            return JSONResponse({"ok": False, "error": receipt.get("error") or "END_UNCONFIRMED"})
        if state.turn_id == tid:
            state.clear_hud()
            await state.send_json("state.sync", state=state.snapshot())
        return JSONResponse({"ok": True, "ended": True})

    async def internal_listen(request: Request) -> JSONResponse:
        if err := require_localhost(request):
            return err
        if (state.phase not in ("thinking", "speaking") or state.turn_source != "voice"
                or not state.glasses_available() or not state.device.get("continuousFollowUp")
                or state.tts_cancel.is_set()):
            return JSONResponse({"ok": False, "error": "LISTEN_UNAVAILABLE"})
        state._listen_after = state.turn_id
        return JSONResponse({"ok": True, "scheduled": True})

    async def internal_hud(request: Request) -> JSONResponse:
        if err := require_localhost(request):
            return err
        body = await request.json()
        if state.hud_manual_override:
            return JSONResponse({"ok": False, "error": "MANUAL_READING"})
        if body.get("close") or body.get("action") == "close":
            res = await state.navigate_hud_page("close", manual=False)
            return JSONResponse(res)
        if body.get("action") in ("next", "prev", "first", "last", "goto", "refresh"):
            raw_p = body.get("page")
            res = await state.navigate_hud_page(
                str(body["action"]),
                page=int(raw_p) if raw_p is not None else None,
                manual=False,
            )
            return JSONResponse(res)
        text = str(body.get("text", "")).strip()
        if not text:
            return JSONResponse({"ok": False, "error": "EMPTY_DOCUMENT"})
        size_sp = int(body.get("sizeSp", 28))
        res = await state.present_hud_document(text, size_sp=size_sp, page_index=int(body.get("page", 0)))
        await state.send_json("state.sync", state=state.snapshot())
        return JSONResponse(res)

    async def internal_speak(request: Request) -> JSONResponse:
        if err := require_localhost(request):
            return err
        body = await request.json()
        text = str(body.get("text", "")).strip()
        voice_id = str(body.get("voiceId", "")).strip() or None
        if not text or state.bridge_ws is None or not state.glasses_available():
            return JSONResponse({"ok": False, "error": "UNAVAILABLE"}, status_code=503)
        await state.speak_standalone(text, turn_prefix="mcp", voice_id=voice_id)
        return JSONResponse({"ok": True})

    async def internal_camera(request: Request) -> JSONResponse:
        if err := require_localhost(request):
            return err
        body = await request.json()
        action = body.get("action", "snap")
        # The wearer can speak again while camera import is still in flight.
        owner = state.turn_id if state.turn_source == "voice" and state.phase in ("thinking", "speaking") else ""
        try:
            if action in ("phone_files", "phone_read"):
                if not state.device.get("phoneFiles") or not state.device.get("mediaHttp"):
                    return JSONResponse({"ok": False, "error": "PHONE_FILES_UNAVAILABLE"})
                if action == "phone_read":
                    return JSONResponse(await state.read_phone_file(body))
                directory, query = body.get("directory", ""), body.get("query", "")
                order = body.get("sort", "modified")
                start, end = body.get("fromMs", 0), body.get("untilMs", 10**13)
                if (not isinstance(directory, str) or not isinstance(query, str) or len(directory) > 4096
                        or len(query) > 256 or order not in ("modified", "name", "size")
                        or type(start) is not int or type(end) is not int or not 0 <= start < end <= 10**13):
                    return JSONResponse({"ok": False, "error": "INVALID_FILE_FILTER"})
                listing = await state.call_bridge_rpc(
                    "camera.phone_files", timeout=65, directory=directory, query=query, sort=order,
                    recursive=body.get("recursive") is True, fromMs=start, untilMs=end,
                    offset=max(0, min(2**31 - 1, int(body.get("offset", 0)))),
                    limit=max(1, min(20, int(body.get("limit", 10)))))
                return JSONResponse({k: listing[k] for k in ("ok", "error", "items", "nextOffset", "listingComplete")
                                     if k in listing})
            if action in ("phone_list", "phone_photo"):
                if not state.device.get("phonePhotos") or not state.device.get("mediaHttp"):
                    return JSONResponse({"ok": False, "error": "PHONE_PHOTOS_UNAVAILABLE"})
                if action == "phone_list":
                    times = {k: body[k] for k in ("fromMs", "untilMs") if body.get(k) is not None}
                    if (any(type(t) is not int or not 0 <= t < 10**13 for t in times.values())
                            or times.get("fromMs", 0) >= times.get("untilMs", 10**13)):
                        return JSONResponse({"ok": False, "error": "INVALID_PHOTO_FILTER"})
                    listing = await state.call_bridge_rpc(
                        "camera.phone_list", timeout=20, limit=max(1, min(20, int(body.get("limit", 5)))),
                        offset=max(0, min(2**31 - 1, int(body.get("offset", 0)))),
                        screenshotsOnly=body.get("screenshotsOnly") is True, **times)
                    return JSONResponse({k: listing[k] for k in ("ok", "error", "photos", "nextOffset") if k in listing})
                key = str(body.get("photoId", ""))
                if key != "latest" and not re.fullmatch(r"phone:[a-zA-Z0-9_-]+:[0-9]+:[0-9]+", key):
                    return JSONResponse({"ok": False, "error": "INVALID_PHONE_PHOTO_ID"})
                # Phone images may be small screenshots. Keep them separate from the HD camera cache.
                photo = await state.call_bridge_rpc("camera.phone_photo", timeout=IMAGE_TRANSFER_SECONDS, captureId=key)
                if photo.get("ok") and (not photo.get("jpegBase64") or photo.get("photoId") != photo.get("captureId")
                                        or (key != "latest" and photo.get("photoId") != key)):
                    return JSONResponse({"ok": False, "error": "PHONE_PHOTO_MISMATCH"})
                return await asyncio.to_thread(JSONResponse, {k: photo[k] for k in (
                    "ok", "error", "photoId", "takenAt", "screenshot", "width", "height", "bytes", "sha256", "jpegBase64",
                ) if k in photo})
            if action == "list":
                filters = {key: body[key] for key in ("mediaType", "fromMs", "untilMs")
                           if body.get(key) is not None and body[key] != "all"}
                res = await state.call_bridge_rpc("camera.list", timeout=12.0, limit=int(body.get("limit", 5)),
                                                  offset=max(0, int(body.get("offset", 0))), **filters)
                if filters and res.get("ok") and not res.get("filtersApplied"):
                    res = {"ok": False, "error": "CAPTURE_FILTERS_UNSUPPORTED"}
                return JSONResponse(res)
            if action in ("start", "timed", "stop", "video"):
                return JSONResponse(await state.transfer_asset(
                    action, str(body.get("captureId") or "") if action == "video" else "",
                    int(body.get("durationSec", 0)) if action == "timed" else 0))
            if action == "video_start":
                res = await state.call_bridge_rpc(
                    "camera.video_start",
                    timeout=12.0,
                    hyperlapse=bool(body.get("hyperlapse", False)),
                )
                return JSONResponse(res)
            if action == "video_stop":
                res = await state.call_bridge_rpc("camera.video_stop", timeout=12.0)
                return JSONResponse(res)
            if action == "video_clip":
                dur = max(2, min(int(body.get("durationSec", 4)), 15))
                n_frames = max(1, min(int(body.get("extractFrames", 4)), 6))
                res = await state.call_bridge_rpc(
                    "camera.video_clip",
                    timeout=IMAGE_TRANSFER_SECONDS if state.device.get("mediaHttp") else float(dur) + 50.0,
                    durationSec=dur,
                    extractFrames=n_frames,
                )
                res = await asyncio.to_thread(state._persist_multi_frame_result, res, default_prefix="videoclip")
                return await asyncio.to_thread(lambda: JSONResponse(_vision_result(res)))
            if action == "enable_robusta":
                res = await state.call_bridge_rpc("camera.enable_robusta", timeout=360.0)
                return JSONResponse(res)
            if action == "latest_phone":
                return await asyncio.to_thread(JSONResponse, await state._fetch_photo())
            if action == "fetch_hd":
                res = await state._fetch_photo(str(body.get("captureId") or "latest"))
            elif action == "snap":
                res = await state._snap_and_cache_photo(high_res=bool(body.get("highRes", False)), for_ai_context=True)
            else:
                return JSONResponse({"ok": False, "error": "UNKNOWN_CAMERA_ACTION"}, status_code=400)
            if owner:
                res["voiceTurn"] = owner
            if res.get("ok") and res.get("captureId") and body.get("original"):
                original = await state.transfer_asset("photo", res["captureId"], voice_turn=owner)
                if original.get("delivered"):
                    res["originalPath"] = original["originalPath"]
                else:
                    res["originalError"] = original.get("error")
            await state.attach_result(owner, res)
            return await asyncio.to_thread(JSONResponse, res)
        except Exception as exc:
            return JSONResponse({"ok": False, "error": str(exc)}, status_code=502)

    async def internal_glasses_control(request: Request) -> JSONResponse:
        if err := require_localhost(request):
            return err
        body = await asyncio.to_thread(json.loads, await request.body())
        action = str(body.get("action", ""))
        default_timeout = 180.0 if action in ("config_read", "config_set") else 15.0
        timeout = float(body.pop("_timeout", default_timeout))
        try:
            owner = state.turn_id if state.turn_source == "voice" and state.phase in ("thinking", "speaking") else ""
            res = await state.call_bridge_rpc("glasses.control", timeout=timeout, **body)
            if (owner and action == "show_image" and state.device.get("contentVersion") == 1
                    and res.get("ok") and res.get("imageTransferred") and body.get("imageBase64")):
                # Retain only an explicitly delivered result of this voice turn. Never read a path from the reply.
                res["voiceTurn"] = owner
                with contextlib.suppress(OSError, ValueError):
                    raw = await asyncio.to_thread(base64.b64decode, body["imageBase64"], validate=True)
                    if 0 < len(raw) <= 8 * 1024 * 1024 and raw.startswith((b"\x89PNG\r\n\x1a\n", b"\xff\xd8\xff")):
                        suffix = ".png" if raw[0] == 137 else ".jpg"
                        PHOTO_CACHE_DIR.mkdir(parents=True, exist_ok=True)
                        dest = PHOTO_CACHE_DIR / ("answer_" + secrets.token_hex(12) + suffix)
                        await asyncio.to_thread(dest.write_bytes, raw)
                        res["savedPath"] = str(dest)
                        await state.attach_result(owner, res)
            return JSONResponse(res)
        except Exception as exc:
            return JSONResponse({"ok": False, "error": str(exc)}, status_code=502)

    async def internal_band_control(request: Request) -> JSONResponse:
        if err := require_localhost(request):
            return err
        body = await request.json()
        action = body.get("action", "status")
        default_timeout = (
            95.0
            if (action == "take_photo" and body.get("highRes"))
            else (
                float(body.get("durationSec", 4)) + 50.0
                if action == "video_clip"
                else (35.0 if action == "take_photo" else 20.0)
            )
        )
        if state.device.get("mediaHttp") and action in ("take_photo", "video_clip"):
            default_timeout = IMAGE_TRANSFER_SECONDS
        timeout = float(body.pop("_timeout", default_timeout))
        try:
            res = await state.call_bridge_rpc("band.control", timeout=timeout, **body)
            if action == "take_photo":
                res = await asyncio.to_thread(
                    state._persist_photo_result, res,
                    default_suffix="band_hd" if res.get("isHd") else "band_preview",
                )
            elif action == "video_clip":
                res = await asyncio.to_thread(state._persist_multi_frame_result, res, default_prefix="band_videoclip")
            if action in ("take_photo", "video_clip"):
                return await asyncio.to_thread(lambda: JSONResponse(_vision_result(res)))
            return JSONResponse(res)
        except Exception as exc:
            return JSONResponse({"ok": False, "error": str(exc)}, status_code=502)

    async def internal_phone_control(request: Request) -> JSONResponse:
        if err := require_localhost(request):
            return err
        body = await request.json()
        timeout = float(body.pop("_timeout", 25.0))
        try:
            res = await state.call_bridge_rpc("phone.control", timeout=timeout, **body)
            return JSONResponse(res)
        except Exception as exc:
            return JSONResponse({"ok": False, "error": str(exc)}, status_code=502)

    # ---------------- Persistent Multiplexed Android WebSocket ----------------

    async def retire_bridge(ws: WebSocket) -> None:
        # The old tunnel may never acknowledge the closing handshake.
        with contextlib.suppress(Exception):
            await asyncio.wait_for(ws.close(code=1000), timeout=3)

    async def ws_bridge(ws: WebSocket) -> None:
        if not state.online():
            await ws.close(code=1013)
            return
        client_host = ws.client.host if ws.client else ""
        if ws.headers.get("x-jarvis-discovery") == "1" and not state.phone_discovery(client_host):
            await ws.close(code=4403)
            return
        auth_ok = state.check_request_auth(
            auth_header=ws.headers.get("authorization", ""),
            query_token=ws.query_params.get("token", ""),
            client_host=client_host,
            origin_header=ws.headers.get("origin", ""),
        )
        if not auth_ok:
            await ws.close(code=4401)
            return
        await ws.accept()

        old_ws = state.bridge_ws
        state.last_playback = None
        state.cancel_question()
        state.device.update(contentVersion=None, lensContentVersion=0, voiceQuestions=False, assetTransfer=False, mediaHttp=False, phonePhotos=False, phoneFiles=False, conversationEnd=False, ttsBackend=None, fullDuplexBargeIn=None)
        if old_ws is not None:
            for req_id, pending in state.pending_rpc.items():
                if req_id not in state.media_uploads and not pending.done():
                    pending.set_exception(ConnectionError("Android bridge replaced"))
            if state.phase in ("thinking", "speaking"):
                await state.stop_presentation(notify=False)
        # Serialize writes per socket. A blocked write on the retired connection must
        # not hold up the welcome, and queued writers still check socket identity.
        state.ws_send_lock = asyncio.Lock()
        state.bridge_ws = ws
        state.device["phoneConnected"] = True
        state.device["updatedAt"] = time.time()
        if old_ws is not None and old_ws is not ws:
            state._track(retire_bridge(old_ws))

        async def probe_reply(kind: str, **fields: Any) -> bool:
            if ws is not state.bridge_ws:
                return False
            return await state.send_json(kind, **fields)

        portal = PortalProbe(probe_reply)
        try:
            # Only the accepted phone socket needs the name. Keep anonymous health checks anonymous.
            if not await state.send_json("bridge.welcome", state=state.snapshot(), lensPortal=True, macName=state.mac_name()):
                return
            while True:
                message = await ws.receive()
                if message.get("type") == "websocket.disconnect" or state.bridge_ws is not ws:
                    break
                if not state.online():
                    await ws.close(code=1013)
                    break
                if message.get("bytes") is not None:
                    if not state.phone_owns_voice_input():
                        await state.on_pcm_frame(message["bytes"])
                    continue
                text_data = message.get("text")
                if not text_data:
                    continue
                try:
                    ev = json.loads(text_data)
                except ValueError:
                    continue
                if not isinstance(ev, dict):
                    continue
                kind = ev.get("type", "")
                if kind in ("lens.portal", "lab.portal"):
                    portal.handle(ev)
                    continue
                if state.phone_owns_voice_input() and kind in ("barge.start", "barge.pcm", "wake.start", "wake.stream_end"):
                    continue

                if kind in ("device.hello", "device.state"):
                    for k in (
                        "glassesConnected",
                        "battery",
                        "caseBattery",
                        "volume",
                        "hinge",
                        "mount",
                        "virtualBandReady",
                        "customWakePhrase",
                        "phoneTailscaleIp",
                        "model",
                        "firmware",
                        "ttsCodec",
                        "ttsEngine",
                        "ttsBackend",
                        "voiceQuestions",
                        "contentVersion",
                        "lensContentVersion",
                        "conversationEnd",
                        "assetTransfer",
                        "mediaHttp",
                        "phonePhotos",
                        "phoneFiles",
                        "fullDuplexBargeIn",
                        "audioInput",
                    ):
                        if k in ev:
                            state.device[k] = ev[k]
                    if "continuousFollowUp" in ev:
                        raw_cfu = ev["continuousFollowUp"]
                        state.device["continuousFollowUp"] = None if raw_cfu is None else bool(raw_cfu)
                    if "reasoningEffort" in ev and ev["reasoningEffort"] is not None:
                        raw_effort = str(ev["reasoningEffort"]).strip().lower()
                        if raw_effort in VALID_REASONING_EFFORTS:
                            state.set_reasoning_effort(raw_effort)
                    state.device["phoneConnected"] = True
                    state.device["updatedAt"] = time.time()
                    if not state.glasses_available() or not state.device.get("continuousFollowUp"):
                        state.cancel_question()
                    if not state.glasses_available():
                        if state.phase in ("thinking", "speaking"):
                            await state.stop_presentation()
                        elif state.phase in ("starting", "recording"):
                            state._release_direct_turn_watchdog()
                            state.phase = "idle"
                            state.speech_turn = None
                            state.turn_auto_endpoint = False
                            if state.mic_ready_event:
                                state.mic_error = "GLASSES_OFFLINE"
                                state.mic_ready_event.set()
                elif kind == "presentation.stop":
                    owner = str(ev.get("turnId") or "")
                    if owner and owner == state.turn_id:
                        await state.stop_presentation(owner, notify=False)
                        await state.send_json("state.sync", state=state.snapshot())
                elif kind == "wake.detected":
                    await state.prepare_hardware_wake_turn(
                        str(ev.get("interactionId") or ""),
                        turn_id=str(ev.get("turnId") or ""),
                        custom_wake_phrase=str(ev.get("customWakePhrase") or ""),
                    )
                elif kind == "wake.start":
                    await state.start_hardware_wake_turn(
                        str(ev.get("interactionId") or ""),
                        str(ev.get("customWakePhrase") or ""),
                    )
                elif kind == "wake.stream_end":
                    asyncio.create_task(
                        state.finish_hardware_wake_stream(
                            wake_word=str(ev.get("wakeWord") or ""),
                            wake_word_only=bool(ev.get("wakeWordOnly", False)),
                        )
                    )
                elif kind == "barge.start":
                    if state.phase in ("speaking", "thinking"):
                        state.barge_speaking_tid = str(ev.get("speakingTurnId") or "")
                        state.barge_turn = SpeechTurnSession(state.speech)
                elif kind == "barge.pcm":
                    b64 = ev.get("pcmBase64")
                    if b64 and state.barge_turn is not None:
                        await state.ingest_barge_pcm(base64.b64decode(b64))
                elif kind == "barge.abort":
                    state.barge_turn = None
                    state.barge_speaking_tid = ""
                elif kind in ("camera.preview_pushed", "camera.hd_upgraded", "camera.context_queued"):
                    # Older bridges may still push unsolicited media. Never persist or attach it.
                    continue
                elif kind == "tts.done":
                    done_tid = str(ev.get("turnId") or "")
                    if done_tid and done_tid == state.tts_done_turn_id and state.tts_done_event is not None:
                        played = ev.get("playedMs")
                        state.last_playback = {
                            "turnId": done_tid,
                            "playedMs": played if type(played) is int and played >= 0 else None,
                            "complete": ev.get("complete") if type(ev.get("complete")) is bool else None,
                        }
                        timing = state.voice_timing.receipt(done_tid, ev.get("timing"))
                        if timing:
                            state.last_playback["timing"] = timing
                            print(f"[voice-timing] turn={done_tid} {json.dumps(timing)}", flush=True)
                        pending = state.question
                        if pending and pending.parent == done_tid and not pending.started:
                            pending.played = ev.get("complete") is True
                            if not pending.played:
                                pending.cancel()
                        state.tts_done_event.set()
                        await asyncio.sleep(0)
                    if done_tid and done_tid == state.awaiting_followup_for_turn:
                        state.awaiting_followup_for_turn = ""

                        async def _open_followup() -> None:
                            for _ in range(15):
                                if state.phase == "idle":
                                    break
                                await asyncio.sleep(0.03)
                            if state.phase != "idle":
                                return
                            res = await state.start_recording(
                                source="glasses",
                                hands_free=True,
                                auto_endpoint=True,
                                no_speech_timeout_sec=8.0,
                                earcon="followup",
                                prompt_hud="● 请直接回答（免唤醒词）…",
                            )
                            await state.send_json("state.sync", state=res)

                        asyncio.create_task(_open_followup())
                elif kind == "mic.started":
                    if ev.get("turnId") == state.turn_id and state.phase == "starting":
                        was_wake_handover = state.phase == "starting" and state.mic_ready_event is None
                        state.phase = "recording"
                        state.last_hud_push = time.monotonic()
                        if state.mic_ready_event:
                            state.mic_ready_event.set()
                        if was_wake_handover:
                            await state.send_json("state.sync", state=state.snapshot())
                        if state.phone_owns_voice_input():
                            # No PCM will follow for this turn, so its lifetime is bounded by a timer instead of by audio.
                            state._arm_direct_turn_watchdog(state.turn_id)
                elif kind == "mic.local_start":
                    # The glasses microphone is already opening for a follow-up or interruption.
                    await state.register_local_voice_turn(
                        str(ev.get("turnId") or ""),
                        source=str(ev.get("source") or "glasses"),
                        hands_free=bool(ev.get("handsFree", True)),
                        auto_endpoint=bool(ev.get("autoEndpoint", True)),
                        barge=bool(ev.get("barge", False)),
                        follow_up=bool(ev.get("followUp", False)),
                    )
                elif kind == "question.select":
                    # Accept only an index from the current phone. Resolve it against the original options.
                    tid = ev.get("turnId")
                    pending = state.question
                    if (not pending or state.bridge_ws is not ws or tid != state.turn_id
                            or state.phase != "recording" or not state.glasses_available()
                            or not state.device.get("continuousFollowUp") or state.tts_cancel.is_set()):
                        continue
                    choice = pending.select(tid, ev.get("index"))
                    if choice:
                        state._release_direct_turn_watchdog()
                        state.phase = "thinking"
                        state.turn_source = "voice"
                        state.last_transcript = choice.text
                        state.voice_timing = VoiceTiming(tid, time.monotonic())
                elif kind == "mic.cancelled":
                    # The phone dropped its own turn (cancel, silence, or too short): it has shown the notice already.
                    tid = str(ev.get("turnId") or "")
                    if tid and tid == state.turn_id and state.phase in ("starting", "recording"):
                        state.cancel_question()
                        state.speech_turn = None
                        state.turn_auto_endpoint = False
                        state.phase = "idle"
                        state.last_error = ""
                        state._release_direct_turn_watchdog()
                        await state.send_json("state.sync", state=state.snapshot())
                elif kind == "mic.audio":
                    # One finished utterance, encoded on the phone. It is the only audio that ever crosses the tunnel.
                    try:
                        duration_ms = int(ev.get("durationMs") or 0)
                    except (TypeError, ValueError):
                        duration_ms = 0
                    result = await state.submit_audio_utterance(
                        str(ev.get("audioBase64") or ""),
                        turn_id=str(ev.get("turnId") or ""),
                        fmt=str(ev.get("format") or ""),
                        duration_ms=duration_ms,
                        barge=bool(ev.get("barge")), follow_up=bool(ev.get("followUp")),
                        voice_metadata=ev.get("voiceContext"),
                        played_char=ev.get("playedChar"), deferred=bool(ev.get("deferred")),
                        hands_free=bool(ev.get("handsFree", True)),
                        speak=bool(ev.get("speak", True)),
                        push_hud=bool(ev.get("pushHud", False)),
                    )
                    if result.get("error") == "HOST_OFFLINE":
                        # Let the phone keep this upload queued until it reaches a live owner.
                        await ws.close(code=1013)
                        break
                    if result.get("ok") is False:
                        if ev.get("turnId") == state.turn_id and state.phase in ("starting", "recording"):
                            state._release_direct_turn_watchdog()
                            state.phase = "idle"
                            state.speech_turn = None
                        await state.send_json("mic.rejected", turnId=ev.get("turnId"), error=result["error"])
                    else:
                        await state.send_json("mic.accepted", turnId=ev.get("turnId"))
                elif kind == "hud.local_page":
                    # The phone paginated this deck itself and flipped to a page: mirror its cursor, do not repaint.
                    try:
                        page_idx, page_cnt = int(ev.get("pageIndex") or 0), int(ev.get("pageCount") or 0)
                    except (TypeError, ValueError):
                        page_idx, page_cnt = 0, 0
                    source = ev.get("turnId")
                    manual = ev.get("manual") is True
                    # A manual stop can precede the final summary for a streaming deck.
                    stopped = manual and source == state.turn_id and ev.get("pages") is not None
                    if source and (source == state.hud_turn_id or stopped):
                        if not state.adopt_hud_cursor(page_idx, page_cnt, ev.get("pages")):
                            continue
                        state.hud_turn_id = source
                        if manual:
                            state.hud_manual_override = True
                elif kind == "mic.rollover":
                    state.rollover_count = int(ev.get("segment", state.rollover_count + 1))
                    if state.speech_turn is not None and not state.phone_owns_voice_input():
                        await asyncio.to_thread(state.speech_turn.flush_segment)
                elif kind == "mic.error":
                    if ev.get("turnId") == state.turn_id and state.phase in ("starting", "recording"):
                        state.cancel_question()
                        state.mic_error = str(ev.get("error", "MIC_ERROR"))
                        state.last_error = state.mic_error
                        state.phase = "idle"
                        state.speech_turn = None
                        state._release_direct_turn_watchdog()
                        if state.mic_ready_event:
                            state.mic_ready_event.set()
                elif kind == "button.toggle":
                    src = ev.get("source", "glasses")
                    clean_src = src if src in ("glasses", "phone") else "glasses"

                    async def _do_toggle(s: str = clean_src) -> None:
                        res = await state.toggle_talk(source=s)
                        await state.send_json("state.sync", state=res)

                    asyncio.create_task(_do_toggle())
                elif kind == "button.start":
                    src = ev.get("source", "glasses")
                    clean_src = src if src in ("glasses", "phone") else "glasses"
                    auto_ep = bool(ev.get("autoEndpoint", True))

                    async def _do_start(s: str = clean_src, ae: bool = auto_ep) -> None:
                        res = await state.start_recording(source=s, hands_free=ae, auto_endpoint=ae)
                        await state.send_json("state.sync", state=res)

                    asyncio.create_task(_do_start())
                elif kind == "button.stop":
                    async def _do_stop() -> None:
                        res = await state.stop_and_submit()
                        await state.send_json("state.sync", state=res)

                    asyncio.create_task(_do_stop())
                elif kind == "button.cancel":
                    async def _do_cancel() -> None:
                        res = await state.cancel_recording()
                        await state.send_json("state.sync", state=res)

                    asyncio.create_task(_do_cancel())
                elif kind == "voice.set":
                    await apply_voice_change(
                        ev.get("voiceId"),
                        ev.get("ttsMode"),
                        preview=bool(ev.get("preview", False)),
                    )
                elif kind == "reasoning.set":
                    with contextlib.suppress(ValueError):
                        await apply_reasoning_change(ev.get("effort"))
                elif kind == "hud.page":
                    act = str(ev.get("action") or "next")
                    raw_p = ev.get("page")
                    await state.navigate_hud_page(
                        act,
                        page=int(raw_p) if raw_p is not None else None,
                        manual=True,
                        sync_state=True,
                    )
                elif kind == "camera.chunk" and state.bridge_ws is ws:
                    req_id = ev.get("requestId", "")
                    receiver = state.asset_receivers.get(req_id)
                    future = state.pending_rpc.get(req_id)
                    if receiver and future and not future.done():
                        try:
                            await asyncio.to_thread(receiver.append, ev)
                        except (ValueError, OSError) as exc:
                            if not future.done():
                                future.set_result({"ok": False, "error": str(exc) if isinstance(exc, ValueError)
                                                   else "ASSET_WRITE_FAILED"})
                elif kind in ("camera.result", "rpc.result") and state.bridge_ws is ws:
                    req_id = ev.get("requestId", "")
                    fut = state.pending_rpc.get(req_id)
                    if fut is not None and not fut.done():
                        if req_id in state.media_uploads:
                            # A small error is allowed before upload (e.g. camera busy).
                            # Never treat a WebSocket payload as delivery.
                            if ev.get("ok") is not False:
                                continue
                            ev = {k: ev[k] for k in ("ok", "captureId", "error", "recording", "recordingTurn") if k in ev}
                        fut.set_result(ev)
                elif kind == "ping":
                    await state.send_json("pong", ts=ev.get("ts"))
        except WebSocketDisconnect:
            pass
        finally:
            await portal.close()
            if state.bridge_ws is ws:
                state.cancel_question()
                state.bridge_ws = None
                state.device.update(contentVersion=None, lensContentVersion=0, voiceQuestions=False, assetTransfer=False, mediaHttp=False, phonePhotos=False, phoneFiles=False, conversationEnd=False, ttsBackend=None, fullDuplexBargeIn=None)
                state.device["phoneConnected"] = False
                state.device["glassesConnected"] = False
                # The next bridge may be an older build that still streams PCM and plays server-synthesized audio.
                state.device["ttsEngine"] = None
                state.device["audioInput"] = None
                state.device["continuousFollowUp"] = None
                state._release_direct_turn_watchdog()
                if state.tts_abort_event is not None:
                    state.tts_abort_event.set()
                if state.phase in ("starting", "recording"):
                    state.phase = "idle"
                    state.speech_turn = None
                    if state.mic_ready_event:
                        state.mic_error = "PHONE_DISCONNECTED"
                        state.mic_ready_event.set()
                elif state.phase in ("speaking", "thinking"):
                    await state.stop_presentation(notify=False)
                for req_id, fut in state.pending_rpc.items():
                    if req_id not in state.media_uploads and not fut.done():
                        fut.set_exception(ConnectionError("Android bridge disconnected"))

    @contextlib.asynccontextmanager
    async def lifespan(_app: Starlette):
        if state.audio_cache_dir == AUDIO_CACHE_DIR:
            with contextlib.suppress(OSError):
                state.audio_cache_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
                os.chmod(state.audio_cache_dir, 0o700)
        with contextlib.suppress(Exception):
            await state.codex.ensure_master_thread()
            print("[jarvisd] Connected to Codex master thread", flush=True)
        # Never run ipconfig or the Tailscale CLI on a voice, page or playback callback.
        async def refresh_endpoints() -> None:
            while True:
                with contextlib.suppress(OSError):
                    await asyncio.to_thread(expire_phone_files, state.audio_cache_dir.parent / "phone-files")
                await asyncio.sleep(30)
                state.endpoints = await asyncio.to_thread(detect_mac_endpoints, PORT)

        state.endpoints = await asyncio.to_thread(detect_mac_endpoints, PORT)
        discovery = asyncio.create_task(refresh_endpoints())
        try:
            async with speaker_gateway(state, speaker_dir):
                yield
        finally:
            discovery.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await discovery
            if getattr(state.speech, "neural", None) is not None:
                with contextlib.suppress(Exception):
                    state.speech.neural.close()
            state.tts_executor.shutdown(wait=False)
            await state.codex.conn.close()

    routes = [
        Route("/api/v1/health", health, methods=["GET"]),
        Route("/api/v1/media", media_transfer, methods=["GET", "POST"]),
        Route("/api/v1/status", get_status, methods=["GET"]),
        Route("/api/v1/talk/toggle", post_toggle, methods=["POST"]),
        Route("/api/v1/talk/start", post_start, methods=["POST"]),
        Route("/api/v1/talk/stop", post_stop, methods=["POST"]),
        Route("/api/v1/talk/cancel", post_cancel, methods=["POST"]),
        Route("/api/v1/talk/interrupt", post_interrupt, methods=["POST"]),
        Route("/api/v1/master-thread", master_thread_endpoint, methods=["GET"]),
        Route("/api/v1/master-thread/reset", reset_context, methods=["POST"]),
        Route("/api/v1/reasoning", reasoning_endpoint, methods=["GET", "POST"]),
        Route("/api/v1/voice", voice_endpoint, methods=["GET", "POST"]),
        Route("/api/v1/recordings/{name}", recording_endpoint, methods=["GET"]),
        Route("/api/v1/history", history_endpoint, methods=["GET"]),
        Route("/api/v1/photos/{name}", photo_endpoint, methods=["GET"]),
        Route("/api/v1/chat/audio", chat_audio_endpoint, methods=["POST"]),
        Route("/api/v1/hud/page", hud_page_endpoint, methods=["POST"]),
        Route("/internal/glasses/ask", internal_ask, methods=["POST"]),
        Route("/internal/glasses/end", internal_end_conversation, methods=["POST"]),
        Route("/internal/glasses/listen", internal_listen, methods=["POST"]),
        Route("/internal/glasses/hud", internal_hud, methods=["POST"]),
        Route("/internal/glasses/speak", internal_speak, methods=["POST"]),
        Route("/internal/glasses/camera", internal_camera, methods=["POST"]),
        Route("/internal/glasses/control", internal_glasses_control, methods=["POST"]),
        Route("/internal/glasses/band", internal_band_control, methods=["POST"]),
        Route("/internal/phone/control", internal_phone_control, methods=["POST"]),
        WebSocketRoute("/ws/bridge", ws_bridge),
    ]
    app = Starlette(routes=routes, lifespan=lifespan)
    app.state.hub = state
    return app


if __name__ == "__main__":
    raise SystemExit("请使用 jarvis start 手动上线。")
