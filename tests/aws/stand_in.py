"""Plays AWS for tests/end-to-end.sh: Lambda MicroVMs, S3, build logs, and what ECS tells a task about itself.

It answers over HTTP as Amazon documents it, and refuses what infra/aws does not allow the backend to do.
Each MicroVM is a Docker container. That shows that Epi does its part with a project unchanged. It can't
show that AWS does its part, above all not that the network of a MicroVM is closed.
"""

import http.client
import io
import json
import re
import socket
import tarfile
import threading
import time
import urllib.parse
import uuid
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from xml.sax.saxutils import escape

PORT = 4566
# The networks of compose.yaml, by the connector that leads into each.
NETWORKS = {"closed-connector": "epi-e2e_closed", "gateway-connector": "epi-e2e_runs"}
TASK_ADDRESS = "10.77.200.10"
# What the policy "Access" in infra/aws/network.yaml allows; render.py writes it.
ALLOWED = set(json.load(open("/task/allowed.json")))

objects, images, logs, machines = {}, {}, {}, {}


class Refused(Exception):
    def __init__(self, status, kind, message):
        super().__init__(message)
        self.status, self.kind = status, kind


def need(*actions):
    for action in actions:
        if action not in ALLOWED:
            print("NOT ALLOWED:", action, flush=True)
            raise Refused(403, "AccessDeniedException", f"not authorized to perform {action}")


class DockerConnection(http.client.HTTPConnection):
    def connect(self):
        self.sock = socket.socket(socket.AF_UNIX)
        self.sock.connect("/var/run/docker.sock")


def docker(method, path, body=None, kind="application/json"):
    connection = DockerConnection("docker")
    data = body if isinstance(body, bytes) or body is None else json.dumps(body).encode()
    connection.request(method, path, data, {"Content-Type": kind})
    answer = connection.getresponse()
    text = answer.read()
    if answer.status >= 400:
        raise RuntimeError(f"{method} {path}: {text[:400]}")
    return text


def build(name, archive, network):
    """Starts from the .zip, as AWS does."""
    try:
        context = io.BytesIO()
        with zipfile.ZipFile(io.BytesIO(archive)) as files, tarfile.open(fileobj=context, mode="w") as tar:
            for item in files.infolist():
                content = files.read(item)
                entry = tarfile.TarInfo(item.filename)
                mode = item.external_attr >> 16
                entry.mode = mode & 0o777
                if mode & 0o170000 == 0o120000:
                    entry.type, entry.linkname, content = tarfile.SYMTYPE, content.decode(), b""
                entry.size = len(content)
                tar.addfile(entry, io.BytesIO(content))
        answer = docker("POST", f"/build?t=epi-aws-test:{name}&networkmode={network}&forcerm=1", context.getvalue(),
                        "application/x-tar").decode()
        logs[name] = "".join(json.loads(line).get("stream", "") for line in answer.splitlines())
        problem = "errorDetail" in answer
        images[name]["state"] = "CREATE_FAILED" if problem else "CREATED"
        if problem:
            logs[name] += answer[-1000:]
    except Exception as e:  # the build runs on its own thread, so the state has to tell
        logs[name] = str(e)
        images[name]["state"] = "CREATE_FAILED"


def state_of(machine):
    if machine["state"] != "TERMINATED":
        try:
            running = json.loads(docker("GET", f"/containers/{machine['container']}/json"))["State"]["Running"]
        except RuntimeError:
            running = False
        if not running or time.time() > machine["ends"]:
            terminate(machine)
    return machine["state"]


def terminate(machine):
    machine["state"] = "TERMINATED"
    try:
        docker("DELETE", f"/containers/{machine['container']}?force=1")
    except RuntimeError:
        pass  # it ended by itself


