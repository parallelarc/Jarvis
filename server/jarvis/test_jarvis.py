"""Unit and integration tests for Jarvis Hub (jarvisd, speech segmentation, Watch toggle, Android WS bridge, and Codex RPC)."""
from __future__ import annotations

import base64
import json
import unittest

import numpy as np
from starlette.testclient import TestClient

from codex_hub import resolve_jarvis_version, strip_system_context_notes
from jarvisd import (
    PHOTO_CACHE_DIR,
    JarvisHubState,
    classify_fast_hardware_command,
    create_app,
    image_min_side,
    needs_hd_photo_detail,
    needs_latest_photo_attach,
    needs_visual_precapture,
)
from speech_engine import (
    SpeechEngine,
    clean_for_tts,
    format_hud_page,
    is_genuine_barge_in,
    is_voice_cancel_phrase,
    paginate_for_hud,
    phrase_boundary,
    strip_wake_prefix,
    summarize_for_hud,
)


class _DummyOnlineRecognizer:
    def create_stream(self) -> object:
        return object()


class FakeSpeechEngine(SpeechEngine):
    def __init__(self) -> None:
        super().__init__(load_models=False)
        self.online = _DummyOnlineRecognizer()  # type: ignore[assignment]
        self.partial_text = "看看前端会话测试跑完没有"
        self.final_text = "看看前端会话测试跑完没有。"
        self.synthesized: list[str] = []

    def decode_online(self, stream, samples, *, finish=False) -> str:
        return self.partial_text

    def transcribe_offline(self, samples: np.ndarray) -> str:
        return self.final_text

    def synthesize_stream(self, text: str, emit_pcm24k, cancelled, *, voice_id: str | None = None) -> None:
        self.synthesized.append(text)
        if not cancelled.is_set():
            emit_pcm24k(b"\x10\x00" * 480)


class FakeCodexConn:
    async def close(self) -> None:
        pass


class FakeCodexHub:
    def __init__(self) -> None:
        self.conn = FakeCodexConn()
        self.master_thread_id = "thread-jarvis-master-01"
        self.master_name = "Jarvis · 眼镜主控"
        self.master_cwd = "/Users/rjv/Projects"
        self.active_turn_id: str | None = None
        self.asked: list[str] = []
        self.asked_images: list[list[str]] = []
        self.steered_images: list[tuple[str, list[str]]] = []
        self.recorded_turns: list[dict] = []

    async def read_master_history(self, limit: int = 80) -> dict:
        from pathlib import Path

        turns = []
        for idx, rec in enumerate(self.recorded_turns[-limit:]):
            clean_q, had_note = strip_system_context_notes(rec["text"])
            imgs = [{"filename": Path(p).name, "exists": Path(p).is_file()} for p in rec["images"] if Path(p).name]
            turns.append(
                {
                    "turnId": f"t-{idx + 1}",
                    "status": "completed",
                    "question": clean_q,
                    "answer": rec["answer"],
                    "images": imgs,
                    "tools": ["glasses_status"],
                    "hasVisualContext": bool(imgs) or had_note,
                }
            )
        return {
            "thread": await self.ensure_master_thread(),
            "totalTurns": len(self.recorded_turns),
            "turns": turns,
        }

    async def ensure_master_thread(self) -> dict:
        return {"thread_id": self.master_thread_id, "name": self.master_name, "cwd": self.master_cwd}

    async def bind_master_thread(self, thread_id: str) -> dict:
        self.master_thread_id = thread_id
        return {"thread_id": self.master_thread_id, "name": self.master_name, "cwd": self.master_cwd}

    async def interrupt_master(self) -> bool:
        return True

    async def steer_master_images(self, note: str, image_paths: list[str]) -> bool:
        if not self.active_turn_id:
            return False
        self.steered_images.append((note, list(image_paths)))
        return True

    async def ask_master(
        self,
        text: str,
        *,
        local_image_path=None,
        local_image_paths=None,
        on_delta=None,
        on_activity=None,
    ) -> str:
        self.asked.append(text)
        imgs: list[str] = []
        for p in local_image_paths or []:
            if p and p not in imgs:
                imgs.append(p)
        if local_image_path and local_image_path not in imgs:
            imgs.append(local_image_path)
        self.asked_images.append(imgs)
        if on_activity:
            await on_activity("正在调用工具")
        reply = "前端会话的单测已经全部通过。没有发现报错。"
        if on_delta:
            for ch in ("前端会话的单测已经全部通过。", "没有发现报错。"):
                await on_delta(ch)
        self.recorded_turns.append({"text": text, "images": imgs, "answer": reply})
        return reply


