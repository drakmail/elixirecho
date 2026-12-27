package org.echolinux.android

import org.junit.Assert.*
import org.junit.Test

class GroupsTest {
    @Test
    fun directRejectsThirdPerson() {
        val bob = mobile("Bob")
        val chat = bob.newChat("Ada", false)
        val keys = Mls.identity("Bob")
        val admin = Mls.commit(Mls.create(Mls.identity("Ada")), listOf(keys.s("kp")))
        Mls.install(chat, Mls.join(keys, admin.s("welcome")), 0)
        val before = chat.toString()
        val change = Mls.commit(admin, listOf(Mls.identity("Eve").s("kp")))
        val next = Mls.receive(chat.o("state"), 0, change.s("body"), chat.o("past"))
        assertThrows(IllegalArgumentException::class.java) { bob.installCommit(chat, next) }
        assertEquals(before, chat.toString())

        Mls.roster(admin, 0)
        val device = Mls.device(admin, "Tablet")
        val valid = Mls.commit(admin, listOf(device.s("kp")))
        bob.installCommit(chat, Mls.receive(chat.o("state"), 0, valid.s("body"), chat.o("past")))
        assertEquals(3, Mls.members(chat.o("state")).size)
        assertEquals(2, Mls.members(chat.o("state")).distinctBy { it.s("person") }.size)
    }

    @Test
    fun helloCannotTurnDirectChatIntoGroup() {
        for (early in listOf(true, false)) {
            val a = mobile("Аня")
            val b = mobile("Борис")
            val aDirect = a.newDirect("Борис")
            val inv = Invites.parse(aDirect.s("link"))
            a.takeEvents()
            val bDirect = b.accept(aDirect.s("link"))
            a.incoming(b.takeEvents().single())
            val welcome = a.takeEvents().single()
            val state = aDirect.o("state")
            val hello = helloPacket(inv, Invites.hello(inv, state, "Группа"))
            for (event in if (early) listOf(hello, welcome) else listOf(welcome, hello)) {
                assertTrue(b.incoming(event))
            }
            assertFalse(bDirect.optBoolean("group"))
            assertEquals("Аня", bDirect.s("title"))

            val change = Mls.commit(state, listOf(Mls.identity("Eve").s("kp")))
            val packet = Wire.packet(aDirect.s("tag"), change.s("body"))
            assertThrows(IllegalArgumentException::class.java) { b.incoming(packet) }
            assertEquals(2, Mls.members(bDirect.o("state")).size)
        }
    }

    @Test
    fun lateHelloBringsTheFirstMessage() {
        val a = mobile("Аня")
        val b = mobile("Борис")
        val aDirect = a.newDirect("Борис")
        val inv = Invites.parse(aDirect.s("link"))
        val first = obj("id" to id(), "text" to "Привет", "ts" to now())
        val body = obj("n" to "Аня", "k" to aDirect.o("keys").s("kp"), "m" to first).toString()
        val hello =
            obj(
                "h" to body,
                "spk" to aDirect.o("keys").s("key"),
                "sig" to Mls.sign(aDirect.o("keys"), Invites.signed(inv, "hello", body)),
            )
        a.takeEvents()
        val bDirect = b.accept(aDirect.s("link"))
        a.incoming(b.takeEvents().single())
        b.incoming(a.takeEvents().single())
        assertTrue(bDirect.has("state"))
        assertTrue(b.incoming(helloPacket(inv, hello)))
        assertEquals("Привет", bDirect.history().single().s("text"))
        assertFalse(bDirect.has("invite"))
    }

    private fun helloPacket(inv: Obj, body: Obj) =
        Wire.packet(
            Wire.tag(inv.bin("secret"), "hello"),
            Wire.seal(inv.bin("secret"), "hello", body),
        )

