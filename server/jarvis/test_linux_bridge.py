import unittest

from hosts import HostError
from linux_bridge import addresses


class LinuxPairingTests(unittest.TestCase):
    def setUp(self):
        self.pin = {"ip": "100.64.1.2", "id": "mobile"}
        self.vm = dict(ID="vm", OS="linux", UserID=42, Online=True, TailscaleIPs=["100.64.1.1"])
        self.phone = dict(ID="mobile", OS="android", UserID=42, Online=True,
                          TailscaleIPs=["fd7a:115c:a1e0::1", self.pin["ip"]])
        self.status = dict(BackendState="Running", Self=self.vm, Peer=dict(key=self.phone))

    def test_linux_never_starts_apple_silicon_fallback(self):
        from unittest.mock import patch
        from speech_engine import SpeechEngine
        engine = SpeechEngine(load_models=False)
        with (patch("speech_engine.platform.system", return_value="Linux"),
              patch("speech_engine.NeuralVoice") as neural, patch("qwen_voice.QwenVoice") as mlx,
              patch("speech_engine.Path.is_file", return_value=False), patch.dict("os.environ", JARVIS_VOICE="")):
            engine._init_models()
            neural.assert_called_once()
            mlx.assert_not_called()

    def test_paired_android_can_wake_from_sleep(self):
        for online in (True, False):
            self.phone["Online"] = online
            self.assertEqual(addresses(self.status, self.pin), ("100.64.1.1", "100.64.1.2"))

    def test_reject_substitution_and_reassignment(self):
        for change in (dict(ID="other"), dict(UserID=1), dict(OS="macOS"),
                       dict(TailscaleIPs=["100.64.1.3"]), dict(TailscaleIPs=["127.0.0.1"])):
            with self.subTest(change), self.assertRaises(HostError):
                addresses(dict(self.status, Peer={"key": {**self.phone, **change}}), self.pin)

    def test_reject_tagged_shared_or_expired_nodes_on_both_sides(self):
        for change in (dict(Tags=["tag:test"]), dict(AltSharerUserID=42),
                       dict(ShareeNode=True), dict(Expired=True)):
            with self.subTest(change), self.assertRaises(HostError):
                addresses(dict(self.status, Self={**self.vm, **change}), self.pin)
            with self.subTest(change), self.assertRaises(HostError):
                addresses(dict(self.status, Peer={"key": {**self.phone, **change}}), self.pin)

    def test_no_public_fallback(self):
        for change in (dict(BackendState="Stopped"), dict(Peer=None),
                       dict(Self={**self.vm, "Online": False}),
                       dict(Self={**self.vm, "TailscaleIPs": ["192.0.2.2"]})):
            with self.subTest(change), self.assertRaises(HostError):
                addresses(dict(self.status, **change), self.pin)


class PhoneCredentialTests(unittest.IsolatedAsyncioTestCase):
    async def test_only_paired_discovery_gets_credentials(self):
        from types import SimpleNamespace
        from unittest.mock import AsyncMock, patch
        from linux_bridge import LinuxState, jarvisd

        state = LinuxState.__new__(LinuxState)
        state.pairing = {"url": "https://[2001:db8::7]:18770", "token": "fixture"}
        state.phone_discovery = lambda ip: ip == "100.64.1.2"
        headers = {"x-jarvis-pair-ipv6": "1", "x-jarvis-discovery": "1"}
        with patch.object(jarvisd.JarvisHubState, "send_json", new_callable=AsyncMock) as send:
            for client, request, event, allowed in (
                ("100.64.1.2", headers, "bridge.welcome", True),
                ("100.64.1.2", {}, "bridge.welcome", False),
                ("100.64.1.2", headers, "state.sync", False),
                ("100.64.1.2", dict(headers, origin="https://example.org"), "bridge.welcome", False),
                ("2001:db8::1", headers, "bridge.welcome", False),
                ("100.64.1.3", headers, "bridge.welcome", False),
            ):
                state.bridge_ws = SimpleNamespace(client=SimpleNamespace(host=client), headers=request)
                await state.send_json(event)
                self.assertEqual("ipv6Pairing" in send.await_args.kwargs, allowed)

    async def test_scoped_public_credential_rejects_local_token_and_admin_paths(self):
        import httpx
        from starlette.responses import Response
        from types import SimpleNamespace
        from ipv6_listener import phone_only

        async def target(scope, receive, send):
            self.assertEqual(dict(scope["headers"])[b"authorization"], b"Bearer local-key")
            await Response(status_code=204)(scope, receive, send)

        app = phone_only(target, SimpleNamespace(token="local-key"), phone_token="mobile-key")
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="https://[::1]") as client:
            mobile = {"Authorization": "Bearer mobile-key"}
            self.assertEqual(204, (await client.get("/api/v1/status", headers=mobile)).status_code)
            self.assertEqual(401, (await client.get("/api/v1/status?token=mobile-key")).status_code)
            self.assertEqual(401, (await client.get("/api/v1/status", headers={"Authorization": "Bearer local-key"})).status_code)
            self.assertEqual(401, (await client.get("/api/v1/status", headers=dict(mobile, Origin="null"))).status_code)
            self.assertEqual(401, (await client.post("/internal/glasses/control", headers=mobile)).status_code)
