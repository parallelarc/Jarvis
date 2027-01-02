"""Single registry per Jarvis deployment. Only an explicit start can request a new session."""
from __future__ import annotations

import asyncio
import contextlib
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import sqlite3
import subprocess
import sys
import tempfile
import time

import terminal as ui
from cli_language import tr

ROOT = Path.home() / "Library/Application Support/JarvisServer"
LEASE = 30
POLL = 4
NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,31}")
DIGEST = re.compile(r"[0-9a-f]{64}")


class HostError(Exception):
    """Messages safe to display without SSH output, credentials or device identifiers."""


def digest(value: str) -> str:
    return hashlib.sha256(value.encode()).hexdigest()


def _valid(pattern, value):
    return isinstance(value, str) and bool(pattern.fullmatch(value))


def _write(path: Path, data: dict) -> None:
    with tempfile.TemporaryDirectory(dir=path.parent) as tmp:
        staged = Path(tmp) / "data"
        with staged.open("x") as f:
            os.fchmod(f.fileno(), 0o600)
            json.dump(data, f)
            f.flush()
            os.fsync(f.fileno())
        staged.replace(path)


def _read(path: Path) -> dict:
    if path.is_symlink() or not path.is_file() or path.stat().st_mode & 0o077:
        raise HostError("本机登记文件缺失或权限异常，请检查 JarvisServer 目录。")
    try:
        data = json.loads(path.read_bytes())
        if isinstance(data, dict):
            return data
    except (ValueError, OSError):
        pass
    raise HostError("本机登记文件损坏，未重置身份。")


@contextlib.contextmanager
def service_lock():
    """Held by the server for its entire lifetime, including graceful exit."""
    with (ROOT / "service.lock").open("a") as f:
        try:
            fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise HostError("本机桥接仍在运行，请等待退出。") from None
        yield


def _transaction(db, msg, now):
    op = msg["op"]
    key = msg["key"]
    name = msg["name"]
    if not _valid(NAME, name) or not _valid(DIGEST, key):
        raise HostError("请使用 1 至 32 位字母、数字、点、横线或下划线命名，首位用字母或数字。")
    identity = digest(key)
    if op == "init":
        db.execute("CREATE TABLE IF NOT EXISTS registry (state TEXT NOT NULL)")
        if not db.execute("SELECT 1 FROM registry").fetchone():
            state = dict(id=secrets.token_hex(32), members={}, owner="", session="", until=0,
                         pending="", deadline=0, generation=0)
            db.execute("INSERT INTO registry VALUES (?)", (json.dumps(state),))
            db.execute("CREATE TABLE turns (turn TEXT PRIMARY KEY, content TEXT NOT NULL)")
    state = json.loads(db.execute("SELECT state FROM registry").fetchone()[0])
    state.pop("thread", None)  # Discard the legacy shared Codex binding digest on upgrade.
    if op not in ("init", "join") and msg.get("registry") != state["id"]:
        raise HostError("登记中心与本机绑定不一致，拒绝操作。")
    members = state["members"]
    if op in ("init", "join"):
        if name in members and members[name] != identity:
            raise HostError("名称已被其他主机使用，请换一个名称。")
        if identity in members.values() and members.get(name) != identity:
            raise HostError("本机已经登记，请沿用原名称。")
        members[name] = identity
    if members.get(name) != identity:
        raise HostError("本机身份不匹配，请核对主机登记。")
    if now >= state["deadline"]:
        state["pending"] = ""
    if now >= state["until"]:
        state.update(owner="", session="")
    session = msg.get("session")
    if op not in ("init", "join", "list", "leave") and not _valid(DIGEST, session):
        raise HostError("上线请求无效。")
    # Bind requests to both the installation and the individual manual start.
    ticket = digest(identity + session) if session else ""
    current = state["owner"] == name and ticket == state["session"]
    result = {}
    if op == "leave":
        if state["owner"] == name or state["pending"]:
            raise HostError("主机仍在线或正在交接，请稍后重试。")
        del members[name]
    elif op in ("claim", "wait"):
        if op == "claim" and msg.get("generation") != state["generation"]:
            raise HostError("主机状态已变化，请重新查看 jarvis hosts。")
        if op == "wait" and state["pending"] != ticket:
            raise HostError("旧机仍有任务、待确认操作或交接已过期，未接管。")
        if state["pending"] and state["pending"] != ticket:
            raise HostError("已有另一台主机正在申请上线。")
        if state["owner"]:
            if op == "claim":
                state.update(pending=ticket, deadline=now + LEASE + 15)
            result["waiting"] = True
        else:
            state.update(owner=name, session=ticket, until=now + LEASE, pending="",
                         generation=state["generation"] + 1)
            result["waiting"] = False
    elif op == "cancel":
        if state["pending"] == ticket:
            state["pending"] = ""
        if current:
            state.update(owner="", session="", until=0)
    elif op not in ("init", "join", "list"):
        if not current:
            raise HostError("本次上线已失效，桥接已离线。")
        if op == "release":
            state.update(owner="", session="", until=0)
        elif op == "busy":
            if state["pending"] == msg.get("pending"):
                state["pending"] = ""
        elif op == "check":
            return {"registry": state["id"], "pending": state["pending"]}
        elif op == "tick":
            state["until"] = now + LEASE
            result["pending"] = state["pending"]
        elif op == "turn":
            if state["pending"]:
                raise HostError("正在切换主机，请稍后重试。")
            turn, content = msg["turn"], msg["content"]
            if not all(_valid(DIGEST, value) for value in (turn, content)):
                raise HostError("无效的语音请求。")
            existing = db.execute("SELECT content FROM turns WHERE turn=?", (turn,)).fetchone()
            if not existing:
                db.execute("INSERT INTO turns VALUES (?,?)", (turn, content))
            result["receipt"] = "new" if not existing else "duplicate" if existing[0] == content else "conflict"
        else:
            raise HostError("未知主机操作。")
    db.execute("UPDATE registry SET state=?", (json.dumps(state),))
    return dict(result, registry=state["id"], generation=state["generation"],
                hosts=sorted(members), owner=state["owner"])


