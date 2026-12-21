"""Jarvis. Loopback and authenticated LAN TLS, one authenticated voice turn per socket."""
import asyncio
import base64
import contextlib
import hashlib
import hmac
import json
import logging
from pathlib import Path
import re
import secrets
from threading import Event
import time

import numpy as np
from websockets.asyncio.server import serve
from websockets.exceptions import ConnectionClosed
from speech import FIRST, SECOND, Speech, question
from agent import CAMERA_TOOLS, MODEL, VoiceAgent
from functools import partial
import lan

TOKEN = Path(__file__).resolve().parents[2] / "secrets/lab-p1.token"
PORT = 18767
# One complete in-memory utterance, PCM16 mono at 16 kHz. Matches CaptureTrace.MAX_BYTES.
MAX_BUTTON_BYTES = 32 * 1024 * 1024
DEVICE_TOOLS = {"get_status", "list_device_tools", "call_device_tool"}


def proof(key, role, mode, client, server):
    data = f"{role}:{mode}:{client}:{server}".encode()
    return base64.b64encode(hmac.digest(key, data, hashlib.sha256)).decode()


async def send(ws, kind, **fields):
    await ws.send(json.dumps(dict(type=kind, **fields), ensure_ascii=False))


async def handshake(ws, key):
    if ws.request.path != "/p1" or ws.request.headers.get("Origin"):
        raise ValueError("AUTH")
    hello = json.loads(await ws.recv())
    mode, client = hello["mode"], hello["nonce"]
    if hello.get("type") != "hello" or mode not in ("mock", "codex", "probe", "partner", "follow", "button") or not re.fullmatch("[a-z0-9-]{16,64}", client):
        raise ValueError("AUTH")
    server = secrets.token_hex(24)
    await send(ws, "challenge", nonce=server, proof=proof(key, "server", mode, client, server))
    start = json.loads(await ws.recv())
    if start.get("type") != "turn.start" or start.get("inHz") != 16000 or start.get("outHz") != 24000 or not hmac.compare_digest(
            proof(key, "client", mode, client, server), start.get("proof", "")):
        raise ValueError("AUTH")
    return mode


class Endpoint:
    """Prefer a spoken pause to waiting for firmware to close the interaction."""
    def __init__(self):
        self.total = self.signal = self.quiet = 0

    def accept(self, samples, follow=False):
        self.total += len(samples)
        if np.mean(samples * samples) > 0.005 ** 2:
            self.signal += len(samples)
            self.quiet = 0
        else:
            self.quiet += len(samples)
        # Follow-up audio starts at voice onset, with at most 320 ms of pre-roll.
        minimum, pause = (1040, 640) if follow else (1500, 800)
        return (self.total >= minimum * 16 and self.signal >= 3200 and self.quiet >= pause * 16) or self.total >= 16 * 15_000


def read_history(mode, end):
    """Only follow-ups can carry the two preceding question/answer pairs from this wake."""
    items = end.get("history", [])
    if not isinstance(items, list) or len(items) > 2 or (mode != "follow" and items):
        raise ValueError("CONTROL")
    for pair in items:
        if not isinstance(pair, list) or len(pair) != 2 or any(
                not isinstance(s, str) or not s.strip() or len(s) > 180 for s in pair):
            raise ValueError("CONTROL")
    return items


async def read_attachment(ws, count):
    image = bytearray()
    while len(image) < count:
        chunk = await ws.recv()
        if not isinstance(chunk, bytes) or not 0 < len(chunk) <= count-len(image):
            raise ValueError("CONTROL")
        image.extend(chunk)
    if not (image.startswith(b"\xff\xd8") and image.endswith(b"\xff\xd9")):
        raise ValueError("CONTROL")
    return bytes(image)


