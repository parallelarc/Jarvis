"""Unified Apple Silicon speech pipeline:
- Streaming Zipformer for real-time Glasses HUD partial captions (~0.5s latency)
- Offline SenseVoice for fast (~50ms), accurate segment & turn finalization across multi-minute dictation
- Dual-Engine High-Naturalness Streaming TTS:
  1. Primary (`auto`): 96kbps pre-warmed Neural Streaming TTS (`晓晓` / `晓伊` / `云希` / `云健`)
  2. Automatic Offline Fallback (`auto` / `local`): MLX Qwen3-TTS 1.7B 8-bit CustomVoice, with MeloTTS emergency fallback
"""
from __future__ import annotations

import json
import os
import platform
from pathlib import Path
import re
from threading import Event, Lock
import time
from typing import Any, Callable

import numpy as np
import sherpa_onnx as sherpa

from runtime_paths import MODELS_HOME, VOICE_PREFS_PATH
from neural_voice import (
    DEFAULT_VOICE_ID,
    NeuralVoice,
    VoiceSpec,
    compute_utterance_gain,
    list_voice_dicts,
    master_float_to_pcm24k,
    resolve_voice_spec,
)

ZIPFORMER_DIR = MODELS_HOME / "sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20"
SENSEVOICE_DIR = MODELS_HOME / "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09"
MELO_DIR = MODELS_HOME / "vits-melo-tts-zh_en"

# Finalize segments automatically during natural pauses after ~28s so multi-minute dictation stays bounded in RAM.
SEGMENT_SOFT_SAMPLES = 28 * 16_000
SEGMENT_HARD_SAMPLES = 55 * 16_000
PAUSE_RMS = 0.006
VOICE_ACTIVE_RMS = 0.011
PAUSE_SAMPLES_FOR_SPLIT = int(0.45 * 16_000)

_BUILTIN_WAKE_PREFIX_RE = re.compile(
    r"^[\s，。！？,.!?、；;：:“”\"'（）()]*("
    r"(?:hey|hi|hello|ok|okay|yo|嘿|嗨|喂|你好|哈喽|黑|诶|哎)[\s，,.!！?？、-]*"
    r"(?:jarvis|meta|mata|meda|muse|贾维斯|加维斯|嘉维斯|梅塔|美塔|麦塔|米塔)"
    r"|(?:jarvis|贾维斯|加维斯|嘉维斯)"
    r")[\s，。！？,.!?、；;：:-]*",
    re.IGNORECASE,
)

_VOICE_CANCEL_RE = re.compile(
    r"^[\s，。！？,.!?]*(?:取消|取消本轮|取消收音|算了|算了吧|不用了|没事了|退下|退下吧|关闭收音)[\s，。！？,.!?]*$"
)


def strip_wake_prefix(text: str, custom_phrase: str = "") -> str:
    """Remove leading hardware wake phrase (English or Chinese homophones) from a transcribed command."""
    s = (text or "").strip()
    if not s:
        return ""
    cp = (custom_phrase or "").strip()
    if cp:
        words = [re.escape(w) for w in re.split(r"[\s_,-]+", cp) if w]
        if words:
            dyn_pat = re.compile(
                r"^[\s，。！？,.!?、；;：:]*" + r"[\s，,.!！?？、_-]*".join(words) + r"[\s，。！？,.!?、；;：:-]*",
                re.IGNORECASE,
            )
            s = dyn_pat.sub("", s, count=1).strip()
    # Apply built-in wake pattern up to twice (e.g. "Hey Meta, 贾维斯，帮我...")
    for _ in range(2):
        nxt = _BUILTIN_WAKE_PREFIX_RE.sub("", s, count=1).strip()
        if nxt == s:
            break
        s = nxt
    return s


def is_voice_cancel_phrase(text: str) -> bool:
    """Return True if the spoken utterance is an unambiguous short cancellation command."""
    s = (text or "").strip()
    return bool(s) and bool(_VOICE_CANCEL_RE.match(s))


_BARGE_INTERRUPT_KEYWORDS_RE = re.compile(
    r"(?:停一下|等一下|等等|打住|别说了|够了|停停|不对|不是这个|换一个|贾维斯|jarvis|hey\s*meta)",
    re.IGNORECASE,
)
_SPEECH_CHARS_RE = re.compile(r"[\u4e00-\u9fffA-Za-z0-9]")


