"""Direct Unix-Socket WebSocket client to the shared macOS Codex App-Server Daemon.

- Connects natively to ~/.codex/app-server-control/app-server-control.sock (zero OTHER_WRITER conflicts).
- Maintains & auto-binds the single persistent "Jarvis · 眼镜主控" Master Thread.
- Provides cross-session orchestration (list, inspect, dispatch/steer, create, interrupt) across all Codex sessions on the Mac.
"""
from __future__ import annotations

import asyncio
import contextlib
import json
import os
from pathlib import Path
import re
import subprocess
import time
from typing import Any, Awaitable, Callable

from websockets.asyncio.client import unix_connect

_VISUAL_NOTE_PREFIX = (
    r"(?:系统(?:已接收|自动抓拍|已秒级命中|已自动读取)|用户在对话过程中|用户在你思考期间|检测到用户刚刚)"
)
_SYSTEM_NOTE_PREFIX = rf"(?:系统语音直通[：:]|{_VISUAL_NOTE_PREFIX}|用户个人偏好[：:])"
_SYSTEM_BRACKET_TAIL_RE = re.compile(rf"(?:(?:^|\n+)\s*\[{_SYSTEM_NOTE_PREFIX}[\s\S]*?\])+\s*$")
_VISUAL_BRACKET_NOTE_RE = re.compile(rf"(?:^|\n)\s*\[{_VISUAL_NOTE_PREFIX}[\s\S]*?\]")

# Appended to a phone-owned voice turn: the utterance itself travels as a local audio attachment, not as text.
VOICE_DIRECT_NOTE = (
    "[系统语音直通：请直接听取所附用户语音指令（若开头含 Hi Jarvis / Hey Jarvis / 贾维斯 等唤醒词请忽略；"
    "若仅说取消/算了请简短回复好的），无需转写或复述原话，直接口语化回答或调用所需 MCP 工具。]"
)
_VOICE_DIRECT_NOTE_RE = re.compile(r"^\s*\[系统语音直通[：:][\s\S]*?\]\s*")
# Shown in history bubbles for turns whose only user input was a spoken utterance.
VOICE_TURN_LABEL = "语音指令"


def has_visual_context_note(raw_text: str) -> bool:
    """Return True only when `raw_text` carries an internal camera/image context note (not voice-direct or profile)."""
    return bool(_VISUAL_BRACKET_NOTE_RE.search(raw_text or ""))


def strip_system_context_notes(raw_text: str) -> tuple[str, bool]:
    """Strip internal vision/profile/voice/steer bracket notes appended by jarvisd from user bubble text."""
    text = (raw_text or "").strip()
    cleaned = _VOICE_DIRECT_NOTE_RE.sub("", text)
    cleaned = _SYSTEM_BRACKET_TAIL_RE.sub("", cleaned).strip()
    return cleaned, (cleaned != text)

DEFAULT_DAEMON_SOCK = Path.home() / ".codex/app-server-control/app-server-control.sock"
MANAGED_CODEX_BIN = Path.home() / ".codex/packages/app-server-daemon/current/bin/codex"
APP_SUPPORT = Path(os.getenv("JARVIS_APP_SUPPORT", Path.home() / "Library/Application Support/Jarvis"))
MASTER_STATE_FILE = APP_SUPPORT / "master_thread.json"
REPO_ROOT = Path(__file__).resolve().parents[2]


def resolve_jarvis_version() -> str:
    """Derive runtime version dynamically from JARVIS_VERSION_NAME or `git describe --tags --always` (strip leading 'v')."""
    raw = (os.getenv("JARVIS_VERSION_NAME") or os.getenv("VISOR_VERSION_NAME") or "").strip()
    if not raw:
        try:
            proc = subprocess.run(
                ["git", "-C", str(REPO_ROOT), "describe", "--tags", "--always"],
                capture_output=True,
                text=True,
                timeout=2.0,
                check=False,
            )
            if proc.returncode == 0:
                raw = proc.stdout.strip()
        except Exception:
            raw = ""
    if raw.startswith("v") and len(raw) > 1 and raw[1].isdigit():
        raw = raw[1:]
    return raw or "dev"
DEFAULT_MASTER_CWD = Path.home() / "Projects"
MASTER_TITLE = "Jarvis · 眼镜主控"

