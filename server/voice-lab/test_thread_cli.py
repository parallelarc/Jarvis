"""Exercise a real local Codex app-server against disposable threads and a local synthetic model."""
import asyncio
import json
import os
from pathlib import Path
import secrets
import shutil
import tempfile
import unittest
from unittest.mock import patch

import agent
from agent import VoiceAgent
from mock_responses import server


@unittest.skipUnless(os.environ.get("RUN_CODEX_LOCAL_FIXTURE") == "1", "opt-in isolated Codex CLI test")
class ThreadCliTest(unittest.IsolatedAsyncioTestCase):
    async def test_audio_appends_to_the_selected_thread_only(self):
        codex = shutil.which("codex")
        self.assertTrue(codex, "codex CLI required for RUN_CODEX_LOCAL_FIXTURE")
        async with asyncio.timeout(55):
            with tempfile.TemporaryDirectory(prefix="jarvis-cli-") as temp, server(2**21) as (url, received):
                base = Path(temp).resolve()
                home = base / "home"
                config = home / ".codex"
                config.mkdir(parents=True)
                (config / "config.toml").write_text(f"""
model_provider = "localtest"
model = {json.dumps(agent.MODEL)}
approval_policy = "never"
sandbox_mode = "read-only"
check_for_update_on_startup = false
[analytics]
enabled = false
[model_providers.localtest]
name = "Local synthetic"
base_url = "{url}/v1"
wire_api = "responses"
requires_openai_auth = false
supports_websockets = false
[features]
memories = false
""")
                env = dict(HOME=str(home), CODEX_HOME=str(config), NO_PROXY="127.0.0.1,localhost",
                           PATH=os.pathsep.join([str(Path(codex).parent), "/usr/bin", "/bin", "/usr/sbin", "/sbin"]),
                           LANG="en_US.UTF-8")
                with patch.dict(os.environ, env, clear=True), patch.object(agent, "MCP_PY", base / "no-tools"):
                    voice = VoiceAgent(marker=base / "binding")
                    voice.work = base / "workspace"
                    desktop = VoiceAgent()
                    desktop.work = base / "desktop"
                    try:
                        await self.exercise(voice, desktop, base, received)
                    finally:
                        await voice.close()
                        await desktop.close()

    async def exercise(self, voice, desktop, base, received):
        async def make(name):
            workspace = base / name
            workspace.mkdir()
            result = await desktop._call("thread/start", dict(ephemeral=False, cwd=str(workspace)))
            tid = result["thread"]["id"]
            await desktop._call("turn/start", dict(threadId=tid, input=[dict(type="text", text="synthetic-" + name)]))
            while True:
                event = await desktop._read()
                if event.get("method") == "turn/completed" and event["params"]["threadId"] == tid:
                    self.assertEqual(event["params"]["turn"]["status"], "completed")
                    break
            await desktop._call("thread/name/set", dict(threadId=tid, name="同名"))
            return tid

        async def query(action, **fields):
            data = dict(type="threads.request", action=action, requestId=secrets.token_hex(8), **fields)
            return await voice.threads(data)

        async def turns(tid):
            response = await desktop._call("thread/turns/list", dict(threadId=tid, limit=5, itemsView="notLoaded"))
            return [t["id"] for t in response["data"]]

        await desktop.start()
        a, b = await make("ProjectA"), await make("ProjectB")
        self.assertNotEqual(a, b)
        self.assertEqual(len(await turns(a)), 1)
        before_b = await turns(b)
        first = await query("list", limit=1)
        self.assertEqual(first["code"], "OK")
        self.assertTrue(first["nextCursor"])
        second = await query("list", limit=1, cursor=first["nextCursor"])
        items = first["items"] + second["items"]
        self.assertEqual({row["id"] for row in items}, {a, b})
        self.assertEqual({row["project"] for row in items}, {"ProjectA", "ProjectB"})
        self.assertEqual({row["title"] for row in items}, {"同名"})
        self.assertNotIn("synthetic-", str(items))
        self.assertNotIn(str(base), str(items))
        result = await query("select", id=a, revision=first["revision"])
        self.assertEqual(result["code"], "OK")
        # Independent app-server clients cannot take over an open writer, even if it looks idle.
        with self.assertRaisesRegex(agent.TargetError, "OTHER_WRITER"):
            await voice.ask("do not submit", lambda _: None, lambda _: None)
        self.assertEqual(len(received), 2)
        self.assertEqual(len(await turns(a)), 1)
        self.assertEqual((await desktop._call("thread/unsubscribe", dict(threadId=a)))["status"], "unsubscribed")
        await desktop.close()
        # Simulate the selection moving to B after audio already started on A.
        target = voice.directory.target
        changed = await query("select", id=b, revision=result["revision"])
        self.assertEqual(changed["code"], "OK")
        phrase = []
        answer = await voice.ask("", phrase.append, lambda _: None, pcm=bytes(16000), target=target,
                                 history=[["cross-wake-secret", "do not send"]])
        self.assertEqual("".join(phrase), "Lab ok")
        self.assertEqual(answer, "Lab ok")
        body = json.dumps(received[-1])
        self.assertIn("synthetic-ProjectA", body)
        self.assertNotIn("synthetic-ProjectB", body)
        self.assertNotIn("cross-wake-secret", body)
        self.assertIn("audio", body)
        self.assertEqual(voice.directory.target.thread_id, b)
        # Reload via a fresh client. This checks persisted history, not live UI invalidation.
        await desktop.close()
        await desktop.start()
        self.assertEqual(len(await turns(a)), 2)
        self.assertEqual(await turns(b), before_b)
        back = await desktop._call("thread/resume", dict(threadId=a, excludeTurns=True))
        self.assertEqual(back["thread"]["id"], a)
        await desktop._call("turn/start", dict(threadId=a, input=[dict(type="text", text="desktop follow-up")]))
        while True:
            ev = await desktop._read()
            if ev.get("method") == "turn/completed" and ev["params"]["threadId"] == a:
                self.assertEqual(ev["params"]["turn"]["status"], "completed")
                break
        continued = json.dumps(received[-1])
        self.assertIn("synthetic-ProjectA", continued)
        self.assertIn("desktop follow-up", continued)
        self.assertIn("audio", continued)
        self.assertNotIn("synthetic-ProjectB", continued)
        stale = await query("clear", revision=result["revision"])
        self.assertEqual(stale["code"], "STALE")
        self.assertEqual((await query("clear", revision=changed["revision"]))["code"], "OK")
        self.assertFalse((base / "binding").exists())
        await voice.ask("ephemeral test", lambda _: None, lambda _: None)
        self.assertNotIn("synthetic-Project", json.dumps(received[-1]))
        self.assertEqual(len(await turns(a)), 3)
        self.assertEqual(await turns(b), before_b)
