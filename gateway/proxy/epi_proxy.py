"""The way out of a container: a mitmproxy add-on that lets through what the run was granted.

The container names its run with a token in the proxy address. The backend says
which hosts that run may reach, and keeps the audit log. Traffic to a granted
host passes through still encrypted. Only for a host that needs a secret does the
proxy decrypt it, to put the real value where the container wrote a placeholder,
and to take the value out again if the answer repeats it.
"""

import asyncio
import base64
import binascii
import ipaddress
import json
import logging
import os
import socket
import urllib.request
from dataclasses import dataclass, field

from mitmproxy import http
from mitmproxy.net.http import url
from mitmproxy.proxy.server_hooks import ServerConnectionHookData
from mitmproxy.tls import ClientHelloData

BACKEND = os.environ.get("EPI_BACKEND", "http://backend:7700")
# Hosts that may have a private address, such as a company's own package registry.
PRIVATE_HOSTS = frozenset(os.environ.get("EPI_PRIVATE_HOSTS", "").split())
PORTS = (80, 443)

log = logging.getLogger(__name__)


class Denied(Exception):
    pass


@dataclass
class Grant:
    host: str
    run: str
    # What the container writes, and what the service must get.
    secrets: dict[str, str] = field(default_factory=dict)


def post(path: str, message) -> bytes:
    request = urllib.request.Request(
        f"{BACKEND}/internal/proxy/{path}", json.dumps(message).encode(), {"Content-Type": "application/json"}
    )
    with urllib.request.urlopen(request, timeout=10) as answer:
        return answer.read()


def ask_backend(token: str, host: str, port: int) -> dict:
    return json.loads(post("authorize", {"token": token, "host": host, "port": port}))


def token_in(headers: http.Headers) -> str:
    """The password of the proxy address. The user name has no meaning."""
    kind, _, value = headers.get("Proxy-Authorization", "").partition(" ")
    if kind.lower() != "basic":
        return ""
    try:
        return base64.b64decode(value).decode().partition(":")[2]
    except (binascii.Error, UnicodeDecodeError):
        return ""


def replace_all(text: str, values: dict[str, str]) -> str:
    for old, new in values.items():
        text = text.replace(old, new)
    return text


def insert_secrets(header: str, secrets: dict[str, str]) -> str:
    """Also looks inside Basic credentials, which is where git and npm can put a token."""
    kind, _, value = header.partition(" ")
    if kind.lower() == "basic":
        try:
            plain = base64.b64decode(value, validate=True).decode()
        except (binascii.Error, UnicodeDecodeError):
            return header
        return f"{kind} {base64.b64encode(replace_all(plain, secrets).encode()).decode()}"
    return replace_all(header, secrets)


class Scrubber:
    """Replaces values in a stream, also when a value is split over two chunks."""

    def __init__(self, values: dict[str, str]):
        self.values = {old.encode(): new.encode() for old, new in values.items()}
        self.overlap = max(map(len, self.values)) - 1
        self.held = b""

    def __call__(self, chunk: bytes) -> list[bytes]:
        data = self.held + chunk
        for old, new in self.values.items():
            data = data.replace(old, new)
        # The end of the data could be the start of a value. An empty chunk is the end of the stream.
        keep = self._start_of_a_value(data) if chunk else 0
        ready, self.held = data[: len(data) - keep], data[len(data) - keep :]
        return [ready] if ready else []  # an empty piece would end the answer early

    def _start_of_a_value(self, data: bytes) -> int:
        for length in range(min(self.overlap, len(data)), 0, -1):
            if any(value.startswith(data[-length:]) for value in self.values):
                return length
        return 0


class Measurements:
    """Tells the backend how connections went, together and not one by one, because a build opens hundreds."""

    PAUSE = 1  # seconds
    MOST = 1000

    def __init__(self):
        self.collected: list[dict] = []
        self.sending: asyncio.Task | None = None

    def add(self, run: str, host: str, millis: int | None, error: str | None) -> None:
        if len(self.collected) < self.MOST:
            self.collected.append({"run": run, "host": host, "millis": millis, "error": error})
        if self.sending is None or self.sending.done():
            self.sending = asyncio.create_task(self.send())

    async def send(self) -> None:
        while self.collected:
            await asyncio.sleep(self.PAUSE)
            ready, self.collected = self.collected, []
            try:
                await asyncio.to_thread(post, "connections", ready)
            except OSError as e:
                log.warning("Measurements of %d connections are lost: %s", len(ready), e)


