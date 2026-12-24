package org.echolinux.android

import org.junit.Assert.*
import org.junit.Test

/** Packets that a relay or another member of a chat can send to a device being linked. */
class DevicesTest {
    /** Boris links a phone. Anya runs the group and sends the phone its Welcome. */
    private class Link {
        val admin = mobile("Аня")
        val owner = mobile("Борис")
        val room = admin.newGroup("Дом")
        var phone = mobile("Телефон")
        val fresh = phone.linkDevice()
        val main: Obj
        val key: ByteArray
        val welcome: Obj

        init {
            owner.accept(admin.createInvite(room))
            admin.takeEvents()
            admin.incoming(owner.takeEvents().single())
            owner.incoming(admin.takeEvents().first())
            main = owner.linkDevice(fresh.s("offer"))
            assertTrue(phone.incoming(owner.takeEvents().single()))
            owner.confirmDevice(main, false)
            val request = owner.takeEvents().single()
            // This is how any other member of the group learns the key.
            val change = Wire.open(Mls.export(room.o("state"), "ctl"), "rekey", request.s("content"))
            key = change.bin("wk")
            assertEquals(fresh.linkTag(true, true), change.s("wt"))
            assertTrue(admin.incoming(request))
            welcome = admin.takeEvents().last()
            assertEquals(change.s("wt"), Wire.destination(welcome))
        }

        val device
            get() = phone.data.a("devices").getJSONObject(0)

        val waiting
            get() = device.a("welcomes").strings()

        /** Returns the event with the archive and the archive itself. */
        fun archive(): Pair<Obj, Obj> {
            val job = owner.deviceJobs().single()
            val (meta, _) = Blobs.pack(job.o("put").bytes(), obj())
            owner.finishJob(job.s("id"), meta)
            return owner.takeEvents().single() to job.o("put").copy()
        }

        fun download(archive: Obj) =
            phone.finishJob(phone.deviceJobs().single().s("id"), archive)

        fun junk(size: Int = 40) =
            Wire.seal(key, "device-welcome", obj("x" to randomBytes(size).b64()))

        fun send(body: String): Boolean {
            val tag = Wire.destination(welcome)
            return if (body.length > 100000) phone.incoming(Wire.packet(tag, "~blob {}"), body)
            else phone.incoming(Wire.packet(tag, body))
        }
    }

    @Test
    fun welcomeStaysOnTheRelaysUntilConfirmation() {
        val l = Link()
        val tag = Wire.destination(l.welcome)
        assertFalse(tag in l.phone.subscriptions())
        assertFalse(l.phone.incoming(l.welcome))
        assertFalse(l.send(randomBytes(3_000_000).b64()))
        assertTrue(l.waiting.isEmpty())
        assertFalse(l.phone.seen(l.welcome))

        l.phone.confirmDevice(l.fresh, false)
        assertTrue(tag in l.phone.subscriptions())
        assertTrue(l.phone.incoming(l.welcome))
        val (share, archive) = l.archive()
        assertTrue(l.phone.incoming(share))
        l.download(archive)
        val number = l.phone.chats.single().o("state").s("number")
        assertEquals(l.room.o("state").s("number"), number)
        assertTrue(l.waiting.isEmpty())
    }

    @Test
    fun membersCannotReplaceAWaitingWelcome() {
        val l = Link()
        l.phone.confirmDevice(l.fresh, false)
        assertTrue(l.phone.incoming(l.welcome))
        // Somebody without the key can't take any space.
        val content = l.welcome.s("content")
        assertTrue(runCatching { l.send(randomBytes(500).b64()) }.isFailure)
        assertFalse(l.send(content))
        assertEquals(listOf(content), l.waiting)

        assertEquals(WELCOME_LIMIT - 1, (0 until 2 * WELCOME_LIMIT).count { l.send(l.junk()) })
        assertEquals(WELCOME_LIMIT, l.waiting.size)
        assertEquals(content, l.waiting.first())
        val (share, archive) = l.archive()
        assertTrue(l.phone.incoming(share))
        l.download(archive)
        assertEquals("Дом", l.phone.chats.single().s("title"))
    }

    @Test
    fun aFullBufferOnlyDelaysAWelcome() {
        val l = Link()
        l.phone.confirmDevice(l.fresh, false)
        val large = Wire.packet(Wire.destination(l.welcome), "~blob {}")
        repeat(3) { l.send(l.junk(1_500_000)) }
        assertFalse(l.phone.incoming(large, l.junk(1_500_000)))
        assertFalse(l.phone.seen(large))
        while (l.send(l.junk(60_000))) {}
        assertTrue(l.waiting.sumOf { it.length } in WELCOME_BYTES - 200_000..WELCOME_BYTES)
        while (l.send(l.junk())) {}
        assertEquals(WELCOME_LIMIT, l.waiting.size)
        assertFalse(l.phone.incoming(l.welcome))
        assertFalse(l.phone.seen(l.welcome))

        val (share, archive) = l.archive()
        assertTrue(l.phone.incoming(share))
        l.download(archive)
        assertTrue(l.phone.chats.isEmpty())
        // The relay sends the refused packet again after a new subscription.
        assertTrue(l.phone.incoming(l.welcome))
        assertEquals("Дом", l.phone.chats.single().s("title"))
    }

    @Test
    fun archiveIsDownloadedOnce() {
        val l = Link()
        l.phone.confirmDevice(l.fresh, false)
        val (share, archive) = l.archive()
        val replay = { Wire.packet(Wire.destination(share), share.s("content")) }
        assertTrue(l.phone.incoming(share))
        assertTrue(runCatching { l.phone.incoming(replay()) }.isFailure)
        l.download(archive)
        assertTrue(l.phone.incoming(l.welcome))
        l.phone = Account(l.phone.persistent().copy())
        repeat(5) { assertTrue(runCatching { l.phone.incoming(replay()) }.isFailure) }
        assertTrue(l.phone.deviceJobs().isEmpty())
        assertEquals(1, l.phone.chats.size)

        // Archives of chats joined later are still accepted.
        l.owner.newGroup("Дача")
        assertTrue(l.owner.shareChats(l.main))
        l.owner.takeEvents()
        val (next, _) = l.archive()
        assertTrue(l.phone.incoming(next))
        assertEquals(1, l.phone.deviceJobs().size)
    }
}
