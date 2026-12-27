package org.echolinux.android

import org.junit.Assert.*
import org.junit.Test

class WakeTest {
    private fun marked(wake: ByteArray, event: Obj, quiet: Boolean = false) =
        Mark(wake, quiet).fits(event.s("pubkey"))

    private fun Obj.secret() = o("wake").s("k")

    private class Group(vararg names: String) {
        val people = names.map { mobile(it) }
        val rooms: List<Obj>

        init {
            val admin = people.first()
            val room = admin.newGroup("Дом")
            rooms = listOf(room) + people.drop(1).map { join(it) { admin.createInvite(room) } }
        }

        fun join(person: Account, invite: () -> String): Obj {
            val chat = person.accept(invite())
            people.first().takeEvents()
            people.first().incoming(person.takeEvents().single())
            val (welcome, commit) = people.first().takeEvents()
            person.incoming(welcome)
            for (p in people.drop(1)) if (p !== person && p.chats.isNotEmpty()) p.incoming(commit)
            return chat
        }

        fun deliver(from: Account, to: List<Account> = people) =
            from.takeEvents().also { events ->
                for (e in events) for (p in to) if (p !== from) p.incoming(e)
            }
    }

    @Test
    fun messagesCarryTheMarkAndTheFirstOneBringsTheSecret() {
        val group = Group("Аня", "Борис")
        val (a, b) = group.people
        val (one, two) = group.rooms
        a.send(one, "Привет")
        val first = group.deliver(a).single()
        assertEquals("Привет", two.history().last().s("text"))
        assertEquals(one.secret(), two.secret())
        val wake = checkNotNull(one.wakeKey())
        assertTrue(marked(wake, first))
        assertFalse(marked(randomBytes(32), first))
        assertFalse(first.toString().contains(one.secret()))
        for (c in listOf(one, two)) assertFalse(c.a("messages").toString().contains(one.secret()))
        // The mark needs no extra events or tags.
        assertEquals(listOf("h", "expiration"), first.a("tags").let { tags ->
            (0 until tags.length()).map { tags.getJSONArray(it).getString(0) }
        })
        val keys = mutableSetOf(first.s("pubkey"))
        repeat(20) {
            b.send(two, "Ответ $it")
            val reply = group.deliver(b).single()
            assertTrue(marked(wake, reply))
            assertTrue(keys.add(reply.s("pubkey")))
        }
        assertEquals(21, one.history().size)
        // Reactions and receipts have another mark and wake nobody.
        repeat(5) {
            a.change(one, one.history().first().s("uid"), "react", if (it % 2 == 0) "👍" else "")
            assertTrue(marked(wake, group.deliver(a).single(), quiet = true))
        }
    }

    @Test
    fun secretChangesWhenSomebodyLeaves() {
        val group = Group("Аня", "Борис", "Вера")
        val (a, b, c) = group.people
        val (one, two, three) = group.rooms
        a.send(one, "Привет")
        group.deliver(a)
        val old = one.secret()
        assertEquals(listOf(old, old), listOf(two, three).map { it.secret() })
        // Somebody repeats the old secret before hearing about the removal.
        two.o("wake").put("v", now() + 5000).put("tell", 0)
        b.send(two, "Вера ещё здесь")
        val late = b.takeEvents().single()
        a.removeMember(one, Mls.self(three.o("state")).s("person"))
        val removal = a.takeEvents().single()
        b.incoming(removal)
        assertNull(one.wakeKey())
        assertNull(two.wakeKey())
        assertTrue(a.incoming(late))
        assertEquals("Вера ещё здесь", one.history().last().s("text"))
        assertNull(one.wakeKey())
        b.send(two, "Без Веры")
        assertTrue(marked(checkNotNull(two.wakeKey()), group.deliver(b, listOf(a, b)).single()))
        assertNotEquals(old, two.secret())
        assertEquals(two.secret(), one.secret())
        c.incoming(removal)
        assertFalse(three.has("wake"))
    }

    @Test
    fun newMembersHearTheSecretFromTheNextMessage() {
        val group = Group("Аня", "Борис")
        val (a, b) = group.people
        val (one, two) = group.rooms
        a.send(one, "Привет")
        group.deliver(a)
        val secret = one.secret()
        val guest = mobile("Вера")
        val three = group.join(guest) { a.createInvite(one) }
        val all = group.people + guest
        assertTrue(one.o("wake").has("tell") && two.o("wake").has("tell"))
        // The guest does not start another secret, so nobody has to register again.
        guest.send(three, "Всем привет")
        group.deliver(guest, all)
        assertFalse(three.has("wake"))
        assertEquals(secret, one.secret())
        b.send(two, "Привет, Вера")
        group.deliver(b, all)
        assertEquals(listOf(secret, secret, secret), listOf(one, two, three).map { it.secret() })
        assertFalse(listOf(one, two, three).any { it.o("wake").has("tell") })
        // Without an answer the guest starts one after an hour.
        three.remove("wake")
        three.put("created", now() - 3700000)
        guest.send(three, "Есть кто?")
        group.deliver(guest, all)
        assertNotEquals(secret, one.secret())
        assertEquals(1, setOf(one, two, three).map { it.secret() }.toSet().size)
    }

    @Test
    fun simultaneousSecretsConverge() {
        val group = Group("Аня", "Борис")
        val (a, b) = group.people
        val (one, two) = group.rooms
        a.send(one, "Раз")
        b.send(two, "Два")
        val fromA = a.takeEvents().single()
        val fromB = b.takeEvents().single()
        assertNotEquals(one.secret(), two.secret())
        a.incoming(fromB)
        b.incoming(fromA)
        assertEquals(one.secret(), two.secret())
    }

