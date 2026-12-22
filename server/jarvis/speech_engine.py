"""Unified Apple Silicon speech pipeline:
- Streaming Zipformer for real-time Glasses HUD partial captions (~0.5s latency)
- Offline SenseVoice for fast (~50ms), accurate segment & turn finalization across multi-minute dictation
- MLX Qwen3-TTS 1.7B (Serena) for natural Chinese streaming voice, with MeloTTS fallback
"""
from __future__ import annotations

import os
from pathlib import Path
import re
from threading import Event, Lock
import time
from typing import Callable

import numpy as np
import sherpa_onnx as sherpa

MODELS_HOME = Path(os.getenv("JARVIS_MODELS_HOME", Path.home() / "Library/Caches/visor-build/p1/models"))
ZIPFORMER_DIR = MODELS_HOME / "sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20"
SENSEVOICE_DIR = MODELS_HOME / "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09"
MELO_DIR = MODELS_HOME / "vits-melo-tts-zh_en"

# Finalize segments automatically during natural pauses after ~28s so multi-minute dictation stays bounded in RAM.
SEGMENT_SOFT_SAMPLES = 28 * 16_000
SEGMENT_HARD_SAMPLES = 55 * 16_000
PAUSE_RMS = 0.006
PAUSE_SAMPLES_FOR_SPLIT = int(0.45 * 16_000)


def phrase_boundary(pending: str) -> int:
    """Return a speakable sentence prefix length, or 0 if waiting for more tokens."""
    if not pending:
        return 0
    for idx, ch in enumerate(pending):
        if ch in "。！？!?\n":
            return idx + 1
    if len(pending) >= 16 and pending[-1] in "，；;：:":
        return len(pending)
    if len(pending) >= 16 and pending[-1] == "," and (len(pending) < 2 or not pending[-2].isdigit()):
        return len(pending)
    if len(pending) < 42:
        return 0
    for i in range(len(pending) - 1, 8, -1):
        if pending[i] in "，、；; ：:" or (pending[i] == "," and not pending[i - 1].isdigit()):
            return i + 1
    return len(pending)


def clean_for_tts(text: str) -> str:
    """Strip markdown clutter, URLs, and code fences so spoken sentences sound clean."""
    s = re.sub(r"```[\s\S]*?```", "，代码已写入会话，", text)
    s = re.sub(r"`([^`]{1,40})`", r"\1", s)
    s = re.sub(r"\[([^\]]+)\]\([^)]+\)", r"\1", s)
    s = re.sub(r"https?://\S+", "链接", s)
    s = re.sub(r"[#*_~>|]+", " ", s)
    s = re.sub(r"\s+", " ", s).strip()
    return s


def summarize_for_hud(text: str, max_lines: int = 3, line_chars: int = 16) -> str:
    """Format an answer into a crisp 28sp Teleprompter HUD card."""
    cleaned = re.sub(r"```[\s\S]*?```", "[代码详见电脑]", text)
    cleaned = re.sub(r"`([^`]+)`", r"\1", cleaned)
    cleaned = re.sub(r"\[([^\]]+)\]\([^)]+\)", r"\1", cleaned)
    cleaned = re.sub(r"[#*_>]+", "", cleaned)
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

        rms = float(np.sqrt(np.mean(samples * samples))) if n else 0.0
        if rms < PAUSE_RMS:
            self.quiet_samples += n
        else:
            self.quiet_samples = 0

        if self.online_stream is not None:
            self.live_partial = self.engine.decode_online(self.online_stream, samples)

        should_split = (
            (self.current_samples >= SEGMENT_SOFT_SAMPLES and self.quiet_samples >= PAUSE_SAMPLES_FOR_SPLIT)
            or self.current_samples >= SEGMENT_HARD_SAMPLES
        )
        if should_split:
            self.flush_segment()
        return self.preview_text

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
    """Thread-safe local ASR + TTS engine."""

    def __init__(self, *, load_models: bool = True) -> None:
        self.asr_lock = Lock()
        self.tts_lock = Lock()
        self.online: sherpa.OnlineRecognizer | None = None
        self.offline: sherpa.OfflineRecognizer | None = None
        self.melo: sherpa.OfflineTts | None = None
        self.qwen = None
        if load_models:
            self._init_models()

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

        voice_pref = os.getenv("JARVIS_VOICE", "Serena")
        if voice_pref.lower() != "melo":
            try:
                from qwen_voice import QwenVoice

                self.qwen = QwenVoice(MODELS_HOME)
            except Exception as exc:
                print(f"[speech] QwenVoice unavailable ({type(exc).__name__}: {exc}), falling back to MeloTTS", flush=True)

    def new_turn(self) -> SpeechTurnSession:
        self.prewarm_tts()
        return SpeechTurnSession(self)

    def prewarm_tts(self) -> None:
        warm = getattr(self.qwen, "warm_after_idle", None)
        if warm:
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
    ) -> None:
        """Synthesize 24 kHz mono PCM16 chunks and pass each chunk to emit_pcm24k."""
        spoken = clean_for_tts(text)
        if not spoken or cancelled.is_set():
            return
        if self.qwen is not None:
            try:
                self.qwen.render(spoken, emit_pcm24k, cancelled)
                return
            except InterruptedError:
                return
            except Exception as exc:
                print(f"[speech] Qwen TTS fallback on phrase ({type(exc).__name__})", flush=True)
        if self.melo is None or cancelled.is_set():
            return
        with self.tts_lock:
            wav = self.melo.generate(spoken, speed=1.08)
            x = np.asarray(wav.samples, dtype=np.float32)
        if len(x) == 0 or cancelled.is_set():
            return
        count = round(len(x) * 24_000 / wav.sample_rate)
        signal = np.interp(np.arange(count) * wav.sample_rate / 24_000, np.arange(len(x)), x)
        pcm = np.rint(np.clip(signal, -1, 1) * 30_000).astype("<i2").tobytes()
        pcm += bytes(-len(pcm) % 48)
        for offset in range(0, len(pcm), 1920):
            if cancelled.is_set():
                return
            emit_pcm24k(pcm[offset : offset + 1920])
