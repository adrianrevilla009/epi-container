"""Plays the services that a project uses: one that needs a secret, and an AI provider."""

import json
import ssl
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


class Service(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_GET(self):
        # Says whether the real value arrived, and repeats everything it got.
        real = self.headers.get("Authorization") == "Bearer real-service-value"
        self.answer(200, {"real": real, "headers": dict(self.headers)})

    def answer(self, status, body):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("X-Repeated", self.headers.get("Authorization", ""))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *args):
        pass


class Ai(Service):
    def do_POST(self):
        self.rfile.read(int(self.headers.get("Content-Length", 0)))
        real = self.headers.get("X-Api-Key") == "real-ai-key" and "Authorization" not in self.headers
        self.answer(200 if real else 401, {"content": "hello from the AI" if real else "wrong key"})


ai = ThreadingHTTPServer(("", 9000), Ai)
threading.Thread(target=ai.serve_forever, daemon=True).start()

service = ThreadingHTTPServer(("", 443), Service)
context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
context.load_cert_chain("/test/cert.pem", "/test/key.pem")
service.socket = context.wrap_socket(service.socket, server_side=True)
service.serve_forever()
