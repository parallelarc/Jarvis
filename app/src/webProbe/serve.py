"""Serve only the bundled calibration page and anonymous viewport measurements on loopback."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import re
import secrets
import time

PAGE = Path(__file__).with_name("assets").joinpath("lens.html").read_bytes()
ROOT = "/" + secrets.token_hex(12) + "/"


class TestPage(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        path = self.path.partition("?")[0]
        if path == ROOT:
            print(time.strftime("%T"), "page requested", flush=True)
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Security-Policy", "default-src 'none'; connect-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; frame-ancestors 'none'")
            self.send_header("Referrer-Policy", "no-referrer")
            self.send_header("Content-Length", str(len(PAGE)))
            self.end_headers()
            self.wfile.write(PAGE)
        elif re.fullmatch(ROOT + r"frame/(?:[0-9]{1,5}-){7}[01]", path):
            print(time.strftime("%T"), "frame css/pixels/scale/screen/page", path.split("/")[-1], flush=True)
            self.send_response(204)
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
        else:
            self.send_error(404)


if __name__ == "__main__":
    with ThreadingHTTPServer(("127.0.0.1", 0), TestPage) as server:
        print(server.server_port, ROOT, flush=True)
        server.serve_forever()
