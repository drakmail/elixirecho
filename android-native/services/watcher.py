"""Observe Nostr #h tags without joining a chat or receiving any MLS keys."""

import asyncio
import json
import os
import random
import sqlite3
import time
from collections import OrderedDict, deque

import aiohttp
import tink
from aiohttp_socks import (
    ProxyConnectionError,
    ProxyConnector,
    ProxyError,
    ProxyTimeoutError,
)
from coincurve import PrivateKey, PublicKeyXOnly
from common import (
    LEASE,
    TAG,
    WATCH,
    canonical,
    decode,
    decryptor,
    digest,
    open_box,
    require,
    seconds,
)

PREFIX = "echo-push:1:"
CONTROL_PAGE = 256
MAX_CONTROL_PAGES = 64
BAD = (ValueError, KeyError, TypeError, OverflowError, IndexError, RecursionError, tink.TinkError)


def auth_event(url, challenge):
    """NIP-42 proof. A fresh, unrelated identity for each challenge."""
    require(isinstance(challenge, str) and 1 <= len(challenge) <= 1024)
    key = PrivateKey()
    public = key.public_key_xonly.format().hex()
    created = seconds()
    tags = [["relay", url], ["challenge", challenge]]
    eid = digest(canonical([0, public, created, 22242, tags, ""]))
    return dict(
        id=eid,
        pubkey=public,
        kind=22242,
        created_at=created,
        tags=tags,
        content="",
        sig=key.sign_schnorr(bytes.fromhex(eid)).hex(),
    )


def verify(event):
    require(
        type(event["kind"]) is int and event["kind"] == 445 and type(event["created_at"]) is int
    )
    require(seconds() - LEASE - 600 <= event["created_at"] <= seconds() + 300)
    require(isinstance(event["content"], str) and len(event["content"]) <= 131072)
    tags = event["tags"]
    require(isinstance(tags, list) and 1 <= len(tags) <= 64)
    label = None
    for tag in tags:
        require(
            isinstance(tag, list) and 1 <= len(tag) <= 32 and all(isinstance(i, str) for i in tag)
        )
        if tag[0] == "h":
            require(label is None and TAG.fullmatch(tag[1]))
            label = tag[1]
        if tag[0] == "expiration":
            require(int(tag[1]) >= seconds())
    require(label and len(event["pubkey"]) == 64 and len(event["sig"]) == 128)
    raw = canonical([0, event["pubkey"], event["created_at"], 445, tags, event["content"]])
    require(digest(raw) == event["id"])
    pub = PublicKeyXOnly(bytes.fromhex(event["pubkey"]))
    require(pub.verify(bytes.fromhex(event["sig"]), bytes.fromhex(event["id"])))
    return label


