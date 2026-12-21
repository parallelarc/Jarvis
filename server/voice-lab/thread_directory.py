"""Explicit routing to an existing local thread. No transcript or model input in the directory."""
from dataclasses import dataclass
from pathlib import Path
import json
import re
import secrets

from thread_cards import card

IDENT = re.compile(r"[a-zA-Z0-9_-]{8,80}")
SOURCES = ["cli", "vscode", "appServer"]
MESSAGES = {
    "OTHER_WRITER": "另一个窗口仍持有该会话，请先在电脑上退出这个会话。",
    "THREAD_BUSY": "所选会话正在处理其他任务，请稍后再试。",
    "ARCHIVED": "所选会话已归档，请重新选择。",
    "MISSING": "找不到所选会话，请重新选择。",
    "RESELECT": "服务重新启动了，请重新选择会话或切换到临时会话。",
    "UNAVAILABLE": "无法确认会话状态，本次没有切换到其他会话。",
    "WORKSPACE": "会话工作目录不可用，请在电脑上检查。",
}


class TargetError(RuntimeError):
    def __init__(self, code):
        super().__init__(code)
        self.code = code


@dataclass(frozen=True)
class Destination:
    revision: str
    thread_id: str | None = None
    reselect: bool = False


def validate(data):
    if not isinstance(data, dict) or data.get("type") != "threads.request":
        raise ValueError("REQUEST")
    if not isinstance(data.get("requestId"), str) or not IDENT.fullmatch(data["requestId"]):
        raise ValueError("REQUEST")
    action = data.get("action")
    fields = {"list": {"cursor", "limit"}, "status": set(),
              "select": {"id", "revision"}, "clear": {"revision"}}
    if not isinstance(action, str) or action not in fields or set(data) - {"requestId", "action", "type"} - fields[action]:
        raise ValueError("REQUEST")
    for field in fields[action] & {"revision", "id"}:
        if not isinstance(data.get(field), str) or not IDENT.fullmatch(data[field]):
            raise ValueError("REQUEST")
    cursor, limit = data.get("cursor"), data.get("limit", 6)
    if cursor is not None and (not isinstance(cursor, str) or not 1 <= len(cursor.encode()) <= 512):
        raise ValueError("CURSOR")
    if type(limit) is not int or not 1 <= limit <= 8:
        raise ValueError("LIMIT")
    return action


class Directory:
    def __init__(self, restart_marker: Path | None = None):
        # Persist only the fact of a binding. Never silently reroute the next recording on restart.
        self.marker = restart_marker
        self.target = Destination(secrets.token_hex(12), reselect=bool(restart_marker and restart_marker.exists()))
        self.selected = None

    def response(self, data, code="OK", **fields):
        request = data.get("requestId") if isinstance(data, dict) else None
        request = request if isinstance(request, str) and IDENT.fullmatch(request) else ""
        return dict(type="threads.result", requestId=request, code=code, revision=self.target.revision,
                    selected=self.selected, reselect=self.target.reselect or bool(self.target.thread_id and not self.selected),
                    **fields)

    def change(self, item=None):
        if self.marker:
            if item is not None:
                self.marker.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
                self.marker.touch(mode=0o600)
            else:
                self.marker.unlink(missing_ok=True)
        thread_id = item["id"] if item else None
        self.selected = card(item, thread_id) if item else None
        self.target = Destination(secrets.token_hex(12), thread_id)

    async def page(self, call, *, limit=1, cursor=None, thread=None, archived=False):
        params = dict(modelProviders=[], currentAccountOnly=True, sourceKinds=SOURCES,
                      limit=limit, sortKey="updated_at", sortDirection="desc", archived=archived)
        if cursor:
            params["cursor"] = cursor
        if thread:
            params["includedThreadIds"] = [thread]
        page = await call("thread/list", params)
        if not isinstance(page.get("data"), list) or len(page["data"]) > limit:
            raise TargetError("UNAVAILABLE")
        return page

    async def find(self, call, thread_id):
        for archived in (False, True):
            page = await self.page(call, thread=thread_id, archived=archived)
            if not page["data"]:
                continue
            item = page["data"][0]
            if item.get("id") != thread_id:
                raise TargetError("UNAVAILABLE")
            if archived:
                raise TargetError("ARCHIVED")
            if item.get("ephemeral") or item.get("status", {}).get("type") not in ("idle", "active", "notLoaded"):
                raise TargetError("UNAVAILABLE")
            return item
        raise TargetError("MISSING")

    async def check_idle(self, call, item):
        if item["status"]["type"] == "active":
            raise TargetError("THREAD_BUSY")
        # thread/list may report notLoaded for a thread owned by another app-server process.
        turns = await call("thread/turns/list", dict(threadId=item["id"], limit=1,
                                                     sortDirection="desc", itemsView="notLoaded"))
        if turns["data"]:
            status = turns["data"][0]["status"]
            if status == "inProgress":
                raise TargetError("THREAD_BUSY")
            if status not in ("completed", "interrupted", "failed"):
                raise TargetError("UNAVAILABLE")

    async def execute(self, call, data):
        action = validate(data)
        if "revision" in data and data["revision"] != self.target.revision:
            return self.response(data, "STALE")
        if action == "clear":
            self.change()
        elif action == "select":
            item = await self.find(call, data["id"])
            await self.check_idle(call, item)
            self.change(item)
        else:
            problem = None
            if self.target.thread_id:
                try:
                    item = await self.find(call, self.target.thread_id)
                    self.selected = card(item, self.target.thread_id)
                except TargetError as error:
                    if error.code not in ("MISSING", "ARCHIVED"):
                        raise
                    # Keep the destination pinned; never expose a stale or other-account label.
                    self.selected = None
                    if action != "list":
                        raise
                    problem = error.code
            if action == "list":
                page = await self.page(call, limit=data.get("limit", 6), cursor=data.get("cursor"))
                next_cursor = page.get("nextCursor")
                if next_cursor is not None and (not isinstance(next_cursor, str) or len(next_cursor.encode()) > 512):
                    raise TargetError("UNAVAILABLE")
                items = [card(t, self.target.thread_id) for t in page["data"] if not t.get("ephemeral")]
                return self.response(data, items=items, nextCursor=next_cursor, problem=problem)
        return self.response(data)

    async def resume(self, call, target):
        if target.reselect:
            raise TargetError("RESELECT")
        item = await self.find(call, target.thread_id)
        await self.check_idle(call, item)
        cwd = item.get("cwd")
        if not isinstance(cwd, str) or not Path(cwd).is_absolute() or not Path(cwd).is_dir():
            raise TargetError("WORKSPACE")
        resumed = await call("thread/resume", dict(threadId=target.thread_id, excludeTurns=True))
        thread = resumed["thread"]
        if thread["id"] != target.thread_id or thread.get("ephemeral"):
            raise TargetError("UNAVAILABLE")
        if thread.get("cwd") != cwd or resumed.get("cwd", cwd) != cwd:
            raise TargetError("WORKSPACE")
        if thread["status"]["type"] not in ("idle", "active"):
            raise TargetError("UNAVAILABLE")
        await self.check_idle(call, thread)
        return thread["id"]


async def serve_threads(ws, agent):
    await ws.send('{"type":"turn.ready"}')
    async for raw in ws:
        if not isinstance(raw, str):
            raise ValueError("CONTROL")
        data = json.loads(raw)
        await ws.send(json.dumps(await agent.threads(data), ensure_ascii=False))
