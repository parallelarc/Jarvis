"""Jarvis Hub (jarvisd) — Single-port central daemon on macOS.

Unifies:
1. Persistent multiplexed WebSocket (/ws/bridge) for Android GlassesBridgeService
2. Synchronous-ready REST API (/api/v1/talk/toggle, /api/v1/status, ...) for Apple Watch Double-Pinch & CLI
3. Localhost internal RPC (/internal/glasses/*) for the resident jarvis_glasses MCP server
4. Unified Streaming ASR (live HUD captions + multi-minute SenseVoice segmentation) + MLX Qwen3-TTS (Serena)
5. Direct connection to the shared Codex daemon Master Thread ("Jarvis · 眼镜主控")
"""
from __future__ import annotations

import asyncio
import base64
from collections import deque
from concurrent.futures import ThreadPoolExecutor
import contextlib
import hmac
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
from threading import Event
import time
from typing import Any

from starlette.applications import Starlette
from starlette.requests import Request
from starlette.responses import JSONResponse, Response
from starlette.routing import Route, WebSocketRoute
from starlette.websockets import WebSocket, WebSocketDisconnect
import uvicorn

from codex_hub import APP_SUPPORT, VOICE_DIRECT_NOTE, VOICE_TURN_LABEL, CodexHub, resolve_jarvis_version
from speech_engine import (
    SpeechEngine,
    SpeechTurnSession,
    count_speakable_chars,
    format_hud_page,
    is_genuine_barge_in,
    is_voice_cancel_phrase,
    paginate_for_hud,
    phrase_boundary,
    strip_wake_prefix,
    summarize_for_hud,
)

REPO_ROOT = Path(__file__).resolve().parents[2]
SECRETS_DIR = Path(os.getenv("JARVIS_SECRETS_DIR", REPO_ROOT / "secrets"))
TOKEN_FILE = SECRETS_DIR / "jarvis.token"
PHOTO_CACHE_DIR = Path(tempfile.gettempdir()) / "jarvis-photos"
PORT = int(os.getenv("JARVIS_PORT", "18768"))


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
        return Path(tempfile.gettempdir()) / "jarvis-audio"
    return app_support.expanduser() / "audio_cache"


AUDIO_CACHE_DIR = resolve_audio_cache_dir()
# Only the newest few utterances are kept on disk for the Codex turn that consumes them.
MAX_CACHED_VOICE_FILES = 30
MAX_VOICE_UPLOAD_BYTES = 6 * 1024 * 1024
# A phone-owned turn is capped at 120 s on the phone; past this the phone is considered gone and the hub resets.
DIRECT_TURN_WATCHDOG_SEC = 135.0
_VOICE_TURN_ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,40}$")

_FAST_PREFIX_RE = re.compile(
    r"^(?:嗨|嘿|喂|你好|哈喽|贾维斯|jarvis|hey|hi|ok|okay|请|请问|麻烦|劳驾|能不能|能|可以不可以|可不可以|可以|能否|帮我|帮忙|帮|给我|替我|现在|马上|立刻|快)+",
    re.IGNORECASE,
)
_FAST_SUFFIX_RE = re.compile(r"(?:吧|呢|啊|呀|呗|哈|哦|喔|嘛|吗|好吗|好不好|可以吗|行吗|行不行|一下)+$")
_PUNCT_RE = re.compile(r"[\s，。！？,.!?、；;：:“”\"'（）()]+")
_ANSWER_ASKS_QUESTION_RE = re.compile(r"[?？][\s\"'”’）)]*$")

_PURE_PHOTO_CMDS = {
    "拍照",
    "拍张照",
    "拍一张照",
    "拍张照片",
    "拍一张照片",
    "拍个照",
    "拍个照片",
    "拍一下照",
    "拍一下照片",
    "拍下照",
    "拍下照片",
    "咔嚓一张",
    "来张照片",
}
_PURE_VIDEO_START_CMDS = {
    "开始录像", "开始录视频", "开始拍视频", "录段视频", "录一段视频", "录个视频", "拍段视频", "拍一段视频", "拍个视频", "录像",
}
_PURE_VIDEO_STOP_CMDS = {
    "停止录像", "停止录视频", "停止拍视频", "结束录像", "结束录视频", "别录了", "停下录像", "关闭录像",
}
_PURE_BATTERY_CMDS = {
    "眼镜电量", "眼镜还有多少电", "看看眼镜电量", "查下眼镜电量", "查看眼镜电量", "眼镜多少电", "还有多少电",
}
_PURE_VOL_UP_CMDS = {"声音大一点", "声音大点", "调大音量", "音量大一点", "音量大点", "大点声"}
_PURE_VOL_DOWN_CMDS = {"声音小一点", "声音小点", "调小音量", "音量小一点", "音量小点", "小点声"}
_PURE_MUTE_CMDS = {"静音", "眼镜静音", "把声音关掉"}
_PURE_DND_ON_CMDS = {"开启勿扰", "打开勿扰", "开启勿扰模式", "打开勿扰模式", "勿扰模式"}
_PURE_DND_OFF_CMDS = {"关闭勿扰", "退出勿扰", "关闭勿扰模式", "退出勿扰模式", "取消勿扰"}
_PURE_MEDIA_PAUSE_CMDS = {"暂停", "暂停播放", "暂停音乐", "把歌停一下", "停止播放"}
_PURE_MEDIA_RESUME_CMDS = {"继续播放", "恢复播放", "接着放"}
_PURE_MEDIA_NEXT_CMDS = {"下一首", "切歌", "换一首", "下一曲"}
_PURE_MEDIA_PREV_CMDS = {"上一首", "上一曲"}
_PURE_HUD_CLOSE_CMDS = {"关闭字幕", "关闭提词器", "清屏", "关掉屏幕显示", "关闭屏幕", "关屏"}
_PURE_HUD_NEXT_CMDS = {
    "下一页", "下页", "翻页", "往后翻", "向下翻", "往下翻", "翻到下一页", "看下一页", "后面内容", "后面的内容", "下一屏",
}
_PURE_HUD_PREV_CMDS = {
    "上一页", "上页", "往前翻", "向上翻", "往上翻", "翻到上一页", "看上一页", "回上一页", "上一屏",
}
_PURE_HUD_FIRST_CMDS = {"第一页", "回到第一页", "回到开头", "从头看", "第一屏"}
_PURE_HUD_LAST_CMDS = {"最后一页", "末页", "跳到最后一页", "最后那页", "最后一屏"}

_PAST_PHOTO_RE = re.compile(
    r"(?:刚才|刚刚|刚拍|上一张|前一张|最新一张|最新那张|最近那张|最后一张|手机里那张|相册里|已经拍|拍的那张|这张照片|那张照片|这张图)"
)
_HD_DETAIL_RE = re.compile(r"(?:小字|文字|写着|写的什么|代码|报错|日志|屏幕|标签|说明书|菜单|看清|高清|原图|超清|细节)")
_EXPLICIT_RESNAP_RE = re.compile(r"(?:再拍|重拍|重新拍|拍张照|拍一张|拍个照|拍张照片)")
_TAKE_PHOTO_INTENT_RE = re.compile(r"(?:拍张照|拍一张|拍个照|拍张照片|拍照)")
_LOOK_AT_VIEW_RE = re.compile(
    r"(?:(?:看看|看下|看一看|瞧瞧|读一下|读下|认一下|识别|翻译).{0,8}(?:前面|面前|眼前|手里|手上|桌上|屏幕上|纸上|黑板上|这个|这张)"
    r"|(?:前面|面前|眼前|我手里|我手上)有什么)"
)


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


def classify_fast_hardware_command(transcript: str) -> str | None:
    """Return fast command key for unambiguous 1-step hardware commands."""
    core = _PUNCT_RE.sub("", transcript.strip())
    for _ in range(3):
        nxt = _FAST_PREFIX_RE.sub("", core)
        nxt = _FAST_SUFFIX_RE.sub("", nxt)
        if nxt == core:
            break
        core = nxt
    if core in _PURE_PHOTO_CMDS:
        return "photo"
    if core in _PURE_VIDEO_START_CMDS:
        return "video_start"
    if core in _PURE_VIDEO_STOP_CMDS:
        return "video_stop"
    if core in _PURE_BATTERY_CMDS:
        return "battery"
    if core in _PURE_VOL_UP_CMDS:
        return "volume_up"
    if core in _PURE_VOL_DOWN_CMDS:
        return "volume_down"
    if core in _PURE_MUTE_CMDS:
        return "mute"
    if core in _PURE_DND_ON_CMDS:
        return "dnd_on"
    if core in _PURE_DND_OFF_CMDS:
        return "dnd_off"
    if core in _PURE_MEDIA_PAUSE_CMDS:
        return "media_pause"
    if core in _PURE_MEDIA_RESUME_CMDS:
        return "media_resume"
    if core in _PURE_MEDIA_NEXT_CMDS:
        return "media_next"
    if core in _PURE_MEDIA_PREV_CMDS:
        return "media_prev"
    if core in _PURE_HUD_NEXT_CMDS:
        return "hud_next"
    if core in _PURE_HUD_PREV_CMDS:
        return "hud_prev"
    if core in _PURE_HUD_FIRST_CMDS:
        return "hud_first"
    if core in _PURE_HUD_LAST_CMDS:
        return "hud_last"
    if core in _PURE_HUD_CLOSE_CMDS:
        return "hud_close"
    return None


def needs_hd_photo_detail(transcript: str) -> bool:
    """True when the user specifically asks to read tiny text, screen code, labels, or full-res HD details."""
    return bool(_HD_DETAIL_RE.search(transcript))


def needs_latest_photo_attach(transcript: str) -> bool:
    """True when the user refers to a photo they just took on the glasses or the newest image in their phone gallery."""
    clean = transcript.strip()
    if not clean or classify_fast_hardware_command(clean) is not None:
        return False
    return bool(_PAST_PHOTO_RE.search(clean))


def needs_visual_precapture(transcript: str) -> bool:
    """True when the utterance asks about the live camera view so jarvisd can snap upfront before Turn 1."""
    clean = transcript.strip()
    if not clean or classify_fast_hardware_command(clean) is not None:
        return False
    if _PAST_PHOTO_RE.search(clean):
        return False
    return bool(_TAKE_PHOTO_INTENT_RE.search(clean) or _LOOK_AT_VIEW_RE.search(clean))


_ENDPOINT_CACHE: dict[int, tuple[float, dict[str, Any]]] = {}


