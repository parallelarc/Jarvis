"""Opt-in synthetic speech through Android's JVM client, Mac ASR, Codex, TTS and the lens renderer."""
import argparse
import asyncio
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
from unittest.mock import patch

import numpy as np
from websockets.asyncio.server import serve

import agent
from server import handle
from speech import Speech

REPO = Path(__file__).resolve().parents[2]
TEST = "com.macedonga.visor.core.assistant.VoiceLoopbackTest"


def opus(pcm):
    """Exercise a real Opus round trip offline. Never open an audio device."""
    command = ["ffmpeg", "-nostdin", "-v", "error", "-f", "s16le", "-ar", "24000", "-ac", "1", "-i", "-",
               "-c:a", "libopus", "-application", "voip", "-frame_duration", "20", "-f", "ogg", "-"]
    data = subprocess.run(command, check=True, input=pcm, stdout=subprocess.PIPE, timeout=15).stdout
    return subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-i", "-", "-ar", "16000", "-ac", "1",
                           "-f", "s16le", "-"], check=True, input=data, stdout=subprocess.PIPE, timeout=15).stdout


async def test(root):
    speech = Speech(live=True)
    key = secrets.token_hex(32)
    (root / "key").write_text(key)
    for i, text in enumerate(("二十三加十八等于多少？", "再乘以二呢？"), 1):
        raw = opus(speech.speak(text))
        # Include the first wake's pre-roll and more silence than necessary. Android must stop via input.stop.
        (root / f"in-{i}.pcm").write_bytes(bytes(32000 if i == 1 else 6400) + raw + bytes(32000 * 5))
    speech.agent = agent.VoiceAgent()
    speech.agent.work = root / "empty"
    sessions = []
    original = speech.agent.ask

    async def ask(*args, **kwargs):
        reply = await original(*args, **kwargs)
        sessions.append(speech.agent.active[1] if speech.agent.active else None)
        return reply

    speech.agent.ask = ask

    async def handler(ws):
        await handle(ws, speech, key.encode())

    try:
        # A separate app-server uses a temporary workspace. No camera, MCP bridge, or real conversation.
        await speech.agent.start()
        async with serve(handler, "127.0.0.1", 0, compression=None, max_size=4096) as server:
            (root / "port").write_text(str(server.sockets[0].getsockname()[1]))
            process = await asyncio.create_subprocess_exec(
                "./gradlew", "--max-workers=4", "--console=plain", ":core:assistant:testDebugUnitTest",
                "--tests", TEST, "--rerun", cwd=REPO, env=dict(os.environ, JARVIS_SYNTHETIC_TEST=str(root)),
                stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.STDOUT)
            try:
                log, _ = await asyncio.wait_for(process.communicate(), 230)
            except BaseException:
                if process.returncode is None:
                    process.terminate()
                    await process.wait()
                raise
            if process.returncode:
                print(log.decode(errors="replace")[-1900:])
                raise RuntimeError("Android voice loop failed")
            assert (root / "follow-ok").is_file()
            for i, expected in enumerate((r"41|四十一", r"82|八十二"), 1):
                answer = (root / f"answer-{i}").read_text()
                heard = (root / f"heard-{i}").read_text()
                pages = (root / f"pages-{i}").read_text()
                output = opus((root / f"out-{i}.pcm").read_bytes())
                spoken = speech.finalize([np.frombuffer(output, dtype="<i2").astype(np.float32) / 32768], "", True)
                print(f"synthetic {i}: {heard} → {answer} → {spoken} ({len(output)//32} ms)")
                print(pages.strip())
                assert all(re.search(expected, text) for text in (answer, spoken, pages))
                assert heard and "正在播报" in pages
        assert len(sessions) == 2 and sessions[0] and sessions[0] == sessions[1]
    finally:
        await speech.agent.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--live", action="store_true", required=True, help="Run two synthetic queries using Codex")
    parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="jarvis-voice-") as folder:
        with patch.object(agent, "MCP_PY", Path(folder) / "disabled"):
            asyncio.run(test(Path(folder)))