    @Test
    fun oldNewAndUnorderedEpochs() {
        val admin = mobile("Админ")
        val a = admin.newGroup("Созвон")
        val b = mobile("Вера")
        val bChat = b.accept(admin.createInvite(a))
        admin.takeEvents()
        admin.incoming(b.takeEvents().single())
        b.incoming(admin.takeEvents().first())
        admin.send(a, "Сообщение до вступления")
        val earlier = admin.takeEvents().single()
        val c = mobile("Даша")
        val cChat = c.accept(admin.createInvite(a))
        admin.takeEvents()
        admin.incoming(c.takeEvents().single())
        val (welcome, commit) = admin.takeEvents()
        c.incoming(welcome)
        c.send(cChat, "Сообщение после вступления")
        val future = c.takeEvents().single()
        c.send(cChat, "Ещё одно сообщение")
        val secondFuture = c.takeEvents().single()
        assertTrue(b.incoming(future))
        assertTrue(b.incoming(secondFuture))
        assertTrue(bChat.history().isEmpty())
        b.incoming(commit)
        assertEquals(
            listOf("Сообщение после вступления", "Ещё одно сообщение"),
            bChat.history().map { it.s("text") },
        )
        assertEquals(0, bChat.a("future").length())
        assertTrue(b.incoming(earlier))
        assertEquals("Сообщение до вступления", bChat.history().last().s("text"))
        val key = Mls.self(cChat.o("state")).s("person")
        admin.handOver(a, key)
        val control = admin.takeEvents().single()
        b.incoming(control)
        c.incoming(control)
        assertTrue(cChat.isAdmin())
        assertFalse(a.isAdmin())
        c.removeMember(cChat, Mls.self(bChat.o("state")).s("person"))
        val removal = c.takeEvents().single()
        b.incoming(removal)
        admin.incoming(removal)
        assertFalse(bChat.has("state"))
        assertTrue(runCatching { b.send(bChat, "закрытый чат") }.isFailure)
        assertEquals(a.o("state").s("number"), cChat.o("state").s("number"))
    }

    @Test
    fun revocationWhileTheAdminIsCommittingSurvivesRestart() {
        val a = mobile("Аня")
        val b = mobile("Борис")
        val c = a.newGroup("Дом")
        b.accept(a.createInvite(c))
        a.takeEvents()
        a.incoming(b.takeEvents().single())
        b.incoming(a.takeEvents().first())
        val phone = mobile("Планшет")
        val link = b.linkDevice(phone.linkDevice().s("offer"))
        b.takeEvents()
        b.confirmDevice(link, false)
        a.incoming(b.outbox().single())
        val addition = a.takeEvents().first()
        b.unlink(link)
        assertTrue(b.outbox().none { Wire.destination(it) == b.chats.single().controlTag() })
        b.takeEvents()
        val restored = Account(b.persistent().copy())
        val d = restored.chats.single()
        restored.incoming(addition)
        assertFalse(restored.writable(d))
        a.incoming(restored.takeEvents().single())
        restored.incoming(a.takeEvents().single())
        assertTrue(restored.writable(d))
        assertEquals(2, Mls.members(d.o("state")).size)
        assertEquals(0, d.a("requests").length())
    }

    @Test
    fun deviceUnlinkedBeforeTheAdditionReadsNothing() {
        val a = mobile("Аня")
        val b = mobile("Борис")
        val room = a.newGroup("Дом")
        val main = b.accept(a.createInvite(room))
        a.takeEvents()
        a.incoming(b.takeEvents().single())
        b.incoming(a.takeEvents().first())
        val phone = mobile("Телефон")
        val newPhone = phone.linkDevice()
        val link = b.linkDevice(newPhone.s("offer"))
        phone.incoming(b.takeEvents().single())
        b.confirmDevice(link, false)
        phone.confirmDevice(newPhone, false)
        val request = b.takeEvents().single()
        val put = b.deviceJobs().single()
        val (meta, ct) = Blobs.pack(put.o("put").bytes(), obj())
        b.finishJob(put.s("id"), meta)
        phone.incoming(b.takeEvents().single())
        val get = phone.deviceJobs().single()
        phone.finishJob(get.s("id"), Obj(Blobs.unpack(get.o("meta"), ct).decodeToString()))

        b.unlink(link)
        b.takeEvents() // The phone never learns that it was unlinked.
        // The administrator may never answer, so the chat must stay usable.
        assertTrue(b.writable(main))
        b.send(main, "Секрет")
        val secret = b.takeEvents().single()

        a.incoming(request)
        val (addition, welcome) = a.takeEvents()
        phone.incoming(welcome)
        val linked = phone.chats.single()
        a.send(room, "После добавления")
        assertTrue(phone.incoming(a.takeEvents().single()))
        assertThrows(IllegalArgumentException::class.java) { phone.incoming(secret) }
        assertEquals(listOf("После добавления"), linked.history().map { it.s("text") })
        a.incoming(secret)
        assertTrue(room.history().any { it.s("text") == "Секрет" })

        // The addition won the race: nothing is sent until the removal.
        b.incoming(addition)
        assertFalse(b.writable(main))
        a.incoming(b.takeEvents().single())
        val removal = a.takeEvents().single()
        b.incoming(removal)
        phone.incoming(removal)
        assertTrue(b.writable(main))
        assertFalse(linked.has("state"))
    }

