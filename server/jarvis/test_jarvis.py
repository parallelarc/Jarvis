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
    PHOTO_CACHE_DIR,
    REPO_ROOT,
    JarvisHubState,
    PhoneClauseStream,
    _parse_tailscale_status_ips,
    create_app,
    image_min_side,
    is_tailscale_ip,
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


def _fake_sof0_jpeg(w: int, h: int) -> bytes:
    sof0 = bytes([0xFF, 0xC0, 0x00, 0x0B, 0x08, (h >> 8) & 0xFF, h & 0xFF, (w >> 8) & 0xFF, w & 0xFF, 0x01, 0x01, 0x11, 0x00])
    return b"\xff\xd8" + sof0 + b"\xff\xd9"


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
        self.master_cwd = "/Users/example/Projects"
        self.reasoning_effort = "medium"
        self.active_turn_id: str | None = None
        self.asked: list[str] = []
        self.asked_images: list[list[str]] = []
        self.steered_images: list[tuple[str, list[str]]] = []
        self.recorded_turns: list[dict] = []

    def set_reasoning_effort(self, effort: str) -> str:
        self.reasoning_effort = effort
        return effort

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
        on_accepted=None,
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


class CodexQuestionSocket:
    """Drive the real daemon reader and turn loop without an external action."""

    def __init__(self):
        import asyncio
        self.messages = asyncio.Queue()
        self.calls = []
        self.replies = []
        self.resolved = threading.Event()
        self.params = {"threadId": "master", "turnId": "active"}
        self.items = []
        self.fail_steer = False
        self.finish_on_update = False
        self.native = True
        self.options = None
        self.started = threading.Event()

    async def __aiter__(self):
        while True:
            msg = await self.messages.get()
            if msg is None:
                return
            yield json.dumps(msg)

    def event(self, method, **params):
        self.messages.put_nowait({"method": method, "params": {"threadId": "master", **params}})

    async def send(self, raw):
        msg = json.loads(raw)
        method = msg.get("method")
        if not method:
            self.replies.append(msg)
            self.resolved.set()
            if "result" in msg:
                self.event("item/agentMessage/delta", turnId="active", delta="我听到了。")
                self.items.append({"type": "agentMessage", "text": "我听到了。"})
            self.event("turn/completed", turn={"id": "active", "status": "completed"})
            return
        self.calls.append(msg)
        data = {}
        if method == "turn/start":
            data = {"turn": {"id": "active"}}
            self.items.append({"type": "userMessage", "content": msg["params"]["input"]})
        elif method == "turn/steer":
            if self.fail_steer:
                self.messages.put_nowait({"id": msg["id"], "error": {"code": -1, "message": "Turn expired"}})
                return
            data = {"turnId": "active"}
            self.items.append({"type": "userMessage", "content": msg["params"]["input"]})
        elif method == "thread/read":
            data = {"thread": {"turns": [{"id": "active", "items": self.items}]}}
        self.messages.put_nowait({"id": msg["id"], "result": data})
        if method == "turn/start":
            self.started.set()
        if method == "turn/steer" and self.finish_on_update:
            self.event("item/agentMessage/delta", turnId="active", delta="已补查。")
            self.event("turn/completed", turn={"id": "active", "status": "completed"})
        if method == "turn/start" and self.native:
            self.messages.put_nowait({
                "id": 70, "method": "item/tool/requestUserInput",
                "params": {**self.params, "itemId": "ask", "isBlocking": True,
                           "questions": [{"id": "when", "question": "你说的是周几？", "options": self.options}]},
            })

    async def close(self):
        pass

    def calls_for(self, method):
        return [c["params"] for c in self.calls if c["method"] == method]