def dispatch(root: Path, msg: dict) -> dict:
    # Only this process opens the SQLite file, always on the registry's own disk.
    path = root / "registry.sqlite3"
    if path.is_symlink() or (msg["op"] != "init" and not path.is_file()):
        raise HostError("未找到登记中心，请在固定 Mac 上初始化一次。")
    try:
        mode = "rwc" if msg["op"] == "init" else "rw"
        with contextlib.closing(sqlite3.connect(path.as_uri() + "?mode=" + mode, uri=True)) as db, db:
            os.chmod(path, 0o600)
            db.execute("BEGIN IMMEDIATE")
            return _transaction(db, msg, time.time())
    except (sqlite3.Error, OSError, ValueError, TypeError, KeyError, IndexError):
        raise HostError("登记中心不可用，未获得上线许可。") from None


@contextlib.contextmanager
def registry_lock(*, removing=False):
    """Keep remote joins and lease renewals out of the uninstall window."""
    with (ROOT / "registry.lock").open("a") as f:
        try:
            fcntl.flock(f, (fcntl.LOCK_EX if removing else fcntl.LOCK_SH) | fcntl.LOCK_NB)
        except BlockingIOError:
            raise HostError("登记中心有其他操作，请稍后重试。") from None
        yield


def registry_rpc():
    """Private SSH stdin protocol. The remote command cannot initialize a registry."""
    try:
        msg = json.loads(sys.stdin.buffer.readline(8192))
        if msg["op"] == "init":
            raise HostError("请在登记机本地初始化。")
        with registry_lock():
            result = dispatch(ROOT, msg)
    except HostError as exc:
        result = {"error": str(exc)}
    except Exception:
        result = {"error": "登记请求无效。"}
    print(json.dumps(result))


def _send(via: str, msg: dict) -> dict:
    if not via:
        return dispatch(ROOT, msg)
    if not _valid(NAME, via):
        raise HostError("请使用 SSH 配置中的主机别名。")
    try:
        proc = subprocess.run(
            ["/usr/bin/ssh", "-T", "-oBatchMode=yes", "-oConnectTimeout=4", "-oStrictHostKeyChecking=yes",
             "-oClearAllForwardings=yes", via, 'exec "$HOME/.local/bin/jarvis" _registry'],
            input=json.dumps(msg).encode() + b"\n", capture_output=True, timeout=8, check=True)
        result = json.loads(proc.stdout)
        if not isinstance(result, dict):
            raise ValueError
    except (ValueError, OSError, subprocess.SubprocessError):
        raise HostError("无法连接登记中心，请检查 SSH 别名、主机信任与免交互登录。") from None
    if "error" in result:
        raise HostError(result["error"])
    return result


def identity() -> dict:
    path = ROOT / "host.json"
    if not path.exists() and not path.is_symlink():
        raise HostError("本机未登记。请在终端执行 jarvis start，或用 jarvis hosts --help 查看手动登记方法。")
    return _read(path)


def enroll(name: str, via: str = "") -> None:
    ROOT.mkdir(parents=True, exist_ok=True, mode=0o700)
    path = ROOT / "host.json"
    if path.exists() or path.is_symlink():
        local = identity()
        if local.get("registry"):
            if (local["name"], local["via"]) != (name, via):
                raise HostError("本机已登记，不允许改名或另建登记中心。")
            request("list")
            return
        if not via or not local["via"]:
            if (local["name"], local["via"]) != (name, via):
                raise HostError("本机正在登记，请沿用原名称与登记方式。")
        local.update(name=name, via=via)
    else:
        if not _valid(NAME, name) or (via and not _valid(NAME, via)):
            raise HostError("请使用简短的主机名称和 SSH 别名，以字母或数字开头。")
        local = dict(name=name, via=via, key=secrets.token_hex(32))
        _write(path, local)
    result = _send(via, dict(op="join" if via else "init", name=name, key=local["key"]))
    _write(path, dict(local, registry=result["registry"]))