def run_machine(request):
    for machine in machines.values():
        if machine["token"] == request["clientToken"]:
            return machine
    connectors = request.get("egressNetworkConnectors", [])
    if len(connectors) != 1 or connectors[0] not in NETWORKS:
        raise Refused(400, "ValidationException", "the test expects one connector, or AWS would allow the internet")
    if not 1 <= request["maximumDurationInSeconds"] <= 28800 or "disabled" not in request["logging"]:
        raise Refused(400, "ValidationException", "wrong duration or logging")
    image = images[request["imageIdentifier"].rsplit(":", 1)[1]]
    network = NETWORKS[connectors[0]]
    # The label and name are those that the Docker runner uses, so that the test finds them in the same way.
    run = request["clientToken"][:36]
    container = json.loads(docker("POST", f"/containers/create?name=epi-{run}", {
        "Image": f"epi-aws-test:{image['name']}",
        "Labels": {"dev.epi.run": run},
        "HostConfig": {"NetworkMode": network, "AutoRemove": True, "Memory": image["memory"] * 4 << 20},
    }))["Id"]
    docker("POST", f"/containers/{container}/start")
    details = json.loads(docker("GET", f"/containers/{container}/json"))
    machine = {
        "id": f"microvm-{uuid.uuid4()}", "token": request["clientToken"], "container": container, "state": "RUNNING",
        "image": request["imageIdentifier"], "address": details["NetworkSettings"]["Networks"][network]["IPAddress"],
        "started": time.time(), "ends": time.time() + request["maximumDurationInSeconds"], "tokens": set(),
        "duration": request["maximumDurationInSeconds"],
    }
    machines[machine["id"]] = machine
    return machine


def describe(machine, server):
    return {"microvmId": machine["id"], "state": state_of(machine), "imageArn": machine["image"], "imageVersion": "1",
            "endpoint": f"http://{server}/vm/{machine['id']}", "startedAt": machine["started"],
            "maximumDurationInSeconds": machine["duration"]}


