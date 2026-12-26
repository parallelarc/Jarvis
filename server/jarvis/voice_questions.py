"""Route one blocking Codex question to the active glasses turn without deciding for the user."""
from __future__ import annotations

import asyncio
import json
from dataclasses import dataclass
from typing import Awaitable, Callable

AskWearer = Callable[[str], Awaitable[tuple[str, str, str] | None]]
ANSWER_PREFIX = "[系统语音直通：这是对眼镜询问的原声回复。"
QUESTION_HINT = "提问时直接调用 glasses_ask，不先发过渡语，一次问一个问题，不要重复朗读。选项需保留顺序和说明。选方案与授权修改分开询问。工具回执不表示用户同意。"


def question_text(params: dict) -> str:
    """A recording cannot fill a multi-field form or a secret field."""
    questions = params.get("questions")
    if params.get("isBlocking") is False or not isinstance(questions, list) or len(questions) != 1:
        return ""
    question = questions[0]
    if not isinstance(question, dict) or question.get("isSecret") or not question.get("id"):
        return ""
    text = question.get("question")
    if not isinstance(text, str) or not text.strip():
        return ""
    options = question.get("options") or []
    if not isinstance(options, list):
        return ""
    lines = [text.strip()]
    for index, option in enumerate(options, 1):
        if not isinstance(option, dict):
            return ""
        label, detail = option.get("label"), option.get("description") or ""
        if not isinstance(label, str) or not label.strip() or not isinstance(detail, str):
            return ""
        lines.append(f"{index}. {label.strip()}" + (f"。{detail.strip()}" if detail.strip() else ""))
    return "\n".join(lines)


@dataclass
class Question:
    text: str
    turn_id: str
    request_id: str | int
    question_id: str
    device_result: asyncio.Future | None = None


class VoiceQuestions:
    """Serialize MCP and native questions with normal streamed output from one Codex turn."""

    def __init__(self, thread_id: str, events: asyncio.Queue, ask: AskWearer) -> None:
        self.thread_id = thread_id
        self.events = events
        self.ask = ask
        self.pending: Question | None = None
        self.capture: asyncio.Task | None = None

    def offer(self, msg: dict) -> bool:
        params = msg.get("params") or {}
        if (msg.get("method") != "item/tool/requestUserInput" or self.pending is not None
                or params.get("threadId") != self.thread_id or not params.get("turnId")):
            return False
        text = question_text(params)
        if not text:
            return False
        self.pending = Question(text, params["turnId"], msg["id"], params["questions"][0]["id"])
        self.events.put_nowait(self.pending)
        return True

    async def ask_device(self, text: str, turn_id: str, bridge_turn: str) -> dict:
        if self.pending:
            return {"ok": False, "error": "QUESTION_PENDING"}
        result = asyncio.get_running_loop().create_future()
        question = Question(text, turn_id, bridge_turn, "glasses_ask", result)
        self.pending = question
        self.events.put_nowait(question)
        try:
            return await result
        finally:
            if self.pending is question:
                self.cancel()

    def observe(self, msg: dict) -> None:
        pending = self.pending
        params = msg.get("params") or {}
        if not pending or params.get("threadId") != self.thread_id:
            return
        if (msg.get("method") == "serverRequest/resolved" and pending.device_result is None
                and params.get("requestId") == pending.request_id):
            self.cancel()
        elif (msg.get("method") == "turn/completed"
              and (params.get("turn") or {}).get("id") == pending.turn_id):
            self.cancel()

    def cancel(self) -> None:
        pending, self.pending = self.pending, None
        if pending and pending.device_result and not pending.device_result.done():
            pending.device_result.set_result({"ok": False, "error": "QUESTION_EXPIRED"})
        if self.capture is not None:
            self.capture.cancel()

    async def handle(self, question: Question, turn_id: str, conn) -> bool:
        """The audio travels in turn/steer. Never select a text answer or an approval."""
        if question is not self.pending:
            return False
        ws = conn._ws
        delivered = False
        try:
            if question.turn_id != turn_id or ws is None:
                return False
            self.capture = asyncio.create_task(self.ask(question.text))
            try:
                answer = await self.capture
            except asyncio.CancelledError:
                if asyncio.current_task().cancelling():
                    raise
                return False
            if not answer or question is not self.pending or ws is not conn._ws:
                return False
            recording, voice_turn, context = answer
            detail = json.dumps({"requestId": question.request_id, "questionId": question.question_id,
                                 "question": question.text}, ensure_ascii=False).replace("]", r"\u005d")
            note = (f"{ANSWER_PREFIX}voice_turn={voice_turn}。请结合原声自行判断含义，"
                    f"未代选选项或授予权限。{detail}{context}]")
            result = await conn.call("turn/steer", {
                "threadId": self.thread_id,
                "expectedTurnId": turn_id,
                "input": [{"type": "text", "text": note}, {"type": "localAudio", "path": recording}],
            }, _skip_ensure=True)
            if result.get("turnId") != turn_id:
                raise RuntimeError("语音回复未送达原轮次")
            delivered = True
            return True
        finally:
            self.capture = None
            if question is self.pending:
                self.pending = None
                if question.device_result is not None:
                    if not question.device_result.done():
                        question.device_result.set_result(
                            {"ok": True, "audioSubmitted": True} if delivered else
                            {"ok": False, "error": "NO_VOICE_RESPONSE"}
                        )
                elif ws is not None and ws is conn._ws:
                    reply = ({"result": {"answers": {}}} if delivered else
                             {"error": {"code": -32603, "message": "No voice response. No approval granted."}})
                    await ws.send(json.dumps({"id": question.request_id, **reply}))


class PendingRecording:
    """Correlate playback, the phone's follow-up and the archived file on one bridge."""

    def __init__(self, parent: str, reply: str) -> None:
        self.parent = parent
        self.reply = reply
        self.played = False
        self.started = False
        self.result: asyncio.Future[tuple[str, str, str] | None] = asyncio.get_running_loop().create_future()

    def cancel(self) -> None:
        if not self.result.done():
            self.result.set_result(None)

    def start(self, parent: str, reply: str) -> bool:
        if (parent != self.parent or reply != self.reply or self.result.done()
                or self.started or not self.played):
            return False
        self.started = True
        return True
