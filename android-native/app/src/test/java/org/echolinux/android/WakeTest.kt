package org.echolinux.android

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test

class WakeTest {
    /** The check of services/watcher.py. */
    private fun marked(wake: ByteArray, event: Obj): Boolean {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(wake, "HmacSHA256")) }
        mac.update("echo/wake/v1|".toByteArray())
        val hash = mac.doFinal(event.s("pubkey").fromHex())
        return hash[0].toInt() == 0 && hash[1].toInt() in 0..15
    }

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
        // Reactions and receipts wait for the slow lane.
        val quiet =
            List(20) {
                a.change(one, one.history().first().s("uid"), "react", if (it % 2 == 0) "👍" else "")
                group.deliver(a).single()
            }
        assertTrue(quiet.count { marked(wake, it) } < 3)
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
        // The same values are in services/test_push.py.
        val event = obj("pubkey" to "9d0ed57ff38d06ee9b7c85888387601bc599d14340258f4585285dfcdaee668f")
        assertTrue(marked(ByteArray(32) { 7 }, event))
    }
}
