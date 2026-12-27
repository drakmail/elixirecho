"""Observe Nostr #h tags without joining a chat or receiving any MLS keys."""

import asyncio
import base64
import contextlib
import hashlib
import heapq
import hmac
import itertools
import json
import os
import random
import re
import secrets
import sqlite3
import sys
import time
from collections import OrderedDict, deque
from dataclasses import dataclass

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
    encode,
    open_box,
    require,
    seconds,
)
from limits import Bucket, Busy, Rate, retry_after

PREFIX = "echo-push:2:"
LOUD = b"echo/wake/v1|"
QUIET = b"echo/quiet/v1|"
MARK_BITS = 12
HASH = "[a-f0-9]{64}"
CONTROL_PAGE = 256
MAX_CONTROL_PAGES = 64
PROBE_TTL = 600
CONNECT = 20
GAP = 15
# Marked messages of members.
QUICK = Rate(20, 60)
# Events without a mark come from other clients or from strangers. The text of
# a notification never changes, so late or combined signals lose nothing. A
# phone that has found junk in a chat chooses a slower pace for it.
PACES = {120: Rate(20, 120), 900: Rate(5, 900), 3600: Rate(1, 3600)}
# The same events over days, in case nobody opens Echo to look at them.
LONG = Rate(120, 600)
CHANGES = Rate(10, 600)
RENEWALS = Rate(3, 3600)
BAD = (ValueError, KeyError, TypeError, OverflowError, IndexError, RecursionError, tink.TinkError)
NETWORK = (
    OSError,
    aiohttp.ClientError,
    TimeoutError,
    ProxyConnectionError,
    ProxyError,
    ProxyTimeoutError,
)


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


def lease_id(label, gateway, expiry, box):
    return digest(f"{label}|{gateway}|{expiry}|{box}".encode())


def marked(wake, pubkey, kind=LOUD):
    """Members choose the one-time key of an event so that this hash starts with 12 zero bits.

    Anyone without the secret of the chat sees an ordinary random key. A
    stranger hits the mark once in 4096 events and does not learn when. The
    other kind of mark is for receipts and reactions, which wake nobody.
    """
    mac = hmac.digest(wake, kind + pubkey, "sha256")
    return int.from_bytes(mac[:4]) >> (32 - MARK_BITS) == 0


def message(content):
    """Whether an event may hold a message, judged by the public header of MLS.

    Handshakes change the keys of a chat, about once a day for each member. They
    need no notification, and anything else is not readable by any client.
    """
    if content.startswith("~blob "):
        return True
    try:
        head = base64.b64decode(content[:88], validate=True)
        require(head[:4] == b"\0\1\0\2" and head[4] < 64)
        return head[4 + 1 + head[4] + 8] == 1
    except (ValueError, IndexError):
        return False


@dataclass(slots=True, eq=False)
class Lease:
    owner: str
    revision: int
    expiry: int
    label: str
    gateway: str
    box: str
    wake: bytes
    pace: int
    # Only in memory. At most one signal waits for each lease.
    fast: float = 0
    slow: float = 0
    long: float = 0
    free: float = 0
    changes: float = 0
    asked: float = 0
    due: float | None = None
    quick: bool = False
    tries: int = 0


@dataclass(slots=True, eq=False)
class Probe:
    """Ask the phone behind an envelope to confirm that it wants these signals."""

    owner: str
    gateway: str
    box: str
    code: str
    added: float
    tries: int = 0


class Lottery:
    """New requests wait here. Under a flood each has the same chance, old or new."""

    def __init__(self, capacity):
        self.capacity = capacity
        self.items = []
        self.index = {}

    def __len__(self):
        return len(self.items)

    def add(self, probe):
        at = self.index.get(probe.owner)
        if at is None and len(self.items) >= self.capacity:
            at = secrets.randbelow(len(self.items))
            del self.index[self.items[at].owner]
        if at is None:
            at = len(self.items)
            self.items.append(probe)
        self.items[at] = probe
        self.index[probe.owner] = at

    def draw(self):
        at = secrets.randbelow(len(self.items))
        probe, last = self.items[at], self.items.pop()
        del self.index[probe.owner]
        if last is not probe:
            self.items[at] = last
            self.index[last.owner] = at
        return probe


