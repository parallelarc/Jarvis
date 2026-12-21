"""Exercise the service with synthetic audio. The optional shutter is a local stub only."""
import asyncio
import json
import secrets
import subprocess
import sys
import ssl
import lan
import numpy as np
from websockets.asyncio.client import connect
from server import TOKEN, PORT, proof, send
from speech import Speech


async def check(mode, wifi=False, history=None, photo=False, vision=None, status=False):
    key = TOKEN.read_bytes().strip()
    nonce = secrets.token_hex(16)
    if mode != "mock":
        prompt = "再乘以二呢？" if mode == "follow" else "二十三加十八等于多少？"
        if mode == "button":
            prompt = "帮我看看我眼镜现在还剩多少电？" if status else "请只告诉我，十二加八等于多少？"
        if photo:
            prompt = "帮我拍一张照片。"
        if vision:
            prompt = "这张图是什么颜色？" if vision == "attachment" else "帮我看看眼前是什么颜色？"
            image = subprocess.check_output(["ffmpeg", "-loglevel", "error", "-f", "lavfi",
                "-i", "color=c=magenta:s=1024x1024", "-frames:v", "1", "-f", "image2pipe", "-vcodec", "mjpeg", "-"])
        speech = Speech()
        x = np.frombuffer(speech.speak(prompt), dtype="<i2")
        audio = np.interp(np.arange(0, len(x), 1.5), np.arange(len(x)), x).astype("<i2").tobytes()
    else:
        audio = (np.sin(np.arange(19000)*0.21)*3200).astype("<i2").tobytes()
    options = {"proxy": None}
    endpoint = f"ws://127.0.0.1:{PORT}/p1"
    if wifi:
        endpoint = f"wss://{lan.address()}:{lan.PORT}/p1"
        options.update(ssl=ssl.create_default_context(cafile=str(lan.CERT)), server_hostname=lan.NAME)
    async with connect(endpoint, **options) as ws:
        await send(ws, "hello", mode=mode, nonce=nonce)
        remote = json.loads(await ws.recv())
        assert remote["proof"] == proof(key, "server", mode, nonce, remote["nonce"])
        await send(ws, "turn.start", proof=proof(key, "client", mode, nonce, remote["nonce"]),
                   inHz=16000, outHz=24000)
        assert json.loads(await ws.recv())["type"] == "turn.ready"
        for i in range(0, len(audio), 1280):
            await ws.send(audio[i:i+1280])
            await asyncio.sleep(.008)
        tools = ["take_photo"] if photo else (["look_at_view", "take_photo"] if vision else [])
        extra = {"imageBytes": len(image)} if vision == "attachment" else {}
        if status:
            extra["deviceTools"] = ["get_status"]
        await send(ws, "input.end", bytes=len(audio), history=history or [], cameraTools=tools, **extra)
        if "imageBytes" in extra:
            for pos in range(0, len(image), 4096):
                await ws.send(image[pos:pos+4096])
        size = 0
        transcript = None
        readback = bytearray()
        ack = tail = requested = False
        async for msg in ws:
            if isinstance(msg, bytes):
                assert ack and 0 < len(msg) <= 1920 and not len(msg) % 2
                if not size:
                    await send(ws, "playback.started")
                size += len(msg)
                if mode != "mock" and "--readback" in sys.argv:
                    readback.extend(msg)
                continue
            data = json.loads(msg)
            event = data["type"]
            if event == "camera.request" and status:
                assert data["tool"] == "get_status" and mode == "button" and ack
                requested = True
                result = json.dumps(dict(batteryPercent=73)).encode()
                await send(ws, "camera.result", id=data["id"], status="result", jsonBytes=len(result))
                await ws.send(data["id"].encode()+result)
                print("simulated battery 73%")
                continue
            if event == "camera.request":
                assert data["tool"] in tools and mode == "partner" and ack
                requested = True
                if vision:
                    status = "view" if data["tool"] == "look_at_view" else "preview"
                    print("synthetic camera", status, len(image))
                    await send(ws, "camera.result", id=data["id"], status=status, jpegBytes=len(image))
                    for pos in range(0, len(image), 4064):
                        await ws.send(data["id"].encode()+image[pos:pos+4064])
                else:
                    print("mock shutter only, reporting no hardware confirmation")
                    await send(ws, "camera.result", id=data["id"], status="unconfirmed")
            if mode == "button":
                assert event not in ("asr.partial","asr.final","input.stop")
            if event == "input.ack":
                assert data["bytes"] == len(audio)
                ack = True
            if event == "tail.start":
                assert size > 48000
                tail = True
            if event == "turn.error":
                raise ValueError(data["code"])
            if event in ("reply.start","asr.final"):
                print(event, data["text"])
            if event == "asr.final":
                transcript = data["text"]
            if event == "turn.done":
                assert size > 0 and (mode != "mock" or tail)
                if mode == "button":
                    print("direct audio reply", data["text"])
                    if status:
                        assert requested and ("73" in data["text"] or "七十三" in data["text"])
                if photo or vision:
                    assert (requested or vision == "attachment") and data["text"]
                    print("model reply", data["text"])
                print(mode, "ack", len(audio), "reply", size//48, "ms")
                if readback:
                    x = np.frombuffer(readback, dtype="<i2")
                    audio = np.interp(np.arange(0, len(x), 1.5), np.arange(len(x)), x).astype(np.float32)/32768
                    print("synthesized audio ASR", speech.finalize([np.pad(audio,(1600,6400))], ""))
                return [transcript, data["text"]] if mode != "mock" else None
        raise RuntimeError("Disconnected early")


async def main():
    mode = sys.argv[1] if len(sys.argv)>1 else "mock"
    wifi = "--wifi" in sys.argv
    if mode == "status":
        await check("button", wifi, status=True)
        return
    if mode in ("view", "attachment"):
        await check("partner", wifi, vision=mode)
        return
    if mode == "photo":
        await check("partner", wifi, photo=True)
        return
    pair = await check(mode, wifi)
    if mode == "partner":
        await check("follow", wifi, [pair])


if __name__ == "__main__":
    asyncio.run(asyncio.wait_for(main(), 90))
