"""Shared transport for the local device MCP service."""
from __future__ import annotations

import os
from pathlib import Path
from typing import Any

import httpx

DEFAULT_TOKEN_FILE = Path(__file__).resolve().parents[3] / "secrets" / "jarvis.token"


def _headers() -> dict[str, str]:
    token = os.getenv("JARVIS_TOKEN", "").strip()
    if not token:
        path = Path(os.getenv("JARVIS_TOKEN_FILE", str(DEFAULT_TOKEN_FILE)))
        token = path.read_text().strip() if path.is_file() else ""
    return {"Authorization": f"Bearer {token}"}


def _base_url() -> str:
    return f"http://127.0.0.1:{int(os.getenv('JARVIS_PORT', '18768'))}"


async def get_status() -> dict[str, Any]:
    async with httpx.AsyncClient(timeout=6.0) as client:
        response = await client.get(f"{_base_url()}/api/v1/status", headers=_headers())
        response.raise_for_status()
        return response.json()


async def post_json(path: str, payload: dict[str, Any], timeout: float = 15.0) -> dict[str, Any]:
    async with httpx.AsyncClient(timeout=timeout) as client:
        response = await client.post(f"{_base_url()}{path}", headers=_headers(), json=payload)
        # Device failures can carry a structured result even for non-2xx responses.
        return response.json()