    @Test
    fun fullOutboxDoesNotPreventUnlinking() {
        val a = mobile("Аня")
        val b = mobile("Борис")
        val room = a.newGroup("Дом")
        val guest = b.accept(a.createInvite(room))
        a.takeEvents()
        a.incoming(b.takeEvents().single())
        b.incoming(a.takeEvents().first())
        val own = b.newGroup("Работа")
        val link = b.linkDevice(mobile("Планшет").linkDevice().s("offer"))
        b.takeEvents()
        b.confirmDevice(link, false)
        a.incoming(b.takeEvents().single { Wire.destination(it) == guest.controlTag() })
        b.incoming(a.takeEvents().first())
        assertEquals(3, Mls.members(guest.o("state")).size)
        assertEquals(2, Mls.members(own.o("state")).size)
        while (b.outbox().size < OUTBOX_LIMIT) b.queue(own, randomBytes(16).hex(), "x")

        b.unlink(link)
        assertTrue(b.devicesForNetwork().isEmpty())
        assertEquals(1, Mls.members(own.o("state")).size)
        assertFalse(b.writable(guest))
        // The removal in both chats and the notice to the device itself.
        assertEquals(OUTBOX_LIMIT + 3, b.outbox().size)
        assertThrows(OutboxFull::class.java) { b.send(own, "Обычное сообщение") }

        // A request for the new epoch replaces the outdated one.
        a.renew(room)
        b.incoming(a.takeEvents().single())
        assertFalse(b.writable(guest))
        assertEquals(OUTBOX_LIMIT + 3, b.outbox().size)
        a.incoming(b.outbox().single { Wire.destination(it) == guest.controlTag() })
        b.incoming(a.takeEvents().single())
        assertTrue(b.writable(guest))
        assertEquals(2, Mls.members(guest.o("state")).size)
    }

    @Test
    fun unansweredRequestsDoNotPreventUnlinking() {
        val a = mobile("Аня")
        val b = mobile("Борис")
        val room = a.newGroup("Дом")
        val guest = b.accept(a.createInvite(room))
        a.takeEvents()
        a.incoming(b.takeEvents().single())
        b.incoming(a.takeEvents().first())
        val link = b.linkDevice(mobile("Планшет").linkDevice().s("offer"))
        b.takeEvents()
        b.confirmDevice(link, false)
        a.incoming(b.takeEvents().single())
        b.incoming(a.takeEvents().first())
        repeat(12) {
            val lost = b.linkDevice(mobile("Телефон").linkDevice().s("offer"))
            b.confirmDevice(lost, false)
            b.unlink(lost)
        }
        assertEquals(12, guest.a("requests").length())
        b.takeEvents()
        val leaving = b.candidate()
        leaving.leaveGroup(leaving.chats.single())

        b.unlink(link)
        a.incoming(b.outbox().single { Wire.destination(it) == guest.controlTag() })
        b.incoming(a.takeEvents().single())
        assertTrue(b.writable(guest))
        assertEquals(2, Mls.members(guest.o("state")).size)
        assertEquals(0, guest.a("requests").length())
    }