class Watcher:
    def __init__(
        self,
        keys,
        path,
        gateways,
        capacity=50000,
        max_labels=5000,
        max_groups=256,
        max_group=256,
        jitter=10,
        probes=5,
    ):
        require(keys["role"] == "watcher" and jitter >= 0 and probes > 0)
        require(min(capacity, max_labels, max_groups, max_group) > 0)
        self.control = keys["public"]["id"]
        self.private = decryptor(keys)
        self.secret = hashlib.sha256(b"echo/push/v2/code|" + keys["secret"].encode()).digest()
        self.gateways = gateways
        self.capacity = capacity
        self.max_labels = max_labels
        self.max_groups = max_groups
        self.max_group = max_group
        self.jitter = jitter
        self.leases = {}
        self.dropped = {}
        self.chats = {}  # label -> secret of the chat -> owner -> lease
        self.expires = 0  # no record expires earlier
        self.seen = OrderedDict()
        self.marks = OrderedDict()
        self.heap = []
        self.order = itertools.count()
        self.ready = OrderedDict()
        self.renewals = OrderedDict()
        self.fresh = Lottery(2000)
        self.renewal_rate = Bucket(30, 1 / probes)
        self.fresh_rate = Bucket(30, 1 / probes)
        self.paused = {}
        self.synced = set()
        self.wakeups = asyncio.Event()
        self.probes = asyncio.Event()
        self.version = 0
        self.open(path)

    def open(self, path):
        if path != ":memory:":
            fd = os.open(path, os.O_RDWR | os.O_CREAT, 0o600)
            os.fchmod(fd, 0o600)
            os.close(fd)
        self.db = sqlite3.connect(path)
        # Version 1 had no confirmed addresses, so nothing in it can be used.
        self.db.executescript("""
          PRAGMA journal_mode = WAL;
          PRAGMA synchronous = NORMAL;
          PRAGMA secure_delete = ON;
          DROP TABLE IF EXISTS leases;
          DROP TABLE IF EXISTS grants;
          CREATE TABLE IF NOT EXISTS phones (
            owner TEXT PRIMARY KEY, revision INTEGER NOT NULL, expiry INTEGER NOT NULL,
            label TEXT, gateway TEXT, box TEXT, wake BLOB, pace INTEGER
          );
          CREATE INDEX IF NOT EXISTS expiry ON phones(expiry);
          CREATE TABLE IF NOT EXISTS state (name TEXT PRIMARY KEY, value INTEGER NOT NULL);
        """)
        row = self.db.execute("SELECT value FROM state WHERE name='alive'").fetchone()
        self.alive = row[0] if row else 0
        for row in self.db.execute("SELECT * FROM phones WHERE expiry>?", (seconds(),)):
            if row[3] is None:
                self.dropped[row[0]] = (*row[1:3], 0)
            else:
                self.link(Lease(*row))

    def link(self, lease):
        self.leases[lease.owner] = lease
        groups = self.chats.setdefault(lease.label, {})
        if not groups:
            self.version += 1
        groups.setdefault(lease.wake, {})[lease.owner] = lease

    def unlink(self, owner):
        lease = self.leases.pop(owner, None)
        if lease is None:
            return
        lease.due = None
        groups = self.chats[lease.label]
        del groups[lease.wake][owner]
        if not groups[lease.wake]:
            del groups[lease.wake]
        if not groups:
            del self.chats[lease.label]
            self.ready.pop(lease.label, None)
            self.version += 1

    def labels(self):
        self.expire()
        return list(self.chats)

    def expire(self):
        now = seconds()
        if self.expires > now:
            return
        for owner in [k for k, lease in self.leases.items() if lease.expiry <= now]:
            self.unlink(owner)
        self.dropped = {k: v for k, v in self.dropped.items() if v[1] > now}
        with self.db:
            self.db.execute("DELETE FROM phones WHERE expiry<=?", (now,))
        dates = [lease.expiry for lease in self.leases.values()]
        self.expires = min([now + 3600, *dates, *(v[1] for v in self.dropped.values())])

    def cleanup(self):
        self.expire()
        if self.synced:
            self.alive = seconds()
            with self.db:
                self.db.execute("INSERT OR REPLACE INTO state VALUES ('alive',?)", (self.alive,))
        # Labels of removed leases must not stay in the write-ahead log.
        self.db.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchall()

    def save(self, owner, revision, expiry, *lease):
        """Without a lease this is only a note that the owner has removed it."""
        with self.db:
            self.db.execute(
                "INSERT OR REPLACE INTO phones VALUES (?,?,?,?,?,?,?,?)",
                (owner, revision, expiry, *(lease or [None] * 5)),
            )
        self.expires = min(self.expires, expiry)

    def proof(self, owner, lease):
        return hmac.new(self.secret, f"{owner}|{lease}".encode(), hashlib.sha256).digest()[:16]

    def code(self, owner, label, gateway, expiry, box):
        """Sent through Gateway and Google, so only this phone can return it.

        Nothing has to be stored for a request that is never confirmed. The
        first part lets the phone find its request. It depends on the envelope
        alone, because Gateway could test a guess about the label.
        """
        return encode(
            hashlib.sha256(box.encode()).digest()[:6]
            + self.proof(owner, lease_id(label, gateway, expiry, box))
        )

    def command(self, body, live=True):
        require(body.startswith(PREFIX) and len(body) <= 8192)
        cmd = open_box(self.private, body[len(PREFIX) :], WATCH)
        require(len(decode(cmd["owner"])) == 32)
        owner = digest(decode(cmd["owner"]))
        now = seconds()
        rev = cmd["revision"]
        require(type(rev) is int and 0 < rev < 2**62)
        expiry = cmd["expires"]
        require(type(expiry) is int and now < expiry <= now + LEASE + 600)
        names = {"op", "owner", "revision", "expires"}
        self.expire()
        clock = time.monotonic()
        old = self.leases.get(owner)
        last, _, changes = (
            (old.revision, 0, old.changes) if old else self.dropped.get(owner, (0, 0, 0))
        )
        if rev <= last:
            return False
        if cmd["op"] == "drop":
            require(set(cmd) == names | {"lease", "code"} and re.fullmatch(HASH, cmd["lease"]))
            require(hmac.compare_digest(decode(cmd["code"])[6:], self.proof(owner, cmd["lease"])))
            # An active subscription can always be removed.
            require(old or CHANGES.ready(changes, clock) <= clock)
            # Notes about subscriptions that were never seen take places like any others.
            require(last or len(self.leases) + len(self.dropped) < self.capacity)
            # A drop may be seen first when replaying the control stream.
            # Keep only a hash and revision until all older commands expire.
            expiry = now + LEASE + 600
            self.unlink(owner)
            self.dropped[owner] = (rev, expiry, CHANGES.spend(changes, clock))
            self.save(owner, rev, expiry)
            return True
        require(cmd["op"] == "set")
        names |= {"tag", "gateway", "box", "wake", "pace"}
        require(set(cmd) in (names, names | {"code"}))
        label, gateway, box, wake = cmd["tag"], cmd["gateway"], cmd["box"], decode(cmd["wake"])
        require(TAG.fullmatch(label) and label != self.control and gateway in self.gateways)
        require(64 <= len(decode(box)) <= 4096 and len(wake) == 32)
        pace = cmd["pace"]
        require(type(pace) is int and pace in PACES)
        code = self.code(owner, label, gateway, expiry, box)
        if "code" not in cmd:
            # An old request from the history of a relay was answered long ago.
            require(live and self.room(old, label, wake))
            if old:
                require(RENEWALS.ready(old.asked, clock) <= clock)
                old.asked = RENEWALS.spend(old.asked, clock)
            self.ask(Probe(owner, gateway, box, code, clock))
            return False
        require(isinstance(cmd["code"], str) and hmac.compare_digest(cmd["code"], code))
        require(self.room(old, label, wake))
        require(CHANGES.ready(changes, clock) <= clock)
        lease = Lease(owner, rev, expiry, label, gateway, box, wake, pace)
        lease.changes = CHANGES.spend(changes, clock)
        waiting = False
        if old:
            lease.fast, lease.long, lease.free = old.fast, old.long, old.free
            lease.slow = old.slow if pace == old.pace else 0
            lease.asked = old.asked
            waiting = old.due is not None
            self.unlink(owner)
        self.dropped.pop(owner, None)
        self.link(lease)
        if waiting:
            self.schedule(lease, old.quick, clock)
        self.save(owner, rev, expiry, label, gateway, box, wake, pace)
        return True

    def room(self, old, label, wake):
        """An existing subscription always keeps its place in its chat.

        The limit of a chat counts each secret separately. A stranger who only
        knows the label cannot take the places of members.
        """
        if old and old.label == label:
            return True
        if old is None and len(self.leases) + len(self.dropped) >= self.capacity:
            return False
        groups = self.chats.get(label)
        if groups is None:
            return len(self.chats) < self.max_labels
        if wake not in groups:
            return len(groups) < self.max_groups
        return len(groups[wake]) < self.max_group

    def ask(self, probe):
        if probe.owner in self.leases:
            self.renewals[probe.owner] = probe  # a repeated request keeps its turn
        else:
            self.fresh.add(probe)
        self.probes.set()

    def ask_again(self, probe):
        if probe.owner not in self.fresh.index and probe.owner not in self.renewals:
            self.ask(probe)

    def next_probe(self, now):
        """A confirmation to send, or the time to wait for one."""
        wait = 3600
        for waiting, rate in ((self.renewals, self.renewal_rate), (self.fresh, self.fresh_rate)):
            while len(waiting):
                if (at := rate.ready(now)) > now:
                    wait = min(wait, at - now)
                    break
                probe = (
                    waiting.draw() if waiting is self.fresh else waiting.popitem(last=False)[1]
                )
                if now - probe.added < PROBE_TTL:
                    rate.take(now)
                    return probe, 0
        return None, wait

    def event(self, event, live, allowed=None):
        # Relays repeat each other. Only checked events are remembered, so a
        # copy with a known ID needs no second look at its signature.
        if isinstance(event, dict) and event.get("id") in self.seen:
            return
        label = verify(event)
        require(allowed is None or label in allowed)
        if label == self.control:
            self._remember(self.seen, event["id"])
            self.command(event["content"], live or event["created_at"] > seconds() - PROBE_TTL)
            return
        # Ignore replayed history and old signed events. Deduplicate across
        # relays only after EOSE, so a slow relay can't mask a live event.
        if not live or event["created_at"] < seconds() - 120:
            return
        self._remember(self.seen, event["id"])
        if message(event["content"]):
            self.signal(label, bytes.fromhex(event["pubkey"]))

    def _remember(self, items, key):
        items[key] = None
        if len(items) > 50000:
            items.popitem(last=False)

    def signal(self, label, pubkey):
        now = time.monotonic()
        # Honest clients never use a key twice.
        new = pubkey not in self.marks
        for wake, group in self.chats.get(label, {}).items():
            quick = new and marked(wake, pubkey)
            if quick:
                self._remember(self.marks, pubkey)
            elif marked(wake, pubkey, QUIET):
                continue
            for lease in group.values():
                self.schedule(lease, quick, now)

    def schedule(self, lease, quick, now):
        if lease.due is not None and (lease.quick or not quick):
            return
        if quick:
            at = QUICK.ready(lease.fast, now)
        else:
            at = max(PACES[lease.pace].ready(lease.slow, now), LONG.ready(lease.long, now))
        # Each phone gets its own delay, so that Gateway and Google do not see
        # the phones of one chat at the same moment.
        self.plan(lease, max(at, lease.free) + random.uniform(0, self.jitter), quick)

    def plan(self, lease, at, quick):
        lease.quick = quick
        if lease.due is not None and lease.due <= at:
            return
        lease.due = at
        heapq.heappush(self.heap, (at, next(self.order), lease))
        self.wakeups.set()

    def next_signal(self, now):
        """A lease to signal, or the time to wait for one. Chats take turns."""
        while self.heap and (self.heap[0][0] <= now or self.heap[0][2].due != self.heap[0][0]):
            at, _, lease = heapq.heappop(self.heap)
            if lease.due == at:
                self.ready.setdefault(lease.label, deque()).append(lease)
        while self.ready:
            label, queue = self.ready.popitem(last=False)
            lease = queue.popleft()
            if queue:
                self.ready[label] = queue
            if lease.due is None or lease.expiry <= seconds():
                continue
            if lease.quick:
                lease.fast = QUICK.spend(lease.fast, now)
            else:
                lease.slow = PACES[lease.pace].spend(lease.slow, now)
                lease.long = LONG.spend(lease.long, now)
            lease.free = now + GAP
            lease.due = None
            return lease, 0
        return None, self.heap[0][0] - now if self.heap else 3600

    async def next(self, find, changed):
        while True:
            changed.clear()
            item, wait = find(time.monotonic())
            if item:
                changed.set()  # let another worker look for more
                return item
            with contextlib.suppress(TimeoutError):
                await asyncio.wait_for(changed.wait(), wait)

    async def deliver(self, item, forward):
        """Send one signal or confirmation. A failed one is repeated a few times."""
        if item.gateway not in self.gateways:
            return
        code = item.code if isinstance(item, Probe) else None
        wait = self.paused.get(item.gateway, 0) - time.monotonic()
        if wait <= 0:
            try:
                await forward(item.gateway, item.box, code)
                item.tries = 0
                return
            except Busy as busy:
                wait = busy.after
                self.paused[item.gateway] = time.monotonic() + wait
            except NETWORK:
                # Fail closed if Tor is unavailable. There is no other route.
                wait = 10
                item.tries += 1
        if item.tries >= 3:
            item.tries = 0
        elif code is None:
            if self.leases.get(item.owner) is item:
                at = time.monotonic() + wait + random.uniform(0, self.jitter)
                self.plan(item, at, True)
        elif wait <= 60:
            asyncio.get_running_loop().call_later(wait, self.ask_again, item)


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