class Watcher:
    def __init__(
        self,
        keys,
        path,
        gateways,
        capacity=50000,
        new_owner_rate=300,
        new_owner_window=3600,
        max_labels=5000,
        max_per_label=64,
        label_forward_rate=3,
        label_forward_window=30,
    ):
        require(keys["role"] == "watcher")
        require(type(capacity) is int and capacity > 0)
        require(new_owner_rate is None or (type(new_owner_rate) is int and new_owner_rate >= 0))
        require(new_owner_window > 0)
        require(type(max_labels) is int and max_labels > 0)
        require(type(max_per_label) is int and max_per_label > 0)
        require(
            label_forward_rate is None
            or (type(label_forward_rate) is int and label_forward_rate >= 0)
        )
        require(label_forward_window > 0)
        self.control = keys["public"]["id"]
        self.private = decryptor(keys)
        self.gateways = gateways
        self.capacity = capacity
        self.new_owner_rate = new_owner_rate
        self.new_owner_window = new_owner_window
        self.max_labels = max_labels
        self.max_per_label = max_per_label
        self.label_forward_rate = label_forward_rate
        self.label_forward_window = label_forward_window
        self.new_owners = deque()
        self.label_forwards = OrderedDict()
        if path != ":memory:":
            fd = os.open(path, os.O_RDWR | os.O_CREAT, 0o600)
            os.close(fd)
        self.db = sqlite3.connect(path)
        self.db.executescript("""
          PRAGMA secure_delete = ON;
          CREATE TABLE IF NOT EXISTS leases (
            owner TEXT PRIMARY KEY, revision INTEGER NOT NULL, expiry INTEGER NOT NULL,
            label TEXT, gateway TEXT, box TEXT
          );
          CREATE INDEX IF NOT EXISTS topic ON leases(label,expiry);
          CREATE INDEX IF NOT EXISTS cleanup ON leases(expiry);
        """)
        self.seen = OrderedDict()
        self.version = 0

    def labels(self):
        return [
            r[0]
            for r in self.db.execute(
                "SELECT DISTINCT label FROM leases WHERE label IS NOT NULL AND expiry>?",
                (seconds(),),
            )
        ]

    def cleanup(self):
        with self.db:
            if self.db.execute("DELETE FROM leases WHERE expiry<=?", (seconds(),)).rowcount:
                self.version += 1
        if self.label_forwards:
            cutoff = time.monotonic() - self.label_forward_window
            for label in list(self.label_forwards):
                dq = self.label_forwards[label]
                while dq and dq[0] <= cutoff:
                    dq.popleft()
                if not dq:
                    del self.label_forwards[label]

    def command(self, body):
        require(body.startswith(PREFIX) and len(body) <= 8192)
        cmd = open_box(self.private, body[len(PREFIX) :], WATCH)
        require(len(decode(cmd["owner"])) == 32)
        owner = digest(decode(cmd["owner"]))
        now_sec = seconds()
        rev = cmd["revision"]
        require(type(rev) is int and 0 < rev <= (now_sec + 300) * 1000)
        expiry = cmd["expires"]
        require(type(expiry) is int and now_sec < expiry <= now_sec + LEASE + 600)
        label = gateway = box = None
        if cmd["op"] == "set":
            require(set(cmd) == {"owner", "revision", "expires", "op", "tag", "gateway", "box"})
            label, gateway, box = cmd["tag"], cmd["gateway"], cmd["box"]
            require(TAG.fullmatch(label) and label != self.control and gateway in self.gateways)
            require(64 <= len(decode(box)) <= 4096)
        else:
            require(cmd["op"] == "drop" and set(cmd) == {"owner", "revision", "expires", "op"})
            # A drop may be seen first when replaying the control stream.
            # Keep only a hash and revision until all older commands expire.
            expiry = now_sec + LEASE + 600
        deleted = False
        now = None
        with self.db:
            old = self.db.execute(
                "SELECT revision,label,expiry FROM leases WHERE owner=?", (owner,)
            ).fetchone()
            if old and rev <= old[0]:
                return False
            if not old:
                now = time.monotonic()
                if self.new_owner_rate is not None:
                    while self.new_owners and now - self.new_owners[0] >= self.new_owner_window:
                        self.new_owners.popleft()
                    require(len(self.new_owners) < self.new_owner_rate)
                deleted = bool(
                    self.db.execute("DELETE FROM leases WHERE expiry<=?", (now_sec,)).rowcount
                )
                require(
                    self.db.execute("SELECT count(*) FROM leases").fetchone()[0] < self.capacity
                )
            if label is not None:
                same_active_label = old is not None and old[1] == label and old[2] > now_sec
                if not same_active_label:
                    if not deleted:
                        deleted = bool(
                            self.db.execute(
                                "DELETE FROM leases WHERE expiry<=?", (now_sec,)
                            ).rowcount
                        )
                    label_count = self.db.execute(
                        "SELECT count(*) FROM leases WHERE label=? AND expiry>?",
                        (label, now_sec),
                    ).fetchone()[0]
                    require(label_count < self.max_per_label)
                    if label_count == 0:
                        distinct_labels = self.db.execute(
                            "SELECT count(DISTINCT label) FROM leases WHERE label IS NOT NULL AND expiry>?",
                            (now_sec,),
                        ).fetchone()[0]
                        if old is not None and old[1] is not None and old[2] > now_sec:
                            old_label_count = self.db.execute(
                                "SELECT count(*) FROM leases WHERE label=? AND expiry>?",
                                (old[1], now_sec),
                            ).fetchone()[0]
                            if old_label_count == 1:
                                distinct_labels -= 1
                        require(distinct_labels < self.max_labels)
            self.db.execute(
                "INSERT OR REPLACE INTO leases VALUES (?,?,?,?,?,?)",
                (owner, rev, expiry, label, gateway, box),
            )
        if not old and self.new_owner_rate is not None:
            self.new_owners.append(now)
        if deleted or not old or old[1] != label:
            self.version += 1
        return True

    def event(self, event, live, allowed=None):
        label = verify(event)
        require(allowed is None or label in allowed)
        eid = event["id"]
        if label == self.control:
            if eid in self.seen:
                self.seen.move_to_end(eid)
                return []
            self._remember(eid)
            self.command(event["content"])
            return []
        # Ignore replayed history and old signed events. Deduplicate across
        # relays only after EOSE, so a slow relay can't mask a live event.
        if not live or event["created_at"] < seconds() - 120:
            return []
        if eid in self.seen:
            self.seen.move_to_end(eid)
            return []
        self._remember(eid)
        now = time.monotonic()
        if self.label_forward_rate is not None:
            if self.label_forward_rate == 0:
                return []
            dq = self.label_forwards.get(label)
            if dq is not None:
                cutoff = now - self.label_forward_window
                while dq and dq[0] <= cutoff:
                    dq.popleft()
                if not dq:
                    del self.label_forwards[label]
                elif len(dq) >= self.label_forward_rate:
                    self.label_forwards.move_to_end(label)
                    return []
        jobs = list(
            self.db.execute(
                "SELECT gateway, box FROM leases WHERE label=? AND expiry>? LIMIT ?",
                (label, seconds(), self.max_per_label),
            )
        )
        if jobs and self.label_forward_rate is not None:
            dq = self.label_forwards.get(label)
            if dq is None:
                dq = deque()
                self.label_forwards[label] = dq
                if len(self.label_forwards) > self.max_labels:
                    self.label_forwards.popitem(last=False)
            else:
                self.label_forwards.move_to_end(label)
            dq.append(now)
        return jobs

    def _remember(self, eid):
        self.seen[eid] = None
        self.seen.move_to_end(eid)
        if len(self.seen) > 50000:
            self.seen.popitem(last=False)


