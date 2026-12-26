"""Match device receipts to their originating glasses recording within one Codex turn."""
from __future__ import annotations

import json
from pathlib import Path
import re


def _receipts(value, depth=0):
    """Codex can wrap an MCP result in multiple text envelopes. Ignore binary and failed branches."""
    if depth > 5 or not isinstance(value, dict) or value.get("isError") or value.get("is_error"):
        return
    if "ok" in value:
        yield value
        return
    blocks = value.get("content")
    if isinstance(blocks, list):
        for block in blocks:
            if not isinstance(block, dict) or block.get("type") != "text":
                continue
            text = block.get("text")
            if not isinstance(text, str) or not text.lstrip().startswith("{"):
                continue
            try:
                decoded = json.loads(text)
            except (ValueError, RecursionError):
                continue
            yield from _receipts(decoded, depth + 1)
    # Some clients provide only a structured copy, others provide both.
    structured = value.get("structuredContent")
    if isinstance(structured, dict):
        yield from _receipts(structured, depth + 1)


def _recording(item):
    if item.get("type") != "userMessage":
        return None
    content = item.get("content") or []
    audio = next((block for block in content if block.get("type") == "localAudio"), None)
    if audio is None:
        return None
    stem = Path(str(audio.get("path") or "")).stem
    start = item.get("startedAtMs")
    if not isinstance(start, int):
        # Older voice messages have no item timestamp. Only use timing to rule out
        # a later utterance that had not started when the tool was invoked.
        for block in content:
            text = block.get("text")
            if isinstance(text, str) and "[系统语音直通" in text:
                match = re.search(r'"speechStartMs":\s*(\d{13})\b', text)
                if match:
                    start = int(match[1])
                    break
    return stem, start


def history_segments(turns):
    """One Codex turn may contain several recordings and late tool completions."""
    for turn in turns:
        groups = [[]]
        starts = [None]
        owners = {}
        for item in turn.get("items") or []:
            voice = _recording(item)
            if voice is not None:
                if groups[-1]:
                    groups.append([])
                    starts.append(None)
                stem, starts[-1] = voice
                owners[stem] = len(groups) - 1
            target = len(groups) - 1
            if item.get("type") == "mcpToolCall" and item.get("server") == "jarvis_glasses":
                receipts = [] if item.get("error") or item.get("status") == "failed" else list(_receipts(item.get("result")))
                item = {**item, "_receipts": receipts}
                owner = next((d["voiceTurn"] for d in receipts if d.get("voiceTurn")), None)
                if isinstance(owner, str) and re.fullmatch(r"[a-zA-Z0-9_-]{1,40}", owner):
                    target = owners.get("utt_id_" + owner.encode().hex(), target)
                elif type(item.get("startedAtMs")) is int and item["startedAtMs"] > 0:
                    while target and type(starts[target]) is int and item["startedAtMs"] < starts[target]:
                        target -= 1
            groups[target].append(item)
        for index, items in enumerate(groups):
            yield {**turn, "items": items, "hasVoiceReply": index < len(groups) - 1}
