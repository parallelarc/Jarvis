"""Compare the local models on synthetic Chinese, without sockets or microphones."""
import argparse
from pathlib import Path
from threading import Event
from time import perf_counter
import wave

import numpy as np
import sherpa_onnx as sherpa

from benchmark_asr import distance, mac_voice, melo, norm
from speech import Speech, HOME, FOLLOW, question
from qwen_voice import QwenVoice

QUESTIONS = (
    "再加五", "再加五呢", "再加我", "再除以二呢", "再乘以二呢", "减去十五", "再乘以五", "再加四呢",
    "再加八呢", "明天呢", "我说的是除以", "那上海呢", "五点半", "五月五号", "换个话题", "小数点后两位",
    "为什么", "能再慢点吗", "二十三加十八等于多少", "十二加七等于多少", "一公斤等于多少克",
    "从北京到上海坐高铁要多久", "帮我把今天心情很好翻译成英文", "什么是人工智能", "我不是说再加五",
    "再加一百二十", "明天下午三点半提醒我开会", "那后天会下雨吗", "九点五除以二是多少", "怎么做番茄炒蛋",
)
DEMO = ("四十一除以二，等于二十点五。", "接下来，你想继续算，还是换个话题？")
REPLIES = ("四十一。", "二十点五。", "十九。", "二十四。", "八十二。", "当然可以。", "没问题。",
           "没听清，请再说一遍。", "今天天气怎么样？", "如果你喜欢散步，可以沿着河边走走。",
           "蓝光比红光更容易被空气散射，所以天空看起来是蓝的。")


def compare_asr(speech):
    engines = {"SenseVoice": speech.final_recognizer,
               "Paraformer": sherpa.OfflineRecognizer.from_paraformer(
                   paraformer=str(FOLLOW / "model.int8.onnx"), tokens=str(FOLLOW / "tokens.txt"), num_threads=4)}
    for label, tests in [("no wake", QUESTIONS), ("mixed wake", (
        "二加三等于多少", "二十加三十是多少", "北京到上海坐高铁需要多长时间", "为什么天空是蓝色的",
        "请重复开头是上海结尾是七三九", "帮我解释一下什么是人工智能", "一公斤等于多少克",
        "请把我今天很开心翻译成英文", "明天下午三点半提醒我去开会", "大熊猫平时最喜欢吃什么"))]:
        stats = {name: [] for name in engines}
        for synth in (mac_voice, lambda t: melo(speech, t)):
            for index, ref in enumerate(tests):
                prefix = "Hey Meta，" if label == "mixed wake" and index % 2 == 0 else ""
                x = synth(prefix + ref)
                x = np.pad(x / np.max(np.abs(x)) * .10, (2400, 12800)).astype(np.float32)
                for name, engine in engines.items():
                    start = perf_counter()
                    stream = engine.create_stream()
                    stream.accept_waveform(16000, x)
                    engine.decode_stream(stream)
                    heard = question(stream.result.text)
                    elapsed = (perf_counter()-start)*1000
                    stats[name].append((distance(norm(ref), norm(heard)), len(norm(ref)), elapsed))
        for name, values in stats.items():
            errors, chars, latencies = np.asarray(values).T
            print(label, name, f"exact={(errors == 0).sum()}/{len(values)}",
                  f"CER={errors.sum()/chars.sum():.1%} median_ms={np.median(latencies):.1f}")


def compare_voice(speech, voice, out):
    model = QwenVoice(HOME / "models")
    demo = []
    timings = []
    for text in DEMO + REPLIES:
        blocks = []
        start = perf_counter()
        model.render(text, lambda b: blocks.append((perf_counter() - start, b)), Event())
        pcm = b"".join(b for _, b in blocks)
        if text in DEMO:
            demo.append(pcm)
        x = np.frombuffer(pcm, dtype="<i2").astype(np.float32) / 32768
        y = np.interp(np.arange(0, len(x), 1.5), np.arange(len(x)), x).astype(np.float32)
        heard = speech.finalize([np.pad(y,(1600,6400))], "")
        first = round(blocks[0][0]*1000)
        timings.append(first)
        print(voice, text, f"first_ms={first} duration_ms={len(pcm)//48}",
              "ok" if norm(heard) == norm(text) else f"review={heard}", flush=True)
    print(voice, "median / p90 first PCM ms", np.quantile(timings, [.5,.90]))
    if out:
        out.mkdir(parents=True, exist_ok=True)
        with wave.open(str(out / f"{voice}.wav"), "wb") as wav:
            wav.setparams((1,2,24000,0,"NONE","not compressed"))
            wav.writeframes(bytes(48*100).join(demo))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=["asr", "Serena"])
    parser.add_argument("--out", type=Path, help="write only the two fixed demo sentences")
    args = parser.parse_args()
    speech = Speech()
    if args.mode == "asr":
        compare_asr(speech)
    else:
        compare_voice(speech, args.mode, args.out)
