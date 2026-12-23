"""Replay known attacks and ordinary talks with both roles together, in simulated time."""

import os
import random
import unittest
from unittest.mock import AsyncMock, patch

from common import decode, digest, encode
from gateway import Gateway
from test_push import Clock, PushBase, member_key, signed
from watcher import BAD, Lottery, Probe


QUICK_LIMIT = 12  # the random delay and two steps of the clock


class AbuseTest(PushBase):
    def setUp(self):
        super().setUp()
        self.clock = Clock()
        self.sent = []
        self.requests = 0

        async def send(sub, code):
            self.sent.append((self.clock.now, sub["endpoint"], code))
            return True

        self.gateway = Gateway(self.g, send, jitter=0)

    async def second(self, watcher):
        """Everything that the workers of both roles would do in a second."""
        for find in (watcher.next_signal, watcher.next_probe):
            while item := find(self.clock.now)[0]:
                self.requests += 1
                value = {"box": item.box}
                if isinstance(item, Probe):
                    value["code"] = item.code
                try:
                    self.gateway.accept(value)
                except BAD:
                    pass
        await self.clock.advance(1)

    def new_phone(self, name):
        """A phone with its own address, chat secret and a confirmed registration."""
        token = encode(os.urandom(32))
        endpoint = "https://fcm.googleapis.com/wp/" + name
        return dict(owner=token, box=self.seal(endpoint=endpoint)), endpoint

    async def test_junk_in_a_public_chat_cannot_drain_or_silence_a_phone(self):
        watch = self.make_watcher(jitter=10)
        with self.clock.patch("watcher"), self.clock.patch("gateway"):
            watch.command(self.request())
            hours = 6
            for _ in range(hours * 3600):
                watch.signal(self.tag, os.urandom(32))
                await self.second(watch)
            # Twenty at once, then thirty an hour until the budget for days is
            # over, and about five that hit the mark by chance.
            self.assertLessEqual(len(self.sent), 120 + 6 * hours + 25)
            self.assertLessEqual(self.requests, 120 + 6 * hours + 25)
            # A message of a member still arrives in seconds.
            await self.clock.advance(61)
            before = len(self.sent)
            started = self.clock.now
            watch.event(signed(self.tag, key=member_key(self.wake)), True)
            for _ in range(75):
                watch.signal(self.tag, os.urandom(32))
                await self.second(watch)
            self.assertGreater(len(self.sent), before)
            self.assertLessEqual(self.sent[before][0] - started, QUICK_LIMIT)

    async def talk(self, pause, share, hours=1):
        """The longest and the usual wait of one phone in a group of four.

        `share` is the part of the messages that come from Echo for Android.
        """
        luck = random.Random(5)
        watch = self.make_watcher(jitter=10)
        keys, endpoint = self.new_phone(os.urandom(4).hex())
        written = []
        with self.clock.patch("watcher"), self.clock.patch("gateway"):
            watch.command(self.request(**keys))
            left = 5
            for _ in range(int(hours * 3600)):
                left -= 1
                if left <= 0:
                    left = luck.expovariate(1 / pause)
                    member = luck.random() < share
                    key = member_key(self.wake).public_key_xonly.format() if member else None
                    watch.signal(self.tag, key or os.urandom(32))
                    written.append(self.clock.now)
                await self.second(watch)
            for _ in range(200):
                await self.second(watch)
        heard = [at for at, to, _ in self.sent if to == endpoint]
        waits = sorted(next(at for at in heard if at >= t) - t for t in written)
        return waits[-1], waits[len(waits) // 2]

    async def test_a_talk_of_a_group_is_heard_in_time(self):
        for pause, share, longest, usual in [
            (45, 1, 45, 12),  # everybody has Android
            (360, 1, 30, 12),
            (45, 0, 135, 60),  # everybody else has another client
            (360, 0, 30, 12),
            (45, 0.25, 135, 60),
        ]:
            with self.subTest(pause=pause, share=share):
                most, middle = await self.talk(pause, share)
                self.assertLessEqual(most, longest)
                self.assertLessEqual(middle, usual)

    async def test_many_chats_share_the_budget_of_one_phone(self):
        watch = self.make_watcher(jitter=10)
        with self.clock.patch("watcher"), self.clock.patch("gateway"):
            tags = [os.urandom(16).hex() for _ in range(20)]
            for tag in tags:
                box = self.seal()
                watch.command(self.request(tag=tag, box=box, owner=encode(os.urandom(32))))
            for _ in range(3600):
                for tag in tags:
                    watch.signal(tag, os.urandom(32))
                await self.second(watch)
        self.assertLessEqual(len(self.sent), 30 + 3600 // 60)

    async def test_strangers_with_real_phones_cannot_take_the_places_of_members(self):
        watch = self.make_watcher(max_group=8, max_groups=4)
        others = [encode(os.urandom(32)) for _ in range(4)]
        refused = 0
        mine = encode(self.wake)
        watch.command(self.request(owner=encode(os.urandom(32)), wake=mine))
        for i in range(100):
            try:
                watch.command(self.request(owner=encode(os.urandom(32)), wake=others[i % 4]))
            except ValueError:
                refused += 1
        self.assertEqual(refused, 100 - 3 * 8)
        for _ in range(7):
            self.assertTrue(watch.command(self.request(owner=encode(os.urandom(32)), wake=mine)))

    async def test_fake_registrations_leave_no_trace_and_cannot_starve_a_phone(self):
        """Ten fake requests a second. A phone asks again every ten minutes."""
        watch = self.make_watcher(jitter=10)
        fake = random.Random(1)
        waited = []
        with self.clock.patch("watcher"), self.clock.patch("gateway"):
            watch.command(self.request())
            for number in range(8):
                keys, endpoint = self.new_phone(f"new{number}")
                started = self.clock.now
                code = None
                while code is None:
                    if int(self.clock.now - started) % 600 == 0:
                        rev = 1 + int(self.clock.now - started)
                        watch.command(self.ask(rev, **keys))
                    for _ in range(10):
                        owner = fake.randbytes(32).hex()
                        watch.ask(Probe(owner, self.gid, "junk", "x" * 30, self.clock.now))
                    await self.second(watch)
                    code = next((c for _, to, c in self.sent if to == endpoint), None)
                waited.append(self.clock.now - started)
                self.assertTrue(watch.command(self.ask(10**6, code=code, **keys)))
        self.assertEqual(len(watch.leases), 9)
        self.assertEqual(watch.db.execute("SELECT count(*) FROM phones").fetchone(), (9,))
        self.assertLess(sum(waited) / len(waited), 3600)

    def test_renewals_do_not_wait_behind_new_requests(self):
        watch = self.watcher
        with patch("watcher.time", self.clock):
            watch.command(self.request())
            for i in range(3000):
                watch.ask(Probe(str(i), self.gid, "junk", "x" * 30, self.clock.now))
            self.assertEqual(len(watch.fresh), 2000)
            box = self.seal()
            watch.command(self.ask(2, box=box))
            self.assertEqual(watch.next_probe(self.clock.now)[0].box, box)

    def test_lottery_is_fair_to_everyone(self):
        wins = 0
        for _ in range(400):
            lottery = Lottery(20)
            lottery.add(Probe("me", "", "", "", 0))
            for i in range(200):
                lottery.add(Probe(str(i), "", "", "", 0))
                if i % 2 == 0 and lottery.draw().owner == "me":
                    wins += 1
                self.assertLessEqual(len(lottery), 20)
                self.assertEqual({p.owner: n for n, p in enumerate(lottery.items)}, lottery.index)
        # One request is drawn for two that come in.
        self.assertGreater(wins, 400 * 0.4)

    async def test_a_broken_gateway_does_not_hold_the_others(self):
        watch = self.watcher
        forward = AsyncMock(side_effect=TimeoutError())
        probe = Probe(digest(decode(self.token)), self.gid, self.box, "x" * 30, self.clock.now)
        with self.clock.patch("watcher"):
            before = self.clock.now
            await watch.deliver(probe, forward)
            self.assertEqual(self.clock.now, before)
            self.assertFalse(watch.fresh.items)


if __name__ == "__main__":
    unittest.main()