class Turn:
    def __init__(self, ws, speech, mode):
        self.ws, self.speech, self.mode = ws, speech, mode
        self.start = time.monotonic()
        self.id = secrets.token_hex(3)
        self.frame = asyncio.Event()
        self.sent = 0
        self.due = 0
        self.answer_text = ""
        self.history = []
        self.image = None
        self.recording = bytearray() if mode == "button" else None
        self.first_pcm = self.last_pcm = None
        self.max_gap = 0
        self.chunks = 0
        self.tools = ()
        self.device = ()
        self.session = None
        self.photo_id = None
        self.photo_result = asyncio.Event()
        self.photo_reply = None

    def log(self, event):
        print(f"{self.id} {self.mode} +{round((time.monotonic()-self.start)*1000)}ms {event}", flush=True)

    def capture_stats(self):
        count = len(self.recording)
        return (f"chunks={self.chunks} bytes={count} pcm_ms={count//32} "
                f"first_ms={self.first_pcm} last_ms={self.last_pcm} max_gap_ms={self.max_gap}")

    def record_chunk(self, msg):
        have = len(self.recording)
        if not 0 < len(msg) <= 1280 or len(msg) % 2 or have + len(msg) > MAX_BUTTON_BYTES:
            raise ValueError("UPLINK")
        elapsed = round((time.monotonic() - self.start) * 1000)
        if self.first_pcm is None:
            self.first_pcm = elapsed
        else:
            self.max_gap = max(self.max_gap, elapsed - self.last_pcm)
        self.last_pcm = elapsed
        self.chunks += 1
        self.recording.extend(msg)
        checkpoint = 15 * 32000
        if have == 0 or have // checkpoint != len(self.recording) // checkpoint:
            self.log("button_progress " + self.capture_stats())

    async def listen(self):
        await send(self.ws, "turn.ready")
        self.log("ready wifi" if self.ws.transport.get_extra_info("ssl_object") else "ready usb")
        if self.mode == "button":
            warm = getattr(getattr(self.speech, "voice", None), "warm_after_idle", None)
            if warm and warm():
                self.log("tts_prewarm")
        stream = self.speech.recognizer.create_stream() if self.mode not in ("mock", "button") else None
        vad, stopping, partial = Endpoint(), False, ""
        buffers = []
        while True:
            msg = await self.ws.recv()
            if isinstance(msg, str):
                end = json.loads(msg)
                if end.get("type") != "input.end" or end.get("bytes") != vad.total * 2:
                    raise ValueError("SIZE")
                self.history = read_history(self.mode, end)
                if self.mode in ("partner", "follow", "button"):
                    offered = end.get("cameraTools", [])
                    self.session = end.get("session")
                    if self.session is not None and not re.fullmatch("[a-f0-9-]{36}", self.session):
                        raise ValueError("CONTROL")
                    if not isinstance(offered, list) or any(t not in CAMERA_TOOLS for t in offered):
                        raise ValueError("CONTROL")
                    self.tools = tuple(offered)
                    device = end.get("deviceTools", [])
                    if not isinstance(device, list) or any(t not in DEVICE_TOOLS for t in device):
                        raise ValueError("CONTROL")
                    self.device = tuple(device)
                    if "imageBytes" in end:
                        count = end["imageBytes"]
                        if not self.tools or type(count) is not int or not 0 < count <= 4 * 1024 * 1024:
                            raise ValueError("CONTROL")
                        self.image = await read_attachment(self.ws, count)
                        self.log(f"attached jpeg_bytes={count}")
                break
            if self.recording is not None:
                self.record_chunk(msg)
                vad.total += len(msg)//2
                continue
            if not 0 < len(msg) <= 1280 or len(msg) % 2 or vad.total > 16 * 20_000:
                raise ValueError("UPLINK")
            if not vad.total:
                self.log("first_pcm")
            x = np.frombuffer(msg, dtype="<i2").astype(np.float32) / 32768
            endpoint = vad.accept(x, follow=self.mode == "follow")
            if stream is not None:
                buffers.append(x)
                text = await asyncio.to_thread(self.speech.listen, stream, x)
                if text and text != partial:
                    partial = text
                    await send(self.ws, "asr.partial", text=question(text))
            # Display can prepend about 1.5 seconds of buffered audio, including
            # the wake phrase and a pause. Do not treat that as the question.
            enough = (self.mode in ("codex", "partner") and len(question(partial)) >= 2
                      and vad.total >= 4.2 * 16000 and vad.total - vad.quiet >= 2.1 * 16000
                      and vad.signal >= 0.32 * 16000)
            # 3P retains the mic through playback. Subsequent uploads start at speech onset
            # with no wake phrase. A short follow-up may finish before Zipformer emits text.
            if self.mode == "follow":
                enough = vad.signal >= 0.18 * 16000
            elif self.mode == "partner" and vad.total >= 5.6 * 16000 and vad.total - vad.quiet >= 2.1 * 16000:
                enough = True
            if endpoint and not stopping and (enough or vad.total >= 10 * 16000):
                self.log("endpoint")
                await send(self.ws, "input.stop")
                stopping = True
        if self.recording is not None:
            if not self.recording:
                raise ValueError("NO_SPEECH")
            trace = end.get("trace")
            trace = trace if isinstance(trace, str) and re.fullmatch("[0-9a-f]{8}", trace) else "unknown"
            self.log(f"button_submit trace={trace} " + self.capture_stats())
            await send(self.ws, "input.ack", bytes=len(self.recording))
            return ""
        self.log(f"input_end pcm_ms={vad.total//16} signal_ms={vad.signal//16}")
        await send(self.ws, "input.ack", bytes=vad.total * 2)
        if vad.total < 3200 or vad.signal < 960:
            raise ValueError("NO_SPEECH")
        if stream is None:
            return ""
        text = await asyncio.to_thread(self.speech.finalize, buffers, partial, self.mode == "follow")
        buffers.clear()
        await send(self.ws, "asr.final", text=text)
        self.log(f"asr_final chars={len(text)} history={len(self.history)}")
        if not text and self.mode in ("partner", "follow", "button"):
            raise ValueError("NO_SPEECH")
        return text

    async def watch(self):
        # Each binary camera chunk is scoped to a unique request, even after a timeout.
        image = None
        remaining = 0
        device_data = False
        async for msg in self.ws:
            if isinstance(msg, bytes):
                if (image is None or not self.photo_id or self.photo_result.is_set()
                        or msg[:32] != self.photo_id.encode() or not 0 < len(msg)-32 <= remaining):
                    raise ValueError("CONTROL")
                image.extend(msg[32:])
                remaining -= len(msg)-32
                if not remaining:
                    if device_data:
                        self.photo_reply = (status, json.loads(image))
                    else:
                        if not (image.startswith(b"\xff\xd8") and image.endswith(b"\xff\xd9")):
                            raise ValueError("CONTROL")
                        self.photo_reply = (status, bytes(image))
                    image = None
                    self.photo_result.set()
                continue
            data = json.loads(msg)
            if data.get("type") == "playback.started":
                self.frame.set()
                self.log("first_glasses_frame_confirmed_by_phone")
            elif (data.get("type") == "camera.result" and self.photo_id is not None
                  and data.get("id") == self.photo_id and not self.photo_result.is_set() and image is None):
                status = data.get("status")
                device_data = status in ("result", "device_error")
                count = data.get("jsonBytes" if device_data else "jpegBytes", 0)
                if type(count) is not int or count < 0 or count > 4 * 1024 * 1024:
                    raise ValueError("CONTROL")
                if count and (device_data or status in ("view", "preview")):
                    image, remaining = bytearray(), count
                elif not count and status in ("started", "disabled", "not_ready", "unconfirmed", "rejected", "no_image"):
                    self.photo_reply = (status, None)
                    self.photo_result.set()
                else:
                    raise ValueError("CONTROL")
            else:
                raise ValueError("CONTROL")

    async def camera(self, tool, **arguments):
        if self.mode not in ("partner", "follow", "button") or tool not in self.tools + self.device or self.photo_id is not None:
            return "rejected", None
        self.photo_id = secrets.token_hex(16)
        self.photo_result.clear()
        self.photo_reply = None
        self.log(f"{tool} requested")
        try:
            await send(self.ws, "camera.request", id=self.photo_id, tool=tool, arguments=arguments)
            try:
                await asyncio.wait_for(self.photo_result.wait(), 16)
            except TimeoutError:
                self.photo_reply = ("unconfirmed", None)
            status, jpeg = self.photo_reply
            size = len(jpeg) if isinstance(jpeg, bytes) else 0
            self.log(f"{tool} status={status} jpeg_bytes={size}")
            return self.photo_reply
        finally:
            self.photo_id = None
            self.photo_reply = None

    async def audio(self, raw):
        for offset in range(0, len(raw), 1920):
            chunk = raw[offset:offset+1920]
            if not self.sent:
                self.log("first_reply_pcm")
            await self.ws.send(chunk)
            self.sent += len(chunk)
            self.due = max(self.due, time.monotonic()-0.06) + len(chunk)/48000
            await asyncio.sleep(max(0, self.due-time.monotonic()))

    async def mock(self):
        await send(self.ws, "reply.start", text=FIRST + SECOND)
        await self.audio(self.speech.first)
        await asyncio.wait_for(self.frame.wait(), 3)
        # No tail PCM exists before the client has started forwarding the first phrase.
        await self.audio(bytes(48000))
        self.log("synthesize_second")
        await send(self.ws, "tail.start")
        task = asyncio.create_task(asyncio.to_thread(self.speech.speak, SECOND))
        try:
            while not task.done():
                await self.audio(bytes(1920))
            await self.audio(await task)
        finally:
            task.cancel()

    async def answer(self, text):
        phrases, clips = asyncio.Queue(), asyncio.Queue(maxsize=16)
        loop = asyncio.get_running_loop()
        cancelled = Event()

        async def generate():
            spoken = []
            def phrase(piece):
                spoken.append(piece)
                phrases.put_nowait(piece)
            try:
                if not text and self.recording is None:
                    self.answer_text = "没听清，请再说一遍。"
                    phrase(self.answer_text)
                    return
                options = {}
                if self.recording is not None:
                    options["pcm"] = self.recording
                if self.image:
                    options["image"] = self.image
                if self.tools or self.device:
                    options["cameras"] = {name: partial(self.camera, name) for name in self.tools + self.device}
                if self.session:
                    options["session"] = self.session
                self.log(f"codex_start model={MODEL}")
                self.answer_text = await self.speech.agent.ask(text, phrase, self.log, history=self.history, **options)
                self.log(f"codex_done chars={len(self.answer_text)}")
            except (RuntimeError, OSError, asyncio.TimeoutError):
                self.log("codex_error")
                if spoken:
                    self.answer_text = "".join(spoken)
                    return
                self.answer_text = "问答服务暂时没有响应。"
                phrase(self.answer_text)
            finally:
                phrases.put_nowait(None)

        def stream_voice(part):
            # Called on the model thread. Bound queued PCM to 16 codec frames.
            # A phone disconnect must release a blocked producer as well.
            emitted = False

            def emit(block):
                nonlocal emitted
                if cancelled.is_set():
                    raise InterruptedError
                pending = asyncio.run_coroutine_threadsafe(clips.put((part, block)), loop)
                while not cancelled.is_set():
                    try:
                        pending.result(timeout=0.1)
                        emitted = True
                        return
                    except TimeoutError:
                        continue
                pending.cancel()
                raise InterruptedError

            try:
                self.speech.voice.render(part, emit, cancelled)
            except InterruptedError:
                if not cancelled.is_set():
                    raise
            except Exception as exc:
                # Never repeat a half-played sentence in a different voice.
                if emitted or cancelled.is_set():
                    raise
                self.log("tts_fallback " + type(exc).__name__)
                emit(self.speech.speak(part))

        async def synthesize():
            first = True
            while (part := await phrases.get()) is not None:
                if not re.search(r"\w", part):
                    continue
                if first:
                    self.log("tts_start")
                elif self.speech.voice:
                    await clips.put((part, bytes(48 * 100)))
                first = False
                if self.speech.voice:
                    await asyncio.to_thread(stream_voice, part)
                else:
                    await clips.put((part, await asyncio.to_thread(self.speech.speak, part)))
            await clips.put(None)

        try:
            async with asyncio.TaskGroup() as workers:
                workers.create_task(generate())
                workers.create_task(synthesize())
                while (clip := await clips.get()) is not None:
                    part, pcm = clip
                    if not self.sent:
                        await send(self.ws, "reply.start", text=part)
                    await self.audio(pcm)
        finally:
            cancelled.set()
        if not self.sent:
            raise ValueError("NO_TEXT")

    async def run(self):
        try:
            query = await self.listen()
        except BaseException:
            if self.recording is not None:
                self.log("button_aborted " + self.capture_stats())
            raise
        watch = asyncio.create_task(self.watch())
        try:
            if self.mode == "mock":
                await self.mock()
            else:
                await self.answer(query)
            await send(self.ws, "turn.done", text=self.answer_text[:1000])  # UI summary only, all phrases are spoken
            self.log(f"done reply_ms={self.sent//48}")
            # Keep the socket alive until the phone has flushed the Opus encoder.
            with contextlib.suppress(asyncio.TimeoutError):
                await asyncio.wait_for(self.ws.wait_closed(), 4)
        finally:
            watch.cancel()
            with contextlib.suppress(asyncio.CancelledError, ConnectionClosed, ValueError):
                await watch


