"""Run with: docker run --rm -v "$PWD/gateway/proxy:/addon:ro" -w /addon mitmproxy/mitmproxy:12.3.2 python -B -m unittest

The proxy as a whole is tested in tests/end-to-end.sh.
"""

import base64
import unittest

from mitmproxy import http

from epi_proxy import Scrubber, insert_secrets, token_in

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


if __name__ == "__main__":
    unittest.main()
