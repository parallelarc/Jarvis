"""Unit and integration tests for Jarvis Hub (jarvisd, speech segmentation, Watch toggle, Android WS bridge, and Codex RPC)."""
from __future__ import annotations

import base64
import json
from pathlib import Path
import threading
import time
import unittest

import numpy as np
from starlette.testclient import TestClient

from codex_hub import (
    VOICE_DIRECT_NOTE,
    VOICE_TURN_LABEL,
    has_visual_context_note,
    resolve_jarvis_version,
    strip_system_context_notes,
)
from jarvisd import (
    AUDIO_CACHE_DIR,
    MAX_CACHED_VOICE_FILES,
    PHOTO_CACHE_DIR,
    REPO_ROOT,
    JarvisHubState,
    PhoneClauseStream,
    classify_fast_hardware_command,
    create_app,
    image_min_side,
    needs_hd_photo_detail,
    needs_latest_photo_attach,
    needs_visual_precapture,
    next_phone_clause_end,
    resolve_audio_cache_dir,
    split_phone_clauses,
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


def _wav_b64() -> str:
    """A structurally valid 16 kHz mono PCM16 WAV container; a few samples are all jarvisd needs to see."""
    pcm = b"\x10\x00" * 160
    header = (
        b"RIFF" + (36 + len(pcm)).to_bytes(4, "little") + b"WAVEfmt " + (16).to_bytes(4, "little")
        + (1).to_bytes(2, "little") + (1).to_bytes(2, "little") + (16_000).to_bytes(4, "little")
        + (32_000).to_bytes(4, "little") + (2).to_bytes(2, "little") + (16).to_bytes(2, "little")
        + b"data" + len(pcm).to_bytes(4, "little")
    )
    return base64.b64encode(header + pcm).decode("ascii")


def _m4a_b64() -> str:
    body = b"M4A mp42isom" + (b"\x00" * 32)
    return base64.b64encode((8 + len(body)).to_bytes(4, "big") + b"ftyp" + body).decode("ascii")


class VoiceCaptureCodex(FakeCodexHub):
    """Master-thread stand-in that records the local audio attachment of each phone-owned voice turn."""

    def __init__(self, reply: str = "", *, split_at: str = "") -> None:
        super().__init__()
        self.asked_audio: list[str | None] = []
        self.reply = reply or "好的，已经帮你记下了。明天下午三点在二楼会议室，记得带上电脑。"
        self.split_at = split_at or self.reply

    async def ask_master(
        self,
        text: str,
        *,
        local_image_path=None,
        local_image_paths=None,
        local_audio_path=None,
        on_delta=None,
        on_activity=None,
    ) -> str:
        self.asked.append(text)
        self.asked_audio.append(local_audio_path)
        if on_delta:
            head, sep, tail = self.reply.partition(self.split_at)
            for part in ((head + sep), tail) if sep else (head,):
                if part:
                    await on_delta(part)
        return self.reply


class BridgeLog:
    """Reads every bridge frame on its own thread so a test can assert on what jarvisd sent without blocking."""

    def __init__(self, ws) -> None:
        self._ws = ws
        self._lock = threading.Lock()
        self._messages: list[dict] = []
        self.binary_frames = 0
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self) -> None:
        try:
            while True:
                raw = self._ws.receive()
                if raw.get("bytes"):
                    self.binary_frames += 1
                    continue
                text = raw.get("text")
                if text:
                    with self._lock:
                        self._messages.append(json.loads(text))
        except Exception:
            pass

    def mark(self) -> int:
        with self._lock:
            return len(self._messages)

    def of_type(self, msg_type: str, after: int = 0) -> list[dict]:
        with self._lock:
            return [m for m in self._messages[after:] if m.get("type") == msg_type]

    def wait_for(self, predicate, timeout: float = 5.0, after: int = 0) -> dict | None:
        deadline = time.time() + timeout
        while True:
            with self._lock:
                for msg in self._messages[after:]:
                    if predicate(msg):
                        return msg
            if time.time() >= deadline:
                return None
            time.sleep(0.01)


def _assert_clauses_cover_answer(test: unittest.TestCase, clauses: list[dict], answer: str) -> None:
    """Clauses must be raw, contiguous slices of the answer: the phone maps their offsets onto its lens pages."""
    test.assertGreaterEqual(len(clauses), 1)
    test.assertEqual([c["index"] for c in clauses], list(range(len(clauses))))
    test.assertEqual("".join(c["text"] for c in clauses), answer)
    cursor = 0
    for clause in clauses:
        test.assertEqual((clause["charStart"], clause["charEnd"]), (cursor, cursor + len(clause["text"])))
        cursor = clause["charEnd"]


TEST_TOKEN = "test-secret-token-1234567890"
AUTH = {"Authorization": f"Bearer {TEST_TOKEN}"}
BRIDGE_URL = f"/ws/bridge?token={TEST_TOKEN}"
# What the Android bridge reports once it owns the microphone and synthesizes answers on the phone.
PHONE_DEVICE_STATE = {
    "type": "device.state",
    "glassesConnected": True,
    "battery": 88,
    "ttsEngine": "phone_edge",
    "audioInput": "codex_direct",
}


def _idle_sync(log: BridgeLog, turn_id: str, after: int = 0, timeout: float = 5.0) -> dict | None:
    return log.wait_for(
        lambda m: m["type"] == "state.sync" and m["state"]["phase"] == "idle" and m["state"]["turnId"] == turn_id,
        timeout=timeout,
        after=after,
    )


