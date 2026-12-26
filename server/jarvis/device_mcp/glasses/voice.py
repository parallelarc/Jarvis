from __future__ import annotations

import json
from typing import Any

import httpx

from . import service
from ..client import get_status, post_json


@service.tool("read")
async def glasses_status() -> str:
    """按需查询眼镜、手机与当前页面。区分最近上报与实时采样，空值表示未知。播放回执不能证明实际听感。"""
    snapshot = await get_status()
    keys = ("phase", "turnId", "awaitingVoiceAnswer", "lastPlayback", "hud", "lastError")
    report = {k: snapshot.get(k) for k in keys}
    device = snapshot.get("device") or {}
    report["lastReported"] = {k: device.get(k) for k in (
        "updatedAt", "phoneConnected", "glassesConnected", "mount", "hinge", "battery", "caseBattery",
        "volume", "audioInput", "ttsBackend", "continuousFollowUp", "fullDuplexBargeIn", "voiceQuestions",
    )}
    report["runtime"] = None
    if device.get("phoneConnected"):
        try:
            response = await post_json("/internal/glasses/control", {
                "action": "runtime_status", "_timeout": 5,
            }, timeout=7.0)
            if response.get("ok") and isinstance(response.get("runtime"), dict):
                report["runtime"] = response["runtime"]
            else:
                report["runtimeError"] = response.get("error") or "UNSUPPORTED"
        except httpx.HTTPError:
            report["runtimeError"] = "NO_DEVICE_RECEIPT"
    else:
        report["runtimeError"] = "PHONE_OFFLINE"
    return json.dumps(report, ensure_ascii=False)


@service.tool("direct")
async def glasses_listen_again() -> str:
    """用户似乎还没说完或你需要等用户答复时请求续听。当前回答结束后打开较长的眼镜收音窗口，可不作答。返回值仅表示已安排。"""
    return json.dumps(await post_json("/internal/glasses/listen", {}, timeout=5.0), ensure_ascii=False)


@service.tool("prompt")
async def glasses_speak(text: str, voice_id: str = "") -> str:
    """按佩戴者要求通过眼镜朗读中文。手机使用固定的小爱音色，忽略兼容参数 voice_id。"""
    payload: dict[str, Any] = {"text": text}
    if voice_id.strip():
        payload["voiceId"] = voice_id.strip()
    data = await post_json("/internal/glasses/speak", payload, timeout=45.0)
    return json.dumps(data, ensure_ascii=False)


@service.tool("direct")
async def glasses_ask(question: str, voice_turn: str, options: list[str] | None = None) -> str:
    """向眼镜佩戴者问一个简短问题并等原声回复。只在当前输入提供 voice_turn 时调用，传入该标识。问题由眼镜播出，不要再复述。
    options 按顺序传入每个选项的完整说明。选择方案与确认具体操作分开询问。
    audioSubmitted 仅表示原声已提交到当前对话，不能当作同意。根据实际原声判断回答、改口或拒绝，没收到有效答复时暂停操作。
    """
    if options:
        if any(not choice.strip() for choice in options):
            return json.dumps({"ok": False, "error": "EMPTY_OPTION"})
        question += "".join(f"\n{i}. {choice.strip()}" for i, choice in enumerate(options, 1))
    return json.dumps(await post_json("/internal/glasses/ask", {
        "question": question, "voiceTurn": voice_turn,
    }, timeout=190.0), ensure_ascii=False)


@service.tool("direct")
async def glasses_end_conversation(voice_turn: str) -> str:
    """佩戴者希望结束本次交谈时调用，voice_turn 使用最新眼镜输入给出的标识。结合上下文区分告别与转述。
    停止本轮播报、显示和自动追问，等待下次唤醒。保留主对话、历史和后台任务。成功后安静结束，无需再告别。
    """
    data = await post_json("/internal/glasses/end", {"voiceTurn": voice_turn}, timeout=7.0)
    return json.dumps(data, ensure_ascii=False)
