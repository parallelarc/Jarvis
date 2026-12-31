"""Exercise the HTTP media channel and the voice WebSocket together, without a real camera or speaker."""
import asyncio
import base64
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import AsyncMock, patch

from starlette.testclient import TestClient

from device_mcp.glasses import camera
from jarvisd import JarvisHubState, create_app
from ipv6_listener import phone_only
from media_upload import MAX_CHUNK
from test_jarvis import (AUTH, BRIDGE_URL, PHONE_DEVICE_STATE, TEST_TOKEN, BridgeLog, FakeSpeechEngine,
                         VoiceCaptureCodex, _fake_sof0_jpeg, _upload)

MEDIA = "/api/v1/media"


def receipt(raw, **fields):
    return dict(ok=True, bytes=len(raw), sha256=hashlib.sha256(raw).hexdigest(), **fields)


class MediaTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch("jarvisd.PHOTO_CACHE_DIR", self.root / "photos"))
        self.state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=VoiceCaptureCodex(),
                                    audio_cache_dir=self.root / "audio")
        app = create_app(self.state)
        public = phone_only(app, self.state, phone_token="test-phone-only")
        self.paired = False

        async def route(scope, receive, send):
            if self.paired and scope.get("path") in ("/ws/bridge", MEDIA):
                # A long-lived control socket can outlive the preferred IPv6 address.
                host = "2001:db8::1" if scope["type"] == "websocket" else "2001:db8::2"
                await public(dict(scope, client=(host, 1234)), receive, send)
            else:
                await app(scope, receive, send)

        self.client = self.enterContext(TestClient(route))
        self.pool = self.enterContext(ThreadPoolExecutor(3))
        self.connect()

    def connect(self):
        if self.paired:
            self.ws = self.enterContext(self.client.websocket_connect(
                "/ws/bridge", headers={"Authorization": "Bearer test-phone-only"}))
        else:
            self.ws = self.enterContext(self.client.websocket_connect(BRIDGE_URL))
        self.log = BridgeLog(self.ws)
        self.ws.send_json({**PHONE_DEVICE_STATE, "assetTransfer": True, "mediaHttp": True})
        self.ws.send_json({"type": "ping"})
        self.assertIsNotNone(self.log.wait_for(lambda e: e["type"] == "pong"))

    def start(self, action, kind, endpoint="camera", **args):
        mark = self.log.mark()
        self.response = self.pool.submit(self.client.post, "/internal/glasses/" + endpoint, headers=AUTH,
                                         json=dict(action=action, **args))
        command = self.log.wait_for(lambda ev: ev["type"] == kind, after=mark)
        self.assertIsNotNone(command)
        self.headers = {**AUTH, "X-Jarvis-Request": command["requestId"], "X-Jarvis-Ticket": command["mediaTicket"]}
        self.addCleanup(self.cancel, command["requestId"])
        return command

    def cancel(self, req_id):
        # Don't wait for a real camera timeout if an assertion failed midway.
        if req_id in self.state.pending_rpc:
            self.ws.send_json(dict(type="camera.result", requestId=req_id, ok=False, error="TEST_CANCEL"))

    def send(self, data, offset=0, part=0, **headers):
        h = {**self.headers, "X-Jarvis-Offset": str(offset), "X-Jarvis-Part": str(part), **headers}
        return self.client.post(MEDIA, content=data, headers=h).status_code

    def finish(self, **metadata):
        self.assertEqual(200, self.send(json.dumps(metadata).encode(), part="done"))
        result = self.response.result(timeout=4).json()
        self.assertFalse(self.state.media_uploads)
        return result

    def test_phone_files_old_phone_and_bad_requests_never_call_camera(self):
        def query(**params):
            return self.client.post("/internal/glasses/camera", headers=AUTH, json=params).json()
        self.assertEqual(query(action="phone_files")["error"], "PHONE_FILES_UNAVAILABLE")
        self.state.device["phoneFiles"] = True
        self.assertEqual(query(action="phone_read", fileId="/etc/passwd")["error"], "INVALID_PHONE_FILE_ID")
        name = "11111111-2222-3333-4444-555555555555"
        for args in (dict(offset=-1), dict(count=0), dict(count=2**32), dict(count=True)):
            self.assertEqual(query(action="phone_read", fileId=name, **args)["error"], "INVALID_FILE_RANGE")
        self.assertEqual(query(action="phone_files", fromMs=90, untilMs=80)["error"], "INVALID_FILE_FILTER")
        with patch.object(self.state, "call_bridge_rpc", new=AsyncMock(return_value={
                "ok": True, "items": [], "data": "never"})) as call:
            self.assertEqual(query(action="phone_files", query=".pdf", directory="primary/Download", limit=70),
                             {"ok": True, "items": []})
            self.assertEqual(call.await_args.args, ("camera.phone_files",))
            self.assertEqual(call.await_args.kwargs["limit"], 20)
            self.assertEqual(call.await_args.kwargs["query"], ".pdf")

    def test_read_file_checked_range_does_not_trust_names_or_publish_bad_data(self):
        self.state.device["phoneFiles"] = True
        key = "11111111-2222-3333-4444-555555555555"
        cmd = self.start("phone_read", "camera.phone_read", fileId=key, offset=7, count=8)
        self.assertEqual(cmd["captureId"], key)
        raw = b"abcdefgh"
        self.assertEqual(self.send(raw + b"9"), 409)
        self.assertEqual(self.send(raw), 200)
        self.assertEqual(self.send(raw), 200)
        result = self.finish(**receipt(raw, captureId=key, totalBytes=25, offset=7, extension="../../bad"))
        self.assertFalse(result["complete"])
        self.assertEqual(result["nextOffset"], 15)
        path = Path(result["localPath"])
        self.assertEqual(path.parent, self.root / "phone-files")
        self.assertEqual(path.read_bytes(), raw)
        self.assertEqual(path.suffix, ".bin")
        self.assertEqual(path.stat().st_mode & 0o077, 0)
        self.start("phone_read", "camera.phone_read", fileId=key)
        self.assertEqual(self.send(raw), 200)
        result = self.finish(**receipt(b"wrong!!!", captureId=key, totalBytes=8, offset=0))
        self.assertEqual(result["error"], "INCOMPLETE_ASSET")
        self.assertEqual(list(path.parent.iterdir()), [path])

    def test_complete_phone_file_empty_and_expiry(self):
        import os
        from asset_transfer import expire_phone_files
        self.state.device["phoneFiles"] = True
        key = "11111111-2222-3333-4444-555555555555"
        for raw in (b"", b"sample"):
            self.start("phone_read", "camera.phone_read", fileId=key)
            if raw:
                self.assertEqual(self.send(raw), 200)
            done = self.finish(**receipt(raw, captureId=key, totalBytes=len(raw), offset=0, extension="PDF"))
            self.assertTrue(done["complete"])
            path = Path(done["localPath"])
            self.assertEqual(path.suffix, ".pdf")
            self.assertEqual(path.read_bytes(), raw)
            expire_phone_files(path.parent)
            self.assertTrue(path.exists())
            os.utime(path, (1, 1))
            expire_phone_files(path.parent)
            self.assertFalse(path.exists())

    def test_file_mcp_only_lists_or_reads_and_reports_denied(self):
        async def check():
            with patch.object(camera, "post_json", new=AsyncMock(return_value={
                    "ok": False, "error": "PHONE_FILES_PERMISSION_REQUIRED"})) as rpc:
                listed = json.loads(await camera.phone_list_files(directory="primary", query="合同"))
                self.assertIn("管理所有文件", listed["message"])
                self.assertEqual(rpc.await_args.args[1]["action"], "phone_files")
                await camera.phone_read_file("example", offset=8, count=9)
                self.assertEqual(rpc.await_args.args[1], dict(action="phone_read", fileId="example", offset=8, count=9))
        asyncio.run(check())

    def test_phone_photos_never_fall_back_to_the_camera(self):
        def query(**params):
            return self.client.post("/internal/glasses/camera", headers=AUTH, json=params).json()
        self.assertEqual(query(action="phone_photo", photoId="latest")["error"], "PHONE_PHOTOS_UNAVAILABLE")
        self.state.device["phonePhotos"] = True
        for key in ("", "content://bad", "glasses-001", "phone:x:1:2/../"):
            self.assertEqual(query(action="phone_photo", photoId=key)["error"], "INVALID_PHONE_PHOTO_ID")
        self.assertEqual(query(action="phone_list", fromMs=1, untilMs=1)["error"], "INVALID_PHOTO_FILTER")
        with patch.object(self.state, "call_bridge_rpc", new=AsyncMock(return_value={
                "ok": True, "photos": [], "jpegBase64": "never", "nextOffset": 20})) as call:
            self.assertEqual(query(action="phone_list", limit=90, fromMs=1, screenshotsOnly=True),
                             {"ok": True, "photos": [], "nextOffset": 20})
            call.assert_awaited_once_with("camera.phone_list", timeout=20, limit=20, offset=0,
                                          screenshotsOnly=True, fromMs=1)

    def test_phone_photo_exact_id_and_small_image_without_camera_cache(self):
        self.state.device["phonePhotos"] = True
        key = "phone:external_primary:112:92"
        cmd = self.start("phone_photo", "camera.phone_photo", photoId=key)
        self.assertEqual(cmd["captureId"], key)
        raw = _fake_sof0_jpeg(300, 320)
        self.assertEqual(self.send(raw), 200)
        self.assertEqual(self.send(json.dumps(receipt(raw, captureId="other")).encode(), part="done"), 409)
        res = self.finish(**receipt(raw, captureId=key, photoId=key))
        self.assertEqual(base64.b64decode(res["jpegBase64"]), raw)
        self.assertNotIn("savedPath", res)
        self.assertEqual(list((self.root / "photos").rglob("*")), [])

    def test_phone_photo_tools_report_permission_denied(self):
        async def exercise():
            with patch.object(camera, "post_json", new=AsyncMock(return_value={
                    "ok": False, "error": "PHONE_PHOTOS_PERMISSION_REQUIRED"})) as call:
                listed = json.loads(await camera.phone_list_photos(screenshots_only=True))
                self.assertIn("允许", listed["message"])
                self.assertTrue(call.await_args.args[1]["screenshotsOnly"])
                blocks = await camera.phone_get_photo("latest")
                self.assertEqual(len(blocks), 1)
                self.assertIn("允许", blocks[0].text)
                self.assertEqual(call.await_args.args[1], {"action": "phone_photo", "photoId": "latest"})
        asyncio.run(exercise())

    def test_slow_video_disk_does_not_block_audio_ack_heartbeat_or_reply(self):
        self.state.turn_id = "original-turn"
        command = self.start("video", "camera.asset", captureId="clip")
        receiver = self.state.media_uploads[command["requestId"]].asset
        raw = b"\0\0\0\x18ftypmp42" + bytes(MAX_CHUNK + 10)
        started, release = threading.Event(), threading.Event()
        write = receiver.write

        def stalled_write(data):
            started.set()
            release.wait(timeout=6)
            write(data)

        with patch.object(receiver, "write", stalled_write):
            sending = self.pool.submit(self.send, raw[:MAX_CHUNK])
            try:
                self.assertTrue(started.wait(2))
                mark = self.log.mark()
                self.ws.send_json({"type": "ping"})
                self.ws.send_json(_upload("next-turn"))
                for kind in ("pong", "mic.accepted", "tts.end"):
                    self.assertIsNotNone(self.log.wait_for(lambda e: e["type"] == kind, after=mark, timeout=2), kind)
                self.assertFalse(sending.done())
            finally:
                release.set()
            self.assertEqual(sending.result(timeout=2), 200)
        self.assertEqual(self.send(raw[MAX_CHUNK:], MAX_CHUNK), 200)
        with patch("asset_transfer.video_info", return_value={"videoVerified": True, "audioTracks": 1}):
            result = self.finish(**receipt(raw, captureId="clip"))
        self.assertEqual(result["voiceTurn"], "original-turn")
        self.assertEqual(Path(result["videoPath"]).read_bytes(), raw)
        self.assertEqual(len(self.state.codex.asked_audio), 1)

    def test_paired_ipv6_rotation_keeps_ticket_scoped_to_phone_listener(self):
        self.paired = True
        self.connect()
        self.start("fetch_hd", "camera.fetch_hd", captureId="one")
        raw = _fake_sof0_jpeg(1200, 1600)
        self.assertEqual(self.send(raw), 401)  # Local token on public listener.
        self.paired = False
        self.assertEqual(self.send(raw, **{"X-Jarvis-Paired-Phone": "1"}), 404)
        self.paired = True
        self.headers["Authorization"] = "Bearer test-phone-only"
        self.assertEqual(self.send(raw, **{"X-Jarvis-Ticket": "wrong"}), 404)
        self.assertEqual(self.send(raw), 200)
        self.assertTrue(self.finish(**receipt(raw, captureId="one"))["ok"])
        self.assertEqual(self.send(raw), 404)

    def test_jpeg_retries_across_bridge_replacement_and_rejects_wrong_blocks(self):
        raw = _fake_sof0_jpeg(1200, 1600) + bytes(120000)
        cmd = self.start("fetch_hd", "camera.fetch_hd", captureId="one")
        self.assertNotIn("jpegBase64", cmd)
        self.assertEqual(self.send(raw, **{"X-Jarvis-Ticket": "wrong"}), 404)
        self.assertEqual(self.send(raw, Authorization=""), 401)
        self.assertEqual(self.send(bytes(MAX_CHUNK + 1)), 413)
        self.assertEqual(self.send(raw, offset=7), 409)
        self.assertEqual(self.send(raw[:8192]), 200)
        self.assertEqual(self.send(b"changed"), 409)
        self.connect()
        self.assertEqual(self.send(raw[:8192]), 200)  # First response lost. Do not append twice.
        self.assertEqual(self.send(raw[8192:], 8192), 200)
        invalid = receipt(raw, captureId="wrong")
        self.assertEqual(self.send(json.dumps(invalid).encode(), part="done"), 409)
        result = self.finish(**receipt(raw, captureId="one"))
        self.assertTrue(result["ok"])
        self.assertEqual(base64.b64decode(result["jpegBase64"]), raw)
        self.assertEqual(Path(result["savedPath"]).read_bytes(), raw)
        self.assertEqual(self.send(raw), 404)

    def test_explicit_original_is_separate_and_retains_the_requesting_turn(self):
        self.state.turn_source, self.state.phase, self.state.turn_id = "voice", "thinking", "first"
        jpeg = _fake_sof0_jpeg(1200, 1600)
        self.start("fetch_hd", "camera.fetch_hd", captureId="photo", original=True)
        self.state.turn_id = "interruption"
        self.assertEqual(self.send(jpeg), 200)
        data = receipt(jpeg, captureId="photo")
        self.assertEqual(self.send(json.dumps(data).encode(), part="done"), 200)
        req = self.log.wait_for(lambda e: e["type"] == "camera.asset")
        self.assertIsNotNone(req)
        self.addCleanup(self.cancel, req["requestId"])
        self.assertEqual(req["voiceTurn"], "first")
        self.assertEqual(req["captureId"], "photo")
        self.assertNotEqual(req["mediaTicket"], self.headers["X-Jarvis-Ticket"])
        self.assertEqual(self.send(jpeg), 404)
        self.headers.update({"X-Jarvis-Request": req["requestId"], "X-Jarvis-Ticket": req["mediaTicket"]})
        heic = b"\0\0\0\x18ftypheic" + bytes(32000)
        self.assertEqual(self.send(heic), 200)
        result = self.finish(**receipt(heic, captureId="photo", source="original"))
        self.assertEqual(result["voiceTurn"], "first")
        self.assertEqual(Path(result["savedPath"]).read_bytes(), jpeg)
        self.assertEqual(Path(result["originalPath"]).read_bytes(), heic)

    def test_broken_original_is_not_published_and_temporary_file_is_removed(self):
        self.start("video", "camera.asset", captureId="clip")
        self.assertEqual(self.send(b"\0\0\0\x18ftypmp42"), 200)
        result = self.finish(**receipt(b"other", captureId="clip"))
        self.assertFalse(result["delivered"])
        self.assertEqual(result["error"], "INCOMPLETE_ASSET")
        self.assertFalse(list((self.root / "assets").iterdir()))

    def test_ordered_frames_require_a_matching_digest_per_frame(self):
        self.start("video_clip", "band.control", endpoint="band", durationSec=2)
        frames = [_fake_sof0_jpeg(800, 600), _fake_sof0_jpeg(1600, 900)]
        for i, data in enumerate(frames):
            self.assertEqual(self.send(data, part=i), 200)
        bad = dict(ok=True, captureId="clip", frames=[receipt(d) for d in reversed(frames)])
        self.assertEqual(self.send(json.dumps(bad).encode(), part="done"), 409)
        result = self.finish(ok=True, captureId="clip", frames=[receipt(d) for d in frames])
        self.assertEqual([Path(p).read_bytes() for p in result["savedPaths"]], frames)

    def test_display_download_is_private_bounded_and_expires_after_display_receipt(self):
        raw = b"\x89PNG\r\n\x1a\n" + bytes(MAX_CHUNK)
        cmd = self.start("show_image", "glasses.control", endpoint="control",
                         imageBase64=base64.b64encode(raw).decode())
        self.assertNotIn("imageBase64", cmd)
        self.assertEqual(cmd["imageBytes"], len(raw))
        self.assertEqual(self.send(b"invalid"), 404)
        headers = {**self.headers, "X-Jarvis-Offset": "0"}
        self.assertEqual(self.client.get(MEDIA, headers={**headers, "X-Jarvis-Ticket": "bad"}).status_code, 404)
        first = self.client.get(MEDIA, headers=headers)
        self.assertEqual(len(first.content), MAX_CHUNK)
        self.assertEqual(first.headers.get("cache-control"), "no-store")
        headers["X-Jarvis-Offset"] = str(len(first.content))
        self.assertEqual(first.content + self.client.get(MEDIA, headers=headers).content, raw)
        self.ws.send_json(dict(type="rpc.result", requestId=cmd["requestId"], ok=True, drawn=True))
        self.assertTrue(self.response.result(timeout=2).json()["drawn"])
        self.assertEqual(self.client.get(MEDIA, headers=headers).status_code, 404)

    def test_only_transferred_result_is_attached_to_the_current_voice_turn(self):
        self.state.device["contentVersion"] = 1
        self.state.turn_source, self.state.phase, self.state.turn_id = "voice", "thinking", "first"
        self.state.begin_content("first")
        raw = b"\x89PNG\r\n\x1a\n" + bytes(20)
        for sent in (False, True):
            cmd = self.start("show_image", "glasses.control", endpoint="control",
                             imageBase64=base64.b64encode(raw).decode())
            self.ws.send_json(dict(type="rpc.result", requestId=cmd["requestId"], ok=True, imageTransferred=sent))
            result = self.response.result(timeout=2).json()
            self.assertEqual("imageRef" in result, sent)
        active = self.client.get("/api/v1/history", headers=AUTH).json()["activeTurn"]
        image, = active["images"]
        self.assertEqual(image["ref"], result["imageRef"])
        self.assertEqual(self.client.get("/api/v1/photos/" + image["filename"], headers=AUTH).content, raw)
        self.assertNotIn(str(self.root), json.dumps(active))

    def test_retry_uses_only_the_identified_capture_after_transport_or_voice_failure(self):
        for error in ("MEDIA_UPLOAD_FAILED", "MEDIA_SESSION_INVALID", "MEDIA_NETWORK_ERROR",
                      "CAMERA_BUSY_DURING_VOICE", "MEDIA_UPLOAD_TIMEOUT"):
            data = dict(ok=False, error=error, captureId="photo")
            result = json.loads(camera.media_result(data)[0].text)
            self.assertEqual(result["retry"], dict(tool="glasses_get_photo", capture_id="photo"))
        for error in ("CAMERA_SNAP_FAILED", "CAPTURE_NOT_LISTED", "SHUTTER_UNCONFIRMED"):
            result = json.loads(camera.media_result(dict(ok=False, error=error))[0].text)
            self.assertNotIn("retry", result)
            self.assertIn("不要自动重拍", result["message"])

    def test_album_page_continues_beyond_recent_photos_and_reads_exact_manual_id(self):
        async def exercise():
            page = dict(ok=True, total=91, captures=[dict(captureId="manual", type="PHOTO", hasHdOnPhone=False)])
            with patch.object(camera, "post_json", AsyncMock(return_value=page)) as post:
                result = json.loads(await camera.glasses_list_captures(limit=1, offset=73, media_type="photo"))
                self.assertEqual("list", post.await_args.args[1]["action"])
                self.assertEqual(73, post.await_args.args[1]["offset"])
                self.assertEqual(result["nextOffset"], 74)
                self.assertIn("手动拍摄", result["album"])
                post.return_value = dict(ok=True, captureId="manual")
                await camera.glasses_get_photo(result["captures"][0]["captureId"])
                self.assertEqual(post.await_args.args[1], dict(action="fetch_hd", captureId="manual", original=False))
        asyncio.run(exercise())

    def test_original_is_opt_in_for_both_photo_tools(self):
        with patch.object(camera, "post_json", AsyncMock(return_value={"ok": False})) as rpc:
            for tool in (camera.glasses_take_photo, camera.glasses_get_photo):
                asyncio.run(tool())
                self.assertFalse(rpc.await_args.args[1]["original"])
                asyncio.run(tool(original=True))
                self.assertTrue(rpc.await_args.args[1]["original"])
