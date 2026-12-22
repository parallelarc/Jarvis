"""Unit and integration tests for Jarvis v2 Hub (jarvisd, speech segmentation, Watch toggle, Android WS bridge, and Codex RPC)."""
from __future__ import annotations

import base64
import json
import unittest

import numpy as np
from starlette.testclient import TestClient

from jarvisd import JarvisHubState, create_app
from speech_engine import SpeechEngine, phrase_boundary, summarize_for_hud


class FakeSpeechEngine(SpeechEngine):
    def __init__(self) -> None:
        super().__init__(load_models=False)
        self.partial_text = "看看前端会话测试跑完没有"
        self.final_text = "看看前端会话测试跑完没有。"
        self.synthesized: list[str] = []

    def decode_online(self, stream, samples, *, finish=False) -> str:
        return self.partial_text

    def transcribe_offline(self, samples: np.ndarray) -> str:
        return self.final_text

    def synthesize_stream(self, text: str, emit_pcm24k, cancelled) -> None:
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
        self.asked: list[str] = []

    async def ensure_master_thread(self) -> dict:
        return {"thread_id": self.master_thread_id, "name": self.master_name, "cwd": self.master_cwd}

    async def bind_master_thread(self, thread_id: str) -> dict:
        self.master_thread_id = thread_id
        return {"thread_id": self.master_thread_id, "name": self.master_name, "cwd": self.master_cwd}

    async def interrupt_master(self) -> bool:
        return True

    async def ask_master(self, text: str, *, local_image_path=None, on_delta=None, on_activity=None) -> str:
        self.asked.append(text)
        if on_activity:
            await on_activity("正在调用工具")
        reply = "前端会话的单测已经全部通过。没有发现报错。"
        if on_delta:
            for ch in ("前端会话的单测已经全部通过。", "没有发现报错。"):
                await on_delta(ch)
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


if __name__ == "__main__":
    unittest.main()
