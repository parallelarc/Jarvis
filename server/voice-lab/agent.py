"""One warm Codex process on stdio. One ephemeral multimodal thread per wake."""
import asyncio
import base64
import contextlib
import json
import io
import wave
import os
from pathlib import Path
from interactive import INTERACTIVE, respond
from glasses_bridge import GlassesBridge, MCP_PY
from time import monotonic
from thread_directory import Directory, TargetError, validate

MODEL = os.environ.get("VISOR_CODEX_MODEL", "gpt-6.3-astra")
EFFORT = "medium"
INSTRUCTIONS = (
    "这是佩戴者通过智能眼镜发起的语音对话。输入可能是原始语音，也可能是带唤醒词残留的中文转写。"
    "回复会由语音合成在眼镜上播放。"
)
CAMERA_TOOLS = {
    "take_photo": "Press the glasses shutter to save a photo. Returns the new photo's preview if available. "
                  "'started' is a shutter acknowledgement without a preview.",
    "look_at_view": "Request a fresh image of what the wearer sees through the glasses camera for visual analysis. "
                    "Returns the image directly, without requesting a gallery save.",
}


def camera_tool(name):
    return dict(type="function", name=name, deferLoading=False, description=CAMERA_TOOLS[name],
                inputSchema=dict(type="object", properties={}, additionalProperties=False))