def batches(previous, labels, size=1000):
    """Keep full, unaffected subscriptions open while the set of chats changes."""
    wanted = set(labels)
    kept = [tuple(tag for tag in block if tag in wanted) for block in previous]
    remaining = sorted(wanted.difference(tag for part in kept for tag in part))
    result = []
    pos = 0
    for block in kept:
        extra = remaining[pos : pos + size - len(block)]
        pos += len(extra)
        if block or extra:
            result.append(block + tuple(extra))
    result.extend(tuple(remaining[i : i + size]) for i in range(pos, len(remaining), size))
    return result


async def follow_once(watcher, session, url, queue):
    async with session.ws_connect(url, heartbeat=45, max_msg_size=160000) as ws:
        control_since = seconds() - LEASE - 600
        control_page = ""
        control_pages = 0
        control_until = None
        control_limit = CONTROL_PAGE
        control_oldest = None
        control_count = 0
        control_seq = 0

        async def request_control(name, through, size):
            nonlocal control_page, control_pages, control_until, control_limit, control_oldest, control_count
            control_page = name
            control_pages += 1
            control_until = through
            control_limit = size
            control_oldest = None
            control_count = 0
            filt = {"#h": [watcher.control], "kinds": [445], "since": control_since, "limit": size}
            if through is not None:
                filt["until"] = through
            await ws.send_json(["REQ", name, filt])

        await request_control("control", None, CONTROL_PAGE)
        current = -1
        seq = 0
        sync_at = 0
        topics = {}
        retired = {}
        live = set()
        auth_id = None
        auth_at = -10
        deadline = 0
        auth_deadline = 0
        while not ws.closed:
            now = time.monotonic()
            if (deadline and now > deadline) or (auth_deadline and now > auth_deadline):
                return
            if not deadline and not auth_deadline and current != watcher.version and now >= sync_at:
                current = watcher.version
                sync_at = now + 1
                wanted = batches(topics.values(), watcher.labels())
                by_block = {block: sub for sub, block in topics.items()}
                active = {}
                for block in wanted:
                    sub = by_block.get(block)
                    if sub is None:
                        seq += 1
                        sub = f"watch-{seq}"
                        filters = [
                            {"kinds": [445], "#h": block[i : i + 100], "since": seconds()}
                            for i in range(0, len(block), 100)
                        ]
                        await ws.send_json(["REQ", sub, *filters])
                    active[sub] = block
                retired = {sub: block for sub, block in topics.items() if sub not in active}
                topics = active
                deadline = now + 45
            # During a rollover the old filters still feed live events.
            if deadline and live.issuperset(topics):
                for sub in retired:
                    await ws.send_json(["CLOSE", sub])
                    live.discard(sub)
                retired.clear()
                deadline = 0
            try:
                message = await ws.receive(timeout=1)
            except TimeoutError:
                continue
            if message.type != aiohttp.WSMsgType.TEXT:
                break
            try:
                data = json.loads(message.data)
                require(isinstance(data, list) and len(data) >= 2)
                kind, sub = data[:2]
                require(isinstance(sub, str))
                if kind == "AUTH" and time.monotonic() - auth_at >= 5:
                    proof = auth_event(url, sub)
                    auth_id = proof["id"]
                    auth_at = time.monotonic()
                    await ws.send_json(["AUTH", proof])
                elif kind == "OK" and sub == auth_id:
                    if len(data) < 3:
                        continue
                    auth_id = None
                    if data[2] is not True:
                        return
                    if control_page and control_page != "control":
                        await ws.send_json(["CLOSE", control_page])
                    control_since = seconds() - LEASE - 600
                    control_pages = 0
                    await request_control("control", None, CONTROL_PAGE)
                    for sid in [*topics, *retired]:
                        await ws.send_json(["CLOSE", sid])
                    topics.clear()
                    retired.clear()
                    live.clear()
                    deadline = auth_deadline = sync_at = 0
                    current = -1
                elif kind == "CLOSED" and (
                    sub == "control"
                    or (control_page and sub == control_page)
                    or sub in topics
                    or sub in retired
                ):
                    reason = str(data[2]) if len(data) > 2 else ""
                    if auth_id is None and not reason.startswith("auth-required:"):
                        if sub != "control" and control_page and sub == control_page:
                            control_page = ""
                            continue
                        if sub in retired:
                            retired.pop(sub, None)
                            live.discard(sub)
                            continue
                        if sub in topics:
                            closed_block = set(topics.pop(sub))
                            live.discard(sub)
                            for rsub in list(retired):
                                if closed_block.intersection(retired[rsub]):
                                    topics[rsub] = retired.pop(rsub)
                            continue
                        return
                    auth_deadline = time.monotonic() + 15
                elif kind == "EOSE" and control_page and sub == control_page:
                    if sub != "control":
                        await ws.send_json(["CLOSE", sub])
                    control_page = ""
                    if (
                        control_count >= control_limit
                        and control_oldest is not None
                        and control_pages < MAX_CONTROL_PAGES
                    ):
                        if control_until is None or control_oldest < control_until:
                            control_seq += 1
                            await request_control(
                                f"control-older-{control_seq}", control_oldest, CONTROL_PAGE
                            )
                        elif control_limit < 512:
                            control_seq += 1
                            await request_control(
                                f"control-older-{control_seq}", control_oldest, 2 * control_limit
                            )
                        elif control_oldest > control_since:
                            control_seq += 1
                            await request_control(
                                f"control-older-{control_seq}", control_oldest - 1, CONTROL_PAGE
                            )
                elif kind == "EOSE" and sub in topics:
                    live.add(sub)
                elif kind == "EVENT":
                    if len(data) < 3:
                        continue
                    is_control = sub == "control" or (control_page and sub == control_page)
                    allowed = (
                        (watcher.control,) if is_control else topics.get(sub, retired.get(sub))
                    )
                    if allowed is None:
                        continue
                    event = data[2]
                    if control_page and sub == control_page and isinstance(event, dict):
                        created = event.get("created_at")
                        tags = event.get("tags")
                        if (
                            type(event.get("kind")) is int
                            and event["kind"] == 445
                            and type(created) is int
                            and isinstance(tags, list)
                            and any(
                                isinstance(t, list)
                                and len(t) >= 2
                                and t[0] == "h"
                                and t[1] == watcher.control
                                for t in tags
                            )
                            and control_since <= created
                            and (control_until is None or created <= control_until)
                        ):
                            control_count += 1
                            control_oldest = (
                                created if control_oldest is None else min(control_oldest, created)
                            )
                    jobs = watcher.event(event, sub in live, allowed)
                    for job in jobs:
                        if not queue.full():
                            queue.put_nowait(job)
            except BAD:
                continue