def detect_mac_endpoints(port: int = PORT, *, ttl_sec: float = 30.0) -> dict[str, Any]:
    """Discover Mac LAN IPv4 and Tailscale 100.x.y.z IPv4 with 30s TTL cache so `snapshot()` never blocks the event loop."""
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
    for bin_path in (
        "/Applications/Tailscale.app/Contents/MacOS/Tailscale",
        "/Applications/Tailscale.app/Contents/MacOS/tailscale",
        "/opt/homebrew/bin/tailscale",
        "/usr/local/bin/tailscale",
    ):
        if Path(bin_path).is_file():
            with contextlib.suppress(Exception):
                out = subprocess.check_output([bin_path, "ip", "-4"], text=True, stderr=subprocess.DEVNULL, timeout=0.35).strip()
                if out:
                    ts_ip = out.splitlines()[0].strip()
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


def load_or_create_token(path: Path = TOKEN_FILE) -> str:
    env_tok = os.getenv("JARVIS_TOKEN", "").strip()
    if env_tok:
        return env_tok
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    if path.is_file():
        tok = path.read_text().strip()
        if len(tok) >= 24:
            return tok
    tok = secrets.token_urlsafe(24)
    path.write_text(tok + "\n")
    os.chmod(path, 0o600)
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
            if pos >= (8 if first else 2):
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