class VoiceQuestionTests(unittest.TestCase):
    def setUp(self):
        import asyncio
        import tempfile
        from unittest.mock import AsyncMock
        from codex_hub import CodexHub

        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        hub = CodexHub(state_file=Path(tmp.name) / "master.json")
        hub.master_thread_id = "master"
        hub.ensure_master_thread = AsyncMock(return_value={"thread_id": "master"})
        self.peer = CodexQuestionSocket()

        async def connect():
            if hub.conn._ws is None:
                hub.conn._ws = self.peer
                hub.conn._reader_task = asyncio.create_task(hub.conn._read_loop())

        hub.conn.ensure_connected = connect
        self.state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=hub,
                                    audio_cache_dir=Path(tmp.name) / "recordings")
        self.client = self.enterContext(TestClient(create_app(self.state)))
        self.ws = self.enterContext(self.client.websocket_connect(BRIDGE_URL))
        self.log = BridgeLog(self.ws)

    def question(self):
        self.ws.send_json({**PHONE_DEVICE_STATE, "continuousFollowUp": True, "voiceQuestions": True,
                           "ttsBackend": "xiaomi", "fullDuplexBargeIn": False})
        self.ws.send_json(_upload("parent"))
        summary = self.log.wait_for(lambda m: m["type"] == "turn.summary", timeout=2)
        self.assertIsNotNone(summary)
        self.assertEqual(summary["answer"], "你说的是周几？")
        self.assertTrue(summary["listenAfter"])
        self.assertIsNotNone(self.log.wait_for(lambda m: m["type"] == "tts.end"))
        _assert_clauses_cover_answer(self, self.log.of_type("tts.clause"), summary["answer"])
        return summary["replyTurnId"]

    def start_reply(self, tid):
        self.ws.send_json({"type": "tts.done", "turnId": "parent", "complete": True, "playedMs": 1200,
                           "timing": {"uploadAckMs": 87, "clauseToPcmMs": 320, "clauseToPlaybackMs": 451,
                                      "uploadToPlaybackMs": -1, "unexpected": "ignored"}})
        self.ws.send_json({"type": "mic.local_start", "turnId": tid, "followUp": True})
        self.ws.send_json({"type": "mic.started", "turnId": tid})
        self.assertIsNotNone(self.log.wait_for(lambda m: m["type"] == "state.sync" and
                                               m["state"]["phase"] == "recording" and m["state"]["turnId"] == tid))

    def test_original_speech_context_survives_steering_and_history(self):
        tid = self.question()
        self.start_reply(tid)
        snapshot = {"pageText": "第三页]的说明", "speechStartMs": 1700000000123, "speechEndMs": 1700000000987,
                    "timeZone": "Asia/Shanghai", "manualReading": True, "page": 3, "unrelated": "ignore"}
        self.ws.send_json(_upload(tid, followUp=True, voiceContext=snapshot))
        self.assertTrue(self.peer.resolved.wait(2))
        note, audio = self.peer.calls_for("turn/steer")[0]["input"]
        self.assertIn("第三页", note["text"])
        self.assertIn("1700000000123", note["text"])
        self.assertNotIn("unrelated", note["text"])
        self.assertEqual(strip_system_context_notes(note["text"]), ("", True))
        saved = json.loads(Path(audio["path"]).with_suffix(".context.txt").read_text())
        self.assertEqual(saved["pageText"], snapshot["pageText"])

    def test_history_time_is_optional_and_never_borrowed_from_another_recording(self):
        from media_history import history_segments
        voice = {"type": "userMessage", "content": [{"type": "localAudio", "path": "utt_test.wav"}]}
        first, second = history_segments([{"startedAt": 1700000000, "items": [voice, voice]}])
        self.assertEqual(first["startedAtMs"], 1700000000000)
        self.assertIsNone(second["startedAtMs"])
        for invalid in (None, -1, 2345, True, "1700000000123"):
            segment, = history_segments([{"startedAtMs": invalid, "items": [voice]}])
            self.assertIsNone(segment["startedAtMs"])

    def test_delayed_nested_photo_stays_with_its_request(self):
        def envelope(value):
            return {"content": [{"type": "text", "text": json.dumps(value)},
                                {"type": "image", "data": "no-inlining"}], "isError": False}

        def message(name, timestamp):
            path, _ = self.state.archive.save(name, b"audio", "m4a")
            return {"type": "userMessage", "content": [
                {"type": "text", "text": '[系统语音直通：' + json.dumps({"speechStartMs": timestamp}) + ']'},
                {"type": "localAudio", "path": str(path)},
            ]}

        photo = {"ok": True, "savedPath": "/private/example.jpg"}
        self.peer.items = [message("first", 1700000000000), message("later", 1700000002000)]
        tool = {"type": "mcpToolCall", "server": "jarvis_glasses", "tool": "glasses_get_photo",
                "startedAtMs": 1700000001000}
        self.peer.items.append(tool)
        for explicit in (False, True):
            if explicit:
                photo["voiceTurn"] = "first"
                tool["startedAtMs"] = 1700000003000
            tool["result"] = {**envelope(envelope(envelope(photo))), "structuredContent": photo}
            first, later = self.client.get("/api/v1/history", headers=AUTH).json()["turns"]
            self.assertEqual(first["bridgeTurnId"], "first")
            self.assertEqual(first["startedAtMs"], 1700000000000)
            self.assertEqual(later["startedAtMs"], 1700000002000)
            self.assertEqual(first["images"], [{"filename": "example.jpg", "exists": False}])
            self.assertEqual(first["tools"], ["glasses_get_photo"])
            self.assertEqual(later["images"], [])
            self.assertEqual(later["tools"], [])
            self.assertNotIn("/private/", json.dumps(first))
        for result in (envelope({**envelope(photo), "isError": True}), envelope(dict(photo, ok=False)),
                       {"content": [{"type": "text", "text": "{broken"}]}):
            tool["result"] = result
            history = self.client.get("/api/v1/history", headers=AUTH).json()["turns"]
            self.assertFalse(any(row["images"] for row in history))

    def test_content_v1_is_opt_in_and_hud_and_history_share_the_answer(self):
        from jarvisd import CONTENT_HINT
        self.ws.send_json({**PHONE_DEVICE_STATE, "contentVersion": 1})
        self.question()
        input_note = self.peer.calls_for("turn/start")[0]["input"][0]["text"]
        self.assertIn(CONTENT_HINT, input_note)
        self.assertEqual(strip_system_context_notes(input_note), ("", True))
        self.assertNotIn("imageRef", self.client.get("/api/v1/history", headers=AUTH).json()["turns"][0]["question"])

    def test_attachment_reference_survives_history_and_a_late_image_cannot_replace_it(self):
        from unittest.mock import patch
        folder = self.state.audio_cache_dir.parent
        self.state.device["contentVersion"] = 1
        self.state.turn_id = "photo"
        self.state.begin_content("photo")
        path = folder / "source.jpg"
        path.write_bytes(b"fixture")
        result = {"ok": True, "savedPath": str(path)}
        with patch("jarvisd.PHOTO_CACHE_DIR", folder):
            self.client.portal.call(self.state.attach_result, "photo", result)
            received = self.log.wait_for(lambda m: m["type"] == "chat.attachments")
            self.assertEqual(received["turnId"], "photo")
            self.assertRegex(result["imageRef"], r"^图[0-9a-f]{12}$")
            caption = "![本轮图片](" + result["imageRef"] + ")"
            self.peer.items = [
                {"type": "mcpToolCall", "server": "jarvis_glasses", "tool": "glasses_get_photo",
                 "result": {"structuredContent": result}}, {"type": "agentMessage", "text": caption},
            ]
            entry = self.client.get("/api/v1/history", headers=AUTH).json()["turns"][0]
            self.assertEqual(entry["images"], received["images"])
            self.assertEqual(entry["answer"], caption)
            self.assertNotIn(str(folder), json.dumps(received))
            self.state.turn_id = "new"
            self.state.begin_content("new")
            self.client.portal.call(self.state.attach_result, "photo", dict(result))
            self.client.portal.call(self.state.attach_result, "new", dict(result, ok=False))
            self.assertEqual(self.state.reply_images("new"), [])

    def test_video_is_related_to_the_voice_segment_that_requested_it(self):
        self.peer.items = [
            {"type": "userMessage", "content": [{"type": "localAudio", "path": "/voice/utt_1.m4a"}]},
            {"type": "userMessage", "content": [{"type": "localAudio", "path": "/voice/utt_2.m4a"}]},
            {"type": "mcpToolCall", "server": "jarvis_glasses", "tool": "glasses_get_video",
             "result": {"content": [{"type": "text", "text": json.dumps({
                 "ok": True, "delivered": True, "videoPath": "/media/clip.mp4",
                 "captureId": "clip", "audioTracks": 1,
             })}]}},
        ]
        history = self.client.get("/api/v1/history", headers=AUTH).json()["turns"]
        self.assertEqual(history[0]["videos"], [])
        video, = history[1]["videos"]
        self.assertEqual(video["captureId"], "clip")
        self.assertEqual(video["audioTracks"], 1)
        self.assertFalse(video["exists"])
        self.assertNotIn("/media", json.dumps(history))

    def test_mid_task_voice_input_is_delivered_before_completion(self):
        self.peer.native = False
        self.peer.finish_on_update = True
        self.ws.send_json(PHONE_DEVICE_STATE)
        self.ws.send_json(_upload("parent"))
        self.assertTrue(self.peer.started.wait(2))
        self.ws.send_json(_upload("update"))
        summary = self.log.wait_for(lambda m: m["type"] == "turn.summary", timeout=2)
        self.assertIsNotNone(summary)
        self.assertEqual((summary["turnId"], summary["answer"]), ("update", "已补查。"))
        self.assertEqual(len(self.peer.calls_for("turn/start")), 1)
        steer, = self.peer.calls_for("turn/steer")
        self.assertEqual((steer["threadId"], steer["expectedTurnId"]), ("master", "active"))
        self.assertEqual(steer["input"][1]["type"], "localAudio")
        self.assertEqual(Path(steer["input"][1]["path"]).read_bytes(), base64.b64decode(_wav_b64()))
        self.assertNotEqual(steer["input"][1]["path"], self.peer.calls_for("turn/start")[0]["input"][1]["path"])
        self.ws.send_json({"type": "tts.done", "turnId": "update", "complete": True})
        self.assertIsNotNone(_idle_sync(self.log, "update"))

    def test_upstream_retry_updates_only_status_then_completed_item_starts_speech(self):
        self.peer.native = False
        self.ws.send_json(PHONE_DEVICE_STATE)
        self.ws.send_json(_upload("retry", pushHud=True))
        self.assertTrue(self.peer.started.wait(2))

        def event(method, **params):
            self.client.portal.call(lambda: self.peer.event(method, turnId="active", **params))

        event("error", willRetry=True, error={"message": "503"})
        status = self.log.wait_for(lambda m: m["type"] == "hud.show" and m.get("waitLabel"), 2)
        self.assertIsNotNone(status)
        self.assertEqual(status["turnId"], "retry")
        self.assertEqual(status["waitLabel"], "Jarvis 正在重试")
        self.assertEqual(status["text"], "◐ Jarvis 正在重试…")
        self.assertEqual(self.log.of_type("tts.start"), [])
        event("item/completed", item={"type": "agentMessage", "id": "reply", "text": "十一。"})
        self.assertIsNotNone(self.log.wait_for(lambda m: m["type"] == "tts.clause", 2))
        event("turn/completed", turn={"id": "active", "status": "completed"})
        self.assertIsNotNone(self.log.wait_for(lambda m: m["type"] == "tts.end", 2))
        self.ws.send_json({"type": "tts.done", "turnId": "retry", "complete": True,
                           "timing": {"uploadToTextMs": 500, "uploadToWebDrawMs": 560}})
        sync = _idle_sync(self.log, "retry")
        self.assertIsNotNone(sync)
        timing = self.state.last_playback["timing"]
        self.assertIn("firstRetryMs", timing["mac"])
        self.assertNotIn("firstToolMs", timing["mac"])
        self.assertEqual(timing["phone"]["uploadToWebDrawMs"], 560)
        self.assertEqual(len(self.peer.calls_for("turn/start")), 1)
        self.assertEqual(len(self.log.of_type("tts.clause")), 1)

    def test_daemon_eof_releases_voice_turn_without_replaying_it(self):
        self.peer.native = False
        self.ws.send_json(PHONE_DEVICE_STATE)
        self.ws.send_json(_upload("started"))
        self.assertTrue(self.peer.started.wait(2))
        self.client.portal.call(self.peer.messages.put_nowait, None)
        summary = self.log.wait_for(lambda m: m["type"] == "turn.summary", timeout=2)
        self.assertIn("结果未知", summary["answer"])
        self.assertEqual(len(self.peer.calls_for("turn/start")), 1)
        self.assertIsNone(self.state.codex.active_turn_id)

    def test_two_updates_share_one_turn_and_route_only_the_last_answer(self):
        self.peer.native = False
        self.ws.send_json(PHONE_DEVICE_STATE)
        self.ws.send_json(_upload("first"))
        self.assertTrue(self.peer.started.wait(2))
        self.ws.send_json(_upload("middle"))
        deadline = time.monotonic() + 2
        while not self.peer.calls_for("turn/steer") and time.monotonic() < deadline:
            time.sleep(0.01)
        self.assertEqual(len(self.peer.calls_for("turn/steer")), 1)
        self.peer.finish_on_update = True
        self.ws.send_json(_upload("last"))
        summary = self.log.wait_for(lambda m: m["type"] == "turn.summary", timeout=2)
        self.assertEqual((summary["turnId"], summary["answer"]), ("last", "已补查。"))
        self.assertEqual(len(self.peer.calls_for("turn/start")), 1)
        self.assertEqual(len(self.peer.calls_for("turn/steer")), 2)
        self.ws.send_json({"type": "tts.done", "turnId": "last", "complete": True})
        self.assertIsNotNone(_idle_sync(self.log, "last"))

    def test_mid_task_steer_rejection_is_not_replayed(self):
        self.peer.native = False
        self.peer.fail_steer = True
        self.ws.send_json(PHONE_DEVICE_STATE)
        self.ws.send_json(_upload("parent"))
        self.assertTrue(self.peer.started.wait(2))
        self.ws.send_json(_upload("later"))
        summary = self.log.wait_for(lambda m: m["type"] == "turn.summary", timeout=2)
        self.assertIn("未确认", summary["answer"])
        self.assertEqual(len(self.peer.calls_for("turn/start")), 1)
        self.assertEqual(len(self.peer.calls_for("turn/steer")), 1)

    def test_explicit_lens_choice_is_bound_to_current_question_once_without_audio(self):
        self.peer.options = [{"label": "周一", "description": "上午"}, {"label": "周二", "description": "下午"}]
        self.ws.send_json({**PHONE_DEVICE_STATE, "continuousFollowUp": True, "voiceQuestions": True})
        self.ws.send_json(_upload("parent"))
        summary = self.log.wait_for(lambda m: m["type"] == "turn.summary", timeout=2)
        self.assertEqual(summary["questionTitle"], "你说的是周几？")
        self.assertEqual(summary["options"], ["周一。上午", "周二。下午"])
        self.assertEqual(summary["answer"], "你说的是周几？\n1. 周一。上午\n2. 周二。下午")
        tid = summary["replyTurnId"]
        choose = {"type": "question.select", "turnId": tid, "index": 1, "option": "不能从客户端覆盖"}
        self.ws.send_json({**choose, "index": 0})  # before playback
        self.start_reply(tid)
        self.ws.send_json({**choose, "turnId": "parent", "index": 0})
        for bad in [None, True, -1, 2, "0"]:
            self.ws.send_json({**choose, "index": bad})
        self.ws.send_json(choose)
        self.ws.send_json({**choose, "index": 0})
        self.assertTrue(self.peer.resolved.wait(2))
        steer, = self.peer.calls_for("turn/steer")
        self.assertEqual(steer["expectedTurnId"], "active")
        text, = steer["input"]
        self.assertEqual(text["type"], "text")
        self.assertIn("未授权执行操作", text["text"])
        self.assertEqual(strip_system_context_notes(text["text"])[0], "我选择第 2 项「周二。下午」")
        self.assertNotIn(choose["option"], text["text"])
        self.assertEqual(self.peer.replies, [{"id": 70, "result": {"answers": {}}}])
        self.assertIsNotNone(self.log.wait_for(lambda m: m["type"] == "tts.end" and m["turnId"] == tid))
        self.ws.send_json({"type": "tts.done", "turnId": tid, "complete": True})
        self.assertIsNotNone(_idle_sync(self.log, tid))
        parent, reply = self.client.get("/api/v1/history", headers=AUTH).json()["turns"]
        self.assertEqual(parent["answer"], summary["answer"])
        self.assertEqual(reply["bridgeTurnId"], tid)
        self.assertEqual(reply["question"], "我选择第 2 项「周二。下午」")
        self.assertFalse(reply["hasAudio"])
        self.assertEqual(reply["answer"], "我听到了。")

    def test_mcp_choices_preserve_order_and_receipt_says_only_what_was_submitted(self):
        from concurrent.futures import ThreadPoolExecutor
        self.peer.native = False
        self.ws.send_json({**PHONE_DEVICE_STATE, "continuousFollowUp": True, "voiceQuestions": True})
        self.ws.send_json(_upload("parent"))
        self.assertTrue(self.peer.started.wait(2))
        path = "/internal/glasses/ask"
        body = {"question": "看哪份？", "voiceTurn": "parent", "options": ["今天", "本周"]}
        self.assertEqual(self.client.post(path, headers=AUTH, json={**body, "options": ["", "周"]}).json()["error"],
                         "INVALID_OPTIONS")
        with ThreadPoolExecutor(max_workers=1) as pool:
            result = pool.submit(self.client.post, path, headers=AUTH, json=body)
            try:
                summary = self.log.wait_for(lambda m: m["type"] == "turn.summary", timeout=2)
                self.assertEqual(summary["answer"], "看哪份？\n1. 今天\n2. 本周")
                self.assertEqual(summary["options"], body["options"])
                tid = summary["replyTurnId"]
                self.start_reply(tid)
                self.ws.send_json({"type": "question.select", "turnId": tid, "index": 0})
                self.assertEqual(result.result(timeout=2).json(), {"ok": True, "choiceSubmitted": True, "optionNumber": 1})
                self.assertEqual(len(self.peer.calls_for("turn/steer")), 1)
            finally:
                self.client.portal.call(self.state.cancel_question)

    def test_back_before_selection_never_submits_a_default(self):
        self.peer.options = [{"label": "选项一"}, {"label": "选项二"}]
        self.ws.send_json({**PHONE_DEVICE_STATE, "continuousFollowUp": True, "voiceQuestions": True})
        self.ws.send_json(_upload("parent"))
        summary = self.log.wait_for(lambda m: m["type"] == "turn.summary", timeout=2)
        tid = summary["replyTurnId"]
        self.start_reply(tid)
        self.ws.send_json({"type": "mic.cancelled", "turnId": tid, "reason": "cancelled"})
        self.ws.send_json({"type": "question.select", "turnId": tid, "index": 0})
        self.assertTrue(self.peer.resolved.wait(2))
        self.assertFalse(self.peer.calls_for("turn/steer"))

    def test_raw_answer_goes_to_expected_turn_once_without_selecting_an_option(self):
        tid = self.question()
        self.start_reply(tid)
        self.ws.send_json(_upload(tid, followUp=True))
        self.ws.send_json(_upload(tid, followUp=True))
        self.assertTrue(self.peer.resolved.wait(2))
        self.assertEqual(self.peer.replies, [{"id": 70, "result": {"answers": {}}}])
        self.assertEqual(len(self.peer.calls_for("turn/start")), 1)
        steer, = self.peer.calls_for("turn/steer")
        self.assertEqual((steer["threadId"], steer["expectedTurnId"]), ("master", "active"))
        note, audio = steer["input"]
        self.assertIn("when", note["text"])
        self.assertIn("你说的是周几", note["text"])
        self.assertEqual(strip_system_context_notes(note["text"]), ("", True))
        self.assertEqual(audio["type"], "localAudio")
        self.assertEqual(Path(audio["path"]).read_bytes(), base64.b64decode(_wav_b64()))
        self.assertNotEqual(audio["path"], self.peer.calls_for("turn/start")[0]["input"][1]["path"])
        self.assertIsNotNone(self.log.wait_for(lambda m: m["type"] == "tts.end" and m["turnId"] == tid))
        self.ws.send_json({"type": "tts.done", "turnId": tid, "complete": True})
        self.assertIsNotNone(_idle_sync(self.log, tid))
        self.assertEqual([m["answer"] for m in self.log.of_type("turn.summary")], ["你说的是周几？", "我听到了。"])
        self.assertEqual(self.log.binary_frames, 0)

        history = self.client.get("/api/v1/history", headers=AUTH).json()["turns"]
        self.assertEqual([t["bridgeTurnId"] for t in history], ["parent", tid])
        self.assertEqual([t["answer"] for t in history], ["你说的是周几？", "我听到了。"])
        self.assertEqual(len({t["audioName"] for t in history}), 2)
        self.assertEqual([t["question"] for t in history], [VOICE_TURN_LABEL, VOICE_TURN_LABEL])

    def test_glasses_ask_correlates_only_the_active_voice_turn(self):
        from concurrent.futures import ThreadPoolExecutor

        self.peer.native = False
        path = "/internal/glasses/ask"

        def ask(turn="parent"):
            return self.client.post(path, headers=AUTH, json={
                "question": "请确认具体日期。", "voiceTurn": turn,
            }).json()

        self.assertEqual(ask()["error"], "QUESTION_UNAVAILABLE")
        self.ws.send_json({**PHONE_DEVICE_STATE, "continuousFollowUp": True, "voiceQuestions": True,
                           "conversationEnd": True, "ttsBackend": "xiaomi", "fullDuplexBargeIn": False})
        self.ws.send_json(_upload("parent"))
        self.assertTrue(self.peer.started.wait(2))
        self.assertIn("voice_turn=parent", self.peer.calls_for("turn/start")[0]["input"][0]["text"])
        self.assertEqual(ask("different")["error"], "QUESTION_UNAVAILABLE")
        with ThreadPoolExecutor(max_workers=1) as pool:
            result = pool.submit(ask)
            try:
                summary = self.log.wait_for(lambda m: m["type"] == "turn.summary", timeout=2)
                self.assertIsNotNone(summary)
                self.assertEqual(summary["answer"], "请确认具体日期。")
                self.assertEqual(ask()["error"], "QUESTION_PENDING")
                tid = summary["replyTurnId"]
                self.start_reply(tid)
                status = self.client.get("/api/v1/status", headers=AUTH).json()
                self.assertTrue(status["awaitingVoiceAnswer"])
                self.assertIs(status["device"]["fullDuplexBargeIn"], False)
                self.assertEqual(status["device"]["ttsBackend"], "xiaomi")
                timing = status["lastPlayback"].pop("timing")
                self.assertEqual(status["lastPlayback"], {"turnId": "parent", "playedMs": 1200, "complete": True})
                self.assertEqual(timing["phone"], {"uploadAckMs": 87, "clauseToPcmMs": 320, "clauseToPlaybackMs": 451})
                marks = timing["mac"]
                self.assertNotIn("firstTextMs", marks)  # The question is not an agent text delta.
                offsets = [marks[k] for k in ("dispatchMs", "codexAcceptedMs", "questionMs", "firstClauseMs")]
                self.assertEqual(offsets, sorted(offsets))
                self.ws.send_json(_upload(tid, followUp=True))
                self.assertEqual(result.result(timeout=2), {"ok": True, "audioSubmitted": True})
                self.assertEqual(ask("parent")["error"], "QUESTION_UNAVAILABLE")
                self.assertFalse(self.peer.replies)
                steer, = self.peer.calls_for("turn/steer")
                self.assertIn("voice_turn=" + tid, steer["input"][0]["text"])
                self.assertEqual(steer["input"][1]["type"], "localAudio")
                end_path = "/internal/glasses/end"
                self.assertFalse(self.client.post(end_path, headers=AUTH, json={"voiceTurn": "parent"}).json()["ok"])
                ending = pool.submit(self.client.post, end_path, headers=AUTH, json={"voiceTurn": tid})
                command = self.log.wait_for(lambda m: m["type"] == "conversation.end", timeout=2)
                self.assertIsNotNone(command)
                self.assertEqual(command["turnId"], tid)
                self.ws.send_json({"type": "rpc.result", "requestId": command["requestId"],
                                   "turnId": tid, "ok": True})
                self.assertTrue(ending.result(timeout=2).json()["ended"])
                self.assertEqual(len(self.log.of_type("tts.start")), 1)
            finally:
                self.client.portal.call(self.peer.event, "turn/completed")

    def test_end_conversation_stops_current_output_and_next_wake_stays_available(self):
        from concurrent.futures import ThreadPoolExecutor
        from functools import partial

        self.peer.native = False
        path = "/internal/glasses/end"

        def end(tid):
            return self.client.post(path, headers=AUTH, json={"voiceTurn": tid}).json()

        def emit(method, **params):
            self.client.portal.call(partial(self.peer.event, method, **params))

        self.ws.send_json({**PHONE_DEVICE_STATE, "continuousFollowUp": True, "conversationEnd": True})
        self.ws.send_json(_upload("voice", followUp=True))
        self.assertTrue(self.peer.started.wait(2))
        self.assertIn("glasses_end_conversation", self.peer.calls_for("turn/start")[0]["input"][0]["text"])
        self.assertFalse(end("stale")["ok"])
        self.assertTrue(self.client.post("/internal/glasses/listen", headers=AUTH, json={}).json()["scheduled"])
        emit("item/agentMessage/delta", turnId="active", delta="这段话正在播报中，现在应该立即停止。")
        self.assertIsNotNone(self.log.wait_for(lambda m: m["type"] == "tts.start"))
        with ThreadPoolExecutor(max_workers=1) as pool:
            result = pool.submit(end, "voice")
            command = self.log.wait_for(lambda m: m["type"] == "conversation.end", timeout=2)
            self.assertIsNotNone(command)
            self.assertEqual(command["turnId"], "voice")
            self.ws.send_json({"type": "rpc.result", "requestId": command["requestId"],
                               "turnId": "voice", "ok": True})
            self.assertEqual(result.result(timeout=2), {"ok": True, "ended": True})

        self.assertIsNotNone(_idle_sync(self.log, "voice"))
        self.assertFalse(end("voice")["ok"])
        self.assertFalse(self.client.post("/internal/glasses/listen", headers=AUTH, json={}).json()["ok"])
        self.assertEqual(self.state._listen_after, "")
        self.assertFalse(self.state.hud_active)
        self.assertTrue(self.state.device["continuousFollowUp"])
        marker = self.log.mark()
        emit("item/agentMessage/delta", turnId="active", delta="不应播报这句话。")
        emit("turn/completed", turn={"id": "active", "status": "completed"})
        self.assertIsNotNone(self.log.wait_for(lambda m: m["type"] == "history.updated", after=marker))
        for event in ("tts.start", "tts.clause", "turn.summary", "mic.start", "hud.show", "chat.delta"):
            self.assertEqual(self.log.of_type(event, after=marker), [])
        self.assertFalse(self.peer.calls_for("turn/interrupt"))
        self.ws.send_json(_upload("next"))
        self.assertIsNotNone(self.log.wait_for(lambda m: m["type"] == "chat.turn_started" and m["turnId"] == "next"))
        self.assertFalse(end("voice")["ok"])
        self.assertEqual(self.state.turn_id, "next")
        self.assertEqual(self.state.codex.master_thread_id, "master")
        emit("turn/completed", turn={"id": "active", "status": "completed"})

    def test_end_works_without_auto_followup_and_requires_matching_phone_receipt(self):
        from concurrent.futures import ThreadPoolExecutor
        from functools import partial

        self.peer.native = False
        self.ws.send_json({**PHONE_DEVICE_STATE, "continuousFollowUp": False, "conversationEnd": True})
        self.ws.send_json(_upload("voice"))
        self.assertTrue(self.peer.started.wait(2))
        note = self.peer.calls_for("turn/start")[0]["input"][0]["text"]
        self.assertIn("voice_turn=voice", note)
        self.assertNotIn("glasses_ask", note)
        with ThreadPoolExecutor(max_workers=1) as pool:
            result = pool.submit(self.client.post, "/internal/glasses/end", headers=AUTH, json={"voiceTurn": "voice"})
            command = self.log.wait_for(lambda m: m["type"] == "conversation.end", timeout=2)
            self.assertIsNotNone(command)
            self.ws.send_json({"type": "rpc.result", "requestId": command["requestId"],
                               "turnId": "wrong", "ok": True})
            self.assertEqual(result.result(timeout=2).json()["error"], "END_UNCONFIRMED")
        self.client.portal.call(partial(self.peer.event, "turn/completed", turn={"id": "active"}))
        self.assertFalse(self.log.of_type("tts.start"))

    def test_resolved_prompt_stops_listening_and_rejects_late_audio(self):
        from functools import partial

        tid = self.question()
        self.start_reply(tid)
        self.client.portal.call(partial(self.peer.event, "serverRequest/resolved", requestId=70))
        self.assertIsNotNone(self.log.wait_for(lambda m: m["type"] == "mic.cancel" and m["turnId"] == tid))
        self.ws.send_json(_upload(tid, followUp=True))
        self.assertIsNotNone(self.log.wait_for(lambda m: m["type"] == "mic.rejected"))
        self.assertFalse(self.peer.calls_for("turn/steer"))
        self.assertFalse(self.peer.replies)
        self.client.portal.call(partial(self.peer.event, "turn/completed", turn={"id": "active"}))

    def test_silence_and_delayed_answer_never_start_a_new_turn(self):
        tid = self.question()
        self.start_reply(tid)
        self.ws.send_json({"type": "mic.cancelled", "turnId": tid})
        self.assertTrue(self.peer.resolved.wait(2))
        self.assertIn("error", self.peer.replies[0])
        self.ws.send_json(_upload(tid, followUp=True, deferred=True))
        self.assertIsNotNone(self.log.wait_for(lambda m: m["type"] == "mic.rejected"
                                             and m["error"] == "QUESTION_EXPIRED"))
        self.assertFalse(self.peer.calls_for("turn/steer"))
        self.assertEqual(len(self.peer.calls_for("turn/start")), 1)

    def test_incomplete_question_playback_closes_request(self):
        self.question()
        self.ws.send_json({"type": "tts.done", "turnId": "parent", "complete": False})
        self.assertTrue(self.peer.resolved.wait(2))
        self.assertIn("error", self.peer.replies[0])
        self.assertFalse(self.peer.calls_for("turn/steer"))

    def test_disconnected_glasses_cancel_pending_capture(self):
        tid = self.question()
        self.start_reply(tid)
        self.ws.send_json({"type": "device.state", "mount": "DOFF"})
        self.assertTrue(self.peer.resolved.wait(2))
        self.assertIn("error", self.peer.replies[0])
        self.assertFalse(self.peer.calls_for("turn/steer"))

    def test_steer_failure_is_not_retried_as_a_new_command(self):
        self.peer.fail_steer = True
        tid = self.question()
        self.start_reply(tid)
        self.ws.send_json(_upload(tid, followUp=True))
        self.assertTrue(self.peer.resolved.wait(2))
        self.assertIn("error", self.peer.replies[0])
        self.assertEqual(len(self.peer.calls_for("turn/steer")), 1)
        self.assertEqual(len(self.peer.calls_for("turn/start")), 1)

    def test_other_turn_is_not_presented(self):
        self.peer.params["turnId"] = "elsewhere"
        self.ws.send_json({**PHONE_DEVICE_STATE, "voiceQuestions": True, "continuousFollowUp": True})
        self.ws.send_json(_upload("parent"))
        self.assertTrue(self.peer.resolved.wait(2))
        self.assertIn("error", self.peer.replies[0])
        self.assertFalse(self.log.of_type("tts.start"))

    def test_legacy_phone_does_not_claim_voice_reply_support(self):
        self.ws.send_json({**PHONE_DEVICE_STATE, "continuousFollowUp": True})
        self.ws.send_json(_upload("parent"))
        self.assertTrue(self.peer.resolved.wait(2))
        self.assertIn("error", self.peer.replies[0])
        self.assertFalse(self.log.of_type("tts.start"))

    def test_secret_multi_and_nonblocking_requests_are_not_read_out(self):
        from voice_questions import question_text

        q = {"id": "a", "question": "是否继续？", "options": [{"label": "继续"}, {"label": "取消"}]}
        self.assertEqual(question_text({"questions": [q]}), "是否继续？\n1. 继续\n2. 取消")
        q["options"][1]["description"] = "保留原始文件"
        self.assertIn("2. 取消。保留原始文件", question_text({"questions": [q]}))
        for params in ({"questions": [q, q]}, {"questions": [{**q, "isSecret": True}]},
                       {"questions": [q], "isBlocking": False}):
            self.assertEqual(question_text(params), "")


