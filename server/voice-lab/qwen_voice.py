"""Offline Qwen3-TTS 1.7B CustomVoice on Apple Silicon."""
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
from threading import Event
from time import monotonic

import numpy as np

SPEC = json.loads(Path(__file__).with_name("qwen-tts.json").read_text())
STYLE = ("用自然的普通话，像和身边熟悉的朋友说话。语气平实、干脆，"
         "语速稍快，停顿短，重点词稍微加重，句尾自然收住。")


class QwenVoice:
    name = "Serena"

    def __init__(self, models):
        # Keep model initialization, random state and Metal streams on one worker.
        self.worker = ThreadPoolExecutor(max_workers=1, thread_name_prefix="visor-mlx")
        try:
            self.worker.submit(self._load, models / SPEC["name"]).result()
            self.render("早上好。", lambda _: None, Event())
        except Exception:
            self.worker.shutdown()
            raise

    def _load(self, path):
        if not all((path / file).is_file() for file in SPEC["files"]):
            raise FileNotFoundError("Qwen3-TTS model")
        os.environ["HF_HUB_OFFLINE"] = "1"
        os.environ["HF_HUB_DISABLE_TELEMETRY"] = "1"
        import mlx.core as mx
        from mlx_audio.tts.utils import load_model
        mx.set_cache_limit(128 * 1024 * 1024)
        self.model = load_model(str(path.resolve()))
        if self.model.config.tts_model_size != "1b7":
            raise ValueError("Style instruction requires 1.7B")

    def warm_after_idle(self):
        """Only on a button press. Page the model in during capture and inference, never on a timer."""
        now = monotonic()
        if now - self.last_use < 180:
            return False
        self.last_use = now
        self.worker.submit(self._render, "嗯。", lambda _: None, Event())
        return True

    def render(self, text, emit, cancelled):
        self.last_use = monotonic()
        self.worker.submit(self._render, text, emit, cancelled).result()
        self.last_use = monotonic()

    def _render(self, text, emit, cancelled):
        if cancelled.is_set():
            return
        import mlx.core as mx
        mx.random.seed(42)
        stream = self.model.generate(
            text=text, voice=self.name.lower(), lang_code="chinese", instruct=STYLE,
            temperature=.7, stream=True, streaming_interval=.32, max_tokens=224, verbose=False)
        try:
            self._send(stream, emit, cancelled)
        finally:
            stream.close()

    @staticmethod
    def _send(stream, emit, cancelled):
        # Keep the model's own tempo and pitch. Suppress excess quiet only,
        # never infer end of speech from a pause inside an answer.
        quiet = 0
        sounded = False
        leading = None
        for result in stream:
            if cancelled.is_set():
                raise InterruptedError
            raw = np.asarray(result.audio, dtype=np.float32).reshape(-1)
            if result.sample_rate != 24000 or not np.isfinite(raw).all():
                raise ValueError("TTS")
            for offset in range(0, len(raw), 960):
                x = raw[offset:offset+960]
                if np.max(np.abs(x)) < .004:
                    quiet += 1
                    if not sounded:
                        leading = x
                        continue
                    if quiet > 6:
                        continue
                else:
                    quiet = 0
                    if leading is not None:
                        x = np.concatenate((leading, x))
                        leading = None
                    sounded = True
                pcm = np.rint(np.clip(x * .43, -.85, .85) * 32767).astype("<i2").tobytes()
                emit(pcm + bytes(-len(pcm) % 48))
        if not sounded:
            raise ValueError("TTS")
