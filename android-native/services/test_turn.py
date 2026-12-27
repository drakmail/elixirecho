"""Offline tests of the TURN credential issuer, traffic guard and release check."""

import base64
import hashlib
import hmac
import http.client
import json
import subprocess
import sys
import tempfile
import threading
import unittest
from http.server import ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent / "turn"))
import guard
import issuer

SECRET = b"s" * 64
TOOL = Path(__file__).resolve().parents[1] / "tools/check-turn-endpoint"


class IssuerTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.paused = Path(folder.name) / "paused"
        serve = issuer.handler(
            "turn.test", 3478, "turns.test", SECRET, 21600, 600, self.paused
        )
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), serve)
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def request(self, method="POST", path="/v1/turn", body=None):
        connection = http.client.HTTPConnection(*self.server.server_address, timeout=5)
        self.addCleanup(connection.close)
        connection.request(method, path, body)
        response = connection.getresponse()
        return response, response.read()

    def test_credential_matches_the_coturn_scheme_and_outlives_the_cache(self):
        data = issuer.answer("turn.test", 3478, "turns.test", SECRET, 21600, 600, now=1000)
        turn = data["iceServers"][1]
        self.assertEqual(600, data["ttl"])
        self.assertEqual("22600", turn["username"].split(":")[0])
        mac = hmac.new(SECRET, turn["username"].encode(), hashlib.sha1).digest()
        self.assertEqual(base64.b64encode(mac).decode(), turn["credential"])

    def test_the_same_credential_works_over_udp_tcp_and_tls(self):
        stun, turn = json.loads(self.request()[1])["iceServers"]
        self.assertEqual({"urls": ["stun:turn.test:3478"]}, stun)
        self.assertEqual(
            [
                "turn:turn.test:3478?transport=udp",
                "turn:turn.test:3478?transport=tcp",
                "turns:turns.test:443?transport=tcp",
            ],
            turn["urls"],
        )

    def test_client_cannot_choose_a_lifetime_and_ids_are_not_reused(self):
        first = json.loads(self.request(body='{"ttl":86400}')[1])
        second = json.loads(self.request()[1])
        self.assertEqual(600, first["ttl"])
        self.assertNotEqual(first["iceServers"][1]["username"], second["iceServers"][1]["username"])

    def test_other_requests_are_rejected(self):
        self.assertEqual(404, self.request(path="/")[0].status)
        self.assertEqual(405, self.request("GET")[0].status)

    def test_nothing_is_issued_while_the_budget_is_spent(self):
        self.paused.touch()
        response, body = self.request()
        self.assertEqual((503, b""), (response.status, body))


class GuardTest(unittest.TestCase):
    def test_counts_across_runs_reboots_and_months(self):
        state = guard.account({}, "2026-12", "a", 100)
        self.assertEqual(100, state["used"])
        state = guard.account(state, "2026-12", "a", 150)
        self.assertEqual(150, state["used"])
        state = guard.account(state, "2026-12", "b", 30)
        self.assertEqual(180, state["used"])
        state = guard.account(state, "2027-01", "b", 40)
        self.assertEqual(10, state["used"])

    def test_pauses_at_the_budget_and_resumes_after_it(self):
        with tempfile.TemporaryDirectory() as folder:
            paused, calls = Path(folder) / "paused", []
            guard.apply(99, 100, paused, calls.append)
            self.assertEqual((False, []), (paused.exists(), calls))
            guard.apply(100, 100, paused, calls.append)
            self.assertEqual((True, ["stop"]), (paused.exists(), calls))
            guard.apply(1, 100, paused, calls.append)
            self.assertEqual((False, ["stop", "start"]), (paused.exists(), calls))


class ReleaseTest(unittest.TestCase):
    def check(self, address, *options):
        command = [sys.executable, str(TOOL), *options]
        return subprocess.run(command, input=address, text=True, capture_output=True).returncode

    def test_a_release_needs_a_public_https_address(self):
        for good in ("https://turn.aiomi.cloud/v1/turn", "https://turn.aiomi.cloud:8443/v1/turn\n"):
            self.assertEqual(self.check(good), 0, good)
        for bad in (
            "",
            "\n",
            " ",
            "none",
            "https://",
            "https://turn.aiomi.cloud",
            "http://turn.aiomi.cloud/v1/turn",
            "https://turn.aiomi.cloud/v1/turn ",
            "https://turn.aiomi.cloud/v1/turn\nhttps://turn.aiomi.cloud/v1/turn",
            "https://turn.aiomi.cloud:0/v1/turn",
            "https://turn.aiomi.cloud:65536/v1/turn",
            "https://user@turn.aiomi.cloud/v1/turn",
            "https://turn.aiomi.cloud/v1/turn?ttl=1",
            "https://turn.aiomi.cloud/v1/turn#x",
            "https://turn.aiomi.cloud/" + "a" * 512,
            "https://turn/v1/turn",
            "https://127.0.0.1/v1/turn",
            "https://localhost/v1/turn",
            "https://turn.example.org/v1/turn",
            f"https://{'a' * 56}.onion/v1/turn",
        ):
            self.assertEqual(self.check(bad), 1, bad)

    def test_a_release_without_turn_needs_an_option(self):
        self.assertEqual(self.check("", "--without-turn"), 0)
        self.assertEqual(self.check("https://turn.aiomi.cloud/v1/turn", "--without-turn"), 1)


if __name__ == "__main__":
    unittest.main()
