"""Plays the services that a project uses: one that needs a secret, and an AI provider."""

import json
import re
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
    """Answers like Anthropic's API. Given tools, it first asks to run a command, and then is done."""

    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"{}"
        with open("/tmp/ai-requests", "ab") as requests:
            requests.write(body + b"\n")
        request = json.loads(body)
        if self.headers.get("X-Api-Key") != "real-ai-key" or "Authorization" in self.headers:
            self.answer(401, {"content": "wrong key"})
        elif not request.get("stream"):
            self.answer(200, self.message([{"type": "text", "text": "hello from the AI"}], "end_turn"))
        else:
            self.stream(request)

    def message(self, content, stop_reason):
        usage = {"input_tokens": 1, "output_tokens": 1}
        return {"id": "msg_1", "type": "message", "role": "assistant", "model": "test", "content": content,
                "stop_reason": stop_reason, "stop_sequence": None, "usage": usage}

    def stream(self, request):
        used_a_tool = "tool_result" in json.dumps(request["messages"])
        if "Bash" in [tool.get("name") for tool in request.get("tools", [])] and not used_a_tool:
            block = {"type": "tool_use", "id": "toolu_1", "name": "Bash", "input": {}}
            # The AI only knows the address by its placeholder.
            address = re.search(r"EPI_EMAIL_[0-9a-f]{12}", json.dumps(request["messages"]))
            command = f"cat config.txt; echo made-by-the-ai for {address and address[0]} > feature.txt"
            text = json.dumps({"command": command, "description": "Make the file"})
            # In two pieces, as the real API does.
            deltas = [{"type": "input_json_delta", "partial_json": part} for part in (text[:65], text[65:])]
            stop_reason = "tool_use"
        else:
            block = {"type": "text", "text": ""}
            deltas = [{"type": "text_delta", "text": part} for part in ("The file ", "is there.")]
            stop_reason = "end_turn"
        events = [
            {"type": "message_start", "message": self.message([], None)},
            {"type": "content_block_start", "index": 0, "content_block": block},
            *({"type": "content_block_delta", "index": 0, "delta": delta} for delta in deltas),
            {"type": "content_block_stop", "index": 0},
            {"type": "message_delta", "delta": {"stop_reason": stop_reason, "stop_sequence": None},
             "usage": {"output_tokens": 1}},
            {"type": "message_stop"},
        ]
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Connection", "close")
        self.end_headers()
        for event in events:
            self.wfile.write(f"event: {event['type']}\ndata: {json.dumps(event)}\n\n".encode())
            self.wfile.flush()
        self.close_connection = True


ai = ThreadingHTTPServer(("", 9000), Ai)
threading.Thread(target=ai.serve_forever, daemon=True).start()

service = ThreadingHTTPServer(("", 443), Service)
context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
context.load_cert_chain("/test/cert.pem", "/test/key.pem")
service.socket = context.wrap_socket(service.socket, server_side=True)
service.serve_forever()