def is_genuine_barge_in(candidate_text: str, active_tts_text: str = "") -> bool:
    """Verify full-duplex barge-in speech while filtering out open-ear speaker acoustic self-echo."""
    cand = (candidate_text or "").strip()
    if not cand:
        return False
    if _BARGE_INTERRUPT_KEYWORDS_RE.search(cand):
        return True
    chars = _SPEECH_CHARS_RE.findall(cand.lower())
    cjk_count = sum(1 for c in chars if "\u4e00" <= c <= "\u9fff")
    if cjk_count < 2 and len(chars) < 4:
        return False
    ref_chars = set(_SPEECH_CHARS_RE.findall((active_tts_text or "").lower()))
    if ref_chars:
        overlap = sum(1 for c in chars if c in ref_chars) / max(1, len(chars))
        if overlap >= 0.65:
            return False
    return True


def count_speakable_chars(text: str) -> int:
    """Count CJK and alphanumeric characters for voice-to-HUD page progress alignment."""
    return len(_SPEECH_CHARS_RE.findall(text or ""))


def phrase_boundary(pending: str, *, first_chunk: bool = False) -> int:
    """Return a natural speakable sentence prefix length, or 0 if waiting for more tokens.

    Preserves full sentence prosody instead of chopping every short 16-char comma clause,
    while ensuring the first spoken chunk has enough substance (~10+ chars when more text follows)
    so it never underruns before the second coalesced batch arrives.
    """
    if not pending:
        return 0
    min_sent = 10 if first_chunk else 1
    for idx, ch in enumerate(pending):
        if ch in "。！？!?…":
            if idx + 1 < len(pending) and pending[idx + 1] in "。！？!?…":
                continue
            if idx + 1 >= min_sent:
                return idx + 1
        elif ch == "\n":
            # Avoid splitting short markdown headings or bullet intros ("主要有三点：\n") into orphan TTS jobs
            if idx >= (12 if first_chunk else 16):
                return idx + 1

    semi_min = 16 if first_chunk else 30
    comma_min = 22 if first_chunk else 46
    hard_cap = 48 if first_chunk else 84

    if len(pending) >= semi_min and pending[-1] in "；;：:":
        return len(pending)
    if len(pending) >= comma_min and pending[-1] in "，":
        return len(pending)
    if len(pending) >= comma_min and pending[-1] == "," and (len(pending) < 2 or not pending[-2].isdigit()):
        return len(pending)

    if len(pending) < hard_cap:
        return 0
    for i in range(len(pending) - 1, 12, -1):
        if pending[i] in "；;：:，、 " or (pending[i] == "," and not pending[i - 1].isdigit()):
            return i + 1
    return len(pending)


def clean_for_tts(text: str) -> str:
    """Strip markdown clutter, URLs, raw paths, and code fences so spoken sentences sound clean and human."""
    s = re.sub(r"```[\s\S]*?```", "，代码已写入会话，", text)
    s = re.sub(r"!?\[([^\]]+)\]\([^)]+\)", r"\1", s)
    s = re.sub(r"https?://\S+", "链接", s)
    # Collapse deep filesystem paths (/Users/foo/bar/baz.py -> baz.py) before unwrapping backticks
    s = re.sub(r"(?:/[A-Za-z0-9._-]+){2,}/([A-Za-z0-9._-]+)", r"\1", s)
    s = re.sub(r"`([^`]{1,72})`", r"\1", s)
    s = re.sub(r"`[^`]+`", "代码片段", s)
    # Remove markdown list bullets / heading markers cleanly
    s = re.sub(r"(?m)^\s*[-*•]\s+", "", s)
    s = re.sub(r"[#*_~>|]+", " ", s)
    s = re.sub(r"\s+", " ", s).strip()
    return s


def _clean_hud_markdown(text: str) -> str:
    cleaned = re.sub(r"```[\s\S]*?```", "[代码详见电脑]", text or "")
    cleaned = re.sub(r"`([^`]+)`", r"\1", cleaned)
    cleaned = re.sub(r"!?\[([^\]]+)\]\([^)]+\)", r"\1", cleaned)
    cleaned = re.sub(r"(?m)^\s*[-*•]\s+", "• ", cleaned)
    cleaned = re.sub(r"[#*_>~]+", "", cleaned)
    return cleaned.strip()


def _visual_cols(ch: str) -> int:
    return 1 if ord(ch) < 128 else 2


