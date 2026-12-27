"""Offline regression tests. All identities are ephemeral and localhost only."""

import asyncio
import base64
import contextlib
import hashlib
import heapq
import io
import itertools
import json
import os
import sqlite3
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, patch

import http_ece
import tink
from aiohttp import ClientSession, web
from aiohttp.test_utils import TestServer
from chain_test import relay_roundtrip
from coincurve import PrivateKey, PublicKey, PublicKeyXOnly
from common import (
    CODE,
    DELIVERY,
    LEASE,
    WATCH,
    canonical,
    check_operator,
    decode,
    decryptor,
    digest,
    encode,
    new_access,
    new_keys,
    open_box,
    seal,
    seconds,
    write_keys,
)
from cryptography.hazmat.primitives import serialization as ser
from cryptography.hazmat.primitives.asymmetric import ec
from gateway import Gateway, SubscriptionGone, delivery, encrypted_signal, make_server
from lab import operate, write_catalog
from limits import Bucket, Busy, Rate, retry_after
from push import gateway_url, same_operator
from push import main as push_main
from watcher import (
    CONTROL_PAGE,
    LOUD,
    PREFIX,
    PROBE_TTL,
    QUIET,
    Watcher,
    batches,
    follow_once,
    lease_id,
    marked,
    message,
)


def mls(content_type=1, size=200):
    """The public header of an MLS PrivateMessage, then noise."""
    head = b"\0\1\0\2\x10" + os.urandom(16) + bytes(8) + bytes([content_type])
    return base64.b64encode(head + os.urandom(size)).decode()


def signed(tag, content=None, age=0, ts=None, key=None):
    content = mls() if content is None else content
    key = key or PrivateKey()
    pub = key.public_key_xonly.format().hex()
    ts = seconds() - age if ts is None else ts
    tags = [["h", tag], ["expiration", str(ts + LEASE)]]
    eid = digest(canonical([0, pub, ts, 445, tags, content]))
    return dict(
        id=eid,
        kind=445,
        pubkey=pub,
        created_at=ts,
        tags=tags,
        content=content,
        sig=key.sign_schnorr(bytes.fromhex(eid)).hex(),
    )


def member_key(wake, kind=LOUD):
    """What Echo for Android does before it signs a message."""
    start = PrivateKey()
    one = PublicKey.from_secret(b"\1")
    point = start.public_key
    for step in itertools.count(1):
        point = PublicKey.combine_keys([point, one])
        if marked(wake, point.format()[1:], kind):
            return start.add(step.to_bytes(32))


def stranger(wake):
    """A key without a mark. One of 2048 keys has one by chance."""
    while True:
        key = PrivateKey()
        pub = key.public_key_xonly.format()
        if not marked(wake, pub) and not marked(wake, pub, QUIET):
            return key


def due(watcher, now=None):
    """Every signal that the workers would send at this moment."""
    now = time.monotonic() if now is None else now
    found = []
    while lease := watcher.next_signal(now)[0]:
        found.append((lease.gateway, lease.box))
    return found


def codes(watcher, now=None):
    now = time.monotonic() if now is None else now
    found = []
    while probe := watcher.next_probe(now)[0]:
        found.append((probe.gateway, probe.box, probe.code))
    return found


real_sleep = asyncio.sleep


class Clock:
    """Simulated time for one module. Sleeping tasks wake in the right order."""

    def __init__(self):
        self.now = 100000.0
        self.waiting = []

    def monotonic(self):
        return self.now

    async def sleep(self, delay):
        if delay <= 0:
            return await real_sleep(0)
        wake = asyncio.get_running_loop().create_future()
        heapq.heappush(self.waiting, (self.now + delay, id(wake), wake))
        await wake

    async def advance(self, delay):
        end = self.now + delay
        while True:
            for _ in range(5):
                await real_sleep(0)
            if not self.waiting or self.waiting[0][0] > end:
                break
            self.now, _, wake = heapq.heappop(self.waiting)
            if not wake.done():
                wake.set_result(None)
        self.now = end

    @contextlib.contextmanager
    def patch(self, module):
        with patch(module + ".time", self), patch(module + ".asyncio.sleep", self.sleep):
            yield


