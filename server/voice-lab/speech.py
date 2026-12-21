"""Jarvis recognition for wake-word mode and speech synthesis for both voice modes."""
import os
from pathlib import Path
import re
from threading import Lock

import numpy as np
import sherpa_onnx as sherpa

HOME = Path(os.getenv("VISOR_LAB_HOME", Path.home() / "Library/Caches/visor-build/p1"))
ASR = HOME / "models/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20"
FINAL = HOME / "models/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09"
FOLLOW = HOME / "models/sherpa-onnx-paraformer-zh-int8-2025-10-07"
TTS = HOME / "models/vits-melo-tts-zh_en"
FIRST = "第一段，收到声音。"
SECOND = "第二段，播放完成。"


class Speech:
    def __init__(self, live=False):
        self.lock = Lock()
        self.recognizer = sherpa.OnlineRecognizer.from_transducer(
            tokens=str(ASR / "tokens.txt"), num_threads=3,
            **{name: str(ASR / f"{name}-epoch-99-avg-1.int8.onnx")
               for name in ("encoder", "decoder", "joiner")},
        )
        self.final_recognizer = sherpa.OfflineRecognizer.from_sense_voice(
            model=str(FINAL / "model.int8.onnx"), tokens=str(FINAL / "tokens.txt"),
            language="zh", use_itn=False, num_threads=3,
        )
        vits = sherpa.OfflineTtsVitsModelConfig(
            model=str(TTS / "model.onnx"), lexicon=str(TTS / "lexicon.txt"),
            tokens=str(TTS / "tokens.txt"), dict_dir=str(TTS / "dict"),
        )
        config = sherpa.OfflineTtsConfig(
            model=sherpa.OfflineTtsModelConfig(vits=vits, num_threads=3),
            rule_fsts=",".join(str(TTS / f"{name}.fst") for name in ("phone", "date", "number")),
        )
        self.tts = sherpa.OfflineTts(config)
        self.first = self.speak(FIRST)
        self.follow_recognizer = self.final_recognizer
        self.voice = None
        if live:
            if (FOLLOW / "model.int8.onnx").is_file() and (FOLLOW / "tokens.txt").is_file():
                self.follow_recognizer = sherpa.OfflineRecognizer.from_paraformer(
                    paraformer=str(FOLLOW / "model.int8.onnx"), tokens=str(FOLLOW / "tokens.txt"),
                    num_threads=4)
            name = os.getenv("VISOR_LAB_VOICE", "Serena")
            if name != "melo":
                try:
                    from qwen_voice import QwenVoice
                    self.voice = QwenVoice(HOME / "models")
                except Exception as exc:
                    print(name, "unavailable, using MeloTTS", type(exc).__name__, flush=True)
            print("voice", self.voice.name if self.voice else "melo", "follow",
                  "SenseVoice" if self.follow_recognizer is self.final_recognizer else "Paraformer",
                  flush=True)

    def listen(self, stream, data, final=False):
        with self.lock:
            stream.accept_waveform(16000, data)
            if final:
                stream.accept_waveform(16000, np.zeros(8000, dtype=np.float32))
                stream.input_finished()
            while self.recognizer.is_ready(stream):
                self.recognizer.decode_stream(stream)
            return self.recognizer.get_result(stream).strip()

    def finalize(self, data, partial, follow=False):
        engine = self.follow_recognizer if follow else self.final_recognizer
        with self.lock:
            stream = engine.create_stream()
            audio = np.concatenate(data)
            if follow and engine is not self.final_recognizer:
                audio = pad_follow(audio)
            stream.accept_waveform(16000, audio)
            engine.decode_stream(stream)
            result = stream.result.text.strip()
        return question(result) if result else question(partial)

    def speak(self, text):
        with self.lock:
            wav = self.tts.generate(text, speed=1.08)
            x = np.asarray(wav.samples, dtype=np.float32)
        if len(x) == 0:
            raise ValueError("TTS")
        # The phone consumes 24 kHz PCM16. Pad at most one millisecond.
        count = round(len(x) * 24000 / wav.sample_rate)
        signal = np.interp(np.arange(count) * wav.sample_rate / 24000, np.arange(len(x)), x)
        pcm = np.rint(np.clip(signal, -1, 1) * 30000).astype("<i2").tobytes()
        return pcm + bytes(-len(pcm) % 48)


def pad_follow(audio):
    """Give the offline model context at a clipped edge without delaying input.stop."""
    active = np.flatnonzero(np.abs(audio) > .005)
    if not active.size:
        return audio
    left = max(0, 3200 - int(active[0]))
    right = max(0, 10240 - (len(audio) - 1 - int(active[-1])))
    return np.pad(audio, (left, right)) if left or right else audio


# Anchored to a wake-up only. Do not remove the same words inside a question
# or trim the recordings by a fixed number of milliseconds.
WAKE = re.compile(
    r"^\s*(?:(?:hey|hi|he|嘿|黑|嗨|诶)[ ，,。.!！]*"
    r"(?:meta|meter|麦塔|美塔|梅塔|麦特|美达|梅达|买他|买它|妹塔|妹他)"
    r"(?=$|[^a-z])|(?:嘿|嗨|诶)(?=[，,。！!\s\u4e00-\u9fff]))[，,。 .！!？?]*",
    re.I,
)


# More ambiguous homophones are real words too. Only remove them in
# front of a standalone question, never an arbitrary noun or a bare number.
WAKE_VARIANT = re.compile(
    r"^(?:可以[买埋麦美妹][他她它塔]|(?:hey\s+)?maa|嗨你呢|黑麦[糖他肽]|(?:嘿\s*)?ma头)[，,。 .！!？?]*"
    r"(?=(?:请问|请帮我|请重复|帮我|为什么|怎么|什么是|告诉我|"
    r"[零〇一二两三四五六七八九十百千万亿点0-9]+(?:加|减|乘|除|是多少|等于)))",
    re.I,
)


def question(text):
    text = WAKE_VARIANT.sub("", text.strip(), count=1)
    return WAKE.sub("", text, count=1).strip()[:400]