def _wrap_hud_lines(cleaned: str, *, line_width_cols: int = 30) -> list[str]:
    """Wrap text into visual-column-bounded lines (30 cols = 15 CJK or 30 ASCII chars) for Display's 600x600 waveguide."""
    wrapped: list[str] = []
    break_chars = set(" ，。！？,.!?、；;：:/)）】」-")
    for raw_line in cleaned.splitlines():
        line = re.sub(r"\s+", " ", raw_line).strip()
        if not line:
            continue
        while line:
            cols = 0
            idx = 0
            last_break = 0
            while idx < len(line):
                w = _visual_cols(line[idx])
                if cols + w > line_width_cols:
                    break
                cols += w
                idx += 1
                if cols >= max(10, line_width_cols - 10) and line[idx - 1] in break_chars:
                    # Don't split decimals like 3.14 or versions like 1.2
                    if line[idx - 1] == "." and idx < len(line) and line[idx].isdigit():
                        continue
                    last_break = idx
            if idx >= len(line):
                wrapped.append(line)
                break
            cut = last_break if last_break > 0 else max(1, idx)
            # Keep a closing mark with the preceding character, without exceeding the width.
            closers = "。，、；：？！）》」』】”’.,!?;:)"
            if line[cut:].lstrip().startswith(tuple(closers)):
                back = cut - 1
                while back > 0 and (line[back] in closers or line[back].isspace()):
                    back -= 1
                if back > 0:
                    cut = back
            piece = line[:cut].rstrip()
            if piece:
                wrapped.append(piece)
            line = line[cut:].lstrip()
    return wrapped


def paginate_for_hud(
    text: str,
    *,
    lines_per_page: int = 6,
    single_page_max_lines: int = 7,
    line_width_cols: int = 30,
) -> tuple[list[str], list[int]]:
    """Split long answers into readable 28sp Display HUD pages + cumulative speakable-character start offsets."""
    cleaned = _clean_hud_markdown(text)
    wrapped = _wrap_hud_lines(cleaned, line_width_cols=line_width_cols)
    if not wrapped:
        return ["✓ 已完成"], [0]
    if len(wrapped) <= single_page_max_lines:
        return ["\n".join(wrapped)], [0]

    pages: list[str] = []
    offsets: list[int] = []
    cum_spoken = 0
    for start in range(0, len(wrapped), lines_per_page):
        chunk_lines = wrapped[start : start + lines_per_page]
        pages.append("\n".join(chunk_lines))
        offsets.append(cum_spoken)
        cum_spoken += sum(count_speakable_chars(ln) for ln in chunk_lines)
    return pages, offsets


def format_hud_page(pages: list[str], page_index: int = 0, *, speaking: bool = False) -> str:
    """Render page `page_index` with a compact page header when `len(pages) > 1`."""
    if not pages:
        return "✓ 已完成"
    total = len(pages)
    idx = max(0, min(page_index, total - 1))
    if total == 1:
        return pages[0]
    if speaking:
        header = f"▶ 贾维斯 {idx + 1}/{total}"
    elif idx + 1 < total:
        header = f"▸ 贾维斯 {idx + 1}/{total} · 说下一页"
    else:
        header = f"▸ 贾维斯 {idx + 1}/{total} · 已到末页"
    return f"{header}\n{pages[idx]}"


def summarize_for_hud(text: str, max_lines: int = 3, line_chars: int = 16) -> str:
    """Format a compact 3-line summary preview for phone cards & turn summaries."""
    cleaned = _clean_hud_markdown(text)
    lines: list[str] = []
    for raw_line in cleaned.splitlines():
        line = raw_line.strip()
        if not line:
            continue
        while len(line) > line_chars and len(lines) < max_lines:
            lines.append(line[:line_chars])
            line = line[line_chars:]
        if line and len(lines) < max_lines:
            lines.append(line)
        if len(lines) >= max_lines:
            break
    if not lines:
        return "✓ 已完成"
    if len(cleaned.replace("\n", "").strip()) > sum(len(x) for x in lines):
        lines[-1] = lines[-1][: max(1, line_chars - 1)] + "…"
    return "\n".join(lines)


