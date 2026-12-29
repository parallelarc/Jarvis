"""Route one blocking Codex question to the active glasses turn without deciding for the user."""
from __future__ import annotations

import asyncio
import json
from dataclasses import dataclass
from typing import Awaitable, Callable

ANSWER_PREFIX = "[系统语音直通：这是对眼镜询问的原声回复。"
CHOICE_PREFIX = "[系统语音直通：眼镜选项回复。voice_turn="
QUESTION_HINT = "提问时直接调用 glasses_ask，不先发过渡语，一次问一个问题，不要重复朗读。有选项时使用 options，保留顺序和说明，方便佩戴者滑动选择。选方案与授权修改分开询问。工具回执不表示用户同意。"


@dataclass(frozen=True)
class Prompt:
    title: str
    options: tuple[str, ...] = ()

    @property
    def text(self) -> str:
        return self.title + "".join(f"\n{i}. {option}" for i, option in enumerate(self.options, 1))


@dataclass(frozen=True)
class LensChoice:
    turn: str
    index: int
    option: str

    @property
    def text(self) -> str:
        return f"我选择第 {self.index + 1} 项「{self.option}」"


AskWearer = Callable[[Prompt], Awaitable[tuple[str, str, str] | LensChoice | None]]


def native_prompt(params: dict) -> Prompt | None:
    """A recording cannot fill a multi-field form or a secret field."""
    questions = params.get("questions")
    if params.get("isBlocking") is False or not isinstance(questions, list) or len(questions) != 1:
        return None
    question = questions[0]
    if not isinstance(question, dict) or question.get("isSecret") or not question.get("id"):
        return None
    text = question.get("question")
    if not isinstance(text, str) or not text.strip():
        return None
    options = question.get("options") or []
    if not isinstance(options, list):
        return None
    choices = []
    for option in options:
        if not isinstance(option, dict):
            return None
        label, detail = option.get("label"), option.get("description") or ""
        if not isinstance(label, str) or not label.strip() or not isinstance(detail, str):
            return None
        choices.append(label.strip() + (f"。{detail.strip()}" if detail.strip() else ""))
    return Prompt(text.strip(), tuple(choices))


def question_text(params: dict) -> str:
    prompt = native_prompt(params)
    return prompt.text if prompt else ""


@dataclass
class Question:
    prompt: Prompt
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
        prompt = native_prompt(params)
        if not prompt:
            return False
        self.pending = Question(prompt, params["turnId"], msg["id"], params["questions"][0]["id"])
        self.events.put_nowait(self.pending)
        return True

    async def ask_device(self, prompt: Prompt, turn_id: str, bridge_turn: str) -> dict:
        if self.pending:
            return {"ok": False, "error": "QUESTION_PENDING"}
        result = asyncio.get_running_loop().create_future()
        question = Question(prompt, turn_id, bridge_turn, "glasses_ask", result)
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
        """Steer once with the actual recording or explicit selection. Never grant an approval."""
        if question is not self.pending:
            return False
        ws = conn._ws
        receipt = None
        try:
            if question.turn_id != turn_id or ws is None:
                return False
            self.capture = asyncio.create_task(self.ask(question.prompt))
            try:
                answer = await self.capture
            except asyncio.CancelledError:
                if asyncio.current_task().cancelling():
                    raise
                return False
            if not answer or question is not self.pending or ws is not conn._ws:
                return False
            detail = json.dumps({"requestId": question.request_id, "questionId": question.question_id,
                                 "question": question.prompt.text}, ensure_ascii=False).replace("]", r"\u005d")
            if isinstance(answer, LensChoice):
                note = (f"{answer.text}\n\n{CHOICE_PREFIX}{answer.turn}。佩戴者单击确认了第 {answer.index + 1} 项。"
                        f"仅回答本题，未授权执行操作。{detail}]")
                inputs = [{"type": "text", "text": note}]
            else:
                recording, voice_turn, context = answer
                note = (f"{ANSWER_PREFIX}voice_turn={voice_turn}。请结合原声自行判断含义，"
                        f"未代选选项或授予权限。{detail}{context}]")
                inputs = [{"type": "text", "text": note}, {"type": "localAudio", "path": recording}]
            result = await conn.call("turn/steer", {
                "threadId": self.thread_id,
                "expectedTurnId": turn_id,
                "input": inputs,
            }, _skip_ensure=True)
            if result.get("turnId") != turn_id:
                raise RuntimeError("眼镜回复未送达原轮次")
            receipt = ({"ok": True, "choiceSubmitted": True, "optionNumber": answer.index + 1}
                       if isinstance(answer, LensChoice) else {"ok": True, "audioSubmitted": True})
            return True
        finally:
            self.capture = None
            if question is self.pending:
                self.pending = None
                if question.device_result is not None:
                    if not question.device_result.done():
                        question.device_result.set_result(
                            receipt or {"ok": False, "error": "NO_VOICE_RESPONSE"}
                        )
                elif ws is not None and ws is conn._ws:
                    reply = ({"result": {"answers": {}}} if receipt else
                             {"error": {"code": -32603, "message": "No voice response. No approval granted."}})
                    await ws.send(json.dumps({"id": question.request_id, **reply}))


class PendingRecording:
    """Correlate playback, the phone's follow-up and the archived file on one bridge."""

    def __init__(self, parent: str, reply: str, options: tuple[str, ...] = ()) -> None:
        self.parent = parent
        self.reply = reply
        self.options = options
        self.played = False
        self.started = False
        self.result: asyncio.Future[tuple[str, str, str] | LensChoice | None] = asyncio.get_running_loop().create_future()

    def select(self, reply: str, index: int) -> LensChoice | None:
        if (not self.started or not self.played or reply != self.reply or self.result.done()
                or type(index) is not int or not 0 <= index < len(self.options)):
            return None
        choice = LensChoice(reply, index, self.options[index])
        self.result.set_result(choice)
        return choice

    def cancel(self) -> None:
        if not self.result.done():
            self.result.set_result(None)

    def start(self, parent: str, reply: str) -> bool:
        if (parent != self.parent or reply != self.reply or self.result.done()
                or self.started or not self.played):
            return False
        self.started = True
        return True