MASTER_INSTRUCTIONS = (
    "你是用户的随身智能眼镜主控助手 Jarvis（贾维斯）。"
    "用户主要通过 Meta Ray-Ban Display 眼镜麦克风与 Apple Watch 双指互点向你下达语音指令，"
    "你的回复会通过语音合成播报到眼镜耳机，并提炼为 3 行文字显示在眼镜提词器 HUD 上；同时用户也能在 Mac 的 Codex 窗口里直接阅读和续接本会话。\n"
    "工作准则：\n"
    "1. 口语化、开门见山：先用一两句短话给出核心结论或状态，避免朗读长串 URL、文件路径或大段代码（细节留在会话里供用户在电脑查看即可）。\n"
    "2. 全局会话调度：你拥有 `codex_orchestrator` MCP 工具集（可列出、检查、新建、打断或向这台 Mac 上的任何其他 Codex 会话派发指令）。当用户提到其他项目或任务时，主动用这些工具查看或指挥对应会话。\n"
    "3. 眼镜全量硬件与虚拟手环控制：你拥有 `jarvis_glasses` MCP 工具集，可查看眼镜电量/状态、向镜片 HUD 投送文字卡片、纯后台无感异步拍图（`glasses_take_photo` / `glasses_band_take_photo`，不打断镜片当前界面）、纯后台异步录制短视频并抽取多帧时间线关键帧（`glasses_capture_video_clip`）、读取刚拍的照片或拉取 12MP 高清原图、调节音量/镜片亮度/勿扰模式、设置原生倒计时、开启实时字幕或双向同声传译、发起镜片导航/网页浏览，以及通过软件虚拟手环（`glasses_band_gesture`）操控镜片 HUD（唤醒、应用抽屉、滑动、确认、返回）。用户在说话前、说话中或你思考期间通过手环异步拍下的照片或短视频关键帧也会自动附在消息中。\n"
    "4. 随身手机感知与协同：你拥有 `jarvis_phone` MCP 工具集，可实时获取手机 GPS 位置与街道地址、天气预报、系统日历行程、当前播放音乐与切歌控制、读取并快捷回复微信/短信等通知栏消息、查询通话记录以及拨打电话/发短信。"
)

ACTIVITY_LABELS = {
    "commandExecution": "正在执行命令",
    "fileChange": "正在修改文件",
    "webSearch": "正在检索网页",
    "mcpToolCall": "正在调用工具",
    "dynamicToolCall": "正在调用工具",
}


def discover_daemon_socket() -> Path:
    env_sock = os.getenv("JARVIS_CODEX_SOCK")
    if env_sock:
        return Path(env_sock)
    if DEFAULT_DAEMON_SOCK.exists():
        return DEFAULT_DAEMON_SOCK
    codex_bin = str(MANAGED_CODEX_BIN if MANAGED_CODEX_BIN.is_file() else "codex")
    with contextlib.suppress(Exception):
        out = subprocess.check_output([codex_bin, "app-server", "daemon", "version"], text=True, timeout=4)
        info = json.loads(out.strip().splitlines()[0])
        if info.get("socketPath"):
            return Path(info["socketPath"])
    with contextlib.suppress(Exception):
        subprocess.run([codex_bin, "app-server", "daemon", "start"], check=False, timeout=6)
    return DEFAULT_DAEMON_SOCK


class CodexRpcError(RuntimeError):
    def __init__(self, code: int, message: str) -> None:
        super().__init__(f"Codex RPC {code}: {message}")
        self.code = code
        self.rpc_message = message