def audio_url(pcm):
    result = io.BytesIO()
    with wave.open(result, "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(16000)
        wav.writeframes(pcm)
    return "data:audio/wav;base64," + base64.b64encode(result.getbuffer()).decode("ascii")


def image_url(jpeg):
    return "data:image/jpeg;base64," + base64.b64encode(jpeg).decode("ascii")


def camera_result(status, jpeg=None):
    items = [dict(type="inputText", text=json.dumps(dict(status=status, image=bool(jpeg))))]
    if jpeg:
        items.append(dict(type="inputImage", imageUrl=image_url(jpeg)))
    return dict(success=bool(jpeg) or status == "started", contentItems=items)


def phrase_boundary(pending):
    """Return a speakable prefix length, or zero if the phrase needs more text."""
    # Let the voice handle lists and short clauses in one intonation contour.
    if pending[-1] in "。！？!?\n" or (len(pending) >= 16 and pending[-1] in "，；;"):
        return len(pending)
    if len(pending) >= 16 and pending[-1] == "," and not pending[-2].isdigit():
        return len(pending)
    if len(pending) < 40:
        return 0
    # Bound long, unpunctuated responses. Prefer a previous pause or space.
    for i in range(len(pending) - 1, 7, -1):
        if pending[i] in "，、；; ：:" or (pending[i] == "," and not pending[i-1].isdigit()):
            return i + 1
    return len(pending)


class VoiceAgent:
    def __init__(self, *, marker=None):
        self.directory = Directory(marker)
        self.proc = None
        self.work = Path.home() / "Library/Application Support/Visor Lab/Workspace"
        self.lock = asyncio.Lock()
        self.bridge = GlassesBridge()
        self.seq = 0
        self.active = None
        self.expiry = None

    async def _write(self, data):
        self.proc.stdin.write(json.dumps(data, ensure_ascii=False).encode() + b"\n")
        await self.proc.stdin.drain()

    async def _read(self, *, photo_available=False, owner=None):
        while True:
            line = await self.proc.stdout.readline()
            if not line:
                raise RuntimeError("CODEX_EXIT")
            item = json.loads(line)
            if "id" in item and "method" in item:
                if photo_available and item["method"] == "item/tool/call":
                    return item
                if item["method"] in INTERACTIVE:
                    params = item.get("params") or {}
                    origin = params.get("threadId", params.get("conversationId"))
                    if (origin is not None and (not owner or origin != owner[0])) or (
                            params.get("turnId") is not None and (not owner or params["turnId"] != owner[1])):
                        await self._write(dict(id=item["id"], error=dict(code=-32600, message="Unrelated interaction")))
                        continue
                    try:
                        result = await respond(item["method"], item["params"])
                    except (ValueError, KeyError, OSError):
                        await self._write(dict(id=item["id"], error=dict(code=-32603, message="User interface unavailable")))
                    else:
                        await self._write(dict(id=item["id"], result=result))
                    continue
                # Account token refresh and attestation require a matching host provider.
                await self._write({"id": item["id"], "error": {"code": -32601, "message": "Not supported"}})
                continue
            return item

    async def _call(self, method, params):
        self.seq += 1
        await self._write(dict(id=self.seq, method=method, params=params))
        while True:
            message = await self._read()
            if message.get("id") == self.seq:
                if "error" in message:
                    error = message["error"]
                    if method == "thread/resume" and isinstance(error, dict) and "already has an active writer" in str(error.get("message", "")):
                        raise TargetError("OTHER_WRITER")
                    raise RuntimeError("CODEX_RPC")
                return message["result"]

    def _cancel_expiry(self):
        if self.expiry:
            self.expiry.cancel()
            self.expiry = None

    async def _expire(self, active):
        async with self.lock:
            if self.active is active:
                self.active = None
                try:
                    await asyncio.wait_for(self._call("thread/unsubscribe", dict(threadId=active[1])), 5)
                except Exception:
                    await self.close()

    async def close(self):
        self._cancel_expiry()
        self.active = None
        await self.bridge.close()
        proc, self.proc = self.proc, None
        if proc is not None:
            if proc.returncode is None:
                with contextlib.suppress(ProcessLookupError):
                    proc.terminate()
                try:
                    await asyncio.wait_for(proc.wait(), 1.5)
                except TimeoutError:
                    with contextlib.suppress(ProcessLookupError):
                        proc.kill()
                    await proc.wait()

    async def start(self):
        if self.proc and self.proc.returncode is None:
            return
        await self.close()
        self.work.mkdir(mode=0o700, parents=True, exist_ok=True)
        # Use this Mac's Codex settings for tools, sandboxing and approval policy.
        # The user's AGENTS.md requires explicit opt-in for cross-session memory.
        args = ["codex", "app-server", "--stdio", "--disable", "memories",
                "-c", f'model={json.dumps(MODEL)}', "-c", f'model_reasoning_effort="{EFFORT}"']
        if MCP_PY.is_file():
            args.extend(await self.bridge.start(self.work))
        self.proc = await asyncio.create_subprocess_exec(
            *args, cwd=str(self.work), stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.DEVNULL, limit=2**24)
        try:
            async with asyncio.timeout(12):
                await self._call("initialize", dict(clientInfo=dict(name="visor_lab", title="Jarvis", version="0.3"),
                                                    capabilities=dict(experimentalApi=True)))
                await self._write(dict(method="initialized"))
                available = await self._call("model/list", dict(limit=100))
                model = next((m for m in available["data"] if m["id"] == MODEL), None)
                if not model or EFFORT not in {e["reasoningEffort"] for e in model["supportedReasoningEfforts"]}:
                    raise RuntimeError("CODEX_MODEL")
        except BaseException:
            await self.close()
            raise

    async def threads(self, data):
        directory = self.directory
        try:
            action = validate(data)
        except ValueError as error:
            return directory.response(data, str(error))
        if self.lock.locked():
            return directory.response(data, "BUSY")
        async with self.lock:
            try:
                async with asyncio.timeout(15):
                    if action != "clear" and (action != "status" or directory.target.thread_id):
                        await self.start()
                    return await directory.execute(self._call, data)
            except TargetError as error:
                return directory.response(data, error.code)
            except asyncio.CancelledError:
                await self.close()
                raise
            except (RuntimeError, OSError, ValueError, KeyError, TypeError, AttributeError):
                await self.close()
                return directory.response(data, "UNAVAILABLE")

    async def ask(self, text, phrase, log, history=(), *, cameras=None, session=None, image=None, pcm=None, target=None):
        """Keep the original image tool results in the same thread for follow-ups."""
        names = tuple(sorted(cameras or {}))
        target = target or self.directory.target
        if target.reselect:
            raise TargetError("RESELECT")
        key = (session, names, target.revision)
        async with self.lock:
            try:
                await self.start()
                self._cancel_expiry()
                started = monotonic()
                prompt = text
                dynamic = tuple(n for n in names if n in CAMERA_TOOLS) if not self.bridge.server else ()
                if target.thread_id:
                    if self.active:
                        await self._call("thread/unsubscribe", dict(threadId=self.active[1]))
                        self.active = None
                    try:
                        async with asyncio.timeout(15):
                            tid = await self.directory.resume(self._call, target)
                    except TargetError:
                        raise
                    except (RuntimeError, OSError, ValueError, KeyError, TypeError, AttributeError) as error:
                        raise TargetError("UNAVAILABLE") from error
                    # An existing thread owns its history and tools. Do not inject the previous wake's transcript.
                    dynamic = ()
                    log("thread_selected")
                elif session and self.active and self.active[0] == key:
                    tid = self.active[1]
                    log("thread_resume")
                else:
                    if self.active:
                        await self._call("thread/unsubscribe", dict(threadId=self.active[1]))
                        self.active = None
                    if history:
                        prompt = json.dumps({"前文（问题、回答）": history, "当前问题": text}, ensure_ascii=False)
                    options = dict(
                        model=MODEL, ephemeral=True, cwd=str(self.work), developerInstructions=INSTRUCTIONS)
                    if dynamic:
                        options["dynamicTools"] = [camera_tool(name) for name in dynamic]
                    result = await self._call("thread/start", options)
                    tid = result["thread"]["id"]
                    log(f"thread_config model={result.get('model')} effort={result.get('reasoningEffort')}")
                inputs = [dict(type="text", text=prompt)] if prompt else []
                if pcm:
                    inputs.append(dict(type="audio", url=audio_url(pcm)))
                if image:
                    inputs.append(dict(type="image", url=image_url(image)))
                self.bridge.bound = dict(cameras or {})
                params = dict(threadId=tid, input=inputs, effort=EFFORT)
                if target.thread_id:
                    params["model"] = MODEL
                turn = await self._call("turn/start", params)
                answer, pending = "", ""
                seen = set()
                commentary = set()
                while True:
                    event = await self._read(photo_available=bool(dynamic), owner=(tid, turn["turn"]["id"]))
                    method, params = event.get("method"), event.get("params", {})
                    if "id" in event and method == "item/tool/call":
                        name, call = params.get("tool"), params.get("callId")
                        valid = (name in dynamic and params.get("threadId") == tid
                                 and params.get("turnId") == turn["turn"]["id"]
                                 and params.get("namespace") is None and params.get("arguments") == {}
                                 and isinstance(call, str) and call and call not in seen)
                        result = camera_result("rejected")
                        if valid:
                            seen.add(call)
                            result = camera_result(*await cameras[name]())
                        await self._write(dict(id=event["id"], result=result))
                        continue
                    if params.get("threadId") != tid:
                        continue
                    if method == "turn/completed" and params["turn"]["id"] == turn["turn"]["id"]:
                        if params["turn"]["status"] != "completed":
                            raise RuntimeError("CODEX_TURN")
                        break
                    if params.get("turnId") != turn["turn"]["id"]:
                        continue
                    if method == "item/started":
                        item = params.get("item", {})
                        if item.get("type") == "agentMessage" and item.get("phase") == "commentary":
                            commentary.add(item["id"])
                    if method != "item/agentMessage/delta" or params.get("itemId") in commentary:
                        continue
                    delta = params["delta"]
                    if not answer and delta:
                        log(f"codex_first_ms={round((monotonic()-started)*1000)}")
                    for c in delta:
                        answer += c
                        pending += c
                        cut = phrase_boundary(pending)
                        if cut:
                            piece, pending = pending[:cut].strip(), pending[cut:]
                            if piece:
                                phrase(piece)
                if pending.strip():
                    phrase(pending.strip())
                if not answer.strip():
                    raise RuntimeError("CODEX_EMPTY")
                if session and not target.thread_id:
                    self.active = (key, tid)
                    active = self.active
                    self.expiry = asyncio.get_running_loop().call_later(
                        180, lambda: asyncio.create_task(self._expire(active)))
                elif target.thread_id:
                    # Unsubscribing alone can retain the writer. Release our own process promptly.
                    await self.close()
                else:
                    await self._call("thread/unsubscribe", dict(threadId=tid))
                return answer.strip()

            except BaseException:
                # Discard the process as well as the thread on cancellation, so
                # a late notification can never be consumed by the next turn.
                await self.close()
                raise
            finally:
                self.bridge.bound = None