async def follow_once(watcher, session, url):
    async with (
        asyncio.timeout(CONNECT) as limit,
        session.ws_connect(url, heartbeat=45, max_msg_size=160000) as ws,
    ):
        limit.reschedule(None)
        # A busy relay may only slow down itself.
        budget = Bucket(20000, 1 / 2000)
        control_live = False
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
                    control_live = False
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
                    if sub == "control":
                        control_live = True
                    else:
                        await ws.send_json(["CLOSE", sub])
                    control_page = ""
                    # Commands from before the last shutdown are already in the
                    # database. A flood then cannot hide the new ones for long.
                    if (
                        control_count >= control_limit
                        and control_oldest is not None
                        and control_pages < MAX_CONTROL_PAGES
                        and control_oldest > watcher.alive - 86400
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
                    if not control_page:
                        watcher.synced.add(url)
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
                    is_live = sub == "control" and control_live if is_control else sub in live
                    watcher.event(event, is_live, allowed)
            except BAD:
                pass
            # Buffered frames never wait, so let the other tasks run in between.
            await asyncio.sleep(0 if budget.take() else 0.05)


async def observe(watcher, relays, forward):
    """Share relay handling between real operators and the disposable lab."""
    async with aiohttp.ClientSession(
        cookie_jar=aiohttp.DummyCookieJar(),
        timeout=aiohttp.ClientTimeout(total=None, connect=CONNECT, sock_connect=CONNECT),
    ) as nostr:

        async def follow(url):
            while True:
                try:
                    await follow_once(watcher, nostr, url)
                except (OSError, aiohttp.ClientError, TimeoutError):
                    pass
                watcher.synced.discard(url)
                await asyncio.sleep(random.uniform(4, 15))

        # Registrations have their own workers and never delay a message.
        async def send():
            while True:
                await watcher.deliver(
                    await watcher.next(watcher.next_signal, watcher.wakeups), forward
                )

        async def confirm():
            while True:
                await watcher.deliver(
                    await watcher.next(watcher.next_probe, watcher.probes), forward
                )

        async def cleanup():
            while True:
                watcher.cleanup()
                await asyncio.sleep(60)

        async with asyncio.TaskGroup() as group:
            for url in relays:
                group.create_task(follow(url))
            for _ in range(16):
                group.create_task(send())
            for _ in range(4):
                group.create_task(confirm())
            group.create_task(cleanup())


async def serve(keys, db, relays, gateways, socks):
    """`gateways` maps an identifier to a URL and the token for it."""
    watcher = Watcher(keys, db, gateways)
    warned = {}

    async def forward(gateway, box, code=None):
        url, token = gateways[gateway]
        body = {"box": box} if code is None else {"box": box, "code": code}
        async with outgoing.post(
            url,
            json=body,
            headers={"Authorization": "Bearer " + token},
            allow_redirects=False,
        ) as response:
            response.release()
            if response.status in (429, 503):
                raise Busy(retry_after(response.headers))
            if response.status >= 500:
                raise aiohttp.ClientError
            # Tell the operator about a broken setup, without any subscription data.
            if response.status != 202 and time.monotonic() - warned.get(gateway, -3600) >= 3600:
                warned[gateway] = time.monotonic()
                print(f"Gateway {gateway} answered HTTP {response.status}", file=sys.stderr)

    try:
        # Only the operator maps a gateway ID to a URL. DNS and HTTPS both go
        # through the configured Tor proxy. There is no fallback.
        async with aiohttp.ClientSession(
            connector=ProxyConnector.from_url(socks, rdns=True),
            cookie_jar=aiohttp.DummyCookieJar(),
            timeout=aiohttp.ClientTimeout(total=45),
        ) as outgoing:
            await observe(watcher, relays, forward)
    finally:
        watcher.db.close()
