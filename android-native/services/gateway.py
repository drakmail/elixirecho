"""Stateless Web Push delivery. No chat labels, Nostr events or durable tokens."""

import asyncio
import hashlib
import json
import os
import secrets
import time
from collections import OrderedDict
from contextlib import asynccontextmanager

import aiohttp
import http_ece
import tink
from aiohttp import web
from common import (
    DELIVERY,
    ENDPOINT,
    LEASE,
    canonical,
    decode,
    decryptor,
    encode,
    open_box,
    require,
    seconds,
)
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives import serialization as ser
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature


def authorization(key, contact):
    header = encode(canonical(dict(typ="JWT", alg="ES256")))
    payload = encode(
        canonical(dict(aud="https://fcm.googleapis.com", sub=contact, exp=seconds() + 3600))
    )
    unsigned = f"{header}.{payload}"
    sig = key.sign(unsigned.encode(), ec.ECDSA(hashes.SHA256()))
    r, s = decode_dss_signature(sig)
    raw = encode(r.to_bytes(32, "big") + s.to_bytes(32, "big"))
    pub = encode(
        key.public_key().public_bytes(ser.Encoding.X962, ser.PublicFormat.UncompressedPoint)
    )
    return f"vapid t={unsigned}.{raw}, k={pub}"


def encrypted_signal(subscription):
    key = ec.generate_private_key(ec.SECP256R1())
    return http_ece.encrypt(
        b"echo:v1",
        private_key=key,
        dh=decode(subscription["p256dh"]),
        auth_secret=decode(subscription["auth"]),
        version="aes128gcm",
    )


class SubscriptionGone(Exception):
    """The push service rejected this subscription permanently."""


class Gateway:
    def __init__(self, keys, deliver, jitter=10, capacity=10000):
        require(keys["role"] == "gateway" and 0 <= jitter <= 10)
        self.private = decryptor(keys)
        self.identifier = keys["public"]["id"]
        self.deliver = deliver
        self.jitter = jitter
        self.capacity = capacity
        self.pending = {}
        self.cooldown = {}
        self.gone = OrderedDict()
        self.salt = os.urandom(32)
        self.last_cleanup = 0
        self.stats = {"sent": 0, "failed": 0, "combined": 0}

    def accept(self, value):
        require(isinstance(value, dict) and set(value) == {"box"})
        require(isinstance(value["box"], str) and len(value["box"]) <= 8192)
        # Remember a rejected encrypted grant briefly. A new grant, even
        # for the same phone, remains independent. Never persist an endpoint
        # or reveal the FCM status to the Watcher.
        grant = hashlib.blake2s(value["box"].encode(), key=self.salt).digest()
        now = time.monotonic()
        if self.gone.get(grant, 0) > now:
            self.stats["combined"] += 1
            return
        sub = open_box(self.private, value["box"], DELIVERY)
        require(set(sub) == {"endpoint", "auth", "p256dh", "gateway", "expires"})
        require(
            sub["gateway"] == self.identifier
            and seconds() < sub["expires"] <= seconds() + LEASE + 600
        )
        require(ENDPOINT.fullmatch(sub["endpoint"]) and len(decode(sub["auth"])) == 16)
        pub = decode(sub["p256dh"])
        require(len(pub) == 65 and pub[0] == 4)
        ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), pub)
        key = hashlib.blake2s(sub["endpoint"].encode(), key=self.salt).digest()
        if now - self.last_cleanup >= 15:
            self.cooldown = {k: v for k, v in self.cooldown.items() if v > now}
            self.gone = OrderedDict((k, v) for k, v in self.gone.items() if v > now)
            self.last_cleanup = now
        if key in self.pending or self.cooldown.get(key, 0) > now:
            self.stats["combined"] += 1
            return
        if len(self.pending) + len(self.cooldown) >= self.capacity:
            raise web.HTTPTooManyRequests()
        # One random deadline per subscription per burst. New events never
        # postpone the first wake-up. Do not keep this queue on disk.
        delay = secrets.randbelow(self.jitter * 1000 + 1) / 1000
        self.pending[key] = asyncio.create_task(self._send(key, grant, delay, sub))

    async def _send(self, key, grant, delay, sub):
        try:
            await asyncio.sleep(delay)
            if sub["expires"] > seconds():
                success = await self.deliver(sub)
                self.stats["sent" if success else "failed"] += 1
        except SubscriptionGone:
            self.stats["failed"] += 1
            lifetime = min(600, sub["expires"] - seconds())
            if lifetime > 0:
                self.gone[grant] = time.monotonic() + lifetime
                if len(self.gone) > self.capacity:
                    self.gone.popitem(last=False)
        except Exception:
            self.stats["failed"] += 1
        finally:
            self.pending.pop(key, None)
            self.cooldown[key] = time.monotonic() + 12

    async def drain(self):
        if self.pending:
            await asyncio.gather(*list(self.pending.values()), return_exceptions=True)


@asynccontextmanager
async def delivery(keys, contact, jitter, *, report_status=None):
    require(contact.startswith(("mailto:", "https://")))
    sign = ser.load_der_private_key(decode(keys["sign"]), password=None)

    async def send(sub):
        headers = {
            "Authorization": authorization(sign, contact),
            "TTL": "90",
            "Urgency": "high",
            "Content-Encoding": "aes128gcm",
            "Content-Type": "application/octet-stream",
        }
        async with session.post(
            sub["endpoint"], headers=headers, data=encrypted_signal(sub), allow_redirects=False
        ) as r:
            if report_status is not None:
                report_status(r.status)
            if r.status in (404, 410):
                raise SubscriptionGone
            return r.status in (200, 201, 202)

    async with aiohttp.ClientSession(
        timeout=aiohttp.ClientTimeout(total=20), cookie_jar=aiohttp.DummyCookieJar()
    ) as session:
        service = Gateway(keys, send, jitter)
        try:
            yield service
        finally:
            await service.drain()


def make_server(keys, contact, jitter, *, report_status=None):
    app = web.Application(client_max_size=8192)
    service = None

    async def setup(_):
        nonlocal service
        async with delivery(keys, contact, jitter, report_status=report_status) as service:
            yield

    async def submit(request):
        try:
            require(request.content_type == "application/json")
            service.accept(json.loads(await request.read()))
        except (TypeError, ValueError, KeyError, RecursionError, tink.TinkError):
            raise web.HTTPBadRequest() from None
        return web.Response(status=202)

    app.cleanup_ctx.append(setup)
    app.router.add_post("/v1/push", submit)
    return app
