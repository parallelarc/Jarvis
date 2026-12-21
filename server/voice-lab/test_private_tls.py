"""No user certificates, secrets, audio, or network interfaces needed."""
import asyncio
from contextlib import redirect_stdout
from io import StringIO
from pathlib import Path
import secrets
import shutil
import ssl
import tempfile
import unittest
from unittest.mock import patch

from websockets.asyncio.client import connect
from websockets.asyncio.server import serve

import lan
from remote import authenticate
from server import handle


@unittest.skipUnless(shutil.which("openssl"), "needs openssl")
class TlsProbe(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        self.key = secrets.token_hex(32).encode()
        with patch.object(lan, "address", return_value=None), redirect_stdout(StringIO()):
            for name in ("first", "second"):
                cert = root / (name + ".crt")
                with patch.multiple(lan, CERT=cert, KEY=root / (name + ".key"), SETTINGS=root):
                    lan.provision()
                    if name == "first":
                        self.server_tls = lan.tls()
                    setattr(self, name, ssl.create_default_context(cafile=str(cert)))

    async def test_pinned_tls_with_expected_name_and_mutual_auth(self):
        async def handler(ws):
            await handle(ws, None, self.key)

        async with serve(handler, "127.0.0.1", 0, ssl=self.server_tls) as server:
            port = server.sockets[0].getsockname()[1]
            def client(context, name=lan.NAME):
                return connect(f"wss://{lan.NAME}:{port}/p1", host="127.0.0.1", proxy=None,
                               ssl=context, server_hostname=name, open_timeout=2)
            async with client(self.first) as ws:
                await authenticate(ws, self.key, "probe")
            async with client(self.first) as ws:
                with self.assertRaisesRegex(ValueError, "AUTH"):
                    await authenticate(ws, b"wrong", "probe")
            # The TLS server observes a peer reset for each rejected test certificate.
            loop = asyncio.get_running_loop()
            def expected_reset(loop, context):
                if not isinstance(context.get("exception"), ConnectionResetError):
                    loop.default_exception_handler(context)
            self.addCleanup(loop.set_exception_handler, loop.get_exception_handler())
            loop.set_exception_handler(expected_reset)
            for conn in (client(self.second), client(self.first, "wrong.invalid")):
                with self.assertRaises(ssl.SSLCertVerificationError):
                    async with conn:
                        self.fail("untrusted server")
