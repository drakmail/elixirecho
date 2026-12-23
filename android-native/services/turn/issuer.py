"""Issue short-lived coturn credentials. No accounts, no logs, no client data stored.

nginx terminates TLS and limits requests per IP; coturn and nftables limit traffic.
Standard library only, so the server needs nothing beyond python3.
"""

import base64
import hashlib
import hmac
import json
import os
import secrets
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

PATH = "/v1/turn"


def credentials(secret, lifetime, now=None):
    """coturn use-auth-secret scheme: HMAC-SHA1 over "<expiry>:<random id>"."""
    expiry = int(time.time() if now is None else now) + lifetime
    username = f"{expiry}:{secrets.token_hex(8)}"
    mac = hmac.new(secret, username.encode(), hashlib.sha1).digest()
    return username, base64.b64encode(mac).decode()


def answer(host, port, tls_host, secret, lifetime, cache, now=None):
    # "ttl" is how long a client may reuse the answer for new calls. The credential itself
    # outlives it, so a call started from a nearly stale cache still refreshes its allocation.
    username, credential = credentials(secret, lifetime, now)
    return {
        "ttl": cache,
        "iceServers": [
            {"urls": [f"stun:{host}:{port}"]},
            {
                "urls": [
                    f"turn:{host}:{port}?transport=udp",
                    f"turn:{host}:{port}?transport=tcp",
                    # For networks that let only HTTPS out.
                    f"turns:{tls_host}:443?transport=tcp",
                ],
                "username": username,
                "credential": credential,
            },
        ],
    }


def handler(host, port, tls_host, secret, lifetime, cache, paused):
    class Handler(BaseHTTPRequestHandler):
        server_version = "echo-turn"
        sys_version = ""
        timeout = 5

        def reply(self, status, body=b"", **headers):
            self.send_response(status)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            for name, value in headers.items():
                self.send_header(name.replace("_", "-"), value)
            self.end_headers()
            self.wfile.write(body)
            self.close_connection = True

        def do_POST(self):
            # The request body is never read: clients cannot choose a lifetime.
            if self.path != PATH:
                return self.reply(404)
            if paused.exists():
                return self.reply(503, Retry_After="3600")
            body = json.dumps(answer(host, port, tls_host, secret, lifetime, cache)).encode()
            self.reply(200, body, Content_Type="application/json")

        def do_GET(self):
            self.reply(405 if self.path == PATH else 404, Allow="POST")

        def log_message(self, *_):
            pass

    return Handler


def main():
    env = os.environ
    secret = (Path(env["CREDENTIALS_DIRECTORY"]) / "secret").read_text().strip().encode()
    if len(secret) < 32:
        raise SystemExit("TURN secret is missing or too short")
    lifetime, cache = int(env["TURN_LIFETIME"]), int(env["TURN_CACHE"])
    if not 0 < cache < lifetime <= 86400:
        raise SystemExit("Expected 0 < TURN_CACHE < TURN_LIFETIME <= 86400")
    serve = handler(
        env["TURN_HOST"],
        int(env["TURN_PORT"]),
        env["TURNS_HOST"],
        secret,
        lifetime,
        cache,
        Path(env["TURN_PAUSED"]),
    )
    ThreadingHTTPServer(("127.0.0.1", int(env["LISTEN_PORT"])), serve).serve_forever()


if __name__ == "__main__":
    main()