def enroll_on_start() -> None:
    """Reuse a pinned registry and resume partial registration without prompting."""
    path = ROOT / "host.json"
    if path.exists() or path.is_symlink():
        local = identity()
        if not local.get("registry"):
            enroll(local["name"], local["via"])
        return
    if (ROOT / "registry.sqlite3").exists():
        raise HostError("发现已有登记中心但缺少本机身份，请先检查 JarvisServer 目录。")
    enroll("main")


def request(op: str, **fields) -> dict:
    local = identity()
    if not local.get("registry"):
        raise HostError("登记未完成，请重试原登记命令。")
    result = _send(local["via"], dict(op=op, name=local["name"], key=local["key"],
                                      registry=local["registry"], **fields))
    if result.get("registry") != local["registry"]:
        raise HostError("登记中心已改变，拒绝操作。")
    return result


def show(*, shared_only=False) -> None:
    state = request("list")
    local = identity()
    if shared_only:
        if local["via"] or len(state["hosts"]) > 1:
            holder = state["owner"] or tr("无人持有")
            ui.note(tr("共享登记中心  ·  上线许可  {holder}", holder=holder))
        return
    name = local["name"]
    for member in state["hosts"]:
        role = tr("在线") if state["owner"] == member else tr("备用")
        ui.note(f"{member}  ·  {role}" + (tr("（本机）") if member == name else ""))
    if not state["owner"]:
        ui.note(tr("此登记中心没有主机持有上线许可。"))


def claim(*, resume: str = "") -> Session:
    session = secrets.token_hex(32)
    state = request("list")
    # A new claimant increments generation. Even if it arrives after this check, the
    # registry will reject our stale generation instead of requesting a handoff.
    if resume and state["owner"]:
        raise HostError("已有主机在线，更新不会申请接管。")
    fields = dict(session=session, generation=state["generation"])
    try:
        result = request("claim", **fields)
        takeover = result["waiting"]
        if takeover:
            ui.step(tr("正在切换到本机…"))
        deadline = time.monotonic() + LEASE + 12
        while result["waiting"]:
            if time.monotonic() >= deadline:
                raise HostError("未收到交接确认，请查看 jarvis hosts。")
            time.sleep(1)
            result = request("wait", **fields)
        return Session(session, takeover=takeover, resume=resume)
    except BaseException:
        with contextlib.suppress(HostError):
            request("cancel", session=session)
        raise


class Session:
    def __init__(self, session: str, *, takeover=False, resume: str = ""):
        self.session = session
        self.takeover = takeover
        self.resume = resume
        self.deadline = self.wall_deadline = 0.
        self.closed = False

    def call(self, op, **fields):
        return request(op, session=self.session, **fields)

    def renew(self) -> str:
        # Count SSH round-trip time against the grant. Wall time also advances in Mac sleep.
        mono, wall = time.monotonic(), time.time()
        result = self.call("tick")
        self.deadline, self.wall_deadline = mono + LEASE - 3, wall + LEASE - 3
        return result["pending"]

    def valid(self) -> bool:
        return not self.closed and time.monotonic() < self.deadline and time.time() < self.wall_deadline

    async def admit(self, method: str) -> None:
        if not self.valid():
            raise HostError("本机已离线，未提交请求。")
        if method in ("turn/start", "turn/steer", "thread/start"):
            status = await asyncio.to_thread(self.call, "check")
            if status["pending"] or not self.valid():
                raise HostError("本机已离线，未提交请求。")

    def release(self):
        self.closed = True
        with contextlib.suppress(HostError):
            self.call("release")

    async def record(self, turn: str, audio: bytes) -> str:
        if not self.valid():
            raise HostError("本机已离线。")
        return (await asyncio.to_thread(self.call, "turn", turn=digest(turn),
                                        content=hashlib.sha256(audio).hexdigest()))["receipt"]


def prepare_start(*, resume: str = "") -> Session:
    with service_lock():
        session = claim(resume=resume)
        try:
            _write(ROOT / "session.json", {"session": session.session, "pending": True, "resume": resume})
        except BaseException:
            session.release()
            raise
        return session


def consume_start() -> Session:
    path = ROOT / "session.json"
    data = _read(path)
    if not data.get("pending"):
        raise HostError("本次手动启动已使用，请重新执行 jarvis start。")
    _write(path, dict(data, pending=False))
    return Session(data["session"], resume=data.get("resume", ""))


def report_start(session: Session, **fields) -> None:
    """Pass a local startup result to the waiting CLI, never to the phone."""
    _write(ROOT / "session.json", dict(session=session.session, pending=False, **fields))


def start_report() -> dict:
    return _read(ROOT / "session.json")


def finish_stop() -> None:
    path = ROOT / "session.json"
    if path.exists():
        with service_lock():
            Session(_read(path)["session"]).release()
            path.unlink()