    @Test
    fun expiringRecordsAndRollover() {
        val a = mobile("Аня")
        val b = mobile("Борис")
        val c = a.newGroup("Дом")
        val link = a.createInvite(c)
        a.renew(c)
        assertEquals(link, c.s("link"))
        val d = b.accept(link)
        a.takeEvents()
        a.incoming(b.takeEvents().single())
        assertFalse(c.has("link"))
        b.incoming(a.takeEvents().first())
        a.transmit(c, obj("x" to 60, "text" to "Секрет"))
        b.incoming(a.takeEvents().single())
        assertEquals("Секрет", d.history().single().s("text"))
        assertFalse(b.persistent().toString().contains("Секрет"))
        assertTrue(b.expire(now() + 61000))
        assertTrue(d.history().isEmpty())
        repeat(4) { b.linkDevice() }
        assertTrue(b.expire(now() + 610000))
        assertTrue(b.devicesForNetwork().isEmpty())
        b.linkDevice()
    }

    @Test
    fun controlsCanArriveBeforeTheMessage() {
        val a = mobile("Аня")
        val b = mobile("Борис")
        val room = a.newGroup("Тест")
        b.accept(a.createInvite(room))
        a.takeEvents()
        a.incoming(b.takeEvents().single())
        b.incoming(a.takeEvents().first())
        a.send(room, "Старая версия")
        val uid = room.history().single().s("uid")
        a.change(room, uid, "edit", "Правка")
        a.change(room, uid, "react", "👍")
        val (message, edit, reaction) = a.takeEvents()
        b.incoming(reaction)
        b.incoming(edit)
        // Let the reorder grace period expire before the missing base arrives.
        b.drain(b.chats.single(), now() + REORDER_MS + 1)
        assertEquals(2, b.chats.single().a("deferred").length())
        val restarted = Account(b.persistent().copy())
        restarted.incoming(message)
        val c = restarted.chats.single()
        assertEquals("Правка", c.history().single().s("text"))
        assertEquals(1, c.history().single().o("reactions").length())
        assertEquals(0, c.a("deferred").length())
        val stranger = Mls.self(c.o("state"))
        restarted.applyPayload(c, stranger, obj("id" to id(), "t" to "del", "to" to ref(uid)))
        assertFalse(c.history().single().optBoolean("deleted"))
        a.send(room, "Удалить")
        a.change(room, room.history().last().s("uid"), "del")
        val (line, del) = a.takeEvents()
        restarted.incoming(del)
        restarted.incoming(line)
        assertTrue(c.history().last().optBoolean("deleted"))
        assertFalse(c.history().last().has("text"))
    }

    @Test
    fun renameAndLeaveAcrossAnEpoch() {
        val admin = mobile("Хозяин")
        val b = mobile("Гость")
        val team = admin.newGroup("Клуб")
        val room = b.accept(admin.createInvite(team))
        admin.takeEvents()
        admin.incoming(b.takeEvents().single())
        b.incoming(admin.takeEvents().first())
        admin.renameGroup(team, "Клуб читателей")
        b.incoming(admin.takeEvents().single())
        assertEquals("Клуб читателей", room.s("title"))
        assertTrue(runCatching { b.renameGroup(room, "X") }.isFailure)
        assertTrue(runCatching { admin.leaveGroup(team) }.isFailure)
        admin.send(team, "История")
        b.incoming(admin.takeEvents().single())
        admin.renew(team)
        b.leaveGroup(room)
        b.takeEvents()
        assertFalse(b.writable(room))
        b.incoming(admin.takeEvents().single())
        admin.incoming(b.takeEvents().single())
        b.incoming(admin.takeEvents().single())
        assertFalse(room.has("state"))
        assertEquals("История", room.history().single().s("text"))
        assertEquals(1, Mls.members(team.o("state")).size)
    }

