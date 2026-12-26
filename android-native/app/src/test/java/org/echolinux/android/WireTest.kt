package org.echolinux.android

import org.junit.Assert.*
import org.junit.Test

class WireTest {
    @Test
    fun envelopesAndSignatures() {
        val s = randomBytes(16)
        val envelope = Wire.seal(s, "hello", obj("m" to "Привет 👋"))
        assertEquals("Привет 👋", Wire.open(s, "hello", envelope).s("m"))
        assertTrue(runCatching { Wire.open(s, "join", envelope) }.isFailure)
        val h = Wire.tag(s, "hello")
        val event = Wire.packet(h, envelope)
        assertEquals(h, Wire.destination(event))
        assertThrows(IllegalArgumentException::class.java) {
            Wire.destination(event.put("content", envelope + "z"))
        }
    }

    @Test
    fun suitesSnapshotMembershipAndReplay() {
        for (suite in listOf(Wire.PQ, Wire.CLASSIC)) {
            val a = Mls.identity("Анна", suite)
            val b = Mls.identity("B", suite)
            val msg = "🤔".toByteArray()
            Mls.verify(suite, a.s("key"), msg, Mls.sign(a, msg))
            val added = Mls.commit(Mls.create(a), listOf(b.s("kp")))
            val group = Mls.join(b, added.s("welcome"))
            Mls.roster(added, 0)
            Mls.roster(group, 0)
            assertEquals(added.s("number"), group.s("number"))
            assertEquals(Mls.export(added, "nostr-tag").hex(), Mls.export(group, "nostr-tag").hex())
            val wire = Mls.protect(added, obj("text" to "🍋"))
            val opened = Mls.receive(group.copy(), 0, wire, Obj())
            assertEquals("🍋", Obj(opened.bin("plaintext").decodeToString()).s("text"))
            val updated = group.put("snapshot", opened.s("snapshot"))
            assertTrue(runCatching { Mls.receive(updated, 0, wire, Obj()) }.isFailure)
            val removed = Mls.commit(added, remove = listOf(1))
            assertTrue(Mls.receive(updated, 0, removed.s("body"), Obj()).getBoolean("removed"))
        }
    }

    @Test
    fun invitationWithTheOldWebAddress() {
        val link = Invites.make("Яна", randomBytes(32), Wire.PQ)
        val old = "https://leag1234.github.io/echo-app/app/"
        for (base in listOf(old, old.dropLast(1))) {
            val inv = Invites.parse(link.replace(Wire.BASE, base))
            assertEquals("Яна", inv.s("name"))
            assertEquals(Invites.parse(link).toString(), inv.toString())
        }
        for (base in listOf("https://leag1234.github.io/", old.replace(".io/", ".io.example/")))
            assertTrue(runCatching { Invites.parse(link.replace(Wire.BASE, base)) }.isFailure)
    }
}