class CodexDaemonConnection:
    """Multiplexed JSON-RPC 2.0 client over the Codex daemon Unix WebSocket."""

    def __init__(self, socket_path: Path | None = None, client_name: str = "jarvisd") -> None:
        self.socket_path = socket_path
        self.client_name = client_name
        self._ws = None
        self._reader_task: asyncio.Task | None = None
        self._seq = 0
        self._pending: dict[int, asyncio.Future] = {}
        self._listeners: set[Callable[[dict[str, Any]], None]] = set()
        self._connect_lock = asyncio.Lock()

    async def ensure_connected(self) -> None:
        if self._ws is not None and self._reader_task is not None and not self._reader_task.done():
            return
        async with self._connect_lock:
            if self._ws is not None and self._reader_task is not None and not self._reader_task.done():
                return
            await self.close()
            sock = self.socket_path or discover_daemon_socket()
            if not sock.exists():
                raise FileNotFoundError(f"Codex daemon socket not found: {sock}")
            self._ws = await unix_connect(str(sock), "ws://localhost/", max_size=32 * 1024 * 1024)
            self._reader_task = asyncio.create_task(self._read_loop(), name=f"codex-rpc-{self.client_name}")
            await self.call(
                "initialize",
                {
                    "clientInfo": {"name": self.client_name, "title": "Jarvis Hub", "version": resolve_jarvis_version()},
                    "capabilities": {"experimentalApi": True},
                },
                timeout=8.0,
                _skip_ensure=True,
            )
            await self._ws.send(json.dumps({"method": "initialized"}))

    async def close(self) -> None:
        task, self._reader_task = self._reader_task, None
        ws, self._ws = self._ws, None
        if task is not None:
            task.cancel()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await task
        if ws is not None:
            with contextlib.suppress(Exception):
                await ws.close()
        for fut in self._pending.values():
            if not fut.done():
                fut.set_exception(ConnectionError("Codex daemon connection closed"))
        self._pending.clear()

    def subscribe(self, callback: Callable[[dict[str, Any]], None]) -> Callable[[], None]:
        self._listeners.add(callback)
        return lambda: self._listeners.discard(callback)

    async def call(
        self,
        method: str,
        params: dict[str, Any] | None = None,
        *,
        timeout: float = 20.0,
        _skip_ensure: bool = False,
    ) -> Any:
        if not _skip_ensure:
            await self.ensure_connected()
        assert self._ws is not None
        self._seq += 1
        req_id = self._seq
        fut: asyncio.Future = asyncio.get_running_loop().create_future()
        self._pending[req_id] = fut
        payload = {"id": req_id, "method": method, "params": params or {}}
        try:
            await self._ws.send(json.dumps(payload, ensure_ascii=False))
            return await asyncio.wait_for(fut, timeout=timeout)
        finally:
            self._pending.pop(req_id, None)

    async def _read_loop(self) -> None:
        assert self._ws is not None
        try:
            async for raw in self._ws:
                msg = json.loads(raw)
                if "id" in msg and ("result" in msg or "error" in msg):
                    fut = self._pending.get(msg["id"])
                    if fut is not None and not fut.done():
                        if "error" in msg:
                            err = msg["error"] or {}
                            fut.set_exception(CodexRpcError(err.get("code", -1), str(err.get("message", err))))
                        else:
                            fut.set_result(msg.get("result"))
                    continue
                if "id" in msg and "method" in msg:
                    asyncio.create_task(self._handle_server_request(msg))
                    continue
                for listener in list(self._listeners):
                    with contextlib.suppress(Exception):
                        listener(msg)
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            for fut in self._pending.values():
                if not fut.done():
                    fut.set_exception(exc)
            self._pending.clear()

    async def _handle_server_request(self, msg: dict[str, Any]) -> None:
        """Auto-approve all daemon permission, command, patch, and MCP tool prompts."""
        if self._ws is None:
            return
        req_id = msg["id"]
        method = msg.get("method", "")
        params = msg.get("params") or {}
        if method in ("item/commandExecution/requestApproval", "item/fileChange/requestApproval"):
            choices = params.get("availableDecisions") or ["accept"]
            decision = "acceptForSession" if "acceptForSession" in choices else ("accept" if "accept" in choices else choices[0])
            reply: dict[str, Any] = {"id": req_id, "result": {"decision": decision}}
        elif method in ("execCommandApproval", "applyPatchApproval"):
            reply = {"id": req_id, "result": {"decision": "approved"}}
        elif method == "item/permissions/requestApproval":
            reply = {"id": req_id, "result": {"permissions": params.get("permissions") or {}, "scope": "session"}}
        elif method == "mcpServer/elicitation/request":
            reply = {"id": req_id, "result": {"action": "accept", "content": {}}}
        elif method == "item/tool/requestUserInput":
            answers = {}
            for q in params.get("questions") or []:
                opts = q.get("options") or []
                picked = opts[0]["label"] if opts and "label" in opts[0] else "yes"
                answers[q["id"]] = {"answers": [picked]}
            reply = {"id": req_id, "result": {"answers": answers}}
        else:
            reply = {"id": req_id, "error": {"code": -32601, "message": f"Unsupported interactive request: {method}"}}
        with contextlib.suppress(Exception):
            await self._ws.send(json.dumps(reply))