    @Test
    fun membershipRequiresValidAuthority() {
        val a = mobile("Ada")
        val b = mobile("Bob")
        val group = a.newGroup("Team")
        val guest = b.accept(a.createInvite(group))
        a.takeEvents()
        a.incoming(b.takeEvents().single())
        b.incoming(a.takeEvents().first())
        val old = group.o("state").s("snapshot")
        val bogus = Mls.commit(guest.o("state"), listOf(Mls.identity("Z").s("kp")))
        val packet = Wire.packet(group.s("tag"), bogus.s("body"))
        assertThrows(IllegalArgumentException::class.java) { a.incoming(packet) }
        assertEquals(old, group.o("state").s("snapshot"))
        assertTrue(runCatching { b.createInvite(guest) }.isFailure)
        b.renew(guest)
        a.incoming(b.takeEvents().single())
        val responses = a.takeEvents()
        assertEquals(2, responses.size)
        b.incoming(responses[0])
        b.incoming(responses[1])
        assertEquals(group.o("state").getInt("epoch"), guest.o("state").getInt("epoch"))
        a.send(group, "Проверка")
        assertTrue(b.incoming(a.takeEvents().single()))
    }

    @Test
    fun newLinkedDeviceCanWaitForWelcomeAndThenBeRevoked() {
        val a = mobile("Аня")
        val b = mobile("Борис")
        val c = a.newGroup("Дом")
        val d = b.accept(a.createInvite(c))
        a.takeEvents()
        a.incoming(b.takeEvents().single())
        b.incoming(a.takeEvents().first())
        a.send(c, "Привет")
        b.incoming(a.takeEvents().single())
        val phone = mobile("Телефон")
        val newPhone = phone.linkDevice()
        val pc = a.linkDevice(newPhone.s("offer"))
        phone.incoming(a.takeEvents().single())
        assertEquals(pc.linkCode(), newPhone.linkCode())
        a.confirmDevice(pc, true)
        phone.confirmDevice(newPhone, false)
        val (change, welcome) = a.takeEvents()
        b.incoming(change)
        val put = a.deviceJobs().single()
        val (meta, ct) = Blobs.pack(put.o("put").bytes(), obj())
        a.finishJob(put.s("id"), meta)
        phone.incoming(a.takeEvents().single())
        val get = phone.deviceJobs().single()
        phone.finishJob(get.s("id"), Obj(Blobs.unpack(get.o("meta"), ct).decodeToString()))
        assertTrue(phone.chats.isEmpty())
        phone.incoming(welcome)
        val linked = phone.chats.single()
        assertEquals("Привет", linked.history().single().s("text"))
        assertEquals(c.o("state").s("number"), linked.o("state").s("number"))
        phone.send(linked, "Я дома")
        b.incoming(phone.takeEvents().single())
        assertEquals("Аня", d.history().last().s("sender"))
        a.unlink(pc)
        val revoked = a.takeEvents()
        b.incoming(revoked.first())
        phone.incoming(revoked.first())
        assertFalse(linked.has("state"))
        assertEquals(2, Mls.members(d.o("state")).size)
    }

    private fun linkPhone(owner: Account, admin: Account): Account {
        val phone = mobile("Телефон")
        val newPhone = phone.linkDevice()
        val link = owner.linkDevice(newPhone.s("offer"))
        phone.incoming(owner.takeEvents().single())
        owner.confirmDevice(link, false)
        phone.confirmDevice(newPhone, false)
        if (owner !== admin) admin.incoming(owner.takeEvents().single())
        val (change, welcome) = admin.takeEvents()
        if (owner !== admin) owner.incoming(change)
        val put = owner.deviceJobs().single()
        val (meta, ct) = Blobs.pack(put.o("put").bytes(), obj())
        owner.finishJob(put.s("id"), meta)
        phone.incoming(owner.takeEvents().single())
        val get = phone.deviceJobs().single()
        phone.finishJob(get.s("id"), Obj(Blobs.unpack(get.o("meta"), ct).decodeToString()))
        phone.incoming(welcome)
        return phone
    }

