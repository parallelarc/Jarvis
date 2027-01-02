"""Silent startup checks. Never send a model prompt to the user's conversation."""
from __future__ import annotations

import asyncio
import json
from pathlib import Path
import subprocess
import sys
import tempfile

from aiohttp import web

from cli_language import tr


async def executor_check(binary):
    """Exercise functions.exec with a local Responses fixture and no account or user state."""
    completed = False

    async def respond(request):
        nonlocal completed
        data = await request.json()
        result = next((i for i in data["input"] if i["type"] == "custom_tool_call_output"), None)
        if result is None:
            item = dict(id="ctc_1", type="custom_tool_call", name="exec", call_id="call_1",
                        input="text('jarvis-' + (20 + 22))", status="completed")
            start = dict(item, input="", status="in_progress")
        else:
            completed = "jarvis-42" in str(result["output"])
            item = dict(id="msg_2", type="message", role="assistant", status="completed",
                        content=[dict(type="output_text", text="done", annotations=[])])
            start = dict(item, content=[], status="in_progress")
        rid = "resp_1" if result is None else "resp_2"
        events = [
            dict(type="response.created", response=dict(id=rid, status="in_progress")),
            dict(type="response.output_item.added", output_index=0, item=start),
            dict(type="response.output_item.done", output_index=0, item=item),
            dict(type="response.completed", response=dict(id=rid, status="completed", output=[item])),
        ]
        return web.Response(text="".join(f"event: {e['type']}\ndata: {json.dumps(e)}\n\n" for e in events),
                            content_type="text/event-stream")

    app = web.Application()
    app.router.add_post("/v1/responses", respond)
    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    try:
        await web.TCPSite(runner, "127.0.0.1", 0).start()
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            (home / "config.toml").write_text(f'''model = "gpt-6.3-astra"
model_provider = "local_check"
[model_providers.local_check]
name = "Jarvis local check"
base_url = "http://127.0.0.1:{runner.addresses[0][1]}/v1"
wire_api = "responses"
request_max_retries = 0
stream_max_retries = 0
''')
            proc = await asyncio.create_subprocess_exec(
                str(binary), "exec", "--ephemeral", "--skip-git-repo-check", "--no-read-memories",
                "--no-subagents", "check", cwd=tmp,
                env=dict(HOME=tmp, CODEX_HOME=tmp, PATH="/usr/bin:/bin", TMPDIR=tmp),
                stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            try:
                if await asyncio.wait_for(proc.wait(), 20) or not completed:
                    raise RuntimeError("Codex 工具执行器自检失败")
            finally:
                if proc.returncode is None:
                    proc.kill()
                    await proc.wait()
    finally:
        await runner.cleanup()


async def verify_tools(conn, thread, expected):
    """Use the bound thread's real MCP transport. No calls to turn/start or to camera tools."""
    inventory = await conn.call("mcpServerStatus/list", {"threadId": thread, "serverName": "jarvis_glasses"})
    tools = next((s["tools"] for s in inventory["data"] if s["name"] == "jarvis_glasses"), {})
    if set(tools) != set(expected) or "glasses_status" not in tools:
        raise RuntimeError("眼镜工具清单不匹配")
    result = await conn.call("mcpServer/tool/call", {"server": "jarvis_glasses", "threadId": thread,
                                                    "tool": "glasses_status", "arguments": {}})
    if result.get("isError"):
        raise RuntimeError("眼镜状态调用失败")
    status = json.loads(result["content"][0]["text"])
    device = status["lastReported"]
    connected = device["phoneConnected"]
    if not status.get("phase") or type(connected) is not bool:
        raise RuntimeError("眼镜状态回执无效")
    error = status.get("runtimeError")
    if not connected:
        if error != "PHONE_OFFLINE":
            raise RuntimeError("无法确认手机状态")
        return "手机离线"
    if error == "GLASSES_OFFLINE":
        # Android also rejects controls when a connected pair is folded or not worn.
        if device.get("glassesConnected"):
            if device.get("hinge") == "CLOSED":
                return "手机已响应，眼镜已折叠"
            if device.get("mount") == "DOFF":
                return "手机已响应，眼镜未佩戴"
        return "手机已响应，眼镜暂不可用"
    if error == "NO_DEVICE_RECEIPT":
        return "手机暂未回执"
    if error or not isinstance(status.get("runtime"), dict):
        raise RuntimeError("手机状态查询失败")
    return "手机已响应"


async def live():
    from codex_hub import CodexHub
    from device_mcp.glasses import service
    hub = CodexHub()
    if not hub.master_thread_id:
        raise RuntimeError("主对话未绑定")
    try:
        tid = hub.master_thread_id
        thread = (await hub.conn.call("thread/read", {"threadId": tid, "includeTurns": False}))["thread"]
        if thread["id"] != tid or thread.get("archived"):
            raise RuntimeError("主对话绑定无效")
        if (thread.get("status") or {}).get("type") == "notLoaded":
            await hub.conn.call("thread/resume", {"threadId": tid, "excludeTurns": True})
        device = await verify_tools(hub.conn, tid, service.tools)
        print(tr("眼镜 MCP 调用正常  ·  ") + tr(device))
    finally:
        await hub.conn.close()


if __name__ == "__main__":
    try:
        if len(sys.argv) == 2:
            asyncio.run(executor_check(Path(sys.argv[1])))
        else:
            asyncio.run(live())
    except Exception:
        sys.exit(tr("Codex 工具执行器自检失败。") if len(sys.argv) == 2 else tr("眼镜 MCP 自检失败，请检查注册和桥接连接。"))
