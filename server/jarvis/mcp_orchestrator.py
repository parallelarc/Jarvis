"""Resident codex_orchestrator MCP Server.

Gives the Jarvis Master Session direct control over all other Codex sessions on this Mac
via the shared local Codex App-Server Daemon Unix socket (zero lock contention):
- List active/recent project sessions
- Inspect recent turns & progress of any session
- Send instructions or steer an in-progress session
- Spin up a new named session in any project workspace
- Interrupt a running session
"""
from __future__ import annotations

import json

from mcp.server.mcpserver import MCPServer

from codex_hub import CodexHub

mcp = MCPServer("codex_orchestrator")
_hub = CodexHub()


@mcp.tool()
async def codex_list_sessions(limit: int = 12, search: str = "") -> str:
    """列出这台 Mac 上最近的 Codex 会话（含会话 ID、标题、工作目录、运行状态，以及是否为 Jarvis 主控会话）。"""
    sessions = await _hub.list_sessions(limit=limit, search=search)
    return json.dumps(sessions, ensure_ascii=False, indent=2)


@mcp.tool()
async def codex_inspect_session(thread_id: str, turns: int = 3) -> str:
    """查看指定 Codex 会话的工作目录、当前状态以及最近几轮的用户指令与助手输出摘要。"""
    detail = await _hub.inspect_session(thread_id=thread_id, turns=turns)
    return json.dumps(detail, ensure_ascii=False, indent=2)


@mcp.tool()
async def codex_send_to_session(
    thread_id: str,
    instruction: str,
    wait_for_reply: bool = False,
) -> str:
    """向这台电脑上的另一个 Codex 会话下达指令（若目标会话正在运行则自动 steer 注入，若空闲则发起新一轮）。
    默认 wait_for_reply=False 后台异步执行并立即返回；若需等待对方完成后拿到结论再汇报，设 wait_for_reply=True。"""
    res = await _hub.send_to_session(
        thread_id=thread_id,
        instruction=instruction,
        wait_for_reply=wait_for_reply,
    )
    return json.dumps(res, ensure_ascii=False, indent=2)


@mcp.tool()
async def codex_create_session(
    cwd: str,
    title: str,
    initial_instruction: str = "",
    wait_for_reply: bool = False,
) -> str:
    """在指定项目目录 cwd 下新建一个命名 Codex 会话，并可选立即派发首条任务指令。"""
    res = await _hub.create_session(
        cwd=cwd,
        title=title,
        initial_instruction=initial_instruction,
        wait_for_reply=wait_for_reply,
    )
    return json.dumps(res, ensure_ascii=False, indent=2)


@mcp.tool()
async def codex_interrupt_session(thread_id: str) -> str:
    """中止指定 Codex 会话当前正在执行的轮次。"""
    res = await _hub.interrupt_session(thread_id=thread_id)
    return json.dumps(res, ensure_ascii=False, indent=2)


if __name__ == "__main__":
    mcp.run("stdio")