async def handle(ws, speech, key):
    task = closed = None
    try:
        mode = await asyncio.wait_for(handshake(ws, key), 4)
        if mode == "probe":
            await send(ws, "turn.ready")
            print("authenticated Wi-Fi check" if ws.transport.get_extra_info("ssl_object") else "authenticated USB check", flush=True)
            return
        turn = Turn(ws, speech, mode)
        task = asyncio.create_task(turn.run())
        closed = asyncio.create_task(ws.wait_closed())
        done, _ = await asyncio.wait((task, closed), timeout=None if mode == "button" else 240, return_when=asyncio.FIRST_COMPLETED)
        if not done:
            raise asyncio.TimeoutError
        if task in done:
            await task
        else:
            turn.log("disconnected")
    except ConnectionClosed:
        pass
    except Exception as exc:
        code = str(exc) if str(exc) in ("AUTH", "SIZE", "UPLINK", "NO_SPEECH", "CONTROL", "TTS", "NO_TEXT") else "SERVER"
        print(f"turn_error {code} {type(exc).__name__}", flush=True)
        with contextlib.suppress(ConnectionClosed):
            await send(ws, "turn.error", code=code)
    finally:
        for job in (closed, task):
            if job is not None and not job.done():
                job.cancel()
        await asyncio.gather(*(j for j in (closed, task) if j is not None), return_exceptions=True)


