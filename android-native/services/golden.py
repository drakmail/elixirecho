#!/usr/bin/env python3
"""Record what the Python servers do, as test data for the Go port in `push`.

    python3 golden.py push/testdata/golden.json

Every section is a list of cases with an input and the output of the real code.
test_golden.py computes the outputs again, so neither side can change alone.
The keys in the file are throwaway. Never use them for a server.
"""

import argparse
import asyncio
import base64
import heapq
import itertools
import json
import os
import random
import sys
import time
from pathlib import Path
from unittest.mock import AsyncMock, patch

import http_ece
from aiohttp import ClientSession
from aiohttp.test_utils import TestServer
from coincurve import PrivateKey
from common import (
    DELIVERY,
    LEASE,
    WATCH,
    canonical,
    check_catalog,
    check_operator,
    decode,
    decryptor,
    digest,
    encode,
    new_access,
    new_keys,
    onion_host,
    open_box,
    same_operator,
    seal,
)
from cryptography.hazmat.primitives import serialization as ser
from cryptography.hazmat.primitives.asymmetric import ec
from gateway import CONFIRM, WAKE, Gateway, SubscriptionGone, authorization, make_server
from limits import Bucket, Busy, Rate, retry_after
from push import gateway_url
from test_push import Clock, PushTest, member_key, mls, real_sleep
from tink import hybrid, proto_keyset_format
from watcher import (
    BAD,
    CHANGES,
    LONG,
    LOUD,
    PACES,
    PREFIX,
    QUICK,
    QUIET,
    RENEWALS,
    Lease,
    Watcher,
    auth_event,
    batches,
    lease_id,
    marked,
    message,
    verify,
)

NOW = 1_800_000_000  # simulated time of the recorded cases
CONTEXTS = {"lease": WATCH, "delivery": DELIVERY}
RATES = dict(
    quick=QUICK,
    pace120=PACES[120],
    pace900=PACES[900],
    pace3600=PACES[3600],
    long=LONG,
    changes=CHANGES,
    renewals=RENEWALS,
    wake=WAKE,
    confirm=CONFIRM,
)


def fake(kind, number, size=32):
    """The same short names stand for the same random-looking values in both languages."""
    return bytes.fromhex(digest(f"{kind}{number}".encode()))[:size]


def attempt(work, *args):
    """The result, or None if the code rejects the input."""
    try:
        return work(*args)
    except BAD:
        return None


class SteadyClock(Clock):
    """Tasks that sleep until the same moment wake in the order in which they went to sleep."""

    def __init__(self):
        super().__init__()
        self.order = itertools.count()

    async def sleep(self, delay):
        if delay <= 0:
            return await real_sleep(0)
        wake = asyncio.get_running_loop().create_future()
        heapq.heappush(self.waiting, (self.now + delay, next(self.order), wake))
        await wake


