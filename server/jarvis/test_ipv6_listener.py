"""Real TLS on IPv6 loopback alongside the regular IPv4 listener. No devices or live Codex."""
import asyncio
from datetime import datetime, timedelta, timezone
import io
import ipaddress
import json
from pathlib import Path
import socket
import ssl
import tempfile
import unittest
from unittest.mock import patch

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
import httpx
import uvicorn
from websockets.asyncio.client import connect
from websockets.exceptions import InvalidStatus

import ipv6_listener as ipv6
import manage
from jarvisd import JarvisHubState, create_app
from test_jarvis import (AUTH, PHONE_DEVICE_STATE, TEST_TOKEN, FakeSpeechEngine, VoiceCaptureCodex,
                         _fake_sof0_jpeg, _upload)
from test_media_upload import receipt


def certificate(root):
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "localhost")])
    now = datetime.now(timezone.utc)
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
            .serial_number(x509.random_serial_number()).not_valid_before(now - timedelta(minutes=5))
            .not_valid_after(now + timedelta(days=1))
            .add_extension(x509.SubjectAlternativeName([x509.IPAddress(ipaddress.ip_address("::1"))]), False)
            .sign(key, hashes.SHA256()))
    private, chain = root / "key.pem", root / "cert.pem"
    private.write_bytes(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                          serialization.NoEncryption()))
    chain.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    return str(chain), str(private)