class JarvisHubState:
    """Single source of truth for device connection, active voice turn, HUD, and camera requests."""

    def __init__(
        self,
        *,
        token: str,
        speech: SpeechEngine | None = None,
        codex: CodexHub | None = None,
        audio_cache_dir: Path | None = None,
    ) -> None:
        self.token = token
        self.speech = speech or SpeechEngine(load_models=True)
        self.codex = codex or CodexHub()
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
            # "phone_edge" = the phone synthesizes and plays answers; "codex_direct" = it owns the microphone too.
            "ttsEngine": None,
            "audioInput": None,
            "updatedAt": 0.0,
        }

        # Voice state machine: idle | starting | recording | thinking | speaking
        self.phase: str = "idle"
        self.turn_id: str = ""
        self.turn_source: str = "glasses"
        self.turn_hands_free: bool = False
        self.turn_auto_endpoint: bool = False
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
        self.latest_pushed_photo: dict[str, Any] | None = None
        self.visual_context_queue: list[dict[str, Any]] = []
        self.last_steered_capture_id: str = ""
        # A phone may re-send the same finished utterance (WS failover, HTTP retry): each is answered exactly once.
        self.voice_uploads_seen: deque[str] = deque(maxlen=64)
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

    def _fresh_visual_queue(self, ttl_sec: float = 180.0) -> list[dict[str, Any]]:
        now = time.time()
        kept: list[dict[str, Any]] = []
        for item in self.visual_context_queue:
            if now - float(item.get("receivedAt", 0.0)) > ttl_sec:
                continue
            valid_paths = [p for p in (item.get("savedPaths") or []) if Path(p).is_file()]
            if valid_paths:
                kept.append({**item, "savedPaths": valid_paths})
        self.visual_context_queue = kept
        return kept

    def queued_visual_frame_count(self) -> int:
        return sum(len(item.get("savedPaths") or []) for item in self._fresh_visual_queue())

    def _pop_fresh_visual_queue(self) -> list[dict[str, Any]]:
        items = list(self._fresh_visual_queue())
        self.visual_context_queue = []
        return items

    def check_auth(self, header_val: str, query_tok: str = "") -> bool:
        candidate = ""
        if header_val.lower().startswith("bearer "):
            candidate = header_val[7:].strip()
        elif query_tok:
            candidate = query_tok.strip()
        return bool(candidate) and hmac.compare_digest(candidate, self.token)

    def snapshot(self) -> dict[str, Any]:
        rec_sec = round(self.speech_turn.duration_sec, 1) if self.speech_turn else 0.0
        live_text = self.speech_turn.preview_text if self.speech_turn else self.last_transcript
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
            "lastError": self.last_error,
            "queuedVisualCount": self.queued_visual_frame_count(),
            "hud": {
                "active": self.hud_active,
                "showingDeck": self.hud_showing_deck,
                "pageIndex": self.hud_page_index,
                "pageCount": len(self.hud_pages),
            },
            "voice": self.speech.get_voice_config(),
            "device": dict(self.device),
            "endpoints": detect_mac_endpoints(PORT),
            "masterThread": {
                "threadId": self.codex.master_thread_id,
                "name": self.codex.master_name,
                "cwd": self.codex.master_cwd,
            },
        }

    async def send_json(self, msg_type: str, **fields: Any) -> bool:
        ws = self.bridge_ws
        if ws is None:
            return False
        payload = json.dumps({"type": msg_type, **fields}, ensure_ascii=False)
        async with self.ws_send_lock:
            try:
                await ws.send_text(payload)
                return True
            except Exception:
                return False

    async def send_bytes(self, data: bytes) -> bool:
        ws = self.bridge_ws
        if ws is None:
            return False
        async with self.ws_send_lock:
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

    def phone_owns_voice_input(self) -> bool:
        """The phone opens, endpointes and encodes each voice turn itself: no microphone PCM ever reaches jarvisd."""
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
        self.hud_turn_id = str(turn_id or "")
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
            pageAction="show",
        )
        return {
            "ok": ok,
            "active": self.hud_active,
            "pageIndex": self.hud_page_index,
            "pageCount": len(self.hud_pages),
            "shown": rendered,
        }

    def adopt_hud_cursor(self, page_index: int, page_count: int = 0) -> None:
        """Mirror a page flip the phone performed on a deck it paginated itself (no reply: the next sync carries it)."""
        if self.hud_pages:
            self.hud_page_index = max(0, min(int(page_index), len(self.hud_pages) - 1))
        if page_count:
            self.hud_active = True
            self.hud_showing_deck = int(page_count) > 1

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
            self.hud_active = False
            self.hud_showing_deck = False
            self.hud_pages = []
            self.hud_page_offsets = [0]
            self.hud_page_index = 0
            self.hud_turn_id = ""
            ok = await self.send_json("hud.close")
            if sync_state:
                await self.send_json("state.sync", state=self.snapshot())
            return {"ok": ok, "active": False, "changed": True, "pageIndex": 0, "pageCount": 0, "shown": ""}

        if not self.hud_pages and self.last_answer.strip():
            pages, offsets = paginate_for_hud(self.last_answer)
            self.hud_pages = pages
            self.hud_page_offsets = offsets
            self.hud_page_index = 0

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
            pageAction=act,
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
        if source == "glasses" and not self.device.get("glassesConnected"):
            self.last_error = "GLASSES_OFFLINE"
            return {**self.snapshot(), "ok": False, "error": "GLASSES_OFFLINE", "message": "眼镜蓝牙尚未就绪"}

        self.awaiting_followup_for_turn = ""
        if self.phase in ("speaking", "thinking"):
            await self.interrupt_current()

        if self.phase in ("starting", "recording"):
            return self.snapshot()

        self.turn_id = secrets.token_hex(4)
        self.turn_source = source
        self.turn_hands_free = hands_free
        self.turn_auto_endpoint = auto_endpoint
        self.turn_no_speech_timeout = no_speech_timeout_sec
        self.turn_custom_wake_phrase = str(self.device.get("customWakePhrase") or "")
        self.auto_endpoint_triggered = False
        self.phase = "starting"
        self.last_error = ""
        self.mic_error = ""
        self.rollover_count = 0
        self.speech_turn = self.speech.new_turn()
        ready_ev = asyncio.Event()
        self.mic_ready_event = ready_ev

        mic_payload: dict[str, Any] = {
            "turnId": self.turn_id,
            "source": source,
            # Turn parameters for a phone that opens and endpointes the microphone itself; older bridges ignore them.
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
        except TimeoutError:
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

        qn = self.queued_visual_frame_count()
        if prompt_hud:
            await self.push_hud(prompt_hud)
        elif qn > 0:
            await self.push_hud(f"● 正在听 00:00 · 📎{qn}帧\n画面已就绪，请直接说话…")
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
        self.awaiting_followup_for_turn = ""
        if self.phase in ("speaking", "thinking"):
            await self.interrupt_current()
        elif self.phase in ("starting", "recording"):
            old_tid = self.turn_id
            self.speech_turn = None
            await self.send_json("mic.cancel", turnId=old_tid)

        clean_tid = (turn_id or interaction_id.replace("-", "") or secrets.token_hex(4))[:8]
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
        self.speech_turn = self.speech.new_turn()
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
            await self.interrupt_current()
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
        qn = self.queued_visual_frame_count()
        tag = f" · 📎{qn}帧" if qn > 0 else ""
        await self.push_hud(f"● 已唤醒{tag}\n请直接说话…")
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

        # Case 2: Spoken cancel phrase ("算了" / "取消")
        if is_voice_cancel_phrase(cleaned):
            self.speech_turn = None
            self.phase = "idle"
            await self.send_json("earcon.play", kind="cancel")
            await self.push_hud("○ 已取消")
            res = self.snapshot()
            await self.send_json("state.sync", state=res)
            return res

        # Case 3: User spoke wake word + command in one breath -> submit immediately!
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
        fast_cmd = classify_fast_hardware_command(transcript)
        if fast_cmd is not None:
            self.active_turn_task = asyncio.create_task(self._run_fast_hardware_turn(tid, transcript, fast_cmd, t_stop, asr_ms))
            return self.snapshot()

        preview_q = transcript if len(transcript) <= 28 else ("…" + transcript[-27:])
        await self.push_hud(f"◐ Jarvis 思考中\n「{preview_q}」")
        self.active_turn_task = asyncio.create_task(
            self._run_codex_and_speak(tid, transcript, t_stop=t_stop, asr_ms=asr_ms, hands_free=hands_free)
        )
        return self.snapshot()

    async def stop_and_submit(self) -> dict[str, Any]:
        if self.phase not in ("recording", "starting") or self.speech_turn is None:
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

        if was_hands_free and is_voice_cancel_phrase(transcript):
            self.phase = "idle"
            await self.send_json("earcon.play", kind="cancel")
            await self.push_hud("○ 已取消")
            return self.snapshot()

        return await self._dispatch_finalized_transcript(tid, transcript, t_stop, asr_ms, hands_free=was_hands_free)

    async def cancel_recording(self) -> dict[str, Any]:
        tid = self.turn_id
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
            await self.interrupt_current()
        return self.snapshot()

    async def register_local_voice_turn(
        self,
        turn_id: str,
        *,
        source: str = "glasses",
        hands_free: bool = True,
        auto_endpoint: bool = True,
        barge: bool = False,
    ) -> dict[str, Any]:
        """Track a voice turn the phone opened itself: jarvisd only learns when the mic is live and when audio lands."""
        clean_tid = turn_id if _VOICE_TURN_ID_RE.match(turn_id) else secrets.token_hex(4)
        self.awaiting_followup_for_turn = ""
        if self.phase in ("speaking", "thinking"):
            await self.interrupt_current()
        elif self.phase in ("starting", "recording") and self.turn_id != clean_tid:
            # A local turn that was never finished (or a stale server-driven one) is dropped without a round trip.
            self.speech_turn = None
            if not self.phone_owns_voice_input():
                await self.send_json("mic.cancel", turnId=self.turn_id)
        self.turn_id = clean_tid
        self.turn_source = source if source in ("glasses", "phone") else "glasses"
        self.turn_hands_free = hands_free
        self.turn_auto_endpoint = auto_endpoint
        self.turn_no_speech_timeout = 7.5
        self.turn_custom_wake_phrase = str(self.device.get("customWakePhrase") or "")
        self.auto_endpoint_triggered = False
        self.last_error = ""
        self.mic_error = ""
        self.rollover_count = 0
        self.speech_turn = self.speech.new_turn()
        self.mic_ready_event = None
        # A promoted barge-in reuses a microphone that is already live; otherwise `mic.started` confirms the first frame.
        self.phase = "recording" if barge else "starting"
        self.last_hud_push = time.monotonic()
        self._arm_direct_turn_watchdog(clean_tid)
        res = self.snapshot()
        await self.send_json("state.sync", state=res)
        return res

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
        self.last_error = "MIC_TIMEOUT"
        await self.send_json("mic.cancel", turnId=turn_id)
        await self.send_json("state.sync", state=self.snapshot())

    def _save_voice_utterance(self, audio: bytes, fmt: str) -> Path:
        """Persist one uploaded utterance for the Codex turn and keep only the newest files on disk."""
        self.audio_cache_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
        with contextlib.suppress(OSError):
            os.chmod(self.audio_cache_dir, 0o700)
        saved = self.audio_cache_dir / f"utt_{int(time.time() * 1000)}_{secrets.token_hex(4)}.{fmt}"
        # Created owner-only from the first byte: the file is a recording of the user's voice.
        fd = os.open(saved, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "wb") as fh:
            fh.write(audio)
        entries: list[tuple[float, str, Path]] = []
        for p in self.audio_cache_dir.glob("utt_*"):
            if p.suffix not in (".m4a", ".wav"):
                continue
            with contextlib.suppress(OSError):
                entries.append((p.stat().st_mtime, p.name, p))
        entries.sort(key=lambda item: (item[0], item[1]), reverse=True)
        for _, _, stale in entries[MAX_CACHED_VOICE_FILES:]:
            with contextlib.suppress(OSError):
                stale.unlink()
        return saved

    async def submit_audio_utterance(
        self,
        audio_b64: str,
        *,
        turn_id: str = "",
        fmt: str = "",
        duration_ms: int = 0,
        hands_free: bool = True,
        speak: bool = True,
        push_hud: bool = False,
        profile_note: str = "",
    ) -> dict[str, Any]:
        """Hand one finished, phone-encoded utterance straight to Codex as a local audio input (no ASR on the Mac)."""
        tid = turn_id if _VOICE_TURN_ID_RE.match(turn_id) else secrets.token_hex(4)
        if tid in self.voice_uploads_seen:
            return {**self.snapshot(), "ok": True, "duplicate": True}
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
        self.voice_uploads_seen.append(tid)

        saved = await asyncio.to_thread(self._save_voice_utterance, audio, ext)
        dur_sec = max(0, min(int(duration_ms or 0), 600_000)) / 1000.0
        display_label = f"语音指令 ({dur_sec:.1f}s)" if dur_sec > 0 else VOICE_TURN_LABEL

        if self.phase in ("starting", "recording"):
            self.speech_turn = None
            self.turn_auto_endpoint = False
        elif self.phase in ("thinking", "speaking"):
            await self.interrupt_current()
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
        self.active_turn_task = asyncio.create_task(
            self._run_codex_and_speak(
                tid,
                display_label,
                hands_free=hands_free,
                speak_tts=speak,
                push_to_hud=push_hud,
                user_profile_note=profile_note,
                local_audio_path=str(saved),
            )
        )
        res = self.snapshot()
        await self.send_json("state.sync", state=res)
        return res

    async def interrupt_current(self) -> dict[str, Any]:
        self.awaiting_followup_for_turn = ""
        self.barge_turn = None
        self.barge_speaking_tid = ""
        self.tts_cancel.set()
        if self.tts_abort_event is not None:
            self.tts_abort_event.set()
        await self.send_json("tts.interrupt")
        await self.codex.interrupt_master()
        task, self.active_turn_task = self.active_turn_task, None
        current_task = asyncio.current_task()
        if task is not None and task is not current_task and not task.done():
            task.cancel()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await task
        if self.phase in ("thinking", "speaking"):
            self.phase = "idle"
        return self.snapshot()

    async def submit_text_prompt(
        self,
        text: str,
        *,
        speak: bool = False,
        push_hud: bool = False,
        snap_photo: bool = False,
        profile_note: str = "",
        uploaded_images: list[dict[str, Any]] | None = None,
    ) -> dict[str, Any]:
        """Directly trigger a Jarvis Master Thread turn from manual text/image input on the phone App."""
        valid_uploads: list[dict[str, Any]] = []
        for item in (uploaded_images or [])[:4]:
            if not isinstance(item, dict):
                continue
            b64 = str(item.get("jpegBase64") or "").strip()
            if not b64:
                continue
            try:
                raw = base64.b64decode(b64, validate=False)
                if len(raw) >= 64:
                    valid_uploads.append({"jpegBase64": b64})
            except Exception:
                continue

        clean = text.strip()
        if not clean and (valid_uploads or snap_photo):
            clean = "请结合附图帮我分析。"
        if not clean:
            return {**self.snapshot(), "ok": False, "error": "EMPTY_TEXT", "message": "请输入对话内容"}

        self.awaiting_followup_for_turn = ""
        if self.phase in ("recording", "starting"):
            await self.cancel_recording()
        elif self.phase in ("thinking", "speaking"):
            await self.interrupt_current()

        tid = secrets.token_hex(4)
        self.turn_id = tid
        self.turn_source = "text"
        self.turn_hands_free = False
        self.turn_auto_endpoint = False
        self.phase = "thinking"
        self.last_transcript = clean
        self.streaming_answer = ""
        self.active_activity = ""
        self.last_error = ""
        t_now = time.monotonic()

        fast_cmd = None if (snap_photo or valid_uploads) else classify_fast_hardware_command(clean)
        if fast_cmd is not None and (fast_cmd == "battery" or self.bridge_ws is not None):
            self.active_turn_task = asyncio.create_task(
                self._run_fast_hardware_turn(
                    tid,
                    clean,
                    fast_cmd,
                    t_now,
                    0,
                    speak_tts=speak,
                    push_to_hud=push_hud,
                )
            )
        else:
            if push_hud:
                preview_q = clean if len(clean) <= 28 else ("…" + clean[-27:])
                await self.push_hud(f"◐ Jarvis 思考中\n「{preview_q}」")
            self.active_turn_task = asyncio.create_task(
                self._run_codex_and_speak(
                    tid,
                    clean,
                    t_stop=t_now,
                    asr_ms=0,
                    hands_free=False,
                    speak_tts=speak,
                    push_to_hud=push_hud,
                    force_snap_photo=snap_photo,
                    user_profile_note=profile_note,
                    uploaded_images=valid_uploads,
                )
            )
        res = self.snapshot()
        await self.send_json("state.sync", state=res)
        return res

    async def toggle_talk(self, source: str = "glasses") -> dict[str, Any]:
        """Primary Apple Watch Double-Pinch & Android 1-tap toggle."""
        if self.phase in ("recording", "starting"):
            return await self.stop_and_submit()
        if self.phase in ("speaking", "thinking"):
            await self.interrupt_current()
            return await self.start_recording(source=source)
        return await self.start_recording(source=source)

    async def _speak_direct(self, turn_id: str, sentence: str, *, voice_id: str | None = None) -> int:
        """Synthesize and stream short or multi-sentence text using fast-start clause splitting + parallel prefetch."""
        if self.phone_owns_tts():
            return await self._speak_as_phone_clauses(turn_id, sentence, voice_id=voice_id)
        batches = split_batches_for_pipelined_tts(sentence)
        if not batches:
            return -1
        self.tts_cancel = Event()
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
                        self.tts_cancel,
                        voice_id=voice_id,
                    )
                finally:
                    loop.call_soon_threadsafe(cq.put_nowait, None)

            fut = loop.run_in_executor(self.tts_executor, synth)
            jobs.append((q, fut))

        try:
            for q, fut in jobs:
                while not self.tts_cancel.is_set():
                    pcm = await q.get()
                    if pcm is None:
                        break
                    if self.tts_cancel.is_set():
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
                if self.tts_cancel.is_set():
                    break
            if started_audio and not self.tts_cancel.is_set() and wire_buf:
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
            if started_audio and not self.tts_cancel.is_set():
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
        clauses = split_phone_clauses(text)
        if not clauses:
            return -1
        self.tts_cancel = Event()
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
                if self.tts_cancel.is_set():
                    break
                await self.send_json(
                    "tts.clause",
                    turnId=turn_id,
                    index=idx,
                    text=piece,
                    charStart=char_start,
                    charEnd=char_end,
                )
            if self.tts_cancel.is_set():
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
        if self.bridge_ws is None or self.tts_cancel.is_set():
            return False
        if done_ev.is_set():
            return True
        budget = min(900.0, max(0.05, self.phone_tts_done_base_timeout_sec + max(0, spoken_chars) * 0.30))
        abort_ev = asyncio.Event()
        prev_abort = self.tts_abort_event
        self.tts_abort_event = abort_ev
        if self.tts_cancel.is_set() or self.bridge_ws is None:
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
            return done_task in finished and done_ev.is_set() and not self.tts_cancel.is_set()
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
        """Speak standalone text (bubble replay, voice audition, or MCP glasses_speak) with full phase & state.sync lifecycle."""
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
            await self.interrupt_current()

        self.turn_id = tid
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

    async def _speak_ack_while_capturing(self, turn_id: str, cue: str = "好，我看一下。") -> None:
        """Play a brief ~0.8s acknowledgement over A2DP concurrently while a 12MP HD photo imports, restoring `thinking` afterwards."""
        if self.bridge_ws is None or self.tts_cancel.is_set() or self.turn_id != turn_id:
            return
        ack_tid = f"{turn_id}-ack"
        with contextlib.suppress(Exception):
            await self._speak_direct(ack_tid, cue)
        if self.turn_id == turn_id and not self.tts_cancel.is_set():
            self.phase = "thinking"
            if self.phone_owns_tts():
                # The phone played the cue under its own turn id and is now idle locally: bring it back to `thinking`.
                await self.send_json("state.sync", state=self.snapshot())

    async def _snap_and_cache_photo(self, high_res: bool = False, *, for_ai_context: bool = True) -> dict[str, Any]:
        res = await self.call_bridge_rpc(
            "camera.snap",
            timeout=90.0 if high_res else 45.0,
            highRes=high_res,
            forAiContext=for_ai_context,
        )
        return self._persist_photo_result(res, default_suffix="hd" if res.get("isHd") else "preview")

    async def _fetch_latest_phone_photo(self, high_res: bool = False) -> dict[str, Any]:
        res = await self.call_bridge_rpc(
            "camera.latest_phone",
            timeout=90.0 if high_res else 15.0,
            highRes=high_res,
        )
        return self._persist_photo_result(res, default_suffix="latest")

    def _persist_photo_result(self, res: dict[str, Any], default_suffix: str = "preview") -> dict[str, Any]:
        if res.get("jpegBase64"):
            PHOTO_CACHE_DIR.mkdir(parents=True, exist_ok=True)
            raw = base64.b64decode(res["jpegBase64"])
            cid = str(res.get("captureId") or secrets.token_hex(4))
            safe_cid = re.sub(r"[^A-Za-z0-9_.-]+", "_", cid)[:24]
            saved = PHOTO_CACHE_DIR / f"{safe_cid}_{default_suffix}.jpg"
            saved.write_bytes(raw)
            res["savedPath"] = str(saved)
        return res

    def _persist_multi_frame_result(self, res: dict[str, Any], default_prefix: str = "clip") -> dict[str, Any]:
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
            if not isinstance(frame, dict) or not frame.get("jpegBase64"):
                continue
            raw = base64.b64decode(frame["jpegBase64"])
            saved = PHOTO_CACHE_DIR / f"{safe_cid}_{default_prefix}_f{idx:02d}.jpg"
            saved.write_bytes(raw)
            frame["savedPath"] = str(saved)
            saved_paths.append(str(saved))
        if saved_paths:
            res["savedPath"] = saved_paths[0]
            res["savedPaths"] = saved_paths
        return res

    async def ingest_async_visual_context(self, ev: dict[str, Any], *, default_kind: str = "photo") -> int:
        """Persist asynchronous photo/video frames and either hot-steer an active Codex turn or queue for the next utterance."""
        raw_cid = str(ev.get("captureId") or "").strip()
        if raw_cid and (
            raw_cid == self.last_steered_capture_id
            or any(item.get("captureId") == raw_cid for item in self._fresh_visual_queue())
        ):
            return self.queued_visual_frame_count()
        kind = str(ev.get("kind") or default_kind)
        persisted = self._persist_multi_frame_result(dict(ev), default_prefix=f"async_{kind}")
        saved_paths: list[str] = list(persisted.get("savedPaths") or [])
        if not saved_paths:
            return self.queued_visual_frame_count()

        cid = str(persisted.get("captureId") or "")
        mode = str(persisted.get("captureMode") or f"async_{kind}")
        frames = persisted.get("frames") if isinstance(persisted.get("frames"), list) else []
        last_frame = frames[-1] if frames and isinstance(frames[-1], dict) else persisted
        self.latest_pushed_photo = {
            "captureId": cid,
            "takenAt": persisted.get("takenAt", int(time.time() * 1000)),
            "width": last_frame.get("width", persisted.get("width", 0)),
            "height": last_frame.get("height", persisted.get("height", 0)),
            "savedPath": saved_paths[-1],
            "receivedAt": time.time(),
        }

        if self.phase == "thinking" and getattr(self.codex, "active_turn_id", None):
            note = (
                f"[用户在你思考期间异步补录了一段眼镜短视频（共抽取 {len(saved_paths)} 张时间线关键帧，captureId={cid}），请结合最新动态画面继续回答。]"
                if kind == "video" and len(saved_paths) > 1
                else f"[用户在你思考期间异步补拍了 {len(saved_paths)} 张眼镜第一视角画面（captureId={cid}），请结合最新画面继续回答。]"
            )
            if await self.codex.steer_master_images(note, saved_paths):
                if cid:
                    self.last_steered_capture_id = cid
                await self.push_hud(f"◐ 已注入 {len(saved_paths)} 帧新画面\nJarvis 正在结合画面思考…")
                await self.send_json("state.sync", state=self.snapshot())
                print(f"[camera] Hot-steered {len(saved_paths)} async {kind} frame(s) into active Codex turn ({cid})", flush=True)
                return 0

        self._fresh_visual_queue()
        self.visual_context_queue.append(
            {
                "kind": kind,
                "captureId": cid,
                "captureMode": mode,
                "savedPaths": saved_paths,
                "receivedAt": time.time(),
            }
        )
        total_queued = self.queued_visual_frame_count()
        await self.send_json("state.sync", state=self.snapshot())
        print(f"[camera] Queued {len(saved_paths)} async {kind} frame(s) for AI context (total={total_queued}, cid={cid})", flush=True)
        return total_queued

    async def _run_fast_hardware_turn(
        self,
        turn_id: str,
        transcript: str,
        cmd: str,
        t_stop: float,
        asr_ms: int,
        *,
        speak_tts: bool = True,
        push_to_hud: bool = True,
    ) -> None:
        """Zero-LLM ~1-2.5s fast path for unambiguous shutter, video, and battery commands."""
        t_act = time.monotonic()
        attached_images: list[dict[str, Any]] = []
        await self.send_json("chat.turn_started", turnId=turn_id, transcript=transcript, images=[], speak=speak_tts)
        try:
            if cmd == "photo":
                res = await self._snap_and_cache_photo(high_res=False, for_ai_context=False)
                act_ms = int((time.monotonic() - t_act) * 1000)
                if res.get("ok"):
                    answer = "拍好了，已保存到相册。"
                    hud = "✓ 拍照完成\n已保存到手机相册"
                    if res.get("savedPath"):
                        p = Path(str(res["savedPath"]))
                        if p.name:
                            attached_images.append({"filename": p.name, "exists": p.is_file()})
                else:
                    err = res.get("error", "未知错误")
                    answer = "抱歉，刚才相机没有响应，请检查眼镜是否展开佩戴。"
                    hud = f"! 拍照未成功\n{err}"
            elif cmd == "video_start":
                res = await self.call_bridge_rpc("camera.video_start", timeout=10.0, hyperlapse=False)
                act_ms = int((time.monotonic() - t_act) * 1000)
                answer = "开始录像了。" if res.get("ok") else "抱歉，录像没有启动成功。"
                hud = "● 正在录像" if res.get("ok") else "! 录像启动失败"
            elif cmd == "video_stop":
                res = await self.call_bridge_rpc("camera.video_stop", timeout=10.0)
                act_ms = int((time.monotonic() - t_act) * 1000)
                answer = "录像已停止。" if res.get("ok") else "当前没有正在进行的录像。"
                hud = "■ 录像已停止" if res.get("ok") else "○ 未在录像"
            elif cmd in ("volume_up", "volume_down", "mute"):
                cur = await self.call_bridge_rpc("glasses.control", timeout=6.0, action="volume_get")
                base_pct = int(cur.get("percent") if cur.get("percent") is not None else 50)
                target = 0 if cmd == "mute" else max(0, min(100, base_pct + (15 if cmd == "volume_up" else -15)))
                res = await self.call_bridge_rpc("glasses.control", timeout=8.0, action="volume_set", percent=target)
                act_ms = int((time.monotonic() - t_act) * 1000)
                answer = "已静音。" if cmd == "mute" else f"音量已调到百分之{target}。"
                hud = f"♪ 音量 {target}%"
            elif cmd in ("dnd_on", "dnd_off"):
                on = cmd == "dnd_on"
                await self.call_bridge_rpc("glasses.control", timeout=8.0, action="dnd_set", enabled=on)
                act_ms = int((time.monotonic() - t_act) * 1000)
                answer = "已开启眼镜勿扰模式。" if on else "已关闭勿扰模式。"
                hud = "☾ 勿扰模式已开启" if on else "○ 勿扰模式已关闭"
            elif cmd in ("media_pause", "media_resume", "media_next", "media_prev"):
                ctrl_map = {
                    "media_pause": ("PAUSE", "已暂停播放。", "❚❚ 已暂停"),
                    "media_resume": ("RESUME", "继续播放。", "▶ 继续播放"),
                    "media_next": ("NEXT", "已切到下一首。", "⏭ 下一首"),
                    "media_prev": ("PREVIOUS", "已回到上一首。", "⏮ 上一首"),
                }
                ctrl, ok_ans, ok_hud = ctrl_map[cmd]
                res = await self.call_bridge_rpc("phone.control", timeout=8.0, action="media_control", control=ctrl)
                act_ms = int((time.monotonic() - t_act) * 1000)
                answer = ok_ans if res.get("ok") else "当前没有正在播放的媒体。"
                hud = ok_hud if res.get("ok") else "○ 无播放媒体"
            elif cmd in ("hud_next", "hud_prev", "hud_first", "hud_last"):
                act_map = {
                    "hud_next": "next",
                    "hud_prev": "prev",
                    "hud_first": "first",
                    "hud_last": "last",
                }
                nav = await self.navigate_hud_page(act_map[cmd], manual=True, sync_state=False)
                act_ms = int((time.monotonic() - t_act) * 1000)
                total_p = int(nav.get("pageCount") or 0)
                idx_p = int(nav.get("pageIndex") or 0)
                if total_p <= 0:
                    answer = "当前屏幕上没有可翻页的内容。"
                    hud = "○ 当前无分页内容"
                    if push_to_hud:
                        await self.push_hud(hud)
                elif total_p == 1:
                    answer = "当前内容只有一页。"
                    hud = str(nav.get("shown") or "")
                elif not nav.get("changed") and cmd == "hud_next":
                    answer = f"已经是最后一页，共{total_p}页。"
                    hud = str(nav.get("shown") or "")
                elif not nav.get("changed") and cmd == "hud_prev":
                    answer = "已经是第一页。"
                    hud = str(nav.get("shown") or "")
                else:
                    answer = f"第{idx_p + 1}页，共{total_p}页。"
                    hud = str(nav.get("shown") or "")
                # navigate_hud_page already sent the exact formatted page to glasses HUD
                push_to_hud = False
            elif cmd == "hud_close":
                await self.navigate_hud_page("close", sync_state=False)
                act_ms = int((time.monotonic() - t_act) * 1000)
                answer = "好的。"
                hud = ""
            else:  # battery
                act_ms = 0
                bat = self.device.get("battery")
                connected = self.device.get("glassesConnected")
                if connected and bat is not None:
                    answer = f"眼镜当前电量百分之{bat}，连接正常。"
                    hud = f"眼镜电量 {bat}%\n蓝牙连接正常"
                elif connected:
                    answer = "眼镜已连接，暂未读到电量数值。"
                    hud = "眼镜已连接"
                else:
                    answer = "眼镜当前未连接。"
                    hud = "! 眼镜未连接"

            self.last_answer = answer
            if hud and push_to_hud:
                await self.push_hud(hud)
            await self.send_json(
                "turn.summary",
                turnId=turn_id,
                transcript=transcript,
                answer=answer,
                hud=hud,
                images=attached_images,
            )
            tts_ms = await self._speak_direct(turn_id, answer) if speak_tts else 0
            total_ms = int((time.monotonic() - t_stop) * 1000)
            print(
                f"[timing] turn={turn_id} mode=fast:{cmd} asr={asr_ms}ms hw={act_ms}ms tts_first={tts_ms}ms total={total_ms}ms",
                flush=True,
            )
        except asyncio.CancelledError:
            self.tts_cancel.set()
            raise
        except Exception as exc:
            self.last_error = f"FAST_ERROR: {exc}"
            await self.push_hud(f"! 执行出错\n{str(exc)[:24]}")
        finally:
            if self.turn_id == turn_id and self.phase in ("thinking", "speaking"):
                self.phase = "idle"
                await self.send_json("state.sync", state=self.snapshot())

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
        force_snap_photo: bool = False,
        user_profile_note: str = "",
        uploaded_images: list[dict[str, Any]] | None = None,
        local_audio_path: str | None = None,
    ) -> None:
        t0 = t_stop or time.monotonic()
        self.tts_cancel = Event()
        self.streaming_answer = ""
        self.active_activity = ""
        phrase_queue: asyncio.Queue[str | None] = asyncio.Queue()
        pending_buf = ""
        precapture_ms = 0
        first_delta_ms = -1
        first_tts_ms = -1
        local_image_paths: list[str] = []
        # A phone-owned voice turn has no transcript: the utterance itself rides along as a local audio attachment.
        prompt_for_codex = VOICE_DIRECT_NOTE if local_audio_path else transcript
        # With `ttsEngine = phone_edge` the answer leaves as plain text clauses and the phone does the synthesizing.
        phone_stream = PhoneClauseStream() if (speak_tts and self.phone_owns_tts()) else None
        phone_started = False

        async def emit_phone_clause(idx: int, piece: str, char_start: int, char_end: int) -> None:
            nonlocal phone_started, first_tts_ms
            if self.tts_cancel.is_set():
                return
            if not phone_started:
                phone_started = True
                first_tts_ms = int((time.monotonic() - t_codex) * 1000)
                if self.turn_id == turn_id:
                    self.phase = "speaking"
                    await self.send_json("state.sync", state=self.snapshot())
                await self.send_json(
                    "tts.start",
                    turnId=turn_id,
                    mode="phone",
                    voiceId=self.speech.voice_spec.id,
                    ttsMode=self.speech.tts_mode,
                    pushHud=push_to_hud,
                )
            self.active_tts_text += " " + piece
            await self.send_json(
                "tts.clause",
                turnId=turn_id,
                index=idx,
                text=piece,
                charStart=char_start,
                charEnd=char_end,
            )

        # Direct phone gallery / screenshot uploads attached from the phone chat composer
        if uploaded_images:
            uploaded_paths: list[str] = []
            for idx, item in enumerate(uploaded_images[:4]):
                b64 = str(item.get("jpegBase64") or "").strip()
                if not b64:
                    continue
                with contextlib.suppress(Exception):
                    persisted = self._persist_photo_result(
                        {"jpegBase64": b64, "captureId": f"phone_{turn_id}_{idx}"},
                        default_suffix="upload",
                    )
                    sp = str(persisted.get("savedPath") or "")
                    if sp and sp not in local_image_paths:
                        local_image_paths.append(sp)
                        uploaded_paths.append(sp)
            if uploaded_paths:
                prompt_for_codex = (
                    f"{prompt_for_codex}\n\n"
                    f"[系统已接收用户在手机端直接附上的 {len(uploaded_paths)} 张图片/屏幕截图。请直接结合附图回答用户。]"
                )

        # Optional explicit 1-tap camera snap requested right from the phone chat composer
        if force_snap_photo and self.bridge_ws is not None:
            t_snap = time.monotonic()
            with contextlib.suppress(Exception):
                if push_to_hud:
                    await self.push_hud("◐ 正在拍摄第一视角画面…")
                snap = await self._snap_and_cache_photo(high_res=needs_hd_photo_detail(transcript), for_ai_context=True)
                precapture_ms += int((time.monotonic() - t_snap) * 1000)
                if snap.get("ok") and snap.get("savedPath"):
                    local_image_paths.append(str(snap["savedPath"]))
                    cid = snap.get("captureId", "")
                    prompt_for_codex = (
                        f"{prompt_for_codex}\n\n"
                        f"[系统自动抓拍已完成：当前视角高清照片已直接附在本消息中（captureId={cid}）。"
                        "请直接根据所附图片回答用户，不要再次调用 glasses_take_photo。]"
                    )

        # Priority 0: Asynchronous visual context explicitly queued via Virtual Band / physical capture before or during speech!
        queued_items = self._pop_fresh_visual_queue()
        if queued_items:
            await self.send_json("state.sync", state=self.snapshot())
            desc_parts: list[str] = []
            cids: list[str] = []
            spoke_upgrade_ack = False
            for item in queued_items:
                cid = str(item.get("captureId") or "")
                if cid:
                    cids.append(cid)
                paths = list(item.get("savedPaths") or [])
                if item.get("kind") != "video" and cid and self.bridge_ws is not None and paths:
                    min_dim = image_min_side(paths[0])
                    if 0 < min_dim < 480:
                        with contextlib.suppress(Exception):
                            if push_to_hud:
                                await self.push_hud("◐ 正在同步高清原图…")
                            t_up = time.monotonic()
                            tasks: list[Any] = [
                                self.call_bridge_rpc("camera.fetch_hd", timeout=60.0, captureId=cid),
                            ]
                            if speak_tts and not spoke_upgrade_ack:
                                spoke_upgrade_ack = True
                                tasks.append(self._speak_ack_while_capturing(turn_id))
                            results = await asyncio.gather(*tasks, return_exceptions=True)
                            precapture_ms += int((time.monotonic() - t_up) * 1000)
                            hd_ev = results[0] if results and isinstance(results[0], dict) else {}
                            if hd_ev.get("ok") and hd_ev.get("jpegBase64"):
                                persisted_hd = self._persist_photo_result(hd_ev, default_suffix="hd")
                                if persisted_hd.get("savedPath"):
                                    paths = [str(persisted_hd["savedPath"])]
                desc_parts.append(
                    f"短视频({len(paths)}帧时间线关键帧)" if item.get("kind") == "video" else "高清实拍照"
                )
                for sp in paths:
                    if sp and sp not in local_image_paths:
                        local_image_paths.append(sp)
            if local_image_paths:
                prompt_for_codex = (
                    f"{prompt_for_codex}\n\n"
                    f"[用户在对话过程中通过手环/眼镜纯后台异步拍摄并附上了 {len(local_image_paths)} 帧第一视角高清画面"
                    f"（包含：{'、'.join(desc_parts)}；captureIds={','.join(cids)}）。"
                    "请直接结合所附画面回答，无需再次调用拍照工具；仅当需要 1200 万像素超清原图辨认极小文字时才调用 glasses_get_hd_photo。]"
                )

        # 0ms Instant Attach: if user refers to the photo they just took / phone latest image, OR pressed physical shutter <45s ago!
        pushed = self.latest_pushed_photo
        pushed_disk_min = image_min_side(pushed.get("savedPath", "")) if pushed is not None else 0
        pushed_min_side = (
            pushed_disk_min
            if pushed_disk_min > 0
            else (min(int(pushed.get("width") or 0), int(pushed.get("height") or 0)) if pushed is not None else 0)
        )
        pushed_is_hd_enough = pushed_min_side >= 480
        fresh_button_shot = (
            pushed is not None
            and (time.time() - float(pushed.get("receivedAt", 0.0))) <= 45.0
            and Path(str(pushed.get("savedPath", ""))).is_file()
        )
        if local_audio_path and not local_image_paths and fresh_button_shot and pushed_is_hd_enough and pushed is not None:
            # No transcript means no photo-related wording to detect. A physical shutter pressed moments ago is an
            # unambiguous "look at this", so that photo is attached; a Bluetooth thumbnail is never good enough.
            local_image_paths.append(str(pushed["savedPath"]))
            cid = pushed.get("captureId", "")
            prompt_for_codex = (
                f"{VOICE_DIRECT_NOTE}\n\n"
                f"[系统已秒级命中你刚按眼镜实体快门同步过来的高清照片并附在本消息中（captureId={cid}）。"
                "请结合语音指令直接根据附图回答；仅当图中极小文字看不清需要 1200 万像素原图时，才调用 glasses_get_hd_photo。]"
            )
        elif not local_audio_path and not local_image_paths and self.bridge_ws is not None and needs_latest_photo_attach(transcript):
            t_snap = time.monotonic()
            want_hd = needs_hd_photo_detail(transcript)
            if fresh_button_shot and pushed is not None and pushed_is_hd_enough and not want_hd:
                local_image_paths.append(str(pushed["savedPath"]))
                cid = pushed.get("captureId", "")
                precapture_ms = 0
                prompt_for_codex = (
                    f"{transcript}\n\n"
                    f"[系统已秒级命中你刚按眼镜实体快门同步过来的高清照片并附在本消息中（captureId={cid}）。"
                    "请直接根据附图回答；仅当图中极小文字看不清需要 1200 万像素原图时，才调用 glasses_get_hd_photo。]"
                )
            else:
                with contextlib.suppress(Exception):
                    need_pull_hd = want_hd or (fresh_button_shot and not pushed_is_hd_enough)
                    if need_pull_hd:
                        if push_to_hud:
                            await self.push_hud("◐ 正在同步高清实拍图…")
                        hd_tasks: list[Any] = [self._fetch_latest_phone_photo(high_res=True)]
                        if speak_tts:
                            hd_tasks.append(self._speak_ack_while_capturing(turn_id))
                        results = await asyncio.gather(*hd_tasks, return_exceptions=True)
                        latest = results[0] if isinstance(results[0], dict) else {}
                    else:
                        latest = await self._fetch_latest_phone_photo(high_res=False)
                    precapture_ms = int((time.monotonic() - t_snap) * 1000)
                    if latest.get("ok") and latest.get("savedPath"):
                        local_image_paths.append(str(latest["savedPath"]))
                        cid = latest.get("captureId", "")
                        src_mode = latest.get("captureMode", "phone_gallery_latest")
                        prompt_for_codex = (
                            f"{transcript}\n\n"
                            f"[系统已自动读取手机/眼镜最近一张{'高清原图' if need_pull_hd else '照片'}并附在本消息中（source={src_mode}, captureId={cid}）。"
                            "请直接基于附图回答；仅当需要更高分辨率辨认极小字时再调用 glasses_get_latest_photo(high_res=True) 或 glasses_get_hd_photo。]"
                        )
        elif not local_audio_path and not local_image_paths and self.bridge_ws is not None and needs_visual_precapture(transcript):
            want_hd = needs_hd_photo_detail(transcript)
            if fresh_button_shot and pushed is not None and pushed_is_hd_enough and not _EXPLICIT_RESNAP_RE.search(transcript):
                local_image_paths.append(str(pushed["savedPath"]))
                cid = pushed.get("captureId", "")
                precapture_ms = 0
                prompt_for_codex = (
                    f"{transcript}\n\n"
                    f"[检测到用户刚刚按下了眼镜实体拍照键，最新高清照片已直接附在本消息中（captureId={cid}）。请直接根据附图回答。]"
                )
            else:
                t_snap = time.monotonic()
                with contextlib.suppress(Exception):
                    if push_to_hud:
                        await self.push_hud("◐ 正在拍摄高清画面\n同步原图中…")
                    snap_tasks: list[Any] = [self._snap_and_cache_photo(high_res=want_hd, for_ai_context=True)]
                    if speak_tts:
                        snap_tasks.append(self._speak_ack_while_capturing(turn_id))
                    results = await asyncio.gather(*snap_tasks, return_exceptions=True)
                    snap = results[0] if isinstance(results[0], dict) else {}
                    precapture_ms = int((time.monotonic() - t_snap) * 1000)
                    if snap.get("ok") and snap.get("savedPath"):
                        local_image_paths.append(str(snap["savedPath"]))
                        cid = snap.get("captureId", "")
                        if push_to_hud:
                            await self.push_hud("◐ 已获取高清画面\nJarvis 正在看图…")
                        prompt_for_codex = (
                            f"{transcript}\n\n"
                            f"[系统自动抓拍已完成：当前视角高清照片已直接附在本消息中（captureId={cid}）。"
                            "请直接根据所附图片回答用户，不要再次调用 glasses_take_photo。]"
                        )

        if user_profile_note.strip():
            prompt_for_codex = f"{prompt_for_codex}\n\n[用户个人偏好：{user_profile_note.strip()}]"

        attached_images = [
            {"filename": Path(p).name, "exists": Path(p).is_file()}
            for p in local_image_paths
            if Path(p).name
        ]
        await self.send_json(
            "chat.turn_started",
            turnId=turn_id,
            transcript=transcript,
            images=attached_images,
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
                while not self.tts_cancel.is_set() and not done_ev.is_set():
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
                    while not self.tts_cancel.is_set() and not eof:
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
                                    self.tts_cancel,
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
                while not self.tts_cancel.is_set():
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
                        if self.tts_cancel.is_set():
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
                if started_audio and not self.tts_cancel.is_set() and wire_buf:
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
                if started_audio and not self.tts_cancel.is_set():
                    await self.send_json("tts.end", turnId=turn_id)
                    if play_t0 is not None:
                        est_finish = play_t0 + total_audio_sec + 0.25
                        while not self.tts_cancel.is_set() and not done_ev.is_set():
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
            last_delta_push = 0.0
            unpushed_delta = False
            last_hud_stream_push = 0.0

            async def on_delta(delta: str) -> None:
                nonlocal pending_buf, first_delta_ms, emitted_first_phrase, last_delta_push, unpushed_delta, last_hud_stream_push
                if first_delta_ms < 0:
                    first_delta_ms = int((time.monotonic() - t_codex) * 1000)
                self.streaming_answer += delta
                unpushed_delta = True
                now_m = time.monotonic()
                if now_m - last_delta_push >= 0.12:
                    last_delta_push = now_m
                    unpushed_delta = False
                    await self.send_json("chat.delta", turnId=turn_id, text=self.streaming_answer)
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
                nonlocal pending_buf, emitted_first_phrase, last_delta_push, unpushed_delta
                self.active_activity = label
                if unpushed_delta and self.streaming_answer:
                    last_delta_push = time.monotonic()
                    unpushed_delta = False
                    await self.send_json("chat.delta", turnId=turn_id, text=self.streaming_answer)
                if speak_tts:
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
                    await self.push_hud(f"◐ Jarvis {label}…")

            # The audio kwarg is only passed when set so Codex hub stand-ins without it keep working unchanged.
            codex_kwargs: dict[str, Any] = {"local_audio_path": local_audio_path} if local_audio_path else {}
            answer = await self.codex.ask_master(
                prompt_for_codex,
                local_image_paths=local_image_paths or None,
                on_delta=on_delta,
                on_activity=on_activity,
                **codex_kwargs,
            )
            codex_ms = int((time.monotonic() - t_codex) * 1000)
            if speak_tts:
                if phone_stream is not None:
                    streamed_fallback = phone_stream.feed(answer) if (not self.streaming_answer and answer.strip()) else []
                    for clause_idx, piece, char_start, char_end in streamed_fallback + phone_stream.flush():
                        await emit_phone_clause(clause_idx, piece, char_start, char_end)
                else:
                    if not emitted_first_phrase and not pending_buf and answer.strip():
                        pending_buf = answer
                    if pending_buf.strip():
                        self.active_tts_text += " " + pending_buf.strip()
                        await phrase_queue.put(pending_buf.strip())
                    await phrase_queue.put(None)

            self.last_answer = answer
            self.streaming_answer = answer
            self.active_activity = ""
            hud_card = summarize_for_hud(answer)
            # A phone that owns TTS also paginates and paints this deck itself from `turn.summary`.
            server_paints_deck = phone_stream is None
            if push_to_hud:
                init_page = self.hud_page_index if (self.phase == "speaking" and server_paints_deck) else 0
                await self.present_hud_document(
                    answer,
                    page_index=init_page,
                    speaking=bool(speak_tts and not self.tts_cancel.is_set()),
                    turn_id=turn_id,
                    render=server_paints_deck,
                )
            else:
                # Still keep paginated deck ready in memory so phone/voice "投屏 / 下一页" works anytime
                self.hud_pages, self.hud_page_offsets = paginate_for_hud(answer)
                self.hud_page_index = 0
                self.hud_turn_id = turn_id
            await self.send_json(
                "turn.summary",
                turnId=turn_id,
                transcript=transcript,
                answer=answer,
                hud=hud_card,
                hudPageCount=len(self.hud_pages),
                images=attached_images,
            )
            await self.send_json("state.sync", state=self.snapshot())
            if phone_stream is not None:
                asks_question = bool(
                    hands_free
                    and speak_tts
                    and not self.tts_cancel.is_set()
                    and _ANSWER_ASKS_QUESTION_RE.search((answer or "").strip())
                )
                if asks_question:
                    # Armed before `tts.done` can arrive: the phone reports it the moment playback ends.
                    self.awaiting_followup_for_turn = turn_id
                if phone_started and not self.tts_cancel.is_set():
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
                    and not self.tts_cancel.is_set()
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
                and hands_free
                and speak_tts
                and not self.tts_cancel.is_set()
                and _ANSWER_ASKS_QUESTION_RE.search((answer or "").strip())
            ):
                self.awaiting_followup_for_turn = turn_id
            total_ms = int((time.monotonic() - t0) * 1000)
            print(
                f"[timing] turn={turn_id} mode={'vision_precapture' if local_image_paths else 'codex'} "
                f"frames={len(local_image_paths)} speak={speak_tts} asr={asr_ms}ms precapture={precapture_ms}ms "
                f"codex_ttft={first_delta_ms}ms codex_total={codex_ms}ms tts_first={first_tts_ms}ms total={total_ms}ms",
                flush=True,
            )
        except asyncio.CancelledError:
            self.tts_cancel.set()
            if speaker_task is not None:
                with contextlib.suppress(Exception):
                    await phrase_queue.put(None)
                    speaker_task.cancel()
            raise
        except Exception as exc:
            self.tts_cancel.set()
            self.last_error = f"CODEX_ERROR: {exc}"
            if phone_started:
                # Clauses already handed to the phone are allowed to finish; nothing further is spoken.
                await self.send_json("tts.end", turnId=turn_id, mode="phone")
            if speaker_task is not None:
                await phrase_queue.put("抱歉，调用主控会话时出了点问题，请在电脑上查看。")
                await phrase_queue.put(None)
            if push_to_hud:
                await self.push_hud(f"! 执行出错\n{str(exc)[:28]}")
            await self.send_json(
                "turn.summary",
                turnId=turn_id,
                transcript=transcript,
                answer=f"执行出错：{exc}",
                hud=f"! 执行出错\n{str(exc)[:28]}",
                images=attached_images,
            )
            if speaker_task is not None:
                with contextlib.suppress(Exception):
                    await speaker_task
        finally:
            if self.turn_id == turn_id:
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

        # Confirmed genuine user barge-in! Stop TTS + Codex and seamlessly promote `bturn` (preserving 560ms pre-roll!)
        self.barge_turn = None
        self.barge_speaking_tid = ""
        self.awaiting_followup_for_turn = ""
        new_tid = secrets.token_hex(4)
        self.tts_cancel.set()
        await self.send_json("tts.interrupt", promoteBargeTurnId=new_tid)
        await self.codex.interrupt_master()
        task, self.active_turn_task = self.active_turn_task, None
        if task is not None and not task.done():
            task.cancel()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await task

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
        print(f"[barge-in] Full-duplex voice interrupt promoted turn={new_tid} (heard='{live_text[:32]}')", flush=True)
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
            qn = self.queued_visual_frame_count()
            tag = f" · 📎{qn}帧" if qn > 0 else ""
            shown_live = strip_wake_prefix(live_text, self.turn_custom_wake_phrase) if self.turn_hands_free else live_text
            tail = shown_live[-30:] if len(shown_live) > 30 else (shown_live or "请继续说…")
            line1 = tail[:15]
            line2 = tail[15:30]
            hud = f"● 正在听 {mm:02d}:{ss:02d}{tag}\n{line1}" + (f"\n{line2}" if line2 else "")
            await self.push_hud(hud)

    async def call_bridge_rpc(self, msg_type: str, timeout: float = 35.0, **fields: Any) -> dict[str, Any]:
        if self.bridge_ws is None:
            raise RuntimeError("Android 手机未连接 jarvisd")
        req_id = secrets.token_hex(6)
        fut: asyncio.Future = asyncio.get_running_loop().create_future()
        self.pending_rpc[req_id] = fut
        try:
            ok = await self.send_json(msg_type, requestId=req_id, **fields)
            if not ok:
                raise RuntimeError("发送指令到 Android 失败")
            return await asyncio.wait_for(fut, timeout=timeout)
        finally:
            self.pending_rpc.pop(req_id, None)


