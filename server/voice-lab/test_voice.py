"""Offline tests for the 3P phrase, streaming, and cancellation paths."""
import asyncio
import json
from threading import Event, Lock
from types import ModuleType, SimpleNamespace
import unittest
from unittest.mock import AsyncMock, patch

import numpy as np
from agent import phrase_boundary
from server import Turn, Endpoint
from speech import question, Speech, pad_follow
from qwen_voice import QwenVoice


class VoiceTests(unittest.TestCase):
    def test_follow_context_does_not_append_silence_twice(self):
        audio = np.ones(1600, dtype=np.float32)
        padded = pad_follow(audio)
        self.assertEqual(len(padded), 3200+1600+10240)
        np.testing.assert_array_equal(padded[3200:-10240], audio)
        self.assertIs(pad_follow(padded), padded)

    def test_qwen_output_does_not_change_agent_words(self):
        call = {}
        def generate(**options):
            call.update(options)
            yield SimpleNamespace(audio=np.full(7680, .1), sample_rate=24000)
        voice = object.__new__(QwenVoice)
        voice.model = SimpleNamespace(generate=generate)
        blocks = []
        with patch.dict("sys.modules", {"mlx": ModuleType("mlx"),
                                      "mlx.core": SimpleNamespace(random=SimpleNamespace(seed=lambda _: None))}):
            voice._render("二十点五。", blocks.append, Event())
        self.assertEqual(call["text"], "二十点五。")
        self.assertNotIn("二十点五", call["instruct"])
        self.assertEqual(sum(map(len, blocks)), 7680*2)

    def test_qwen_silence_with_no_words_can_fall_back(self):
        def chunk(x):
            return SimpleNamespace(audio=x, sample_rate=24000)
        silent, active = chunk(np.zeros(7680)), chunk(np.full(7680, .12))
        blocks = []
        with self.assertRaises(ValueError):
            QwenVoice._send([silent], blocks.append, Event())
        self.assertEqual(blocks, [])
        QwenVoice._send([silent, active, silent, silent, active], blocks.append, Event())
        self.assertEqual(sum(map(len, blocks)), (1+8+6+8)*1920)

    def test_short_sentence_does_not_restart_at_comma_or_list(self):
        for text in ("四十一除以二，等于二十点五。", "今天带上钥匙、耳机、充电器就行。"):
            self.assertFalse(any(phrase_boundary(text[:n]) for n in range(1, len(text))))
            self.assertEqual(phrase_boundary(text), len(text))
        self.assertEqual(phrase_boundary("一"*15+"，"), 16)
        self.assertEqual(phrase_boundary("一"*10+"，"+"二"*29), 11)
        self.assertEqual(phrase_boundary("一"*16+"123,"), 0)

    def test_wake_prefix_is_context_limited(self):
        self.assertEqual(question("黑麦他二十三加十八等于多少"), "二十三加十八等于多少")
        self.assertEqual(question("黑麦他很好吃"), "黑麦他很好吃")
        self.assertEqual(question("嘿 MA头为什么天空是蓝色的"), "为什么天空是蓝色的")
        self.assertEqual(question("再除以二呢"), "再除以二呢")
        self.assertEqual(question("再加我"), "再加我")

    def test_only_followups_use_shorter_pause(self):
        for follow in (True,False):
            vad = Endpoint()
            for frame in [np.ones(640)]*10+[np.zeros(640)]*15:
                self.assertFalse(vad.accept(frame, follow))
            self.assertEqual(vad.accept(np.zeros(640), follow), follow)

    def test_followup_recognizer_selection(self):
        def fake(text):
            return SimpleNamespace(create_stream=lambda: SimpleNamespace(accept_waveform=lambda *args:None,
                                   result=SimpleNamespace(text=text)), decode_stream=lambda stream:None)
        s = SimpleNamespace(final_recognizer=fake("首问"), follow_recognizer=fake("追问"), lock=Lock())
        for follow in (True, False):
            self.assertEqual(Speech.finalize(s,[np.zeros(16)],"",follow), "追问" if follow else "首问")