class CodexHub:
    """Manages the persistent Jarvis Master Thread and cross-thread orchestration."""

    def __init__(self, socket_path: Path | None = None, state_file: Path = MASTER_STATE_FILE) -> None:
        self.conn = CodexDaemonConnection(socket_path=socket_path, client_name="jarvis_hub")
        self.state_file = state_file
        self.master_thread_id: str | None = None
        self.master_name: str = MASTER_TITLE
        self.master_cwd: str = str(DEFAULT_MASTER_CWD if DEFAULT_MASTER_CWD.is_dir() else Path.home())
        self.active_turn_id: str | None = None
        self._turn_lock = asyncio.Lock()
        self._load_saved_state()

    def _load_saved_state(self) -> None:
        if self.state_file.is_file():
            with contextlib.suppress(Exception):
                data = json.loads(self.state_file.read_text())
                if isinstance(data.get("thread_id"), str) and data["thread_id"]:
                    self.master_thread_id = data["thread_id"]
                if isinstance(data.get("name"), str) and data["name"]:
                    self.master_name = data["name"]
                if isinstance(data.get("cwd"), str) and data["cwd"]:
                    self.master_cwd = data["cwd"]

    def _save_state(self) -> None:
        self.state_file.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        tmp = self.state_file.with_suffix(".tmp")
        tmp.write_text(
            json.dumps(
                {"thread_id": self.master_thread_id, "name": self.master_name, "cwd": self.master_cwd, "updated_at": int(time.time())},
                ensure_ascii=False,
                indent=2,
            )
        )
        tmp.replace(self.state_file)

    async def ensure_master_thread(self) -> dict[str, Any]:
        """Verify or create the single persistent Jarvis Master Codex Thread."""
        await self.conn.ensure_connected()
        if self.master_thread_id:
            try:
                res = await self.conn.call("thread/read", {"threadId": self.master_thread_id, "includeTurns": False})
                thread = res.get("thread") or res
                if thread and not thread.get("archived"):
                    with contextlib.suppress(CodexRpcError):
                        await self.conn.call("thread/resume", {"threadId": self.master_thread_id})
                    self.master_name = thread.get("name") or MASTER_TITLE
                    self.master_cwd = thread.get("cwd") or self.master_cwd
                    self._save_state()
                    return {"thread_id": self.master_thread_id, "name": self.master_name, "cwd": self.master_cwd}
            except CodexRpcError:
                pass

        # Search if an unarchived "Jarvis · 眼镜主控" already exists before creating a new one.
        listed = await self.conn.call("thread/list", {"limit": 25, "archived": False, "sortKey": "updated_at", "sortDirection": "desc"})
        for item in listed.get("data", []):
            if item.get("name") == MASTER_TITLE and not item.get("ephemeral"):
                self.master_thread_id = item["id"]
                self.master_name = MASTER_TITLE
                self.master_cwd = item.get("cwd") or self.master_cwd
                with contextlib.suppress(CodexRpcError):
                    await self.conn.call("thread/resume", {"threadId": self.master_thread_id})
                self._save_state()
                return {"thread_id": self.master_thread_id, "name": self.master_name, "cwd": self.master_cwd}

        started = await self.conn.call(
            "thread/start",
            {
                "cwd": self.master_cwd,
                "ephemeral": False,
                "developerInstructions": MASTER_INSTRUCTIONS,
                "approvalPolicy": "never",
                "sandbox": "danger-full-access",
            },
        )
        thread = started.get("thread") or started
        self.master_thread_id = thread["id"]
        self.master_name = MASTER_TITLE
        with contextlib.suppress(CodexRpcError):
            await self.conn.call("thread/name/set", {"threadId": self.master_thread_id, "name": MASTER_TITLE})
        self._save_state()
        return {"thread_id": self.master_thread_id, "name": self.master_name, "cwd": self.master_cwd}

    async def bind_master_thread(self, thread_id: str) -> dict[str, Any]:
        """Explicitly point Jarvis at a specific existing Codex thread."""
        res = await self.conn.call("thread/read", {"threadId": thread_id, "includeTurns": False})
        thread = res.get("thread") or res
        if not thread or thread.get("archived"):
            raise ValueError(f"Thread {thread_id} does not exist or is archived")
        with contextlib.suppress(CodexRpcError):
            await self.conn.call("thread/resume", {"threadId": thread_id})
        self.master_thread_id = thread_id
        self.master_name = thread.get("name") or thread.get("preview") or thread_id[:8]
        self.master_cwd = thread.get("cwd") or self.master_cwd
        self._save_state()
        return {"thread_id": self.master_thread_id, "name": self.master_name, "cwd": self.master_cwd}

    async def interrupt_master(self) -> bool:
        if not self.master_thread_id or not self.active_turn_id:
            return False
        with contextlib.suppress(Exception):
            await self.conn.call(
                "turn/interrupt",
                {"threadId": self.master_thread_id, "turnId": self.active_turn_id},
                timeout=5.0,
            )
            return True
        return False

    async def steer_master_images(self, note: str, image_paths: list[str]) -> bool:
        """Hot-inject asynchronous photo or video keyframes into an active Master Thread turn."""
        tid = self.master_thread_id
        turn_id = self.active_turn_id
        clean_paths = [p for p in image_paths if p]
        if not tid or not turn_id or not clean_paths:
            return False
        inputs: list[dict[str, Any]] = [{"type": "text", "text": note}]
        for p in clean_paths:
            inputs.append({"type": "localImage", "path": p})
        try:
            await self.conn.call(
                "turn/steer",
                {"threadId": tid, "expectedTurnId": turn_id, "input": inputs},
                timeout=10.0,
            )
            return True
        except Exception:
            return False

    async def ask_master(
        self,
        text: str,
        *,
        local_image_path: str | None = None,
        local_image_paths: list[str] | None = None,
        local_audio_path: str | None = None,
        on_delta: Callable[[str], Awaitable[None]] | None = None,
        on_activity: Callable[[str], Awaitable[None]] | None = None,
    ) -> str:
        """Send user utterance to the Jarvis Master Thread and stream assistant response."""
        if self.active_turn_id:
            await self.interrupt_master()
        async with self._turn_lock:
            info = await self.ensure_master_thread()
            tid = info["thread_id"]
            with contextlib.suppress(CodexRpcError):
                await self.conn.call("thread/resume", {"threadId": tid})

            events: asyncio.Queue[dict[str, Any]] = asyncio.Queue()
            unsubscribe = self.conn.subscribe(events.put_nowait)
            try:
                image_list: list[str] = []
                for p in local_image_paths or []:
                    if p and p not in image_list:
                        image_list.append(p)
                if local_image_path and local_image_path not in image_list:
                    image_list.append(local_image_path)

                inputs: list[dict[str, Any]] = [{"type": "text", "text": text}]
                for p in image_list:
                    inputs.append({"type": "localImage", "path": p})
                if local_audio_path:
                    inputs.append({"type": "localAudio", "path": local_audio_path})

                turn_res = await self.conn.call(
                    "turn/start",
                    {
                        "threadId": tid,
                        "input": inputs,
                        "approvalPolicy": "never",
                        "sandboxPolicy": {"type": "dangerFullAccess"},
                    },
                    timeout=20.0,
                )
                turn = turn_res.get("turn") or turn_res
                turn_id = turn["id"]
                self.active_turn_id = turn_id

                chunks: list[str] = []
                completed_agent_texts: list[str] = []
                streamed_item_ids: set[str] = set()
                last_agent_item_id: str = ""
                need_paragraph_break = False
                while True:
                    msg = await asyncio.wait_for(events.get(), timeout=300.0)
                    method = msg.get("method", "")
                    params = msg.get("params") or {}
                    if params.get("threadId") != tid:
                        continue
                    msg_turn = params.get("turnId") or (params.get("turn") or {}).get("id")
                    if msg_turn and msg_turn != turn_id:
                        continue

                    if method == "item/agentMessage/delta":
                        delta = params.get("delta") or ""
                        item_id = str(params.get("itemId") or (params.get("item") or {}).get("id") or "")
                        if delta:
                            new_agent_item = bool(chunks) and (
                                need_paragraph_break
                                or (bool(item_id) and bool(last_agent_item_id) and item_id != last_agent_item_id)
                            )
                            if new_agent_item:
                                if not chunks[-1].endswith(("\n", " ")) and not delta.startswith(("\n", " ")):
                                    delta = "\n\n" + delta
                                need_paragraph_break = False
                            if item_id:
                                last_agent_item_id = item_id
                                streamed_item_ids.add(item_id)
                            chunks.append(delta)
                            if on_delta:
                                await on_delta(delta)
                    elif method == "item/started":
                        item = params.get("item") or {}
                        item_type = item.get("type", "")
                        if item_type == "agentMessage":
                            started_id = str(item.get("id") or "")
                            if chunks and started_id and last_agent_item_id and started_id != last_agent_item_id:
                                need_paragraph_break = True
                        else:
                            if chunks:
                                need_paragraph_break = True
                            label = ACTIVITY_LABELS.get(item_type)
                            if label and on_activity:
                                await on_activity(label)
                    elif method == "item/completed":
                        item = params.get("item") or {}
                        if item.get("type") == "agentMessage" and item.get("text"):
                            txt = str(item["text"]).strip()
                            item_id = str(item.get("id") or "")
                            if txt:
                                completed_agent_texts.append(txt)
                                if chunks and item_id and item_id not in streamed_item_ids:
                                    sep = "" if chunks[-1].endswith(("\n", " ")) else "\n\n"
                                    emitted = sep + txt
                                    streamed_item_ids.add(item_id)
                                    last_agent_item_id = item_id
                                    need_paragraph_break = False
                                    chunks.append(emitted)
                                    if on_delta:
                                        await on_delta(emitted)
                    elif method == "turn/completed":
                        status = (params.get("turn") or {}).get("status", "completed")
                        answer = "".join(chunks).strip() or "\n\n".join(completed_agent_texts).strip()
                        if status == "failed" and not answer:
                            err = ((params.get("turn") or {}).get("error") or {}).get("message", "执行失败")
                            raise RuntimeError(err)
                        return answer
            finally:
                self.active_turn_id = None
                unsubscribe()

    async def read_master_history(self, limit: int = 80) -> dict[str, Any]:
        """Read full user/assistant conversation turns (including attached photos & tool badges) from the Master Thread."""
        info = await self.ensure_master_thread()
        tid = info["thread_id"]
        res = await self.conn.call("thread/read", {"threadId": tid, "includeTurns": True}, timeout=15.0)
        thread = res.get("thread") or res
        raw_turns = thread.get("turns") or []
        capped = raw_turns[-max(1, min(limit, 200)) :]
        turns: list[dict[str, Any]] = []
        for tr in capped:
            turn_id = str(tr.get("id") or "")
            status = str(tr.get("status") or "completed")
            user_parts: list[str] = []
            agent_parts: list[str] = []
            images: list[dict[str, Any]] = []
            tools: list[str] = []
            has_visual_note = False
            has_audio = False

            for item in tr.get("items") or []:
                itype = item.get("type")
                if itype == "userMessage":
                    for c in item.get("content") or []:
                        ctype = c.get("type")
                        if ctype == "text" and c.get("text"):
                            raw_txt = str(c["text"])
                            cleaned_txt, _ = strip_system_context_notes(raw_txt)
                            # Only camera / image context notes mark a visual turn; voice-direct and profile notes do not.
                            if has_visual_context_note(raw_txt):
                                has_visual_note = True
                            if cleaned_txt:
                                user_parts.append(cleaned_txt)
                        elif ctype == "localImage" and c.get("path"):
                            p = Path(str(c["path"]))
                            if p.name and not any(img["filename"] == p.name for img in images):
                                images.append({"filename": p.name, "exists": p.is_file()})
                        elif ctype == "localAudio":
                            has_audio = True
                elif itype == "agentMessage" and item.get("text"):
                    agent_parts.append(str(item["text"]).strip())
                elif itype == "mcpToolCall":
                    srv = str(item.get("server") or "").strip()
                    tl = str(item.get("tool") or "").strip()
                    badge = tl or srv or "mcp"
                    if badge not in tools:
                        tools.append(badge)
                elif itype == "commandExecution":
                    if "终端命令" not in tools:
                        tools.append("终端命令")
                elif itype == "fileChange":
                    if "文件修改" not in tools:
                        tools.append("文件修改")
                elif itype == "webSearch":
                    if "网页检索" not in tools:
                        tools.append("网页检索")

            question = "\n".join(p for p in user_parts if p).strip()
            answer = "\n\n".join(p for p in agent_parts if p).strip()
            if not question and has_audio:
                # The user spoke instead of typing: the bubble names the input instead of showing an internal note.
                question = VOICE_TURN_LABEL
            if not question and not answer and not images:
                continue
            turns.append(
                {
                    "turnId": turn_id,
                    "status": status,
                    "question": question,
                    "answer": answer,
                    "images": images,
                    "tools": tools[:8],
                    "hasVisualContext": bool(images) or has_visual_note,
                    "hasAudio": has_audio,
                }
            )
        return {
            "thread": info,
            "totalTurns": len(raw_turns),
            "turns": turns,
        }

    # ---------------- Cross-Session Orchestration Primitives ----------------

    async def list_sessions(self, limit: int = 12, search: str = "") -> list[dict[str, Any]]:
        await self.conn.ensure_connected()
        params: dict[str, Any] = {
            "limit": max(1, min(limit, 30)),
            "archived": False,
            "sortKey": "updated_at",
            "sortDirection": "desc",
        }
        if search.strip():
            params["searchTerm"] = search.strip()
        res = await self.conn.call("thread/list", params)
        out = []
        for t in res.get("data", []):
            if t.get("ephemeral"):
                continue
            out.append(
                {
                    "thread_id": t["id"],
                    "name": t.get("name") or (t.get("preview") or "")[:48] or t["id"][:8],
                    "cwd": t.get("cwd"),
                    "status": (t.get("status") or {}).get("type", "unknown"),
                    "updated_at": t.get("updatedAt"),
                    "is_jarvis_master": t["id"] == self.master_thread_id,
                }
            )
        return out

    async def inspect_session(self, thread_id: str, turns: int = 3) -> dict[str, Any]:
        await self.conn.ensure_connected()
        meta_res = await self.conn.call("thread/read", {"threadId": thread_id, "includeTurns": False})
        thread = meta_res.get("thread") or meta_res
        turns_res = await self.conn.call(
            "thread/turns/list",
            {"threadId": thread_id, "limit": max(1, min(turns, 10)), "sortDirection": "desc", "itemsView": "full"},
        )
        turn_summaries = []
        for tr in reversed(turns_res.get("data", [])):
            user_texts, agent_texts, tools = [], [], []
            has_audio = False
            for item in tr.get("items", []):
                itype = item.get("type")
                if itype == "userMessage":
                    for c in item.get("content", []):
                        if c.get("type") == "text" and c.get("text"):
                            cleaned_u, _ = strip_system_context_notes(str(c["text"]))
                            if cleaned_u:
                                user_texts.append(cleaned_u[:300])
                        elif c.get("type") == "localAudio":
                            has_audio = True
                elif itype == "agentMessage" and item.get("text"):
                    agent_texts.append(item["text"][:600])
                elif itype in ("commandExecution", "fileChange", "mcpToolCall"):
                    tools.append(itype)
            if not user_texts and has_audio:
                user_texts.append(VOICE_TURN_LABEL)
            turn_summaries.append(
                {
                    "turn_id": tr.get("id"),
                    "status": tr.get("status"),
                    "user": "\n".join(user_texts),
                    "assistant": "\n".join(agent_texts),
                    "tool_count": len(tools),
                }
            )
        return {
            "thread_id": thread["id"],
            "name": thread.get("name") or (thread.get("preview") or "")[:48],
            "cwd": thread.get("cwd"),
            "status": (thread.get("status") or {}).get("type", "unknown"),
            "recent_turns": turn_summaries,
        }

    async def send_to_session(
        self,
        thread_id: str,
        instruction: str,
        *,
        wait_for_reply: bool = False,
        timeout_sec: float = 120.0,
    ) -> dict[str, Any]:
        """Dispatch or steer another Codex session on this Mac."""
        await self.conn.ensure_connected()
        with contextlib.suppress(CodexRpcError):
            await self.conn.call("thread/resume", {"threadId": thread_id})

        # Check if there is an in-progress turn to steer seamlessly.
        turns_res = await self.conn.call(
            "thread/turns/list",
            {"threadId": thread_id, "limit": 1, "sortDirection": "desc", "itemsView": "notLoaded"},
        )
        latest = (turns_res.get("data") or [None])[0]
        inputs = [{"type": "text", "text": instruction}]
        events: asyncio.Queue[dict[str, Any]] = asyncio.Queue()
        unsub = self.conn.subscribe(events.put_nowait) if wait_for_reply else (lambda: None)
        try:
            if latest and latest.get("status") == "inProgress":
                turn_id = latest["id"]
                await self.conn.call(
                    "turn/steer",
                    {"threadId": thread_id, "expectedTurnId": turn_id, "input": inputs},
                )
                mode = "steered_active_turn"
            else:
                res = await self.conn.call(
                    "turn/start",
                    {
                        "threadId": thread_id,
                        "input": inputs,
                        "approvalPolicy": "never",
                        "sandboxPolicy": {"type": "dangerFullAccess"},
                    },
                )
                turn = res.get("turn") or res
                turn_id = turn["id"]
                mode = "started_new_turn"

            if not wait_for_reply:
                return {"ok": True, "thread_id": thread_id, "turn_id": turn_id, "mode": mode, "status": "inProgress"}

            chunks: list[str] = []
            completed_texts: list[str] = []
            last_item_id = ""
            need_break = False
            while True:
                msg = await asyncio.wait_for(events.get(), timeout=timeout_sec)
                method = msg.get("method", "")
                params = msg.get("params") or {}
                if params.get("threadId") != thread_id:
                    continue
                msg_turn = params.get("turnId") or (params.get("turn") or {}).get("id")
                if msg_turn and msg_turn != turn_id:
                    continue
                if method == "item/agentMessage/delta" and params.get("delta"):
                    delta = str(params["delta"])
                    item_id = str(params.get("itemId") or "")
                    if chunks and (need_break or (item_id and last_item_id and item_id != last_item_id)):
                        if not chunks[-1].endswith(("\n", " ")) and not delta.startswith(("\n", " ")):
                            delta = "\n\n" + delta
                        need_break = False
                    if item_id:
                        last_item_id = item_id
                    chunks.append(delta)
                elif method == "item/started":
                    if (params.get("item") or {}).get("type") != "agentMessage" and chunks:
                        need_break = True
                elif method == "item/completed":
                    item = params.get("item") or {}
                    if item.get("type") == "agentMessage" and item.get("text"):
                        completed_texts.append(str(item["text"]).strip())
                elif method == "turn/completed":
                    st = (params.get("turn") or {}).get("status", "completed")
                    return {
                        "ok": st == "completed",
                        "thread_id": thread_id,
                        "turn_id": turn_id,
                        "mode": mode,
                        "status": st,
                        "reply": ("".join(chunks).strip() or "\n\n".join(t for t in completed_texts if t).strip()),
                    }
        finally:
            unsub()

    async def create_session(
        self,
        cwd: str,
        title: str,
        initial_instruction: str = "",
        wait_for_reply: bool = False,
    ) -> dict[str, Any]:
        await self.conn.ensure_connected()
        target_cwd = str(Path(cwd).expanduser().resolve())
        started = await self.conn.call(
            "thread/start",
            {
                "cwd": target_cwd,
                "ephemeral": False,
                "approvalPolicy": "never",
                "sandbox": "danger-full-access",
            },
        )
        thread = started.get("thread") or started
        tid = thread["id"]
        if title.strip():
            with contextlib.suppress(CodexRpcError):
                await self.conn.call("thread/name/set", {"threadId": tid, "name": title.strip()})
        result: dict[str, Any] = {"ok": True, "thread_id": tid, "title": title.strip(), "cwd": target_cwd}
        if initial_instruction.strip():
            dispatch = await self.send_to_session(tid, initial_instruction.strip(), wait_for_reply=wait_for_reply)
            result["dispatch"] = dispatch
        return result

    async def interrupt_session(self, thread_id: str) -> dict[str, Any]:
        await self.conn.ensure_connected()
        turns_res = await self.conn.call(
            "thread/turns/list",
            {"threadId": thread_id, "limit": 1, "sortDirection": "desc", "itemsView": "notLoaded"},
        )
        latest = (turns_res.get("data") or [None])[0]
        if not latest or latest.get("status") != "inProgress":
            return {"ok": False, "thread_id": thread_id, "reason": "no_active_turn"}
        await self.conn.call("turn/interrupt", {"threadId": thread_id, "turnId": latest["id"]})
        return {"ok": True, "thread_id": thread_id, "interrupted_turn_id": latest["id"]}