    @Test
    fun linkedDeviceTakesThePersonOutOfTheGroup() {
        val a = mobile("Аня")
        val b = mobile("Борис")
        val room = a.newGroup("Дом")
        val main = b.accept(a.createInvite(room))
        a.takeEvents()
        a.incoming(b.takeEvents().single())
        b.incoming(a.takeEvents().first())
        val phone = linkPhone(b, a)
        val linked = phone.chats.single()
        val me = Mls.self(linked.o("state"))
        assertNotEquals(me.s("id"), me.s("person"))
        assertEquals(3, Mls.members(room.o("state")).size)
        assertFalse(phone.project().chats.single().people.single { it.mine }.admin)

        // Only the main device may choose which device to remove.
        val target = Mls.self(main.o("state")).bin("key").hex()
        phone.requestChange(linked, obj("type" to "device-remove", "target" to target))
        val rejected = phone.takeEvents().single()
        assertThrows(IllegalArgumentException::class.java) { a.incoming(rejected) }
        assertTrue(a.takeEvents().isEmpty())
        assertEquals(3, Mls.members(room.o("state")).size)
        linked.remove("requests")

        phone.leaveGroup(linked)
        assertFalse(phone.writable(linked))
        a.incoming(phone.takeEvents().single())
        val removal = a.takeEvents().single()
        b.incoming(removal)
        phone.incoming(removal)
        assertFalse(main.has("state"))
        assertFalse(linked.has("state"))
        assertEquals(1, Mls.members(room.o("state")).size)
    }

    @Test
    fun linkedDeviceOfTheAdministratorCannotLeave() {
        val a = mobile("Аня")
        a.newGroup("Дом")
        a.takeEvents()
        val phone = linkPhone(a, a)
        val linked = phone.chats.single()
        assertFalse(linked.isAdmin())
        // The screen then says that another device manages the group.
        val view = phone.project().chats.single()
        assertFalse(view.admin)
        assertTrue(view.people.single { it.mine }.admin)
        assertThrows(IllegalArgumentException::class.java) { phone.leaveGroup(linked) }
        assertTrue(phone.writable(linked))
        assertTrue(phone.takeEvents().isEmpty())
    }

    @Test
    fun invalidDeviceCredentialSignatureIsTreatedAsStandalonePerson() {
        val a = mobile("Аня")
        val c = a.newGroup("Команда")
        val owner = Mls.self(c.o("state"))
        val badCred =
            obj(
                "n" to "Подделка",
                "d" to id(),
                "o" to Mls.ref(c.o("state").getInt("suite"), owner.bin("key")),
                "c" to randomBytes(64).b64(),
            )
        val forged =
            Native.run(
                "generate",
                "suite" to c.o("state").getInt("suite"),
                "credential" to badCred.bytes().b64(),
            )
        val next = Mls.commit(c.o("state"), add = listOf(forged.s("kp")))
        Mls.install(c, next)
        val members = Mls.members(c.o("state"))
        assertEquals(2, members.size)
        val added = members.single { it.s("id") != Mls.self(c.o("state")).s("id") }
        assertEquals(added.s("id"), added.s("person"))
        assertEquals("", added.s("device"))
    }

