package org.echolinux.android

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class RecoveryTest {
    private class Pairing {
        val a = mobile("Администратор")
        val b = mobile("Борис")
        val c = a.newGroup("Семья")
        val d = b.accept(a.createInvite(c))

        init {
            a.takeEvents()
            a.incoming(b.takeEvents().single())
            b.incoming(a.takeEvents().first())
        }
    }

    @Test
    fun hundredBeforeCommitInEitherOrderSurviveRestart() {
        val p = Pairing()
        val sender = mobile("Даша")
        val room = sender.accept(p.a.createInvite(p.c))
        p.a.takeEvents()
        p.a.incoming(sender.takeEvents().single())
        val (welcome, commit) = p.a.takeEvents()
        sender.incoming(welcome)
        val messages =
            (1..100).map { i ->
                sender.send(room, "msg-$i")
                sender.takeEvents().single()
            }
        for ((events, delay) in
            listOf(messages to 0L, messages.reversed() to 0L, messages.reversed() to 60000L)) {
            val before = Account(p.b.persistent().copy())
            for (e in events) assertTrue(before.incoming(e))
            assertEquals(100, before.chats.single().a("future").length())
            if (delay > 0) {
                for (e in before.chats.single().a("future").objects()) e.put("at", now() - delay)
            }
            val after = Account(before.persistent().copy())
            assertTrue(after.incoming(commit))
            val c = after.chats.single()
            assertEquals((1..100).map { "msg-$it" }, c.history().map { it.s("text") })
            assertEquals(0, c.a("future").length())
            assertFalse(c.has("behind"))
            messages.forEach { assertFalse(after.incoming(it)) }
        }
    }

    @Test
    fun lateRecoveryOfEvictedIdsDoesNotSkipAvailableKeys() {
        val p = Pairing()
        p.a.renew(p.c)
        val commit = p.a.takeEvents().single()
        val count = WAITING_LIMIT + 8
        val packets =
            (1..count).map {
                p.a.send(p.c, "msg-$it")
                p.a.takeEvents().single()
            }
        for (packet in packets.asReversed()) p.b.incoming(packet)
        assertEquals(WAITING_LIMIT, p.d.a("future").length())
        val missing = p.d.a("retryEvents").strings().toSet()
        assertEquals(8, missing.size)
        for (entry in p.d.a("future").objects()) entry.put("at", now() - 60000)
        val restored = Account(p.b.persistent().copy())
        val chat = restored.chats.single()
        restored.incoming(commit)
        val beforeReply = now() + 15000
        assertFalse(chat.readyToDrain(beforeReply))
        restored.drain(chat, beforeReply)
        assertTrue(chat.history().isEmpty())
        // A newest-first answer can itself displace a few later events
        // from the bounded queue. Their IDs must survive another restart.
        for (packet in packets.asReversed().filter { it.s("id") in missing }) {
            assertTrue(restored.incoming(packet))
        }
        val next = Account(restored.persistent().copy())
        val room = next.chats.single()
        val remaining = room.optJSONArray("retryEvents")?.strings().orEmpty().toSet()
        assertEquals(count, room.history().size + remaining.size)
        for (packet in packets.asReversed().filter { it.s("id") in remaining }) {
            assertTrue(next.incoming(packet))
        }
        assertEquals(
            (1..count).map { "msg-$it" }.toSet(),
            room.history().map { it.s("text") }.toSet(),
        )
        assertEquals(count, room.history().size)
        assertFalse(room.has("retryEvents"))
        assertFalse(room.optBoolean("partial"))
    }

    @Test
    fun reverseOrderInCurrentEpochAndMissedEphemeralSignal() {
        val p = Pairing()
        val events =
            (0..70).map {
                p.a.send(p.c, "$it")
                p.a.takeEvents().single()
            }
        for (e in events.reversed()) p.b.incoming(e)
        assertEquals((0..70).map { "$it" }, p.d.history().map { it.s("text") })
        p.a.transmit(p.c, obj("t" to "call"), 0)
        p.a.takeEvents()
        p.a.send(p.c, "После звонка")
        p.b.incoming(p.a.takeEvents().single())
        assertEquals("После звонка", p.d.history().last().s("text"))
        assertFalse(p.d.has("partial"))
        repeat(12) {
            p.a.send(p.c, "Пропуск")
            p.a.takeEvents()
        }
        p.a.send(p.c, "После большого пропуска")
        p.b.incoming(p.a.takeEvents().single())
        val after = now() + REORDER_MS + 10
        assertTrue(p.b.maintenanceDue(p.d, after))
        p.b.maintainChat(p.d, after)
        assertEquals("После большого пропуска", p.d.history().last().s("text"))
        assertTrue(p.d.optBoolean("partial"))
    }

    @Test
    fun byteLimitDoesNotPoisonReplayCacheOrDropValidCommit() {
        val p = Pairing()
        p.a.renew(p.c)
        val commit = p.a.takeEvents().single()
        val events =
            List(64) { index ->
                p.a.transmit(p.c, obj("text" to "$index", "extra" to "a".repeat(82000)))
                p.a.takeEvents().single()
            }
        events.forEach { p.b.incoming(it) }
        assertTrue(p.d.a("future").objects().sumOf { it.s("body").length } <= WAITING_BYTES)
        val retry = p.d.a("retryEvents").strings()
        assertTrue(retry.isNotEmpty())
        val after = Account(p.b.persistent().copy())
        for (e in events.filter { it.s("id") in retry }) assertFalse(after.seen(e))
        after.incoming(commit)
        for (e in events) after.incoming(e)
        val c = after.chats.single()
        assertTrue(!c.has("retryEvents"))
        assertEquals((0..63).map { "$it" }, c.history().map { it.s("text") })
    }

    @Test
    fun missingCommitRejoinSurvivesRestartAndRejectsUnexpectedReply() {
        val p = Pairing()
        p.a.renew(p.c)
        p.a.takeEvents()
        p.a.send(p.c, "Пропущенная эпоха")
        p.b.incoming(p.a.takeEvents().single())
        val time = now() + RECOVER_MS + 1
        assertFalse(p.b.maintenanceDue(p.d, time - 15000))
        p.b.profile("Борис", "clear")
        assertFalse(p.b.maintenanceDue(p.d, time))
        p.b.profile("Борис", "tor")
        p.b.maintainChat(p.d, time)
        assertFalse(p.b.maintenanceDue(p.d, time + 30000))
        assertFalse(p.b.canSend(p.d))
        assertTrue(p.a.incoming(p.b.takeEvents().single()))
        val (_, welcome) = p.a.takeEvents()
        val restored = Account(p.b.persistent().copy())
        val c = restored.chats.single()
        val wt = Wire.destination(welcome)
        assertTrue(wt in restored.subscriptions())
        assertTrue(
            runCatching { restored.incoming(Wire.packet(wt, randomBytes(80).b64())) }.isFailure
        )
        assertTrue(restored.incoming(welcome))
        assertFalse(wt in restored.subscriptions())
        assertTrue(c.optBoolean("partial"))
        assertTrue(restored.canSend(c))
        restored.send(c, "На связи")
        assertTrue(p.a.incoming(restored.takeEvents().single()))
        assertEquals("На связи", p.c.history().last().s("text"))
    }

    @Test
    fun lostWelcomeRequiresRecoveryBeforeSending() {
        val p = Pairing()
        p.b.renew(p.d)
        p.a.incoming(p.b.takeEvents().single())
        p.b.incoming(p.a.takeEvents().first())
        assertFalse(p.b.writable(p.d))
        p.b.maintainChat(p.d, now() + RECOVER_MS + 1)
        assertTrue(p.a.incoming(p.b.takeEvents().single()))
        p.b.incoming(p.a.takeEvents().last())
        assertTrue(p.b.writable(p.d))
        assertFalse(p.d.has("behind"))
    }

    @Test
    fun dailyRefreshAdminAndMemberPausedNetworkAndSafetyChange() {
        val p = Pairing()
        val time = now() + ROTATION_MS + 2
        p.b.profile("Борис", "clear")
        p.b.maintainChat(p.d, time)
        assertTrue(p.b.data.a("queue").length() == 0)
        p.b.profile("Борис", "tor")
        p.b.maintainChat(p.d, time)
        assertFalse(p.b.maintenanceDue(p.d, time + 10))
        p.a.incoming(p.b.takeEvents().single())
        p.b.incoming(p.a.takeEvents().last())
        p.d.put("verified", true)
        p.a.maintainChat(p.c, now() + ROTATION_MS + 1)
        p.b.incoming(p.a.takeEvents().single())
        assertTrue(p.d.optBoolean("verified"))
        assertTrue(p.b.canSend(p.d))
        val other = mobile("Иван")
        other.accept(p.a.createInvite(p.c))
        p.a.takeEvents()
        p.a.incoming(other.takeEvents().single())
        p.b.incoming(p.a.takeEvents().last())
        assertFalse(p.d.optBoolean("verified"))
        assertTrue(p.d.optBoolean("verifyAgain"))
        assertTrue(runCatching { p.b.send(p.d, "Только знакомым") }.isFailure)
        assertFalse(p.b.project().chats.single().callable)
    }

    @Test
    fun largeEnvelopeBacklogRetriesWhileSubscribedAndHonorsDownloadBudget() {
        val downloads = RelayDownloads()
        val labels = setOf("room")
        assertFalse(downloads.reserve("A", "room", 0, false))
        assertEquals(listOf("A"), downloads.pending(labels, 1))
        assertTrue(downloads.reserve("A", "room", 2, true))
        assertFalse(downloads.reserve("A", "room", 3, true))
        downloads.done("A", false, 10)
        assertTrue(downloads.pending(labels, 60000).isEmpty())
        assertEquals(listOf("A"), downloads.pending(labels, 60010))
        assertTrue(downloads.reserve("A", "room", 60010, true))
        downloads.done("A", true, 60012)
        repeat(28) {
            assertTrue(downloads.reserve("packet-$it", "room", 60100, true))
            downloads.done("packet-$it", true, 60200)
        }
        assertFalse(downloads.reserve("waiting", "room", 60300, true))
        assertTrue(downloads.pending(labels, 60400).isEmpty())
        assertEquals(listOf("waiting"), downloads.pending(labels, 600002))
        assertTrue(downloads.pending(setOf("other-room"), 600003).isEmpty())
        repeat(650) { downloads.reserve("busy-$it", "room", 610000, false) }
        assertEquals(512, downloads.pending(labels, 610000).size)
        downloads.disconnect()
        assertTrue(downloads.pending(labels, 610000).isEmpty())
    }

    @Test
    fun untrustedAttachmentAttributesAreNotStored() {
        val (meta, cipher) =
            Blobs.pack(
                randomBytes(128),
                obj(
                    "name" to "../a.txt",
                    "mime" to "text/plain",
                    "payload" to "a".repeat(100000),
                ),
            )
        val safe = "https://nostr.download/" + meta.s("x")
        meta.put("urls", arr("https://untrusted.invalid/x", safe))
        val reduced = Blobs.attachment(meta)
        assertEquals("a.txt", reduced.s("name"))
        assertEquals(listOf(safe), reduced.a("urls").strings())
        assertFalse(reduced.has("payload"))
        assertArrayEquals(Blobs.unpack(meta, cipher), Blobs.unpack(reduced, cipher))
    }

    @Test
    fun failedTransactionLeavesOriginalMessagesAndRatchetIntact() {
        val p = Pairing()
        p.a.send(p.c, "Исходный текст")
        val old = p.a.persistent().toString()
        val trial = p.a.candidate()
        val c = trial.chats.single()
        trial.change(c, c.history().single().s("uid"), "edit", "Не сохранено")
        trial.takeEvents()
        assertEquals(old, p.a.persistent().toString())
        val original = p.a.outbox().single()
        p.b.incoming(original)
        p.a.expire(now() + 31L * ROTATION_MS)
        val failed = p.c.history().single()
        assertTrue(failed.optBoolean("failed"))
        p.a.retryLine(p.c, failed.s("uid"))
        assertFalse(p.c.history().single().has("failed"))
        p.b.incoming(p.a.takeEvents().single())
        assertEquals(1, p.d.history().size)
    }

    @Test
    fun skippedFlagSetWhenLostGenZeroCausesEviction() {
        val p = Pairing()
        val events =
            (0..11).map { i ->
                p.a.send(p.c, "msg-$i")
                p.a.takeEvents().single()
            }
        for (i in 1..9) assertTrue(p.b.incoming(events[i]))
        assertFalse(p.d.optBoolean("partial"))
        assertTrue(p.b.incoming(events[11]))
        assertEquals(1, p.d.a("future").length())
        assertFalse(p.d.optBoolean("partial"))
        p.b.drain(p.d, now() + REORDER_MS + 10)
        assertEquals(0, p.d.a("future").length())
        assertEquals("msg-11", p.d.history().last().s("text"))
        assertTrue(p.d.optBoolean("partial"))
    }

    @Test
    fun delayedPastEpochCommitIsIgnoredAndRemembered() {
        val p = Pairing()
        val c = mobile("Вера")
        val cRoom = c.accept(p.a.createInvite(p.c))
        p.a.takeEvents()
        p.a.incoming(c.takeEvents().single())
        val (welcome, commit) = p.a.takeEvents()
        c.incoming(welcome)
        p.a.send(p.c, "Вперёд")
        p.b.incoming(p.a.takeEvents().single())
        p.b.maintainChat(p.d, now() + RECOVER_MS + 1)
        assertTrue(p.a.incoming(p.b.takeEvents().single()))
        val (rejoinCommit, rejoinWelcome) = p.a.takeEvents()
        c.incoming(rejoinCommit)
        assertTrue(p.b.incoming(rejoinWelcome))
        assertTrue(p.d.o("state").getLong("epoch") > 0)
        assertTrue(p.b.incoming(commit))
        assertTrue(p.b.seen(commit))
        assertFalse(p.b.incoming(commit))
        assertEquals(3, Mls.members(p.d.o("state")).size)
        c.send(cRoom, "Я тут")
        assertTrue(p.b.incoming(c.takeEvents().single()))
    }

    @Test
    fun gapOverTwoHundredMarksPartialAndStopsRetrying() {
        val p = Pairing()
        repeat(205) {
            p.a.send(p.c, "skip-$it")
            p.a.takeEvents()
        }
        p.a.send(p.c, "far-future")
        val far = p.a.takeEvents().single()
        assertTrue(p.b.incoming(far))
        assertEquals(1, p.d.a("future").length())
        assertFalse(p.d.optBoolean("partial"))
        p.b.drain(p.d, now() + REORDER_MS + 10)
        assertEquals(0, p.d.a("future").length())
        assertTrue(p.d.optBoolean("partial"))
        assertTrue(p.b.seen(far))
        assertFalse(p.b.incoming(far))
    }

    @Test
    fun retainsFourPastEpochsForDelayedMessagesAndRejoin() {
        val p = Pairing()
        repeat(4) {
            p.a.renew(p.c)
            p.a.takeEvents()
        }
        assertEquals(4, p.c.o("past").length())
        p.a.send(p.c, "Эпоха +4")
        assertTrue(p.b.incoming(p.a.takeEvents().single()))
        assertFalse(p.b.project().chats.single().keyExpired)

        p.b.maintainChat(p.d, now() + RECOVER_MS + 1)
        val view = p.b.project().chats.single()
        assertTrue(view.recovering)
        assertFalse(view.keyExpired)
        val rejoinReq = p.b.takeEvents().single()
        assertTrue(p.a.incoming(rejoinReq))
        val (_, rejoinWelcome) = p.a.takeEvents()
        assertTrue(p.b.incoming(rejoinWelcome))
        assertTrue(p.b.canSend(p.d))
        assertFalse(p.b.project().chats.single().keyExpired)

        p.b.send(p.d, "Снова вместе")
        assertTrue(p.a.incoming(p.b.takeEvents().single()))
        assertEquals("Снова вместе", p.c.history().last().s("text"))

        p.a.renew(p.c)
        p.a.takeEvents()
        assertEquals(4, p.c.o("past").length())
    }

    @Test
    fun staleKeyBeyondFourEpochsFlagsKeyExpiredAndAllowsGroupReinvite() {
        val p = Pairing()
        p.a.send(p.c, "Старая история")
        assertTrue(p.b.incoming(p.a.takeEvents().single()))
        assertEquals("Старая история", p.d.history().single().s("text"))

        repeat(5) {
            p.a.renew(p.c)
            p.a.takeEvents()
        }
        assertEquals(4, p.c.o("past").length())
        p.a.send(p.c, "Эпоха +5")
        assertTrue(p.b.incoming(p.a.takeEvents().single()))
        assertFalse(p.b.project().chats.single().keyExpired)

        p.b.maintainChat(p.d, now() + RECOVER_MS + 1)
        val staleView = p.b.project().chats.single()
        assertTrue(staleView.recovering)
        assertTrue(staleView.keyExpired)
        assertFalse(p.b.canSend(p.d))

        val rejoinReq = p.b.takeEvents().single()
        assertTrue(runCatching { p.a.incoming(rejoinReq) }.isFailure)

        val restored = Account(p.b.persistent().copy())
        assertTrue(restored.project().chats.single().keyExpired)

        // Admin sends a fresh group invitation; accepting it closes the stale room
        // while keeping its local history read-only.
        val reinvite = p.a.createInvite(p.c)
        p.a.takeEvents()
        val rejoined = restored.accept(reinvite)
        assertTrue(p.a.incoming(restored.takeEvents().single()))
        val (welcome, _) = p.a.takeEvents()
        assertTrue(restored.incoming(welcome))

        val oldChat = restored.chat(p.d.s("id"))
        assertTrue(oldChat.optBoolean("closed"))
        assertEquals("", oldChat.s("tag"))
        assertEquals("Старая история", oldChat.history().single().s("text"))

        assertTrue(restored.canSend(rejoined))
        assertFalse(restored.project().chats.single { it.id == rejoined.s("id") }.keyExpired)
        restored.send(rejoined, "После повторного входа")
        assertTrue(p.a.incoming(restored.takeEvents().single()))
        assertEquals("После повторного входа", p.c.history().last().s("text"))
    }

    @Test
    fun farFutureEpochOverTwoHundredTriggersKeyExpiredWithoutPollutingBuffer() {
        val p = Pairing()
        val localEpoch = p.c.o("state").getLong("epoch")
        p.a.send(p.c, "Проверка заголовка")
        val packet = p.a.takeEvents().single()
        val raw = packet.s("content").un64()
        assertEquals(localEpoch, ByteBuffer.wrap(raw, 21, 8).long)
        ByteBuffer.wrap(raw, 21, 8).putLong(localEpoch + 250L)
        val spoofed = Wire.packet(Wire.destination(packet), raw.b64())

        assertTrue(p.b.incoming(spoofed))
        assertEquals(0, p.d.a("future").length())
        assertEquals(localEpoch + 250L, p.d.getLong("farEpoch"))
        assertTrue(p.d.has("behind"))

        p.b.maintainChat(p.d, now() + RECOVER_MS + 1)
        assertTrue(p.b.project().chats.single().keyExpired)

        // Because the admin is still on localEpoch, automatic rejoin still recovers
        // and clears farEpoch, behind, rejoin and keyExpired.
        assertTrue(p.a.incoming(p.b.takeEvents().single()))
        val (_, rejoinWelcome) = p.a.takeEvents()
        assertTrue(p.b.incoming(rejoinWelcome))
        assertFalse(p.d.has("farEpoch"))
        assertFalse(p.d.has("behind"))
        assertFalse(p.d.has("rejoin"))
        assertFalse(p.b.project().chats.single().keyExpired)
        assertTrue(p.b.canSend(p.d))
    }
}
