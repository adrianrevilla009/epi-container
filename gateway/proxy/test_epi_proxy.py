"""Run with: docker run --rm -v "$PWD/gateway/proxy:/addon:ro" -w /addon mitmproxy/mitmproxy:12.3.2 python -B -m unittest

The proxy as a whole is tested in tests/end-to-end.sh.
"""

import base64
import unittest
from types import SimpleNamespace
from unittest import mock

from mitmproxy import http

import epi_proxy
from epi_proxy import EpiProxy, Scrubber, insert_secrets, token_in

SECRETS = {"epi-secret-1": "real-1", "epi-secret-2": "real-2"}


def basic(text):
    return "Basic " + base64.b64encode(text.encode()).decode()


class InsertSecrets(unittest.TestCase):
    def test_plain_header(self):
        self.assertEqual(insert_secrets("Bearer epi-secret-2", SECRETS), "Bearer real-2")

    def test_basic_credentials(self):
        self.assertEqual(insert_secrets(basic("me:epi-secret-1"), SECRETS), basic("me:real-1"))

    def test_leaves_broken_credentials_alone(self):
        self.assertEqual(insert_secrets("Basic ???", SECRETS), "Basic ???")


class TokenIn(unittest.TestCase):
    def test_reads_the_password(self):
        self.assertEqual(token_in(http.Headers(proxy_authorization=basic("epi:abc"))), "abc")

    def test_anything_else_is_no_token(self):
        for value in ("", "Bearer abc", "Basic ???", basic("abc")):
            self.assertEqual(token_in(http.Headers(proxy_authorization=value)), "")


class Scrub(unittest.TestCase):
    def test_finds_values_at_every_split(self):
        text = b"areal-1 rereal-2real- real-1"
        for size in range(1, len(text) + 1):
            scrub = Scrubber({"real-1": "P1", "real-2": "P2"})
            pieces = [piece for i in range(0, len(text), size) for piece in scrub(text[i : i + size])]
            pieces += scrub(b"")
            self.assertNotIn(b"", pieces)
            self.assertEqual(b"".join(pieces), b"aP1 reP2real- P1", f"in pieces of {size}")


class Measure(unittest.IsolatedAsyncioTestCase):
    async def test_tells_the_backend_how_connections_went(self):
        proxy = EpiProxy()
        proxy.measurements.PAUSE = 0.2  # long enough for all of them to go together
        proxy.runs["c"] = "run-1"
        client = SimpleNamespace(id="c")

        def server(name, host, error=None, start=None, end=None):
            return SimpleNamespace(client=client, server=SimpleNamespace(
                id=name, address=(host, 443), error=error, timestamp_start=start, timestamp_tcp_setup=end))

        with mock.patch.object(epi_proxy, "post") as post:
            good = server("1", "93.184.215.14", start=10.0, end=10.025)
            await proxy.server_connect(good)
            proxy.server_connected(good)
            private = server("2", "127.0.0.1")
            await proxy.server_connect(private)
            proxy.server_connect_error(private)
            unknown = server("3", "93.184.215.14")
            unknown.client = SimpleNamespace(id="nobody")
            await proxy.server_connect(unknown)
            proxy.server_connected(unknown)
            await proxy.measurements.sending
        post.assert_called_once_with("connections", [
            {"run": "run-1", "host": "93.184.215.14", "millis": 25, "error": None},
            {"run": "run-1", "host": "127.0.0.1", "millis": None, "error": "private_address"},
        ])
        self.assertEqual(proxy.connecting, {})


if __name__ == "__main__":
    unittest.main()