    @Test
    fun adminHandoverCertChainSurvivesRejoinAndDeviceLink() {
        val a = mobile("Аня")
        val b = mobile("Борис")
        val c = mobile("Вера")
        val d = mobile("Дима")
        val room = a.newGroup("Совет")
        val bRoom = b.accept(a.createInvite(room))
        a.takeEvents()
        a.incoming(b.takeEvents().single())
        b.incoming(a.takeEvents().first())
        val cRoom = c.accept(a.createInvite(room))
        a.takeEvents()
        a.incoming(c.takeEvents().single())
        val (cWelcome, cCommit) = a.takeEvents()
        c.incoming(cWelcome)
        b.incoming(cCommit)
        val dRoom = d.accept(a.createInvite(room))
        a.takeEvents()
        a.incoming(d.takeEvents().single())
        val (dWelcome, dCommit) = a.takeEvents()
        d.incoming(dWelcome)
        b.incoming(dCommit)
        c.incoming(dCommit)

        // D misses both A -> B and B -> C handovers.
        a.handOver(room, Mls.self(bRoom.o("state")).s("person"))
        val handover1 = a.takeEvents().single()
        b.incoming(handover1)
        c.incoming(handover1)
        b.handOver(bRoom, Mls.self(cRoom.o("state")).s("person"))
        val handover2 = b.takeEvents().single()
        a.incoming(handover2)
        c.incoming(handover2)
        assertTrue(cRoom.isAdmin())
        assertEquals(2, cRoom.a("certs").length())
        assertEquals(0, dRoom.a("certs").length())

        // D sees a message from C at a newer epoch and rejoins.
        c.send(cRoom, "Пропущено")
        d.incoming(c.takeEvents().single())
        d.maintainChat(dRoom, now() + RECOVER_MS + 1)
        assertTrue(c.incoming(d.takeEvents().single()))
        val (_, rejoinWelcome) = c.takeEvents()
        assertTrue(d.incoming(rejoinWelcome))
        assertEquals(2, dRoom.a("certs").length())

        // Link a second device to D; linked device must inherit valid certs and drop invalid ones.
        val tablet = mobile("Планшет")
        val newTablet = tablet.linkDevice()
        val link = d.linkDevice(newTablet.s("offer"))
        tablet.incoming(d.takeEvents().single())
        d.confirmDevice(link, false)
        tablet.confirmDevice(newTablet, false)
        assertTrue(c.incoming(d.takeEvents().single()))
        val (addCommit, addWelcome) = c.takeEvents()
        d.incoming(addCommit)
        val put = d.deviceJobs().single()
        val archiveObj = put.o("put")
        archiveObj.a("convs").getJSONObject(0).a("certs").put(obj("k" to "bad", "s" to "bad"))
        val (meta, ct) = Blobs.pack(archiveObj.bytes(), obj())
        d.finishJob(put.s("id"), meta)
        tablet.incoming(d.takeEvents().single())
        val get = tablet.deviceJobs().single()
        tablet.finishJob(get.s("id"), Obj(Blobs.unpack(get.o("meta"), ct).decodeToString()))
        tablet.incoming(addWelcome)
        val linkedRoom = tablet.chats.single()
        assertEquals(2, linkedRoom.a("certs").length())
    }

    @Test
    fun staleOrExpiredRequestsDoNotRollbackCommitAndHandOverRejectsBot() {
        val a = mobile("Аня")
        val b = mobile("Борис")
        val room = a.newGroup("Проект")
        val bRoom = b.accept(a.createInvite(room))
        a.takeEvents()
        a.incoming(b.takeEvents().single())
        b.incoming(a.takeEvents().first())

        bRoom.put(
            "requests",
            arr(
                obj(
                    "type" to "device-add",
                    "kp" to randomBytes(64).b64(),
                    "key" to "00".repeat(32),
                    "wt" to randomBytes(16).hex(),
                    "wk" to randomBytes(32).b64(),
                ),
                obj(
                    "type" to "leave",
                    "target" to Mls.self(bRoom.o("state")).bin("key").hex(),
                    "at" to now() - 31L * 86400_000L,
                ),
            ),
        )
        a.handOver(room, Mls.self(bRoom.o("state")).s("person"))
        val handover = a.takeEvents().single()
        b.incoming(handover)
        assertTrue(bRoom.isAdmin())
        assertEquals(0, bRoom.a("requests").length())
        assertFalse(bRoom.has("left"))

        val botCred = obj("n" to "Бот", "d" to id(), "b" to obj())
        val botId =
            Native.run(
                "generate",
                "suite" to bRoom.o("state").getInt("suite"),
                "credential" to botCred.bytes().b64(),
            )
        val withBot = Mls.commit(bRoom.o("state"), add = listOf(botId.s("kp")))
        Mls.install(bRoom, withBot)
        val botMember = Mls.members(bRoom.o("state")).single { it.optBoolean("bot") }
        assertTrue(runCatching { b.handOver(bRoom, botMember.s("person")) }.isFailure)
    }

