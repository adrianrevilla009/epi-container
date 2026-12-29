"""A git server with private projects, for the tests. For triggers it also plays GitHub: an owner, issues and pull requests."""

import base64
import json
import os
import ssl
import subprocess
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

API = "/api/v3/repos/you/demo/"
TOKEN = "Basic " + base64.b64encode(b"x-access-token:real-git-token").decode()


class Git(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path.startswith(API):
            return self.api(self.path.removeprefix(API).partition("?")[0])
        if self.headers.get("Authorization") != TOKEN:
            self.send_response(401)
            self.send_header("WWW-Authenticate", "Basic")
            self.end_headers()
            return
        path, _, query = self.path.partition("?")
        environment = {
            "PATH": os.environ["PATH"],
            "GIT_PROJECT_ROOT": "/tmp/git",
            "GIT_HTTP_EXPORT_ALL": "1",
            "REMOTE_USER": "epi",  # git lets only known users push
            "REQUEST_METHOD": self.command,
            "PATH_INFO": path,
            "QUERY_STRING": query,
            "CONTENT_TYPE": self.headers.get("Content-Type", ""),
            "CONTENT_LENGTH": self.headers.get("Content-Length", ""),
            "HTTP_CONTENT_ENCODING": self.headers.get("Content-Encoding", ""),
            "HTTP_GIT_PROTOCOL": self.headers.get("Git-Protocol", ""),
        }
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        answer = subprocess.run(["git", "http-backend"], env=environment, input=body, stdout=subprocess.PIPE).stdout
        head, _, content = answer.partition(b"\r\n\r\n")
        headers = dict(line.split(": ", 1) for line in head.decode().split("\r\n"))
        self.send_response(int(headers.pop("Status", "200").split()[0]))
        for name, value in headers.items():
            self.send_header(name, value)
        self.end_headers()
        self.wfile.write(content)

    do_POST = do_GET

    def api(self, path):
        """The test writes what there is into /tmp/issues and /tmp/pulls."""
        allowed = self.headers.get("Authorization") == "Bearer real-git-token"
        content = b"{}"
        if allowed:
            kind, _, number = path.partition("/")
            with open(f"/tmp/{kind}") as file:
                items = json.load(file)
            content = json.dumps(next(item for item in items if str(item["number"]) == number) if number else items).encode()
        self.send_response(200 if allowed else 404)
        self.send_header("Content-Length", str(len(content)))
        self.end_headers()
        self.wfile.write(content)

    def log_message(self, *args):
        pass


# The project belongs to whoever runs the test, which git accepts only if it is told to.
subprocess.run(["git", "config", "--global", "safe.directory", "*"], check=True)
for project in ("demo", "config"):
    if os.path.isdir(f"/test/{project}"):
        subprocess.run(["git", "clone", "-q", "--bare", f"/test/{project}", f"/tmp/git/{project}.git"], check=True)
os.symlink(".", "/tmp/git/you")  # so that the projects have an owner too
for kind in ("issues", "pulls"):
    with open(f"/tmp/{kind}", "w") as file:
        file.write("[]")
server = ThreadingHTTPServer(("", 443), Git)
context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
context.load_cert_chain("/test/cert.pem", "/test/key.pem")
server.socket = context.wrap_socket(server.socket, server_side=True)
server.serve_forever()