class PushBase(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.w = new_keys("watcher", "Alpha")
        self.g = new_keys("gateway", "Beta")
        self.gid = self.g["public"]["id"]
        self.wid = self.w["public"]["id"]
        self.tag = os.urandom(16).hex()
        self.token = encode(os.urandom(32))
        self.phone = ec.generate_private_key(ec.SECP256R1())
        pub = self.phone.public_key().public_bytes(
            ser.Encoding.X962, ser.PublicFormat.UncompressedPoint
        )
        self.sub = dict(
            endpoint="https://fcm.googleapis.com/wp/test",
            auth=encode(os.urandom(16)),
            p256dh=encode(pub),
            gateway=self.gid,
            expires=seconds() + 3600,
        )
        self.box = self.seal()
        self.wake = os.urandom(32)
        self.expires = seconds() + 3600
        self.watcher = self.make_watcher()

    def make_watcher(self, path=":memory:", **options):
        options.setdefault("jitter", 0)
        watcher = Watcher(self.w, path, {self.gid: True}, **options)
        self.addCleanup(watcher.db.close)
        return watcher

    def seal(self, **change):
        return seal(self.g["public"], {**self.sub, **change}, DELIVERY)

    def ask(self, rev=1, **changes):
        cmd = dict(
            op="set",
            owner=self.token,
            revision=rev,
            expires=self.expires,
            box=self.box,
            gateway=self.gid,
            tag=self.tag,
            wake=encode(self.wake),
            pace=120,
        )
        cmd.update(changes)
        return PREFIX + seal(self.w["public"], cmd, WATCH)

    def code(self, owner=None, tag=None, gateway=None, expires=None, box=None, **_):
        """The code that the Watcher would send to the phone. It depends only on its key."""
        return self.watcher.code(
            digest(decode(owner or self.token)),
            tag or self.tag,
            gateway or self.gid,
            expires or self.expires,
            box or self.box,
        )

    def request(self, rev=1, **changes):
        """A registration of a phone that has received its code."""
        return self.ask(rev, **{"code": self.code(**changes), **changes})

    def drop(self, rev=2, owner=None, **changes):
        lease = dict(tag=self.tag, gateway=self.gid, expires=self.expires, box=self.box)
        lease.update(changes)
        cmd = dict(
            op="drop",
            owner=owner or self.token,
            revision=rev,
            expires=self.expires,
            lease=lease_id(lease["tag"], lease["gateway"], lease["expires"], lease["box"]),
            code=self.code(owner, **changes),
        )
        return PREFIX + seal(self.w["public"], cmd, WATCH)


class PushTest(PushBase):
    def test_private_keys_never_in_catalog(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "operator.key"
            write_keys(path, "gateway", "Beta")
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            public = json.loads(Path(str(path) + ".public").read_bytes())
            self.assertEqual(set(public), {"operator", "key", "id", "vapid"})
            with self.assertRaises(FileExistsError):
                write_keys(path, "gateway", "Another")

    def test_signed_labels_history_replay_and_expiry(self):
        self.watcher.event(signed(self.wid, self.request()), False)
        self.assertEqual(self.watcher.labels(), [self.tag])
        self.watcher.event(signed(self.tag, age=160), True)
        event = signed(self.tag)
        with self.assertRaises(ValueError):
            self.watcher.event({**event, "content": mls()}, True)
        with self.assertRaises(ValueError):
            self.watcher.event(event, True, [self.wid])
        self.watcher.event(event, False)
        self.assertFalse(due(self.watcher))
        self.watcher.event(event, True)
        self.assertEqual(due(self.watcher), [(self.gid, self.box)])
        self.watcher.event(event, True)
        self.assertFalse(due(self.watcher, time.monotonic() + 3600))
        with patch("watcher.seconds", return_value=seconds() + 4000):
            self.watcher.cleanup()
            self.assertFalse(self.watcher.labels())

    async def test_fresh_events_use_one_existing_subscription(self):
        grants = [
            signed(self.wid, self.request()),
            signed(self.wid, self.request(owner=encode(os.urandom(32)), tag=os.urandom(16).hex())),
        ]
        await relay_roundtrip(self.watcher, grants, signed(self.tag))
        self.assertEqual(due(self.watcher), [(self.gid, self.box)])
        await relay_roundtrip(self.watcher, [], signed(self.tag))
        self.assertEqual(due(self.watcher, time.monotonic() + 16), [(self.gid, self.box)])

    def test_only_owner_can_rotate_and_drop(self):
        watch = self.watcher
        first = self.request()
        self.assertTrue(watch.command(first))
        # Another participant knows the tag but never receives the lease secret.
        self.assertTrue(watch.command(self.drop(owner=encode(os.urandom(32)))))
        self.assertFalse(watch.command(first))
        self.assertEqual(watch.labels(), [self.tag])
        new_box = self.seal()
        self.assertNotEqual(new_box, self.box)
        # A new envelope needs its own code. Until then the old one works.
        with self.assertRaises(ValueError):
            watch.command(self.ask(2, box=new_box, code=self.code()))
        self.assertFalse(watch.command(self.ask(2, box=new_box)))
        watch.event(signed(self.tag), True)
        self.assertEqual(due(watch), [(self.gid, self.box)])
        self.assertTrue(watch.command(self.request(3, box=new_box)))
        watch.event(signed(self.tag), True)
        self.assertEqual(due(watch, time.monotonic() + 16), [(self.gid, new_box)])
        self.assertTrue(watch.command(self.drop(4, box=new_box)))
        self.assertFalse(watch.command(self.request(3, box=new_box)))
        self.assertFalse(watch.labels())
        rows = list(watch.db.execute("SELECT owner,label,gateway,box,wake FROM phones"))
        self.assertEqual(len(rows), 2)
        self.assertTrue(all(r[0] != self.token and r[1:] == (None,) * 4 for r in rows))

    def test_drop_first_and_invalid_commands(self):
        self.watcher.command(self.drop(100))
        self.assertFalse(self.watcher.command(self.request(88)))
        self.assertFalse(self.watcher.labels())
        for invalid in [
            dict(gateway="0" * 32),
            dict(expires=seconds() - 1),
            dict(tag=self.wid),
            dict(expires=seconds() + LEASE + 1000),
            dict(owner="wrong"),
            dict(extra="x"),
            dict(wake="AA"),
            dict(pace=60),
            dict(pace=True),
            dict(pace="120"),
            dict(code="x" * 30),
            dict(code=None),
        ]:
            with self.assertRaises(ValueError):
                self.watcher.command(self.ask(101, **{"code": self.code(), **invalid}))
        with self.assertRaises(tink.TinkError):
            open_box(decryptor(self.w), self.box, DELIVERY)
        with self.assertRaises(tink.TinkError):
            open_box(decryptor(self.g), self.box, WATCH)

    def test_registration_waits_for_the_code(self):
        watch = self.watcher
        self.assertFalse(watch.command(self.ask()))
        # Nothing about an unconfirmed request is kept, on disk or as a label.
        self.assertFalse(watch.labels())
        self.assertFalse(list(watch.db.execute("SELECT * FROM phones")))
        [(gateway, box, code)] = codes(watch)
        self.assertEqual((gateway, box), (self.gid, self.box))
        self.assertRegex(code, CODE)
        self.assertEqual(code, self.code())
        # The first part names the envelope and nothing else.
        self.assertEqual(decode(code)[:6], hashlib.sha256(self.box.encode()).digest()[:6])
        self.assertEqual(decode(code)[:6], decode(self.code(tag="0" * 32))[:6])
        # It does not work for another chat, phone, lifetime or envelope.
        for other in [
            dict(tag=os.urandom(16).hex()),
            dict(owner=encode(os.urandom(32))),
            dict(expires=self.expires + 1),
            dict(box=self.seal()),
        ]:
            with self.assertRaises(ValueError):
                watch.command(self.ask(2, code=code, **other))
            with self.assertRaises(ValueError):
                command = self.drop(2, **other)
                with patch.object(self, "code", return_value=code):
                    command = self.drop(2, **other)
                watch.command(command)
        self.assertTrue(watch.command(self.ask(2, code=code)))
        self.assertEqual(watch.labels(), [self.tag])
        # The secret of the chat can change without another code.
        wake = os.urandom(32)
        self.assertTrue(watch.command(self.ask(3, code=code, wake=encode(wake))))
        self.assertEqual(list(watch.chats[self.tag]), [wake])

    def test_old_requests_in_the_history_get_no_code(self):
        watch = self.watcher
        with self.assertRaises(ValueError):
            watch.event(signed(self.wid, self.ask(), age=PROBE_TTL + 60), False)
        self.assertFalse(codes(watch))
        watch.event(signed(self.wid, self.ask(), age=PROBE_TTL - 60), False)
        self.assertEqual(len(codes(watch)), 1)
        # A phone with a slow clock is heard while the Watcher is connected.
        watch.event(signed(self.wid, self.ask(), age=PROBE_TTL + 60), True)
        self.assertEqual(len(codes(watch)), 1)

    def test_restart_keeps_grants_and_replaces_the_first_version(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "watcher.db"
            old = sqlite3.connect(path)
            old.execute("CREATE TABLE leases (owner TEXT, label TEXT)")
            old.execute("INSERT INTO leases VALUES ('someone', ?)", ("e" * 32,))
            old.commit()
            old.close()
            first = Watcher(self.w, path, {self.gid: True})
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            other = encode(os.urandom(32))
            first.command(self.request())
            first.command(self.request(owner=other))
            first.command(self.drop(owner=other))
            first.synced.add("relay")
            first.cleanup()
            # Neither file keeps the label of a removed chat.
            self.assertFalse(Path(str(path) + "-wal").read_bytes())
            self.assertNotIn(b"e" * 32, path.read_bytes())
            first.db.close()
            second = self.make_watcher(path)
            self.assertAlmostEqual(second.alive, seconds(), delta=2)
            self.assertEqual(second.labels(), [self.tag])
            self.assertFalse(second.command(self.request(1, owner=other)))
            second.event(signed(self.tag, key=member_key(self.wake)), True)
            self.assertTrue(second.leases[digest(decode(self.token))].quick)
            self.assertEqual(due(second), [(self.gid, self.box)])

    def test_webpush_plaintext_is_constant(self):
        def clear(data):
            return http_ece.decrypt(
                data, private_key=self.phone, auth_secret=decode(self.sub["auth"])
            )

        first = encrypted_signal(self.sub)
        self.assertNotEqual(first, encrypted_signal(self.sub))
        self.assertEqual(clear(first), b"echo:v2".ljust(64))
        # Google sees the same size for a confirmation and for a message.
        code = encrypted_signal(self.sub, self.code())
        self.assertEqual(len(code), len(first))
        self.assertEqual(clear(code).split(), [b"echo:v2:" + self.code().encode()])
        self.assertEqual(
            set(open_box(decryptor(self.g), self.box, DELIVERY)),
            {"auth", "p256dh", "endpoint", "expires", "gateway"},
        )

    async def test_coalesce_and_capacity(self):
        send = AsyncMock(return_value=True)
        service = Gateway(self.g, send, capacity=1)
        with patch("gateway.secrets.randbelow", return_value=3):
            service.accept(dict(box=self.box))
            service.accept(dict(box=self.seal()))
            other = dict(box=self.seal(endpoint=self.sub["endpoint"] + "2"))
            with self.assertRaises(Busy):
                service.accept(other)
            # One Watcher cannot use up the places of another.
            service.accept(other, "second")
            await service.drain()
        self.assertEqual(send.await_count, 2)
        send.assert_any_await(self.sub, None)
        self.assertEqual(service.stats, dict(combined=1, sent=2, failed=0, limited=0))
        self.assertNotIn(self.sub["endpoint"], str(service.phones))

    async def test_expired_state_is_removed_before_refusing(self):
        service = Gateway(self.g, AsyncMock(return_value=True), jitter=0, capacity=1)
        with patch("gateway.time") as clock:
            clock.monotonic.return_value = 100
            service.accept(dict(box=self.box))
            await service.drain()
            other = dict(box=self.seal(endpoint=self.sub["endpoint"] + "2"))
            clock.monotonic.return_value = 105
            with self.assertRaises(Busy):
                service.accept(other)
            # The cleanup every 15 seconds has not come yet.
            service.last_cleanup = 210
            clock.monotonic.return_value = 221
            service.accept(other)
            await service.drain()
        self.assertEqual(service.stats["sent"], 2)
        self.assertEqual(len(service.phones), 1)

    async def test_one_phone_has_a_budget_and_late_signals_are_not_lost(self):
        clock = Clock()
        sent = []

        async def send(sub, code):
            sent.append(clock.now)
            return True

        service = Gateway(self.g, send, jitter=0)
        with clock.patch("gateway"):
            for _ in range(3550):
                service.accept(dict(box=self.seal()))
                await clock.advance(1)
            busy = len(sent)
            await clock.advance(60)
        # Thirty in a row, then one a minute.
        self.assertLessEqual(busy, 30 + 3600 // 60)
        self.assertGreaterEqual(busy, 3600 // 60)
        self.assertEqual(len(sent), busy + 1)
        self.assertLessEqual(max(b - a for a, b in itertools.pairwise(sent)), 61)

    async def test_confirmations_have_their_own_budget(self):
        send = AsyncMock(return_value=True)
        service = Gateway(self.g, send, jitter=0)
        for _ in range(40):
            service.accept(dict(box=self.seal(), code=self.code()))
        await service.drain()
        self.assertEqual(send.await_count, 32)
        self.assertEqual(service.stats["limited"], 8)
        service.accept(dict(box=self.box))
        await service.drain()
        send.assert_awaited_with(self.sub, None)

    async def test_gateway_waits_when_google_asks(self):
        clock = Clock()
        send = AsyncMock(side_effect=[Busy(30), True])
        service = Gateway(self.g, send, jitter=0)
        with clock.patch("gateway"):
            service.accept(dict(box=self.box))
            await clock.advance(29)
            self.assertEqual(send.await_count, 1)
            await clock.advance(7)
            self.assertEqual(send.await_count, 2)
            self.assertEqual(service.stats["sent"], 1)
            # After five refusals in a row everybody waits.
            send.side_effect = Busy(1000)
            for i in range(5):
                service.accept(dict(box=self.seal(endpoint=self.sub["endpoint"] + str(i))))
            await clock.advance(1)
            count = send.await_count
            service.accept(dict(box=self.seal(endpoint=self.sub["endpoint"] + "last")))
            await clock.advance(900)
            self.assertEqual(send.await_count, count)
            send.side_effect = None
            await clock.advance(400)
            self.assertGreater(send.await_count, count)
        await service.close()

    async def test_few_connections_and_waiting_is_not_a_timeout(self):
        running = most = 0

        async def send(sub, code):
            nonlocal running, most
            running += 1
            most = max(most, running)
            await asyncio.sleep(0.01)
            running -= 1
            return True

        service = Gateway(self.g, send, jitter=0)
        for i in range(200):
            service.accept(dict(box=self.seal(endpoint=self.sub["endpoint"] + str(i))))
        await service.drain()
        self.assertEqual(service.stats["sent"], 200)
        self.assertEqual(most, 32)

    async def test_gone_suppresses_only_the_rejected_envelope(self):
        send = AsyncMock(side_effect=[SubscriptionGone(), True, True])
        service = Gateway(self.g, send, jitter=0, capacity=2)
        with patch("gateway.time") as clock:
            clock.monotonic.return_value = 100
            service.accept(dict(box=self.box))
            await service.drain()
            self.assertEqual(service.stats["failed"], 1)
            self.assertEqual(len(service.gone), 1)
            self.assertNotIn(self.sub["endpoint"], str(service.gone))
            self.assertNotIn(self.box, str(service.gone))
            clock.monotonic.return_value = 120
            service.accept(dict(box=self.box))
            await service.drain()
            self.assertEqual(send.await_count, 1)
            service.accept(dict(box=self.seal()))
            await service.drain()
            self.assertEqual(send.await_count, 2)
            clock.monotonic.return_value = 701
            service.accept(dict(box=self.box))
            await service.drain()
            self.assertFalse(service.gone)
            self.assertEqual(send.await_count, 3)

    async def test_new_address_is_confirmed_after_a_first_refusal(self):
        # Google answered 410 in the first seconds after a registration.
        clock = Clock()
        send = AsyncMock(side_effect=[SubscriptionGone(), True])
        service = Gateway(self.g, send, jitter=0)
        request = dict(box=self.box, code=self.code())
        with clock.patch("gateway"):
            service.accept(request)
            await clock.advance(5)
            self.assertEqual(send.await_count, 1)
            await clock.advance(8)
            self.assertEqual(service.stats["sent"], 1)
            # A dead address costs two attempts and does not block later ones.
            send.side_effect = SubscriptionGone()
            service.accept(request)
            await clock.advance(600)
            self.assertEqual(send.await_count, 4)
            self.assertFalse(service.gone)
            send.side_effect = None
            service.accept(dict(box=self.box))
            await clock.advance(1)
            self.assertEqual(send.await_count, 5)
            self.assertFalse(service.tasks)

    async def test_gone_cache_cannot_block_another_phone(self):
        send = AsyncMock(side_effect=[SubscriptionGone(), SubscriptionGone(), True])
        service = Gateway(self.g, send, jitter=0, capacity=1)
        with patch("gateway.time") as clock:
            for i in range(3):
                clock.monotonic.return_value = 100 + 130 * i
                service.accept(dict(box=self.seal(endpoint=self.sub["endpoint"] + str(i))))
                await service.drain()
                self.assertLessEqual(len(service.gone), 1)
        self.assertEqual(service.stats["sent"], 1)
        self.assertEqual(service.stats["failed"], 2)

    async def test_service_distinguishes_expired_and_temporary_failures(self):
        for status in [404, 410, 400, 500, 201]:
            reports = []
            with patch("gateway.aiohttp.ClientSession.post") as post:
                post.return_value.__aenter__.return_value.status = status
                async with delivery(
                    self.g, "mailto:tests@example.org", 0, report_status=reports.append
                ) as service:
                    service.accept(dict(box=self.box))
                    await service.drain()
                    self.assertEqual(reports, [status])
                    self.assertEqual(bool(service.gone), status in (404, 410))
                    self.assertEqual(service.stats["sent"], int(status == 201))
                    self.assertEqual(service.stats["failed"], int(status != 201))
                    self.assertFalse(post.call_args.kwargs["allow_redirects"])
        for status in [429, 503]:
            with patch("gateway.aiohttp.ClientSession.post") as post:
                reply = post.return_value.__aenter__.return_value
                reply.status, reply.headers = status, {"Retry-After": "77"}
                async with delivery(self.g, "mailto:tests@example.org", 0) as service:
                    with self.assertRaises(Busy) as busy:
                        await service.deliver(self.sub, None)
                self.assertEqual(busy.exception.after, 77)

    def test_retry_after(self):
        for value, expected in [
            ("5", 5),
            ("0", 1),
            ("99999", 3600),
            ("-3", 30),
            ("9" * 5000, 30),
            ("Wed, 21 Oct 2026 07:28:00 GMT", 30),
            ("²", 30),
        ]:
            self.assertEqual(retry_after({"Retry-After": value}), expected)
        self.assertEqual(retry_after({}), 30)

    def test_rate(self):
        rate = Rate(3, 10)
        state = 0
        for expected in [100, 100, 100, 110, 120]:
            at = rate.ready(state, 100)
            self.assertAlmostEqual(at, expected, places=3)
            state = rate.spend(state, at)
        self.assertEqual(rate.ready(state, 500), 500)
        bucket = Bucket(2, 1)
        self.assertEqual([bucket.take(5) for _ in range(3)], [True, True, False])
        self.assertAlmostEqual(bucket.ready(5), 6, places=3)

    async def test_reject_redirects_tokens_and_metadata(self):
        private, public = new_access()
        app = make_server(self.g, "mailto:tests@example.org", 0, {public["token"]: "one"})
        headers = {"Authorization": "Bearer " + private["token"]}
        bad = [
            [self.box],
            dict(box=self.box, tag=self.tag),
            dict(box=self.box, code="short"),
            dict(box=self.box, code=None),
            dict(box="bad"),
            dict(box=self.seal(auth="AA")),
            dict(box=self.seal(gateway=self.wid)),
            dict(box=self.seal(expires=seconds() - 1)),
        ]
        bad.extend(
            dict(box=self.seal(endpoint=dest))
            for dest in [
                "http://fcm.googleapis.com/wp/test",
                "https://127.0.0.1/wp/a",
                "https://fcm.googleapis.com@example.net/wp/test",
                "https://fcm.googleapis.com/wp/a?x=1",
                "https://fcm.googleapis.com/wp/../test",
            ]
        )
        async with TestServer(app) as server, ClientSession() as client:
            for value in bad:
                async with client.post(
                    server.make_url("/v2/push"), json=value, headers=headers
                ) as res:
                    self.assertEqual(res.status, 400)

    async def test_only_known_watchers_reach_the_gateway(self):
        accesses = [new_access() for _ in range(2)]
        app = make_server(
            self.g,
            "mailto:tests@example.org",
            0,
            {public["token"]: str(i) for i, (_, public) in enumerate(accesses)},
        )
        tokens = ["Bearer " + private["token"] for private, _ in accesses]
        async with TestServer(app) as server, ClientSession() as client:

            async def post(token, value):
                headers = {"Authorization": token} if token else {}
                url = server.make_url("/v2/push")
                async with client.post(url, json=value, headers=headers) as res:
                    return res.status, res.headers.get("Retry-After")

            with (
                patch("gateway.open_box", wraps=open_box) as decrypt,
                patch("gateway.Gateway._send", AsyncMock()) as send,
            ):
                for wrong in ["", "Bearer", "Bearer x", tokens[0].lower(), "Basic " + tokens[0][7:]]:
                    self.assertEqual(await post(wrong, dict(box=self.box)), (401, None))
                decrypt.assert_not_called()
                # Each Watcher has its own limit for confirmations and for requests.
                value = dict(box=self.box, code=self.code())
                with patch("limits.time.monotonic", return_value=time.monotonic()):
                    statuses = [await post(tokens[0], value) for _ in range(301)]
                    self.assertEqual(statuses, [(202, None)] * 300 + [(429, "30")])
                    self.assertEqual(await post(tokens[0], dict(box=self.box)), (202, None))
                    self.assertEqual(await post(tokens[1], value), (202, None))
                    self.assertEqual(send.await_count, 33)  # 32 codes for one phone, one signal
                    for _ in range(500 - 302):
                        await post(tokens[0], [])
                    self.assertEqual(await post(tokens[0], []), (429, "5"))
                    self.assertEqual(await post(tokens[1], []), (400, None))

    async def test_disposable_lab_uses_catalog_and_never_logs_addresses(self):
        output = io.StringIO()
        sent = asyncio.Event()
        answers = asyncio.Queue()

        async def transmit(sub, code):
            self.assertEqual(self.sub, sub)
            if code:
                answers.put_nowait(code)
            else:
                sent.set()
            return True

        async def relay(request):
            socket = web.WebSocketResponse()
            await socket.prepare(request)
            async for msg in socket:
                frame = json.loads(msg.data)
                if frame[:2] == ["REQ", "control"]:
                    await socket.send_json(["EVENT", "control", signed(self.wid, self.ask())])
                    await socket.send_json(["EOSE", "control"])
                    code = await answers.get()
                    command = signed(self.wid, self.ask(2, code=code))
                    await socket.send_json(["EVENT", "control", command])
                elif frame[0] == "REQ" and self.tag in frame[2]["#h"]:
                    await socket.send_json(["EOSE", frame[1]])
                    await socket.send_json(["EVENT", frame[1], signed(self.tag)])
            return socket

        app = web.Application()
        app.router.add_get("/", relay)
        gateway = Gateway(self.g, transmit, 0)
        with contextlib.redirect_stdout(output), tempfile.TemporaryDirectory() as folder:
            write_catalog(folder, self.w, self.g)
            self.assertEqual(
                json.loads(Path(folder, "catalog.json").read_bytes()),
                {"watchers": [self.w["public"]], "gateways": [self.g["public"]]},
            )
            async with TestServer(app) as server:
                running = asyncio.create_task(
                    operate(self.watcher, gateway, [str(server.make_url("/"))])
                )
                try:
                    await asyncio.wait_for(sent.wait(), 8)
                    await gateway.drain()
                finally:
                    running.cancel()
                    with contextlib.suppress(asyncio.CancelledError):
                        await running
        self.assertEqual(gateway.stats["sent"], 2)
        for secret in [
            self.tag,
            self.box,
            self.sub["endpoint"],
            self.sub["auth"],
            self.w["secret"],
        ]:
            self.assertNotIn(secret, output.getvalue())

    def test_many_chats_keep_unchanged_blocks(self):
        labels = [format(i, "032x") for i in range(49999)]
        blocks = batches([], labels)
        self.assertEqual(len(blocks), 50)
        new = batches(blocks, labels[1:] + ["f" * 32])
        self.assertEqual(blocks[1:], new[1:])
        self.assertNotIn(labels[0], new[0])
        self.assertIn("f" * 32, new[0])

    async def test_relay_auth_and_live_rollover(self):
        w = self.watcher
        w.command(self.request())
        fresh = os.urandom(16).hex()
        done = asyncio.Event()

        async def relay(request):
            ws = web.WebSocketResponse()
            await ws.prepare(request)
            await ws.send_json(["AUTH", "challenge"])
            verified = False
            old = None
            async for msg in ws:
                frame = json.loads(msg.data)
                if frame[0] == "AUTH":
                    p = frame[1]
                    self.assertEqual(p["kind"], 22242)
                    self.assertEqual(p["tags"][-1], ["challenge", "challenge"])
                    key = PublicKeyXOnly(bytes.fromhex(p["pubkey"]))
                    self.assertTrue(key.verify(bytes.fromhex(p["sig"]), bytes.fromhex(p["id"])))
                    verified = True
                    await ws.send_json(["OK", p["id"], True, ""])
                if not verified or frame[0] != "REQ" or frame[1] == "control":
                    continue
                sub = frame[1]
                if old is None:
                    old = sub
                    await ws.send_json(["EVENT", sub, signed(self.tag)])
                    await ws.send_json(["EOSE", sub])
                    await ws.send_json(
                        [
                            "EVENT",
                            "control",
                            signed(
                                self.wid,
                                self.request(
                                    tag=fresh, owner=encode(os.urandom(32)), box=self.seal()
                                ),
                            ),
                        ]
                    )
                else:
                    live = signed(self.tag)
                    await ws.send_json(["EVENT", old, live])
                    await ws.send_json(["EOSE", sub])
                    await ws.send_json(["EVENT", sub, live])
                    done.set()
                    await ws.close()
            return ws

        app = web.Application()
        app.router.add_get("/", relay)
        async with TestServer(app) as server, ClientSession() as session:
            await asyncio.wait_for(follow_once(w, session, str(server.make_url("/"))), 6)
        self.assertTrue(done.is_set())
        self.assertEqual(due(w), [(self.gid, self.box)])

    async def test_control_pagination_backfill_and_live_stays_open(self):
        total = CONTROL_PAGE + 10
        base = seconds()
        events = []
        expected = set()
        for i in range(total):
            tag = os.urandom(16).hex()
            expected.add(tag)
            # Ensure strictly descending timestamps for pagination across pages.
            command = self.request(owner=encode(os.urandom(32)), tag=tag, box=self.box)
            events.append(signed(self.wid, command, ts=base - i))

        live_tag = os.urandom(16).hex()
        live_ev = signed(
            self.wid,
            self.request(owner=encode(os.urandom(32)), tag=live_tag, box=self.box),
        )
        expected.add(live_tag)

        frames_seen = []
        closed = []
        live_sent = False
        done = asyncio.Event()

        async def relay(request):
            nonlocal live_sent
            ws = web.WebSocketResponse()
            await ws.prepare(request)
            async for msg in ws:
                frame = json.loads(msg.data)
                frames_seen.append(frame)
                if frame[0] == "CLOSE":
                    closed.append(frame[1])
                    if frame[1] == "control-older-1" and not live_sent:
                        live_sent = True
                        await ws.send_json(["EVENT", "control", live_ev])
                        done.set()
                        await ws.close()
                elif frame[0] == "REQ" and frame[1].startswith("control"):
                    sub, filt = frame[1], frame[2]
                    since = filt.get("since", 0)
                    until = filt.get("until")
                    limit = filt.get("limit", CONTROL_PAGE)
                    matched = [
                        e
                        for e in events
                        if e["created_at"] >= since and (until is None or e["created_at"] <= until)
                    ]
                    matched.sort(key=lambda e: e["created_at"], reverse=True)
                    for e in matched[:limit]:
                        await ws.send_json(["EVENT", sub, e])
                    await ws.send_json(["EOSE", sub])
            return ws

        app = web.Application()
        app.router.add_get("/", relay)
        async with TestServer(app) as server, ClientSession() as session:
            await asyncio.wait_for(follow_once(self.watcher, session, str(server.make_url("/"))), 8)
        self.assertTrue(done.is_set())
        self.assertIn("control-older-1", closed)
        self.assertNotIn("control", closed)
        older_reqs = [f for f in frames_seen if f[:2] == ["REQ", "control-older-1"]]
        self.assertEqual(len(older_reqs), 1)
        self.assertIn("until", older_reqs[0][2])
        self.assertEqual(older_reqs[0][2]["limit"], CONTROL_PAGE)
        self.assertEqual(set(self.watcher.labels()), expected)

    async def test_control_pagination_same_second_doubles_and_closed_is_graceful(self):
        # First verify doubling limit when a single second fills a page.
        total = CONTROL_PAGE + 10
        ts = seconds()
        events = []
        for _ in range(total):
            content = self.request(owner=encode(os.urandom(32)), tag=os.urandom(16).hex())
            events.append(signed(self.wid, content, ts=ts))
        limits = []
        closed = []
        done = asyncio.Event()

        async def relay_same_second(request):
            ws = web.WebSocketResponse()
            await ws.prepare(request)
            async for msg in ws:
                frame = json.loads(msg.data)
                if frame[0] == "CLOSE":
                    closed.append(frame[1])
                    if frame[1] == "control-older-2":
                        done.set()
                        await ws.close()
                elif frame[0] == "REQ" and frame[1].startswith("control"):
                    sub, filt = frame[1], frame[2]
                    limit = filt["limit"]
                    limits.append((sub, limit))
                    for e in events[:limit]:
                        await ws.send_json(["EVENT", sub, e])
                    await ws.send_json(["EOSE", sub])
            return ws

        app = web.Application()
        app.router.add_get("/", relay_same_second)
        async with TestServer(app) as server, ClientSession() as session:
            await asyncio.wait_for(follow_once(self.watcher, session, str(server.make_url("/"))), 8)
        self.assertTrue(done.is_set())
        self.assertEqual(limits, [("control", 256), ("control-older-1", 256), ("control-older-2", 512)])
        self.assertNotIn("control", closed)
        self.assertEqual(len(self.watcher.labels()), total)

        # Verify non-auth CLOSED on control-older-* stops paging without tearing down live control.
        live_tag = os.urandom(16).hex()
        live_ev = signed(
            self.wid,
            self.request(owner=encode(os.urandom(32)), tag=live_tag, box=self.box),
        )
        live_received = asyncio.Event()

        async def relay_closed_older(request):
            ws = web.WebSocketResponse()
            await ws.prepare(request)
            async for msg in ws:
                frame = json.loads(msg.data)
                if frame[:2] == ["REQ", "control"]:
                    for e in events[:CONTROL_PAGE]:
                        await ws.send_json(["EVENT", "control", e])
                    await ws.send_json(["EOSE", "control"])
                elif frame[:2] == ["REQ", "control-older-1"]:
                    await ws.send_json(["CLOSED", "control-older-1", "restricted: no backfill"])
                    await ws.send_json(["EVENT", "control", live_ev])
                    live_received.set()
                    await asyncio.sleep(0.05)
                    await ws.close()
            return ws

        app2 = web.Application()
        app2.router.add_get("/", relay_closed_older)
        w2 = self.make_watcher()
        async with TestServer(app2) as server, ClientSession() as session:
            await asyncio.wait_for(follow_once(w2, session, str(server.make_url("/"))), 6)
        self.assertTrue(live_received.is_set())
        self.assertIn(live_tag, w2.labels())

    async def test_short_closed_frame_returns_cleanly(self):
        async def relay(request):
            ws = web.WebSocketResponse()
            await ws.prepare(request)
            async for msg in ws:
                frame = json.loads(msg.data)
                if frame[:2] == ["REQ", "control"]:
                    await ws.send_json(["CLOSED", "control"])
            return ws

        app = web.Application()
        app.router.add_get("/", relay)
        async with TestServer(app) as server, ClientSession() as session:
            await asyncio.wait_for(follow_once(self.watcher, session, str(server.make_url("/"))), 3)

    def test_catalog_rejects_same_operator_case_and_duplicate_ids(self):
        self.assertTrue(same_operator("Alpha", " alpha "))
        self.assertFalse(same_operator("Alpha", "Beta"))
        with tempfile.TemporaryDirectory() as folder:
            w_path = Path(folder) / "w.public"
            g_same_op = Path(folder) / "g_same.public"
            g_dup_id = Path(folder) / "g_dup.public"
            g_ok = Path(folder) / "g_ok.public"

            w_pub = self.w["public"]
            g_pub_same = new_keys("gateway", "alpha")["public"]
            g_pub_dup = {**new_keys("gateway", "Beta")["public"], "id": w_pub["id"]}
            g_pub_ok = self.g["public"]

            w_path.write_text(json.dumps(w_pub))
            g_same_op.write_text(json.dumps(g_pub_same))
            g_dup_id.write_text(json.dumps(g_pub_dup))
            g_ok.write_text(json.dumps(g_pub_ok))

            with patch.object(
                sys,
                "argv",
                ["push.py", "catalog", "--watcher", str(w_path), "--gateway", str(g_same_op)],
            ):
                with self.assertRaises(ValueError):
                    push_main()

            with patch.object(
                sys,
                "argv",
                ["push.py", "catalog", "--watcher", str(w_path), "--gateway", str(g_dup_id)],
            ):
                with self.assertRaises(ValueError):
                    push_main()

            output = io.StringIO()
            with (
                contextlib.redirect_stdout(output),
                patch.object(
                    sys,
                    "argv",
                    ["push.py", "catalog", "--watcher", str(w_path), "--gateway", str(g_ok)],
                ),
            ):
                push_main()
            self.assertEqual(
                json.loads(output.getvalue()), {"watchers": [w_pub], "gateways": [g_pub_ok]}
            )

    # PushPlanTest checks the client with the same names.
    GOOD_NAMES = ["B", "Оператор 1", "a\u00adb", "b" * 64, "👋" * 32, "b" * 62 + "👋"]
    BAD_NAMES = [
        *["", " ", "\u3000", " B", "B ", "\u00a0B", "B\u2003"],
        *["a\nb", "a\tb", "B\0", "a\x7fb", "a\u0085b"],
        *["a\u200bb", "\u200eB", "a\u202eb", "B\u2060", "\ufeffB", "\u061cB", "\u200b"],
        *["b" * 65, "👋" * 33, "b" * 63 + "👋", "b" * 63 + "\ud83d"],
    ]

    def test_operator_name_follows_the_rules_of_the_client(self):
        for name in self.GOOD_NAMES:
            with self.subTest(name=name):
                self.assertEqual(new_keys("watcher", name)["public"]["operator"], name)
        for name in [*self.BAD_NAMES, None, 5]:
            with self.subTest(name=name):
                with self.assertRaisesRegex(ValueError, "^Rejected operator name "):
                    check_operator(name)
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder, "keys")
            with self.assertRaisesRegex(ValueError, "^Rejected operator name "):
                write_keys(path, "gateway", "Beta ")
            self.assertEqual(os.listdir(folder), [])

    def test_catalog_rejects_operator_names_that_the_client_rejects(self):
        with tempfile.TemporaryDirectory() as folder:
            paths = {"watcher": Path(folder, "w.public"), "gateway": Path(folder, "g.public")}
            args = ["push.py", "catalog"]
            for role, path in paths.items():
                args += [f"--{role}", str(path)]
            public = {"watcher": self.w["public"], "gateway": self.g["public"]}
            for role in public:
                for name in self.BAD_NAMES:
                    for other, path in paths.items():
                        node = public[other] | ({"operator": name} if other == role else {})
                        path.write_text(json.dumps(node))
                    output = io.StringIO()
                    with (
                        self.subTest(role=role, name=name),
                        contextlib.redirect_stdout(output),
                        patch.object(sys, "argv", args),
                        self.assertRaisesRegex(ValueError, "^Rejected operator name "),
                    ):
                        push_main()
                    self.assertEqual(output.getvalue(), "")

    def test_expired_lease_cleanup_frees_capacity_on_demand(self):
        watch = self.make_watcher(capacity=1)
        now = seconds()
        with patch("watcher.seconds", return_value=now):
            self.assertTrue(watch.command(self.request(expires=now + 60)))
        later = now + 120
        new_tag = os.urandom(16).hex()
        fresh = dict(owner=encode(os.urandom(32)), tag=new_tag, expires=later + 3600)
        with patch("watcher.seconds", return_value=later):
            self.assertTrue(watch.command(self.request(**fresh)))
            self.assertEqual(watch.labels(), [new_tag])

    def test_notes_about_removed_subscriptions_take_places(self):
        watch = self.make_watcher(capacity=3)
        self.assertTrue(watch.command(self.request()))
        others = [encode(os.urandom(32)) for _ in range(3)]
        for owner in others[:2]:
            self.assertTrue(watch.command(self.drop(owner=owner)))
        # There is no end of owners that never had a subscription here.
        with self.assertRaises(ValueError):
            watch.command(self.drop(owner=others[2]))
        self.assertEqual(len(watch.dropped), 2)
        # Whoever has a place can always use it.
        self.assertTrue(watch.command(self.drop(3, owner=others[0])))
        self.assertTrue(watch.command(self.drop()))
        self.assertEqual(len(watch.dropped), 3)

    async def test_control_pagination_survives_invalid_control_events(self):
        # Page 1 has CONTROL_PAGE events total, including invalid HPKE, invalid command,
        # and invalid signature events; older valid leases live on page 2.
        total = CONTROL_PAGE + 5
        base = seconds()
        events = []
        expected = set()
        for i in range(total):
            if i == 1:
                content = PREFIX + encode(b"not-valid-hpke-ciphertext")
            elif i == 2:
                content = self.request(
                    owner=encode(os.urandom(32)), tag=os.urandom(16).hex(), gateway="0" * 32
                )
            elif i == 3:
                content = "garbage-without-prefix"
            else:
                tag = os.urandom(16).hex()
                expected.add(tag)
                content = self.request(owner=encode(os.urandom(32)), tag=tag, box=self.box)
            event = signed(self.wid, content, ts=base - i)
            events.append({**event, "sig": "0" * 128} if i == 3 else event)

        older_reqs = []
        done = asyncio.Event()

        async def relay(request):
            ws = web.WebSocketResponse()
            await ws.prepare(request)
            async for msg in ws:
                frame = json.loads(msg.data)
                if frame[0] == "CLOSE" and frame[1] == "control-older-1":
                    done.set()
                    await ws.close()
                elif frame[0] == "REQ" and frame[1].startswith("control"):
                    sub, filt = frame[1], frame[2]
                    if sub != "control":
                        older_reqs.append(filt)
                    since = filt.get("since", 0)
                    until = filt.get("until")
                    limit = filt.get("limit", CONTROL_PAGE)
                    matched = [
                        e
                        for e in events
                        if e["created_at"] >= since and (until is None or e["created_at"] <= until)
                    ]
                    matched.sort(key=lambda e: e["created_at"], reverse=True)
                    for e in matched[:limit]:
                        await ws.send_json(["EVENT", sub, e])
                    await ws.send_json(["EOSE", sub])
            return ws

        app = web.Application()
        app.router.add_get("/", relay)
        async with TestServer(app) as server, ClientSession() as session:
            await asyncio.wait_for(follow_once(self.watcher, session, str(server.make_url("/"))), 8)
        self.assertTrue(done.is_set())
        self.assertEqual(len(older_reqs), 1)
        self.assertEqual(set(self.watcher.labels()), expected)

    def test_rejected_control_events_are_remembered_after_signature_check(self):
        bad_hpke = signed(self.wid, PREFIX + encode(b"corrupted-hpke"))
        bad_cmd = signed(self.wid, self.request(2, gateway="0" * 32))
        good_cmd = signed(self.wid, self.request())
        forged_good = {**good_cmd, "sig": "0" * 128}

        # Forged signature must fail before _remember() so it cannot poison seen.
        with self.assertRaises(ValueError):
            self.watcher.event(forged_good, False)
        self.assertNotIn(good_cmd["id"], self.watcher.seen)
        self.watcher.event(good_cmd, False)
        self.assertEqual(self.watcher.labels(), [self.tag])

        # Valid signature with invalid HPKE or rejected command is remembered; no second decrypt.
        with patch("watcher.open_box", wraps=open_box) as decrypt_spy:
            with self.assertRaises(tink.TinkError):
                self.watcher.event(bad_hpke, False)
            self.assertEqual(decrypt_spy.call_count, 1)
            self.assertIn(bad_hpke["id"], self.watcher.seen)
            self.watcher.event(bad_hpke, False)
            self.assertEqual(decrypt_spy.call_count, 1)

            with self.assertRaises(ValueError):
                self.watcher.event(bad_cmd, False)
            self.assertEqual(decrypt_spy.call_count, 2)
            self.assertIn(bad_cmd["id"], self.watcher.seen)
            self.watcher.event(bad_cmd, False)
            self.assertEqual(decrypt_spy.call_count, 2)

    async def test_topic_batch_closed_keeps_websocket_and_other_batches_alive(self):
        tag_a = "a" * 32
        tag_b = "b" * 32
        tag_c = "c" * 32
        tag_live_ctrl = "d" * 32
        box_a = self.seal()
        self.assertTrue(
            self.watcher.command(self.request(owner=encode(os.urandom(32)), tag=tag_a, box=box_a))
        )
        self.assertTrue(
            self.watcher.command(self.request(owner=encode(os.urandom(32)), tag=tag_b))
        )
        self.assertTrue(
            self.watcher.command(self.request(owner=encode(os.urandom(32)), tag=tag_c))
        )

        ctrl_ev = signed(
            self.wid,
            self.request(owner=encode(os.urandom(32)), tag=tag_live_ctrl),
        )
        done = asyncio.Event()
        watch_reqs = []

        async def relay_partial_closed(request):
            ws = web.WebSocketResponse()
            await ws.prepare(request)
            async for msg in ws:
                frame = json.loads(msg.data)
                if frame[:2] == ["REQ", "control"]:
                    await ws.send_json(["EOSE", "control"])
                elif frame[0] == "REQ" and frame[1].startswith("watch-"):
                    sub = frame[1]
                    watch_reqs.append((sub, frame[2]["#h"]))
                    if len(watch_reqs) == 1:
                        await ws.send_json(["EOSE", sub])
                    elif len(watch_reqs) == 2:
                        # Reject the second batch; the first batch and control must stay open.
                        await ws.send_json(["CLOSED", sub, "restricted: too many subscriptions"])
                        await ws.send_json(["EVENT", watch_reqs[0][0], signed(tag_a)])
                        await ws.send_json(["EVENT", "control", ctrl_ev])
                        done.set()
                        await asyncio.sleep(0.05)
                        await ws.close()
            return ws

        app = web.Application()
        app.router.add_get("/", relay_partial_closed)
        with patch("watcher.batches", side_effect=lambda prev, labels: batches(prev, labels, size=2)):
            async with TestServer(app) as server, ClientSession() as session:
                await asyncio.wait_for(
                    follow_once(self.watcher, session, str(server.make_url("/"))), 6
                )
        self.assertTrue(done.is_set())
        self.assertEqual(due(self.watcher), [(self.gid, box_a)])
        self.assertIn(tag_live_ctrl, self.watcher.labels())

        # Also verify that if a rollover batch is CLOSED, the overlapping retired batch is restored
        # rather than closed, keeping live delivery intact.
        w2 = self.make_watcher()
        w2.command(self.request(owner=encode(os.urandom(32)), tag=tag_a, box=box_a))
        add_b = signed(self.wid, self.request(owner=encode(os.urandom(32)), tag=tag_b))
        closed_by_client = []
        rollover_done = asyncio.Event()

        async def relay_rollover_closed(request):
            ws = web.WebSocketResponse()
            await ws.prepare(request)
            first_sub = None
            async for msg in ws:
                frame = json.loads(msg.data)
                if frame[0] == "CLOSE":
                    closed_by_client.append(frame[1])
                elif frame[:2] == ["REQ", "control"]:
                    await ws.send_json(["EOSE", "control"])
                elif frame[0] == "REQ" and frame[1].startswith("watch-"):
                    sub = frame[1]
                    if first_sub is None:
                        first_sub = sub
                        await ws.send_json(["EOSE", sub])
                        await ws.send_json(["EVENT", "control", add_b])
                    else:
                        await ws.send_json(["CLOSED", sub, "restricted: too many subscriptions"])
                        await asyncio.sleep(0.05)
                        await ws.send_json(["EVENT", first_sub, signed(tag_a)])
                        rollover_done.set()
                        await asyncio.sleep(0.05)
                        await ws.close()
            return ws

        app2 = web.Application()
        app2.router.add_get("/", relay_rollover_closed)
        async with TestServer(app2) as server, ClientSession() as session:
            await asyncio.wait_for(follow_once(w2, session, str(server.make_url("/"))), 6)
        self.assertTrue(rollover_done.is_set())
        self.assertEqual(closed_by_client, [])
        self.assertEqual(due(w2), [(self.gid, box_a)])

    def test_limits_of_labels_and_groups(self):
        watch = self.make_watcher(max_labels=2, max_groups=2, max_group=2)
        a, b, c = (os.urandom(16).hex() for _ in range(3))
        mine, theirs, third = (encode(os.urandom(32)) for _ in range(3))

        def add(tag, wake, rev=1, owner=None):
            owner = owner or encode(os.urandom(32))
            return watch.command(self.request(rev, owner=owner, tag=tag, wake=wake))

        mover = encode(os.urandom(32))
        self.assertTrue(add(a, theirs))
        self.assertTrue(add(a, theirs))
        with self.assertRaises(ValueError):
            add(a, theirs)
        # A stranger can fill only a group of their own.
        self.assertTrue(add(a, mine, owner=mover))
        self.assertTrue(add(a, mine))
        with self.assertRaises(ValueError):
            add(a, third)
        # A member always keeps the place, also with a new secret.
        self.assertTrue(add(a, third, rev=2, owner=mover))
        self.assertTrue(add(b, mine))
        with self.assertRaises(ValueError):
            add(c, mine)
        self.assertEqual(set(watch.labels()), {a, b})
        # A request without room gets no code either.
        with self.assertRaises(ValueError):
            watch.command(self.ask(owner=encode(os.urandom(32)), tag=c))
        self.assertFalse(codes(watch))

    def test_marks_are_hidden_and_belong_to_one_chat(self):
        key = member_key(self.wake).public_key_xonly.format()
        self.assertTrue(marked(self.wake, key))
        self.assertFalse(any(marked(os.urandom(32), key) for _ in range(20)))
        # The same values are in WakeTest.kt.
        self.assertTrue(
            marked(
                b"\7" * 32,
                bytes.fromhex("9d0ed57ff38d06ee9b7c85888387601bc599d14340258f4585285dfcdaee668f"),
            )
        )
        hits = sum(marked(self.wake, os.urandom(32)) for _ in range(40000))
        self.assertLess(hits, 40)  # 10 of 40 000 on average

    def test_only_messages_wake(self):
        self.assertTrue(message(mls(1)))
        self.assertTrue(message('~blob {"x":"y"}'))
        proposal, commit = mls(2), mls(3)
        welcome = base64.b64encode(b"\0\1\0\3" + bytes(80)).decode()
        for content in [proposal, commit, welcome, "", "AAEAAg==", "text", "~blob", "é" * 100]:
            self.assertFalse(message(content))
            if content:
                self.watcher.command(self.request(int(time.time() * 1000)))
                self.watcher.event(signed(self.tag, content), True)
        self.assertFalse(due(self.watcher))

    def test_marked_and_unmarked_lanes(self):
        watch = self.watcher
        watch.command(self.request())
        clock = Clock()
        with patch("watcher.time", clock):
            start = clock.now

            def fire(at):
                clock.now = start + at
                return len(due(watch, clock.now))

            def junk():
                watch.event(signed(self.tag, key=stranger(self.wake)), True)

            def member(key=None):
                watch.event(signed(self.tag, key=key or member_key(self.wake)), True)

            # Twenty signals from strangers pass, then one in two minutes.
            passed = 0
            for i in range(40):
                junk()
                passed += fire(i * 15)
            self.assertEqual(passed, 24)
            # A message of a member does not wait for that.
            junk()
            key = member_key(self.wake)
            member(key)
            self.assertEqual(fire(601), 1)
            # It covered the waiting signals too.
            self.assertEqual(fire(5000), 0)
            # The next one comes 15 seconds after the last, once for all messages.
            member()
            self.assertEqual(fire(5000), 1)
            for _ in range(5):
                member()
            self.assertEqual(fire(5014), 0)
            self.assertEqual(fire(5016), 1)
            self.assertEqual(fire(9000), 0)
            # A key works once. Someone who copies it gets the slow lane.
            member(key)
            self.assertFalse(watch.leases[digest(decode(self.token))].quick)

    def test_receipts_of_members_do_not_wake(self):
        watch = self.watcher
        watch.command(self.request())
        self.assertFalse(marked(self.wake, member_key(self.wake).public_key_xonly.format(), QUIET))
        # The same values are in WakeTest.kt.
        self.assertTrue(marked(b"\7" * 32, bytes.fromhex("7bf55268f9048f6b8af0873f784a775374ac9bdaa98c85bd176e001eac1d97f5"), QUIET))
        for _ in range(3):
            watch.event(signed(self.tag, key=member_key(self.wake, QUIET)), True)
        self.assertFalse(due(watch))
        # Someone else in the chat has another secret, so there it is an ordinary event.
        watch.command(self.request(owner=encode(os.urandom(32)), wake=encode(os.urandom(32))))
        watch.event(signed(self.tag, key=member_key(self.wake, QUIET)), True)
        self.assertEqual(len(due(watch)), 1)

    def test_phone_chooses_a_slower_pace_for_a_chat_with_junk(self):
        def hour(watch, clock):
            count = 0
            for _ in range(240):
                clock.now += 15
                watch.event(signed(self.tag, key=self.junk), True)
                self.junk = PrivateKey()
                count += len(due(watch, clock.now))
            return count

        self.junk = PrivateKey()
        for pace, most in [(120, 50), (900, 9), (3600, 2)]:
            watch, clock = self.make_watcher(), Clock()
            with patch("watcher.time", clock):
                watch.command(self.request(pace=pace))
                self.assertIn(hour(watch, clock), range(most - 1, most + 2))
                # Members do not notice.
                clock.now += 15
                watch.event(signed(self.tag, key=member_key(self.wake)), True)
                self.assertEqual(len(due(watch, clock.now)), 1)
                # The ordinary pace returns at once.
                watch.command(self.request(2, pace=120))
                self.assertGreater(hour(watch, clock), 28)

    def test_budget_of_a_chat_that_nobody_opens(self):
        watch, clock = self.watcher, Clock()
        with patch("watcher.time", clock):
            watch.command(self.request())
            count = 0
            for _ in range(24 * 60):
                clock.now += 60
                watch.signal(self.tag, os.urandom(32))
                count += len(due(watch, clock.now))
        self.assertLessEqual(count, 120 + 24 * 6 + 2)

    def test_owner_limits(self):
        watch = self.watcher
        clock = Clock()
        with patch("watcher.time", clock):
            for i in range(1, 11):
                self.assertTrue(watch.command(self.request(i)))
            with self.assertRaises(ValueError):
                watch.command(self.request(11))
            # Removal always works, but switching back and forth is not a way out.
            self.assertTrue(watch.command(self.drop(12)))
            self.assertFalse(watch.labels())
            for command in [self.drop(13), self.request(13)]:
                with self.assertRaises(ValueError):
                    watch.command(command)
            clock.now += 1300
            self.assertTrue(watch.command(self.request(14)))
            # The same for new codes of an active subscription.
            for i in range(15, 18):
                watch.command(self.ask(i, box=self.seal()))
            with self.assertRaises(ValueError):
                watch.command(self.ask(18, box=self.seal()))
            self.assertEqual(len(codes(watch, clock.now)), 1)

    def test_daily_checks_of_the_phone(self):
        """Echo renews a subscription early about once a day, see PushHealth.kt in the app."""
        watch, clock = self.watcher, Clock()
        start, begin = seconds(), clock.now
        hour = 3600
        revision = itertools.count(1)

        def grant():
            now = start + int(clock.now - begin)
            expires = now + 12 * 24 * hour
            return dict(expires=expires, box=self.seal(expires=expires))

        def works():
            clock.now += 200
            watch.signal(self.tag, stranger(self.wake).public_key_xonly.format())
            return due(watch, clock.now) == [(self.gid, live["box"])]

        with (
            patch("watcher.time", clock),
            patch("watcher.seconds", side_effect=lambda: start + int(clock.now - begin)),
        ):
            live = grant()
            self.assertTrue(watch.command(self.request(next(revision), **live)))
            for day in range(60):
                ask = grant()
                # Every fourth day the first answers are lost. The pauses are the shortest ones.
                lost = [20 / 60, 2, 9, 9] if day % 4 == 3 else []
                for pause in [0, *lost]:
                    clock.now += pause * hour
                    # The Watcher sees a renewal like any other and answers it.
                    self.assertFalse(watch.command(self.ask(next(revision), **ask)))
                    self.assertEqual(
                        codes(watch, clock.now), [(self.gid, ask["box"], self.code(**ask))]
                    )
                    # The old subscription stays as it is.
                    self.assertTrue(works())
                clock.now += hour  # the user has closed Echo before the answer came
                self.assertTrue(works())
                live = ask
                self.assertTrue(watch.command(self.request(next(revision), **live)))
                self.assertTrue(works())
                clock.now += 16 * hour - 1000
            self.assertEqual(watch.labels(), [self.tag])
            # A check does not bring more signals than the chat may have.
            before = watch.leases[digest(decode(self.token))]
            ask = grant()
            watch.command(self.ask(next(revision), **ask))
            watch.command(self.request(next(revision), **ask))
            after = watch.leases[digest(decode(self.token))]
            self.assertEqual((after.long, after.slow), (before.long, before.slow))

    async def test_failed_signals_are_repeated(self):
        watch = self.watcher
        watch.command(self.request())
        clock = Clock()
        forward = AsyncMock(side_effect=[OSError(), Busy(100), None])
        with clock.patch("watcher"):
            watch.event(signed(self.tag), True)
            for pause in [10, 100]:
                await watch.deliver(watch.next_signal(clock.now)[0], forward)
                self.assertIsNone(watch.next_signal(clock.now + pause - 1)[0])
                clock.now += pause + 1
            await watch.deliver(watch.next_signal(clock.now)[0], forward)
            self.assertEqual(forward.await_count, 3)
            self.assertEqual(due(watch, clock.now + 9000), [])
            # A broken connection is tried three times.
            forward.side_effect = OSError()
            watch.event(signed(self.tag), True)
            for _ in range(3):
                clock.now += 1000
                await watch.deliver(watch.next_signal(clock.now)[0], forward)
            self.assertEqual(due(watch, clock.now + 9000), [])

    def test_operator_files_for_tor(self):
        host = "duckduckgogg42xjoc72x3sjasowoarfbgcmvfimaftt6twagswzczad.onion"
        with tempfile.TemporaryDirectory() as folder:
            access = str(Path(folder, "access"))

            def run(*args):
                output = io.StringIO()
                with (
                    contextlib.redirect_stdout(output),
                    patch.object(sys, "argv", ["push.py", *args]),
                ):
                    push_main()
                return output.getvalue().strip()

            run("access", access)
            self.assertEqual(Path(access).stat().st_mode & 0o777, 0o600)
            private = json.loads(Path(access).read_bytes())
            public = json.loads(Path(access + ".public").read_bytes())
            self.assertEqual(public["token"], digest(private["token"].encode()))
            self.assertNotIn(private["token"], str(public))
            line = run("tor-gateway", access + ".public")
            self.assertRegex(line, "^descriptor:x25519:[A-Z2-7]{52}$")
            line = run("tor-watcher", access, host)
            self.assertRegex(line, f"^{host[:56]}:descriptor:x25519:[A-Z2-7]{{52}}$")
            for wrong in ["a" * 56 + ".onion", host[:-7] + ".org"]:
                with self.assertRaises(ValueError):
                    run("tor-watcher", access, wrong)
        for good in [f"http://{host}/v2/push", "https://push.example.org/v2/push"]:
            self.assertEqual(gateway_url(good), good)
        for wrong in [
            "http://push.example.org/v2/push",
            f"http://{host}/v1/push",
            f"http://{host}:81/v2/push",
            f"http://user@{host}/v2/push",
            "http://" + "a" * 56 + ".onion/v2/push",
            "https://push.example.org/v2/push?x",
        ]:
            with self.assertRaises(ValueError):
                gateway_url(wrong)


if __name__ == "__main__":
    unittest.main()