def _upload(turn_id: str, **overrides) -> dict:
    """One finished, phone-encoded utterance exactly as the Android bridge sends it."""
    payload = {
        "type": "mic.audio",
        "turnId": turn_id,
        "format": "wav",
        "durationMs": 3200,
        "handsFree": True,
        "speak": True,
        "pushHud": True,
        "audioBase64": _wav_b64(),
    }
    payload.update(overrides)
    return payload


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

    def test_phone_image_upload_in_chat_send(self) -> None:
        import base64
        from codex_hub import strip_system_context_notes

        captured_images: list[list[str]] = []

        class ImageCaptureCodex(FakeCodexHub):
            async def ask_master(self, text: str, *, local_image_path=None, local_image_paths=None, on_delta=None, on_activity=None) -> str:
                self.asked.append(text)
                captured_images.append(list(local_image_paths or []))
                return "已收到手机截图并完成分析。"

        speech = FakeSpeechEngine()
        codex = ImageCaptureCodex()
        state = JarvisHubState(token="test-secret-token-1234567890", speech=speech, codex=codex)
        app = create_app(state)
        headers = {"Authorization": "Bearer test-secret-token-1234567890"}
        fake_jpeg_b64 = base64.b64encode(b"\xff\xd8\xff\xe0" + (b"\x00" * 128) + b"\xff\xd9").decode("ascii")

        with TestClient(app) as client:
            with client.websocket_connect("/ws/bridge?token=test-secret-token-1234567890") as ws:
                ws.receive_json()  # welcome
                res = client.post(
                    "/api/v1/chat/send",
                    headers=headers,
                    json={
                        "text": "",
                        "speak": False,
                        "pushHud": False,
                        "images": [{"jpegBase64": fake_jpeg_b64}],
                    },
                ).json()
                self.assertTrue(res["ok"])

                summary_msg = None
                for _ in range(30):
                    msg = ws.receive_json()
                    if msg["type"] == "turn.summary":
                        summary_msg = msg
                        break
                self.assertIsNotNone(summary_msg)
                assert summary_msg is not None
                self.assertEqual(len(summary_msg["images"]), 1)
                self.assertTrue(summary_msg["images"][0]["filename"].endswith("_upload.jpg"))
                self.assertEqual(len(captured_images), 1)
                self.assertEqual(len(captured_images[0]), 1)
                cleaned_q, had_note = strip_system_context_notes(codex.asked[0])
                self.assertTrue(had_note)
                self.assertEqual(cleaned_q, "请结合附图帮我分析。")

                photo_resp = client.get(f"/api/v1/photos/{summary_msg['images'][0]['filename']}", headers=headers)
                self.assertEqual(photo_resp.status_code, 200)

    def test_pipelined_tts_batch_splitting_and_jadp_adpcm_codec(self) -> None:
        from jarvisd import encode_ima_adpcm_frame, split_batches_for_pipelined_tts

        long_reply = (
            "你好，链路已恢复正常。"
            "第一，当前手机通过香港中继节点连接到电脑，往返延迟大约三百五十毫秒。"
            "第二，我们把语音传输带宽压缩到了原来的四分之一，并启用了首句短切与并行预合成。"
            "第三，现在即使在五G弱网环境下也能流畅不卡顿地连续播报。"
        )
        batches = split_batches_for_pipelined_tts(long_reply)
        self.assertGreaterEqual(len(batches), 3)
        self.assertLessEqual(len(batches[0]), 26)
        self.assertTrue(all(len(b) <= 76 for b in batches))

        # Verify JADP 4:1 frame format and exact step math matching Android Kotlin decoder
        st = [0, 10]
        raw_pcm = (19).to_bytes(2, "little", signed=True) + (-4).to_bytes(2, "little", signed=True)
        jadp = encode_ima_adpcm_frame(raw_pcm, st)
        self.assertEqual(jadp[:4], b"JADP")
        self.assertEqual(len(jadp), 8 + 1)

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

    # ---------------- Phone-owned voice turns and on-phone neural TTS ----------------

    def test_phone_voice_turn_reaches_codex_as_audio_and_returns_only_text(self) -> None:
        import tempfile

        speech = FakeSpeechEngine()
        codex = VoiceCaptureCodex(split_at="明天")
        with tempfile.TemporaryDirectory() as td:
            cache = Path(td)
            state = JarvisHubState(token=TEST_TOKEN, speech=speech, codex=codex, audio_cache_dir=cache)
            app = create_app(state)
            with TestClient(app) as client:
                with client.websocket_connect(BRIDGE_URL) as ws:
                    log = BridgeLog(ws)
                    ws.send_json(PHONE_DEVICE_STATE)
                    self.assertEqual(client.get("/api/v1/status", headers=AUTH).json()["device"]["ttsEngine"], "phone_edge")

                    # The phone opens the microphone at 0 ms and only tells jarvisd that the turn exists.
                    ws.send_json(
                        {"type": "mic.local_start", "turnId": "va1b2c3d", "source": "phone", "handsFree": True, "autoEndpoint": True}
                    )
                    sync = log.wait_for(
                        lambda m: m["type"] == "state.sync" and m["state"]["phase"] == "starting" and m["state"]["turnId"] == "va1b2c3d"
                    )
                    self.assertIsNotNone(sync)
                    ws.send_json({"type": "mic.started", "turnId": "va1b2c3d", "source": "phone"})
                    self.assertIsNotNone(
                        log.wait_for(lambda m: m["type"] == "state.sync" and m["state"]["phase"] == "recording" and m["state"]["turnId"] == "va1b2c3d")
                    )

                    # The turn ends on the phone: one compressed utterance is the only audio that ever crosses the tunnel.
                    upload = _upload("va1b2c3d", profileNote="称呼我为阿杰")
                    ws.send_json(upload)
                    tts_start = log.wait_for(lambda m: m["type"] == "tts.start")
                    self.assertIsNotNone(tts_start)
                    tts_end = log.wait_for(lambda m: m["type"] == "tts.end")
                    self.assertIsNotNone(tts_end)
                    clauses = log.of_type("tts.clause")
                    _assert_clauses_cover_answer(self, clauses, codex.reply)
                    self.assertLessEqual(len(clauses[0]["text"]), 34)
                    self.assertTrue(all(len(c["text"]) <= 88 for c in clauses))
                    self.assertEqual((tts_start["voiceId"], tts_start["ttsMode"], tts_start["pushHud"]), ("xiaoxiao", "auto", True))

                    # Playback belongs to the phone: jarvisd stays in `speaking` until the phone reports the end.
                    self.assertEqual(state.phase, "speaking")
                    ws.send_json({"type": "tts.done", "turnId": tts_end["turnId"], "playedMs": 5200})
                    self.assertIsNotNone(_idle_sync(log, "va1b2c3d"))

                    self.assertEqual(log.binary_frames, 0)
                    self.assertEqual(speech.synthesized, [])
                    self.assertEqual([m["mode"] for m in log.of_type("tts.start")], ["phone"])
                    self.assertEqual([m["mode"] for m in log.of_type("tts.end")], ["phone"])
                    started = log.of_type("chat.turn_started")[0]
                    self.assertEqual(started["transcript"], "语音指令 (3.2s)")
                    self.assertTrue(started["pushHud"])
                    summary = log.of_type("turn.summary")[0]
                    self.assertEqual(summary["answer"], codex.reply)
                    self.assertEqual(summary["transcript"], "语音指令 (3.2s)")
                    # No transcript exists, so Codex gets the utterance itself plus the direct-audio note.
                    self.assertEqual(len(codex.asked), 1)
                    self.assertTrue(codex.asked[0].startswith(VOICE_DIRECT_NOTE))
                    self.assertIn("[用户个人偏好：称呼我为阿杰]", codex.asked[0])
                    self.assertEqual(len(codex.asked_audio), 1)
                    saved = Path(codex.asked_audio[0])
                    self.assertEqual(saved.parent.resolve(), cache.resolve())
                    self.assertTrue(saved.is_file())
                    # The phone paints the lens deck itself: jarvisd must not push a single page for this answer,
                    # while still keeping the pages that REST / MCP page commands address.
                    self.assertEqual(log.of_type("hud.show"), [])
                    self.assertEqual(state.hud_pages, paginate_for_hud(codex.reply)[0])
                    self.assertEqual(state.hud_turn_id, "va1b2c3d")

                    # A retried upload of the same turn is acknowledged and answered exactly once.
                    ws.send_json(upload)
                    time.sleep(0.15)
                    self.assertEqual(len(codex.asked), 1)
                    self.assertEqual(sorted(p.name for p in cache.iterdir()), [saved.name])

    def test_phone_voice_followup_opens_mic_only_after_playback_ends(self) -> None:
        import tempfile

        speech = FakeSpeechEngine()
        codex = VoiceCaptureCodex(reply="服务已经检查完毕，需要我现在帮你重启吗？", split_at="，")
        with tempfile.TemporaryDirectory() as td:
            state = JarvisHubState(token=TEST_TOKEN, speech=speech, codex=codex, audio_cache_dir=Path(td))
            app = create_app(state)
            with TestClient(app) as client:
                with client.websocket_connect(BRIDGE_URL) as ws:
                    log = BridgeLog(ws)
                    ws.send_json(PHONE_DEVICE_STATE)

                    ws.send_json(_upload("vfollow01", format="m4a", durationMs=2100, pushHud=False, audioBase64=_m4a_b64()))
                    tts_end = log.wait_for(lambda m: m["type"] == "tts.end")
                    self.assertIsNotNone(tts_end)
                    _assert_clauses_cover_answer(self, log.of_type("tts.clause"), codex.reply)
                    # Nothing may open the follow-up microphone before the answer has actually been heard.
                    self.assertEqual(log.of_type("mic.start"), [])
                    ws.send_json({"type": "tts.done", "turnId": "vfollow01", "playedMs": 3300})
                    followup = log.wait_for(lambda m: m["type"] == "mic.start")
                    self.assertIsNotNone(followup)
                    self.assertEqual(followup.get("earcon"), "followup")
                    self.assertTrue(followup["autoEndpoint"])
                    self.assertTrue(followup["handsFree"])
                    self.assertIsNotNone(_idle_sync(log, "vfollow01"))

                    # The follow-up turn belongs to the phone too: it only reports a live mic and then drops the turn.
                    mark = log.mark()
                    ws.send_json({"type": "mic.started", "turnId": followup["turnId"], "source": "glasses"})
                    self.assertIsNotNone(
                        log.wait_for(
                            lambda m: m["type"] == "state.sync" and m["state"]["phase"] == "recording" and m["state"]["turnId"] == followup["turnId"]
                        )
                    )
                    time.sleep(0.05)
                    ws.send_json({"type": "mic.cancelled", "turnId": followup["turnId"], "reason": "no_speech"})
                    self.assertIsNotNone(_idle_sync(log, followup["turnId"], after=mark))
                    # The phone draws its own listening prompt and its own "no speech" notice.
                    self.assertEqual(log.of_type("hud.show"), [])
                    self.assertEqual(log.of_type("hud.close"), [])

                    # A silent voice turn (`speak = false`) still reaches Codex as audio, without any speech events.
                    mark = log.mark()
                    ws.send_json(_upload("vsilent01", durationMs=1500, handsFree=False, speak=False, pushHud=False))
                    self.assertIsNotNone(_idle_sync(log, "vsilent01", after=mark))
                    self.assertEqual([m for m in log.of_type("tts.start", mark) + log.of_type("tts.clause", mark) + log.of_type("tts.end", mark)], [])
                    self.assertEqual(len(codex.asked_audio), 2)
                    self.assertTrue(Path(codex.asked_audio[-1]).is_file())
                    self.assertEqual(speech.synthesized, [])
                    self.assertEqual(log.binary_frames, 0)

    def test_chat_audio_http_fallback_and_voice_cache_rotation(self) -> None:
        import os
        import tempfile

        speech = FakeSpeechEngine()
        codex = VoiceCaptureCodex()
        with tempfile.TemporaryDirectory() as td:
            cache = Path(td)
            state = JarvisHubState(token=TEST_TOKEN, speech=speech, codex=codex, audio_cache_dir=cache)
            app = create_app(state)
            url = "/api/v1/chat/audio"
            with TestClient(app) as client:
                self.assertEqual(client.post(url, json={"audioBase64": _wav_b64()}).status_code, 401)
                self.assertEqual(client.post(url, headers=AUTH, json=[1, 2]).status_code, 400)
                bad = client.post(
                    url,
                    headers=AUTH,
                    json={"turnId": "vbad0001", "format": "m4a", "audioBase64": base64.b64encode(b"not an audio container").decode("ascii")},
                ).json()
                self.assertEqual((bad["ok"], bad["error"]), (False, "UNSUPPORTED_AUDIO"))
                empty = client.post(url, headers=AUTH, json={"turnId": "vbad0002", "format": "wav"}).json()
                self.assertEqual((empty["ok"], empty["error"]), (False, "EMPTY_AUDIO"))
                self.assertEqual(codex.asked, [])
                self.assertEqual(sorted(p.name for p in cache.iterdir()), [])

                # Thirty-five older utterances are on disk; the newest upload survives the rotation down to 30 files.
                for i in range(MAX_CACHED_VOICE_FILES + 5):
                    stale = cache / f"utt_stale_{i:02d}.wav"
                    stale.write_bytes(b"RIFF....WAVE")
                    os.utime(stale, (1_600_000_000 + i, 1_600_000_000 + i))
                body = {
                    "turnId": "vhttp001",
                    "format": "m4a",
                    "durationMs": 4200,
                    "handsFree": False,
                    "speak": False,
                    "audioBase64": _m4a_b64(),
                }
                res = client.post(url, headers=AUTH, json=body).json()
                self.assertTrue(res["ok"])
                self.assertEqual((res["phase"], res["turnId"], res["transcript"]), ("thinking", "vhttp001", "语音指令 (4.2s)"))
                for _ in range(200):
                    if codex.asked_audio and state.phase == "idle":
                        break
                    time.sleep(0.02)
                self.assertEqual(state.phase, "idle")
                self.assertEqual(len(codex.asked), 1)
                self.assertTrue(codex.asked[0].startswith(VOICE_DIRECT_NOTE))
                saved = Path(codex.asked_audio[0])
                self.assertEqual(saved.parent.resolve(), cache.resolve())
                self.assertTrue(saved.is_file())
                self.assertEqual(cache.stat().st_mode & 0o777, 0o700)
                self.assertEqual(saved.stat().st_mode & 0o777, 0o600)
                kept = sorted(p.name for p in cache.iterdir())
                self.assertEqual(len(kept), MAX_CACHED_VOICE_FILES)
                self.assertIn(saved.name, kept)
                # The six oldest files are gone (30 kept out of 36), the newer ones remain.
                self.assertEqual(
                    [n for n in kept if n.startswith("utt_stale_")],
                    [f"utt_stale_{i:02d}.wav" for i in range(6, MAX_CACHED_VOICE_FILES + 5)],
                )

                # The HTTP fallback may retry the same upload: it is acknowledged and not answered twice.
                again = client.post(url, headers=AUTH, json=body).json()
                self.assertEqual((again["ok"], again.get("duplicate")), (True, True))
                self.assertEqual(len(codex.asked), 1)

    def test_phone_owned_turn_control_watchdog_and_hud_cursor_sync(self) -> None:
        import tempfile

        speech = FakeSpeechEngine()
        codex = FakeCodexHub()
        with tempfile.TemporaryDirectory() as td:
            state = JarvisHubState(token=TEST_TOKEN, speech=speech, codex=codex, audio_cache_dir=Path(td))
            app = create_app(state)
            with TestClient(app) as client:
                with client.websocket_connect(BRIDGE_URL) as ws:
                    log = BridgeLog(ws)
                    ws.send_json(PHONE_DEVICE_STATE)

                    # 1. Watch double-pinch on a phone-owned turn: the phone holds the audio, so it is asked to finish it.
                    ws.send_json({"type": "mic.local_start", "turnId": "vctl0001", "source": "phone", "handsFree": False, "autoEndpoint": False})
                    self.assertIsNotNone(
                        log.wait_for(lambda m: m["type"] == "state.sync" and m["state"]["phase"] == "starting" and m["state"]["turnId"] == "vctl0001")
                    )
                    ws.send_json({"type": "mic.started", "turnId": "vctl0001", "source": "phone"})
                    self.assertIsNotNone(
                        log.wait_for(lambda m: m["type"] == "state.sync" and m["state"]["phase"] == "recording" and m["state"]["turnId"] == "vctl0001")
                    )
                    stop_res = client.post("/api/v1/talk/stop", headers=AUTH).json()
                    self.assertEqual(stop_res["phase"], "recording")
                    self.assertEqual([m["turnId"] for m in log.of_type("mic.stop")], ["vctl0001"])
                    ws.send_json({"type": "mic.cancelled", "turnId": "vctl0001", "reason": "cancelled"})
                    self.assertIsNotNone(_idle_sync(log, "vctl0001"))

                    # 2. A turn jarvisd starts hands the endpointing parameters to the phone and paints no listening prompt.
                    ws.send_json({"type": "button.start", "source": "phone", "autoEndpoint": False})
                    mic_start = log.wait_for(lambda m: m["type"] == "mic.start")
                    self.assertIsNotNone(mic_start)
                    self.assertEqual(mic_start["source"], "phone")
                    self.assertFalse(mic_start["autoEndpoint"])
                    self.assertFalse(mic_start["handsFree"])
                    ws.send_json({"type": "mic.started", "turnId": mic_start["turnId"], "source": "phone"})
                    self.assertIsNotNone(
                        log.wait_for(lambda m: m["type"] == "state.sync" and m["state"]["phase"] == "recording" and m["state"]["turnId"] == mic_start["turnId"])
                    )
                    time.sleep(0.1)
                    self.assertEqual(log.of_type("hud.show"), [])
                    cancel_res = client.post("/api/v1/talk/cancel", headers=AUTH).json()
                    self.assertEqual(cancel_res["phase"], "idle")
                    self.assertIsNotNone(log.wait_for(lambda m: m["type"] == "mic.cancel" and m["turnId"] == mic_start["turnId"]))

                    # 3. No PCM flows for a phone-owned turn, so a phone that stops reporting is timed out.
                    state.direct_turn_watchdog_sec = 0.2
                    ws.send_json({"type": "mic.local_start", "turnId": "vwatch001", "source": "phone"})
                    self.assertIsNotNone(
                        log.wait_for(lambda m: m["type"] == "state.sync" and m["state"]["phase"] == "starting" and m["state"]["turnId"] == "vwatch001")
                    )
                    self.assertIsNotNone(_idle_sync(log, "vwatch001", timeout=3))
                    self.assertIsNotNone(log.wait_for(lambda m: m["type"] == "mic.cancel" and m["turnId"] == "vwatch001", timeout=1))
                    state.direct_turn_watchdog_sec = 135.0

                    # 4. The phone paginates the deck itself: its cursor is mirrored, page commands address that cursor.
                    deck_text = "\n".join(f"第{i}条：光波导镜片多页自动排版与语音同步翻页的验证文本。" for i in range(1, 10))
                    pages, _ = paginate_for_hud(deck_text)
                    ws.send_json({"type": "chat.hud", "text": deck_text})
                    for _ in range(200):
                        if len(state.hud_pages) == len(pages):
                            break
                        time.sleep(0.02)
                    self.assertEqual(len(state.hud_pages), len(pages))
                    self.assertGreater(len(pages), 2)
                    # The phone already painted it with its own line breaks: jarvisd never repaints this deck.
                    self.assertEqual(log.of_type("hud.show"), [])
                    ws.send_json({"type": "hud.local_page", "turnId": "hud-local", "pageIndex": 2, "pageCount": len(pages)})
                    for _ in range(200):
                        if state.hud_page_index == 2:
                            break
                        time.sleep(0.02)
                    self.assertEqual(state.hud_page_index, 2)
                    self.assertTrue(state.hud_showing_deck)
                    nav = client.post("/api/v1/hud/page", headers=AUTH, json={"action": "first"}).json()
                    self.assertEqual((nav["ok"], nav["pageIndex"], nav["pageCount"]), (True, 0, len(pages)))
                    page_msg = log.wait_for(lambda m: m["type"] == "hud.show" and m.get("pageAction") == "first")
                    self.assertIsNotNone(page_msg)
                    self.assertEqual((page_msg["pageIndex"], page_msg["pageCount"]), (0, len(pages)))

                    # 5. A barge-in promoted on the phone interrupts the speaking turn and is live at once.
                    state.phase = "speaking"
                    state.turn_id = "vspeaking"
                    state.active_turn_task = None
                    ws.send_json(
                        {
                            "type": "mic.local_start",
                            "turnId": "vbarge001",
                            "source": "phone",
                            "handsFree": True,
                            "autoEndpoint": True,
                            "barge": True,
                            "speakingTurnId": "vspeaking",
                        }
                    )
                    self.assertIsNotNone(log.wait_for(lambda m: m["type"] == "tts.interrupt"))
                    self.assertIsNotNone(
                        log.wait_for(lambda m: m["type"] == "state.sync" and m["state"]["phase"] == "recording" and m["state"]["turnId"] == "vbarge001")
                    )
                    ws.send_json({"type": "mic.cancelled", "turnId": "vbarge001", "reason": "cancelled"})
                    self.assertIsNotNone(_idle_sync(log, "vbarge001"))

                    # Nothing in this whole exchange moved a single audio byte.
                    self.assertEqual(log.binary_frames, 0)
                    self.assertEqual(speech.synthesized, [])
                    self.assertEqual(codex.asked, [])

                    # 6. A bridge that reports neither capability is served exactly as before.
                    state.device["ttsEngine"] = None
                    state.device["audioInput"] = None
                    self.assertFalse(state.phone_owns_tts())
                    self.assertFalse(state.phone_owns_voice_input())

    def test_phone_edge_replays_bubbles_and_fast_replies_as_text_clauses(self) -> None:
        import tempfile

        speech = FakeSpeechEngine()
        codex = FakeCodexHub()
        with tempfile.TemporaryDirectory() as td:
            state = JarvisHubState(token=TEST_TOKEN, speech=speech, codex=codex, audio_cache_dir=Path(td))
            app = create_app(state)
            with TestClient(app) as client:
                with client.websocket_connect(BRIDGE_URL) as ws:
                    log = BridgeLog(ws)
                    ws.send_json(PHONE_DEVICE_STATE)

                    # 1. Tapping a chat bubble: the phone synthesizes the whole sentence locally.
                    replay = "已经保存到相册了，随时可以查看。"
                    ws.send_json({"type": "chat.speak", "text": replay})
                    tts_start = log.wait_for(lambda m: m["type"] == "tts.start")
                    self.assertIsNotNone(tts_start)
                    self.assertEqual((tts_start["mode"], tts_start["pushHud"]), ("phone", False))
                    tts_end = log.wait_for(lambda m: m["type"] == "tts.end")
                    self.assertIsNotNone(tts_end)
                    _assert_clauses_cover_answer(self, log.of_type("tts.clause"), replay)
                    self.assertEqual(state.phase, "speaking")
                    ws.send_json({"type": "tts.done", "turnId": tts_start["turnId"], "playedMs": 2100})
                    self.assertIsNotNone(_idle_sync(log, tts_start["turnId"]))

                    # 2. A zero-LLM hardware answer takes the same text-only path.
                    mark = log.mark()
                    ws.send_json({"type": "chat.send", "text": "眼镜电量", "speak": True, "pushHud": False})
                    summary = log.wait_for(lambda m: m["type"] == "turn.summary", after=mark, timeout=8)
                    self.assertIsNotNone(summary)
                    self.assertIn("百分之88", summary["answer"])
                    fast_end = log.wait_for(lambda m: m["type"] == "tts.end", after=mark)
                    self.assertIsNotNone(fast_end)
                    _assert_clauses_cover_answer(self, log.of_type("tts.clause", after=mark), summary["answer"])
                    self.assertEqual([m["mode"] for m in log.of_type("tts.start", after=mark)], ["phone"])
                    ws.send_json({"type": "tts.done", "turnId": fast_end["turnId"], "playedMs": 1800})
                    self.assertIsNotNone(_idle_sync(log, fast_end["turnId"], after=mark))

                    # 3. HTTP POST /api/v1/chat/speak enters `speaking`, waits for `tts.done`, and resets to `idle` + sync.
                    mark = log.mark()
                    http_replay = "通过 HTTP 接口触发的气泡重播。"
                    r_speak = client.post("/api/v1/chat/speak", headers=AUTH, json={"text": http_replay}).json()
                    self.assertTrue(r_speak["ok"])
                    http_start = log.wait_for(lambda m: m["type"] == "tts.start", after=mark)
                    self.assertIsNotNone(http_start)
                    self.assertTrue(http_start["turnId"].startswith("replay-"))
                    self.assertIsNotNone(
                        log.wait_for(
                            lambda m: m["type"] == "state.sync"
                            and m["state"]["phase"] == "speaking"
                            and m["state"]["turnId"] == http_start["turnId"],
                            after=mark,
                        )
                    )
                    http_end = log.wait_for(lambda m: m["type"] == "tts.end" and m["turnId"] == http_start["turnId"], after=mark)
                    self.assertIsNotNone(http_end)
                    _assert_clauses_cover_answer(self, log.of_type("tts.clause", after=mark), http_replay)
                    ws.send_json({"type": "tts.done", "turnId": http_start["turnId"], "playedMs": 900})
                    self.assertIsNotNone(_idle_sync(log, http_start["turnId"], after=mark))

                    # 4. MCP `/internal/glasses/speak` enters `speaking`, streams phone clauses, and cleanly returns `idle` on `tts.done`.
                    mark = log.mark()
                    mcp_text = "日程提醒：十分钟后开始架构评审。"

                    def ack_mcp_tts() -> None:
                        st = log.wait_for(lambda m: m["type"] == "tts.start" and m["turnId"].startswith("mcp-"), after=mark)
                        if st is not None:
                            log.wait_for(lambda m: m["type"] == "tts.end" and m["turnId"] == st["turnId"], after=mark)
                            ws.send_json({"type": "tts.done", "turnId": st["turnId"], "playedMs": 800})

                    t_ack = threading.Thread(target=ack_mcp_tts, daemon=True)
                    t_ack.start()
                    r_mcp = client.post(
                        "/internal/glasses/speak",
                        headers=AUTH,
                        json={"text": mcp_text, "voiceId": "yunxi"},
                    ).json()
                    t_ack.join(timeout=3)
                    self.assertTrue(r_mcp["ok"])
                    mcp_starts = log.of_type("tts.start", after=mark)
                    self.assertEqual(len(mcp_starts), 1)
                    mcp_tid = mcp_starts[0]["turnId"]
                    self.assertEqual((mcp_starts[0]["mode"], mcp_starts[0]["voiceId"]), ("phone", "yunxi"))
                    self.assertIsNotNone(
                        log.wait_for(
                            lambda m: m["type"] == "state.sync"
                            and m["state"]["phase"] == "speaking"
                            and m["state"]["turnId"] == mcp_tid,
                            after=mark,
                        )
                    )
                    self.assertIsNotNone(_idle_sync(log, mcp_tid, after=mark))

                    # 5. Missing `tts.done` (timeout) and mid-playback interrupt both recover cleanly to `idle` without hanging.
                    orig_timeout = state.phone_tts_done_base_timeout_sec
                    state.phone_tts_done_base_timeout_sec = 0.05
                    try:
                        mark = log.mark()
                        ws.send_json({"type": "chat.speak", "text": "短句"})
                        to_start = log.wait_for(lambda m: m["type"] == "tts.start", after=mark)
                        self.assertIsNotNone(to_start)
                        # No `tts.done` sent: bounded timeout (~0.05 + 2*0.30 = 0.65s) restores `idle` and syncs state.
                        self.assertIsNotNone(_idle_sync(log, to_start["turnId"], after=mark, timeout=3.0))
                    finally:
                        state.phone_tts_done_base_timeout_sec = orig_timeout

                    mark = log.mark()
                    ws.send_json({"type": "voice.set", "voiceId": "xiaoyi", "ttsMode": "auto", "preview": True})
                    prev_start = log.wait_for(lambda m: m["type"] == "tts.start" and m["turnId"].startswith("preview-"), after=mark)
                    self.assertIsNotNone(prev_start)
                    self.assertIsNotNone(
                        log.wait_for(
                            lambda m: m["type"] == "state.sync"
                            and m["state"]["phase"] == "speaking"
                            and m["state"]["turnId"] == prev_start["turnId"],
                            after=mark,
                        )
                    )
                    # Interrupt immediately without waiting 20s timeout
                    r_int = client.post("/api/v1/talk/interrupt", headers=AUTH).json()
                    self.assertEqual(r_int["phase"], "idle")
                    self.assertIsNotNone(log.wait_for(lambda m: m["type"] == "tts.interrupt", after=mark))

                    self.assertEqual(log.binary_frames, 0)
                    self.assertEqual(speech.synthesized, [])
                    self.assertEqual(codex.asked, [])

    def test_phone_clause_splitter_covers_the_answer_without_breaking_markdown(self) -> None:
        def check_cover(test: unittest.TestCase, clauses: list[tuple[int, str, int, int]], answer: str) -> list[str]:
            self.assertEqual([c[0] for c in clauses], list(range(len(clauses))))
            self.assertEqual("".join(c[1] for c in clauses), answer)
            cursor = 0
            for _, piece, start, end in clauses:
                self.assertEqual((start, end), (cursor, cursor + len(piece)))
                cursor = end
            return [piece for _, piece, _, _ in clauses]

        reply = (
            "## 今日安排\n\n**上午**：九点和产品同学过一遍 `Jarvis` 的发布清单，确认没有遗漏。\n"
            "- 下午：三点上线，四点复盘，五点同步给所有相关同学。\n"
            "会议定在 15:30，记得带上 [笔记本电脑](https://example.com/a?b=1&c=2) 和 **充电器**，另外把 `deploy.sh` 也带上。\n"
            "```kotlin\nval ok = check(a?.b)\nif (!ok) { retry() }\n```\n以上就是全部。"
        )
        whole = split_phone_clauses(reply)
        self.assertGreaterEqual(len(whole), 4)
        self.assertLessEqual(len(whole[0][1]), 34)

        # The same answer arriving in uneven token bursts must still be covered exactly once.
        stream = PhoneClauseStream()
        streamed: list[tuple[int, str, int, int]] = []
        pos = 0
        while pos < len(reply):
            step = (pos % 7) + 1
            streamed += stream.feed(reply[pos : pos + step])
            pos += step
        streamed += stream.flush()

        for pieces in (check_cover(self, whole, reply), check_cover(self, streamed, reply)):
            self.assertTrue(all(len(piece) <= 88 for piece in pieces))
            for piece in pieces:
                # Code spans, fences and bold runs are opened and closed inside one clause, never across two.
                self.assertEqual(piece.count("`") % 2, 0, piece)
                self.assertEqual(piece.count("**") % 2, 0, piece)
            for span in ("[笔记本电脑](https://example.com/a?b=1&c=2)", "**充电器**", "`deploy.sh`", "`Jarvis`", "**上午**"):
                self.assertTrue(any(span in piece for piece in pieces), span)
            self.assertFalse(any(piece.rstrip().endswith("15:") for piece in pieces))

        self.assertEqual(next_phone_clause_end("好的，已经帮你记下了。", first=True, eof=False), 11)
        self.assertEqual(next_phone_clause_end("好的，已经帮你记下", first=True, eof=False), 0)
        self.assertEqual(next_phone_clause_end("好的，已经帮你记下", first=True, eof=True), 9)
        # Later clauses wait until a sentence has enough substance to be worth a synthesizer round trip.
        self.assertEqual(next_phone_clause_end("好的，已经帮你记下了。", first=False, eof=False), 0)
        self.assertEqual(next_phone_clause_end("好的，已经帮你记下了。", first=False, eof=True), 11)
        link = "会议定在 15:30，记得带上 [笔记本电脑](https://example.com/a?b=1&c=2) 和充电器。"
        cut = next_phone_clause_end(link, first=True, eof=False)
        self.assertGreater(cut, 0)
        self.assertLessEqual(cut, link.index("["))
        self.assertEqual(next_phone_clause_end("字" * 300, first=False, eof=False), 88)
        self.assertEqual(next_phone_clause_end("Sure thing. I have notified the frontend session.", first=True, eof=False), len("Sure thing."))
        # Leading whitespace of the stream is not part of the stripped answer's coordinate space.
        padded = PhoneClauseStream()
        clauses = padded.feed("  \n\n  好的，已经帮你记下了。") + padded.flush()
        self.assertEqual([(c[1], c[2], c[3]) for c in clauses], [("好的，已经帮你记下了。", 0, 11)])

    def test_codex_hub_attaches_local_audio_and_labels_voice_turns(self) -> None:
        import asyncio
        import tempfile
        import types
        from codex_hub import CodexHub

        self.assertEqual(strip_system_context_notes(VOICE_DIRECT_NOTE + "\n\n[用户个人偏好：称呼我为阿杰]"), ("", True))
        self.assertEqual(
            strip_system_context_notes(
                VOICE_DIRECT_NOTE
                + "\n\n[系统已秒级命中你刚按眼镜实体快门同步过来的高清照片并附在本消息中（captureId=c1）。]"
                + "\n\n[用户个人偏好：回答风格[简洁]，称呼我为阿杰]"
            ),
            ("", True),
        )
        self.assertEqual(
            strip_system_context_notes(
                "[用户在你思考期间异步补拍了 1 张眼镜第一视角画面（captureId=steer1），请结合最新画面继续回答。]"
            ),
            ("", True),
        )
        self.assertFalse(has_visual_context_note(VOICE_DIRECT_NOTE + "\n\n[用户个人偏好：称呼我为阿杰]"))
        self.assertTrue(
            has_visual_context_note(
                VOICE_DIRECT_NOTE + "\n\n[系统已秒级命中你刚按眼镜实体快门同步过来的高清照片并附在本消息中（captureId=c1）。]"
            )
        )
        self.assertEqual(
            strip_system_context_notes("看看桌面上是什么\n\n[系统自动抓拍已完成：当前视角高清照片已直接附在本消息中（captureId=c1）。]"),
            ("看看桌面上是什么", True),
        )
        self.assertEqual(strip_system_context_notes("普通问题"), ("普通问题", False))

        def async_value(value):
            async def _value():
                return value

            return _value

        class RecordingConn:
            def __init__(self) -> None:
                self.calls: list[tuple[str, dict]] = []
                self._publish = None

            def subscribe(self, callback):
                self._publish = callback
                return lambda: None

            async def call(self, method, params, timeout=None):
                self.calls.append((method, params))
                if method == "turn/start":
                    self._publish(
                        {"method": "item/agentMessage/delta", "params": {"threadId": params["threadId"], "turnId": "turn-1", "delta": "好的。"}}
                    )
                    self._publish(
                        {"method": "turn/completed", "params": {"threadId": params["threadId"], "turn": {"id": "turn-1", "status": "completed"}}}
                    )
                    return {"turn": {"id": "turn-1"}}
                return {}

        async def ask(conn: RecordingConn, **kwargs) -> str:
            hub = types.SimpleNamespace(active_turn_id=None, conn=conn)
            hub._turn_lock = asyncio.Lock()
            hub.ensure_master_thread = async_value({"thread_id": "thread-jarvis-master-01"})
            return await CodexHub.ask_master(hub, VOICE_DIRECT_NOTE, **kwargs)

        with tempfile.TemporaryDirectory() as td:
            audio = Path(td) / "utt_1.m4a"
            image = Path(td) / "a.jpg"
            conn = RecordingConn()
            self.assertEqual(asyncio.run(ask(conn, local_audio_path=str(audio), local_image_paths=[str(image)])), "好的。")
            self.assertEqual(
                [params for method, params in conn.calls if method == "turn/start"][0]["input"],
                [
                    {"type": "text", "text": VOICE_DIRECT_NOTE},
                    {"type": "localImage", "path": str(image)},
                    {"type": "localAudio", "path": str(audio)},
                ],
            )
            plain = RecordingConn()
            asyncio.run(ask(plain))
            self.assertEqual([i["type"] for i in [params for method, params in plain.calls if method == "turn/start"][0]["input"]], ["text"])

        thread = {
            "turns": [
                {
                    "id": "turn-a",
                    "status": "completed",
                    "items": [
                        {
                            "type": "userMessage",
                            "content": [
                                {"type": "text", "text": VOICE_DIRECT_NOTE},
                                {"type": "localAudio", "path": "/voice/utt_1.m4a"},
                            ],
                        },
                        {"type": "agentMessage", "text": "好的，已记下。"},
                    ],
                },
                {
                    "id": "turn-b",
                    "status": "completed",
                    "items": [
                        {
                            "type": "userMessage",
                            "content": [
                                {"type": "text", "text": "看看桌面上是什么\n\n[系统自动抓拍已完成：当前视角高清照片已直接附在本消息中（captureId=c1）。]"}
                            ],
                        },
                        {"type": "agentMessage", "text": "有一台笔记本电脑。"},
                    ],
                },
                {
                    "id": "turn-c",
                    "status": "failed",
                    "items": [{"type": "userMessage", "content": [{"type": "localAudio", "path": "/voice/utt_2.m4a"}]}],
                },
                {
                    "id": "turn-d",
                    "status": "completed",
                    "items": [
                        {
                            "type": "userMessage",
                            "content": [
                                {
                                    "type": "text",
                                    "text": (
                                        VOICE_DIRECT_NOTE
                                        + "\n\n[用户在对话过程中通过手环/眼镜纯后台异步拍摄并附上了 1 帧第一视角高清画面（captureIds=c2）。]"
                                        + "\n\n[用户个人偏好：称呼我为先生]"
                                    ),
                                },
                                {"type": "localImage", "path": "/tmp/c2_hd.jpg"},
                                {"type": "localAudio", "path": "/voice/utt_3.m4a"},
                            ],
                        },
                        {
                            "type": "userMessage",
                            "content": [
                                {
                                    "type": "text",
                                    "text": "[用户在你思考期间异步补拍了 1 张眼镜第一视角画面（captureId=c3），请结合最新画面继续回答。]",
                                },
                                {"type": "localImage", "path": "/tmp/c3_hd.jpg"},
                            ],
                        },
                        {"type": "agentMessage", "text": "桌面上有一台显示器。"},
                    ],
                },
                {
                    "id": "turn-e",
                    "status": "completed",
                    "items": [
                        {
                            "type": "userMessage",
                            "content": [
                                {"type": "text", "text": VOICE_DIRECT_NOTE + "\n\n[用户个人偏好：称呼我为先生]"},
                                {"type": "localAudio", "path": "/voice/utt_4.m4a"},
                            ],
                        },
                        {"type": "agentMessage", "text": "先生你好。"},
                    ],
                },
            ]
        }

        class HistoryConn:
            async def call(self, method, params, timeout=None):
                return {"thread": thread}

        hub = types.SimpleNamespace(conn=HistoryConn(), ensure_master_thread=async_value({"thread_id": "thread-jarvis-master-01"}))
        hist = asyncio.run(CodexHub.read_master_history(hub))
        # A spoken turn is labelled in the bubble instead of exposing internal notes (even with images, profile notes,
        # or hot-steered mid-turn frames); a voice+profile turn without photos is NOT marked as visual context.
        self.assertEqual(
            [t["question"] for t in hist["turns"]],
            [VOICE_TURN_LABEL, "看看桌面上是什么", VOICE_TURN_LABEL, VOICE_TURN_LABEL, VOICE_TURN_LABEL],
        )
        self.assertEqual([t["hasAudio"] for t in hist["turns"]], [True, False, True, True, True])
        self.assertEqual([t["hasVisualContext"] for t in hist["turns"]], [False, True, False, True, False])
        self.assertEqual(len(hist["turns"][3]["images"]), 2)

    def test_voice_cache_lives_outside_the_repository(self) -> None:
        import tempfile

        repo = REPO_ROOT.resolve()
        for candidate in (AUDIO_CACHE_DIR, resolve_audio_cache_dir()):
            resolved = Path(candidate).expanduser().resolve()
            self.assertNotEqual(resolved, repo)
            self.assertNotIn(repo, resolved.parents)
            self.assertEqual(resolved.name, "audio_cache")
        self.assertEqual(resolve_audio_cache_dir(Path(tempfile.gettempdir())), Path(tempfile.gettempdir()) / "audio_cache")
        # An Application Support override that points into the checkout falls back to the system temp directory.
        inside = resolve_audio_cache_dir(repo / "tmp_app_support")
        self.assertNotIn(repo, Path(inside).resolve().parents)
        self.assertNotEqual(Path(inside).resolve(), repo)

    def test_on_activity_flushes_transitional_clause_and_multi_item_codex_deltas(self) -> None:
        import asyncio
        import tempfile
        import types
        from codex_hub import CodexHub

        # 1. Chinese ellipsis (`…` and `……`) cuts transitional sentences immediately without leaving orphan `…`.
        self.assertEqual(next_phone_clause_end("我查查今晚北京还有哪些活动…", first=True, eof=False), 14)
        self.assertEqual(next_phone_clause_end("我查查今晚北京还有哪些活动……", first=True, eof=False), 15)
        self.assertEqual(phrase_boundary("我查查今晚北京还有哪些活动…", first_chunk=True), 14)
        self.assertEqual(phrase_boundary("我查查今晚北京还有哪些活动……今晚有三场演出。", first_chunk=True), 15)

        # 2. PhoneClauseStream mid-turn flush(final=False) preserves trailing inter-sentence whitespace offsets.
        mid_stream = PhoneClauseStream()
        self.assertEqual(mid_stream.feed("我查查今晚北京还有哪些活动  "), [])
        self.assertEqual(mid_stream.flush(final=False), [(0, "我查查今晚北京还有哪些活动", 0, 13)])
        self.assertEqual(mid_stream.feed("今晚有三场演出。") + mid_stream.flush(final=True), [(1, "  今晚有三场演出。", 13, 23)])

        nl_stream = PhoneClauseStream()
        self.assertEqual(nl_stream.feed("我查查今晚北京还有哪些活动\n\n"), [(0, "我查查今晚北京还有哪些活动\n", 0, 14)])
        self.assertEqual(nl_stream.flush(final=False), [])
        self.assertEqual(nl_stream.feed("今晚有三场演出。") + nl_stream.flush(final=True), [(1, "\n今晚有三场演出。", 14, 23)])

        # 3. End-to-end phone_edge turn: short transitional sentence (<26 chars, no period) is flushed to the phone
        # at 0ms when `on_activity` starts a slow tool search, BEFORE the tool sleep finishes.
        tool_finished = threading.Event()
        expected_answer = "我查查今晚北京还有哪些活动\n\n今晚有三场演出。"

        class TransitionalToolCodex(FakeCodexHub):
            async def ask_master(
                self,
                text: str,
                *,
                local_image_path=None,
                local_image_paths=None,
                local_audio_path=None,
                on_delta=None,
                on_activity=None,
            ) -> str:
                self.asked.append(text)
                if on_delta:
                    await on_delta("我查查今晚北京还有哪些活动")
                if on_activity:
                    await on_activity("正在检索网页")
                await asyncio.sleep(0.32)
                tool_finished.set()
                if on_delta:
                    await on_delta("\n\n今晚有三场演出。")
                return expected_answer

        speech = FakeSpeechEngine()
        codex = TransitionalToolCodex()
        with tempfile.TemporaryDirectory() as td:
            state = JarvisHubState(token=TEST_TOKEN, speech=speech, codex=codex, audio_cache_dir=Path(td))
            app = create_app(state)
            with TestClient(app) as client:
                with client.websocket_connect(BRIDGE_URL) as ws:
                    log = BridgeLog(ws)
                    ws.send_json(PHONE_DEVICE_STATE)

                    ws.send_json(_upload("vtrans01", durationMs=2000, pushHud=True))
                    first_clause = log.wait_for(
                        lambda m: m["type"] == "tts.clause" and m.get("index") == 0,
                        timeout=0.22,
                    )
                    # Clause 0 MUST arrive while the 0.32s tool search is still running!
                    self.assertIsNotNone(first_clause)
                    self.assertFalse(tool_finished.is_set())
                    assert first_clause is not None
                    self.assertEqual(
                        (first_clause["text"], first_clause["charStart"], first_clause["charEnd"]),
                        ("我查查今晚北京还有哪些活动", 0, 13),
                    )

                    tts_end = log.wait_for(lambda m: m["type"] == "tts.end", timeout=3.0)
                    self.assertIsNotNone(tts_end)
                    self.assertTrue(tool_finished.is_set())
                    clauses = log.of_type("tts.clause")
                    self.assertEqual(len(clauses), 2)
                    self.assertEqual(
                        (clauses[1]["index"], clauses[1]["text"], clauses[1]["charStart"], clauses[1]["charEnd"]),
                        (1, "\n\n今晚有三场演出。", 13, 23),
                    )
                    _assert_clauses_cover_answer(self, clauses, expected_answer)
                    ws.send_json({"type": "tts.done", "turnId": "vtrans01", "playedMs": 2600})
                    self.assertIsNotNone(_idle_sync(log, "vtrans01"))
                    self.assertEqual(log.binary_frames, 0)
                    self.assertEqual(speech.synthesized, [])

                    # Legacy server-side TTS path (`phone_stream is None`) also flushes `pending_buf` during `on_activity`.
                    tool_finished.clear()
                    ws.send_json({"type": "device.state", "glassesConnected": True, "ttsEngine": None, "audioInput": None})
                    for _ in range(50):
                        if not state.phone_owns_tts():
                            break
                        time.sleep(0.01)
                    mark = log.mark()
                    client.post("/api/v1/chat/send", headers=AUTH, json={"text": "查查北京今晚活动", "speak": True, "pushHud": False})
                    deadline = time.time() + 0.22
                    while time.time() < deadline and not speech.synthesized:
                        time.sleep(0.01)
                    self.assertEqual(speech.synthesized[:1], ["我查查今晚北京还有哪些活动"])
                    self.assertFalse(tool_finished.is_set())
                    self.assertIsNotNone(
                        log.wait_for(lambda m: m["type"] == "state.sync" and m["state"]["phase"] == "idle", after=mark, timeout=5.0)
                    )
                    self.assertGreaterEqual(len(speech.synthesized), 2)

        # 4. CodexHub.ask_master inserts a clean paragraph break between pre-tool and post-tool agentMessage items.
        class MultiItemConn:
            def __init__(self) -> None:
                self._publish = None

            def subscribe(self, callback):
                self._publish = callback
                return lambda: None

            async def call(self, method, params, timeout=None):
                if method == "turn/start":
                    tid = params["threadId"]
                    self._publish({"method": "item/started", "params": {"threadId": tid, "turnId": "t-2", "item": {"id": "m-1", "type": "agentMessage"}}})
                    self._publish({"method": "item/agentMessage/delta", "params": {"threadId": tid, "turnId": "t-2", "itemId": "m-1", "delta": "我查查今晚北京还有哪些活动"}})
                    self._publish({"method": "item/completed", "params": {"threadId": tid, "turnId": "t-2", "item": {"id": "m-1", "type": "agentMessage", "text": "我查查今晚北京还有哪些活动"}}})
                    self._publish({"method": "item/started", "params": {"threadId": tid, "turnId": "t-2", "item": {"id": "w-1", "type": "webSearch"}}})
                    self._publish({"method": "item/completed", "params": {"threadId": tid, "turnId": "t-2", "item": {"id": "w-1", "type": "webSearch"}}})
                    self._publish({"method": "item/started", "params": {"threadId": tid, "turnId": "t-2", "item": {"id": "m-2", "type": "agentMessage"}}})
                    self._publish({"method": "item/agentMessage/delta", "params": {"threadId": tid, "turnId": "t-2", "itemId": "m-2", "delta": "今晚有三场演出。"}})
                    self._publish({"method": "item/completed", "params": {"threadId": tid, "turnId": "t-2", "item": {"id": "m-2", "type": "agentMessage", "text": "今晚有三场演出。"}}})
                    self._publish({"method": "turn/completed", "params": {"threadId": tid, "turn": {"id": "t-2", "status": "completed"}}})
                    return {"turn": {"id": "t-2"}}
                return {}

        seen_deltas: list[str] = []
        seen_activities: list[str] = []

        async def record_delta(d: str) -> None:
            seen_deltas.append(d)

        async def record_act(a: str) -> None:
            seen_activities.append(a)

        async def run_multi_item() -> str:
            async def _ensure():
                return {"thread_id": "thread-jarvis-master-01"}

            hub = types.SimpleNamespace(active_turn_id=None, conn=MultiItemConn(), _turn_lock=asyncio.Lock(), ensure_master_thread=_ensure)
            return await CodexHub.ask_master(hub, "今晚北京有什么活动", on_delta=record_delta, on_activity=record_act)

        ans = asyncio.run(run_multi_item())
        self.assertEqual(ans, "我查查今晚北京还有哪些活动\n\n今晚有三场演出。")
        self.assertEqual("".join(seen_deltas), ans)
        self.assertEqual(seen_activities, ["正在检索网页"])


if __name__ == "__main__":
    unittest.main()