async def main():
    key = TOKEN.read_bytes().strip()
    if not re.fullmatch(b"[0-9a-f]{64}", key):
        raise ValueError("missing lab key")
    speech = Speech(live=True)
    speech.agent = VoiceAgent()
    try:
        await speech.agent.start()
    except (OSError, TimeoutError, RuntimeError):
        print("Codex warmup failed. Will retry on next voice request.", flush=True)
    async def handler(ws):
        await handle(ws, speech, key)

    opts = dict(max_size=4096, max_queue=32, compression=None, close_timeout=2, open_timeout=5)
    async with serve(handler, "127.0.0.1", PORT, **opts):
        print(f"ready 127.0.0.1:{PORT}", flush=True)
        wifi = bound = None
        try:
            while True:
                current = lan.address() if lan.CERT.exists() and lan.KEY.exists() else None
                if current != bound:
                    if wifi:
                        wifi.close()
                        await wifi.wait_closed()
                        wifi = bound = None
                    if current:
                        try:
                            wifi = await serve(handler, current, lan.PORT, ssl=lan.tls(), **opts)
                            bound = current
                            print(f"ready Wi-Fi {current}:{lan.PORT}", flush=True)
                        except OSError as exc:
                            print("Wi-Fi unavailable", type(exc).__name__, flush=True)
                await asyncio.sleep(10)
        finally:
            if wifi:
                wifi.close()
                await wifi.wait_closed()
            await speech.agent.close()


if __name__ == "__main__":
    logging.getLogger("websockets").setLevel(logging.CRITICAL)
    asyncio.run(main())
