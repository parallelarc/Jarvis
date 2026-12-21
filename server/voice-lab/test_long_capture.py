"""Synthetic PCM and virtual clocks only. No personal microphone, model, or audio files."""
import asyncio
import base64
import io
import json
import unittest
import wave
from unittest.mock import patch

from agent import audio_url
from server import MAX_BUTTON_BYTES, Turn
from test_server import Stub


class LongCapture(unittest.IsolatedAsyncioTestCase):
    async def test_markers_survive_every_duration_to_the_model_boundary(self):
        for millis in (30_000, 59_720, 75_000, 180_000):
            with self.subTest(ms=millis):
                count = millis * 32
                pcm = bytearray(count)
                for pos, marker in ((0, 101), (55_000, 102), (65_000, 103), (millis - 1, 104)):
                    if pos < millis:
                        pcm[pos * 32:pos * 32 + 2] = marker.to_bytes(2, "little")
                chunks = [pcm[i:i+1280] for i in range(0, count, 1280)]
                ws = Stub(chunks + [json.dumps(dict(type="input.end", bytes=count, trace="0123abcd"))])
                turn = Turn(ws, None, "button")
                log = []
                turn.log = log.append
                self.assertEqual(await turn.listen(), "")
                self.assertEqual([m["type"] for m in ws.sent], ["turn.ready", "input.ack"])
                self.assertEqual(ws.sent[1]["bytes"], count)
                self.assertEqual(turn.chunks, len(chunks))
                self.assertIn("button_submit trace=0123abcd", log[-1])
                self.assertIn(f"pcm_ms={millis}", log[-1])
                wav = base64.b64decode(audio_url(turn.recording).split(",", 1)[1], validate=True)
                with wave.open(io.BytesIO(wav)) as audio:
                    self.assertEqual((audio.getframerate(), audio.getnchannels(), audio.getsampwidth()), (16000, 1, 2))
                    self.assertEqual(audio.getnframes(), millis * 16)
                    self.assertEqual(audio.readframes(audio.getnframes()), pcm)

    def test_monotonic_gap_and_size_ceiling(self):
        turn = Turn(Stub([]), None, "button")
        turn.log = lambda _: None
        with patch("server.time.monotonic", side_effect=[turn.start+x for x in (0.10, 0.14, 2.18)]):
            for _ in range(3):
                turn.record_chunk(bytes(1280))
        self.assertEqual((turn.first_pcm, turn.last_pcm, turn.max_gap), (100, 2180, 2040))
        turn.recording = bytearray(MAX_BUTTON_BYTES - 2)
        turn.record_chunk(bytes(2))
        self.assertEqual(len(turn.recording), MAX_BUTTON_BYTES)
        with self.assertRaisesRegex(ValueError, "UPLINK"):
            turn.record_chunk(bytes(2))

    async def test_disconnect_logs_counts_without_submitting_or_printing_audio(self):
        ws = Stub([])
        stream = asyncio.Queue()
        ws.recv = stream.get
        turn = Turn(ws, None, "button")
        log = []
        turn.log = log.append
        stream.put_nowait(b"private-data")
        task = asyncio.create_task(turn.run())
        await asyncio.sleep(0)
        task.cancel()
        with self.assertRaises(asyncio.CancelledError):
            await task
        self.assertEqual([m["type"] for m in ws.sent], ["turn.ready"])
        self.assertIn("button_aborted chunks=1 bytes=12", log[-1])
        self.assertNotIn("private", str(log))

    async def test_wrong_tail_size_never_acknowledged(self):
        ws = Stub([bytes(1280), json.dumps(dict(type="input.end", bytes=1282))])
        turn = Turn(ws, None, "button")
        turn.log = lambda _: None
        with self.assertRaisesRegex(ValueError, "SIZE"):
            await turn.listen()
        self.assertEqual(len(ws.sent), 1)