class ContextResetTests(unittest.TestCase):
    path = "/api/v1/master-thread/reset"

    def setUp(self):
        import tempfile
        from unittest.mock import AsyncMock, Mock
        from codex_hub import CodexHub

        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.hub = CodexHub(state_file=root / "master.json")
        self.hub.master_thread_id = "old"
        self.hub.set_reasoning_effort("high")
        self.hub.conn = Mock()
        self.hub.conn.ensure_connected = AsyncMock()
        self.hub.conn.call = AsyncMock(side_effect=self.rpc)
        self.threads = {"old": [{"id": "before", "items": [{"type": "agentMessage", "text": "old answer"}]}]}
        self.status = "idle"
        self.state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=self.hub,
                                    trusted_tailnet_ips=set(), audio_cache_dir=root / "audio")
        self.state.turn_id = "before"
        self.state.last_answer = "old answer"
        self.state.hud_pages = ["old answer"]
        self.state.hud_active = True
        self.state.send_json = AsyncMock()
        self.client = TestClient(create_app(self.state))
        self.addCleanup(self.client.close)

    def rpc(self, method, params, **kwargs):
        if method == "thread/read":
            tid = params["threadId"]
            return {"thread": {"id": tid, "status": {"type": self.status},
                               "turns": self.threads[tid] if params["includeTurns"] else []}}
        if method == "thread/start":
            self.assertFalse(params["ephemeral"])
            self.assertEqual(params["config"]["model_reasoning_effort"], "high")
            self.assertNotIn("old answer", str(params))
            self.threads["new"] = []
            return {"thread": {"id": "new"}}
        if method == "thread/name/set":
            return {}
        raise AssertionError(method)

    def reset(self, expected="old"):
        return self.client.post(self.path, headers=AUTH, json={"expectedThreadId": expected})

    def test_only_explicit_authenticated_post_on_confirmed_thread(self):
        import ipv6_listener
        body = {"expectedThreadId": "old"}
        self.assertEqual(self.client.get(self.path, headers=AUTH).status_code, 405)
        self.assertEqual(self.client.post(self.path, json=body).status_code, 401)
        self.assertEqual(self.client.post(self.path, json={}, headers=AUTH).status_code, 400)
        self.assertEqual(self.client.post(self.path, json=body, headers=dict(AUTH, Origin="https://example.org")).status_code, 403)
        self.assertEqual(self.reset("different").json()["error"], "CONTEXT_CHANGED")
        self.hub.conn.call.assert_not_called()
        client = TestClient(ipv6_listener.phone_only(create_app(self.state), self.state, phone_token="paired"))
        self.addCleanup(client.close)
        self.assertEqual(client.post(self.path, json=body, headers=AUTH).status_code, 401)
        success = client.post(self.path, json=body, headers={"Authorization": "Bearer paired"})
        self.assertEqual(success.json(), {"ok": True, "threadId": "new"})
        self.assertEqual(self.reset().status_code, 409)
        self.assertEqual([c.args[0] for c in self.hub.conn.call.await_args_list].count("thread/start"), 1)

    def test_history_stays_readable_but_the_next_turn_only_resumes_new_thread(self):
        import asyncio
        from codex_hub import CodexHub
        self.assertEqual(self.reset().status_code, 200)
        self.assertEqual(self.state.turn_id, "")
        self.assertFalse(self.state.hud_active)
        self.assertEqual(self.state.last_answer, "")
        self.assertEqual([c.args[0] for c in self.state.send_json.await_args_list], ["state.sync", "history.updated"])
        self.threads["old"].append({"id": "later", "items": [{"type": "agentMessage", "text": "private"}]})
        restarted = CodexHub(state_file=self.hub.state_file)
        restarted.conn = self.hub.conn
        self.assertEqual(restarted.master_thread_id, "new")
        self.assertEqual(restarted.reasoning_effort, "high")
        self.state.codex = restarted
        history = self.client.get("/api/v1/history", headers=AUTH).json()
        self.assertEqual(history["totalTurns"], 1)
        self.assertEqual([item["answer"] for item in history["turns"]], ["old answer"])
        def next_turn(method, params, **kwargs):
            self.assertEqual(params["threadId"], "new")
            if method == "thread/resume":
                return {}
            if method == "turn/start":
                self.assertEqual(params["input"], [{"type": "text", "text": "fresh"}])
                restarted.conn.subscribe.call_args.args[0]({"method": "turn/completed",
                    "params": {"threadId": "new", "turn": {"id": "after"}}})
                return {"turn": {"id": "after"}}
            return self.rpc(method, params)
        restarted.conn.call.side_effect = next_turn
        asyncio.run(restarted.ask_master("fresh"))
        self.threads["new"].append({"id": "after", "items": [{"type": "agentMessage", "text": "new answer"}]})
        history = asyncio.run(restarted.read_master_history(1))
        self.assertEqual(history["totalTurns"], 2)
        self.assertEqual([item["answer"] for item in history["turns"]], ["new answer"])

    def test_in_flight_activity_and_unknown_state_never_switch(self):
        for phase in ("thinking", "recording", "speaking"):
            self.state.phase = phase
            self.assertEqual(self.reset().json()["error"], "BUSY")
        self.state.phase = "idle"
        self.state.pending_rpc["test"] = object()
        self.assertEqual(self.reset().status_code, 409)
        self.state.pending_rpc.clear()
        self.hub.conn.call.assert_not_called()
        for self.status in ("active", "unknown"):
            self.assertEqual(self.reset().status_code, 409)
        self.status = "idle"
        def race(method, params, **kwargs):
            if method == "thread/start":
                self.state.phase = "recording"
            return self.rpc(method, params)
        self.hub.conn.call.side_effect = race
        self.assertEqual(self.reset().status_code, 409)
        self.assertEqual(self.hub.master_thread_id, "old")
        self.assertTrue(self.state.hud_active)
        self.state.send_json.assert_not_called()

    def test_failed_save_and_new_thread_verification_leave_binding_intact(self):
        from unittest.mock import patch
        original = self.hub.state_file.read_bytes()
        with patch.object(Path, "replace", side_effect=OSError("disk full")):
            self.assertEqual(self.reset().status_code, 502)
        def bad_thread(method, params, **kwargs):
            if method == "thread/start":
                return {"thread": {"id": "old"}}
            return self.rpc(method, params)
        self.hub.conn.call.side_effect = bad_thread
        self.assertEqual(self.reset().status_code, 502)
        self.assertEqual(self.hub.state_file.read_bytes(), original)
        self.assertEqual(self.hub.master_thread_id, "old")
        self.state.send_json.assert_not_called()