class SpeechTurnSession:
    """Stateful streaming + segmented offline transcription for one multi-minute user utterance."""

    def __init__(self, engine: "SpeechEngine") -> None:
        self.engine = engine
        self.online_stream = engine.online.create_stream() if engine.online else None
        self.completed_segments: list[str] = []
        self.current_chunks: list[np.ndarray] = []
        self.current_samples = 0
        self.total_samples = 0
        self.quiet_samples = 0
        self.voiced_samples = 0
        self.samples_since_partial_change = 0
        self.live_partial = ""
        self.started_at = time.monotonic()

    @property
    def duration_sec(self) -> float:
        return self.total_samples / 16_000.0

    def accept_pcm16(self, pcm_bytes: bytes) -> str:
        """Ingest raw 16 kHz mono PCM16 LE bytes and return current combined live transcript."""
        if not pcm_bytes or len(pcm_bytes) % 2 != 0:
            return self.preview_text
        samples = np.frombuffer(pcm_bytes, dtype="<i2").astype(np.float32) / 32768.0
        n = len(samples)
        self.total_samples += n
        self.current_chunks.append(samples)
        self.current_samples += n
        self.samples_since_partial_change += n

        rms = float(np.sqrt(np.mean(samples * samples))) if n else 0.0
        if rms < PAUSE_RMS:
            self.quiet_samples += n
        else:
            self.quiet_samples = 0
            if rms >= VOICE_ACTIVE_RMS:
                self.voiced_samples += n

        if self.online_stream is not None:
            new_partial = self.engine.decode_online(self.online_stream, samples)
            if new_partial != self.live_partial:
                self.live_partial = new_partial
                if new_partial.strip():
                    self.samples_since_partial_change = 0

        should_split = (
            (self.current_samples >= SEGMENT_SOFT_SAMPLES and self.quiet_samples >= PAUSE_SAMPLES_FOR_SPLIT)
            or self.current_samples >= SEGMENT_HARD_SAMPLES
        )
        if should_split:
            self.flush_segment()
        return self.preview_text

    def should_auto_endpoint(self, now: float | None = None, *, no_speech_timeout_sec: float = 7.5) -> str | None:
        """Determine hands-free auto-endpoint action: `'submit'`, `'no_speech'`, or `None` (keep listening)."""
        t_now = now if now is not None else time.monotonic()
        has_voice = self.voiced_samples >= int(0.20 * 16_000)
        if not has_voice:
            elapsed = max(self.duration_sec, t_now - self.started_at)
            if elapsed >= no_speech_timeout_sec:
                return "no_speech"
            return None

        quiet_sec = self.quiet_samples / 16_000.0
        silence_needed = 2.15 if self.duration_sec > 12.0 else 1.55
        if quiet_sec < silence_needed:
            return None
        if (self.samples_since_partial_change / 16_000.0) < 0.95:
            return None
        return "submit"

    def flush_segment(self) -> None:
        """Finalize the current audio buffer via SenseVoice and reset the rolling buffer."""
        if not self.current_chunks:
            return
        audio = np.concatenate(self.current_chunks)
        self.current_chunks.clear()
        self.current_samples = 0
        self.quiet_samples = 0
        text = self.engine.transcribe_offline(audio).strip()
        if not text and self.live_partial:
            text = self.live_partial.strip()
        if text:
            self.completed_segments.append(text)
        self.live_partial = ""
        if self.online_stream is not None and self.engine.online is not None:
            self.online_stream = self.engine.online.create_stream()

    def finalize(self) -> str:
        """Finalize all remaining audio and return the complete multi-minute Chinese transcript."""
        if self.current_chunks:
            audio = np.concatenate(self.current_chunks)
            self.current_chunks.clear()
            self.current_samples = 0
            if self.online_stream is not None:
                tail_partial = self.engine.decode_online(self.online_stream, np.zeros(4800, dtype=np.float32), finish=True)
                if tail_partial:
                    self.live_partial = tail_partial
            text = self.engine.transcribe_offline(audio).strip()
            if not text and self.live_partial:
                text = self.live_partial.strip()
            if text:
                self.completed_segments.append(text)
            self.live_partial = ""
        return self._join_segments(self.completed_segments)

    @property
    def preview_text(self) -> str:
        parts = list(self.completed_segments)
        if self.live_partial.strip():
            parts.append(self.live_partial.strip())
        return self._join_segments(parts)

    @staticmethod
    def _join_segments(parts: list[str]) -> str:
        out: list[str] = []
        for p in parts:
            s = p.strip()
            if not s:
                continue
            if out and out[-1][-1] not in "，。！？,.!?；;：:":
                out.append("，")
            out.append(s)
        return "".join(out).strip()


