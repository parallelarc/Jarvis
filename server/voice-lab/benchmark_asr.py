"""Repeatable macOS synthetic speech comparison. No microphone or network."""
from pathlib import Path
import subprocess
import tempfile
import re
from time import perf_counter

import numpy as np
import sherpa_onnx as sherpa
from speech import Speech, HOME, question


def distance(a,b):
    row = list(range(len(b)+1))
    for i,x in enumerate(a, 1):
        cur = [i]
        for j,y in enumerate(b,1):
            cur.append(min(row[j]+1, cur[-1]+1, row[j-1]+(x!=y)))
        row = cur
    return row[-1]


def norm(s):
    return re.sub(r'[^\u4e00-\u9fffA-Za-z0-9]', '', s).lower()


def mac_voice(s):
    with tempfile.TemporaryDirectory() as tmp:
        path = str(Path(tmp) / "synthetic.aiff")
        subprocess.run(["say", "-v", "Tingting", "-o",path,s],check=True)
        x = subprocess.check_output(["ffmpeg","-loglevel","error","-i",path,
                                    "-ac","1","-ar","16000","-f","s16le","pipe:1"])
    return np.frombuffer(x,dtype="<i2").astype(np.float32)/32768


def melo(speech, text):
    x = np.frombuffer(speech.speak(text),dtype="<i2")
    return np.interp(np.arange(0,len(x),1.5),np.arange(len(x)),x).astype(np.float32)/32768


def original(text):
    return re.sub(r"^(?:HEY\s*META|HI\s*META|嘿\s*META|黑\s*META|嗨\s*META)[，,。 .！!]*",
                  "", text, flags=re.I).strip()[:400]


def benchmark():
    speech = Speech()
    models = {}
    for root in sorted((HOME/"models").glob("sherpa-onnx-sense-voice-*")):
        models[root.name[-10:]] = sherpa.OfflineRecognizer.from_sense_voice(
            model=str(root/"model.int8.onnx"), tokens=str(root/"tokens.txt"),
            language="zh",use_itn=False,num_threads=3)
    tests = ["二加三等于多少","二十加三十是多少","北京到上海坐高铁需要多长时间","为什么天空是蓝色的",
             "请重复开头是上海结尾是七三九","帮我解释一下什么是人工智能","一公斤等于多少克",
             "请把我今天很开心翻译成英文","明天下午三点半提醒我去开会","大熊猫平时最喜欢吃什么"]
    stats = {k:[0,0,0,0] for k in ["zipformer",*models,"final"]}
    for voice in ("Tingting","Melo"):
        for idx,ref in enumerate(tests):
            phrase = ("Hey Meta，" if idx%2==0 else "")+ref
            audio = mac_voice(phrase) if voice=="Tingting" else melo(speech,phrase)
            audio = np.pad(audio,(4000,9600))
            t = perf_counter()
            z = speech.recognizer.create_stream()
            for i in range(0,len(audio),640):
                speech.listen(z,audio[i:i+640])
            result = {"zipformer":(speech.listen(z,np.zeros(1,np.float32),True),perf_counter()-t)}
            for name,engine in models.items():
                t=perf_counter()
                stream=engine.create_stream()
                stream.accept_waveform(16000,audio)
                engine.decode_stream(stream)
                result[name]=(stream.result.text,perf_counter()-t)
            result["final"] = result["2025-09-09"]
            for k,(text,elapsed) in result.items():
                cleanup = question if k == "final" else original
                edits=distance(norm(cleanup(text)),norm(ref))
                stats[k][0]+=edits
                stats[k][1]+=len(norm(ref))
                stats[k][2]+=int(edits==0)
                stats[k][3]+=elapsed
            print(voice,ref,[v[0] for v in result.values()],flush=True)
    for k,(edits,n,exact,total) in stats.items():
        print(k, f"CER={edits}/{n}={edits/n:.1%} exact={exact}/20 compute={1000*total/20:.0f}ms")
if __name__=="__main__":
    benchmark()
