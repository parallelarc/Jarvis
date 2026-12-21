"""Forward Codex App Server interactive requests to the Mac user, without a shell."""
import asyncio
import contextlib
import json

APPROVALS = {"item/commandExecution/requestApproval", "item/fileChange/requestApproval",
             "item/permissions/requestApproval", "applyPatchApproval", "execCommandApproval"}
INTERACTIVE = APPROVALS | {"item/tool/requestUserInput", "mcpServer/elicitation/request"}

# The script is fixed. No text supplied by the model is ever parsed as AppleScript.
SCRIPT = """
on run argv
    set msg to item 1 of argv
    set kind to item 2 of argv
    if kind is "confirm" then
        display dialog msg with title "Jarvis · Codex" buttons {"取消", "允许本次"} default button 1 cancel button 1
        return "ok"
    else if kind is "secret" then
        set reply to display dialog msg with title "Jarvis · Codex" default answer "" buttons {"取消", "提交"} default button 2 cancel button 1 with hidden answer
        return text returned of reply
    else
        set reply to display dialog msg with title "Jarvis · Codex" default answer "" buttons {"取消", "提交"} default button 2 cancel button 1
        return text returned of reply
    end if
end run
"""


async def dialog(text, kind):
    task = await asyncio.create_subprocess_exec(
        "/usr/bin/osascript", "-e", SCRIPT, "--", text, kind,
        stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL)
    try:
        out, _ = await task.communicate()
        if task.returncode == 0:
            return out.decode().removesuffix("\n")
    finally:
        if task.returncode is None:
            with contextlib.suppress(ProcessLookupError):
                task.kill()
            await task.wait()


async def respond(method, params, ask=dialog):
    if method in APPROVALS:
        # Present the request with its origin and exact scope. No session-wide grant.
        details = {k: v for k, v in params.items() if v is not None and k not in
                   ("threadId", "turnId", "startedAtMs", "itemId", "approvalId", "callId", "conversationId")}
        message = method + "\n" + json.dumps(details, ensure_ascii=False, indent=2)
        ok = await ask(message, "confirm") == "ok"
        if method == "item/permissions/requestApproval":
            return dict(permissions=params["permissions"] if ok else {}, scope="turn")
        if method in ("applyPatchApproval", "execCommandApproval"):
            return dict(decision="approved" if ok else "abort")
        choice = "accept" if ok else "decline"
        choices = params.get("availableDecisions") or [choice]
        return dict(decision=choice if choice in choices else "cancel")
    if method == "item/tool/requestUserInput":
        answers = {}
        for question in params["questions"]:
            msg = question["header"] + "\n" + question["question"]
            for opt in question.get("options") or []:
                msg += "\n" + opt["label"] + "  " + opt["description"]
            value = await ask(msg, "secret" if question.get("isSecret") else "text")
            if value is not None:
                answers[question["id"]] = dict(answers=[value])
        return dict(answers=answers)
    if method == "mcpServer/elicitation/request":
        msg = params["serverName"] + "\n" + params["message"]
        if params["mode"] == "url":
            ok = await ask(msg + "\n" + params["url"], "confirm") == "ok"
            return dict(action="accept" if ok else "cancel")
        schema = json.dumps(params.get("requestedSchema"), ensure_ascii=False, indent=2)
        value = await ask(msg + "\n请按下列格式输入 JSON 对象\n" + schema, "text")
        if value:
            with contextlib.suppress(ValueError):
                data = json.loads(value)
                if isinstance(data, dict):
                    return dict(action="accept", content=data)
        return dict(action="cancel")
    raise ValueError("Unknown method")
