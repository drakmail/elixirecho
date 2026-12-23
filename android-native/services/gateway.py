"""One local Web Push gateway. It never receives chat labels or messages."""

import asyncio
import hashlib
import json
import os
import random
import secrets
import time
from collections import Counter, OrderedDict
from contextlib import asynccontextmanager

import aiohttp
import http_ece
import tink
from aiohttp import web
from common import (
    CODE,
    DELIVERY,
    ENDPOINT,
    LEASE,
    decode,
    decryptor,
    digest,
    encode,
    open_box,
    require,
    seconds,
)
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives import serialization as ser
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature
from limits import Bucket, Busy, Rate, retry_after

SIGNAL = b"echo:v2"
SIGNAL_SIZE = 64  # Google must not tell a confirmation from a wake-up by its size.
GAP = 12
# One phone. All its chats share these limits, whatever the Watchers send.
WAKE = Rate(10, 120)
CONFIRM = Rate(32, 900)
ATTEMPTS = 3
SETTLE = 6  # FCM may refuse a new address for a few seconds after registration
MAX_POSTS = 32  # parallel requests to FCM
THROTTLED = 5  # consecutive refusals before everything waits


def authorization(key, contact):
    header = encode(b'{"typ":"JWT","alg":"ES256"}')
    claims = dict(aud="https://fcm.googleapis.com", exp=seconds() + 3600, sub=contact)
    unsigned = header + "." + encode(json.dumps(claims, separators=(",", ":")).encode())
    sig = key.sign(unsigned.encode(), ec.ECDSA(hashes.SHA256()))
    r, s = decode_dss_signature(sig)
    raw = encode(r.to_bytes(32, "big") + s.to_bytes(32, "big"))
    pub = encode(
        key.public_key().public_bytes(ser.Encoding.X962, ser.PublicFormat.UncompressedPoint)
    )
    return f"vapid t={unsigned}.{raw}, k={pub}"


def encrypted_signal(subscription, code=None):
    text = SIGNAL if code is None else SIGNAL + b":" + code.encode()
    return http_ece.encrypt(
        text.ljust(SIGNAL_SIZE),
        private_key=ec.generate_private_key(ec.SECP256R1()),
        dh=decode(subscription["p256dh"]),
        auth_secret=decode(subscription["auth"]),
        version="aes128gcm",
    )


class SubscriptionGone(Exception):
    """The push service rejected this subscription permanently."""


class Phone:
    """Recent activity of one endpoint. Known only by a keyed hash, in memory."""

    __slots__ = ("wake", "confirm", "free", "task")

    def __init__(self):
        self.wake = self.confirm = self.free = 0
        self.task = None

    def idle(self, now):
        return self.task is None and max(self.wake, self.confirm, self.free) <= now


class Gateway:
    def __init__(self, keys, deliver, jitter=2, capacity=10000):
        require(keys["role"] == "gateway" and 0 <= jitter <= 10)
        self.private = decryptor(keys)
        self.identifier = keys["public"]["id"]
        self.deliver = deliver
        self.jitter = jitter
        self.capacity = capacity  # for each Watcher
        self.phones = {}
        self.owners = {}
        self.used = Counter()
        self.tasks = set()
        self.gone = OrderedDict()
        self.salt = os.urandom(32)
        self.last_cleanup = 0
        self.throttled = 0
        self.pause = 0
        self.posts = asyncio.Semaphore(MAX_POSTS)
        self.stats = {"sent": 0, "failed": 0, "combined": 0, "limited": 0}

    def hash(self, text):
        return hashlib.blake2s(text.encode(), key=self.salt).digest()

    def cleanup(self, now):
        self.last_cleanup = now
        for key in [k for k, phone in self.phones.items() if phone.idle(now)]:
            del self.phones[key]
            self.used[self.owners.pop(key)] -= 1
        self.gone = OrderedDict((k, v) for k, v in self.gone.items() if v > now)

    def phone(self, key, watcher, now):
        phone = self.phones.get(key)
        if phone:
            return phone
        # Look for expired entries before refusing, but not on every request.
        if self.used[watcher] >= self.capacity and now - self.last_cleanup >= 1:
            self.cleanup(now)
        if self.used[watcher] >= self.capacity:
            raise Busy(15)
        phone = self.phones[key] = Phone()
        self.owners[key] = watcher
        self.used[watcher] += 1
        return phone

    def accept(self, value, watcher=""):
        require(isinstance(value, dict) and set(value) in ({"box"}, {"box", "code"}))
        require(isinstance(value["box"], str) and len(value["box"]) <= 8192)
        code = value.get("code")
        require("code" not in value or (isinstance(code, str) and CODE.fullmatch(code)))
        # Remember a rejected encrypted grant briefly. A new grant, even
        # for the same phone, remains independent. Never persist an endpoint
        # or reveal the FCM status to the Watcher. A confirmation is always
        # tried: it has its own limits, and the address may be only too new.
        grant = self.hash(value["box"])
        now = time.monotonic()
        if code is None and self.gone.get(grant, 0) > now:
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
        if now - self.last_cleanup >= 15:
            self.cleanup(now)
        phone = self.phone(self.hash(sub["endpoint"]), watcher, now)
        delay = secrets.randbelow(self.jitter * 1000 + 1) / 1000
        if code is not None:
            # A limit is not reported. The phone asks again later.
            if CONFIRM.ready(phone.confirm, now) > now:
                self.stats["limited"] += 1
                return
            phone.confirm = CONFIRM.spend(phone.confirm, now)
            self.start(self._send(grant, delay, sub, code))
            return
        if phone.task:
            self.stats["combined"] += 1
            return
        # One pending signal per phone. A signal over the limit is late, not
        # lost: the notification is the same for every message.
        delay += max(WAKE.ready(phone.wake, now), phone.free) - now
        phone.task = self.start(self._wake(phone, grant, delay, sub))

    def start(self, work):
        task = asyncio.create_task(work)
        self.tasks.add(task)
        task.add_done_callback(self.tasks.discard)
        return task

    async def _wake(self, phone, grant, delay, sub):
        try:
            await self._send(grant, delay, sub, None, phone)
        finally:
            phone.free = time.monotonic() + GAP
            phone.task = None

    async def _send(self, grant, delay, sub, code, phone=None):
        for attempt in range(ATTEMPTS):
            await asyncio.sleep(delay)
            while (wait := self.pause - time.monotonic()) > 0:
                await asyncio.sleep(wait + random.uniform(0, 5))
            try:
                async with self.posts:
                    if sub["expires"] <= seconds():
                        return
                    if phone and not attempt:
                        phone.wake = WAKE.spend(phone.wake, time.monotonic())
                    success = await self.deliver(sub, code)
                self.throttled = 0
                self.stats["sent" if success else "failed"] += 1
                return
            except SubscriptionGone:
                self.throttled = 0
                if code is not None:
                    if attempt:
                        break
                    delay = random.uniform(SETTLE, 2 * SETTLE)
                    continue
                self.stats["failed"] += 1
                lifetime = min(600, sub["expires"] - seconds())
                if lifetime > 0:
                    self.gone[grant] = time.monotonic() + lifetime
                    if len(self.gone) > self.capacity:
                        self.gone.popitem(last=False)
                return
            except Busy as busy:
                self.throttled += 1
                if self.throttled >= THROTTLED:
                    self.pause = time.monotonic() + busy.after
                if code is not None and busy.after > 60:
                    break  # by then the phone will have asked again
                delay = busy.after * 2**attempt + random.uniform(0, 5)
            except Exception:
                break
        self.stats["failed"] += 1

    async def drain(self):
        while self.tasks:
            # Finished tasks may still be listed, and waiting for them does not
            # let the event loop run their callbacks.
            batch = list(self.tasks)
            await asyncio.gather(*batch, return_exceptions=True)
            self.tasks.difference_update(batch)

    async def close(self):
        """Give requests in flight a chance, but do not wait for long delays."""
        if self.tasks:
            _, late = await asyncio.wait(list(self.tasks), timeout=self.jitter + 1)
            for task in late:
                task.cancel()
            await asyncio.gather(*late, return_exceptions=True)


