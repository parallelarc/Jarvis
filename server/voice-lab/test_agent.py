"""Exercise delta splitting and cancellation without contacting the model."""
import asyncio
import json
import unittest
from unittest.mock import AsyncMock
from agent import VoiceAgent, MODEL, camera_result


class AgentTests(unittest.IsolatedAsyncioTestCase):
    async def test_each_distinct_call_is_dispatched_once(self):
        def call(i, **params):
            data = dict(threadId="current", turnId="question", callId=str(i), tool="take_photo", arguments={})
            return dict(id=i, method="item/tool/call", params=data | params)
        started = dict(method="item/started", params=dict(threadId="current", turnId="question",
                       item=dict(id="pre", type="agentMessage", phase="commentary")))
        premature = dict(method="item/agentMessage/delta",
                         params=dict(threadId="current", turnId="question", itemId="pre", delta="我来试试。"))
        done = {"method": "turn/completed", "params": {"threadId": "current",
                "turn": {"id": "question", "status": "completed"}}}
        for status in ("started", "unconfirmed", "not_ready"):
            final = dict(method="item/agentMessage/delta", params=dict(threadId="current", turnId="question",
                         itemId="final", delta="听到了。"))
            agent = self.client([started, premature, call(1, threadId="old"), call(2, turnId="stale"),
                                 call(3, tool="record_video"), call(4, arguments={"count": 2}),
                                 call(5, namespace="another"), call(6), call(6), final, call(7), done])
            agent._write = AsyncMock()
            shutter = AsyncMock(return_value=(status, None))
            spoken = []
            answer = await agent.ask("给眼前的风景留个纪念吧", spoken.append, lambda _: None, cameras={"take_photo": shutter})
            self.assertEqual(answer, "听到了。")
            self.assertEqual(spoken, [answer])
            self.assertEqual(shutter.await_count, 2)
            replies = [a.args[0]["result"]["contentItems"][0]["text"] for a in agent._write.await_args_list]
            self.assertEqual([json.loads(x)["status"] for x in replies], ["rejected"] * 5 + [status, "rejected", status])
            tools = agent._call.await_args_list[0].args[1]["dynamicTools"]
            self.assertEqual([x["name"] for x in tools], ["take_photo"])

    async def test_button_sends_audio_without_transcript(self):
        import io, wave, base64
        agent = self.client([{"method": "item/agentMessage/delta", "params": {"threadId": "current",
                   "turnId": "question", "delta": "答"}},
                  {"method": "turn/completed", "params": {"threadId": "current",
                   "turn": {"id": "question", "status": "completed"}}}])
        pcm = bytes(range(256))*64
        await agent.ask("", lambda _:None, lambda _:None, pcm=pcm)
        inputs = agent._call.await_args_list[1].args[1]["input"]
        self.assertEqual([i["type"] for i in inputs], ["audio"])
        prefix, data = inputs[0]["url"].split(",")
        self.assertEqual(prefix, "data:audio/wav;base64")
        with wave.open(io.BytesIO(base64.b64decode(data)), "rb") as wav:
            self.assertEqual((wav.getframerate(),wav.getnchannels(),wav.getsampwidth()), (16000,1,2))
            self.assertEqual(wav.readframes(wav.getnframes()), pcm)

    async def test_attached_and_tool_images_use_the_same_data_url(self):
        events = [{"method": "item/agentMessage/delta", "params": {"threadId": "current",
                   "turnId": "question", "delta": "红" * 202}},
                  {"method": "turn/completed", "params": {"threadId": "current",
                   "turn": {"id": "question", "status": "completed"}}}]
        agent = self.client(events)
        spoken = []
        jpeg = b"\xff\xd8\xff\xd9"
        await agent.ask("颜色", spoken.append, lambda _: None, image=jpeg)
        inputs = agent._call.await_args_list[1].args[1]["input"]
        url = "data:image/jpeg;base64,/9j/2Q=="
        self.assertEqual(inputs, [dict(type="text", text="颜色"), dict(type="image", url=url)])
        self.assertEqual(camera_result("preview", jpeg)["contentItems"][1], dict(type="inputImage", imageUrl=url))
        self.assertEqual("".join(spoken), "红" * 202)

    async def test_progress_never_exposes_tool_data_or_other_turns(self):
        def event(kind, turn="question", method="item/started"):
            return dict(method=method, params=dict(threadId="current", turnId=turn,
                        item=dict(type=kind, id="item", command="private command", output="private output")))
        agent = self.client([
            event("commandExecution", "old"), event("reasoning"), event("fileChange"),
            event("fileChange", method="item/completed"), event("mcpToolCall"),
            dict(method="item/agentMessage/delta", params=dict(threadId="current", turnId="question",
                 itemId="final", delta="完成。")),
            dict(method="turn/completed", params=dict(threadId="current",
                 turn=dict(id="question", status="completed"))),
        ])
        progress = AsyncMock()
        reply = await agent.ask("查进度", lambda _: None, lambda _: None, progress=progress)
        self.assertEqual(reply, "完成。")
        self.assertEqual([call.args for call in progress.await_args_list], [("edit",), ("waiting",), ("tool",)])

    async def test_one_thread_per_wake(self):
        events = [{"method": "item/agentMessage/delta", "params": {"threadId": "current",
                   "turnId": "question", "delta": "回答"}},
                  {"method": "turn/completed", "params": {"threadId": "current",
                   "turn": {"id": "question", "status": "completed"}}}]
        agent = self.client(events*3)
        thread, turn = {"thread":{"id":"current"}}, {"turn":{"id":"question"}}
        agent._call.side_effect = [thread, turn, turn, {}, thread, turn]
        for key in ("first","first","second"):
            await agent.ask("提问", lambda _: None, lambda _: None, session=key)
        self.assertEqual([x.args[0] for x in agent._call.await_args_list],
            ["thread/start", "turn/start", "turn/start", "thread/unsubscribe", "thread/start", "turn/start"])
        agent._cancel_expiry()

    async def test_model_can_decline_with_full_history_and_tool_available(self):
        for text in ("不要拍照", "如何开启语音拍照", "上一句是什么"):
            agent = self.client([
                {"method": "item/agentMessage/delta", "params": {"threadId": "current",
                    "turnId": "question", "delta": "好。"}},
                {"method": "turn/completed", "params": {"threadId": "current",
                    "turn": {"id": "question", "status": "completed"}}},
            ])
            shutter = AsyncMock()
            await agent.ask(text, lambda _: None, lambda _: None, history=[["拍照", "好"]], cameras={"take_photo": shutter})
            self.assertIn("dynamicTools", agent._call.await_args_list[0].args[1])
            prompt = agent._call.await_args_list[1].args[1]["input"][0]["text"]
            self.assertIn(text, prompt)
            self.assertIn("拍照", prompt)
            shutter.assert_not_awaited()

    def client(self, events):
        agent = VoiceAgent()
        agent.work = "/tmp"
        agent.start = AsyncMock()
        agent.close = AsyncMock()
        agent._call = AsyncMock(side_effect=[{"thread": {"id": "current"}},
                                             {"turn": {"id": "question"}}, {}])
        agent._read = AsyncMock(side_effect=events)
        return agent

    async def test_first_phrase_and_stale_deltas(self):
        def part(text, thread="current", turn="question"):
            return {"method": "item/agentMessage/delta",
                    "params": {"threadId": thread, "turnId": turn, "delta": text}}
        agent = self.client([
            part("忽略。", thread="earlier"), part("忽略。", turn="other"),
            part("这一句"), part("已结束。第二句"), part("还在生成"),
            {"method": "turn/completed", "params": {"threadId": "current",
                "turn": {"id": "question", "status": "completed"}}},
        ])
        received = []
        text = await agent.ask("测试", lambda p: received.append((agent._read.await_count, p)), lambda _: None)
        self.assertEqual(received, [(4, "这一句已结束。"), (6, "第二句还在生成")])
        self.assertEqual(text, "这一句已结束。第二句还在生成")
        self.assertTrue(agent._call.await_args_list[0].args[1]["ephemeral"])
        self.assertNotIn("dynamicTools", agent._call.await_args_list[0].args[1])
        self.assertEqual(agent._call.await_args.args[0], "thread/unsubscribe")

    async def test_cancel_cleans_up(self):
        agent = self.client([asyncio.CancelledError()])
        with self.assertRaises(asyncio.CancelledError):
            await agent.ask("测试", self.fail, lambda _: None)
        agent.close.assert_awaited_once()

    async def test_followup_context_is_only_in_this_user_input(self):
        history = [["十二加七", "十九"]]
        for previous in (history, []):
            agent = self.client([
                {"method": "item/agentMessage/delta", "params": {"threadId": "current",
                    "turnId": "question", "delta": "好。"}},
                {"method": "turn/completed", "params": {"threadId": "current",
                    "turn": {"id": "question", "status": "completed"}}},
            ])
            await agent.ask("再加五", lambda _: None, lambda _: None, history=previous)
            setup, turn, _ = agent._call.await_args_list
            self.assertEqual(setup.args[1]["model"], MODEL)
            self.assertEqual(turn.args[1]["effort"], "medium")
            self.assertNotIn("十九", setup.args[1]["developerInstructions"])
            prompt = turn.args[1]["input"][0]["text"]
            self.assertIn("再加五", prompt)
            self.assertEqual("十九" in prompt, bool(previous))


if __name__ == "__main__":
    unittest.main()