class StreamTests(unittest.IsolatedAsyncioTestCase):
    def turn(self, render):
        async def ask(text, phrase, log, history):
            phrase("答案是四十一。")
            return "答案是四十一。"
        self.fallback = []
        def melo(text):
            self.fallback.append(text)
            return bytes(48)
        speech = SimpleNamespace(voice=SimpleNamespace(render=render), agent=SimpleNamespace(ask=ask), speak=melo)
        return Turn(SimpleNamespace(send=AsyncMock()), speech, "follow")

    async def test_first_frame_before_generation_finishes(self):
        received = Event()
        def render(text, emit, cancelled):
            emit(bytes(3840))
            self.assertTrue(received.wait(2))
            emit(bytes(3840))
        turn = self.turn(render)
        async def send(msg):
            if isinstance(msg, bytes):
                self.assertLessEqual(len(msg),1920)
                received.set()
        turn.ws.send.side_effect = send
        await asyncio.wait_for(turn.answer("测试"), 3)
        self.assertEqual(turn.sent, 7680)
        self.assertEqual(json.loads(turn.ws.send.await_args_list[0].args[0])["type"], "reply.start")
        self.assertFalse(self.fallback)

    async def test_opted_in_captions_follow_pcm_boundaries_including_silent_gap(self):
        def render(text, emit, cancelled):
            emit(bytes(1920))
            emit(bytes(960))

        async def ask(text, phrase, log, history, progress=None):
            if progress is not None:
                await progress("command")
            phrase("第一句。")
            phrase("第一句。")
            phrase("结束。")
            return "第一句。第一句。结束。"

        for enabled in (False, True):
            turn = self.turn(render)
            turn.feedback = enabled
            turn.speech.agent.ask = ask
            await turn.answer("测试")
            cursor = 0
            captions, stages = [], []
            for call in turn.ws.send.await_args_list:
                item = call.args[0]
                if isinstance(item, bytes):
                    cursor += len(item)
                    continue
                msg = json.loads(item)
                if msg["type"] == "reply.progress":
                    stages.append(msg["stage"])
                    continue
                if msg["type"] == "reply.phrase":
                    self.assertEqual(msg["offsetBytes"], cursor)
                    self.assertEqual(msg["index"], len(captions) + 1)
                captions.append((cursor, msg["text"]))
            self.assertEqual(stages, ["command"] if enabled else [])
            self.assertEqual(captions, [(0, "第一句。"), (7680, "第一句。"), (15360, "结束。")]
                             if enabled else [(0, "第一句。")])
            self.assertEqual(cursor, 3 * 2880 + 2 * 4800)

    async def test_interrupted_answer_ends_with_an_explicit_spoken_notice(self):
        for partial in (False, True):
            async def ask(text, phrase, log, history):
                if partial:
                    phrase("收到。")
                raise RuntimeError("not for the display")
            turn = self.turn(lambda text, emit, cancelled: emit(bytes(1920)))
            turn.speech.agent.ask = ask
            await turn.answer("测试")
            self.assertEqual(turn.reply_error, "INCOMPLETE" if partial else "UNAVAILABLE")
            self.assertIn("中断" if partial else "暂时没有响应", turn.answer_text)
            self.assertNotIn("not for the display", turn.answer_text)

    async def test_stop_while_queue_is_full(self):
        finished = Event()
        def render(text, emit, cancelled):
            try:
                for _ in range(1000):
                    emit(bytes(3840))
            finally:
                finished.set()
        turn = self.turn(render)
        blocked = asyncio.Event()
        async def send(msg):
            blocked.set()
            await asyncio.Event().wait()
        turn.ws.send.side_effect = send
        task = asyncio.create_task(turn.answer("测试"))
        await asyncio.wait_for(blocked.wait(), 2)
        await asyncio.sleep(.05)
        task.cancel()
        with self.assertRaises(asyncio.CancelledError):
            await task
        self.assertTrue(await asyncio.to_thread(finished.wait, 2))
        self.assertFalse(self.fallback)

    async def test_fallback_only_before_first_frame(self):
        def render(text, emit, cancelled):
            raise RuntimeError("no audio")
        turn = self.turn(render)
        await turn.answer("测试")
        self.assertEqual(len(self.fallback), 1)

        def partial(text, emit, cancelled):
            emit(bytes(48))
            raise RuntimeError("already playing")
        turn = self.turn(partial)
        with self.assertRaises(ExceptionGroup):
            await turn.answer("测试")
        self.assertFalse(self.fallback)


class ManualWarmupTest(unittest.TestCase):
    def test_only_one_prewarm_on_demand_after_idle(self):
        from unittest.mock import Mock
        from time import monotonic
        from qwen_voice import QwenVoice
        engine = QwenVoice.__new__(QwenVoice)
        engine.worker = Mock()
        engine.last_use = monotonic()
        self.assertFalse(engine.warm_after_idle())
        engine.last_use -= 200
        self.assertTrue(engine.warm_after_idle())
        self.assertFalse(engine.warm_after_idle())
        engine.worker.submit.assert_called_once()