class JarvisHubTests(unittest.TestCase):
    def test_phrase_boundary_and_hud_summary(self) -> None:
        self.assertEqual(phrase_boundary("已经跑通了。下一句"), 6)
        self.assertEqual(phrase_boundary("短句"), 0)
        hud = summarize_for_hud("# 结果\n1. 前端测试全部通过\n2. 蓝牙长录音已自动续流\n3. 桌面会话已同步\n4. 额外补充")
        lines = hud.splitlines()
        self.assertLessEqual(len(lines), 3)
        self.assertIn("前端测试", hud)

    def test_multi_segment_speech_session(self) -> None:
        engine = FakeSpeechEngine()
        turn = engine.new_turn()
        pcm = (np.ones(1600, dtype="<i2") * 500).tobytes()
        turn.accept_pcm16(pcm)
        turn.flush_segment()
        engine.final_text = "顺便把最新构建安装到手机。"
        turn.accept_pcm16(pcm)
        full = turn.finalize()
        self.assertEqual(full, "看看前端会话测试跑完没有。顺便把最新构建安装到手机。")

    def test_auth_watch_toggle_and_persistent_android_bridge(self) -> None:
        speech = FakeSpeechEngine()
        codex = FakeCodexHub()
        state = JarvisHubState(token="test-secret-token-1234567890", speech=speech, codex=codex)
        app = create_app(state)
        headers = {"Authorization": "Bearer test-secret-token-1234567890"}

        with TestClient(app) as client:
            # Unauthorized rejected
            self.assertEqual(client.get("/api/v1/status").status_code, 401)
            # Phone offline initially
            r0 = client.post("/api/v1/talk/toggle", headers=headers).json()
            self.assertFalse(r0["ok"])
            self.assertEqual(r0["error"], "PHONE_OFFLINE")

            with client.websocket_connect("/ws/bridge?token=test-secret-token-1234567890") as ws:
                welcome = ws.receive_json()
                self.assertEqual(welcome["type"], "bridge.welcome")
                ws.send_json(
                    {
                        "type": "device.state",
                        "glassesConnected": True,
                        "battery": 88,
                        "caseBattery": 95,
                        "model": "Meta Ray-Ban Display",
                        "firmware": "131.0.0.187.270",
                    }
                )
                st = client.get("/api/v1/status", headers=headers).json()
                self.assertTrue(st["device"]["glassesConnected"])
                self.assertEqual(st["device"]["battery"], 88)

                # Simulate Android home/notification button toggle -> mic.start -> 60s rollover -> submit
                ws.send_json({"type": "button.toggle", "source": "glasses"})
                cmd = ws.receive_json()
                self.assertEqual(cmd["type"], "mic.start")
                turn_id = cmd["turnId"]
                ws.send_json({"type": "mic.started", "turnId": turn_id, "source": "glasses"})

                # Receive initial HUD & state sync
                seen_types = set()
                for _ in range(2):
                    m = ws.receive_json()
                    seen_types.add(m["type"])
                self.assertIn("hud.show", seen_types)

                # Stream audio + simulate a 60-second firmware rollover mid-speech
                ws.send_bytes((np.ones(1600, dtype="<i2") * 600).tobytes())
                ws.send_json({"type": "mic.rollover", "segment": 1})
                ws.send_bytes((np.ones(1600, dtype="<i2") * 600).tobytes())

                # Watch second double-pinch stops recording & dispatches to Master Codex Thread
                stop_res = client.post("/api/v1/talk/toggle", headers=headers).json()
                self.assertEqual(stop_res["phase"], "thinking")

                # Drain messages until state.sync returns idle after TTS playback
                got_tts_bytes = False
                got_summary = False
                for _ in range(20):
                    raw = ws.receive()
                    if raw.get("bytes"):
                        got_tts_bytes = True
                        continue
                    msg = json.loads(raw["text"])
                    if msg["type"] == "turn.summary":
                        got_summary = True
                        self.assertIn("前端会话的单测已经全部通过", msg["answer"])
                    if msg["type"] == "state.sync" and msg["state"]["phase"] == "idle":
                        break

                self.assertTrue(got_tts_bytes)
                self.assertTrue(got_summary)
                self.assertEqual(len(codex.asked), 1)
                self.assertGreaterEqual(len(speech.synthesized), 1)

    def test_camera_hd_photo_rpc(self) -> None:
        state = JarvisHubState(
            token="test-secret-token-1234567890",
            speech=FakeSpeechEngine(),
            codex=FakeCodexHub(),
        )
        app = create_app(state)
        headers = {"Authorization": "Bearer test-secret-token-1234567890"}
        fake_jpeg = b"\xff\xd8\xff\xe0FAKEJPEG\xff\xd9"

        import threading

        with TestClient(app) as client:
            with client.websocket_connect("/ws/bridge?token=test-secret-token-1234567890") as ws:
                ws.receive_json()  # welcome

                def responder() -> None:
                    req = ws.receive_json()
                    if req["type"] == "camera.fetch_hd":
                        ws.send_json(
                            {
                                "type": "camera.result",
                                "requestId": req["requestId"],
                                "ok": True,
                                "captureId": "cap-001",
                                "isHd": True,
                                "width": 3024,
                                "height": 4032,
                                "jpegBase64": base64.b64encode(fake_jpeg).decode("ascii"),
                            }
                        )

                t = threading.Thread(target=responder, daemon=True)
                t.start()
                res = client.post(
                    "/internal/glasses/camera",
                    headers=headers,
                    json={"action": "fetch_hd", "captureId": "latest"},
                ).json()
                t.join(timeout=3)
                self.assertTrue(res["ok"])
                self.assertTrue(res["isHd"])
                self.assertEqual(res["width"], 3024)
                self.assertIn("savedPath", res)

    def test_mcp_photo_tools_serialize_text_and_image_content(self) -> None:
        import asyncio
        from unittest.mock import patch

        import httpx
        import mcp_glasses

        fake_jpeg = b"\xff\xd8\xff\xe0FAKEJPEG\xff\xd9"
        fake_b64 = base64.b64encode(fake_jpeg).decode("ascii")

        def handler(request: httpx.Request) -> httpx.Response:
            payload = json.loads(request.content.decode("utf-8"))
            return httpx.Response(
                200,
                json={
                    "ok": True,
                    "captureId": "live-1798000000",
                    "captureMode": "bluetooth_live_heic",
                    "isHd": payload.get("action") == "fetch_hd" or bool(payload.get("highRes")),
                    "width": 1200,
                    "height": 1600,
                    "jpegBase64": fake_b64,
                },
            )

        transport = httpx.MockTransport(handler)
        orig_async_client = httpx.AsyncClient

        def fake_client(*args, **kwargs):
            kwargs["transport"] = transport
            return orig_async_client(*args, **kwargs)

        async def run_calls() -> None:
            with patch("mcp_glasses._headers", return_value={"Authorization": "Bearer test"}), patch(
                "mcp_glasses.httpx.AsyncClient", side_effect=fake_client
            ):
                snap_res = await mcp_glasses.mcp.call_tool("glasses_take_photo", {"high_res": False})
                hd_res = await mcp_glasses.mcp.call_tool("glasses_get_hd_photo", {"capture_id": "latest"})
                for result in (snap_res, hd_res):
                    # mcp 2.x call_tool returns list[ContentBlock] or CallToolResult depending on structured output
                    blocks = result.content if hasattr(result, "content") else list(result)
                    if hasattr(result, "isError"):
                        self.assertFalse(result.isError)
                    self.assertEqual(len(blocks), 2)
                    self.assertEqual(blocks[0].type, "text")
                    self.assertIn("bluetooth_live_heic", blocks[0].text)
                    self.assertEqual(blocks[1].type, "image")
                    self.assertEqual(blocks[1].mime_type, "image/jpeg")
                    self.assertEqual(blocks[1].data, fake_b64)
                    if hasattr(result, "model_dump"):
                        wire = result.model_dump(by_alias=True)
                        self.assertEqual(wire["content"][1]["mimeType"], "image/jpeg")

        asyncio.run(run_calls())

    def test_fast_hardware_command_and_visual_precapture_routing(self) -> None:
        self.assertEqual(classify_fast_hardware_command("帮我拍张照吧！"), "photo")
        self.assertEqual(classify_fast_hardware_command("贾维斯，拍一张照片"), "photo")
        self.assertEqual(classify_fast_hardware_command("开始录视频"), "video_start")
        self.assertEqual(classify_fast_hardware_command("停止录像吧"), "video_stop")
        self.assertEqual(classify_fast_hardware_command("看看眼镜电量"), "battery")
        self.assertEqual(classify_fast_hardware_command("帮我声音大一点"), "volume_up")
        self.assertEqual(classify_fast_hardware_command("调小音量"), "volume_down")
        self.assertEqual(classify_fast_hardware_command("开启勿扰模式"), "dnd_on")
        self.assertEqual(classify_fast_hardware_command("暂停音乐"), "media_pause")
        self.assertEqual(classify_fast_hardware_command("下一首"), "media_next")
        self.assertEqual(classify_fast_hardware_command("关闭提词器"), "hud_close")
        self.assertTrue(needs_hd_photo_detail("看看刚才拍的照片上面写的小字是什么"))
        self.assertTrue(needs_hd_photo_detail("读一下屏幕上的报错代码"))
        self.assertFalse(needs_hd_photo_detail("看看刚才拍的照片里有什么物体"))
        # Must NOT misclassify complex or visual-question utterances as pure shutter
        self.assertIsNone(classify_fast_hardware_command("帮我拍张照看看前面有什么"))
        self.assertIsNone(classify_fast_hardware_command("看看前端会话测试跑完没有"))

        # Visual pre-capture triggers on live camera questions, NOT on past photos or coding sessions
        self.assertTrue(needs_visual_precapture("帮我拍张照看看前面有什么"))
        self.assertTrue(needs_visual_precapture("看看我面前有什么东西"))
        self.assertTrue(needs_visual_precapture("帮我读一下屏幕上的报错"))
        self.assertFalse(needs_visual_precapture("帮我拍张照吧"))
        self.assertFalse(needs_visual_precapture("看看前端会话测试跑完没有"))
        self.assertFalse(needs_visual_precapture("我刚才已经拍了一张你去看看那张照片里有什么"))

        # Latest-photo 0ms attach triggers on button/gallery references
        self.assertTrue(needs_latest_photo_attach("我刚才已经拍了一张你去看看那张照片里有什么"))
        self.assertTrue(needs_latest_photo_attach("看看我刚拍的照片"))
        self.assertTrue(needs_latest_photo_attach("读一下手机里最近那张图"))
        self.assertFalse(needs_latest_photo_attach("帮我拍张照吧"))
        self.assertFalse(needs_latest_photo_attach("看看前端会话测试跑完没有"))

    def test_bluetooth_preview_push_and_zero_wait_latest_photo(self) -> None:
        state = JarvisHubState(
            token="test-secret-token-1234567890",
            speech=FakeSpeechEngine(),
            codex=FakeCodexHub(),
        )
        app = create_app(state)
        headers = {"Authorization": "Bearer test-secret-token-1234567890"}
        fake_jpeg = b"\xff\xd8\xff\xe0BUTTON_PREVIEW\xff\xd9"

        with TestClient(app) as client:
            with client.websocket_connect("/ws/bridge?token=test-secret-token-1234567890") as ws:
                ws.receive_json()
                ws.send_json(
                    {
                        "type": "camera.preview_pushed",
                        "captureId": "btn-cap-99",
                        "takenAt": 1798033999000,
                        "width": 1080,
                        "height": 1440,
                        "jpegBase64": base64.b64encode(fake_jpeg).decode("ascii"),
                    }
                )
                # Poll briefly until ws loop ingests camera.preview_pushed
                import time

                for _ in range(20):
                    if state.latest_pushed_photo is not None:
                        break
                    time.sleep(0.02)
                self.assertIsNotNone(state.latest_pushed_photo)

                res = client.post(
                    "/internal/glasses/camera",
                    headers=headers,
                    json={"action": "latest_phone", "highRes": False},
                ).json()
                self.assertTrue(res["ok"])
                self.assertEqual(res["captureId"], "btn-cap-99")
                self.assertEqual(res["captureMode"], "glasses_button_cached")

    def test_glasses_band_and_phone_control_rpc_and_mcp_tools(self) -> None:
        import asyncio
        import threading
        from unittest.mock import patch

        import httpx
        import mcp_glasses
        import mcp_phone
        import register_mcp

        # Verify tool catalogs match actual MCPServer registered tools
        glasses_registered = {t.name for t in asyncio.run(mcp_glasses.mcp.list_tools())}
        phone_registered = {t.name for t in asyncio.run(mcp_phone.mcp.list_tools())}
        self.assertEqual(set(register_mcp.GLASSES_TOOLS), glasses_registered)
        self.assertEqual(set(register_mcp.PHONE_TOOLS), phone_registered)

        state = JarvisHubState(
            token="test-secret-token-1234567890",
            speech=FakeSpeechEngine(),
            codex=FakeCodexHub(),
        )
        app = create_app(state)
        headers = {"Authorization": "Bearer test-secret-token-1234567890"}

        with TestClient(app) as client:
            with client.websocket_connect("/ws/bridge?token=test-secret-token-1234567890") as ws:
                ws.receive_json()

                def responder() -> None:
                    for _ in range(5):
                        req = ws.receive_json()
                        payload = {
                            "type": "rpc.result",
                            "requestId": req["requestId"],
                            "ok": True,
                            "echoType": req["type"],
                            "echoAction": req.get("action"),
                        }
                        if req["type"] == "band.control" and req.get("action") == "take_photo":
                            payload["captureId"] = "band-native-01"
                            payload["captureMode"] = "band_keycode_capture_photo"
                            payload["jpegBase64"] = base64.b64encode(b"\xff\xd8\xff\xd9").decode("ascii")
                        ws.send_json(payload)

                t = threading.Thread(target=responder, daemon=True)
                t.start()
                r1 = client.post("/internal/glasses/control", headers=headers, json={"action": "volume_set", "percent": 65}).json()
                r2 = client.post("/internal/glasses/band", headers=headers, json={"action": "gesture", "gesture": "select"}).json()
                r3 = client.post("/internal/phone/control", headers=headers, json={"action": "location"}).json()
                r4 = client.post("/internal/glasses/band", headers=headers, json={"action": "open_camera"}).json()
                r5 = client.post("/internal/glasses/band", headers=headers, json={"action": "take_photo"}).json()
                t.join(timeout=3)
                self.assertEqual((r1["ok"], r1["echoType"], r1["echoAction"]), (True, "glasses.control", "volume_set"))
                self.assertEqual((r2["ok"], r2["echoType"], r2["echoAction"]), (True, "band.control", "gesture"))
                self.assertEqual((r3["ok"], r3["echoType"], r3["echoAction"]), (True, "phone.control", "location"))
                self.assertEqual((r4["ok"], r4["echoType"], r4["echoAction"]), (True, "band.control", "open_camera"))
                self.assertEqual(r5["captureMode"], "band_keycode_capture_photo")
                self.assertTrue(r5.get("savedPath", "").endswith("_band_preview.jpg"))

        # Test mcp_phone tool execution over MockTransport
        def mock_phone_handler(request: httpx.Request) -> httpx.Response:
            body = json.loads(request.content.decode("utf-8"))
            return httpx.Response(200, json={"ok": True, "action": body["action"], "latitude": 31.2304, "longitude": 121.4737})

        transport = httpx.MockTransport(mock_phone_handler)
        orig_client = httpx.AsyncClient

        def fake_client(*args, **kwargs):
            kwargs["transport"] = transport
            return orig_client(*args, **kwargs)

        async def call_phone_tool() -> None:
            with patch("mcp_phone._headers", return_value={"Authorization": "Bearer test"}), patch(
                "mcp_phone.httpx.AsyncClient", side_effect=fake_client
            ):
                loc = await mcp_phone.mcp.call_tool("phone_location", {})
                blocks = loc.content if hasattr(loc, "content") else list(loc)
                self.assertIn("31.2304", blocks[0].text)

        asyncio.run(call_phone_tool())

    def test_async_visual_context_queue_and_video_clip_mcp(self) -> None:
        import asyncio
        import time
        from unittest.mock import patch

        import httpx
        import mcp_glasses

        speech = FakeSpeechEngine()
        speech.final_text = "对比一下这几帧画面里有什么变化。"
        codex = FakeCodexHub()
        state = JarvisHubState(token="test-secret-token-1234567890", speech=speech, codex=codex)
        app = create_app(state)
        headers = {"Authorization": "Bearer test-secret-token-1234567890"}
        fake_b64_1 = base64.b64encode(b"\xff\xd8\xff\xe0ASYNC_PHOTO_1\xff\xd9").decode("ascii")
        fake_b64_2 = base64.b64encode(b"\xff\xd8\xff\xe0ASYNC_VID_F0\xff\xd9").decode("ascii")
        fake_b64_3 = base64.b64encode(b"\xff\xd8\xff\xe0ASYNC_VID_F1\xff\xd9").decode("ascii")

        with TestClient(app) as client:
            with client.websocket_connect("/ws/bridge?token=test-secret-token-1234567890") as ws:
                ws.receive_json()  # welcome
                ws.send_json({"type": "device.state", "glassesConnected": True, "battery": 90})

                # 1. Queue 1 async photo + 1 async 2-frame video clip before/during speech
                ws.send_json(
                    {
                        "type": "camera.context_queued",
                        "kind": "photo",
                        "captureId": "async-p1",
                        "captureMode": "agentic_isp_burst_photo",
                        "frames": [{"index": 0, "timeMs": 0, "width": 1080, "height": 1440, "jpegBase64": fake_b64_1}],
                    }
                )
                ws.send_json(
                    {
                        "type": "camera.context_queued",
                        "kind": "video",
                        "captureId": "async-v1",
                        "captureMode": "agentic_video_keyframes",
                        "frames": [
                            {"index": 0, "timeMs": 300, "width": 1200, "height": 1600, "jpegBase64": fake_b64_2},
                            {"index": 1, "timeMs": 2800, "width": 1200, "height": 1600, "jpegBase64": fake_b64_3},
                        ],
                    }
                )
                for _ in range(30):
                    if state.queued_visual_frame_count() == 3:
                        break
                    time.sleep(0.02)
                # Duplicate push with the same captureId must be deduplicated
                ws.send_json(
                    {
                        "type": "camera.context_queued",
                        "kind": "photo",
                        "captureId": "async-p1",
                        "frames": [{"index": 0, "timeMs": 0, "width": 1080, "height": 1440, "jpegBase64": fake_b64_1}],
                    }
                )
                time.sleep(0.05)
                st = client.get("/api/v1/status", headers=headers).json()
                self.assertEqual(st["queuedVisualCount"], 3)

                # Start & finish a voice turn: all 3 queued frames must attach automatically to Codex!
                ws.send_json({"type": "button.toggle", "source": "glasses"})
                while True:
                    m = ws.receive_json()
                    if m["type"] == "mic.start":
                        turn_id = m["turnId"]
                        break
                ws.send_json({"type": "mic.started", "turnId": turn_id, "source": "glasses"})
                ws.send_bytes((np.ones(1600, dtype="<i2") * 600).tobytes())
                client.post("/api/v1/talk/toggle", headers=headers)

                for _ in range(25):
                    raw = ws.receive()
                    if raw.get("bytes"):
                        continue
                    msg = json.loads(raw["text"])
                    if msg["type"] == "state.sync" and msg["state"]["phase"] == "idle":
                        break

                self.assertEqual(len(codex.asked_images), 1)
                self.assertEqual(len(codex.asked_images[0]), 3)
                self.assertIn("短视频(2帧时间线关键帧)", codex.asked[0])
                self.assertEqual(state.queued_visual_frame_count(), 0)

                # 2. Hot-steer while Codex is actively thinking
                state.phase = "thinking"
                codex.active_turn_id = "turn-live-99"
                ws.send_json(
                    {
                        "type": "camera.context_queued",
                        "kind": "photo",
                        "captureId": "steer-p2",
                        "frames": [{"index": 0, "timeMs": 0, "width": 1080, "height": 1440, "jpegBase64": fake_b64_1}],
                    }
                )
                for _ in range(30):
                    if len(codex.steered_images) == 1:
                        break
                    time.sleep(0.02)
                self.assertEqual(len(codex.steered_images), 1)
                self.assertEqual(len(codex.steered_images[0][1]), 1)
                self.assertEqual(state.queued_visual_frame_count(), 0)

        # 3. Test glasses_capture_video_clip MCP multi-image serialization
        def mock_clip_handler(request: httpx.Request) -> httpx.Response:
            body = json.loads(request.content.decode("utf-8"))
            self.assertEqual(body["action"], "video_clip")
            return httpx.Response(
                200,
                json={
                    "ok": True,
                    "captureId": "clip-77",
                    "captureMode": "agentic_video_keyframes",
                    "frameCount": 2,
                    "jpegBase64": fake_b64_2,
                    "frames": [
                        {"index": 0, "timeMs": 320, "width": 1200, "height": 1600, "jpegBase64": fake_b64_2},
                        {"index": 1, "timeMs": 3600, "width": 1200, "height": 1600, "jpegBase64": fake_b64_3},
                    ],
                },
            )

        transport = httpx.MockTransport(mock_clip_handler)
        orig_client = httpx.AsyncClient

        def fake_client(*args, **kwargs):
            kwargs["transport"] = transport
            return orig_client(*args, **kwargs)

        async def call_clip_tool() -> None:
            with patch("mcp_glasses._headers", return_value={"Authorization": "Bearer test"}), patch(
                "mcp_glasses.httpx.AsyncClient", side_effect=fake_client
            ):
                res = await mcp_glasses.mcp.call_tool("glasses_capture_video_clip", {"duration_sec": 4, "extract_frames": 2})
                blocks = res.content if hasattr(res, "content") else list(res)
                self.assertEqual(len(blocks), 3)
                self.assertEqual(blocks[0].type, "text")
                self.assertNotIn("jpegBase64", blocks[0].text)
                self.assertEqual(blocks[1].type, "image")
                self.assertEqual(blocks[2].type, "image")
                self.assertEqual(blocks[1].data, fake_b64_2)
                self.assertEqual(blocks[2].data, fake_b64_3)

        asyncio.run(call_clip_tool())

    def test_dual_engine_voice_switching_mastering_and_prosody(self) -> None:
        import tempfile
        from threading import Event
        from neural_voice import compute_utterance_gain, master_float_to_pcm24k

        # 1. Prosody-preserving phrase boundary: avoids 16-char comma chops mid-turn, allows fast first_chunk split
        clause = "我已经看清你眼前的画面了，而且光线非常清晰，"
        self.assertEqual(phrase_boundary(clause, first_chunk=False), 0)
        self.assertEqual(phrase_boundary(clause, first_chunk=True), len(clause))
        self.assertEqual(clean_for_tts("请查看 `/Users/rjv/Projects/personal/jarvis/server/jarvis/jarvisd.py`"), "请查看 jarvisd.py")

        # 2. Loudness mastering lifts quiet -34 dBFS signals into crisp open-ear glasses range without clipping
        t = np.linspace(0, 0.5, 12_000, dtype=np.float32)
        quiet_wave = 0.03 * np.sin(2 * np.pi * 220.0 * t)
        gain = compute_utterance_gain(quiet_wave, target_rms=0.155, max_gain=4.2)
        self.assertGreater(gain, 3.5)
        pcm = master_float_to_pcm24k(quiet_wave, gain=gain, fade_in=True, fade_out=True)
        self.assertEqual(len(pcm) % 48, 0)
        arr = np.frombuffer(pcm, dtype="<i2").astype(np.float32) / 32768.0
        self.assertGreater(float(np.sqrt(np.mean(arr * arr))), 0.08)
        self.assertLessEqual(float(np.max(np.abs(arr))), 0.96)

        # 3. Runtime voice & engine mode persistence + automatic Neural -> MLX fallback
        with tempfile.TemporaryDirectory() as td:
            prefs_file = __import__("pathlib").Path(td) / "voice_prefs.json"
            eng = SpeechEngine(load_models=False, prefs_path=prefs_file)
            self.assertEqual(eng.get_voice_config()["voiceId"], "xiaoxiao")
            self.assertEqual(eng.get_voice_config()["gender"], "female")

            calls: list[str] = []

            class FailingNeural:
                def prewarm(self) -> None:
                    pass

                def render(self, text, emit, cancelled, *, voice_id="xiaoxiao") -> None:
                    calls.append(f"neural:{voice_id}")
                    raise ConnectionError("offline simulated")

            class StubQwen:
                precision_tag = "8bit"

                def render(self, text, emit, cancelled, *, speaker="serena") -> None:
                    calls.append(f"qwen:{speaker}")
                    emit(b"\x20\x00" * 480)

            eng.neural = FailingNeural()  # type: ignore[assignment]
            eng.qwen = StubQwen()
            out_buf = bytearray()
            eng.synthesize_stream("测试自动降级。", out_buf.extend, Event())
            self.assertEqual(calls, ["neural:xiaoxiao", "qwen:serena"])
            self.assertGreater(len(out_buf), 0)

            # Switch to male voice + pure local mode via REST & WebSocket
            state = JarvisHubState(token="test-secret-token-1234567890", speech=eng, codex=FakeCodexHub())
            app = create_app(state)
            headers = {"Authorization": "Bearer test-secret-token-1234567890"}
            with TestClient(app) as client:
                r = client.post("/api/v1/voice", headers=headers, json={"voiceId": "yunxi", "ttsMode": "local"}).json()
                self.assertTrue(r["ok"])
                self.assertEqual(r["voice"]["voiceId"], "yunxi")
                self.assertEqual(r["voice"]["ttsMode"], "local")
                self.assertEqual(r["voice"]["activeBackend"], "mlx-8bit")

                calls.clear()
                eng.synthesize_stream("纯离线男声。", out_buf.extend, Event())
                self.assertEqual(calls, ["qwen:uncle_fu"])

    def test_hands_free_wake_word_auto_endpoint_and_followup(self) -> None:
        # 1. Wake prefix stripping & cancel detection across English + Chinese homophones
        self.assertEqual(strip_wake_prefix("Hey Jarvis, 帮我看看桌子上是什么", "Hey Jarvis"), "帮我看看桌子上是什么")
        self.assertEqual(strip_wake_prefix("嘿，贾维斯！现在几点了？"), "现在几点了？")
        self.assertEqual(strip_wake_prefix("黑梅塔，查看前端测试"), "查看前端测试")
        self.assertEqual(strip_wake_prefix("Hey Jarvis", "Hey Jarvis"), "")
        self.assertEqual(strip_wake_prefix("嘿梅塔。"), "")
        self.assertTrue(is_voice_cancel_phrase("算了吧。"))
        self.assertFalse(is_voice_cancel_phrase("帮我取消明天的闹钟"))

        speech = FakeSpeechEngine()
        codex = FakeCodexHub()

        async def ask_with_question(text, *, local_image_path=None, local_image_paths=None, on_delta=None, on_activity=None):
            codex.asked.append(text)
            ans = "服务已经检查完毕，需要我现在帮你重启吗？"
            if on_delta:
                await on_delta(ans)
            return ans

        codex.ask_master = ask_with_question  # type: ignore[method-assign]
        state = JarvisHubState(token="test-secret-token-1234567890", speech=speech, codex=codex)
        app = create_app(state)

        with TestClient(app) as client:
            with client.websocket_connect("/ws/bridge?token=test-secret-token-1234567890") as ws:
                ws.receive_json()  # welcome
                ws.send_json({"type": "device.state", "glassesConnected": True, "customWakePhrase": "Hey Jarvis"})

                # 2. One-breath wake + command -> strips wake prefix -> answers with question -> auto follow-up mic!
                speech.final_text = "嘿，贾维斯，检查一下后台服务"
                ws.send_json({"type": "wake.start", "interactionId": "wake-turn-01", "customWakePhrase": "Hey Jarvis"})
                ws.send_bytes((np.ones(4800, dtype="<i2") * 1200).tobytes())
                ws.send_json({"type": "wake.stream_end", "interactionId": "wake-turn-01", "wakeWord": "Hey Jarvis", "wakeWordOnly": False})

                tts_turn_id = ""
                for _ in range(30):
                    raw = ws.receive()
                    if raw.get("bytes"):
                        continue
                    msg = json.loads(raw["text"])
                    if msg["type"] == "tts.start":
                        tts_turn_id = msg["turnId"]
                    if msg["type"] == "state.sync" and msg["state"]["phase"] == "idle" and tts_turn_id:
                        break

                self.assertEqual(codex.asked[-1], "检查一下后台服务")
                self.assertTrue(bool(tts_turn_id))

                # Report tts.done -> jarvisd automatically opens follow-up mic because answer ended with '？'
                ws.send_json({"type": "tts.done", "turnId": tts_turn_id, "playedMs": 2200})
                followup_mic_tid = ""
                for _ in range(15):
                    msg = json.loads(ws.receive()["text"])
                    if msg["type"] == "mic.start":
                        self.assertEqual(msg.get("earcon"), "followup")
                        followup_mic_tid = msg["turnId"]
                        break
                self.assertTrue(bool(followup_mic_tid))
                ws.send_json({"type": "mic.started", "turnId": followup_mic_tid, "source": "glasses"})

                # 3. User speaks reply ("好的，重启吧") + 1.7s silence -> Smart VAD auto-submits with ZERO button tap!
                speech.partial_text = "好的，重启吧"
                speech.final_text = "好的，重启吧。"
                # 0.4s active voice (rms ~ 0.05 > 0.011) followed by 1.7s silence -> triggers auto-endpoint submit!
                ws.send_bytes((np.ones(6400, dtype="<i2") * 1800).tobytes())
                ws.send_bytes(np.zeros(27_200, dtype="<i2").tobytes())

                got_auto_submit = False
                for _ in range(35):
                    raw = ws.receive()
                    if raw.get("bytes"):
                        continue
                    msg = json.loads(raw["text"])
                    if msg["type"] == "mic.stop":
                        got_auto_submit = True
                    if got_auto_submit and msg["type"] == "state.sync" and msg["state"]["phase"] == "idle":
                        break

                self.assertTrue(got_auto_submit)
                self.assertEqual(codex.asked[-1], "好的，重启吧。")

    def test_hd_photo_upgrade_and_anti_echo_full_duplex_barge_in(self) -> None:
        # 1. Anti-echo full-duplex text verifier: rejects speaker self-echo, accepts genuine user interruption
        tts_ref = "先生你好，照片非常清晰，桌面上有一台笔记本电脑和一杯咖啡。"
        self.assertFalse(is_genuine_barge_in("照片非常清晰", tts_ref))
        self.assertFalse(is_genuine_barge_in("笔记本电脑和咖啡", tts_ref))
        self.assertFalse(is_genuine_barge_in("嗯", tts_ref))
        self.assertTrue(is_genuine_barge_in("等等，不用念了", tts_ref))
        self.assertTrue(is_genuine_barge_in("帮我发给前端开发会话", tts_ref))

        speech = FakeSpeechEngine()
        codex = FakeCodexHub()
        state = JarvisHubState(token="test-secret-token-1234567890", speech=speech, codex=codex)
        app = create_app(state)
        headers = {"Authorization": "Bearer test-secret-token-1234567890"}
        thumb_b64 = base64.b64encode(b"\xff\xd8\xff\xe0THUMB240\xff\xd9").decode("ascii")
        hd_b64 = base64.b64encode(b"\xff\xd8\xff\xe0FULLHD2560\xff\xd9").decode("ascii")

        with TestClient(app) as client:
            with client.websocket_connect("/ws/bridge?token=test-secret-token-1234567890") as ws:
                ws.receive_json()  # welcome
                ws.send_json({"type": "device.state", "glassesConnected": True})

                # 2. Push 240x320 button thumbnail -> push 2560x1920 camera.hd_upgraded -> verify latest_phone serves HD!
                ws.send_json(
                    {
                        "type": "camera.preview_pushed",
                        "captureId": "btn-hd-01",
                        "takenAt": 1798000100,
                        "width": 240,
                        "height": 320,
                        "jpegBase64": thumb_b64,
                    }
                )
                ws.send_json(
                    {
                        "type": "camera.hd_upgraded",
                        "captureId": "btn-hd-01",
                        "takenAt": 1798000100,
                        "width": 1920,
                        "height": 2560,
                        "jpegBase64": hd_b64,
                    }
                )
                r_photo = client.post("/internal/glasses/camera", headers=headers, json={"action": "latest_phone"}).json()
                self.assertTrue(r_photo["ok"])
                self.assertEqual(r_photo["width"], 1920)
                self.assertEqual(r_photo["height"], 2560)
                self.assertEqual(r_photo["jpegBase64"], hd_b64)

                # 3. Full-duplex barge-in while speaking: speaker echo ignored -> genuine speech interrupts & promotes turn!
                state.phase = "speaking"
                state.turn_id = "speak-01"
                state.active_tts_text = tts_ref

                ws.send_json({"type": "barge.start", "speakingTurnId": "speak-01"})
                pcm_chunk = base64.b64encode((np.ones(1600, dtype="<i2") * 1500).tobytes()).decode("ascii")
                # Echo bleed matching active_tts_text must NOT trigger interrupt
                speech.partial_text = "照片非常清晰"
                ws.send_json({"type": "barge.pcm", "pcmBase64": pcm_chunk})
                self.assertEqual(state.phase, "speaking")

                # Genuine user speech triggers instant tts.interrupt(promoteBargeTurnId=...) and transitions to recording!
                speech.partial_text = "等等，换成打开终端检查日志"
                ws.send_json({"type": "barge.pcm", "pcmBase64": pcm_chunk})

                promoted_tid = ""
                for _ in range(10):
                    msg = json.loads(ws.receive()["text"])
                    if msg["type"] == "tts.interrupt":
                        promoted_tid = msg.get("promoteBargeTurnId", "")
                    if msg["type"] == "state.sync" and msg["state"]["phase"] == "recording":
                        break
                self.assertTrue(bool(promoted_tid))
                self.assertEqual(state.phase, "recording")
                self.assertEqual(state.turn_id, promoted_tid)

    def test_wake_detected_zero_dead_mic_and_polite_photo_hd_guard(self) -> None:
        # 1. Polite natural Chinese photo commands hit fast:photo instead of sending 240x320 to Codex
        self.assertEqual(classify_fast_hardware_command("能帮我拍张照吗"), "photo")
        self.assertEqual(classify_fast_hardware_command("Jarvis，帮我拍张照"), "photo")
        self.assertEqual(classify_fast_hardware_command("可以帮我拍一张照片吗？"), "photo")
        self.assertEqual(classify_fast_hardware_command("贾维斯拍一下照"), "photo")
        # Visual understanding questions still route to Codex with HD precapture
        self.assertIsNone(classify_fast_hardware_command("帮我拍张照看看屏幕上的字"))
        self.assertTrue(needs_visual_precapture("帮我拍张照看看屏幕上的字"))

        # 2. Pure-Python SOF0 JPEG header parser accurately distinguishes 240x320 thumbnails from 1920x2560 HD images
        import tempfile
        from pathlib import Path

        def _fake_sof0_jpeg(w: int, h: int) -> bytes:
            sof0 = bytes([0xFF, 0xC0, 0x00, 0x0B, 0x08, (h >> 8) & 0xFF, h & 0xFF, (w >> 8) & 0xFF, w & 0xFF, 0x01, 0x01, 0x11, 0x00])
            return b"\xff\xd8" + sof0 + b"\xff\xd9"

        with tempfile.TemporaryDirectory() as td:
            p_thumb = Path(td) / "thumb.jpg"
            p_hd = Path(td) / "hd.jpg"
            p_thumb.write_bytes(_fake_sof0_jpeg(240, 320))
            p_hd.write_bytes(_fake_sof0_jpeg(1920, 2560))
            self.assertEqual(image_min_side(p_thumb), 240)
            self.assertEqual(image_min_side(p_hd), 1920)

        # 3. wake.detected stays in `starting` with ZERO premature "请直接说话" HUD until `mic.started` arrives!
        speech = FakeSpeechEngine()
        codex = FakeCodexHub()
        state = JarvisHubState(token="test-secret-token-1234567890", speech=speech, codex=codex)
        app = create_app(state)

        with TestClient(app) as client:
            with client.websocket_connect("/ws/bridge?token=test-secret-token-1234567890") as ws:
                ws.receive_json()  # welcome
                ws.send_json({"type": "device.state", "glassesConnected": True, "customWakePhrase": "Hey Jarvis"})

                ws.send_json(
                    {
                        "type": "wake.detected",
                        "interactionId": "29850d12-f920-4f90-88a9-c521240a057f",
                        "turnId": "29850d12",
                        "customWakePhrase": "Hey Jarvis",
                    }
                )
                sync_msg = ws.receive_json()
                self.assertEqual(sync_msg["type"], "state.sync")
                self.assertEqual(sync_msg["state"]["phase"], "starting")
                self.assertEqual(sync_msg["state"]["turnId"], "29850d12")

                # Once Android dismisses Meta overlay and confirms mic is live (`mic.started`), phase enters `recording`
                ws.send_json({"type": "mic.started", "turnId": "29850d12", "source": "glasses"})
                rec_sync = ws.receive_json()
                self.assertEqual(rec_sync["type"], "state.sync")
                self.assertEqual(rec_sync["state"]["phase"], "recording")

                # Speak command + 1.7s silence -> Smart VAD auto-submits cleanly
                speech.partial_text = "现在几点了"
                speech.final_text = "现在几点了"
                ws.send_bytes((np.ones(6400, dtype="<i2") * 1800).tobytes())
                ws.send_bytes(np.zeros(27_200, dtype="<i2").tobytes())

                got_stop = False
                for _ in range(35):
                    raw = ws.receive()
                    if raw.get("bytes"):
                        continue
                    msg = json.loads(raw["text"])
                    if msg["type"] == "mic.stop":
                        got_stop = True
                    if got_stop and msg["type"] == "state.sync" and msg["state"]["phase"] == "idle":
                        break
                self.assertTrue(got_stop)
                self.assertEqual(codex.asked[-1], "现在几点了")

    def test_history_photo_serving_and_manual_text_trigger(self) -> None:
        cleaned, had_note = strip_system_context_notes(
            "看看桌面上是什么\n\n[系统自动抓拍已完成：当前视角高清照片已直接附在本消息中（captureId=c1）。]\n\n[用户个人偏好：称呼我为阿杰]"
        )
        self.assertEqual(cleaned, "看看桌面上是什么")
        self.assertTrue(had_note)

        speech = FakeSpeechEngine()
        codex = FakeCodexHub()
        state = JarvisHubState(token="test-secret-token-1234567890", speech=speech, codex=codex)
        app = create_app(state)
        headers = {"Authorization": "Bearer test-secret-token-1234567890"}

        PHOTO_CACHE_DIR.mkdir(parents=True, exist_ok=True)
        sample_photo = PHOTO_CACHE_DIR / "unit_test_chat_shot.jpg"
        sample_photo.write_bytes(b"\xff\xd8\xff\xe0CHATPHOTO\xff\xd9")
        try:
            with TestClient(app) as client:
                with client.websocket_connect("/ws/bridge?token=test-secret-token-1234567890") as ws:
                    ws.receive_json()  # bridge.welcome

                    # 1. Manual silent text trigger (speak=False) -> triggers Codex WITHOUT playing TTS audio
                    send_res = client.post(
                        "/api/v1/chat/send",
                        headers=headers,
                        json={
                            "text": "帮我检查一下后端服务状态",
                            "speak": False,
                            "pushHud": False,
                            "profileNote": "称呼用户为先生",
                        },
                    ).json()
                    self.assertTrue(send_res["ok"])

                    saw_started = False
                    saw_summary = False
                    saw_tts = False
                    for _ in range(20):
                        raw = ws.receive()
                        if raw.get("bytes"):
                            saw_tts = True
                            continue
                        msg = json.loads(raw["text"])
                        if msg["type"] == "chat.turn_started":
                            saw_started = True
                            self.assertEqual(msg["transcript"], "帮我检查一下后端服务状态")
                        elif msg["type"] == "turn.summary":
                            saw_summary = True
                            self.assertIn("前端会话的单测已经全部通过", msg["answer"])
                        elif msg["type"] == "state.sync" and msg["state"]["phase"] == "idle" and saw_summary:
                            break
                    self.assertTrue(saw_started)
                    self.assertTrue(saw_summary)
                    self.assertFalse(saw_tts)
                    self.assertEqual(len(speech.synthesized), 0)
                    self.assertIn("[用户个人偏好：称呼用户为先生]", codex.asked[-1])

                    # 2. History endpoint strips trailing system/profile brackets cleanly
                    hist = client.get("/api/v1/history", headers=headers).json()
                    self.assertTrue(hist["ok"])
                    self.assertEqual(len(hist["turns"]), 1)
                    self.assertEqual(hist["turns"][0]["question"], "帮我检查一下后端服务状态")

                    # 3. Photo serving works with Bearer auth and rejects traversal filenames
                    img_ok = client.get("/api/v1/photos/unit_test_chat_shot.jpg", headers=headers)
                    self.assertEqual(img_ok.status_code, 200)
                    self.assertEqual(img_ok.headers["content-type"], "image/jpeg")
                    self.assertIn(client.get("/api/v1/photos/..%2Fjarvis.token", headers=headers).status_code, (400, 404))
                    self.assertEqual(client.get("/api/v1/photos/jarvis.token", headers=headers).status_code, 400)
                    self.assertEqual(client.get("/api/v1/photos/unit_test_chat_shot.jpg").status_code, 401)
        finally:
            sample_photo.unlink(missing_ok=True)

    def test_hud_pagination_coalesced_tts_and_voice_page_controls(self) -> None:
        long_answer = (
            "拍好了！这次能清楚地看到桌面和周围环境的完整细节：\n"
            "- 第一，你的右手正在握着连接蓝色数据线的小米手机，屏幕上是 Jarvis 实时对话流界面。\n"
            "- 第二，桌面正中央摆着机械键盘和一台超宽曲面显示器，正在打开终端与代码编辑器。\n"
            "- 第三，左前方放着一个水杯和笔记本，室内光线均匀充足，没有任何模糊重影。\n"
            "- 第四，后台双链路同步已经在零点五秒内完成了千兆原图传输。"
        )
        pages, offsets = paginate_for_hud(long_answer)
        self.assertGreaterEqual(len(pages), 2)
        self.assertEqual(offsets[0], 0)
        self.assertGreater(offsets[1], 20)
        # Ensure zero content truncation across pages and zero orphan leading punctuation lines
        joined_all = "\n".join(pages)
        flat_all = joined_all.replace("\n", "")
        self.assertIn("机械键盘", flat_all)
        self.assertIn("千兆原图传输", flat_all)
        self.assertFalse(any(ln.startswith("。") for ln in joined_all.splitlines()))
        p1_speaking = format_hud_page(pages, 0, speaking=True)
        self.assertIn(f"▶ 贾维斯 1/{len(pages)}", p1_speaking)
        p1_idle = format_hud_page(pages, 0, speaking=False)
        self.assertIn("说下一页", p1_idle)

        # Fast voice commands for HUD pagination
        self.assertEqual(classify_fast_hardware_command("下一页"), "hud_next")
        self.assertEqual(classify_fast_hardware_command("贾维斯，帮我翻到下一页吧"), "hud_next")
        self.assertEqual(classify_fast_hardware_command("上一页"), "hud_prev")
        self.assertEqual(classify_fast_hardware_command("回到第一页"), "hud_first")
        self.assertEqual(classify_fast_hardware_command("最后一页"), "hud_last")
        self.assertEqual(classify_fast_hardware_command("关屏"), "hud_close")

        class LongStreamingCodex(FakeCodexHub):
            async def ask_master(self, text: str, *, local_image_path=None, local_image_paths=None, on_delta=None, on_activity=None) -> str:
                self.asked.append(text)
                if on_delta:
                    # Emit all lines rapidly (just like full answer appearing on screen ahead of TTS playback)
                    for line in long_answer.splitlines(keepends=True):
                        await on_delta(line)
                return long_answer

        class TimedSpeechEngine(FakeSpeechEngine):
            def synthesize_stream(self, text: str, emit_pcm24k, cancelled, *, voice_id: str | None = None) -> None:
                self.synthesized.append(text)
                if not cancelled.is_set():
                    # Emit ~0.26s of 24kHz PCM16 per batch so voice-synced HUD follower advances cleanly in test
                    emit_pcm24k(b"\x10\x00" * 6240)

        speech = TimedSpeechEngine()
        codex = LongStreamingCodex()
        state = JarvisHubState(token="test-secret-token-1234567890", speech=speech, codex=codex)
        app = create_app(state)
        headers = {"Authorization": "Bearer test-secret-token-1234567890"}

        with TestClient(app) as client:
            with client.websocket_connect("/ws/bridge?token=test-secret-token-1234567890") as ws:
                ws.receive_json()  # welcome

                send_res = client.post(
                    "/api/v1/chat/send",
                    headers=headers,
                    json={"text": "详细描述一下桌面", "speak": True, "pushHud": True},
                ).json()
                self.assertTrue(send_res["ok"])

                hud_shows: list[str] = []
                for _ in range(60):
                    raw = ws.receive()
                    if raw.get("bytes"):
                        continue
                    msg = json.loads(raw["text"])
                    if msg["type"] == "hud.show":
                        hud_shows.append(msg["text"])
                    elif msg["type"] == "state.sync" and msg["state"]["phase"] == "idle" and hud_shows:
                        break

                # Coalescing verification: 5 lines should coalesce into <= 3 synthesis batches (not 5+ separate jobs!)
                self.assertLessEqual(len(speech.synthesized), 3)
                self.assertGreaterEqual(len(speech.synthesized), 1)
                # Voice-synced HUD verification: started on 1/N and automatically advanced to final page!
                self.assertTrue(any(f"1/{len(pages)}" in h for h in hud_shows), hud_shows)
                self.assertEqual(state.hud_page_count if hasattr(state, "hud_page_count") else len(state.hud_pages), len(pages))
                self.assertEqual(state.hud_page_index, len(pages) - 1)

                # Now test hands-free voice/button/REST page navigation back to Page 1 and next to Page 2
                r_first = client.post("/api/v1/hud/page", headers=headers, json={"action": "first"}).json()
                self.assertTrue(r_first["ok"])
                self.assertEqual(r_first["pageIndex"], 0)

                # Simulate transient "正在听" HUD banner followed by voice command "下一页" -> deck survives & flips to page 2!
                ws.send_json({"type": "chat.send", "text": "下一页", "speak": False, "pushHud": True})
                flipped_to_p2 = False
                for _ in range(20):
                    raw = ws.receive()
                    if raw.get("bytes"):
                        continue
                    msg = json.loads(raw["text"])
                    if msg["type"] == "hud.show" and f"2/{len(pages)}" in msg["text"]:
                        flipped_to_p2 = True
                    if flipped_to_p2 and msg["type"] == "state.sync" and msg["state"]["phase"] == "idle":
                        break
                self.assertTrue(flipped_to_p2)
                self.assertEqual(state.hud_page_index, 1)

    def test_dynamic_git_calver_resolution(self) -> None:
        import os
        from unittest.mock import patch

        with patch.dict(os.environ, {"JARVIS_VERSION_NAME": "v26.1225.1108"}, clear=False):
            self.assertEqual(resolve_jarvis_version(), "26.1225.1108")
        with patch.dict(os.environ, {"JARVIS_VERSION_NAME": "v26.1225.1108.1"}, clear=False):
            self.assertEqual(resolve_jarvis_version(), "26.1225.1108.1")
        with patch.dict(os.environ, {"JARVIS_VERSION_NAME": ""}, clear=False):
            ver = resolve_jarvis_version()
            self.assertTrue(bool(ver) and not ver.startswith("v"))

    def test_commit_msg_hook_rules(self) -> None:
        from importlib.machinery import SourceFileLoader
        from importlib.util import module_from_spec, spec_from_loader
        from pathlib import Path

        hook_path = Path(__file__).resolve().parents[2] / ".githooks/commit-msg"
        loader = SourceFileLoader("commit_msg_hook", str(hook_path))
        spec = spec_from_loader("commit_msg_hook", loader)
        assert spec is not None
        mod = module_from_spec(spec)
        loader.exec_module(mod)

        # Valid Chinese, English, and breaking-change messages
        self.assertEqual(mod.validate_message("feat(hud): 支持光波导多页排版与音频同步翻页"), [])
        self.assertEqual(mod.validate_message("fix(wake): keep master wakeword DSP gate enabled"), [])
        self.assertEqual(
            mod.validate_message("refactor(bridge)!: 升级握手鉴权帧\n\nBREAKING CHANGE: 需同步更新客户端"),
            [],
        )
        # Reject generic scope (jarvis), missing scope, >72 chars, AI trailer, and mismatched '!'
        self.assertTrue(any("禁止使用笼统 scope" in e for e in mod.validate_message("feat(jarvis): 新增功能")))
        self.assertTrue(any("缺少模块 scope" in e for e in mod.validate_message("feat: 新增功能")))
        self.assertTrue(any("超过 72 字符" in e for e in mod.validate_message("feat(hud): " + "a" * 65)))
        self.assertTrue(
            any("Co-authored-by" in e for e in mod.validate_message("fix(hub): 修复重连\n\nCo-authored-by: Bot <a@b.c>"))
        )
        self.assertTrue(any("BREAKING CHANGE" in e for e in mod.validate_message("refactor(bridge)!: 仅标感叹号未写正文")))
        self.assertTrue(any("感叹号" in e for e in mod.validate_message("refactor(bridge): 漏标感叹号\n\nBREAKING CHANGE: x")))


if __name__ == "__main__":
    unittest.main()
