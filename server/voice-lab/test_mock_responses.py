"""Isolated local end-to-end tests for mock_responses."""

from contextlib import redirect_stderr, redirect_stdout
import io
import json
import socket
import unittest
from urllib.error import HTTPError
from urllib.request import ProxyHandler, Request, build_opener

from mock_responses import server

_OPENER = build_opener(ProxyHandler({}))
_EVENTS = ["response.created", "response.output_item.added", "response.content_part.added",
           "response.output_text.delta", "response.output_text.done", "response.output_item.done", "response.completed"]


def _req(url: str, data: bytes | None = None, method: str = "POST") -> tuple[int, str, bytes]:
    try:
        with _OPENER.open(Request(url, data=data, method=method, headers={"Content-Type": "application/json"}), timeout=2) as r:
            return r.status, r.headers.get("Content-Type", ""), r.read()
    except HTTPError as e:
        try:
            return e.code, e.headers.get("Content-Type", ""), e.read()
        finally:
            e.close()


class MockResponsesTests(unittest.TestCase):
    def test_local_cli_stream_shapes_and_determinism(self) -> None:
        out, err, req_body = io.StringIO(), io.StringIO(), {"model": "gpt-4.1-nano", "input": "hi", "stream": True}
        with redirect_stdout(out), redirect_stderr(err), server() as (base_url, received):
            self.assertRegex(base_url, r"^http://127\.0\.0\.1:[1-9]\d*$")
            c1, ct1, sse1 = _req(f"{base_url}/v1/responses", json.dumps(req_body).encode())
            c2, _, sse2 = _req(f"{base_url}/v1/responses", json.dumps(req_body).encode())
        self.assertEqual((c1, c2, ct1.startswith("text/event-stream"), sse1), (200, 200, True, sse2))
        self.assertEqual((received, out.getvalue(), err.getvalue()), ([req_body, req_body], "", ""))
        self.assertRaises(OSError, socket.create_connection, ("127.0.0.1", int(base_url.rsplit(":", 1)[1])), 0.2)
        frames = [(e[7:], json.loads(d[6:])) for b in filter(None, sse1.decode().split("\n\n")) for e, d in [b.split("\n")]]
        self.assertEqual([(n, d["type"], d["sequence_number"]) for n, d in frames], [(e, e, i) for i, e in enumerate(_EVENTS)])
        r0, r1 = frames[0][1]["response"], frames[-1][1]["response"]
        self.assertEqual((r0["model"], r0["status"], r0["tools"], r1["model"], r1["status"], r1["tools"], r1["tool_choice"]),
                         ("gpt-4.1-nano", "in_progress", [], "gpt-4.1-nano", "completed", [], "none"))
        cli_out = "".join(d["delta"] for name, d in frames if name == "response.output_text.delta")
        self.assertEqual((r1["parallel_tool_calls"], frames[1][1]["item"]["status"], frames[2][1]["part"]["text"], frames[4][1]["text"],
                          frames[5][1]["item"]["status"], r1["output"][0]["type"], r1["output"][0]["content"][0]["text"], cli_out),
                         (False, "in_progress", "", "Lab ok", "completed", "message", "Lab ok", "Lab ok"))

    def test_bounds_errors_and_no_logging(self) -> None:
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err), server(max_body_bytes=64) as (base_url, received):
            cases = [("/v1/responses", b'{"p":"' + b"x" * 70 + b'"}', "POST", 413), ("/x", b"{}", "POST", 404),
                     ("/v1/responses", None, "GET", 405), ("/v1/responses", b"{", "POST", 400), ("/v1/responses", b"[]", "POST", 400),
                     ("/v1/responses", b'{"model":"m","stream":false}', "POST", 400), ("/v1/responses", b'{"model":"","stream":true}', "POST", 400)]
            self.assertEqual([_req(f"{base_url}{p}", b, m)[0] for p, b, m, _ in cases], [c for *_, c in cases])
        self.assertEqual((len(received), out.getvalue(), err.getvalue()), (2, "", ""))


if __name__ == "__main__":
    unittest.main()