@asynccontextmanager
async def delivery(keys, contact, jitter, *, report_status=None):
    require(contact.startswith(("mailto:", "https://")))
    sign = ser.load_der_private_key(decode(keys["sign"]), password=None)

    async def send(sub, code):
        headers = {
            "Authorization": authorization(sign, contact),
            "TTL": "90",
            "Urgency": "high",
            "Content-Encoding": "aes128gcm",
            "Content-Type": "application/octet-stream",
        }
        async with session.post(
            sub["endpoint"],
            headers=headers,
            data=encrypted_signal(sub, code),
            allow_redirects=False,
        ) as r:
            if report_status is not None:
                report_status(r.status)
            if r.status in (404, 410):
                raise SubscriptionGone
            if r.status in (429, 503):
                raise Busy(retry_after(r.headers))
            return r.status in (200, 201, 202)

    # The semaphore of Gateway keeps requests out of the pool queue, where
    # waiting would use up their timeout.
    async with aiohttp.ClientSession(
        connector=aiohttp.TCPConnector(limit=MAX_POSTS),
        timeout=aiohttp.ClientTimeout(total=20, sock_connect=10),
        cookie_jar=aiohttp.DummyCookieJar(),
    ) as session:
        service = Gateway(keys, send, jitter)
        try:
            yield service
        finally:
            await service.close()


def make_server(keys, contact, jitter, watchers, *, report_status=None):
    """`watchers` maps the hash of an access token to a name chosen by the operator."""
    require(watchers and len(set(watchers.values())) == len(watchers))
    app = web.Application(client_max_size=8192)
    service = None
    calls = {name: Bucket(500, 1 / 40) for name in watchers.values()}
    confirmations = {name: Bucket(300, 0.08) for name in watchers.values()}

    async def setup(_):
        nonlocal service
        async with delivery(keys, contact, jitter, report_status=report_status) as service:
            yield

    def busy(after):
        return web.HTTPTooManyRequests(headers={"Retry-After": str(after)})

    async def submit(request):
        # Reject strangers before reading or decrypting anything.
        scheme, _, token = request.headers.get("Authorization", "").partition(" ")
        name = watchers.get(digest(token.encode())) if scheme == "Bearer" else None
        if name is None:
            raise web.HTTPUnauthorized()
        if not calls[name].take():
            raise busy(5)
        try:
            require(request.content_type == "application/json")
            value = json.loads(await request.read())
            if isinstance(value, dict) and "code" in value and not confirmations[name].take():
                raise busy(30)
            service.accept(value, name)
        except Busy as limit:
            raise busy(limit.after) from None
        except (TypeError, ValueError, KeyError, RecursionError, tink.TinkError):
            raise web.HTTPBadRequest() from None
        return web.Response(status=202)

    app.cleanup_ctx.append(setup)
    app.router.add_post("/v2/push", submit)
    return app