class Aws(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def handle_any(self):
        body = self.read_body()
        path = urllib.parse.unquote(self.path.partition("?")[0])
        query = dict(urllib.parse.parse_qsl(self.path.partition("?")[2]))
        try:
            if path.startswith("/vm/"):
                self.forward(path, body)
            elif path == "/metadata":
                self.answer(200, {"Name": "backend", "Networks": [
                    {"NetworkMode": "awsvpc", "IPv4Addresses": [TASK_ADDRESS]}]})
            elif "AWS4-HMAC-SHA256" not in self.headers.get("Authorization", ""):
                self.answer(403, {"message": "not signed"})
            elif path.startswith("/2025-09-09/"):
                self.microvms(path.split("/")[2:], query, json.loads(body or b"{}"))
            elif self.headers.get("X-Amz-Target", "").startswith("Logs_20140328."):
                self.build_log(json.loads(body))
            else:
                self.files(path, query, body)
        except Refused as e:
            data = json.dumps({"message": str(e)}).encode()
            self.send(e.status, data, {"Content-Type": "application/json", "X-Amzn-ErrorType": e.kind})

    do_GET = do_PUT = do_POST = do_DELETE = handle_any

    def read_body(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if "aws-chunked" not in self.headers.get("Content-Encoding", "") and \
                not self.headers.get("X-Amz-Content-Sha256", "").startswith("STREAMING"):
            return body
        content, rest = b"", body
        while rest:  # SIZE;chunk-signature=...\r\nDATA\r\n
            head, _, rest = rest.partition(b"\r\n")
            size = int(head.split(b";")[0], 16)
            if size == 0:
                break
            content, rest = content + rest[:size], rest[size + 2:]
        return content

    def send(self, status, data=b"", headers=None):
        self.send_response(status)
        for name, value in (headers or {}).items():
            self.send_header(name, value)
        if status != 204:
            self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def answer(self, status, body):
        self.send(status, json.dumps(body).encode(), {"Content-Type": "application/json"})

    # --- the address of a MicroVM

    def forward_socket(self, path):
        """AWS takes the token and port from protocols of its own, and does not pass those on."""
        offered = [each.strip() for each in self.headers.get("Sec-WebSocket-Protocol", "").split(",")]
        given = dict(each.removeprefix("lambda-microvms.").split(".", 1) for each in offered if each.count(".") > 0)
        machine = machines.get(path.split("/")[2])
        self.close_connection = True
        if "lambda-microvms" not in offered or not machine or given.get("authentication") not in machine["tokens"] \
                or given.get("port") != "7070":
            return self.send(403)
        if machine["state"] != "RUNNING":
            return self.send(502)
        inside = socket.create_connection((machine["address"], 7070), timeout=60)
        request = [f"GET /{self.path.split('/', 3)[3]} HTTP/1.1", f"Host: {machine['address']}:7070"]
        request += [f"{name}: {value}" for name, value in self.headers.items()
                    if name.lower() not in ("host", "sec-websocket-protocol")]
        inside.sendall(("\r\n".join(request) + "\r\n\r\n").encode())
        answer = b""
        while b"\r\n\r\n" not in answer:
            data = inside.recv(4096)
            if not data:
                return self.send(502)
            answer += data
        head, rest = answer.split(b"\r\n\r\n", 1)
        if b" 101 " not in head.split(b"\r\n", 1)[0]:
            return self.send(502)
        self.wfile.write(head + b"\r\nSec-WebSocket-Protocol: lambda-microvms\r\n\r\n" + rest)
        self.wfile.flush()
        inside.settimeout(None)

        def pipe(read, write, end):
            try:
                while data := read(65536):
                    write(data)
            except OSError:
                pass
            finally:
                try:
                    end.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass

        back = threading.Thread(target=pipe, args=(inside.recv, self.connection.sendall, self.connection), daemon=True)
        back.start()
        pipe(self.rfile.read1, inside.sendall, inside)
        back.join()
        inside.close()

    def forward(self, path, body):
        if self.headers.get("Upgrade", "").lower() == "websocket":
            return self.forward_socket(path)
        machine = machines.get(path.split("/")[2])
        if not machine or self.headers.get("X-aws-proxy-auth") not in machine["tokens"] \
                or self.headers.get("X-aws-proxy-port") != "7070":
            return self.send(403)
        if machine["state"] != "RUNNING":
            return self.send(502)
        connection = http.client.HTTPConnection(machine["address"], 7070, timeout=60)
        try:
            connection.request(self.command, "/" + self.path.split("/", 3)[3], body)
            answer = connection.getresponse()
            data = answer.read()
        except OSError:
            return self.send(502)
        if machine["state"] != "RUNNING":
            self.close_connection = True  # a pause breaks connections
            return
        self.send(answer.status, data)

    # --- Lambda MicroVMs

    def microvms(self, path, query, request):
        server = self.headers["Host"]
        match self.command, *path:
            case "POST", "microvm-images":
                need("lambda:CreateMicrovmImage", "iam:PassRole", "lambda:PassNetworkConnector")
                name, connectors = request["name"], request.get("egressNetworkConnectors", [])
                if name in images:
                    raise Refused(409, "ConflictException", "exists")
                if not re.fullmatch("epi-[a-zA-Z0-9-_]+", name) or len(connectors) != 1 or connectors[0] not in NETWORKS:
                    raise Refused(400, "ValidationException", "unexpected image")
                images[name] = {"name": name, "state": "CREATING", "memory": request["resources"][0]["minimumMemoryInMiB"]}
                archive = objects[urllib.parse.urlparse(request["codeArtifact"]["uri"]).path[1:]]
                network = NETWORKS[connectors[0]] if connectors[0] == "gateway-connector" else "none"
                threading.Thread(target=build, args=(name, archive, network), daemon=True).start()
                self.answer(201, self.image(name))
            case "GET", "microvm-images", name:
                need("lambda:GetMicrovmImage")
                self.answer(200, self.image(name))
            case "DELETE", "microvm-images", name:
                need("lambda:DeleteMicrovmImage")
                self.image(name)
                del images[name]
                self.answer(200, {"imageIdentifier": name, "state": "DELETING"})
            case "POST", "microvms":
                need("lambda:RunMicrovm", "lambda:PassNetworkConnector")
                self.answer(200, describe(run_machine(request), server))
            case "GET", "microvms":
                need("lambda:ListMicrovms")
                self.answer(200, {"items": [describe(machine, server) for machine in list(machines.values())]})
            case "GET", "microvms", identifier:
                need("lambda:GetMicrovm")
                self.answer(200, describe(self.machine(identifier), server))
            case "DELETE", "microvms", identifier:
                need("lambda:TerminateMicrovm")
                terminate(self.machine(identifier))
                self.answer(200, {})
            case "POST", "microvms", identifier, "suspend":
                need("lambda:SuspendMicrovm")
                machine = self.machine(identifier)
                machine["state"] = "SUSPENDED"
                docker("POST", f"/containers/{machine['container']}/pause")
                self.answer(200, {})
            case "POST", "microvms", identifier, "resume":
                need("lambda:ResumeMicrovm")
                machine = self.machine(identifier)
                docker("POST", f"/containers/{machine['container']}/unpause")
                machine["state"] = "RUNNING"
                self.answer(200, {})
            case "POST", "microvms", identifier, "auth-token":
                need("lambda:CreateMicrovmAuthToken")
                token = str(uuid.uuid4())
                self.machine(identifier)["tokens"].add(token)
                self.answer(200, {"authToken": {"X-aws-proxy-auth": token}})
            case _:
                raise Refused(400, "ValidationException", f"unknown request {self.command} {path}")

    def image(self, name):
        if name not in images:
            raise Refused(404, "ResourceNotFoundException", "no such image")
        return {"imageArn": f"arn:aws:lambda:us-east-1:123456789012:microvm-image:{name}", "name": name,
                "state": images[name]["state"], "createdAt": 0, "imageVersion": "1", "baseImageArn": "base",
                "buildRoleArn": "role", "codeArtifact": {"uri": "s3://"}}

    def machine(self, identifier):
        if identifier not in machines:
            raise Refused(404, "ResourceNotFoundException", "no such MicroVM")
        return machines[identifier]

    # --- CloudWatch Logs

    def build_log(self, request):
        need("logs:FilterLogEvents")
        lines = logs.get(request["logGroupName"].rsplit("/", 1)[1], "").splitlines()
        body = {"events": [{"message": line, "timestamp": 0} for line in lines]}
        self.send(200, json.dumps(body).encode(), {"Content-Type": "application/x-amz-json-1.1"})

    # --- S3

    def files(self, path, query, body):
        key = path[1:].partition("/")[2]
        xml = {"Content-Type": "application/xml"}
        if self.command == "GET" and not key:
            need("s3:ListBucket")
            found = [name for name in sorted(objects) if name.startswith(query.get("prefix", ""))]
            contents = "".join(f"<Contents><Key>{escape(name)}</Key><Size>1</Size></Contents>" for name in found)
            text = f"<ListBucketResult><IsTruncated>false</IsTruncated>{contents}</ListBucketResult>"
            self.send(200, text.encode(), xml)
        elif self.command == "GET":
            need("s3:GetObject")
            if key in objects:
                self.send(200, objects[key], {"ETag": '"1"'})
            else:
                self.send(404, b"<Error><Code>NoSuchKey</Code><Message>no such key</Message></Error>", xml)
        elif self.command == "PUT":
            need("s3:PutObject")
            objects[key] = body
            self.send(200, b"", {"ETag": '"1"'})
        else:
            need("s3:DeleteObject")
            objects.pop(key, None)
            self.send(204)

    def log_message(self, *args):
        pass


ThreadingHTTPServer(("", PORT), Aws).serve_forever()
