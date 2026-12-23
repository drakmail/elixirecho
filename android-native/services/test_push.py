"""Offline regression tests. All identities are ephemeral and localhost only."""

import asyncio
import contextlib
import io
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, patch

import http_ece
import tink
from aiohttp import ClientSession, web
from aiohttp.test_utils import TestServer
from chain_test import relay_roundtrip
from coincurve import PrivateKey, PublicKeyXOnly
from common import (
    DELIVERY,
    LEASE,
    WATCH,
    canonical,
    decode,
    decryptor,
    digest,
    encode,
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
from push import main as push_main
from push import same_operator
from watcher import CONTROL_PAGE, PREFIX, Watcher, batches, follow_once


def signed(tag, content, age=0):
    key = PrivateKey()
    pub = key.public_key_xonly.format().hex()
    ts = seconds() - age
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


class PushFixture(unittest.IsolatedAsyncioTestCase):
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
        self.watcher = Watcher(self.w, ":memory:", {self.gid: True})
        self.addCleanup(self.watcher.db.close)

    def seal(self, **change):
        return seal(self.g["public"], {**self.sub, **change}, DELIVERY)

    def request(self, rev=1, drop=False, **changes):
        cmd = dict(
            owner=self.token, revision=rev, expires=seconds() + 3600, op="drop" if drop else "set"
        )
        if not drop:
            cmd.update(box=self.box, gateway=self.gid, tag=self.tag)
        cmd.update(changes)
        return PREFIX + seal(self.w["public"], cmd, WATCH)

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
        register = signed(self.wid, self.request())
        self.assertFalse(self.watcher.event(register, False))
        self.assertEqual(self.watcher.labels(), [self.tag])
        self.assertFalse(self.watcher.event(signed(self.tag, "ciphertext", age=160), True))
        event = signed(self.tag, "ciphertext")
        with self.assertRaises(ValueError):
            self.watcher.event({**event, "content": "wrong"}, True)
        with self.assertRaises(ValueError):
            self.watcher.event(event, True, [self.wid])
        self.assertFalse(self.watcher.event(event, False))
        self.assertEqual(self.watcher.event(event, True), [(self.gid, self.box)])
        self.assertFalse(self.watcher.event(event, True))
        with patch("watcher.seconds", return_value=seconds() + 4000):
            self.watcher.cleanup()
            self.assertFalse(self.watcher.labels())

    async def test_fresh_events_use_one_existing_subscription(self):
        grants = [
            signed(self.wid, self.request()),
            signed(self.wid, self.request(owner=encode(os.urandom(32)), tag=os.urandom(16).hex())),
        ]
        first = await relay_roundtrip(self.watcher, grants, signed(self.tag, "first"))
        second = await relay_roundtrip(self.watcher, [], signed(self.tag, "second"))
        self.assertEqual(first, (self.gid, self.box))
        self.assertEqual(first, second)

    def test_only_owner_can_rotate_and_drop(self):
        watch = self.watcher
        first = self.request()
        self.assertTrue(watch.command(first))
        # Another participant knows the tag but never receives the lease secret.
        self.assertTrue(watch.command(self.request(2, True, owner=encode(os.urandom(32)))))
        self.assertFalse(watch.command(first))
        self.assertEqual(watch.labels(), [self.tag])
        new_box = self.seal()
        self.assertNotEqual(new_box, self.box)
        self.assertTrue(watch.command(self.request(2, box=new_box)))
        self.assertEqual(watch.event(signed(self.tag, "msg"), True), [(self.gid, new_box)])
        self.assertTrue(watch.command(self.request(3, True)))
        self.assertFalse(watch.command(self.request(2)))
        self.assertFalse(watch.labels())
        rows = list(watch.db.execute("SELECT owner,label,gateway,box FROM leases"))
        self.assertTrue(all(r[0] != self.token and r[1:] == (None, None, None) for r in rows))

    def test_drop_first_and_invalid_commands(self):
        self.watcher.command(self.request(100, True))
        self.assertFalse(self.watcher.command(self.request(88)))
        self.assertFalse(self.watcher.labels())
        for invalid in [
            dict(gateway="0" * 32),
            dict(expires=seconds() - 1),
            dict(tag=self.wid),
            dict(expires=seconds() + LEASE + 1000),
            dict(owner="wrong"),
            dict(extra="x"),
        ]:
            with self.assertRaises(ValueError):
                self.watcher.command(self.request(101, **invalid))
        with self.assertRaises(tink.TinkError):
            open_box(decryptor(self.w), self.box, DELIVERY)
        with self.assertRaises(tink.TinkError):
            open_box(decryptor(self.g), self.box, WATCH)

    def test_webpush_plaintext_is_constant(self):
        first = encrypted_signal(self.sub)
        self.assertNotEqual(first, encrypted_signal(self.sub))
        clear = http_ece.decrypt(
            first, private_key=self.phone, auth_secret=decode(self.sub["auth"])
        )
        self.assertEqual(clear, b"echo:v1")
        self.assertEqual(
            set(open_box(decryptor(self.g), self.box, DELIVERY)),
            {"auth", "p256dh", "endpoint", "expires", "gateway"},
        )

    async def test_coalesce_and_rate_limit(self):
        send = AsyncMock(return_value=True)
        service = Gateway(self.g, send, capacity=1)
        with patch("gateway.secrets.randbelow", return_value=3) as choose:
            service.accept(dict(box=self.box))
            service.accept(dict(box=self.seal()))
            with self.assertRaises(web.HTTPTooManyRequests):
                service.accept(dict(box=self.seal(endpoint=self.sub["endpoint"] + "2")))
            await service.drain()
            service.accept(dict(box=self.box))
            choose.assert_called_once_with(10001)
        send.assert_awaited_once_with(self.sub)
        self.assertEqual(service.stats, dict(combined=2, sent=1, failed=0))
        self.assertFalse(service.pending)
        self.assertNotIn(self.sub["endpoint"], str(service.cooldown))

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

    async def test_gone_cache_cannot_block_another_phone(self):
        send = AsyncMock(side_effect=[SubscriptionGone(), SubscriptionGone(), True])
        service = Gateway(self.g, send, jitter=0, capacity=1)
        with patch("gateway.time") as clock:
            for i in range(3):
                clock.monotonic.return_value = 100 + 25 * i
                service.accept(dict(box=self.seal(endpoint=self.sub["endpoint"] + str(i))))
                await service.drain()
                self.assertLessEqual(len(service.gone), 1)
        self.assertEqual(service.stats["sent"], 1)
        self.assertEqual(service.stats["failed"], 2)

    async def test_service_distinguishes_expired_and_temporary_failures(self):
        for status in [404, 410, 429, 503, 201]:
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

    async def test_reject_redirects_tokens_and_metadata(self):
        app = make_server(self.g, "mailto:tests@example.org", 0)
        bad = [
            dict(box=self.box, tag=self.tag),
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
                async with client.post(server.make_url("/v1/push"), json=value) as res:
                    self.assertEqual(res.status, 400)

    async def test_disposable_lab_uses_catalog_and_never_logs_addresses(self):
        output = io.StringIO()
        sent = asyncio.Event()

        async def transmit(sub):
            self.assertEqual(self.sub, sub)
            sent.set()
            return True

        async def relay(request):
            socket = web.WebSocketResponse()
            await socket.prepare(request)
            async for msg in socket:
                frame = json.loads(msg.data)
                if frame[:2] == ["REQ", "control"]:
                    await socket.send_json(["EVENT", "control", signed(self.wid, self.request())])
                    await socket.send_json(["EOSE", "control"])
                elif frame[0] == "REQ" and self.tag in frame[2]["#h"]:
                    await socket.send_json(["EOSE", frame[1]])
                    await socket.send_json(["EVENT", frame[1], signed(self.tag, "new")])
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
        self.assertEqual(gateway.stats["sent"], 1)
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
        q = asyncio.Queue()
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
                    await ws.send_json(["EVENT", sub, signed(self.tag, "history")])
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
                    live = signed(self.tag, "live")
                    await ws.send_json(["EVENT", old, live])
                    await ws.send_json(["EOSE", sub])
                    await ws.send_json(["EVENT", sub, live])
                    done.set()
                    await ws.close()
            return ws

        app = web.Application()
        app.router.add_get("/", relay)
        async with TestServer(app) as server, ClientSession() as session:
            await asyncio.wait_for(follow_once(w, session, str(server.make_url("/")), q), 6)
        self.assertTrue(done.is_set())
        self.assertEqual(q.qsize(), 1)
        self.assertEqual(q.get_nowait(), (self.gid, self.box))

    async def test_control_pagination_backfill_and_live_stays_open(self):
        total = CONTROL_PAGE + 10
        base = seconds()
        events = []
        expected = set()
        for i in range(total):
            tag = os.urandom(16).hex()
            expected.add(tag)
            ev = signed(
                self.wid,
                self.request(owner=encode(os.urandom(32)), tag=tag, box=self.box),
                age=i,
            )
            # Ensure strictly descending timestamps for pagination across pages.
            ts = base - i
            ev["created_at"] = ts
            ev["tags"] = [["h", self.wid], ["expiration", str(ts + LEASE)]]
            key = PrivateKey()
            pub = key.public_key_xonly.format().hex()
            ev["pubkey"] = pub
            ev["id"] = digest(canonical([0, pub, ts, 445, ev["tags"], ev["content"]]))
            ev["sig"] = key.sign_schnorr(bytes.fromhex(ev["id"])).hex()
            events.append(ev)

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
        q = asyncio.Queue()
        async with TestServer(app) as server, ClientSession() as session:
            await asyncio.wait_for(follow_once(self.watcher, session, str(server.make_url("/")), q), 8)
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
            tag = os.urandom(16).hex()
            key = PrivateKey()
            pub = key.public_key_xonly.format().hex()
            content = self.request(owner=encode(os.urandom(32)), tag=tag, box=self.box)
            tags = [["h", self.wid], ["expiration", str(ts + LEASE)]]
            eid = digest(canonical([0, pub, ts, 445, tags, content]))
            events.append(
                dict(
                    id=eid,
                    kind=445,
                    pubkey=pub,
                    created_at=ts,
                    tags=tags,
                    content=content,
                    sig=key.sign_schnorr(bytes.fromhex(eid)).hex(),
                )
            )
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
        q = asyncio.Queue()
        async with TestServer(app) as server, ClientSession() as session:
            await asyncio.wait_for(follow_once(self.watcher, session, str(server.make_url("/")), q), 8)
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
        w2 = Watcher(self.w, ":memory:", {self.gid: True})
        self.addCleanup(w2.db.close)
        async with TestServer(app2) as server, ClientSession() as session:
            await asyncio.wait_for(follow_once(w2, session, str(server.make_url("/")), q), 6)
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
        q = asyncio.Queue()
        async with TestServer(app) as server, ClientSession() as session:
            await asyncio.wait_for(follow_once(self.watcher, session, str(server.make_url("/")), q), 3)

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

    def test_expired_lease_cleanup_frees_capacity_on_demand(self):
        watch = Watcher(self.w, ":memory:", {self.gid: True}, capacity=1)
        self.addCleanup(watch.db.close)
        now = seconds()
        with patch("watcher.seconds", return_value=now):
            self.assertTrue(watch.command(self.request(expires=now + 60)))
        later = now + 120
        new_tag = os.urandom(16).hex()
        with patch("watcher.seconds", return_value=later):
            self.assertTrue(
                watch.command(
                    self.request(
                        owner=encode(os.urandom(32)), tag=new_tag, expires=later + 3600
                    )
                )
            )
            self.assertEqual(watch.labels(), [new_tag])

    def test_new_owner_rate_limit_allows_existing_owner_updates(self):
        watch = Watcher(self.w, ":memory:", {self.gid: True}, new_owner_rate=2, new_owner_window=60)
        self.addCleanup(watch.db.close)
        with patch("watcher.time.monotonic", return_value=100.0):
            self.assertTrue(watch.command(self.request(rev=1)))
            self.assertTrue(
                watch.command(
                    self.request(rev=1, owner=encode(os.urandom(32)), tag=os.urandom(16).hex())
                )
            )
            with self.assertRaises(ValueError):
                watch.command(
                    self.request(rev=1, owner=encode(os.urandom(32)), tag=os.urandom(16).hex())
                )
            # Updating an existing owner is unaffected by the new-owner rate limit.
            self.assertTrue(watch.command(self.request(rev=2, box=self.seal())))
        with patch("watcher.time.monotonic", return_value=161.0):
            self.assertTrue(
                watch.command(
                    self.request(rev=1, owner=encode(os.urandom(32)), tag=os.urandom(16).hex())
                )
            )

    async def test_control_pagination_survives_invalid_control_events(self):
        # Page 1 has CONTROL_PAGE events total, including invalid HPKE, invalid command,
        # and invalid signature events; older valid leases live on page 2.
        total = CONTROL_PAGE + 5
        base = seconds()
        events = []
        expected = set()
        for i in range(total):
            ts = base - i
            key = PrivateKey()
            pub = key.public_key_xonly.format().hex()
            tags = [["h", self.wid], ["expiration", str(ts + LEASE)]]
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
            eid = digest(canonical([0, pub, ts, 445, tags, content]))
            sig = key.sign_schnorr(bytes.fromhex(eid)).hex()
            if i == 3:
                sig = "0" * 128
            events.append(
                dict(
                    id=eid,
                    kind=445,
                    pubkey=pub,
                    created_at=ts,
                    tags=tags,
                    content=content,
                    sig=sig,
                )
            )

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
        q = asyncio.Queue()
        async with TestServer(app) as server, ClientSession() as session:
            await asyncio.wait_for(follow_once(self.watcher, session, str(server.make_url("/")), q), 8)
        self.assertTrue(done.is_set())
        self.assertEqual(len(older_reqs), 1)
        self.assertEqual(set(self.watcher.labels()), expected)

    def test_rejected_control_events_are_remembered_after_signature_check(self):
        bad_hpke = signed(self.wid, PREFIX + encode(b"corrupted-hpke"))
        bad_cmd = signed(self.wid, self.request(gateway="0" * 32))
        good_cmd = signed(self.wid, self.request())
        forged_good = {**good_cmd, "sig": "0" * 128}

        # Forged signature must fail before _remember() so it cannot poison seen.
        with self.assertRaises(ValueError):
            self.watcher.event(forged_good, False)
        self.assertNotIn(good_cmd["id"], self.watcher.seen)
        self.assertEqual(self.watcher.event(good_cmd, False), [])
        self.assertEqual(self.watcher.labels(), [self.tag])

        # Valid signature with invalid HPKE or rejected command is remembered; no second decrypt.
        with patch("watcher.open_box", wraps=open_box) as decrypt_spy:
            with self.assertRaises(tink.TinkError):
                self.watcher.event(bad_hpke, False)
            self.assertEqual(decrypt_spy.call_count, 1)
            self.assertIn(bad_hpke["id"], self.watcher.seen)
            self.assertEqual(self.watcher.event(bad_hpke, False), [])
            self.assertEqual(decrypt_spy.call_count, 1)

            with self.assertRaises(ValueError):
                self.watcher.event(bad_cmd, False)
            self.assertEqual(decrypt_spy.call_count, 2)
            self.assertIn(bad_cmd["id"], self.watcher.seen)
            self.assertEqual(self.watcher.event(bad_cmd, False), [])
            self.assertEqual(decrypt_spy.call_count, 2)

    def test_per_label_subscription_limit_and_renewals(self):
        watch = Watcher(self.w, ":memory:", {self.gid: True}, max_per_label=2)
        self.addCleanup(watch.db.close)
        now = seconds()
        other_owner = encode(os.urandom(32))
        third_owner = encode(os.urandom(32))
        other_tag = os.urandom(16).hex()

        with patch("watcher.seconds", return_value=now):
            self.assertTrue(watch.command(self.request(rev=1, expires=now + 60)))
            self.assertTrue(
                watch.command(self.request(rev=1, owner=other_owner, expires=now + 3600))
            )
            # Third distinct owner on the same label is rejected.
            with self.assertRaises(ValueError):
                watch.command(
                    self.request(rev=1, owner=third_owner, expires=now + 3600)
                )
            # Existing owner on the same label can still renew/rotate its box.
            rotated_box = self.seal()
            self.assertTrue(
                watch.command(
                    self.request(rev=2, owner=other_owner, box=rotated_box, expires=now + 3600)
                )
            )
            # Another label still accepts subscriptions, but switching onto the full label fails.
            self.assertTrue(
                watch.command(
                    self.request(rev=1, owner=third_owner, tag=other_tag, expires=now + 3600)
                )
            )
            with self.assertRaises(ValueError):
                watch.command(
                    self.request(rev=2, owner=third_owner, tag=self.tag, expires=now + 3600)
                )

        # Once one lease on self.tag expires, a new subscriber is allowed on demand.
        later = now + 120
        with patch("watcher.seconds", return_value=later):
            self.assertTrue(
                watch.command(
                    self.request(
                        rev=1, owner=encode(os.urandom(32)), tag=self.tag, expires=later + 3600
                    )
                )
            )
            # Even if extra rows exist in SQLite, event() caps returned jobs to max_per_label.
            watch.db.execute(
                "INSERT INTO leases VALUES (?,?,?,?,?,?)",
                ("extra-row", 1, later + 3600, self.tag, self.gid, self.box),
            )
            ev = signed(self.tag, "hello")
            ev["created_at"] = later
            key = PrivateKey()
            pub = key.public_key_xonly.format().hex()
            ev["pubkey"] = pub
            ev["tags"] = [["h", self.tag], ["expiration", str(later + LEASE)]]
            ev["id"] = digest(canonical([0, pub, later, 445, ev["tags"], ev["content"]]))
            ev["sig"] = key.sign_schnorr(bytes.fromhex(ev["id"])).hex()
            jobs = watch.event(ev, True)
            self.assertEqual(len(jobs), 2)

    def test_per_label_forwarding_rate_limit(self):
        watch = Watcher(
            self.w,
            ":memory:",
            {self.gid: True},
            label_forward_rate=2,
            label_forward_window=30,
        )
        self.addCleanup(watch.db.close)
        other_tag = os.urandom(16).hex()
        other_box = self.seal()
        self.assertTrue(watch.command(self.request(rev=1)))
        self.assertTrue(
            watch.command(
                self.request(rev=1, owner=encode(os.urandom(32)), tag=other_tag, box=other_box)
            )
        )

        with patch("watcher.time.monotonic", return_value=100.0):
            self.assertEqual(watch.event(signed(self.tag, "m1"), True), [(self.gid, self.box)])
            self.assertEqual(watch.event(signed(self.tag, "m2"), True), [(self.gid, self.box)])
            # Third event within window is suppressed for this label...
            self.assertEqual(watch.event(signed(self.tag, "m3"), True), [])
            # ...while another label is unaffected.
            self.assertEqual(watch.event(signed(other_tag, "o1"), True), [(self.gid, other_box)])

        # After the window elapses, forwarding resumes for self.tag and cleanup prunes idle state.
        with patch("watcher.time.monotonic", return_value=131.0):
            self.assertEqual(watch.event(signed(self.tag, "m4"), True), [(self.gid, self.box)])
        with patch("watcher.time.monotonic", return_value=200.0):
            watch.cleanup()
            self.assertFalse(watch.label_forwards)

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
                        await ws.send_json(["EVENT", watch_reqs[0][0], signed(tag_a, "ping")])
                        await ws.send_json(["EVENT", "control", ctrl_ev])
                        done.set()
                        await asyncio.sleep(0.05)
                        await ws.close()
            return ws

        app = web.Application()
        app.router.add_get("/", relay_partial_closed)
        q = asyncio.Queue()
        with patch("watcher.batches", side_effect=lambda prev, labels: batches(prev, labels, size=2)):
            async with TestServer(app) as server, ClientSession() as session:
                await asyncio.wait_for(
                    follow_once(self.watcher, session, str(server.make_url("/")), q), 6
                )
        self.assertTrue(done.is_set())
        self.assertEqual(q.qsize(), 1)
        self.assertEqual(q.get_nowait(), (self.gid, box_a))
        self.assertIn(tag_live_ctrl, self.watcher.labels())

        # Also verify that if a rollover batch is CLOSED, the overlapping retired batch is restored
        # rather than closed, keeping live delivery intact.
        w2 = Watcher(self.w, ":memory:", {self.gid: True})
        self.addCleanup(w2.db.close)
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
                        await ws.send_json(["EVENT", first_sub, signed(tag_a, "still-live")])
                        rollover_done.set()
                        await asyncio.sleep(0.05)
                        await ws.close()
            return ws

        app2 = web.Application()
        app2.router.add_get("/", relay_rollover_closed)
        q2 = asyncio.Queue()
        async with TestServer(app2) as server, ClientSession() as session:
            await asyncio.wait_for(follow_once(w2, session, str(server.make_url("/")), q2), 6)
        self.assertTrue(rollover_done.is_set())
        self.assertEqual(closed_by_client, [])
        self.assertEqual(q2.qsize(), 1)
        self.assertEqual(q2.get_nowait(), (self.gid, box_a))

    def test_registration_quotas_and_max_labels(self):
        # Default Watcher enforces tightened hourly new-owner rate and per-label/total-label caps.
        self.assertLessEqual(self.watcher.new_owner_rate, 300)
        self.assertGreaterEqual(self.watcher.new_owner_window, 3600)
        self.assertLessEqual(self.watcher.max_labels, 5000)
        self.assertLessEqual(self.watcher.max_per_label, 64)
        self.assertIsNotNone(self.watcher.label_forward_rate)

        watch = Watcher(self.w, ":memory:", {self.gid: True}, max_labels=2, max_per_label=2)
        self.addCleanup(watch.db.close)
        now = seconds()
        owner1 = encode(os.urandom(32))
        owner2 = encode(os.urandom(32))
        owner3 = encode(os.urandom(32))
        owner4 = encode(os.urandom(32))
        tag1 = os.urandom(16).hex()
        tag2 = os.urandom(16).hex()
        tag3 = os.urandom(16).hex()
        tag4 = os.urandom(16).hex()

        with patch("watcher.seconds", return_value=now):
            self.assertTrue(watch.command(self.request(rev=1, owner=owner1, tag=tag1, expires=now + 60)))
            self.assertTrue(watch.command(self.request(rev=1, owner=owner2, tag=tag2, expires=now + 3600)))
            # Third distinct label is rejected while 2 active labels exist.
            with self.assertRaises(ValueError):
                watch.command(self.request(rev=1, owner=owner3, tag=tag3, expires=now + 3600))
            # Adding another subscriber to an existing active label is still allowed.
            self.assertTrue(watch.command(self.request(rev=1, owner=owner3, tag=tag2, expires=now + 3600)))
            # Moving an owner from a shared label (tag2 still has owner3) to a new label fails.
            with self.assertRaises(ValueError):
                watch.command(self.request(rev=2, owner=owner2, tag=tag3, expires=now + 3600))
            # Moving the sole owner of tag1 to tag3 keeps distinct label count at 2 and succeeds.
            self.assertTrue(watch.command(self.request(rev=2, owner=owner1, tag=tag3, expires=now + 60)))
            self.assertEqual(set(watch.labels()), {tag2, tag3})

        # Once tag3 expires, a new distinct label tag4 is accepted on demand.
        later = now + 120
        with patch("watcher.seconds", return_value=later):
            self.assertTrue(watch.command(self.request(rev=1, owner=owner4, tag=tag4, expires=later + 3600)))
            self.assertEqual(set(watch.labels()), {tag2, tag4})


if __name__ == "__main__":
    unittest.main()