async def observe(watcher, relays, forward):
    """Share relay handling between real operators and the disposable lab."""
    q = asyncio.Queue(maxsize=10000)
    async with aiohttp.ClientSession(cookie_jar=aiohttp.DummyCookieJar()) as nostr:

        async def follow(url):
            while True:
                try:
                    await follow_once(watcher, nostr, url, q)
                except (OSError, aiohttp.ClientError, TimeoutError):
                    pass
                await asyncio.sleep(random.uniform(4, 15))

        async def send():
            while True:
                gateway, box = await q.get()
                try:
                    if gateway in watcher.gateways:
                        await forward(gateway, box)
                except (
                    OSError,
                    aiohttp.ClientError,
                    TimeoutError,
                    ProxyConnectionError,
                    ProxyError,
                    ProxyTimeoutError,
                ):
                    # Fail closed if Tor is unavailable. The next message can
                    # wake the phone without retaining a durable activity log.
                    pass
                finally:
                    q.task_done()

        async def cleanup():
            while True:
                watcher.cleanup()
                await asyncio.sleep(60)

        async with asyncio.TaskGroup() as group:
            for url in relays:
                group.create_task(follow(url))
            for _ in range(8):
                group.create_task(send())
            group.create_task(cleanup())


async def serve(keys, db, relays, gateways, socks):
    watcher = Watcher(keys, db, gateways)
    try:
        # Only the operator maps a gateway ID to a URL. DNS and HTTPS both go
        # through the configured Tor proxy. There is no fallback.
        async with aiohttp.ClientSession(
            connector=ProxyConnector.from_url(socks, rdns=True),
            cookie_jar=aiohttp.DummyCookieJar(),
            timeout=aiohttp.ClientTimeout(total=45),
        ) as outgoing:

            async def forward(gateway, box):
                async with outgoing.post(
                    gateways[gateway], json={"box": box}, allow_redirects=False
                ) as response:
                    response.release()

            await observe(watcher, relays, forward)
    finally:
        watcher.db.close()