class EpiProxy:
    def __init__(self):
        self.measurements = Measurements()
        # The run and host of what is being connected, by the id of the connection to the service.
        self.connecting: dict[str, tuple[str, str]] = {}
        # Whom a container's connection belongs to, also without a tunnel.
        self.runs: dict[str, str] = {}
        # Tunnels that are open, by the id of the container's connection.
        self.tunnels: dict[str, Grant] = {}

    async def authorize(self, headers: http.Headers, host: str, port: int) -> Grant:
        token = token_in(headers)
        if not token:
            raise Denied("this proxy needs the run's token")
        host = host.lower().rstrip(".")
        if port not in PORTS:
            raise Denied(f"port {port} is not allowed")
        try:
            answer = await asyncio.to_thread(ask_backend, token, host, port)
        except OSError as e:
            log.error("The backend did not answer: %s", e)
            raise Denied("the Epi backend is not available") from e
        if not answer["allowed"]:
            raise Denied(answer["reason"])
        return Grant(host, answer["run"], answer["secrets"])

    async def http_connect(self, flow: http.HTTPFlow) -> None:
        try:
            grant = await self.authorize(flow.request.headers, flow.request.host, flow.request.port)
        except Denied as e:
            deny(flow, e)
        else:
            self.tunnels[flow.client_conn.id] = grant
            self.runs[flow.client_conn.id] = grant.run

    def client_disconnected(self, client) -> None:
        self.tunnels.pop(client.id, None)
        self.runs.pop(client.id, None)

    def tls_clienthello(self, data: ClientHelloData) -> None:
        grant = self.tunnels.get(data.context.client.id)
        # A different name here means that the request is not for the granted host. It is
        # then decrypted, and refused below.
        if grant and not grant.secrets and (data.client_hello.sni or "").lower() == grant.host:
            data.ignore_connection = True

    async def server_connect(self, data: ServerConnectionHookData) -> None:
        """A granted name must not lead to this computer's own services or to its private network."""
        host, port = data.server.address
        run = self.runs.get(data.client.id)
        if run:
            self.connecting[data.server.id] = (run, host)
        try:
            found = await asyncio.get_running_loop().getaddrinfo(host, port, type=socket.SOCK_STREAM)
        except OSError:
            data.server.error = f"{host} was not found"
            return
        address = found[0][4][0]
        if host.lower() not in PRIVATE_HOSTS and not ipaddress.ip_address(address).is_global:
            data.server.error = f"{host} has a private address"
            return
        # The checked address, so that a second lookup can't give a different one.
        data.server.address = (address, port)

    def server_connected(self, data: ServerConnectionHookData) -> None:
        self.measure(data, None)

    def server_connect_error(self, data: ServerConnectionHookData) -> None:
        error = data.server.error or ""
        self.measure(data, "not_found" if error.endswith("was not found")
                     else "private_address" if error.endswith("has a private address") else "unreachable")

    def measure(self, data: ServerConnectionHookData, error: str | None) -> None:
        run, host = self.connecting.pop(data.server.id, (None, None))
        if run:
            begin, end = data.server.timestamp_start, data.server.timestamp_tcp_setup
            self.measurements.add(run, host, round((end - begin) * 1000) if begin and end else None, error)

    async def requestheaders(self, flow: http.HTTPFlow) -> None:
        request = flow.request
        grant = self.tunnels.get(flow.client_conn.id)
        try:
            if grant is None:  # plain http, which has no tunnel
                grant = await self.authorize(request.headers, request.host, request.port)
                self.runs[flow.client_conn.id] = grant.run
            named = url.parse_authority(request.host_header or grant.host, check=False)[0]
            if named.lower().rstrip(".") != grant.host:
                raise Denied(f"the request names {named}, but the connection is for {grant.host}")
        except Denied as e:
            deny(flow, e)
            return
        request.headers.pop("Proxy-Authorization", None)
        flow.metadata["epi_secrets"] = {}
        if grant.secrets and request.scheme == "https":
            flow.metadata["epi_secrets"] = grant.secrets
            for name in set(request.headers):
                request.headers.set_all(
                    name, [insert_secrets(value, grant.secrets) for value in request.headers.get_all(name)]
                )
            # A compressed answer could hide the value.
            request.headers["Accept-Encoding"] = "identity"
        request.stream = True

    def responseheaders(self, flow: http.HTTPFlow) -> None:
        response = flow.response
        secrets = flow.metadata.get("epi_secrets")
        response.stream = True
        if not secrets:
            return
        back = {value: placeholder for placeholder, value in secrets.items()}
        for name in set(response.headers):
            response.headers.set_all(name, [replace_all(value, back) for value in response.headers.get_all(name)])
        if flow.request.method != "HEAD" and response.status_code not in (204, 304):
            response.headers.pop("Content-Length", None)  # the placeholder can be longer or shorter
            if flow.request.http_version == "HTTP/1.1":
                response.headers["Transfer-Encoding"] = "chunked"
            response.stream = Scrubber(back)


def deny(flow: http.HTTPFlow, reason: Exception) -> None:
    flow.response = http.Response.make(403, f"Epi: {reason}\n", {"Content-Type": "text/plain"})


addons = [EpiProxy()]
