import asyncio
import json
import unittest
import numpy as np
from server import Endpoint, Turn, handshake, read_history, read_attachment
from speech import question


class Stub:
    transport = type("Transport", (), {"get_extra_info": lambda self, key: None})()
    def __init__(self, frames):
        self.frames = iter(frames)
        self.sent = []

    async def send(self, item):
        self.sent.append(json.loads(item))

    async def recv(self):
        return next(self.frames)


class Tests(unittest.IsolatedAsyncioTestCase):
    async def test_stopped_mic_waits_for_explicit_send_or_cancel(self):
        # The glasses stopped after about a minute. A pause alone cannot authorize a Codex turn.
        frames = [bytes(1280)] * 1493 + [b"\x01\x00" * 3]
        audio = b"".join(frames)
        for discard in (True, False):
            pending, send = asyncio.Event(), asyncio.Event()

            class StoppedMic(Stub):
                async def recv(self):
                    frame = next(self.frames, None)
                    if frame is not None:
                        return frame
                    pending.set()
                    await send.wait()
                    return json.dumps(dict(type="input.end", bytes=len(audio)))

            ws = StoppedMic(frames)
            turn = Turn(ws, None, "button")
            task = asyncio.create_task(turn.listen())
            try:
                await asyncio.wait_for(pending.wait(), 3)
                self.assertFalse(task.done())
                self.assertEqual(turn.recording, audio)
                self.assertEqual([msg["type"] for msg in ws.sent], ["turn.ready"])
                if discard:
                    task.cancel()
                    with self.assertRaises(asyncio.CancelledError):
                        await task
                    self.assertEqual(len(ws.sent), 1)
                else:
                    send.set()
                    self.assertEqual(await asyncio.wait_for(task, 3), "")
                    self.assertEqual([msg["type"] for msg in ws.sent], ["turn.ready", "input.ack"])
                    self.assertEqual(ws.sent[-1]["bytes"], len(audio))
            finally:
                if not task.done():
                    task.cancel()
                    await asyncio.gather(task, return_exceptions=True)

    async def test_manual_button_keeps_silences_and_waits_for_stop(self):
        frames = [bytes(1280)]*550 + [bytes(range(256))*2]
        audio = b"".join(frames)
        end = json.dumps(dict(type="input.end", bytes=len(audio), deviceTools=["get_status"]))
        ws = Stub(frames+[end])
        turn = Turn(ws, None, "button")  # No ASR installed
        self.assertEqual(await turn.listen(), "")
        self.assertEqual(turn.recording, audio)
        self.assertEqual(turn.device, ("get_status",))
        self.assertEqual([d["type"] for d in ws.sent], ["turn.ready", "input.ack"])
        self.assertEqual(ws.sent[-1]["bytes"], len(audio))

    async def test_camera_receipt_and_jpeg_are_bound_to_one_request(self):
        class Channel(Stub):
            async def __aiter__(self):
                for msg in self.messages:
                    yield msg

        ws = Channel([])
        turn = Turn(ws, None, "partner")
        self.assertEqual(await turn.camera("take_photo"), ("rejected", None))
        turn.tools = ("take_photo", "look_at_view")
        jpeg = b"\xff\xd8abc\xff\xd9"
        for name, status in (("take_photo", "started"), ("look_at_view", "view"), ("take_photo", "preview")):
            task = asyncio.create_task(turn.camera(name))
            await asyncio.sleep(0)
            request = ws.sent[-1]
            self.assertEqual(request["type"], "camera.request")
            self.assertEqual(request["tool"], name)
            ws.messages = [json.dumps(dict(type="camera.result", id="wrong", status="started"))]
            with self.assertRaisesRegex(ValueError, "CONTROL"):
                await turn.watch()
            self.assertFalse(turn.photo_result.is_set())
            image = jpeg if status != "started" else None
            ws.messages = [json.dumps(dict(type="camera.result", id=request["id"], status=status,
                                           jpegBytes=len(image or b"")))]
            if image:
                ws.messages.extend([request["id"].encode()+jpeg[:2], request["id"].encode()+jpeg[2:]])
            await turn.watch()
            self.assertEqual(await task, (status, image))
        self.assertEqual(len({m["id"] for m in ws.sent}), 3)
        for mode in ("mock", "codex"):
            turn = Turn(ws, None, mode)
            turn.tools = ("take_photo",)
            self.assertEqual(await turn.camera("take_photo"), ("rejected", None))

    async def test_button_receives_chunked_device_data(self):
        class Channel(Stub):
            async def __aiter__(self):
                rid = self.sent[-1]["id"]
                encoded = json.dumps({"batteryPercent": 67}).encode()
                yield json.dumps(dict(type="camera.result", id=rid, status="result", jsonBytes=len(encoded)))
                yield rid.encode() + encoded[:5]
                yield rid.encode() + encoded[5:]

        ws = Channel([])
        turn = Turn(ws, None, "button")
        turn.device = ("get_status",)
        task = asyncio.create_task(turn.camera("get_status"))
        await asyncio.sleep(0)
        await turn.watch()
        self.assertEqual(await task, ("result", {"batteryPercent":67}))

    async def test_attachment_frames(self):
        jpeg = b"\xff\xd8abc\xff\xd9"
        self.assertEqual(await read_attachment(Stub([jpeg[:2], jpeg[2:]]), len(jpeg)), jpeg)
        for frame in (b"notjpeg", b"overflow", "", b""):
            with self.assertRaisesRegex(ValueError, "CONTROL"):
                await read_attachment(Stub([frame]), len(jpeg))

    def test_context_is_scoped_to_followups(self):
        data = {"history": [["二加三", "五"], ["再加六", "十一"]]}
        self.assertEqual(read_history("follow", data), data["history"])
        self.assertEqual(read_history("partner", {}), [])
        for mode in ("codex", "mock", "partner"):
            with self.assertRaises(ValueError):
                read_history(mode, data)
        for invalid in (None, [["a", "b"]] * 3, [[None, "b"]], [["a", ""]], [["a"*181, "b"]], ["ab"]):
            with self.assertRaises(ValueError):
                read_history("follow", {"history": invalid})

    async def test_short_followup(self):
        frames = [np.full(640, 2000, dtype="<i2").tobytes()]*20 + [bytes(1280)]*24
        speech = type("Speech", (), dict(recognizer=type("R", (), {"create_stream": object}),
                       listen=lambda self, *args: "", finalize=lambda self, *args: "再加六"))()
        for mode in ("follow", "partner"):
            ws = Stub(frames + [json.dumps(dict(type="input.end", bytes=1280*len(frames)))])
            self.assertEqual(await Turn(ws, speech, mode).listen(), "再加六")
            self.assertEqual("input.stop" in [s["type"] for s in ws.sent], mode == "follow")

    async def test_empty(self):
        ws = Stub(['{"type":"input.end","bytes":0}'])
        with self.assertRaisesRegex(ValueError, "NO_SPEECH"):
            await Turn(ws, None, "mock").listen()

    async def test_tail(self):
        frames = [np.full(640, 2000, dtype="<i2").tobytes()] * 7 + [bytes(230)]
        length = sum(map(len, frames))
        ws = Stub(frames + [json.dumps(dict(type="input.end", bytes=length))])
        await Turn(ws, None, "mock").listen()
        self.assertEqual(ws.sent[-1], dict(type="input.ack", bytes=length))

    async def test_wake_pause(self):
        # Include the wake word then a long pause, followed by the question.
        voiced = np.full(640, 2000, dtype="<i2").tobytes()
        frames = [voiced]*12 + [bytes(1280)]*75 + [voiced]*38 + [bytes(1280)]*35
        ws = Stub(frames + [json.dumps(dict(type="input.end", bytes=1280*len(frames)))])
        await Turn(ws, None, "mock").listen()
        self.assertEqual([s["type"] for s in ws.sent], ["turn.ready", "input.ack"])

    async def test_bad_size(self):
        for msg in (b"x", bytes(1282), '{"type":"input.end","bytes":2}'):
            with self.assertRaises(ValueError):
                await Turn(Stub([msg]), None, "mock").listen()

    async def test_unauthorized(self):
        ws = Stub(['{"type":"hello","nonce":"abcdefghijklmnop","mode":"mock"}',
                   '{"type":"turn.start","proof":"bad","inHz":16000,"outHz":24000}'])
        ws.request = type("Request", (), dict(path="/p1", headers={}))
        with self.assertRaisesRegex(ValueError, "AUTH"):
            await handshake(ws, b"test")

    def test_wake(self):
        self.assertEqual(question("Hey Meta，二加三等于多少"), "二加三等于多少")
        self.assertEqual(question("HEY META"), "")
        self.assertEqual(question("Hey Meter 北京的天气"), "北京的天气")
        self.assertEqual(question("请解释 Hey Meta 的意思"), "请解释 Hey Meta 的意思")
        self.assertEqual(question("Hey metal"), "Hey metal")


    def test_ambiguous_wake_variants(self):
        for prefix in ("可以埋他", "MAA", "嗨你呢", "黑麦糖"):
            for question_body in ("三十减十二等于多少", "为什么下雨", "请重复七三九"):
                self.assertEqual(question(prefix+question_body), question_body)
        for original in ("可以买他推荐的书吗", "MAA 软件好用吗", "三十减十二等于多少", "可以埋他吗", "黑麦糖是什么"):
            self.assertEqual(question(original), original)


if __name__ == "__main__":
    unittest.main()