class JarvisHubTests(unittest.TestCase):
    def test_versioned_hud_documents_keep_plain_fallback_and_negotiate_cursor(self):
        import asyncio
        from unittest.mock import AsyncMock
        state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=FakeCodexHub())
        state.send_json = AsyncMock(return_value=True)
        document = "### 趋势 · 价格\n- 周一：3元\n- 周二：4元"
        asyncio.run(state.present_hud_document(document))
        self.assertNotIn("document", state.send_json.call_args.kwargs)
        state.device["contentVersion"] = 1
        asyncio.run(state.present_hud_document(document, page_index=3))
        fields = state.send_json.call_args.kwargs
        self.assertEqual(fields["document"], document)
        self.assertEqual(fields["requestedPage"], 3)
        self.assertTrue(fields["turnId"].startswith("doc_"))
        self.assertIn("价格", fields["text"])
        self.assertTrue(state.adopt_hud_cursor(1, 2, ["第一页", "第二页"]))
        self.assertEqual(state.hud_page_index, 1)

    def test_voice_snapshots_never_wait_for_subprocesses(self):
        from unittest.mock import patch

        state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=FakeCodexHub())
        with patch("jarvisd.detect_mac_endpoints", return_value={"port": 18768}) as discover:
            with TestClient(create_app(state)):
                for _ in range(3):
                    self.assertEqual(state.snapshot()["endpoints"], {"port": 18768})
                discover.assert_called_once()

    def test_voice_timing_ignores_stale_events_and_only_keeps_observed_durations(self):
        from unittest.mock import patch
        from jarvisd import VoiceTiming

        timer = VoiceTiming("new", 100.0)
        with patch("jarvisd.time") as clock:
            clock.monotonic.side_effect = [100.25, 100.5]
            timer.mark("old", "firstToolMs")
            timer.mark("new", "firstTextMs")
            timer.mark("new", "firstTextMs")
            timer.mark("new", "firstClauseMs")
        self.assertEqual(timer.receipt("old", {}), {})
        self.assertEqual(timer.receipt("new", None), {
            "mac": {"firstTextMs": 250, "firstClauseMs": 500}, "phone": {},
        })
        self.assertEqual(timer.receipt("new", {
            "uploadToPlaybackMs": 770, "clauseToPcmMs": True, "uploadAckMs": -1,
        })["phone"], {"uploadToPlaybackMs": 770})

    def setUp(self) -> None:
        # Never overwrite or leave test captures in the running daemon's history cache.
        import tempfile
        from unittest.mock import patch
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        photo_cache = Path(tmp.name) / "photos"
        archive = patch("jarvisd.AUDIO_CACHE_DIR", Path(tmp.name) / "audio_cache")
        archive.start()
        self.addCleanup(archive.stop)
        for name in ("jarvisd.PHOTO_CACHE_DIR", __name__ + ".PHOTO_CACHE_DIR"):
            override = patch(name, photo_cache)
            override.start()
            self.addCleanup(override.stop)

    def test_http_deferred_context_uses_capture_time_and_deduplicates(self):
        codex = VoiceCaptureCodex()
        state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=codex)
        with TestClient(create_app(state)) as client:
            body = _upload("past", deferred=True, voiceContext={"page": 3, "speechStartMs": 101,
                "speechEndMs": 201, "timeZone": "Asia/Shanghai", "manualReading": True})
            for _ in range(2):
                res = client.post("/api/v1/chat/audio", json=body, headers=AUTH).json()
            self.assertTrue(res["duplicate"])
            self.assertEqual(len(codex.asked), 1)
            self.assertIn('"speechStartMs":101', codex.asked[0])
            self.assertIn('"page":3', codex.asked[0])
            self.assertIn("延迟补交", codex.asked[0])

    def test_interactive_requests_do_not_synthesize_consent(self) -> None:
        import asyncio
        from unittest.mock import AsyncMock
        from codex_hub import CodexDaemonConnection

        async def run():
            conn = CodexDaemonConnection()
            conn._ws = AsyncMock()
            async def request(method, **params):
                await conn._handle_server_request({"method": method, "id": 12, "params": params})
                return json.loads(conn._ws.send.await_args.args[0])

            for options in ([], [{"label": "删除"}]):
                result = await request("item/tool/requestUserInput", questions=[{"id": "a", "options": options}])
                self.assertIn("error", result)
            for item in ("fileChange", "commandExecution"):
                self.assertEqual((await request(f"item/{item}/requestApproval"))["result"]["decision"], "decline")
            grants = await request("item/permissions/requestApproval", permissions={"network": {"enabled": True}})
            self.assertEqual(grants["result"]["permissions"], {})
            self.assertEqual((await request("mcpServer/elicitation/request"))["result"]["action"], "decline")

        asyncio.run(run())

    def test_registration_does_not_change_codex_defaults(self) -> None:
        import asyncio
        from unittest.mock import AsyncMock, Mock, patch
        import register_mcp

        with patch.object(register_mcp, "CodexHub") as constructor:
            hub = constructor.return_value
            hub.conn = AsyncMock()
            hub.ensure_master_thread = AsyncMock(return_value={})
            for args, owned in ((None, False), (["/other/phone.py"], False),
                                ([str(register_mcp.HERE / "mcp_phone.py")], True)):
                old = {"jarvis_phone": {"args": args}} if args else {}
                hub.conn.call.reset_mock()
                hub.conn.call.return_value = {"config": {"mcp_servers": old}}
                result = asyncio.run(register_mcp.setup_codex_integration(Mock(admit=AsyncMock())))
                self.assertEqual(list(result["mcp_servers"]), ["jarvis_glasses"])
                method, batch = hub.conn.call.await_args_list[1].args
                self.assertEqual(method, "config/batchWrite")
                service, *cleanup = batch["edits"]
                self.assertEqual(service["keyPath"], "mcp_servers.jarvis_glasses")
                self.assertGreater(service["value"]["tool_timeout_sec"], 120 + 335)
                self.assertEqual(cleanup, [{"keyPath": "mcp_servers.jarvis_phone.enabled",
                                            "mergeStrategy": "replace", "value": False}] if owned else [])
                self.assertTrue(all(v["approval_mode"] == "approve" for v in service["value"]["tools"].values()))

    def test_status_distinguishes_current_phone_from_last_report(self):
        import asyncio
        from unittest.mock import patch, AsyncMock
        from device_mcp.glasses import voice
        device = {"phoneConnected": True, "battery": 32, "updatedAt": 1}
        rpc = AsyncMock(return_value={"ok": True, "runtime": {"locked": True, "sampledAtMs": 123}})
        with patch.object(voice, "get_status", AsyncMock(return_value={"device": device})), \
                patch.object(voice, "post_json", rpc):
            data = json.loads(asyncio.run(voice.glasses_status()))
            self.assertEqual(data["lastReported"]["battery"], 32)
            self.assertTrue(data["runtime"]["locked"])
            device["phoneConnected"] = False
            data = json.loads(asyncio.run(voice.glasses_status()))
            self.assertIsNone(data["runtime"])
            self.assertEqual(data["runtimeError"], "PHONE_OFFLINE")
            rpc.assert_awaited_once()

    def test_tool_registration_defaults_to_prompt_and_rejects_duplicates(self) -> None:
        from device_mcp.registry import DeviceService

        service = DeviceService("test_device")

        @service.tool()
        async def future_tool() -> str:
            return "ok"

        self.assertEqual(service.tools["future_tool"]["approval_mode"], "prompt")
        with self.assertRaises(ValueError):
            service.tool("direct")(future_tool)

    def test_device_package_revision_and_token_location(self) -> None:
        import tempfile
        from unittest.mock import patch
        import register_mcp
        from device_mcp.client import DEFAULT_TOKEN_FILE

        self.assertEqual(DEFAULT_TOKEN_FILE, Path(__file__).resolve().parents[2] / "secrets/jarvis.token")
        with tempfile.TemporaryDirectory() as tmp, patch.object(register_mcp, "HERE", Path(tmp)):
            script = Path(tmp, "entry.py")
            script.write_text("pass")
            module = Path(tmp, "device_mcp/glasses/camera.py")
            module.parent.mkdir(parents=True)
            module.write_text("value = 1")
            before = register_mcp._revision(script)
            module.touch()
            self.assertEqual(register_mcp._revision(script), before)
            module.write_text("value = 2")
            self.assertNotEqual(register_mcp._revision(script), before)

    def test_phone_rejection_and_delayed_mic_events_do_not_reopen_turn(self) -> None:
        from unittest.mock import Mock
        state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=FakeCodexHub())
        state.speech.new_turn = Mock(side_effect=AssertionError("Direct audio must not open ASR"))
        with TestClient(create_app(state)) as client, client.websocket_connect(BRIDGE_URL) as ws:
            ws.receive_json()
            ws.send_json(PHONE_DEVICE_STATE)
            ws.send_json({"type": "mic.local_start", "turnId": "bad"})
            self.assertEqual(ws.receive_json()["state"]["phase"], "starting")
            ws.send_json({"type": "mic.started", "turnId": "bad"})
            self.assertEqual(ws.receive_json()["state"]["phase"], "recording")
            ws.send_json({"type": "mic.audio", "turnId": "bad", "format": "wav"})
            self.assertEqual(ws.receive_json()["type"], "mic.rejected")
            ws.send_json({"type": "mic.started", "turnId": "bad"})
            ws.send_json({"type": "ping"})
            self.assertEqual(ws.receive_json()["type"], "pong")
            self.assertEqual(state.phase, "idle")
            self.assertEqual(state.codex.asked, [])

    def test_sensitive_media_and_build_output_blocked_by_hook(self) -> None:
        import runpy
        rules = runpy.run_path(str(REPO_ROOT / ".githooks/pre-commit"))["FORBIDDEN_PATH_PATTERNS"]
        for name in ("录音.m4a", "photo.JPG", "video.mp4", "foo/test.token", "model.onnx", "app/build/report.txt"):
            self.assertTrue(any(pattern.search(name) for pattern, _ in rules), name)
        self.assertFalse(any(pattern.search("app/build.gradle.kts") for pattern, _ in rules))

    def test_hud_wraps_before_closers_without_overflow(self) -> None:
        for text in ("字" * 15 + "。下一句", "字" * 15 + "！”后续", "x" * 29 + "🚲结束"):
            pages, _ = paginate_for_hud(text)
            lines = pages[0].splitlines()
            self.assertEqual("".join(lines), text)
            for line in lines:
                self.assertLessEqual(sum(1 if ord(ch) < 128 else 2 for ch in line), 30)
                self.assertNotIn(line[0], "。！”")

    def test_small_images_never_reach_a_turn_even_when_they_claim_hd(self) -> None:
        import asyncio
        from unittest.mock import AsyncMock
        from jarvisd import _vision_result

        async def check():
            codex = FakeCodexHub()
            state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=codex)
            codex.active_turn_id = "active"
            state.phase = "thinking"
            thumb = {"captureId": "thumb", "width": 3024, "height": 4032, "ok": True,
                     "jpegBase64": base64.b64encode(_fake_sof0_jpeg(240, 320)).decode()}
            state.call_bridge_rpc = AsyncMock(return_value=dict(thumb))
            blocked = await state._snap_and_cache_photo()
            self.assertFalse(blocked["ok"])
            self.assertNotIn("jpegBase64", blocked)
            self.assertNotIn("savedPath", blocked)
            clip = state._persist_multi_frame_result({"ok": True, "frames": [dict(thumb)]})
            self.assertFalse(_vision_result(clip)["ok"])
            state.turn_id = "check"
            await state._run_codex_and_speak("check", "继续", speak_tts=False, push_to_hud=False)
            self.assertEqual(codex.asked_images, [[]])
            self.assertNotIn("高清画面", codex.asked[0])

        asyncio.run(check())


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

    def test_tool_page_never_interrupts_voice_or_overrides_manual_reading(self):
        from unittest.mock import AsyncMock
        state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=FakeCodexHub())
        state.phase = "speaking"
        state.send_json = AsyncMock(return_value=True)
        with TestClient(create_app(state)) as client:
            def hud(**data):
                return client.post("/internal/glasses/hud", headers=AUTH, json=data).json()
            self.assertEqual(hud(action="next")["error"], "NO_HUD_CONTENT")
            self.assertEqual(hud(text=" ")["error"], "EMPTY_DOCUMENT")
            self.assertEqual(state.phase, "speaking")
            self.assertTrue(hud(text="测试文稿" * 80)["ok"])
            self.assertTrue(hud(action="next")["ok"])
            state.last_answer = "旧回答不能代替当前文稿"
            self.assertTrue(hud(action="close")["ok"])
            self.assertFalse(any(c.args[0] == "tts.interrupt" for c in state.send_json.await_args_list))
            state.send_json.reset_mock()
            self.assertEqual(hud(action="next")["error"], "NO_HUD_CONTENT")
            self.assertFalse(state.hud_active)
            state.send_json.assert_not_awaited()
            self.assertTrue(hud(text="另一份文稿")["ok"])
            self.assertEqual(state.phase, "speaking")
            self.assertFalse(any(c.args[0] == "tts.interrupt" for c in state.send_json.await_args_list))
            state.hud_manual_override = True
            self.assertEqual(hud(text="迟到")["error"], "MANUAL_READING")

    def test_show_image_only_sends_requested_local_bytes_and_marks_unconfirmed_display(self):
        import asyncio
        import tempfile
        from unittest.mock import AsyncMock, patch
        from device_mcp.glasses import display
        with tempfile.TemporaryDirectory() as folder, patch.object(display, "post_json", AsyncMock(
                return_value={"ok": True, "submitted": True, "imageTransferred": True})) as rpc:
            path = Path(folder, "chart.png")
            path.write_bytes(b"not an image")
            self.assertFalse(json.loads(asyncio.run(display.glasses_show_image(str(path))))["ok"])
            self.assertFalse(json.loads(asyncio.run(display.glasses_show_image("https://example.invalid")))["ok"])
            rpc.assert_not_called()
            path.write_bytes(b"\x89PNG\r\n\x1a\n" + bytes(24))
            res = json.loads(asyncio.run(display.glasses_show_image(str(path))))
            self.assertTrue(res["submitted"])
            self.assertIsNone(res["displayed"])
            self.assertEqual(base64.b64decode(rpc.await_args.args[1]["imageBase64"]), path.read_bytes())
            self.assertTrue(res["imageTransferred"])
            self.assertGreater(rpc.await_args.args[1]["_timeout"], 14)
            self.assertLess(rpc.await_args.args[1]["_timeout"], 60)
            self.assertGreater(rpc.await_args.kwargs["timeout"], rpc.await_args.args[1]["_timeout"])
            rpc.return_value = {"ok": False, "submitted": False, "error": "DISPLAY_LOGIN_REQUIRED"}
            error = json.loads(asyncio.run(display.glasses_show_image(str(path))))
            self.assertIn("更新", error["message"])
            self.assertFalse(error["submitted"])
            self.assertIsNone(error["displayed"])
            path.write_bytes(b"\xff\xd8\xff" + bytes(17))
            rpc.return_value = {"ok": False, "submitted": True, "imageTransferred": False, "error": "IMAGE_FETCH_TIMEOUT"}
            frame = json.loads(asyncio.run(display.glasses_show_image(str(path))))
            self.assertEqual(base64.b64decode(rpc.await_args.args[1]["imageBase64"]), path.read_bytes())
            self.assertTrue(frame["submitted"])
            self.assertFalse(frame["imageTransferred"])
            self.assertIn("未确认", frame["message"])
            self.assertIsNone(frame["displayed"])
            rpc.return_value = {**rpc.return_value, "route": "web", "drawn": False}
            web = json.loads(asyncio.run(display.glasses_show_image(str(path))))
            self.assertIn("绘制回执", web["message"])
            self.assertFalse(web["drawn"])
            self.assertIsNone(web["displayed"])
            rpc.return_value = {"ok": True, "route": "web", "drawn": True, "imageTransferred": True}
            web = json.loads(asyncio.run(display.glasses_show_image(str(path))))
            self.assertTrue(web["drawn"])
            self.assertIsNone(web["displayed"])
            rpc.return_value = {"ok": False, "error": ""}
            timed_out = json.loads(asyncio.run(display.glasses_show_image(str(path))))
            self.assertEqual(timed_out["error"], "DISPLAY_UNCONFIRMED")
            self.assertNotIn("submitted", timed_out)

    def test_filtered_media_rejects_a_legacy_unfiltered_list(self):
        from unittest.mock import AsyncMock
        state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=FakeCodexHub())
        state.call_bridge_rpc = AsyncMock(return_value={"ok": True, "captures": []})
        with TestClient(create_app(state)) as client:
            payload = {"action": "list", "mediaType": "video", "fromMs": 100, "untilMs": 200, "offset": 2}
            result = client.post("/internal/glasses/camera", headers=AUTH, json=payload).json()
            self.assertEqual(result["error"], "CAPTURE_FILTERS_UNSUPPORTED")
            self.assertEqual(state.call_bridge_rpc.await_args.kwargs["offset"], 2)
            self.assertEqual(state.call_bridge_rpc.await_args.kwargs["fromMs"], 100)

    def test_wifi_off_preserves_shutter_handle_through_bridge_and_mcp(self):
        import asyncio
        from unittest.mock import AsyncMock, patch
        from device_mcp.glasses import camera

        state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=FakeCodexHub())
        state.turn_source, state.phase, state.turn_id = "voice", "thinking", "first"

        async def delayed_call(*args, **kwargs):
            state.turn_id = "later"
            return {"ok": False, "error": "WIFI_OFF", "captureId": "already-taken"}

        state.call_bridge_rpc = AsyncMock(side_effect=delayed_call)
        with TestClient(create_app(state)) as client:
            data = client.post("/internal/glasses/camera", headers=AUTH,
                               json={"action": "snap", "highRes": True, "original": True}).json()
        state.call_bridge_rpc.assert_awaited_once()
        with patch.object(camera, "post_json", AsyncMock(return_value=data)) as rpc:
            blocks = asyncio.run(camera.glasses_take_photo())
            rpc.assert_awaited_once()
        self.assertEqual(len(blocks), 1)
        result = json.loads(blocks[0].text)
        self.assertFalse(result["ok"])
        self.assertEqual(result["error"], "WIFI_OFF")
        self.assertEqual(result["voiceTurn"], "first")
        self.assertEqual(result["retry"], {"tool": "glasses_get_photo", "capture_id": "already-taken"})
        self.assertIn("Wi-Fi", result["message"])
        video = camera.media_result({"ok": False, "delivered": False, "error": "WIFI_OFF", "captureId": "video"})
        self.assertEqual(json.loads(video[0].text)["retry"]["tool"], "glasses_get_video")

    def test_explicit_photo_never_accepts_another_capture(self) -> None:
        from unittest.mock import AsyncMock, Mock

        state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=FakeCodexHub())
        state.call_bridge_rpc = AsyncMock(return_value={"ok": True, "captureId": "other"})
        state._persist_photo_result = Mock()
        with TestClient(create_app(state)) as client:
            response = client.post("/internal/glasses/camera", headers=AUTH,
                                   json={"action": "fetch_hd", "captureId": "wanted"})
        self.assertEqual(response.json(), {"ok": False, "error": "CAPTURE_ID_MISMATCH"})
        state._persist_photo_result.assert_not_called()

    def test_deferred_upload_preserves_live_recording_and_output(self) -> None:
        import asyncio
        import tempfile
        from unittest.mock import AsyncMock

        async def exercise(cache: Path):
            codex = VoiceCaptureCodex()
            state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=codex, audio_cache_dir=cache)
            state.turn_id = "new"
            state.send_json = AsyncMock()
            for phase in ("recording", "speaking"):
                state.phase = phase
                result = await state.submit_audio_utterance(
                    _wav_b64(), fmt="wav", turn_id="old-" + phase, deferred=phase == "speaking", push_hud=True,
                )
                self.assertTrue(result["deferred"])
                await asyncio.gather(*state._background)
                self.assertEqual((state.phase, state.turn_id), (phase, "new"))
                self.assertFalse(state.tts_cancel.is_set())
                self.assertEqual([c.args[0] for c in state.send_json.await_args_list], ["history.updated"])
                state.send_json.reset_mock()
            self.assertEqual(len(codex.asked_audio), 2)
            for path in codex.asked_audio:
                self.assertEqual(Path(path).with_suffix(".answer.txt").read_text(), codex.reply)

        with tempfile.TemporaryDirectory() as td:
            asyncio.run(exercise(Path(td)))

    def test_asset_receiver_rejects_wrong_asset_gaps_and_incomplete_files(self):
        from asset_transfer import AssetReceiver
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            receiver = AssetReceiver(Path(tmp), "clip", True, "voice")
            event = {"captureId": "clip", "offset": 0, "data": "YWJj"}
            try:
                with self.assertRaisesRegex(ValueError, "CAPTURE_ID_MISMATCH"):
                    receiver.append(dict(event, captureId="other"))
                receiver.append(event)
                with self.assertRaisesRegex(ValueError, "ASSET_OFFSET_MISMATCH"):
                    receiver.append(event)
                result = receiver.finish({"ok": True, "captureId": "clip", "bytes": 3, "sha256": "wrong"})
                self.assertEqual(result["error"], "INCOMPLETE_ASSET")
                self.assertFalse(result["delivered"])
            finally:
                receiver.close()
            self.assertEqual(list(Path(tmp).iterdir()), [])

    def test_video_transfer_preserves_mp4_and_audio_track(self):
        import hashlib
        import shutil
        import subprocess
        import tempfile
        from concurrent.futures import ThreadPoolExecutor
        if not shutil.which("ffmpeg") or not shutil.which("ffprobe"):
            self.skipTest("ffmpeg and ffprobe needed for AV fixture")
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            clip = root / "input.mp4"
            subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=128x96:rate=10",
                            "-f", "lavfi", "-i", "anullsrc=r=16000:cl=mono", "-t", "1", "-c:v", "mpeg4",
                            "-c:a", "aac", str(clip)], check=True, timeout=15)
            raw = clip.read_bytes()
            state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=FakeCodexHub(),
                                    audio_cache_dir=root / "audio")
            state.turn_id = "voice"
            with TestClient(create_app(state)) as client, client.websocket_connect(BRIDGE_URL) as ws:
                ws.receive_json()
                ws.send_json({**PHONE_DEVICE_STATE, "assetTransfer": True})
                ws.send_json({"type": "ping"})
                while ws.receive_json()["type"] != "pong":
                    pass
                with ThreadPoolExecutor(1) as pool:
                    response = pool.submit(client.post, "/internal/glasses/camera", headers=AUTH,
                                           json={"action": "video", "captureId": "clip"})
                    event = ws.receive_json()
                    self.assertEqual(event["type"], "camera.asset")
                    req = {"requestId": event["requestId"], "captureId": "clip"}
                    for i in range(0, len(raw), 4096):
                        ws.send_json(dict(req, type="camera.chunk", offset=i,
                                          data=base64.b64encode(raw[i:i + 4096]).decode()))
                    ws.send_json(dict(req, type="camera.result", ok=True, source="original",
                                      bytes=len(raw), sha256=hashlib.sha256(raw).hexdigest()))
                    result = response.result(timeout=5).json()
                self.assertTrue(result["delivered"], result)
                self.assertEqual(result["voiceTurn"], "voice")
                self.assertEqual(result["audioTracks"], 1)
                self.assertEqual(result["durationMs"], 1000)
                self.assertEqual(Path(result["videoPath"]).read_bytes(), raw)
                self.assertFalse(state.asset_receivers)

    def test_camera_hd_photo_rpc(self) -> None:
        state = JarvisHubState(
            token="test-secret-token-1234567890",
            speech=FakeSpeechEngine(),
            codex=FakeCodexHub(),
        )
        app = create_app(state)
        headers = {"Authorization": "Bearer test-secret-token-1234567890"}
        fake_jpeg = _fake_sof0_jpeg(3024, 4032)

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

        fake_jpeg = _fake_sof0_jpeg(3024, 4032)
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
            with patch("device_mcp.client._headers", return_value={"Authorization": "Bearer test"}), patch(
                "device_mcp.client.httpx.AsyncClient", side_effect=fake_client
            ):
                snap_res = await mcp_glasses.mcp.call_tool("glasses_take_photo", {"high_res": False})
                hd_res = await mcp_glasses.mcp.call_tool("glasses_get_photo", {"capture_id": "latest"})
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

    def test_unsolicited_media_never_saved_or_attached(self) -> None:
        from unittest.mock import AsyncMock

        codex = FakeCodexHub()
        state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=codex)
        image = base64.b64encode(_fake_sof0_jpeg(1080, 1440)).decode()
        state.call_bridge_rpc = AsyncMock(return_value={"ok": True, "jpegBase64": image, "captureId": "requested"})
        with TestClient(create_app(state)) as client, client.websocket_connect(BRIDGE_URL) as ws:
            ws.receive_json()
            codex.active_turn_id = "active"
            for kind in ("camera.preview_pushed", "camera.hd_upgraded", "camera.context_queued"):
                ws.send_json({"type": kind, "captureId": "unsolicited", "jpegBase64": image,
                              "frames": [{"jpegBase64": image}], "kind": "video"})
            ws.send_json({"type": "ping"})
            self.assertEqual(ws.receive_json()["type"], "pong")
            self.assertFalse(list(PHOTO_CACHE_DIR.iterdir()))
            self.assertEqual(codex.steered_images, [])
            async def exercise():
                for i, question in enumerate(("今天天气", "我刚才拍了什么", "帮我拍张照", "看看屏幕上的字", "停")):
                    state.turn_id = str(i)
                    await state._run_codex_and_speak(str(i), question, speak_tts=False, push_to_hud=False)
                    self.assertEqual(codex.asked[-1], question)
                    self.assertEqual(codex.asked_images[-1], [])
            client.portal.call(exercise)
            state.call_bridge_rpc.assert_not_called()
            res = client.post("/internal/glasses/camera", headers=AUTH, json={"action": "latest_phone"}).json()
            self.assertEqual(res["captureId"], "requested")
            state.call_bridge_rpc.assert_awaited_once()
            self.assertEqual(state.call_bridge_rpc.await_args.args[0], "camera.fetch_hd")
            self.assertEqual(state.call_bridge_rpc.await_args.kwargs["captureId"], "latest")
            self.assertEqual(len(list(PHOTO_CACHE_DIR.glob("*.jpg"))), 1)

    def test_only_glasses_service_is_exported(self):
        import asyncio
        import mcp_glasses
        import register_mcp

        names = {t.name for t in asyncio.run(mcp_glasses.mcp.list_tools())}
        self.assertEqual(set(register_mcp.glasses.tools), names)
        self.assertEqual(names, {
            "glasses_status", "glasses_listen_again", "glasses_ask", "glasses_end_conversation",
            "glasses_hud_show", "glasses_hud_page", "glasses_show_image", "glasses_take_photo",
            "glasses_get_photo", "glasses_list_captures", "glasses_record_video", "glasses_get_video",
            "phone_list_photos", "phone_get_photo", "phone_list_files", "phone_read_file",
        })

    def test_legacy_device_rpc_is_independent_of_mcp_exports(self):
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
                            payload["jpegBase64"] = base64.b64encode(_fake_sof0_jpeg(1080, 1440)).decode("ascii")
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

    def test_video_mcp_links_only_a_delivered_asset(self):
        import asyncio
        import tempfile
        from unittest.mock import AsyncMock, patch
        import mcp_glasses

        async def exercise(path):
            path.write_bytes(b"mock payload")
            rpc = AsyncMock()
            async def call(name, **params):
                result = await mcp_glasses.mcp.call_tool(name, params)
                return result.content if hasattr(result, "content") else list(result)
            with patch("device_mcp.glasses.camera.post_json", rpc):
                rpc.return_value = {"ok": True, "delivered": False, "recording": "started"}
                blocks = await call("glasses_record_video", action="start")
                self.assertEqual(len(blocks), 1)
                self.assertEqual(rpc.await_args.args[1]["action"], "start")
                rpc.return_value = {"ok": True, "videoPath": str(path), "delivered": True}
                for name, params in (("glasses_record_video", {"action": "timed", "duration_sec": 4}),
                                     ("glasses_record_video", {"action": "stop"}),
                                     ("glasses_get_video", {"capture_id": "v"})):
                    text, file = await call(name, **params)
                    self.assertTrue(json.loads(text.text)["delivered"])
                    self.assertEqual(file.type, "resource_link")
                    self.assertEqual(str(file.uri), path.as_uri())
                rpc.reset_mock()
                await call("glasses_get_video", capture_id="")
                await call("glasses_record_video", duration_sec=0)
                rpc.assert_not_awaited()

        with tempfile.TemporaryDirectory() as td:
            asyncio.run(exercise(Path(td) / "clip.mp4"))

    def test_dual_engine_voice_switching_mastering_and_prosody(self) -> None:
        import tempfile
        from threading import Event
        from neural_voice import compute_utterance_gain, master_float_to_pcm24k

        # 1. Prosody-preserving phrase boundary: avoids 16-char comma chops mid-turn, allows fast first_chunk split
        clause = "我已经看清你眼前的画面了，而且光线非常清晰，"
        self.assertEqual(phrase_boundary(clause, first_chunk=False), 0)
        self.assertEqual(phrase_boundary(clause, first_chunk=True), len(clause))
        self.assertEqual(clean_for_tts("请查看 `/Users/example/Projects/jarvis/server/jarvis/jarvisd.py`"), "请查看 jarvisd.py")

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

    def test_anti_echo_full_duplex_barge_in(self) -> None:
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
        with TestClient(app) as client:
            with client.websocket_connect("/ws/bridge?token=test-secret-token-1234567890") as ws:
                ws.receive_json()  # welcome
                ws.send_json({"type": "device.state", "glassesConnected": True})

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
        # 2. Pure-Python SOF0 JPEG header parser accurately distinguishes 240x320 thumbnails from 1920x2560 HD images
        import tempfile
        from pathlib import Path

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

    def test_history_and_photo_serving(self) -> None:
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

                    codex.recorded_turns.append({"text": "帮我检查一下后端服务状态", "answer": "已检查", "images": []})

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

                state.turn_id = "deck"
                client.portal.call(state._dispatch_finalized_transcript, "deck", "详细描述一下桌面", time.monotonic(), 0)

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

                ws.send_json({"type": "hud.page", "action": "next"})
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

    def test_portal_available_on_normal_start_and_only_dials_on_demand(self) -> None:
        import asyncio
        from unittest.mock import Mock, patch

        async def exercise_origin():
            return asyncio.StreamReader(), Mock(), 200

        state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=FakeCodexHub())
        with patch("portal_probe._origin", side_effect=exercise_origin) as dial:
            with TestClient(create_app(state)) as client, client.websocket_connect(BRIDGE_URL) as ws:
                self.assertTrue(ws.receive_json()["lensPortal"])
                ws.send_json({"type": "lens.portal", "op": "open", "id": "invalid"})
                ws.send_json({"type": "ping", "ts": 23})
                self.assertEqual(ws.receive_json(), {"type": "pong", "ts": 23})
                dial.assert_not_called()
                for kind, key in (("lens.portal", "a" * 36), ("lab.portal", "b" * 36)):
                    ws.send_json({"type": kind, "op": "open", "id": key})
                    self.assertEqual(ws.receive_json(), {"type": kind, "op": "ready", "id": key})
                    ws.send_json({"type": kind, "op": "close", "id": key})
                self.assertEqual(dial.call_count, 2)
                self.assertEqual(state.phase, "idle")

    def test_failed_portal_does_not_claim_connectivity(self) -> None:
        from unittest.mock import patch
        state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=FakeCodexHub())
        with patch("portal_probe._origin", side_effect=ConnectionError("offline")):
            with TestClient(create_app(state)) as client, client.websocket_connect(BRIDGE_URL) as ws:
                ws.receive_json()
                key = "e" * 36
                ws.send_json({"type": "lens.portal", "op": "open", "id": key})
                self.assertEqual(ws.receive_json(), {"type": "lens.portal", "op": "end", "id": key})
                ws.send_json({"type": "ping", "ts": 4})
                self.assertEqual(ws.receive_json(), {"type": "pong", "ts": 4})

    def test_slow_portal_probe_does_not_block_the_bridge(self) -> None:
        import asyncio
        from unittest.mock import patch

        started = threading.Event()
        cancelled = threading.Event()

        async def slow_origin():
            started.set()
            try:
                await asyncio.Event().wait()
            finally:
                cancelled.set()

        state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=FakeCodexHub())
        with patch("portal_probe._origin", slow_origin):
            with TestClient(create_app(state)) as client, client.websocket_connect(BRIDGE_URL) as ws:
                ws.receive_json()
                ws.send_json({"type": "lens.portal", "op": "open", "id": "b" * 36})
                self.assertTrue(started.wait(2))
                ws.send_json({"type": "ping", "ts": 90})
                self.assertEqual(ws.receive_json(), {"type": "pong", "ts": 90})
                self.assertFalse(cancelled.is_set())
                ws.send_json({"type": "lens.portal", "op": "close", "id": "b" * 36})
                self.assertTrue(cancelled.wait(2))
                self.assertEqual(state.phase, "idle")

    def test_phone_composer_and_rebinding_disabled(self) -> None:
        codex = FakeCodexHub()
        state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=codex)
        with TestClient(create_app(state)) as client, client.websocket_connect(BRIDGE_URL) as ws:
            ws.receive_json()
            for action in ("send", "hud", "speak"):
                body = {"type": f"chat.{action}", "text": "拍照", "snapPhoto": True,
                        "images": [{"jpegBase64": "YQ=="}]}
                self.assertIn(client.post(f"/api/v1/chat/{action}", headers=AUTH, json=body).status_code, (404, 405))
                ws.send_json(body)
            self.assertEqual(client.post("/api/v1/master-thread", headers=AUTH, json={"threadId": "other"}).status_code, 405)
            ws.send_json({"type": "ping"})
            self.assertEqual(ws.receive_json()["type"], "pong")
            self.assertEqual(codex.asked, [])
            self.assertFalse(list(PHOTO_CACHE_DIR.iterdir()))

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

        self.assertTrue(mod.validate_message("fix(hub):\t描述不能使用制表符"))
        self.assertTrue(mod.validate_message("fix(hub):  两个空格"))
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
                        {"type": "mic.local_start", "turnId": "va1b2c3d", "source": "glasses", "handsFree": True, "autoEndpoint": True}
                    )
                    sync = log.wait_for(
                        lambda m: m["type"] == "state.sync" and m["state"]["phase"] == "starting" and m["state"]["turnId"] == "va1b2c3d"
                    )
                    self.assertIsNotNone(sync)
                    ws.send_json({"type": "mic.started", "turnId": "va1b2c3d", "source": "glasses"})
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
                    self.assertNotIn("阿杰", codex.asked[0])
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
                    self.assertEqual(list(cache.glob("*.wav")), [saved])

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

    def test_audio_http_retry_retention_and_replay(self) -> None:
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

                for i in range(35):
                    stale = cache / f"utt_stale_{i:02d}.wav"
                    stale.write_bytes(b"RIFF....WAVE")
                    os.utime(stale, (1_600_000_000 + i, 1_600_000_000 + i))
                body = {
                    "turnId": "vhttp001",
                    "format": "m4a",
                    "durationMs": 4200,
                    "handsFree": False,
                    "speak": True,
                    "pushHud": True,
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
                # A missing bridge must not trigger the old streaming synthesizer.
                self.assertEqual(speech.synthesized, [])
                self.assertFalse(state.hud_active)
                self.assertEqual(saved.parent.resolve(), cache.resolve())
                self.assertTrue(saved.is_file())
                self.assertEqual(cache.stat().st_mode & 0o777, 0o700)
                self.assertEqual(saved.stat().st_mode & 0o777, 0o600)
                self.assertEqual(len(list(cache.glob("utt_stale_*.wav"))), 35)
                self.assertTrue(saved.with_suffix(".answer.txt").is_file())
                url_saved = "/api/v1/recordings/" + saved.name
                self.assertEqual(client.get(url_saved).status_code, 401)
                self.assertEqual(client.get(url_saved, headers=AUTH).content, saved.read_bytes())
                self.assertEqual(client.get(url_saved + ".txt", headers=AUTH).status_code, 404)

                # The HTTP fallback may retry the same upload: it is acknowledged and not answered twice.
                again = client.post(url, headers=AUTH, json=body).json()
                self.assertEqual((again["ok"], again.get("duplicate")), (True, True))
                self.assertEqual(len(codex.asked), 1)
                fresh = JarvisHubState(token=TEST_TOKEN, speech=speech, codex=codex, audio_cache_dir=cache)
                with TestClient(create_app(fresh)) as restarted:
                    self.assertTrue(restarted.post(url, headers=AUTH, json=body).json()["duplicate"])
                    conflict = restarted.post(url, headers=AUTH, json=_upload("vhttp001")).json()
                    self.assertEqual(conflict["error"], "TURN_ID_CONFLICT")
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
                    ws.send_json({"type": "mic.local_start", "turnId": "vctl0001", "source": "glasses", "handsFree": False, "autoEndpoint": False})
                    self.assertIsNotNone(
                        log.wait_for(lambda m: m["type"] == "state.sync" and m["state"]["phase"] == "starting" and m["state"]["turnId"] == "vctl0001")
                    )
                    ws.send_json({"type": "mic.started", "turnId": "vctl0001", "source": "glasses"})
                    self.assertIsNotNone(
                        log.wait_for(lambda m: m["type"] == "state.sync" and m["state"]["phase"] == "recording" and m["state"]["turnId"] == "vctl0001")
                    )
                    stop_res = client.post("/api/v1/talk/stop", headers=AUTH).json()
                    self.assertEqual(stop_res["phase"], "recording")
                    self.assertEqual([m["turnId"] for m in log.of_type("mic.stop")], ["vctl0001"])
                    ws.send_json({"type": "mic.cancelled", "turnId": "vctl0001", "reason": "cancelled"})
                    self.assertIsNotNone(_idle_sync(log, "vctl0001"))

                    # 2. A turn jarvisd starts hands the endpointing parameters to the phone and paints no listening prompt.
                    ws.send_json({"type": "button.start", "source": "glasses", "autoEndpoint": False})
                    mic_start = log.wait_for(lambda m: m["type"] == "mic.start")
                    self.assertIsNotNone(mic_start)
                    self.assertEqual(mic_start["source"], "glasses")
                    self.assertFalse(mic_start["autoEndpoint"])
                    self.assertFalse(mic_start["handsFree"])
                    ws.send_json({"type": "mic.started", "turnId": mic_start["turnId"], "source": "glasses"})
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
                    ws.send_json({"type": "mic.local_start", "turnId": "vwatch001", "source": "glasses"})
                    self.assertIsNotNone(
                        log.wait_for(lambda m: m["type"] == "state.sync" and m["state"]["phase"] == "starting" and m["state"]["turnId"] == "vwatch001")
                    )
                    self.assertIsNotNone(_idle_sync(log, "vwatch001", timeout=3))
                    self.assertIsNotNone(log.wait_for(lambda m: m["type"] == "mic.cancel" and m["turnId"] == "vwatch001", timeout=1))
                    state.direct_turn_watchdog_sec = 135.0

                    # 4. The phone paginates the deck itself: its cursor is mirrored, page commands address that cursor.
                    deck_text = "\n".join(f"第{i}条：光波导镜片多页自动排版与语音同步翻页的验证文本。" for i in range(1, 10))
                    pages, _ = paginate_for_hud(deck_text)
                    async def present():
                        await state.present_hud_document(deck_text, turn_id="hud-local", render=False)
                    client.portal.call(present)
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

                    ws.send_json({"type": "hud.local_page", "turnId": "old", "pageIndex": 0,
                                  "pageCount": 1, "pages": ["过期"]})
                    ws.send_json({"type": "hud.local_page", "turnId": "hud-local", "pageIndex": 1,
                                  "pageCount": 2, "pages": ["开头", "结尾"]})
                    for _ in range(100):
                        if state.hud_pages == ["开头", "结尾"]:
                            break
                        time.sleep(0.01)
                    self.assertEqual((state.hud_pages, state.hud_page_index), (["开头", "结尾"], 1))
                    self.assertEqual(len(log.of_type("hud.show")), 1)

                    # 5. A barge-in promoted on the phone interrupts the speaking turn and is live at once.
                    state.phase = "speaking"
                    state.turn_id = "vspeaking"
                    state.active_turn_task = None
                    ws.send_json(
                        {
                            "type": "mic.local_start",
                            "turnId": "vbarge001",
                            "source": "glasses",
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

    def test_phone_edge_mcp_playback_and_timeout(self) -> None:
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
                        async def speak():
                            state._track(state.speak_standalone("短句", turn_prefix="mcp"))
                        client.portal.call(speak)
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

    def test_phone_receives_trailing_delta_before_wait_and_clause_before_turn_finishes(self) -> None:
        import asyncio
        import tempfile

        class Burst(FakeCodexHub):
            async def ask_master(self, text, *, on_delta, **kwargs):
                await on_delta("有")
                await on_delta("九个字")
                await asyncio.wait_for(proceed.wait(), 4)
                await on_delta("完整回答。")
                await asyncio.wait_for(finish.wait(), 4)
                return "有九个字完整回答。"

        with tempfile.TemporaryDirectory() as td:
            state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=Burst(), audio_cache_dir=Path(td))
            with TestClient(create_app(state)) as client, client.websocket_connect(BRIDGE_URL) as ws:
                proceed, finish = asyncio.Event(), asyncio.Event()
                log = BridgeLog(ws)
                ws.send_json(PHONE_DEVICE_STATE)
                ws.send_json(_upload("burst", pushHud=True))
                self.assertIsNotNone(log.wait_for(lambda m: m["type"] == "chat.delta" and m["text"] == "有九个字", 1))
                self.assertEqual(log.of_type("tts.start"), [])
                client.portal.call(proceed.set)
                self.assertIsNotNone(log.wait_for(lambda m: m["type"] == "tts.clause", 1))
                with log._lock:
                    ordered = [m["type"] for m in log._messages if m["type"] in ("chat.delta", "tts.start", "tts.clause")]
                self.assertEqual(ordered[-3:], ["chat.delta", "tts.start", "tts.clause"])
                self.assertEqual(log.of_type("chat.delta")[-1]["text"], "有九个字完整回答。")
                client.portal.call(finish.set)
                self.assertIsNotNone(log.wait_for(lambda m: m["type"] == "tts.end"))
                ws.send_json({"type": "tts.done", "turnId": "burst", "playedMs": 1800})
                self.assertIsNotNone(_idle_sync(log, "burst"))
                self.assertEqual(len(log.of_type("tts.clause")), 1)

    def test_phone_deck_replaces_server_line_breaks_only_for_valid_pages(self) -> None:
        state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=FakeCodexHub())
        state.hud_pages = ["手机分页和这里不同"]
        state.adopt_hud_cursor(1, 2, ["手机分页", "和这里不同"])
        self.assertEqual(state.hud_page_index, 1)
        self.assertEqual(state.hud_pages[1], "和这里不同")
        for bad in (["只有一页"], [False, "乙"], ["", "乙"], "甲乙"):
            state.adopt_hud_cursor(0, 2, bad)
            self.assertEqual((state.hud_page_index, len(state.hud_pages)), (1, 2))

    def test_streamed_figure_never_speaks_the_attachment_key(self):
        caption = "湖岸 (示意) " + "说明，" * 29
        answer = "先看这张图。\n![" + caption + "](图1234567890af)\n图中的标记。"
        stream = PhoneClauseStream()
        clauses = [clause for char in answer for clause in stream.feed(char)] + stream.flush()
        self.assertEqual("".join(c[1] for c in clauses), answer)
        spoken = "".join(clean_for_tts(c[1]) for c in clauses)
        self.assertIn(caption, spoken)
        self.assertNotIn("1234567890af", spoken)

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

        self.assertEqual(next_phone_clause_end("十一。", first=True, eof=False), 3)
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
            self.assertEqual([p for m, p in conn.calls if m == "thread/resume"],
                             [{"threadId": "thread-jarvis-master-01", "excludeTurns": True}])
            turn_start = [params for method, params in conn.calls if method == "turn/start"][0]
            self.assertEqual(turn_start["effort"], "medium")
            self.assertEqual(
                turn_start["input"],
                [
                    {"type": "text", "text": VOICE_DIRECT_NOTE},
                    {"type": "localImage", "path": str(image)},
                    {"type": "localAudio", "path": str(audio)},
                ],
            )
            class LegacyConn(RecordingConn):
                async def call(self, method, params, timeout=None):
                    if method == "thread/resume" and "excludeTurns" in params:
                        from codex_hub import CodexRpcError
                        self.calls.append((method, params))
                        raise CodexRpcError(-32602, "unknown parameter")
                    return await super().call(method, params, timeout)

            legacy = LegacyConn()
            asyncio.run(ask(legacy))
            self.assertEqual([m for m, _ in legacy.calls], ["thread/resume", "thread/resume", "turn/start"])
            self.assertNotIn("excludeTurns", legacy.calls[1][1])
            self.assertEqual(legacy.calls[2][1]["effort"], "medium")

            plain = RecordingConn()
            asyncio.run(ask(plain))
            plain_start = [params for method, params in plain.calls if method == "turn/start"][0]
            self.assertEqual(plain_start["effort"], "medium")
            self.assertEqual([i["type"] for i in plain_start["input"]], ["text"])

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
        # An Application Support override that points into the checkout falls back to the private user cache.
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
                on_accepted=None,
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
                    state.turn_id = "legacy"
                    client.portal.call(state._dispatch_finalized_transcript, "legacy", "查查北京今晚活动", time.monotonic(), 0)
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


    def test_continuous_full_duplex_followup_coordination_phone_and_legacy(self) -> None:
        import tempfile

        # 1. Phone bridge reporting `continuousFollowUp = True`: jarvisd emits ZERO competing `mic.start` on `tts.done`
        # (even when the answer ends with `？`), and seamlessly accepts `mic.local_start(followUp=True)` -> `mic.audio`
        # as well as `mic.cancelled(reason="no_speech")` returning to `idle`.
        speech = FakeSpeechEngine()
        codex = VoiceCaptureCodex(reply="已经查好了，今晚三里屯有一场爵士演出，要去看看吗？", split_at="，")
        with tempfile.TemporaryDirectory() as td:
            state = JarvisHubState(token=TEST_TOKEN, speech=speech, codex=codex, audio_cache_dir=Path(td))
            app = create_app(state)
            with TestClient(app) as client:
                with client.websocket_connect(BRIDGE_URL) as ws:
                    log = BridgeLog(ws)
                    ws.send_json({**PHONE_DEVICE_STATE, "continuousFollowUp": True})
                    st = client.get("/api/v1/status", headers=AUTH).json()
                    self.assertIs(st["device"]["continuousFollowUp"], True)

                    ws.send_json(_upload("vcfu0001", format="m4a", durationMs=2200, handsFree=True, pushHud=True, audioBase64=_m4a_b64()))
                    tts_end_1 = log.wait_for(lambda m: m["type"] == "tts.end" and m["turnId"] == "vcfu0001")
                    self.assertIsNotNone(tts_end_1)
                    self.assertEqual(state.awaiting_followup_for_turn, "")

                    # Phone finishes playback and immediately opens its own 0ms local 8s follow-up window back-to-back.
                    ws.send_json({"type": "tts.done", "turnId": "vcfu0001", "playedMs": 3100})
                    ws.send_json(
                        {
                            "type": "mic.local_start",
                            "turnId": "vcfu0002",
                            "source": "glasses",
                            "handsFree": True,
                            "autoEndpoint": True,
                            "followUp": True,
                        }
                    )
                    self.assertIsNotNone(
                        log.wait_for(
                            lambda m: m["type"] == "state.sync"
                            and m["state"]["phase"] == "starting"
                            and m["state"]["turnId"] == "vcfu0002"
                        )
                    )
                    self.assertEqual(state.turn_no_speech_timeout, 8.0)
                    self.assertTrue(state.turn_follow_up)
                    # jarvisd must NOT have emitted any server `mic.start` or spurious `tts.interrupt`.
                    self.assertEqual(log.of_type("mic.start"), [])
                    self.assertEqual(log.of_type("tts.interrupt"), [])

                    ws.send_json({"type": "mic.started", "turnId": "vcfu0002", "source": "glasses"})
                    self.assertIsNotNone(
                        log.wait_for(
                            lambda m: m["type"] == "state.sync"
                            and m["state"]["phase"] == "recording"
                            and m["state"]["turnId"] == "vcfu0002"
                        )
                    )
                    codex.reply = "好的，门票信息已经发到你手机上了。"
                    codex.split_at = "，"
                    ws.send_json(_upload("vcfu0002", format="m4a", durationMs=1800, handsFree=True, pushHud=True, audioBase64=_m4a_b64()))
                    tts_end_2 = log.wait_for(lambda m: m["type"] == "tts.end" and m["turnId"] == "vcfu0002")
                    self.assertIsNotNone(tts_end_2)
                    ws.send_json({"type": "tts.done", "turnId": "vcfu0002", "playedMs": 2400})
                    self.assertIsNotNone(_idle_sync(log, "vcfu0002"))
                    self.assertEqual(log.of_type("mic.start"), [])

                    # Next 8s follow-up window hears no speech -> phone sends `mic.cancelled(reason="no_speech")` -> clean `idle`.
                    mark = log.mark()
                    ws.send_json(
                        {
                            "type": "mic.local_start",
                            "turnId": "vcfu0003",
                            "source": "glasses",
                            "handsFree": True,
                            "autoEndpoint": True,
                            "followUp": True,
                        }
                    )
                    ws.send_json({"type": "mic.started", "turnId": "vcfu0003", "source": "glasses"})
                    self.assertIsNotNone(
                        log.wait_for(
                            lambda m: m["type"] == "state.sync"
                            and m["state"]["phase"] == "recording"
                            and m["state"]["turnId"] == "vcfu0003",
                            after=mark,
                        )
                    )
                    ws.send_json({"type": "mic.cancelled", "turnId": "vcfu0003", "reason": "no_speech"})
                    self.assertIsNotNone(_idle_sync(log, "vcfu0003", after=mark))
                    self.assertEqual(log.of_type("mic.start"), [])
                    self.assertEqual(log.of_type("hud.show"), [])
                    self.assertEqual(log.binary_frames, 0)
                    self.assertEqual(len(codex.asked_audio), 2)

        # 2. Legacy bridge (`speaker_task` binary TTS path, `continuousFollowUp` unset / not False): even when the
        # hands-free answer ends with a declarative period `。`, `tts.done` opens an 8.0s follow-up `mic.start`.
        legacy_speech = FakeSpeechEngine()
        legacy_codex = FakeCodexHub()  # returns "前端会话的单测已经全部通过。没有发现报错。" (ends with `。`)
        legacy_state = JarvisHubState(token=TEST_TOKEN, speech=legacy_speech, codex=legacy_codex)
        legacy_app = create_app(legacy_state)
        with TestClient(legacy_app) as client:
            with client.websocket_connect(BRIDGE_URL) as ws:
                legacy_speech.final_text = "嘿贾维斯，检查一下单测状态"
                ws.receive_json()  # bridge.welcome
                ws.send_json({"type": "device.state", "glassesConnected": True, "customWakePhrase": "Hey Jarvis"})
                ws.send_json({"type": "wake.start", "interactionId": "wake-decl-01", "customWakePhrase": "Hey Jarvis"})
                ws.send_bytes((np.ones(4800, dtype="<i2") * 1200).tobytes())
                ws.send_json(
                    {"type": "wake.stream_end", "interactionId": "wake-decl-01", "wakeWord": "Hey Jarvis", "wakeWordOnly": False}
                )
                tts_tid = ""
                for _ in range(35):
                    raw = ws.receive()
                    if raw.get("bytes"):
                        continue
                    msg = json.loads(raw["text"])
                    if msg["type"] == "tts.start":
                        tts_tid = msg["turnId"]
                    if msg["type"] == "state.sync" and msg["state"]["phase"] == "idle" and tts_tid:
                        break
                self.assertTrue(bool(tts_tid))
                self.assertEqual(legacy_state.awaiting_followup_for_turn, tts_tid)

                ws.send_json({"type": "tts.done", "turnId": tts_tid, "playedMs": 1900})
                followup_cmd = None
                for _ in range(15):
                    raw = ws.receive()
                    if raw.get("bytes"):
                        continue
                    msg = json.loads(raw["text"])
                    if msg["type"] == "mic.start":
                        followup_cmd = msg
                        break
                self.assertIsNotNone(followup_cmd)
                assert followup_cmd is not None
                self.assertEqual(followup_cmd.get("earcon"), "followup")
                self.assertEqual(followup_cmd.get("noSpeechTimeoutSec"), 8.0)
                self.assertEqual(legacy_state.turn_no_speech_timeout, 8.0)
                ws.send_json({"type": "mic.started", "turnId": followup_cmd["turnId"], "source": "glasses"})


    def test_reconnect_welcome_and_pong_do_not_wait_for_stale_socket(self) -> None:
        import asyncio
        from unittest.mock import AsyncMock, Mock

        async def run():
            state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=FakeCodexHub())
            endpoint = next(r.endpoint for r in create_app(state).routes if r.path == "/ws/bridge")
            old = AsyncMock()
            state.bridge_ws = old
            closing, release = asyncio.Event(), asyncio.Event()

            async def stuck_close(code):
                closing.set()
                await release.wait()

            old.close.side_effect = stuck_close
            new = Mock(headers={"authorization": AUTH["Authorization"]}, query_params={},
                       accept=AsyncMock(), send_text=AsyncMock())
            new.receive = AsyncMock(side_effect=[
                {"type": "websocket.receive", "text": '{"type":"ping"}'},
                {"type": "websocket.disconnect"},
            ])
            # A blocked write and a half-open close can both outlive the phone's new handshake.
            async with state.ws_send_lock:
                try:
                    await asyncio.wait_for(endpoint(new), 1)
                    await asyncio.wait_for(closing.wait(), 1)
                    self.assertEqual([json.loads(c.args[0])["type"] for c in new.send_text.await_args_list],
                                     ["bridge.welcome", "pong"])
                    self.assertFalse(state.device["phoneConnected"])
                finally:
                    release.set()
                    await asyncio.gather(*state._background)

        asyncio.run(run())

    def test_discovery_checks_live_phone_membership_at_health_and_welcome(self) -> None:
        from starlette.websockets import WebSocketDisconnect

        phone = "100.64.0.3"
        state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=FakeCodexHub(),
                               trusted_tailnet_ips={phone})
        headers = {"X-Jarvis-Discovery": "1"}
        state.mac_name = lambda: "studio-mini"
        with TestClient(create_app(state), client=(phone, 50000)) as client:
            self.assertNotIn("phoneDiscovery", client.get("/api/v1/health").json())
            self.assertNotIn("macName", client.get("/api/v1/health", headers=headers).json())
            self.assertFalse(client.get("/api/v1/health", headers=headers).json()["phoneDiscovery"])
            allowed = {phone}
            state.phone_discovery = allowed.__contains__
            self.assertTrue(client.get("/api/v1/health", headers=headers).json()["phoneDiscovery"])
            allowed.clear()
            with self.assertRaises(WebSocketDisconnect):
                with client.websocket_connect("/ws/bridge", headers=headers):
                    pass
            self.assertFalse(state.device["phoneConnected"])
            allowed.add(phone)
            with client.websocket_connect("/ws/bridge", headers=headers) as ws:
                welcome = ws.receive_json()
                self.assertEqual(welcome["type"], "bridge.welcome")
                self.assertEqual(welcome["macName"], "studio-mini")
            state.mac_name = lambda: "renamed-mac"
            with client.websocket_connect("/ws/bridge", headers=headers) as ws:
                self.assertEqual(ws.receive_json()["macName"], "renamed-mac")

    def test_tailscale_intranet_token_free_auth_and_csrf_origin_guard(self) -> None:
        from starlette.websockets import WebSocketDisconnect
        from unittest.mock import patch

        # 1. Tailscale IPv4 CGNAT (100.64.0.0/10), IPv4-mapped IPv6, and Tailscale ULA IPv6 (fd7a:115c:a1e0::/48) checks
        self.assertTrue(is_tailscale_ip("100.64.0.0"))
        self.assertTrue(is_tailscale_ip("100.64.10.36"))
        self.assertTrue(is_tailscale_ip("100.127.255.255"))
        self.assertTrue(is_tailscale_ip("::ffff:100.64.10.36"))
        self.assertTrue(is_tailscale_ip("fd7a:115c:a1e0::1234%utun4"))
        self.assertFalse(is_tailscale_ip("100.63.255.255"))
        self.assertFalse(is_tailscale_ip("100.128.0.0"))
        self.assertFalse(is_tailscale_ip("192.0.2.88"))
        self.assertFalse(is_tailscale_ip("127.0.0.1"))
        self.assertFalse(is_tailscale_ip("fe80::1"))
        self.assertFalse(is_tailscale_ip(""))

        parsed_peers = _parse_tailscale_status_ips(
            json.dumps(
                {
                    "BackendState": "Running",
                    "Self": {"TailscaleIPs": ["100.64.10.12", "fd7a:115c:a1e0::12"]},
                    "Peer": {"nodekey:phone": {"TailscaleIPs": ["100.64.10.36", "fd7a:115c:a1e0::36"]}},
                }
            )
        )
        self.assertEqual(parsed_peers, frozenset({"100.64.10.12", "100.64.10.36", "fd7a:115c:a1e0::12", "fd7a:115c:a1e0::36"}))
        self.assertEqual(_parse_tailscale_status_ips(json.dumps({"BackendState": "Stopped"})), frozenset())

        state = JarvisHubState(
            token=TEST_TOKEN,
            speech=FakeSpeechEngine(),
            codex=FakeCodexHub(),
            trusted_tailnet_ips={"100.64.10.36", "fd7a:115c:a1e0::36"},
        )
        app = create_app(state)

        # 2. Verified Tailnet peer (`100.64.10.36`) succeeds with NO token and even with a stale/wrong token
        # when no browser `Origin` header is present (both check_request_auth, HTTP, and /ws/bridge).
        self.assertTrue(state.check_request_auth(client_host="100.64.10.36"))
        self.assertTrue(state.check_request_auth(client_host="::ffff:100.64.10.36", auth_header="Bearer stale-other-mac-token"))
        self.assertTrue(state.check_request_auth(client_host="fd7a:115c:a1e0::36%utun2", query_token="wrong-query-token"))

        with TestClient(app, client=("100.64.10.36", 51234)) as ts_client:
            self.assertEqual(ts_client.get("/api/v1/status").status_code, 200)
            self.assertEqual(
                ts_client.get("/api/v1/status", headers={"Authorization": "Bearer stale-token-from-laptop"}).status_code,
                200,
            )
            with ts_client.websocket_connect("/ws/bridge") as ws:
                self.assertEqual(ws.receive_json()["type"], "bridge.welcome")
            with ts_client.websocket_connect("/ws/bridge?token=stale-token-from-laptop") as ws:
                self.assertEqual(ws.receive_json()["type"], "bridge.welcome")

            # 3. Browser CSRF / CSWSH guard: any non-empty `Origin` header from a Tailnet IP without valid token is rejected!
            self.assertFalse(state.check_request_auth(client_host="100.64.10.36", origin_header="https://evil.example"))
            self.assertFalse(
                state.check_request_auth(
                    client_host="100.64.10.36",
                    auth_header="Bearer stale-token",
                    origin_header="null",
                )
            )
            self.assertEqual(
                ts_client.get("/api/v1/status", headers={"Origin": "https://evil.example"}).status_code,
                401,
            )
            self.assertEqual(
                ts_client.get(
                    "/api/v1/status",
                    headers={"Authorization": "Bearer wrong", "Origin": "https://evil.example"},
                ).status_code,
                401,
            )
            with self.assertRaises(WebSocketDisconnect) as ws_csrf:
                with ts_client.websocket_connect("/ws/bridge", headers={"Origin": "https://evil.example"}):
                    pass
            self.assertEqual(ws_csrf.exception.code, 4401)

            # Internal MCP endpoints remain strictly bound to 127.0.0.1 / ::1 + valid Bearer token
            self.assertEqual(ts_client.post("/internal/glasses/hud", json={"close": True}).status_code, 403)

        # 4. Non-Tailnet IP (`192.0.2.88`) and unlisted CGNAT IP (`100.99.88.77`) without valid token are rejected!
        self.assertFalse(state.check_request_auth(client_host="192.0.2.88"))
        self.assertFalse(state.check_request_auth(client_host="100.99.88.77"))
        with TestClient(app, client=("192.0.2.88", 52345)) as lan_client:
            self.assertEqual(lan_client.get("/api/v1/status").status_code, 401)
            self.assertEqual(
                lan_client.get("/api/v1/status", headers={"Authorization": "Bearer wrong-token"}).status_code,
                401,
            )
            with self.assertRaises(WebSocketDisconnect) as ws_lan:
                with lan_client.websocket_connect("/ws/bridge"):
                    pass
            self.assertEqual(ws_lan.exception.code, 4401)

            # 5. Valid Bearer token always succeeds regardless of client IP or browser Origin header.
            self.assertEqual(
                lan_client.get(
                    "/api/v1/status",
                    headers={**AUTH, "Origin": "https://local-dashboard.example"},
                ).status_code,
                200,
            )

        # A local tunnel is insufficient when peer verification fails. Token-based access still works.
        auto_state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=FakeCodexHub())
        with patch("jarvisd._TAILNET_PEER_CACHE", None), patch("tailscale_cli.find", return_value=""), patch(
            "jarvisd.detect_mac_endpoints", return_value={"macTailscaleIp": "100.64.10.12"}
        ):
            self.assertFalse(auto_state.check_request_auth(client_host="100.64.10.36"))
            self.assertTrue(auto_state.check_request_auth(client_host="100.64.10.36", auth_header=AUTH["Authorization"]))
            self.assertFalse(auto_state.check_request_auth(client_host="100.64.10.36", origin_header="https://evil.example"))
            self.assertFalse(auto_state.check_request_auth(client_host="192.0.2.88"))


    def test_stopping_output_during_generation_preserves_work_and_archive(self) -> None:
        import asyncio
        import tempfile
        from unittest.mock import AsyncMock

        async def exercise(reason: str, cache: Path):
            entered, release = asyncio.Event(), asyncio.Event()
            codex = VoiceCaptureCodex()
            codex.interrupt_master = AsyncMock()
            state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=codex, audio_cache_dir=cache)
            state.device.update(PHONE_DEVICE_STATE)
            state.bridge_ws = AsyncMock()
            sent = []

            async def send(kind, **kwargs):
                sent.append((kind, kwargs))
                return True

            async def ask(text, *, on_delta, **kwargs):
                await on_delta("这是第一句，已经开始播放了。" * 4)
                entered.set()
                await release.wait()
                await on_delta("不应该朗读这一句。")
                return "完整回答留在历史中。"

            state.send_json = send
            codex.ask_master = ask
            await state.submit_audio_utterance(_wav_b64(), fmt="wav", turn_id=reason, push_hud=True)
            task = state.active_turn_task
            await asyncio.wait_for(entered.wait(), 2)
            self.assertTrue(any(name == "tts.start" for name, _ in sent))
            if reason == "barge":
                await state.register_local_voice_turn("next", barge=True)
                self.assertEqual(state.phase, "recording")
                state._release_direct_turn_watchdog()
            else:
                await state.stop_presentation(reason, notify=False)
            boundary = len(sent)
            release.set()
            await asyncio.wait_for(task, 2)
            codex.interrupt_master.assert_not_awaited()
            self.assertEqual([name for name, _ in sent[boundary:]], ["history.updated"])
            self.assertEqual(next(cache.glob("*.answer.txt")).read_text(), "完整回答留在历史中。")
            if reason == "barge":
                self.assertEqual((state.turn_id, state.phase), ("next", "recording"))
            state.tts_executor.shutdown(wait=False)

        for reason in ("manual", "barge"):
            with self.subTest(reason=reason), tempfile.TemporaryDirectory() as td:
                asyncio.run(exercise(reason, Path(td)))

    def test_off_head_closes_recorder_and_blocks_late_mic_and_speech(self) -> None:
        state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=VoiceCaptureCodex())
        with TestClient(create_app(state)) as client, client.websocket_connect(BRIDGE_URL) as ws:
            ws.receive_json()
            ws.send_json(PHONE_DEVICE_STATE)
            ws.send_json({"type": "mic.local_start", "turnId": "wearing"})
            self.assertEqual(ws.receive_json()["state"]["phase"], "starting")
            ws.send_json({"type": "device.state", "hinge": "CLOSED"})
            ws.send_json({"type": "mic.started", "turnId": "wearing"})
            ws.send_json({"type": "mic.local_start", "turnId": "late"})
            self.assertEqual(ws.receive_json()["type"], "mic.rejected")
            self.assertEqual(state.phase, "idle")
            self.assertIsNone(state.direct_turn_watchdog)
            res = client.post("/internal/glasses/speak", headers=AUTH, json={"text": "test"})
            self.assertEqual(res.status_code, 503)

    def test_doff_then_redon_and_late_stop_do_not_reopen_or_cancel_other_turns(self) -> None:
        from unittest.mock import AsyncMock
        codex = VoiceCaptureCodex()
        codex.interrupt_master = AsyncMock()
        state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=codex)
        with TestClient(create_app(state)) as client, client.websocket_connect(BRIDGE_URL) as ws:
            ws.receive_json()
            ws.send_json(PHONE_DEVICE_STATE)
            ws.send_json({"type": "ping"})
            self.assertEqual(ws.receive_json()["type"], "pong")
            state.phase, state.turn_id = "speaking", "original"
            ws.send_json({"type": "device.state", "mount": "DOFF"})
            msg = ws.receive_json()
            self.assertEqual((msg["type"], msg["turnId"]), ("tts.interrupt", "original"))
            ws.send_json({"type": "device.state", "mount": "DON"})
            ws.send_json({"type": "ping"})
            self.assertEqual(ws.receive_json()["type"], "pong")
            self.assertEqual(state.phase, "idle")
            state.phase, state.turn_id = "thinking", "other"
            ws.send_json({"type": "presentation.stop", "turnId": "original"})
            ws.send_json({"type": "ping"})
            self.assertEqual(ws.receive_json()["type"], "pong")
            self.assertEqual((state.phase, state.turn_id), ("thinking", "other"))
        codex.interrupt_master.assert_not_awaited()

    def test_listening_is_requested_by_codex_and_scoped_to_the_voice_turn(self) -> None:
        import asyncio
        import tempfile
        with tempfile.TemporaryDirectory() as td:
            codex = VoiceCaptureCodex()
            state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=codex, audio_cache_dir=Path(td))
            done = threading.Event()

            async def ask(text, **kwargs):
                codex.asked.append(text)
                for _ in range(200):
                    if done.is_set():
                        return ""
                    await asyncio.sleep(0.01)
                raise TimeoutError()

            codex.ask_master = ask
            with TestClient(create_app(state)) as client, client.websocket_connect(BRIDGE_URL) as ws:
                log = BridgeLog(ws)
                ws.send_json({**PHONE_DEVICE_STATE, "continuousFollowUp": True})
                path = "/internal/glasses/listen"
                self.assertFalse(client.post(path, headers=AUTH, json={}).json()["ok"])
                ws.send_json(_upload("wait", barge=True, playedChar=42))
                self.assertIsNotNone(log.wait_for(lambda m: m["type"] == "chat.turn_started"))
                self.assertTrue(client.post(path, headers=AUTH, json={}).json()["scheduled"])
                done.set()
                summary = log.wait_for(lambda m: m["type"] == "turn.summary")
                self.assertTrue(summary["listenAfter"])
                self.assertEqual(summary["answer"], "")
                self.assertIn("插话", codex.asked[0])
                self.assertIn("42", codex.asked[0])
                self.assertEqual(strip_system_context_notes(codex.asked[0]), ("", True))
                self.assertFalse(log.of_type("tts.start"))
                self.assertIsNotNone(_idle_sync(log, "wait"))
                self.assertFalse(client.post(path, headers=AUTH, json={}).json()["ok"])

    def test_transcript_is_nonblocking_and_resolves_only_the_original_recording(self) -> None:
        import asyncio
        import tempfile
        from unittest.mock import patch

        async def check(cache):
            codex = VoiceCaptureCodex()
            speech = FakeSpeechEngine()
            speech.offline = object()
            state = JarvisHubState(token=TEST_TOKEN, speech=speech, codex=codex, audio_cache_dir=cache)
            gate = threading.Event()

            def delayed(path, recognize):
                gate.wait(2)
                state.archive.write_text(path, "transcript", "原话")
                return "原话"

            with patch.object(state.archive, "transcribe", side_effect=delayed):
                await state.submit_audio_utterance(_wav_b64(), fmt="wav", turn_id="first", speak=False)
                await asyncio.wait_for(state.active_turn_task, 1)
                path = Path(codex.asked_audio[0])
                self.assertEqual(path.read_bytes(), base64.b64decode(_wav_b64()))
                row = {"audioName": path.name, "question": VOICE_TURN_LABEL}
                state.archive.enrich(row)
                self.assertEqual(row["question"], VOICE_TURN_LABEL)
                self.assertEqual(row["bridgeTurnId"], "first")
                gate.set()
                await asyncio.gather(*state._background)
                state.archive.enrich(row)
                self.assertEqual(row["question"], "原话")
                missing = {"audioName": "utt_other.wav", "question": VOICE_TURN_LABEL}
                state.archive.enrich(missing)
                self.assertEqual(missing, {"question": VOICE_TURN_LABEL})
            state.tts_executor.shutdown(wait=False)

        with tempfile.TemporaryDirectory() as td:
            asyncio.run(check(Path(td)))

    def test_unavailable_bound_conversation_does_not_fork(self) -> None:
        import asyncio
        import tempfile
        from unittest.mock import AsyncMock
        from codex_hub import CodexHub, CodexRpcError

        with tempfile.TemporaryDirectory() as td:
            hub = CodexHub(state_file=Path(td) / "master.json")
            hub.master_thread_id = "bound"
            hub.conn = AsyncMock()
            hub.conn.call.side_effect = CodexRpcError(-1, "unavailable")
            with self.assertRaises(CodexRpcError):
                asyncio.run(hub.ensure_master_thread())
            hub.conn.call.assert_awaited_once_with("thread/read", {"threadId": "bound", "includeTurns": False})
            self.assertEqual(hub.master_thread_id, "bound")

    def test_reasoning_effort_config_syncs_over_ws_and_http_and_persists(self) -> None:
        import asyncio
        import tempfile
        from unittest.mock import AsyncMock
        from codex_hub import CodexHub

        with tempfile.TemporaryDirectory() as td:
            state_file = Path(td) / "master_thread.json"
            hub = CodexHub(state_file=state_file)
            hub.conn = AsyncMock()
            hub.conn.call.side_effect = [{"thread": {"id": "master-effort-1"}}, {}]
            self.assertEqual(hub.reasoning_effort, "medium")
            self.assertEqual(hub.set_reasoning_effort("HIGH"), "high")
            self.assertEqual(hub.set_reasoning_effort("invalid"), "medium")
            self.assertEqual(hub.set_reasoning_effort("xhigh"), "xhigh")
            asyncio.run(hub.ensure_master_thread())
            self.assertEqual(
                hub.conn.call.await_args_list[0].args[1]["config"],
                {"model_reasoning_effort": "xhigh"},
            )
            reloaded = CodexHub(state_file=state_file)
            self.assertEqual(reloaded.reasoning_effort, "xhigh")
            reloaded.set_reasoning_effort("low")
            self.assertEqual(CodexHub(state_file=state_file).reasoning_effort, "low")

        codex = FakeCodexHub()
        state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=codex)
        app = create_app(state)
        headers = {"Authorization": f"Bearer {TEST_TOKEN}"}
        with TestClient(app) as client:
            self.assertEqual(client.get("/api/v1/reasoning").status_code, 401)
            self.assertEqual(client.post("/api/v1/reasoning", json={"effort": "low"}).status_code, 401)
            r0 = client.get("/api/v1/reasoning", headers=headers)
            self.assertEqual(r0.status_code, 200)
            self.assertEqual(r0.json()["effort"], "medium")
            self.assertEqual(r0.json()["supportedEfforts"], ["low", "medium", "high", "xhigh"])

            bad = client.post("/api/v1/reasoning", json={"effort": "ultra"}, headers=headers)
            self.assertEqual(bad.status_code, 400)
            self.assertEqual(codex.reasoning_effort, "medium")

            r1 = client.post("/api/v1/reasoning", json={"effort": "high"}, headers=headers)
            self.assertEqual(r1.status_code, 200)
            self.assertEqual(r1.json()["effort"], "high")
            self.assertEqual(state.snapshot()["reasoningEffort"], "high")

            with client.websocket_connect(BRIDGE_URL) as ws:
                welcome = ws.receive_json()
                self.assertEqual(welcome["type"], "bridge.welcome")
                self.assertEqual(welcome["state"]["reasoningEffort"], "high")

                # Older app without reasoningEffort must not overwrite the Mac's setting.
                ws.send_json(PHONE_DEVICE_STATE)
                ws.send_json({"type": "ping"})
                self.assertEqual(ws.receive_json()["type"], "pong")
                self.assertEqual(codex.reasoning_effort, "high")

                # Newer app device.state syncs offline-selected effort immediately on connect.
                ws.send_json({**PHONE_DEVICE_STATE, "reasoningEffort": "low"})
                ws.send_json({"type": "ping"})
                self.assertEqual(ws.receive_json()["type"], "pong")
                self.assertEqual(codex.reasoning_effort, "low")

                # Live change over WS pushes state.sync without reconnecting.
                ws.send_json({"type": "reasoning.set", "effort": "xhigh"})
                synced = ws.receive_json()
                self.assertEqual(synced["type"], "state.sync")
                self.assertEqual(synced["state"]["reasoningEffort"], "xhigh")
                self.assertEqual(synced["state"]["masterThread"]["reasoningEffort"], "xhigh")
                self.assertFalse(synced["reasoningChanged"])

                # An HTTP edit reaches the connected phone, and a battery update cannot undo it.
                posted = client.post("/api/v1/reasoning", json={"effort": "medium"}, headers=headers)
                self.assertEqual(posted.status_code, 200)
                update = ws.receive_json()
                self.assertTrue(update["reasoningChanged"])
                self.assertEqual(update["state"]["reasoningEffort"], "medium")
                ws.send_json({**PHONE_DEVICE_STATE, "battery": 75})
                ws.send_json({"type": "ping"})
                self.assertEqual(ws.receive_json()["type"], "pong")
                self.assertEqual(codex.reasoning_effort, "medium")
        state.tts_executor.shutdown(wait=False)


if __name__ == "__main__":
    unittest.main()
