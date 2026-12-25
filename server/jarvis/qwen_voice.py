"""Offline Qwen3-TTS 1.7B CustomVoice (8-bit preferred, 4-bit fallback) on Apple Silicon."""
from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
from threading import Event
from time import monotonic

import numpy as np

from neural_voice import compute_utterance_gain, master_float_to_pcm24k

SPEC = json.loads(Path(__file__).with_name("qwen-tts.json").read_text())

FEMALE_STYLE = "自然清亮的普通话，吐字清晰，语速适中。"
MALE_STYLE = "沉稳干练的普通话，吐字清晰，语速适中。"
MALE_SPEAKERS = {"uncle_fu", "dylan", "eric", "ryan", "aiden"}


def _is_model_complete(path: Path) -> bool:
    return path.is_dir() and all((path / file).is_file() for file in SPEC["files"])


def resolve_qwen_model_dir(models_root: Path) -> Path:
    candidates = list(SPEC.get("preferred_models") or [SPEC["name"]])
    for folder in candidates:
        cand = models_root / folder
        if _is_model_complete(cand):
            return cand
    raise FileNotFoundError(f"Qwen3-TTS model not found under {models_root} (checked {candidates})")


class QwenVoice:
    name = "serena"

    def __init__(self, models: Path) -> None:
        self.models_root = Path(models)
        self.loaded_dir: Path | None = None
        self.last_use = 0.0
        # Keep model initialization and Metal streams on one dedicated worker thread.
        self.worker = ThreadPoolExecutor(max_workers=1, thread_name_prefix="jarvis-mlx")
        try:
            model_dir = resolve_qwen_model_dir(self.models_root)
            self.worker.submit(self._load, model_dir).result()
            self.render("你好。", lambda _: None, Event(), speaker=self.name)
        except Exception:
            self.worker.shutdown()
            raise

    @property
    def precision_tag(self) -> str:
        if self.loaded_dir is None:
            return "unloaded"
        return "8bit" if "8bit" in self.loaded_dir.name else ("4bit" if "4bit" in self.loaded_dir.name else self.loaded_dir.name)

    def _load(self, path: Path) -> None:
        if not _is_model_complete(path):
            raise FileNotFoundError(f"Incomplete Qwen3-TTS model: {path}")
        os.environ["HF_HUB_OFFLINE"] = "1"
        os.environ["HF_HUB_DISABLE_TELEMETRY"] = "1"
        import mlx.core as mx
        from mlx_audio.tts.utils import load_model

        mx.set_cache_limit(256 * 1024 * 1024)
        self.model = load_model(str(path.resolve()))
        if self.model.config.tts_model_size != "1b7":
            raise ValueError("Style instruction requires 1.7B")
        self.loaded_dir = path
        print(f"[speech] Loaded offline QwenVoice ({path.name})", flush=True)

    def _maybe_hot_upgrade_8bit(self) -> None:
        """If initially started on 4-bit while 8-bit finished downloading, upgrade transparently."""
        if self.loaded_dir is not None and "8bit" not in self.loaded_dir.name:
            cand_8bit = self.models_root / "Qwen3-TTS-12Hz-1.7B-CustomVoice-8bit"
            if _is_model_complete(cand_8bit):
                try:
                    self._load(cand_8bit)
                except Exception:
                    pass

    def warm_after_idle(self) -> bool:
        """Only on turn start. Page Metal weights in during user speech capture, never on a timer."""
        now = monotonic()
        if now - self.last_use < 180:
            return False
        self.last_use = now
        self.worker.submit(self._render, "嗯。", lambda _: None, Event(), self.name)
        return True

    def render(self, text: str, emit, cancelled: Event, *, speaker: str | None = None) -> None:
        self.last_use = monotonic()
        spk = (speaker or self.name or "serena").strip().lower()
        self.worker.submit(self._render, text, emit, cancelled, spk).result()
        self.last_use = monotonic()

    def _render(self, text: str, emit, cancelled: Event, speaker: str) -> None:
        if cancelled.is_set():
            return
        self._maybe_hot_upgrade_8bit()
        instruct = MALE_STYLE if speaker in MALE_SPEAKERS else FEMALE_STYLE
        stream = self.model.generate(
            text=text,
            voice=speaker,
            lang_code="chinese",
            instruct=instruct,
            temperature=0.72,
            top_k=40,
            top_p=0.9,
            repetition_penalty=1.08,
            stream=True,
            streaming_interval=0.34,
            max_tokens=768,
            verbose=False,
        )
        try:
            self._send(stream, emit, cancelled)
        finally:
            stream.close()

    @staticmethod
    def _send(stream, emit, cancelled: Event) -> None:
        """Stream 24 kHz PCM16 without mid-sentence 40ms silence chopping or -34 LUFS volume crush."""
        emitted_any = False
        first_chunk = True
        gain: float | None = None
        pending_chunk: np.ndarray | None = None

        for result in stream:
            if cancelled.is_set():
                raise InterruptedError
            raw = np.asarray(result.audio, dtype=np.float32).reshape(-1)
            if result.sample_rate != 24_000 or not np.isfinite(raw).all():
                raise ValueError("TTS invalid waveform")
            if len(raw) == 0:
                continue

            if first_chunk:
                nz = np.flatnonzero(np.abs(raw) > 0.0035)
                if len(nz) == 0:
                    continue
                raw = raw[max(0, int(nz[0]) - 360) :]

            if gain is None:
                gain = compute_utterance_gain(raw, target_rms=0.155, max_gain=4.0)

            combined = np.concatenate((pending_chunk, raw)) if pending_chunk is not None else raw
            # Hold back only 50ms (1,200 samples @ 24 kHz) so trailing silence can be trimmed cleanly on the final frame
            # without delaying first-audio onset by an entire chunk!
            if len(combined) > 3600:
                emit_part, pending_chunk = combined[:-1200], combined[-1200:]
                pcm = master_float_to_pcm24k(emit_part, gain=gain, fade_in=first_chunk, fade_out=False)
                first_chunk = False
                if pcm:
                    emitted_any = True
                    for off in range(0, len(pcm), 3840):
                        if cancelled.is_set():
                            raise InterruptedError
                        emit(pcm[off : off + 3840])
            else:
                pending_chunk = combined

        if pending_chunk is not None:
            if gain is None:
                gain = compute_utterance_gain(pending_chunk, target_rms=0.155, max_gain=4.0)
            nz_tail = np.flatnonzero(np.abs(pending_chunk) > 0.0035)
            if len(nz_tail) > 0:
                pending_chunk = pending_chunk[: min(len(pending_chunk), int(nz_tail[-1]) + 1080)]
            pcm = master_float_to_pcm24k(pending_chunk, gain=gain, fade_in=first_chunk, fade_out=True)
            if pcm:
                emitted_any = True
                for off in range(0, len(pcm), 3840):
                    if cancelled.is_set():
                        raise InterruptedError
                    emit(pcm[off : off + 3840])

        if not emitted_any:
            raise ValueError("TTS produced empty output")