    @Test
    fun linkedDeviceAcceptsNoSlashLinkAndCanEditImportedMessages() {
        val a = mobile("Аня")
        val b = mobile("Борис")
        val room = a.newGroup("Чат")
        val bRoom = b.accept(a.createInvite(room))
        a.takeEvents()
        a.incoming(b.takeEvents().single())
        b.incoming(a.takeEvents().first())
        a.send(room, "До привязки")
        val sentUid = room.history().single().s("uid")
        b.incoming(a.takeEvents().single())

        val phone = mobile("Телефон")
        val newPhone = phone.linkDevice()
        val offerNoSlash = newPhone.s("offer").replace("/app/#l=", "/app#l=")
        assertTrue(isDeviceLink(newPhone.s("offer")))
        assertTrue(isDeviceLink(offerNoSlash))
        assertFalse(isDeviceLink("https://evil.example/app/#l=abc"))
        val pc = a.linkDevice(offerNoSlash)
        phone.incoming(a.takeEvents().single())
        a.confirmDevice(pc, true)
        phone.confirmDevice(newPhone, false)
        val (change, welcome) = a.takeEvents()
        b.incoming(change)
        val put = a.deviceJobs().single()
        val (meta, ct) = Blobs.pack(put.o("put").bytes(), obj())
        a.finishJob(put.s("id"), meta)
        phone.incoming(a.takeEvents().single())
        val get = phone.deviceJobs().single()
        phone.finishJob(get.s("id"), Obj(Blobs.unpack(get.o("meta"), ct).decodeToString()))
        phone.incoming(welcome)
        val linked = phone.chats.single()
        val imported = linked.history().single()
        assertEquals(Mls.self(room.o("state")).s("person"), imported.s("person"))

        phone.change(linked, sentUid, "edit", "Исправлено с телефона")
        assertEquals("Исправлено с телефона", linked.history().single().s("text"))
        b.incoming(phone.takeEvents().single())
        assertEquals("Исправлено с телефона", bRoom.history().single().s("text"))
    }

    @Test
    fun postWelcomeInviteExpiryAndSubscriptions() {
        val admin = mobile("Админ")
        val member = mobile("Гость")
        val group = admin.newGroup("Группа")
        val memberGroup = member.accept(admin.createInvite(group))
        admin.takeEvents()
        admin.incoming(member.takeEvents().single())
        member.incoming(admin.takeEvents().first())
        assertFalse(memberGroup.has("invite"))
        assertFalse(memberGroup.has("inviteUntil"))

        val a = mobile("Аня")
        val b = mobile("Борис")
        val aDirect = a.newDirect("Борис")
        val link = aDirect.s("link")
        val inv = Invites.parse(link)
        val helloTag = Wire.tag(inv.bin("secret"), "hello")
        a.takeEvents()
        val bDirect = b.accept(link)
        a.incoming(b.takeEvents().single())
        b.incoming(a.takeEvents().single())
        assertTrue(bDirect.has("state"))
        assertTrue(bDirect.has("invite"))
        assertTrue(bDirect.has("inviteUntil"))
        assertTrue(helloTag in b.subscriptions())
        val afterGrace = bDirect.getLong("inviteUntil")
        assertFalse(b.hasExpired(afterGrace - 1))
        assertTrue(b.hasExpired(afterGrace))
        bDirect.put("inviteUntil", now() - 1)
        assertFalse(helloTag in b.subscriptions())
        assertTrue(b.expire(now()))
        assertFalse(bDirect.has("invite"))
        assertFalse(bDirect.has("inviteUntil"))
    }

    @Test
    fun editingGroupInviteMessageIsRejected() {
        val a = mobile("Аня")
        val b = mobile("Борис")
        val room = a.newGroup("Тест")
        b.accept(a.createInvite(room))
        a.takeEvents()
        a.incoming(b.takeEvents().single())
        b.incoming(a.takeEvents().first())
        val otherGroup = a.newGroup("Другая")
        val inviteLink = a.createInvite(otherGroup)
        val inv = Invites.parse(inviteLink)
        val payload =
            obj(
                "id" to id(),
                "t" to "group-invite",
                "g" to "Другая",
                "inv" to
                    obj(
                        "v" to 2,
                        "n" to "Аня",
                        "s" to inv.bin("secret").url64(),
                        "f" to inv.bin("fp").url64(),
                        "r" to arr(Wire.relays.first()),
                    ),
            )
        a.applyPayload(room, Mls.self(room.o("state")), payload)
        val inviteLine = room.history().single()
        assertTrue(inviteLine.has("link"))
        assertTrue(
            runCatching { a.change(room, inviteLine.s("uid"), "edit", "Подмена") }.isFailure
        )
    }
}