class SpeechEngine:
    """Thread-safe local ASR + dual-engine (96kbps Neural + 8-bit MLX Qwen3) TTS engine."""

    def __init__(self, *, load_models: bool = True, prefs_path: Path | None = None) -> None:
        self.asr_lock = Lock()
        self.tts_lock = Lock()
        self.prefs_lock = Lock()
        self.prefs_path = prefs_path if prefs_path is not None else (VOICE_PREFS_PATH if load_models else None)
        self.online: sherpa.OnlineRecognizer | None = None
        self.offline: sherpa.OfflineRecognizer | None = None
        self.melo: sherpa.OfflineTts | None = None
        self.neural: NeuralVoice | None = None
        self.qwen = None

        env_voice = os.getenv("JARVIS_VOICE", DEFAULT_VOICE_ID)
        env_mode = os.getenv("JARVIS_TTS_MODE", "auto").strip().lower()
        self.voice_spec: VoiceSpec = resolve_voice_spec(env_voice)
        self.tts_mode: str = env_mode if env_mode in ("auto", "local") else "auto"
        self._load_persisted_prefs()

        if load_models:
            self._init_models()

    def _load_persisted_prefs(self) -> None:
        if self.prefs_path is None or not self.prefs_path.is_file():
            return
        try:
            data = json.loads(self.prefs_path.read_text())
            if isinstance(data, dict):
                if data.get("voiceId"):
                    self.voice_spec = resolve_voice_spec(str(data["voiceId"]))
                mode = str(data.get("ttsMode", "")).strip().lower()
                if mode in ("auto", "local"):
                    self.tts_mode = mode
        except Exception:
            pass

    def _save_persisted_prefs(self) -> None:
        if self.prefs_path is None:
            return
        try:
            self.prefs_path.parent.mkdir(parents=True, exist_ok=True)
            payload = {"voiceId": self.voice_spec.id, "ttsMode": self.tts_mode, "updatedAt": int(time.time())}
            self.prefs_path.write_text(json.dumps(payload, ensure_ascii=False, indent=2))
        except Exception:
            pass

    def get_voice_config(self) -> dict[str, Any]:
        qwen_prec = getattr(self.qwen, "precision_tag", None)
        if self.tts_mode == "local":
            backend = f"mlx-{qwen_prec}" if qwen_prec else "melo-local"
        else:
            backend = f"neural+mlx-{qwen_prec}" if qwen_prec else "neural"
        return {
            "voiceId": self.voice_spec.id,
            "voiceLabel": self.voice_spec.label,
            "shortLabel": self.voice_spec.short_label,
            "gender": self.voice_spec.gender,
            "ttsMode": self.tts_mode,
            "activeBackend": backend,
            "availableVoices": list_voice_dicts(),
        }

    def set_voice_config(self, *, voice_id: str | None = None, tts_mode: str | None = None) -> dict[str, Any]:
        with self.prefs_lock:
            if voice_id:
                self.voice_spec = resolve_voice_spec(voice_id)
            if tts_mode:
                clean_mode = tts_mode.strip().lower()
                if clean_mode in ("auto", "local"):
                    self.tts_mode = clean_mode
            self._save_persisted_prefs()
        if self.tts_mode == "auto" and self.neural is not None:
            self.neural.prewarm()
        return self.get_voice_config()

    def _init_models(self) -> None:
        if (ZIPFORMER_DIR / "tokens.txt").is_file():
            self.online = sherpa.OnlineRecognizer.from_transducer(
                tokens=str(ZIPFORMER_DIR / "tokens.txt"),
                num_threads=3,
                **{
                    name: str(ZIPFORMER_DIR / f"{name}-epoch-99-avg-1.int8.onnx")
                    for name in ("encoder", "decoder", "joiner")
                },
            )
        if (SENSEVOICE_DIR / "model.int8.onnx").is_file():
            self.offline = sherpa.OfflineRecognizer.from_sense_voice(
                model=str(SENSEVOICE_DIR / "model.int8.onnx"),
                tokens=str(SENSEVOICE_DIR / "tokens.txt"),
                language="zh",
                use_itn=True,
                num_threads=4,
            )
        if (MELO_DIR / "model.onnx").is_file():
            vits = sherpa.OfflineTtsVitsModelConfig(
                model=str(MELO_DIR / "model.onnx"),
                lexicon=str(MELO_DIR / "lexicon.txt"),
                tokens=str(MELO_DIR / "tokens.txt"),
                dict_dir=str(MELO_DIR / "dict"),
            )
            cfg = sherpa.OfflineTtsConfig(
                model=sherpa.OfflineTtsModelConfig(vits=vits, num_threads=3),
                rule_fsts=",".join(str(MELO_DIR / f"{n}.fst") for n in ("phone", "date", "number")),
            )
            self.melo = sherpa.OfflineTts(cfg)

        voice_pref = os.getenv("JARVIS_VOICE", "")
        if voice_pref.lower() != "melo":
            try:
                self.neural = NeuralVoice(prewarm_on_init=(self.tts_mode == "auto"))
            except Exception as exc:
                print(f"[speech] NeuralVoice unavailable ({type(exc).__name__}: {exc})", flush=True)
            # The local MLX fallback is packaged for Apple Silicon only.
            if platform.system() != "Darwin" or platform.machine() != "arm64":
                return
            try:
                from qwen_voice import QwenVoice

                self.qwen = QwenVoice(MODELS_HOME)
            except Exception as exc:
                print(f"[speech] QwenVoice unavailable ({type(exc).__name__}: {exc}), MeloTTS kept as emergency fallback", flush=True)

    def new_turn(self) -> SpeechTurnSession:
        self.prewarm_tts()
        return SpeechTurnSession(self)

    def prewarm_tts(self) -> None:
        if self.tts_mode == "auto" and self.neural is not None:
            try:
                self.neural.prewarm()
            except Exception:
                pass
        warm = getattr(self.qwen, "warm_after_idle", None)
        if warm and self.tts_mode == "local":
            try:
                warm()
            except Exception:
                pass

    def decode_online(self, stream, samples: np.ndarray, *, finish: bool = False) -> str:
        if self.online is None:
            return ""
        with self.asr_lock:
            stream.accept_waveform(16_000, samples)
            if finish:
                stream.input_finished()
            while self.online.is_ready(stream):
                self.online.decode_stream(stream)
            return self.online.get_result(stream).strip()

    def transcribe_offline(self, samples: np.ndarray) -> str:
        if self.offline is None or len(samples) == 0:
            return ""
        if float(np.max(np.abs(samples))) < 0.003:
            return ""
        with self.asr_lock:
            stream = self.offline.create_stream()
            stream.accept_waveform(16_000, samples)
            self.offline.decode_stream(stream)
            return stream.result.text.strip()

    def synthesize_stream(
        self,
        text: str,
        emit_pcm24k: Callable[[bytes], None],
        cancelled: Event,
        *,
        voice_id: str | None = None,
    ) -> None:
        """Synthesize 24 kHz mono PCM16 chunks and pass each chunk to emit_pcm24k."""
        spoken = clean_for_tts(text)
        if not spoken or cancelled.is_set():
            return
        spec = resolve_voice_spec(voice_id) if voice_id else self.voice_spec
        mode = self.tts_mode

        # 1. Primary: High-naturalness 96kbps streaming Neural TTS (when mode == "auto")
        if mode == "auto" and self.neural is not None:
            emitted_flag = False

            def tracked_emit(chunk: bytes) -> None:
                nonlocal emitted_flag
                emitted_flag = True
                emit_pcm24k(chunk)

            try:
                self.neural.render(spoken, tracked_emit, cancelled, voice_id=spec.id)
                return
            except InterruptedError:
                return
            except Exception as exc:
                print(f"[speech] Neural TTS fallback to local MLX ({type(exc).__name__}: {exc})", flush=True)
                if emitted_flag:
                    return

        # 2. Offline Apple Silicon MLX Qwen3-TTS 1.7B (8-bit preferred)
        if self.qwen is not None:
            try:
                self.qwen.render(spoken, emit_pcm24k, cancelled, speaker=spec.qwen_speaker)
                return
            except InterruptedError:
                return
            except Exception as exc:
                print(f"[speech] Qwen TTS fallback on phrase ({type(exc).__name__}: {exc})", flush=True)

        # 3. Last-resort emergency fallback: MeloTTS
        if self.melo is None or cancelled.is_set():
            return
        with self.tts_lock:
            wav = self.melo.generate(spoken, speed=1.06)
            x = np.asarray(wav.samples, dtype=np.float32)
        if len(x) == 0 or cancelled.is_set():
            return
        count = round(len(x) * 24_000 / wav.sample_rate)
        signal = np.interp(np.arange(count) * wav.sample_rate / 24_000, np.arange(len(x)), x).astype(np.float32)
        gain = compute_utterance_gain(signal, target_rms=0.15, max_gain=3.0)
        pcm = master_float_to_pcm24k(signal, gain=gain, fade_in=True, fade_out=True)
        for offset in range(0, len(pcm), 3840):
            if cancelled.is_set():
                return
            emit_pcm24k(pcm[offset : offset + 3840])