def create_app(hub: JarvisHubState | None = None) -> Starlette:
    state = hub or JarvisHubState(token=load_or_create_token())

    def require_auth(request: Request) -> JSONResponse | None:
        if not state.check_auth(request.headers.get("authorization", ""), request.query_params.get("token", "")):
            return JSONResponse({"ok": False, "error": "UNAUTHORIZED"}, status_code=401)
        return None

    def require_localhost(request: Request) -> JSONResponse | None:
        client_host = request.client.host if request.client else ""
        if client_host not in ("127.0.0.1", "::1", "testclient"):
            return JSONResponse({"ok": False, "error": "LOCAL_ONLY"}, status_code=403)
        return require_auth(request)

    async def health(_: Request) -> JSONResponse:
        return JSONResponse({"ok": True, "service": "jarvisd", "version": resolve_jarvis_version(), "phase": state.phase})

    async def get_status(request: Request) -> JSONResponse:
        if err := require_auth(request):
            return err
        return JSONResponse(state.snapshot())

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
        return JSONResponse(await state.interrupt_current())

    async def master_thread_endpoint(request: Request) -> JSONResponse:
        if err := require_auth(request):
            return err
        if request.method == "GET":
            info = await state.codex.ensure_master_thread()
            return JSONResponse({"ok": True, "masterThread": info})
        body = await request.json()
        tid = (body.get("threadId") or "").strip()
        if not tid:
            info = await state.codex.ensure_master_thread()
        else:
            info = await state.codex.bind_master_thread(tid)
        return JSONResponse({"ok": True, "masterThread": info})

    async def apply_voice_change(voice_id: str | None, tts_mode: str | None, *, preview: bool = False) -> dict[str, Any]:
        cfg = state.speech.set_voice_config(voice_id=voice_id, tts_mode=tts_mode)
        await state.send_json("state.sync", state=state.snapshot())
        if preview and state.bridge_ws is not None and state.phase == "idle":
            short_name = str(cfg.get("shortLabel", "贾维斯")).split()[0]
            mode_note = "纯本机离线音色" if cfg.get("ttsMode") == "local" else "高拟真神经音色"
            greeting = f"你好，我是{short_name}，已为你切换到{mode_note}。"
            asyncio.create_task(state.speak_standalone(greeting, turn_prefix="preview"))
        return cfg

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
            active = (
                {
                    "turnId": state.turn_id,
                    "phase": state.phase,
                    "transcript": state.speech_turn.preview_text if state.speech_turn else state.last_transcript,
                    "streamingAnswer": state.streaming_answer,
                    "activity": state.active_activity,
                }
                if state.phase != "idle"
                else None
            )
            return JSONResponse({"ok": True, **hist, "activeTurn": active})
        except Exception as exc:
            return JSONResponse({"ok": False, "error": str(exc), "turns": []}, status_code=502)

    async def photo_endpoint(request: Request) -> Response:
        if err := require_auth(request):
            return err
        raw_name = str(request.path_params.get("name") or "")
        safe_name = Path(raw_name).name
        if not safe_name or safe_name != raw_name or not re.match(r"^[A-Za-z0-9_.-]+\.(?:jpg|jpeg|png)$", safe_name, re.IGNORECASE):
            return JSONResponse({"ok": False, "error": "INVALID_FILENAME"}, status_code=400)
        cache_root = PHOTO_CACHE_DIR.resolve()
        candidate = (cache_root / safe_name).resolve()
        if candidate.parent != cache_root or not candidate.is_file():
            return JSONResponse({"ok": False, "error": "NOT_FOUND"}, status_code=404)
        media_type = "image/png" if safe_name.lower().endswith(".png") else "image/jpeg"
        return Response(
            content=candidate.read_bytes(),
            media_type=media_type,
            headers={"Cache-Control": "private, max-age=86400"},
        )

    async def chat_send_endpoint(request: Request) -> JSONResponse:
        if err := require_auth(request):
            return err
        body: dict[str, Any] = {}
        with contextlib.suppress(Exception):
            body = await request.json()
        raw_imgs = body.get("images")
        res = await state.submit_text_prompt(
            str(body.get("text") or ""),
            speak=bool(body.get("speak", False)),
            push_hud=bool(body.get("pushHud", False)),
            snap_photo=bool(body.get("snapPhoto", False)),
            profile_note=str(body.get("profileNote") or ""),
            uploaded_images=raw_imgs if isinstance(raw_imgs, list) else None,
        )
        return JSONResponse(res, status_code=200 if res.get("ok") else 400)

    async def chat_hud_endpoint(request: Request) -> JSONResponse:
        if err := require_auth(request):
            return err
        body: dict[str, Any] = {}
        with contextlib.suppress(Exception):
            body = await request.json()
        hud_txt = str(body.get("text") or "").strip()
        if not hud_txt:
            return JSONResponse({"ok": False, "error": "EMPTY_TEXT"}, status_code=400)
        # A phone that owns TTS paints the deck itself; jarvisd then only keeps the pages that page commands address.
        res = await state.present_hud_document(hud_txt, render=not state.phone_owns_tts())
        await state.send_json("state.sync", state=state.snapshot())
        return JSONResponse(res)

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
        res = await state.submit_audio_utterance(
            str(body.get("audioBase64") or ""),
            turn_id=str(body.get("turnId") or ""),
            fmt=str(body.get("format") or ""),
            duration_ms=duration_ms,
            hands_free=bool(body.get("handsFree", True)),
            speak=bool(body.get("speak", True)),
            push_hud=bool(body.get("pushHud", False)),
            profile_note=str(body.get("profileNote") or ""),
        )
        return JSONResponse(res, status_code=200 if res.get("ok") else 400)

    async def chat_speak_endpoint(request: Request) -> JSONResponse:
        if err := require_auth(request):
            return err
        body: dict[str, Any] = {}
        with contextlib.suppress(Exception):
            body = await request.json()
        speak_txt = str(body.get("text") or "").strip()
        if not speak_txt:
            return JSONResponse({"ok": False, "error": "EMPTY_TEXT"}, status_code=400)

        async def _replay_http(t: str = speak_txt) -> None:
            for _ in range(18):
                if state.bridge_ws is not None:
                    break
                await asyncio.sleep(0.25)
            if state.bridge_ws is None:
                return
            await state.speak_standalone(t, turn_prefix="replay")

        asyncio.create_task(_replay_http())
        return JSONResponse({"ok": True})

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

    async def internal_hud(request: Request) -> JSONResponse:
        if err := require_localhost(request):
            return err
        body = await request.json()
        if body.get("close") or body.get("action") == "close":
            res = await state.navigate_hud_page("close")
            return JSONResponse(res)
        if body.get("action") in ("next", "prev", "first", "last", "goto", "refresh"):
            raw_p = body.get("page")
            res = await state.navigate_hud_page(
                str(body["action"]),
                page=int(raw_p) if raw_p is not None else None,
                manual=True,
            )
            return JSONResponse(res)
        text = str(body.get("text", "")).strip()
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
        if not text or state.bridge_ws is None:
            return JSONResponse({"ok": False, "error": "UNAVAILABLE"}, status_code=503)
        await state.speak_standalone(text, turn_prefix="mcp", voice_id=voice_id)
        return JSONResponse({"ok": True})

    async def internal_camera(request: Request) -> JSONResponse:
        if err := require_localhost(request):
            return err
        body = await request.json()
        action = body.get("action", "snap")
        try:
            if action == "list":
                res = await state.call_bridge_rpc("camera.list", timeout=12.0, limit=int(body.get("limit", 5)))
                return JSONResponse(res)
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
                    timeout=float(dur) + 50.0,
                    durationSec=dur,
                    extractFrames=n_frames,
                )
                res = state._persist_multi_frame_result(res, default_prefix="videoclip")
                return JSONResponse(res)
            if action == "enable_robusta":
                res = await state.call_bridge_rpc("camera.enable_robusta", timeout=360.0)
                return JSONResponse(res)
            if action == "latest_phone":
                high_res = bool(body.get("highRes", False))
                pushed = state.latest_pushed_photo
                pushed_min = (
                    min(int(pushed.get("width") or 0), int(pushed.get("height") or 0))
                    if pushed is not None
                    else 0
                )
                if (
                    not high_res
                    and pushed is not None
                    and pushed_min >= 480
                    and (time.time() - float(pushed.get("receivedAt", 0.0))) <= 60.0
                    and Path(str(pushed.get("savedPath", ""))).is_file()
                ):
                    raw = Path(str(pushed["savedPath"])).read_bytes()
                    return JSONResponse(
                        {
                            "ok": True,
                            "captureId": pushed.get("captureId", ""),
                            "captureMode": "glasses_button_cached",
                            "takenAt": pushed.get("takenAt", 0),
                            "isHd": pushed_min >= 1800,
                            "width": pushed.get("width", 0),
                            "height": pushed.get("height", 0),
                            "savedPath": pushed["savedPath"],
                            "jpegBase64": base64.b64encode(raw).decode("ascii"),
                        }
                    )
                want_hd = high_res or (pushed is not None and 0 < pushed_min < 480)
                res = await state._fetch_latest_phone_photo(high_res=want_hd)
                return JSONResponse(res)
            if action == "fetch_hd":
                res = await state.call_bridge_rpc(
                    "camera.fetch_hd",
                    timeout=90.0,
                    captureId=str(body.get("captureId", "latest")),
                )
                res = state._persist_photo_result(res, default_suffix="hd")
            else:
                res = await state._snap_and_cache_photo(high_res=bool(body.get("highRes", False)), for_ai_context=True)
            return JSONResponse(res)
        except Exception as exc:
            return JSONResponse({"ok": False, "error": str(exc)}, status_code=502)

    async def internal_glasses_control(request: Request) -> JSONResponse:
        if err := require_localhost(request):
            return err
        body = await request.json()
        action = str(body.get("action", ""))
        default_timeout = 180.0 if action in ("config_read", "config_set") else 15.0
        timeout = float(body.pop("_timeout", default_timeout))
        try:
            res = await state.call_bridge_rpc("glasses.control", timeout=timeout, **body)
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
        timeout = float(body.pop("_timeout", default_timeout))
        try:
            res = await state.call_bridge_rpc("band.control", timeout=timeout, **body)
            if action == "take_photo" and res.get("jpegBase64"):
                res = state._persist_photo_result(
                    res,
                    default_suffix="band_hd" if res.get("isHd") else "band_preview",
                )
            elif action == "video_clip":
                res = state._persist_multi_frame_result(res, default_prefix="band_videoclip")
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

    async def ws_bridge(ws: WebSocket) -> None:
        auth_ok = state.check_auth(ws.headers.get("authorization", ""), ws.query_params.get("token", ""))
        if not auth_ok:
            await ws.close(code=4401)
            return
        await ws.accept()

        old_ws = state.bridge_ws
        state.bridge_ws = ws
        state.device["phoneConnected"] = True
        state.device["updatedAt"] = time.time()
        if old_ws is not None and old_ws is not ws:
            with contextlib.suppress(Exception):
                await old_ws.close(code=1000)

        await state.send_json("bridge.welcome", state=state.snapshot())
        try:
            while True:
                message = await ws.receive()
                if message.get("type") == "websocket.disconnect":
                    break
                if message.get("bytes") is not None:
                    await state.on_pcm_frame(message["bytes"])
                    continue
                text_data = message.get("text")
                if not text_data:
                    continue
                ev = json.loads(text_data)
                kind = ev.get("type", "")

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
                        "audioInput",
                    ):
                        if k in ev:
                            state.device[k] = ev[k]
                    state.device["phoneConnected"] = True
                    state.device["updatedAt"] = time.time()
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
                elif kind == "camera.hd_upgraded":
                    if ev.get("jpegBase64"):
                        upgraded = state._persist_photo_result(dict(ev), default_suffix="hd_auto")
                        cid = str(upgraded.get("captureId") or "")
                        hd_path = str(upgraded.get("savedPath") or "")
                        if hd_path:
                            if state.latest_pushed_photo is None or state.latest_pushed_photo.get("captureId") == cid:
                                state.latest_pushed_photo = {
                                    "captureId": cid,
                                    "takenAt": upgraded.get("takenAt", int(time.time() * 1000)),
                                    "width": upgraded.get("width", 0),
                                    "height": upgraded.get("height", 0),
                                    "savedPath": hd_path,
                                    "receivedAt": time.time(),
                                }
                            for q_item in state.visual_context_queue:
                                if q_item.get("captureId") == cid:
                                    q_item["savedPaths"] = [hd_path]
                            print(
                                f"[camera] Auto-upgraded cached photo to HD: {cid} ({upgraded.get('width')}x{upgraded.get('height')})",
                                flush=True,
                            )
                elif kind == "tts.done":
                    done_tid = str(ev.get("turnId") or "")
                    if done_tid and done_tid == state.tts_done_turn_id and state.tts_done_event is not None:
                        state.tts_done_event.set()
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
                                no_speech_timeout_sec=6.5,
                                earcon="followup",
                                prompt_hud="● 请直接回答（免唤醒词）…",
                            )
                            await state.send_json("state.sync", state=res)

                        asyncio.create_task(_open_followup())
                elif kind == "mic.started":
                    if ev.get("turnId") == state.turn_id:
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
                    # The phone opened the microphone itself (tap, press-to-talk or a promoted barge-in).
                    await state.register_local_voice_turn(
                        str(ev.get("turnId") or ""),
                        source=str(ev.get("source") or "glasses"),
                        hands_free=bool(ev.get("handsFree", True)),
                        auto_endpoint=bool(ev.get("autoEndpoint", True)),
                        barge=bool(ev.get("barge", False)),
                    )
                elif kind == "mic.cancelled":
                    # The phone dropped its own turn (cancel, silence, or too short): it has shown the notice already.
                    tid = str(ev.get("turnId") or "")
                    if tid and tid == state.turn_id and state.phase in ("starting", "recording"):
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
                    await state.submit_audio_utterance(
                        str(ev.get("audioBase64") or ""),
                        turn_id=str(ev.get("turnId") or ""),
                        fmt=str(ev.get("format") or ""),
                        duration_ms=duration_ms,
                        hands_free=bool(ev.get("handsFree", True)),
                        speak=bool(ev.get("speak", True)),
                        push_hud=bool(ev.get("pushHud", False)),
                        profile_note=str(ev.get("profileNote") or ""),
                    )
                elif kind == "hud.local_page":
                    # The phone paginated this deck itself and flipped to a page: mirror its cursor, do not repaint.
                    try:
                        page_idx, page_cnt = int(ev.get("pageIndex") or 0), int(ev.get("pageCount") or 0)
                    except (TypeError, ValueError):
                        page_idx, page_cnt = 0, 0
                    state.adopt_hud_cursor(page_idx, page_cnt)
                elif kind == "mic.rollover":
                    state.rollover_count = int(ev.get("segment", state.rollover_count + 1))
                    if state.speech_turn is not None and not state.phone_owns_voice_input():
                        await asyncio.to_thread(state.speech_turn.flush_segment)
                elif kind == "mic.error":
                    if ev.get("turnId") == state.turn_id:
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
                elif kind == "chat.send":
                    raw_imgs = ev.get("images")
                    await state.submit_text_prompt(
                        str(ev.get("text") or ""),
                        speak=bool(ev.get("speak", False)),
                        push_hud=bool(ev.get("pushHud", False)),
                        snap_photo=bool(ev.get("snapPhoto", False)),
                        profile_note=str(ev.get("profileNote") or ""),
                        uploaded_images=raw_imgs if isinstance(raw_imgs, list) else None,
                    )
                elif kind == "chat.speak":
                    speak_txt = str(ev.get("text") or "").strip()
                    if speak_txt:
                        asyncio.create_task(state.speak_standalone(speak_txt, turn_prefix="replay"))
                elif kind == "chat.hud":
                    hud_txt = str(ev.get("text") or "").strip()
                    if hud_txt:
                        await state.present_hud_document(hud_txt, render=not state.phone_owns_tts())
                        await state.send_json("state.sync", state=state.snapshot())
                elif kind == "hud.page":
                    act = str(ev.get("action") or "next")
                    raw_p = ev.get("page")
                    await state.navigate_hud_page(
                        act,
                        page=int(raw_p) if raw_p is not None else None,
                        manual=True,
                        sync_state=True,
                    )
                elif kind == "camera.context_queued":
                    await state.ingest_async_visual_context(ev, default_kind=str(ev.get("kind") or "photo"))
                elif kind == "camera.preview_pushed":
                    if ev.get("jpegBase64"):
                        if state.phase in ("starting", "recording", "thinking"):
                            default_k = "video" if str(ev.get("mediaType", "")).upper() == "VIDEO" else "photo"
                            await state.ingest_async_visual_context(ev, default_kind=default_k)
                        else:
                            saved_ev = state._persist_photo_result(dict(ev), default_suffix="button")
                            state.latest_pushed_photo = {
                                "captureId": saved_ev.get("captureId", ""),
                                "takenAt": saved_ev.get("takenAt", 0),
                                "width": saved_ev.get("width", 0),
                                "height": saved_ev.get("height", 0),
                                "savedPath": saved_ev.get("savedPath", ""),
                                "receivedAt": time.time(),
                            }
                            print(
                                f"[camera] Cached instant Bluetooth button preview: {saved_ev.get('captureId')} ({saved_ev.get('width')}x{saved_ev.get('height')})",
                                flush=True,
                            )
                elif kind in ("camera.result", "rpc.result"):
                    req_id = ev.get("requestId", "")
                    fut = state.pending_rpc.get(req_id)
                    if fut is not None and not fut.done():
                        fut.set_result(ev)
                elif kind == "ping":
                    await state.send_json("pong", ts=ev.get("ts"))
        except WebSocketDisconnect:
            pass
        finally:
            if state.bridge_ws is ws:
                state.bridge_ws = None
                state.device["phoneConnected"] = False
                state.device["glassesConnected"] = False
                # The next bridge may be an older build that still streams PCM and plays server-synthesized audio.
                state.device["ttsEngine"] = None
                state.device["audioInput"] = None
                state._release_direct_turn_watchdog()
                if state.tts_abort_event is not None:
                    state.tts_abort_event.set()
                if state.phase in ("starting", "recording"):
                    state.phase = "idle"
                    state.speech_turn = None
                    if state.mic_ready_event:
                        state.mic_error = "PHONE_DISCONNECTED"
                        state.mic_ready_event.set()
                elif state.phase == "speaking":
                    state.tts_cancel.set()
                    state.phase = "idle"
                for fut in state.pending_rpc.values():
                    if not fut.done():
                        fut.set_exception(ConnectionError("Android bridge disconnected"))

    @contextlib.asynccontextmanager
    async def lifespan(_app: Starlette):
        if state.audio_cache_dir == AUDIO_CACHE_DIR:
            with contextlib.suppress(OSError):
                state.audio_cache_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
                os.chmod(state.audio_cache_dir, 0o700)
        with contextlib.suppress(Exception):
            info = await state.codex.ensure_master_thread()
            print(f"[jarvisd] Connected to Codex Master Thread: {info['name']} ({info['thread_id']})", flush=True)
        try:
            yield
        finally:
            if getattr(state.speech, "neural", None) is not None:
                with contextlib.suppress(Exception):
                    state.speech.neural.close()
            state.tts_executor.shutdown(wait=False)
            await state.codex.conn.close()

    routes = [
        Route("/api/v1/health", health, methods=["GET"]),
        Route("/api/v1/status", get_status, methods=["GET"]),
        Route("/api/v1/talk/toggle", post_toggle, methods=["POST"]),
        Route("/api/v1/talk/start", post_start, methods=["POST"]),
        Route("/api/v1/talk/stop", post_stop, methods=["POST"]),
        Route("/api/v1/talk/cancel", post_cancel, methods=["POST"]),
        Route("/api/v1/talk/interrupt", post_interrupt, methods=["POST"]),
        Route("/api/v1/master-thread", master_thread_endpoint, methods=["GET", "POST"]),
        Route("/api/v1/voice", voice_endpoint, methods=["GET", "POST"]),
        Route("/api/v1/history", history_endpoint, methods=["GET"]),
        Route("/api/v1/photos/{name}", photo_endpoint, methods=["GET"]),
        Route("/api/v1/chat/send", chat_send_endpoint, methods=["POST"]),
        Route("/api/v1/chat/audio", chat_audio_endpoint, methods=["POST"]),
        Route("/api/v1/chat/hud", chat_hud_endpoint, methods=["POST"]),
        Route("/api/v1/chat/speak", chat_speak_endpoint, methods=["POST"]),
        Route("/api/v1/hud/page", hud_page_endpoint, methods=["POST"]),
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


def main() -> None:
    app = create_app()
    host = os.getenv("JARVIS_BIND", "0.0.0.0")
    print(f"[jarvisd] Listening on {host}:{PORT}", flush=True)
    uvicorn.run(app, host=host, port=PORT, log_level="info", ws_max_size=16 * 1024 * 1024)


if __name__ == "__main__":
    main()