class Golden:
    def __init__(self, keys=None):
        if keys is None:
            access, known = new_access()
            keys = dict(
                watcher=new_keys("watcher", "TEST ONLY Watcher"),
                gateway=new_keys("gateway", "TEST ONLY Gateway"),
                access=access,
                access_public=known,
            )
        self.keys = keys
        self.w, self.g = keys["watcher"], keys["gateway"]
        self.wid, self.gid = self.w["public"]["id"], self.g["public"]["id"]
        self.boxes = dict(lease=decryptor(self.w), delivery=decryptor(self.g))

    # HPKE envelopes

    def padded(self, public, text, context, size=0):
        """Android fills the text up with spaces."""
        handle = proto_keyset_format.parse_without_secret(decode(public["key"]))
        cipher = handle.primitive(hybrid.HybridEncrypt)
        return encode(cipher.encrypt(text.encode().ljust(size), context))

    def make_sealed(self):
        w, g = self.w["public"], self.g["public"]
        text = '{"op":"set","text":"Проверка \\u00e9 \\"\\\\ 👋"}'
        good = self.padded(w, text, WATCH, 3072)
        yield dict(context="lease", box=good)
        yield dict(context="lease", box=self.padded(w, "{}", WATCH))
        yield dict(context="delivery", box=self.padded(g, '{"endpoint":"x"}', DELIVERY, 1536))
        yield dict(context="lease", box=self.padded(w, '{"a":1}', WATCH, 4096))
        for text in ["[]", "1", "null", "", "{", '{"a":1}{}', "{} x"]:
            yield dict(context="lease", box=self.padded(w, text, WATCH, 64))
        yield dict(context="lease", box=self.padded(w, '{"a":1}', WATCH, 4097))
        yield dict(context="lease", box=self.padded(w, "{}", DELIVERY))
        yield dict(context="lease", box=self.padded(g, "{}", WATCH))
        for wrong in ["", good + "=", good[:-1], "!" + good[1:], "\n" + good, good[:40], "A" * 8193]:
            yield dict(context="lease", box=wrong)

    def run_sealed(self, case):
        return attempt(open_box, self.boxes[case["context"]], case["box"], CONTEXTS[case["context"]])

    # Codes and identifiers

    def make_codes(self):
        for i in range(6):
            yield dict(
                owner=encode(fake("owner", i)),
                tag=fake("tag", i, 16).hex(),
                gateway=self.gid,
                expires=NOW + 3600 * i,
                box=encode(fake("box", i, 32) * 3),
            )

    def run_codes(self, case):
        owner = digest(decode(case["owner"]))
        lease = [case[k] for k in ("tag", "gateway", "expires", "box")]
        watcher = Watcher(self.w, ":memory:", {self.gid: True})
        try:
            return dict(owner=owner, lease=lease_id(*lease), code=watcher.code(owner, *lease))
        finally:
            watcher.db.close()

    def make_marks(self):
        for i in range(3):
            wake = fake("wake", i)
            for kind in (LOUD, QUIET):
                key = member_key(wake, kind).public_key_xonly.format()
                yield dict(wake=wake.hex(), pubkey=key.hex())
                yield dict(wake=fake("wake", i + 1).hex(), pubkey=key.hex())
        # The same values are in WakeTest.kt.
        for key in [
            "9d0ed57ff38d06ee9b7c85888387601bc599d14340258f4585285dfcdaee668f",
            "7bf55268f9048f6b8af0873f784a775374ac9bdaa98c85bd176e001eac1d97f5",
        ]:
            yield dict(wake="07" * 32, pubkey=key)

    def run_marks(self, case):
        wake, key = bytes.fromhex(case["wake"]), bytes.fromhex(case["pubkey"])
        return dict(loud=marked(wake, key), quiet=marked(wake, key, QUIET))

    # Events

    def make_messages(self):
        luck = random.Random(3)
        for kind in range(5):
            yield mls(kind)
        yield base64.b64encode(b"\0\1\0\3" + bytes(80)).decode()
        for size in (0, 1, 62, 63, 64, 255):
            yield base64.b64encode(b"\0\1\0\2" + bytes([size]) + b"\1" * 80).decode()
        short = base64.b64encode(b"\0\1\0\2\0" + bytes(8) + b"\1").decode()
        yield from [short, short + "=", short.rstrip("="), short + "\n", "\n" + short]
        yield from ["", "~blob", "~blob ", '~blob {"x":"y"}', "text", "é" * 100, "=", "===="]
        yield from ["AAEAAg==", "AAEAAg=", "AAEAAg", "AAEA" * 30, "A" * 88, "A" * 87 + "é"]
        for _ in range(20):
            yield "".join(luck.choices("AEQg+/=_\n", k=luck.randrange(100)))

    def run_messages(self, case):
        return message(case)

    def make_events(self):
        tag = fake("tag", 0, 16).hex()

        def event(content="", tags=None, ts=NOW, kind=445, repeat=0):
            key = PrivateKey()
            pub = key.public_key_xonly.format().hex()
            tags = [["h", tag]] if tags is None else tags
            eid = digest(canonical([0, pub, ts, kind, tags, content * (repeat or 1)]))
            sig = key.sign_schnorr(bytes.fromhex(eid)).hex()
            result = dict(
                id=eid, kind=kind, pubkey=pub, created_at=ts, tags=tags, content=content, sig=sig
            )
            # Keeps the file short. It is not a part of the event.
            return result | ({"repeat": repeat} if repeat else {})

        good = event("AAEAAg==")
        yield good
        escapes = "".join(map(chr, range(0x20))) + "\"\\/\x7f\x80\u2028\u2029<>&é👋\ufeff\uffff"
        yield event(escapes)
        yield event("x", [["h", tag], ["expiration", str(NOW + 5)], [escapes, escapes], ["x"]])
        yield event("x", repeat=131072)
        yield event("👋", repeat=30000)
        for ts in (NOW - LEASE - 600, NOW - LEASE - 601, NOW + 300, NOW + 301):
            yield event(ts=ts)
        yield event("x", repeat=131073)
        for tags in [
            [],
            [["x", tag]],
            [["h"]],
            [["h", tag], ["h", tag]],
            [["h", tag.upper()]],
            [["h", tag + "\n"]],
            [["h", tag[:-1]]],
            [["h", tag], []],
            [["h", tag], ["x"] * 33],
            [["h", tag], ["x"] * 32],
            [["h", tag, "more"]],
            [["h", tag], *[["x"]] * 64],
            [["h", tag], *[["x"]] * 63],
            [["h", tag], ["expiration"]],
            [["h", tag], ["expiration", str(NOW - 1)]],
            [["h", tag], ["expiration", str(NOW)]],
            [["h", tag], ["expiration", f" +{NOW} "]],
            [["h", tag], ["expiration", "soon"]],
            [["h", tag], ["expiration", "9" * 40]],
            [["h", tag], ["expiration", "-" + "9" * 40]],
        ]:
            yield event(tags=tags)
        yield event(kind=444)
        yield {**good, "content": "AAEAAw=="}
        yield {**good, "sig": "0" * 128}
        yield {**good, "sig": good["sig"].upper()}
        yield {**good, "sig": good["sig"][:-2]}
        yield {**good, "id": good["id"].upper()}
        yield {**good, "pubkey": "f" * 64}
        for name, values in dict(
            kind=[True, 445.0, "445", None],
            created_at=[float(NOW), str(NOW), None, True],
            tags=[None, {}, "h", [["h", tag, 5]], [["h", tag], "x"], [["h", tag], [None]]],
            content=[None, 5, ["x"]],
            id=[None, 5],
            pubkey=[None, 5],
            sig=[None, 5],
        ).items():
            for value in values:
                yield {**good, name: value}
            yield {k: v for k, v in good.items() if k != name}

    def run_events(self, case):
        if "repeat" in case:
            case = {**case, "content": case["content"] * case["repeat"]}
        with patch("watcher.seconds", return_value=NOW):
            return attempt(verify, case)

    def make_auth(self):
        for challenge in ["challenge", 'a"\\\n👋', "x" * 1024]:
            with patch("watcher.seconds", return_value=NOW):
                url = "wss://relay.example.org/path"
                proof = auth_event(url, challenge)
            yield dict(url=url, challenge=challenge, event=proof)

    def run_auth(self, case):
        """A relay checks the signature and the tags."""
        event = case["event"]
        tags = [["relay", case["url"]], ["challenge", case["challenge"]]]
        raw = canonical([0, event["pubkey"], NOW, 22242, tags, ""])
        return digest(raw) == event["id"] and event["tags"] == tags

    def make_batches(self):
        yield dict(size=3, previous=[], labels=[f"{i:02x}" for i in range(8)])
        yield dict(size=3, previous=[["00", "01", "02"], ["03", "04"]], labels=["00", "02", "04"])
        yield dict(size=2, previous=[["00", "01"], ["02"]], labels=["02"])
        yield dict(size=2, previous=[["00", "01"]], labels=[])
        luck = random.Random(4)
        before = []
        for _ in range(20):
            labels = [f"{i:02x}" for i in range(40) if luck.random() < 0.7]
            yield dict(size=5, previous=before, labels=labels)
            before = [list(b) for b in batches([tuple(b) for b in before], labels, 5)]

    def run_batches(self, case):
        blocks = batches([tuple(b) for b in case["previous"]], case["labels"], case["size"])
        return [list(block) for block in blocks]

    # Web Push

    def make_webpush(self):
        for i, code in enumerate([None, "A" * 30]):
            phone = ec.derive_private_key(int.from_bytes(fake("phone", i)) >> 1, ec.SECP256R1())
            yield dict(
                phone=fake("phone", i).hex(),
                key=fake("sender", i).hex(),
                salt=fake("salt", i, 16).hex(),
                auth=encode(fake("auth", i, 16)),
                p256dh=encode(point(phone)),
                code=code,
            )

    def run_webpush(self, case):
        from gateway import encrypted_signal

        key = ec.derive_private_key(int(case["key"], 16) >> 1, ec.SECP256R1())
        salt, real = bytes.fromhex(case["salt"]), http_ece.encrypt
        with (
            patch("gateway.ec.generate_private_key", return_value=key),
            patch("gateway.http_ece.encrypt", lambda text, **kw: real(text, salt=salt, **kw)),
        ):
            body = encrypted_signal(case, case["code"])
        phone = ec.derive_private_key(int(case["phone"], 16) >> 1, ec.SECP256R1())
        clear = http_ece.decrypt(body, private_key=phone, auth_secret=decode(case["auth"]))
        return dict(body=encode(body), clear=clear.decode())

    def make_vapid(self):
        yield "mailto:ops@example.org"
        yield 'https://example.org/"кто\\'

    def run_vapid(self, case):
        """Everything but the signature, which is different each time."""
        key = ser.load_der_private_key(decode(self.g["sign"]), password=None)
        with patch("gateway.seconds", return_value=NOW):
            token, _, public = authorization(key, case).removeprefix("vapid t=").partition(", k=")
        head, claims, signature = token.split(".")
        return dict(
            head=head,
            claims=json.loads(decode(claims)),
            order=list(json.loads(decode(claims))),
            signature=len(decode(signature)),
            public=public,
        )

    # Limits

    def make_rates(self):
        luck = random.Random(6)
        for name, rate in RATES.items():
            times = itertools.accumulate(luck.expovariate(3 / rate.every) for _ in range(60))
            yield dict(name=name, times=[round(1000 + t, 3) for t in times])

    def run_rates(self, case):
        """When each action may start, if every action waits for its turn."""
        rate, state, result = RATES[case["name"]], 0, []
        for now in case["times"]:
            at = rate.ready(state, now)
            state = rate.spend(state, at)
            result.append([round(at, 3), round(state, 3)])
        return result

    def make_retries(self):
        yield from ["5", "0", "1", "3600", "3601", "99999", "99999999", "999999999", "-3", "+3"]
        yield from ["", " 5", "5.0", "1_0", "Wed, 21 Oct 2026 07:28:00 GMT", "9" * 5000, None]

    def run_retries(self, case):
        return retry_after({} if case is None else {"Retry-After": case})

    # Names, catalogs and addresses

    def make_operators(self):
        yield from [*PushTest.GOOD_NAMES, *PushTest.BAD_NAMES, None, 5, "ẞ", "a\x1cb", "\x1cB", "a b"]

    def run_operators(self, case):
        try:
            check_operator(case)
        except ValueError:
            return False
        return True

    def make_same(self):
        yield from [["Alpha", " alpha "], ["Alpha", "Beta"], ["Straße", "STRASSE"], ["ẞ", "ss"]]
        yield from [["Кот", "кОТ"], ["İ", "i"], ["Σ", "ς"], ["K", "k"], ["é", "e\u0301"], ["ﬁ", "FI"]]

    def run_same(self, case):
        return same_operator(*case)

    def make_catalogs(self):
        w, g = self.w["public"], self.g["public"]
        other = new_keys("gateway", "TEST ONLY second")["public"]
        yield dict(watchers=[w], gateways=[g])
        yield dict(gateways=[dict(reversed(g.items())), other], watchers=[w])
        yield dict(watchers=[w], gateways=[])
        yield dict(watchers=[], gateways=[])
        yield dict(watchers=[w])
        yield dict(watchers=[w], gateways=[g], more=[])
        yield dict(watchers=[w, w], gateways=[g])
        yield dict(watchers=[w] * 65, gateways=[g])
        yield dict(watchers=w, gateways=[g])
        yield dict(watchers=[w], gateways=[{**g, "operator": w["operator"].upper()}])
        yield dict(watchers=[w], gateways=[{**g, "operator": w["operator"]}, other])
        yield dict(watchers=[g], gateways=[g])
        yield dict(watchers=[w], gateways=[w])
        raw = decode(g["key"])
        wrong = [raw + b"\0", raw[:-1], raw[:50], raw[:6] + b"\x02" + raw[7:], b"x" * 100]
        for data in wrong:
            changed = {**g, "key": encode(data), "id": digest(data)[:32]}
            yield dict(watchers=[w], gateways=[changed])
        for change in [
            dict(id=w["id"]),
            dict(id="0" * 32),
            dict(key="?"),
            dict(vapid=encode(b"\4" + bytes(64))),
            dict(vapid=g["vapid"][:-4]),
            dict(vapid=5),
            dict(operator="a\u200bb"),
        ]:
            yield dict(watchers=[w], gateways=[{**g, **change}])

    def run_catalogs(self, case):
        text = attempt(lambda: canonical(check_catalog(case)).decode())
        return text

    HOST = "duckduckgogg42xjoc72x3sjasowoarfbgcmvfimaftt6twagswzczad.onion"

    def make_addresses(self):
        host = self.HOST
        yield from [f"http://{host}/v2/push", f"http://{host}:80/v2/push"]
        yield from ["https://push.example.org/v2/push", "https://push.example.org:443/v2/push"]
        yield from [
            "http://push.example.org/v2/push",
            f"http://{host}/v1/push",
            f"http://{host}/v2/push/",
            f"http://{host}:81/v2/push",
            f"http://user@{host}/v2/push",
            f"http://:x@{host}/v2/push",
            "http://" + "a" * 56 + ".onion/v2/push",
            f"http://x.{host}/v2/push",
            "https://push.example.org/v2/push?x",
            "https://push.example.org/v2/push#x",
            "https://push.example.org:8443/v2/push",
            "https:///v2/push",
            "ftp://push.example.org/v2/push",
            "push.example.org/v2/push",
            "",
        ]

    def run_addresses(self, case):
        return attempt(gateway_url, case) is not None

    def make_hosts(self):
        host = self.HOST
        yield from [host, host.upper(), host[:-6], "b" + host[1:], host[:55] + "c.onion", ""]
        yield from ["a" * 56 + ".onion", "x." + host, host + ".", host + "\n"]

    def run_hosts(self, case):
        return onion_host(case)

    # What a Gateway answers

    def make_http(self):
        """One conversation. The order matters, because the limits remember it."""
        token = "Bearer " + self.keys["access"]["token"]
        sub = self.subscription(0)
        box = seal(self.g["public"], sub, DELIVERY)
        kind = {"Authorization": token, "Content-Type": "application/json"}
        code = "A" * 30

        def post(body, headers=kind, method="POST", path="/v2/push"):
            text = body if isinstance(body, str) else json.dumps(body)
            return dict(method=method, path=path, headers=headers, body=text)

        yield post(dict(box=box))
        yield post(dict(box=box, code=code))
        for name in ["", "Bearer", "Bearer ", "Bearer x", token.lower(), token + " ", " " + token]:
            yield post(dict(box=box), {**kind, "Authorization": name})
        yield post(dict(box=box), {**kind, "Authorization": "Basic " + token[7:]})
        yield post(dict(box=box), {**kind, "Authorization": "Bearer  " + token[7:]})
        yield post(dict(box=box), {k: v for k, v in kind.items() if k != "Authorization"})
        for content in ["text/plain", "application/json; charset=utf-8", "Application/JSON", ""]:
            yield post(dict(box=box), {**kind, "Content-Type": content})
        yield post(dict(box=box), path="/v2/push/")
        yield post(dict(box=box), path="/")
        yield post("", method="GET")
        yield post(dict(box=box), path="/v2/push?x=1")
        for body in [
            "",
            "{",
            "null",
            "[]",
            [box],
            {},
            dict(box=None),
            dict(box=5),
            dict(box="bad"),
            dict(box=box, tag="x"),
            dict(box=box, code="short"),
            dict(box=box, code=None),
            dict(box=box, code=code + "\n"),
            dict(box=box, code="?" * 30),
            dict(box=box + "="),
            dict(box="A" * 8193),
            '{"box":"x","box":"' + box + '"}',
            " " * (8192 - len(json.dumps(dict(box=box)))) + json.dumps(dict(box=box)),
            " " * (8193 - len(json.dumps(dict(box=box)))) + json.dumps(dict(box=box)),
        ]:
            yield post(body)
        for change in [
            dict(auth="AA"),
            dict(auth=None),
            dict(gateway=self.wid),
            dict(expires=NOW),
            dict(expires=NOW + 1),
            dict(expires=NOW + LEASE + 600),
            dict(expires=NOW + LEASE + 601),
            dict(expires=str(NOW + 5)),
            dict(p256dh=encode(b"\4" + bytes(64))),
            dict(p256dh=encode(b"\2" + decode(sub["p256dh"])[1:33])),
            dict(more=1),
            *[
                dict(endpoint=dest)
                for dest in [
                    "https://fcm.googleapis.com/fcm/send/a:b._=-",
                    "https://fcm.googleapis.com/wp/" + "a" * 1024,
                    "https://fcm.googleapis.com/wp/" + "a" * 1025,
                    "https://fcm.googleapis.com/wp/",
                    "http://fcm.googleapis.com/wp/test",
                    "https://127.0.0.1/wp/a",
                    "https://fcm.googleapis.com@example.net/wp/test",
                    "https://fcm.googleapis.com/wp/a?x=1",
                    "https://fcm.googleapis.com/wp/../test",
                    "https://fcm.googleapis.com/wp/a\n",
                    "https://FCM.googleapis.com/wp/a",
                    None,
                ]
            ],
        ]:
            yield post(dict(box=seal(self.g["public"], {**sub, **change}, DELIVERY)))
        yield post(dict(box=seal(self.w["public"], sub, DELIVERY)))
        yield post(dict(box=seal(self.g["public"], sub, WATCH)))
        # All confirmations count, and all requests of a known Watcher.
        yield post(dict(box="bad", code=code)) | dict(times=302)
        yield post("[]") | dict(times=140)

    def subscription(self, number):
        phone = ec.derive_private_key(int.from_bytes(fake("phone", number)) >> 1, ec.SECP256R1())
        return dict(
            endpoint=f"https://fcm.googleapis.com/wp/test{number}",
            auth=encode(fake("auth", number, 16)),
            p256dh=encode(point(phone)),
            gateway=self.gid,
            expires=NOW + 13 * 86400,
        )

    def run_http(self, cases):
        async def talk():
            token = self.keys["access_public"]["token"]
            app = make_server(self.g, "mailto:tests@example.org", 0, {token: "one"})
            answers = []
            with (
                patch("gateway.seconds", return_value=NOW),
                patch("limits.time.monotonic", return_value=5000.0),
                patch("gateway.Gateway._send", AsyncMock()),
            ):
                async with (
                    TestServer(app) as server,
                    ClientSession(skip_auto_headers=["Content-Type"]) as client,
                ):
                    for case in (c for c in cases for _ in range(c.get("times", 1))):
                        async with client.request(
                            case["method"],
                            str(server.make_url("/")).rstrip("/") + case["path"],
                            data=case["body"].encode(),
                            headers=case["headers"],
                        ) as reply:
                            answers.append([reply.status, reply.headers.get("Retry-After")])
            return answers

        return asyncio.run(talk())

    # Long random stories with simulated time

    LIMITS = dict(capacity=24, max_labels=5, max_groups=3, max_group=4)

    def make_watcher(self):
        """Commands, events, failures and pauses for a small Watcher."""
        luck = random.Random(7)
        rev = itertools.count(1)
        known = {}

        def lease(owner):
            fields = dict(
                owner=owner,
                tag=luck.randrange(6),
                wake=luck.randrange(4),
                pace=luck.choice([120, 120, 900, 3600]),
                box=luck.randrange(1000),
                expires=luck.choice([600, 7200, 86400, 13 * 86400]),
            )
            return fields

        clock = 0
        for _ in range(1500):
            pause = luck.choice([0, 0, 1, 5, 16, 16, 60, 60, 300, 1300, 5000])
            if luck.random() < 0.005:
                pause = 15 * 86400  # everything expires
            clock += pause
            yield dict(op="wait", pause=pause)
            owner = luck.randrange(40)
            match luck.randrange(14):
                case 0 | 1 | 8:
                    now = lease(owner)
                    now["expires"] += clock
                    known[owner] = now
                    yield dict(op="ask", rev=next(rev), **now)
                case 2 | 3 | 9 if owner in known:
                    yield dict(op="set", rev=next(rev), **known[owner])
                case 4 if owner in known:
                    old = luck.randrange(1, next(rev))
                    yield dict(op="set", rev=old, **known[owner])
                case 5 if owner in known:
                    change = dict(wake=luck.randrange(4), pace=luck.choice([120, 900, 3600]))
                    yield dict(op="set", rev=next(rev), **{**known[owner], **change})
                case 6 if owner in known:
                    other = dict(box=luck.randrange(1000, 2000))
                    yield dict(op="forged", rev=next(rev), **{**known[owner], **other})
                case 7 if owner in known and luck.random() < 0.6:
                    yield dict(op="drop", rev=next(rev), **known[owner])
                case _:
                    # Chat, mark, secret and number of the one-time key
                    kinds = ["junk", "junk", "loud", "quiet"]
                    events = [
                        [luck.randrange(6), luck.choice(kinds), luck.randrange(4), luck.randrange(40)]
                        for _ in range(luck.choice([1, 1, 3, 20]))
                    ]
                    yield dict(op="events", events=events)
            yield dict(op="send", answer=luck.choice(["ok", "ok", "ok", "ok", "busy", "network"]))
            if luck.random() < 0.1:
                yield dict(op="state")

    def member(self, kind, wake, number):
        """A key with the mark of a chat. Found once and then remembered."""
        name = (kind, wake, number)
        if name not in self.members:
            for i in itertools.count():
                key = fake(f"{kind}{wake}.{number}.", i)
                if marked(fake("wake", wake), key, LOUD if kind == "loud" else QUIET):
                    self.members[name] = key
                    break
        return self.members[name]

    def run_watcher(self, cases):
        self.members = {}
        clock = Clock()
        begin = clock.now
        watch = Watcher(self.w, ":memory:", {self.gid: True}, jitter=0, **self.LIMITS)

        def command(case):
            fields = {k: case[k] for k in ("tag", "expires", "box", "wake", "pace")}
            tag, expires = fake("tag", fields["tag"], 16).hex(), NOW + fields["expires"]
            box = encode(fake("box", fields["box"]) * 2)
            owner = encode(fake("owner", case["owner"]))
            code = watch.code(digest(decode(owner)), tag, self.gid, expires, box)
            cmd = dict(op="set", owner=owner, revision=case["rev"], expires=expires)
            if case["op"] == "drop":
                cmd.update(op="drop", lease=lease_id(tag, self.gid, expires, box), code=code)
            else:
                cmd.update(tag=tag, gateway=self.gid, box=box, pace=case["pace"])
                cmd.update(wake=encode(fake("wake", case["wake"])))
                if case["op"] == "forged":
                    code = code[:-1] + ("A" if code[-1] != "A" else "Q")
                if case["op"] != "ask":
                    cmd.update(code=code)
            return attempt(watch.command, PREFIX + seal(self.w["public"], cmd, WATCH))

        async def send(answer):
            sent = []
            error = {"ok": None, "busy": Busy(50), "network": OSError()}[answer]

            async def forward(gateway, box, code=None):
                sent.append([self.numbers[box], code])
                if error:
                    raise error

            while item := watch.next_signal(clock.now)[0]:
                await watch.deliver(item, forward)
            # Codes that have to wait stay in the event loop, so leave them out.
            if watch.paused.get(self.gid, 0) <= clock.now and answer == "ok":
                while item := watch.next_probe(clock.now)[0]:
                    await watch.deliver(item, forward)
            return sorted(sent, key=str)

        async def story():
            result = []
            for case in cases:
                match case["op"]:
                    case "wait":
                        clock.now += case["pause"]
                        continue
                    case "events":
                        for tag, *name in case["events"]:
                            junk = name[0] == "junk"
                            key = fake("junk", name[2]) if junk else self.member(*name)
                            watch.signal(fake("tag", tag, 16).hex(), key)
                        continue
                    case "send":
                        result.append(await send(case["answer"]))
                    case "state":
                        numbers = {fake("tag", i, 16).hex(): i for i in range(6)}
                        rows = "SELECT count(*), count(label), sum(revision) FROM phones"
                        labels = sorted(numbers[label] for label in watch.labels())
                        known = [len(watch.leases), len(watch.dropped)]
                        result.append([labels, known, list(watch.db.execute(rows).fetchone())])
                    case _:
                        result.append(command(case))
            return result

        self.numbers = {encode(fake("box", i) * 2): i for i in range(2000)}
        now = lambda: NOW + int(clock.now - begin)  # noqa: E731
        with patch("watcher.time", clock), patch("watcher.seconds", side_effect=now):
            try:
                return asyncio.run(story())
            finally:
                watch.db.close()

    def make_gateway(self):
        """Signals and codes for a few phones, while Google often refuses."""
        luck = random.Random(8)
        quiet = 0
        for number in range(1500):
            if quiet:
                quiet -= 1
            elif luck.random() < 0.01:
                quiet = 60
            # Fractions keep two requests to Google from meeting at the same moment.
            pause = luck.choice([0, 0, 1, 3, 3, 13, 13, 61, 400]) + number % 97 / 100
            yield dict(op="wait", pause=round(pause, 2))
            yield dict(
                op="push",
                watcher=luck.randrange(2),
                phone=luck.randrange(9),
                grant=luck.randrange(3),
                code=luck.random() < 0.3,
                # What Google says to this phone from now on
                google=luck.choice([40, 1000] if quiet else [0, 0, 0, 0, 0, 0, 1, 2, 3, 30]),
            )
        yield dict(op="wait", pause=9000)

    def run_gateway(self, cases):
        clock = SteadyClock()
        begin = clock.now
        posts, google = [], {}

        async def deliver(sub, code):
            phone = int(sub["endpoint"].removeprefix("https://fcm.googleapis.com/wp/test"))
            posts.append([round(clock.now - begin, 2), phone, code is not None])
            match google[phone]:
                case 0:
                    return True
                case 1:
                    return False
                case 2:
                    raise SubscriptionGone
                case 3:
                    raise OSError
                case after:
                    raise Busy(after)

        async def story():
            service = Gateway(self.g, deliver, jitter=0, capacity=5)
            answers = []
            for case in cases:
                if case["op"] == "wait":
                    await clock.advance(case["pause"])
                    continue
                google[case["phone"]] = case["google"]
                box = f"{case['phone']}.{case['grant']}"
                value = dict(box=box, code="A" * 30) if case["code"] else dict(box=box)
                try:
                    service.accept(value, str(case["watcher"]))
                    answers.append(0)
                except Busy as busy:
                    answers.append(busy.after)
            await service.drain()
            return dict(answers=answers, posts=posts, stats=service.stats)

        def opened(private, box, context):
            return self.subscription(int(box.split(".")[0])) | {"expires": NOW + 14 * 86400}

        with (
            clock.patch("gateway"),
            patch("gateway.seconds", side_effect=lambda: NOW + int(clock.now - begin)),
            patch("gateway.random.uniform", side_effect=lambda low, high: low),
            patch("gateway.open_box", opened),
        ):
            return asyncio.run(story())

    # Whole file

    SECTIONS = (
        "sealed codes marks messages events auth batches webpush vapid rates retries"
        " operators same catalogs addresses hosts"
    ).split()
    STORIES = "http watcher gateway".split()

    def section(self, name, cases):
        run = getattr(self, "run_" + name)
        if name in self.STORIES:
            return dict(cases=cases, result=run(cases))
        return [{"in": case, "out": run(case)} for case in cases]

    def record(self):
        names = (*self.SECTIONS, *self.STORIES)
        return dict(
            warning="THROWAWAY TEST KEYS. Never use them for a server.",
            now=NOW,
            keys=self.keys,
            **{name: self.section(name, list(getattr(self, "make_" + name)())) for name in names},
        )

    @classmethod
    def replay(cls, recorded):
        """The same file, computed again by the present code."""
        golden = cls(recorded["keys"])
        again = dict(recorded)
        for name in cls.SECTIONS:
            again[name] = golden.section(name, [case["in"] for case in recorded[name]])
        for name in cls.STORIES:
            again[name] = golden.section(name, recorded[name]["cases"])
        return again


def point(key):
    return key.public_key().public_bytes(ser.Encoding.X962, ser.PublicFormat.UncompressedPoint)


def dump(data):
    """One case per line, so that a change can be read. Lone surrogates stay escaped."""

    def text(value):
        return json.dumps(value, separators=(",", ":"))

    parts = []
    for name, value in data.items():
        if isinstance(value, list):
            value = "[\n" + ",\n".join(map(text, value)) + "\n]"
        elif isinstance(value, dict) and "cases" in value:
            value = ",\n".join(
                f'"{k}":' + ("[\n" + ",\n".join(map(text, v)) + "\n]" if isinstance(v, list) else text(v))
                for k, v in value.items()
            )
            value = "{" + value + "}"
        else:
            value = text(value)
        parts.append(f'"{name}":{value}')
    return "{" + ",\n".join(parts) + "}\n"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("file", type=Path)
    path = parser.parse_args().file
    start = time.monotonic()
    path.write_text(dump(Golden().record()))
    print(f"{path}: {os.path.getsize(path)} bytes in {time.monotonic() - start:.0f} s", file=sys.stderr)