    private fun Account.withPush() = also { it.data.put("push", obj()) }

    /** Someone who only watches a relay copies the visible header of a message. */
    private fun forge(event: Obj, change: (ByteArray) -> Unit = {}): Obj {
        val raw = event.s("content").un64()
        randomBytes(raw.size - 80).copyInto(raw, 80)
        change(raw)
        return Wire.packet(Wire.destination(event), raw.b64())
    }

    private fun Account.refuses(event: Obj) = runCatching { candidate().incoming(event) }.isFailure

    @Test
    fun phoneRecognisesJunk() {
        val group = Group("Аня", "Борис")
        val (a, b) = group.people
        val (one, two) = group.rooms
        a.send(one, "Привет")
        val message = group.deliver(a).single()
        b.withPush()
        val junk = forge(message)
        assertTrue(b.refuses(junk))
        assertSame(two, b.junkChat(junk))
        assertNull(a.junkChat(junk)) // no notifications, nothing to protect
        // Nobody can be ahead of the administrator.
        val ahead = forge(message) { it[4 + 1 + it[4] + 7] = 99 }
        assertTrue(a.withPush().refuses(ahead))
        assertSame(one, a.junkChat(ahead))
        // The Watcher ignores these.
        assertNull(b.junkChat(Wire.packet(two.s("tag"), "text")))
        assertNull(b.junkChat(forge(message) { it[4 + 1 + it[4] + 8] = 3 }))
        assertNull(b.junkChat(junk.copy().put("sig", "0".repeat(128))))
        // Old events, other chats and chats without notifications do not count.
        assertNull(b.junkChat(junk, now() + 2 * 86400000L))
        assertNull(b.junkChat(Wire.packet("0".repeat(32), message.s("content"))))
        two.put("notify", false)
        assertNull(b.junkChat(junk))
        two.remove("notify")
        // A phone that has missed something cannot judge.
        two.put("behind", now())
        assertNull(b.junkChat(junk))
        two.remove("behind")
        // A new member cannot read what the others wrote before.
        val guest = mobile("Вера").withPush()
        val three = group.join(guest) { a.createInvite(one) }
        assertTrue(guest.refuses(message))
        assertNull(guest.junkChat(message))
        three.put("created", now() - 700000)
        assertSame(three, guest.junkChat(message))
    }

    @Test
    fun tenJunkEventsAreEnough() {
        val counter = JunkCounter()
        repeat(5) { repeat(9) { assertFalse(counter.add("a", "$it")) } }
        assertFalse(counter.add("b", "9"))
        assertTrue(counter.add("a", "9"))
        assertFalse(counter.add("a", "10"))
    }

    @Test
    fun chatWithOtherClientsKeepsAFasterPace() {
        val group = Group("Аня", "Борис", "Вера")
        val (a, b, c) = group.people
        val (one, two, three) = group.rooms
        a.send(one, "Секрет")
        group.deliver(a)
        assertEquals(120, one.pace())
        one.put("noisy", now())
        assertEquals(900, one.pace())
        b.send(two, "Привет")
        group.deliver(b)
        assertEquals(900, one.pace()) // nothing is known about Vera
        c.send(three, "Привет")
        group.deliver(c)
        assertEquals(3600, one.pace())
        assertEquals(120, one.pace(now() + 3 * 86400000L))
        // Vera writes from another client.
        three.remove("wake")
        three.put("created", now())
        c.send(three, "С компьютера")
        group.deliver(c)
        assertEquals(900, one.pace())
        a.send(one, "Свои сообщения не считаются")
        group.deliver(a)
        assertEquals(900, one.pace())
    }

    @Test
    fun forgedEpochsCountAsJunk() {
        val c = obj("state" to obj("epoch" to 3), "future" to arr())
        fun wait(n: Int) = repeat(n) { c.a("future").put(obj("epoch" to 50, "at" to 1)) }
        wait(9)
        c.dropForgedEpochs(3, 2)
        assertFalse(c.has("noisy"))
        wait(10)
        c.dropForgedEpochs(3, 2)
        assertTrue(c.has("noisy"))
        assertEquals(0, c.a("future").length())
    }

    @Test
    fun rejectInvalidSecrets() {
        val good = randomBytes(32).url64()
        for (bad in
            listOf(
                obj(),
                obj("k" to good),
                obj("k" to good, "v" to 0),
                obj("k" to good, "v" to now() + 2 * 86400000L),
                obj("k" to randomBytes(31).url64(), "v" to 1),
                obj("k" to "$good=", "v" to 1),
                obj("k" to 5, "v" to 1),
            )) {
            val c = obj().apply { receiveWake(bad, 0) }
            assertFalse(c.has("wake"))
        }
        val c = obj().apply { receiveWake(obj("k" to good, "v" to 7), 0) }
        assertEquals(good, c.secret())
        c.receiveWake(obj("k" to randomBytes(32).url64(), "v" to 6), 0)
        assertEquals(good, c.secret())
    }

    @Test
    fun markMatchesTheVectorOfTheWatcher() {
        // The same values are in services/push/internal/watcher/watcher_test.go, in
        // TestMarksAreHiddenAndBelongToOneChat and TestReceiptsOfMembersDoNotWake.
        val event = obj("pubkey" to "9d0ed57ff38d06ee9b7c85888387601bc599d14340258f4585285dfcdaee668f")
        assertTrue(marked(ByteArray(32) { 7 }, event))
        val quiet = obj("pubkey" to "7bf55268f9048f6b8af0873f784a775374ac9bdaa98c85bd176e001eac1d97f5")
        assertTrue(marked(ByteArray(32) { 7 }, quiet, quiet = true))
    }
}
