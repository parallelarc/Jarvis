"""Deterministic local mock server for OpenAI Responses API streaming tests."""

from collections.abc import Iterator
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import threading
from typing import Any


def _sse_payload(model: str) -> bytes:
    part = {"type": "output_text", "text": "Lab ok", "annotations": []}
    item0 = {"id": "msg_001", "type": "message", "status": "in_progress", "role": "assistant", "content": []}
    item1 = item0 | {"status": "completed", "content": [part]}
    usage = {"input_tokens": 4, "input_tokens_details": {"cached_tokens": 0},
             "output_tokens": 2, "output_tokens_details": {"reasoning_tokens": 0}, "total_tokens": 6}
    resp = {"id": "resp_001", "object": "response", "created_at": 1700000000, "status": "in_progress", "error": None,
            "incomplete_details": None, "instructions": None, "model": model, "output": [], "temperature": 1.0,
            "parallel_tool_calls": False, "tool_choice": "none", "tools": [], "top_p": 1.0, "usage": None, "metadata": {}}
    pos = {"item_id": "msg_001", "output_index": 0, "content_index": 0}
    events: list[tuple[str, dict[str, Any]]] = [
        ("response.created", {"response": resp}), ("response.output_item.added", {"output_index": 0, "item": item0}),
        ("response.content_part.added", pos | {"part": part | {"text": ""}}),
        ("response.output_text.delta", pos | {"delta": "Lab ok", "logprobs": []}),
        ("response.output_text.done", pos | {"text": "Lab ok", "logprobs": []}), ("response.output_item.done", {"output_index": 0, "item": item1}),
        ("response.completed", {"response": resp | {"status": "completed", "output": [item1], "usage": usage}}),
    ]
    return "".join(f"event: {t}\ndata: {json.dumps({'type': t, 'sequence_number': i} | d, separators=(',', ':'))}\n\n"
                   for i, (t, d) in enumerate(events)).encode()


@contextmanager
def server(max_body_bytes: int = 65_536) -> Iterator[tuple[str, list[dict[str, Any]]]]:
    received: list[dict[str, Any]] = []
    lock = threading.Lock()

    class _Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, format: str, *args: object) -> None:
            return

        def _send(self, code: int, data: bytes, ctype: str = "application/json; charset=utf-8") -> None:
            self.close_connection = True
            self.send_response(code)
            for k, v in (("Content-Type", ctype), ("Cache-Control", "no-cache"), ("Content-Length", str(len(data))), ("Connection", "close")):
                self.send_header(k, v)
            self.end_headers()
            self.wfile.write(b"" if self.command == "HEAD" else data)

        def send_error(self, code: int, message: str | None = None, explain: str | None = None) -> None:
            self._send(405 if code == 501 else int(code), json.dumps({"error": {"message": message or "error", "type": "invalid_request_error"}}).encode())

        def do_POST(self) -> None:
            if self.path.split("?", 1)[0] != "/v1/responses":
                return self.send_error(404, "not found")
            cls = self.headers.get_all("Content-Length") if "Transfer-Encoding" not in self.headers else None
            n = int(s) if cls and len(cls) == 1 and (s := cls[0].strip()).isascii() and s.isdigit() else -1
            if n > max_body_bytes:
                return self.send_error(413, "body too large")
            try:
                raw = self.rfile.read(n) if n >= 0 else b""
                body = json.loads(raw.decode("utf-8")) if len(raw) == n else None
            except (UnicodeDecodeError, json.JSONDecodeError, RecursionError):
                body = None
            if not isinstance(body, dict):
                return self.send_error(400, "invalid json object body")
            with lock:
                received.append(body)
            if not isinstance(m := body.get("model"), str) or not m or body.get("stream") is not True:
                return self.send_error(400, "non-empty model and stream=true required")
            self._send(200, _sse_payload(m), "text/event-stream; charset=utf-8")

    with ThreadingHTTPServer(("127.0.0.1", 0), _Handler) as httpd:
        httpd.handle_error = lambda *_: None  # type: ignore[method-assign]
        worker = threading.Thread(target=httpd.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
        worker.start()
        try:
            yield f"http://{httpd.server_address[0]}:{httpd.server_address[1]}", received
        finally:
            httpd.shutdown()
            worker.join(timeout=2.0)