class IPv6ListenerTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.object(ipv6, "SETTINGS", self.root / "ipv6.json"))
        self.cert, self.key = certificate(self.root)

    def test_config_is_optional_persistent_and_fail_closed(self):
        self.assertIsNone(ipv6.read())
        endpoint = ipv6.Endpoint.parse("mac.example.org", 18770, self.cert, self.key)
        self.assertEqual(endpoint.url, "https://mac.example.org:18770")
        ipv6.save(endpoint)
        self.assertEqual(endpoint, ipv6.read())
        self.assertEqual(0o600, ipv6.SETTINGS.stat().st_mode & 0o777)
        self.assertNotIn("PRIVATE KEY", ipv6.SETTINGS.read_text())
        for host in ("::", "fe80::1", "ff02::1", "::ffff:127.0.0.1", "127.0.0.1", "bad.", "a.b/path", "https://a.b"):
            with self.assertRaises(ipv6.IPv6Error):
                ipv6.Endpoint.parse(host, 18770, self.cert, self.key)
        with self.assertRaises(ipv6.IPv6Error):
            ipv6.save(ipv6.Endpoint.parse("[::1]", 18770, self.cert, self.cert))
        self.assertEqual(endpoint, ipv6.read())
        ipv6.save(None)
        self.assertIsNone(ipv6.read())

    @patch.dict("os.environ", {"JARVIS_LANG": "zh"})
    def test_cli_persists_only_requested_changes_and_keeps_addresses_out_of_logs(self):
        self.enterContext(patch.object(manage, "RUNTIME", self.root))
        self.enterContext(patch.object(manage, "loaded", return_value=False))
        output = self.enterContext(patch("sys.stdout", new_callable=io.StringIO))
        manage.ipv6_command(["enable", "--host", "mac.example.org", "--cert", self.cert, "--key", self.key])
        self.assertEqual(ipv6.read().port, ipv6.DEFAULT_PORT)
        manage.ipv6_command(["status"])
        self.assertIn("未开启", output.getvalue())
        self.assertNotIn("mac.example.org", output.getvalue())
        self.assertNotIn(self.key, output.getvalue())
        manage.ipv6_command(["disable"])
        self.assertIsNone(ipv6.read())

    async def test_dual_listeners_share_media_and_voice_with_bearer_only_on_ipv6(self):
        self.enterContext(patch("jarvisd.PHOTO_CACHE_DIR", self.root / "photos"))
        self.enterContext(patch("jarvisd.detect_mac_endpoints", return_value={}))
        state = JarvisHubState(token=TEST_TOKEN, speech=FakeSpeechEngine(), codex=VoiceCaptureCodex(),
                               audio_cache_dir=self.root / "audio")
        app = create_app(state)
        config = uvicorn.Config(app, host="127.0.0.1", port=0, proxy_headers=False, log_level="error")
        with socket.socket(socket.AF_INET6) as probe:
            probe.bind(("::1", 0))
            endpoint = ipv6.Endpoint.parse("[::1]", probe.getsockname()[1], self.cert, self.key)
        ctx = ssl.create_default_context(cafile=self.cert)
        with config.bind_socket() as sock, ipv6.bridge_server(config, state, endpoint) as server:
            local = f"http://127.0.0.1:{sock.getsockname()[1]}"
            task = asyncio.create_task(server.serve(sockets=[sock]))
            try:
                async with asyncio.timeout(6):
                    while not state.ipv6_url and not task.done():
                        await asyncio.sleep(0.01)
                self.assertEqual(endpoint.url, state.ipv6_url)
                self.assertTrue(server.servers[-1].sockets[0].getsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY))
                async with httpx.AsyncClient(base_url=endpoint.url, verify=ctx, trust_env=False) as client:
                    self.assertEqual(200, (await client.get(local + "/api/v1/health")).status_code)
                    self.assertEqual(401, (await client.get("/api/v1/health")).status_code)
                    self.assertEqual(401, (await client.get("/api/v1/status", params={"token": TEST_TOKEN})).status_code)
                    self.assertEqual(401, (await client.post("/internal/glasses/camera", headers=AUTH)).status_code)
                    self.assertEqual(401, (await client.post("/api/v1/talk/start", headers=AUTH)).status_code)
                    browser = dict(AUTH, Origin="https://untrusted.invalid")
                    self.assertEqual(401, (await client.get("/api/v1/status", headers=browser)).status_code)
                    status = await client.get("/api/v1/status", headers=AUTH)
                    self.assertEqual(endpoint.url, status.json()["endpoints"]["ipv6Url"])
                    url = endpoint.url.replace("https:", "wss:") + "/ws/bridge"
                    with self.assertRaises(InvalidStatus):
                        async with connect(url, ssl=ctx, proxy=None):
                            self.fail("unauthenticated client")
                    async with connect(url, ssl=ctx, proxy=None, additional_headers=AUTH) as ws:
                        async with asyncio.timeout(8):
                            await self.exercise_bridge(ws, client, local)
            finally:
                server.should_exit = True
                await asyncio.wait_for(task, timeout=8)

    async def exercise_bridge(self, ws, client, local):
        async def wait(kind):
            while True:
                frame = await ws.recv()
                if isinstance(frame, str) and (event := json.loads(frame))["type"] == kind:
                    return event

        self.assertTrue((await wait("bridge.welcome"))["state"]["ok"])
        await ws.send(json.dumps({**PHONE_DEVICE_STATE, "assetTransfer": True, "mediaHttp": True}))
        await ws.send(json.dumps({"type": "ping"}))
        await wait("pong")
        request = asyncio.create_task(client.post(local + "/internal/glasses/camera", headers=AUTH,
                                                  json={"action": "fetch_hd", "captureId": "test"}))
        try:
            command = await wait("camera.fetch_hd")
            headers = {**AUTH, "X-Jarvis-Request": command["requestId"], "X-Jarvis-Ticket": command["mediaTicket"],
                       "X-Jarvis-Offset": "0", "X-Jarvis-Part": "0"}
            raw = _fake_sof0_jpeg(1200, 1600)
            self.assertEqual(200, (await client.post("/api/v1/media", headers=headers, content=raw)).status_code)
            await ws.send(json.dumps(_upload("ipv6-voice")))
            await wait("mic.accepted")
            await wait("tts.end")
            headers["X-Jarvis-Part"] = "done"
            result = await client.post("/api/v1/media", headers=headers, json=receipt(raw, captureId="test"))
            self.assertEqual(200, result.status_code)
            self.assertEqual(raw, Path((await request).json()["savedPath"]).read_bytes())
        finally:
            if not request.done():
                request.cancel()
            await asyncio.gather(request, return_exceptions=True)
