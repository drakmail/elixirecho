package org.echolinux.android

import java.io.Closeable
import org.junit.Assert.*
import org.junit.Test

/** Another client in its own process. It answers each line of JSON with one line. */
internal open class OtherClient(vararg command: String) : Closeable {
    private val peer =
        ProcessBuilder(*command).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    private val input = peer.outputStream.bufferedWriter()
    private val output = peer.inputStream.bufferedReader()

    fun ask(vararg request: Pair<String, Any?>): Obj {
        input.write(obj(*request).toString())
        input.newLine()
        input.flush()
        val response = Obj(checkNotNull(output.readLine()))
        check(!response.has("error")) { "${request.first()}: ${response.get("error")}" }
        return response
    }

    override fun close() {
        input.close()
        peer.waitFor()
        output.close()
        assertEquals(0, peer.exitValue())
    }
}

private class Linux : OtherClient(System.getProperty("echo.peer")) {
    fun cmd(op: String, vararg args: Pair<String, Any?>) = ask("op" to op, *args)

    fun receive(e: Obj) =
        cmd("receive", "event" to e).also { assertTrue(it.getBoolean("accepted")) }
}

internal fun mobile(name: String = "Android") = Account().apply { profile(name, "tor") }

internal fun Account.takeEvents() =
    outbox().also { list -> list.forEach { assertTrue(ack(it.s("id"))) } }

internal fun Obj.events() = a("events").objects()

class InteropTest {
    @Test
    fun desktopIgnoresTheSecretAndTheMarkOfAndroid() =
        Linux().use { pc ->
            val a = mobile()
            val room = a.newGroup("Семья")
            pc.cmd("inspect", "link" to a.createInvite(room))
            pc.receive(a.takeEvents().single())
            a.incoming(pc.cmd("accept").events().single())
            pc.receive(a.takeEvents().first())
            for ((i, text) in listOf("Первое", "Второе").withIndex()) {
                a.send(room, text)
                assertNotNull(room.wakeKey())
                val got = pc.receive(a.takeEvents().single())
                val lines = got.a("history").objects()
                assertEquals(i + 1, lines.size)
                assertEquals(text, lines.last().s("text"))
                assertFalse(got.toString().contains(room.o("wake").s("k")))
                // The secret comes again a week later.
                room.o("wake").put("told", now() - 8 * 86400000L)
            }
            a.incoming(pc.cmd("send", "text" to "Ответ").events().single())
            assertEquals("Ответ", room.history().last().s("text"))
        }

    @Test
    fun commitMustBeAPrivateMessage() =
        Linux().use { pc ->
            for (suite in listOf(Wire.PQ, Wire.CLASSIC)) {
                val keys = Mls.identity("Bob", suite)
                val admin = Mls.commit(Mls.create(Mls.identity("Ada", suite)), listOf(keys.s("kp")))
                val state = Mls.join(keys, admin.s("welcome"))
                val open = pc.cmd("publicCommit", "snapshot" to admin.s("snapshot")).getString("body")
                assertThrows(IllegalArgumentException::class.java) {
                    Mls.receive(state, 0, open, obj())
                }
                val next = Mls.receive(state, 0, Mls.commit(admin).s("body"), obj())
                assertEquals(state.getInt("epoch") + 1, next.getInt("epoch"))
            }
        }

    @Test
    fun androidRecoversFromMissingDesktopCommit() =
        Linux().use { pc ->
            val a = mobile()
            val guest = a.accept(pc.cmd("group").s("link"))
            val response = pc.receive(a.takeEvents().single())
            response
                .events()
                .filter { Wire.destination(it) in a.subscriptions() }
                .forEach { a.incoming(it) }
            val update = pc.cmd("maintain", "after" to ROTATION_MS + 5000)
            assertTrue(update.events().isNotEmpty())
            a.incoming(pc.cmd("send", "text" to "Пропуск").events().single())
            a.maintainChat(guest, now() + RECOVER_MS + 1)
            val follow = pc.receive(a.takeEvents().single())
            val tag = guest.o("rejoin").s("wt")
            a.incoming(follow.events().single { Wire.destination(it) == tag })
            a.send(guest, "После восстановления")
            assertEquals(
                "После восстановления",
                pc.receive(a.takeEvents().single()).a("history").objects().last().s("text"),
            )
        }

    @Test
    fun androidAnswersDelayedDesktopRejoin() =
        Linux().use { pc ->
            val a = mobile()
            val room = a.newGroup("Семья")
            pc.cmd("inspect", "link" to a.createInvite(room))
            pc.receive(a.takeEvents().single())
            val join = pc.cmd("accept")
            a.incoming(join.events().single())
            pc.receive(a.takeEvents().first())
            a.renew(room)
            a.takeEvents()
            a.send(room, "Пропуск")
            pc.receive(a.takeEvents().single())
            val recovery = pc.cmd("maintain", "after" to RECOVER_MS + 5000)
            assertTrue(a.incoming(recovery.events().single()))
            pc.receive(a.takeEvents().last())
            a.incoming(pc.cmd("send", "text" to "Снова в чате").events().single())
            assertEquals("Снова в чате", room.history().last().s("text"))
        }

    @Test
    fun desktopInvitesWithAndWithoutPreview() {
        for (suite in listOf(true, false)) for (useHello in listOf(true, false)) Linux().use { pc ->
            pc.cmd("tor")
            val offer = pc.cmd("invite", "text" to "Привет 🍋", "pq" to suite)
            val link = offer.s("link")
            val hello = offer.events().single()
            val invite = Invites.parse(link)
            val preview = Wire.open(invite.bin("secret"), "hello", hello.s("content"))
            val a = mobile()
            val c = a.accept(link, if (useHello) preview else null)
            if (!useHello) {
                assertTrue(a.incoming(hello))
                a.send(c, "Ответ из очереди")
            }
            val reply = pc.receive(a.takeEvents().first())
            for (e in reply.events()) assertTrue(a.incoming(e))
            assertTrue(c.has("state"))
            assertEquals(reply.s("number"), c.o("state").s("number"))
            assertEquals(reply.s("tag"), c.s("tag"))
            assertEquals("Привет 🍋", c.history().first().s("text"))
            for (event in a.takeEvents()) pc.receive(event).events().forEach { a.incoming(it) }
            val restored = Account(a.data.copy())
            val chat = restored.chats.single()
            pc.cmd("reload")
            restored.send(chat, "テスト 👋")
            val received = pc.receive(restored.takeEvents().single())
            assertEquals("テスト 👋", received.a("history").objects().last().s("text"))
            received.events().forEach { restored.incoming(it) }
            assertEquals("d", chat.history().last().s("delivery"))
            val desktop = pc.cmd("send", "text" to "С компьютера").events().single()
            assertTrue(restored.incoming(desktop))
            assertFalse(restored.incoming(desktop))
            assertEquals("С компьютера", chat.history().last().s("text"))
        }
    }

    @Test
    fun androidInvitesAndModifiesMessage() =
        Linux().use { pc ->
            val a = mobile()
            val c = a.newDirect("Linux")
            val link = c.s("link")
            pc.cmd("inspect", "link" to link)
            pc.receive(a.takeEvents().single())
            val reply = pc.cmd("accept")
            reply.events().forEach { assertTrue(a.incoming(it)) }
            assertEquals(reply.s("number"), c.o("state").s("number"))
            a.send(c, "раз")
            val message = c.history().last()
            val uid = message.s("uid")
            pc.receive(a.takeEvents().single())
            a.change(c, uid, "edit", "два")
            assertEquals(
                "два",
                pc.receive(a.takeEvents().single()).a("history").objects().last().s("text"),
            )
            a.change(c, uid, "react", "👍")
            assertTrue(
                pc.receive(a.takeEvents().single())
                    .a("history")
                    .objects()
                    .last()
                    .o("reactions")
                    .length() > 0
            )
            a.send(c, "три", uid)
            assertEquals(
                uid,
                pc.receive(a.takeEvents().single()).a("history").objects().last().s("reply"),
            )
            a.change(c, uid, "del")
            assertTrue(
                pc.receive(a.takeEvents().single())
                    .a("history")
                    .objects()
                    .first()
                    .optBoolean("deleted")
            )
        }

    @Test
    fun groupJoinAndRemoval() =
        Linux().use { pc ->
            val a = mobile()
            val offer = pc.cmd("group")
            val c = a.accept(offer.s("link"))
            val response = pc.receive(a.takeEvents().single())
            for (e in response.events()) if (Wire.destination(e) in a.subscriptions())
                runCatching { a.incoming(e) }
            assertTrue(c.optBoolean("group"))
            assertEquals(response.s("number"), c.o("state").s("number"))
            a.send(c, "В группу")
            assertEquals(
                "В группу",
                pc.receive(a.takeEvents().single()).a("history").objects().last().s("text"),
            )
            val change = pc.cmd("remove").events().single()
            assertTrue(a.incoming(change))
            assertTrue(c.optBoolean("closed"))
            assertFalse(c.has("state"))
        }

    @Test
    fun linkedDeviceArchiveAndEncryptedFiles() =
        Linux().use { pc ->
            pc.cmd("tor")
            val b = mobile("Собеседник")
            val c = b.accept(pc.cmd("invite").s("link"))
            pc.receive(b.takeEvents().single()).events().forEach { b.incoming(it) }
            val event = pc.cmd("send", "text" to "Старая история").events().single()
            assertTrue(b.incoming(event))
            val phone = mobile()
            val device = phone.linkDevice()
            val hello = pc.cmd("link", "link" to device.s("offer"))
            assertTrue(phone.incoming(hello.events().single()))
            assertEquals(device.linkCode(), hello.s("code"))
            val sync = pc.cmd("confirm")
            for (e in sync.events()) {
                if (Wire.destination(e) in b.subscriptions()) b.incoming(e)
                if (Wire.destination(e) in phone.subscriptions()) phone.incoming(e)
            }
            assertTrue(phone.deviceJobs().isEmpty())
            phone.confirmDevice(device, true)
            // The new subscription returns the Welcome sent before confirmation.
            for (e in sync.events()) if (Wire.destination(e) in phone.subscriptions()) phone.incoming(e)
            val job = phone.deviceJobs().single()
            val archive = Obj(Blobs.unpack(job.o("meta"), sync.bin("cipher")).decodeToString())
            phone.finishJob(job.s("id"), archive)
            val linked = phone.chats.single()
            assertEquals(c.o("state").s("number"), linked.o("state").s("number"))
            assertEquals("Старая история", linked.history().last().s("text"))
            phone.send(linked, "С телефона")
            val message = phone.takeEvents().single()
            assertTrue(b.incoming(message))
            assertEquals("С телефона", c.history().last().s("text"))
            pc.receive(message)
            val plain = randomBytes(512)
            val (info, cipher) = Blobs.pack(plain, obj("name" to "test.bin"))
            assertArrayEquals(
                plain,
                pc.cmd("unpack", "data" to cipher.b64(), "file" to info).bin("clear"),
            )
            cipher[0] = (cipher[0].toInt() xor 1).toByte()
            assertTrue(runCatching { Blobs.unpack(info, cipher) }.isFailure)
        }

    @Test
    fun pollsPaymentsAndLocationInteropWithDesktop() {
        Linux().use { pc ->
            pc.cmd("tor")
            val a = mobile()
            val room = a.accept(pc.cmd("group").s("link"))
            val joined = pc.receive(a.takeEvents().single())
            joined.events().filter { Wire.destination(it) in a.subscriptions() }.forEach { a.incoming(it) }

            // Android poll -> Desktop votes -> Android closes
            a.sendPoll(room, "Drink?", listOf("Tea", "Coffee"), false)
            val pollUid = room.history().last().s("uid")
            val pcAfterPoll = pc.receive(a.takeEvents().single())
            assertEquals("poll", pcAfterPoll.a("history").objects().last().s("type"))
            val voteEv =
                pc.cmd(
                    "perform",
                    "action" to "control",
                    "input" to obj("uid" to pollUid, "kind" to "vote", "value" to arr(1)),
                ).events().single()
            assertTrue(a.incoming(voteEv))
            assertEquals(listOf(1), a.project().chats.single().messages.last().poll!!.votes.values.single())
            a.closePoll(room, pollUid)
            assertTrue(pc.receive(a.takeEvents().single()).a("history").objects().last().optBoolean("closed"))

            // Desktop payment -> Android marks paid -> Desktop settles
            val payEv =
                pc.cmd(
                    "perform",
                    "action" to "pay",
                    "input" to
                        obj(
                            "amount" to "24.50",
                            "name" to "EchoLinux",
                            "iban" to "DE89370400440532013000",
                            "why" to "Books",
                        ),
                ).events().single()
            assertTrue(a.incoming(payEv))
            val payLine = a.project().chats.single().messages.last()
            assertEquals(2450L, payLine.pay!!.amt)
            a.markPaid(room, payLine.uid, true)
            val pcAfterPaid = pc.receive(a.takeEvents().single())
            assertTrue(pcAfterPaid.a("history").objects().last().o("pay").o("paid").length() == 1)
            val closePayEv =
                pc.cmd(
                    "perform",
                    "action" to "control",
                    "input" to obj("uid" to payLine.uid, "kind" to "pay-close", "value" to "done"),
                ).events().single()
            assertTrue(a.incoming(closePayEv))
            assertEquals("done", a.project().chats.single().messages.last().pay!!.status)

            // Android live location -> Desktop receives & sees update and stop
            val locUid = a.sendLocation(room, 52.520008, 13.404954, 15.0, 900)
            val pcLoc = pc.receive(a.takeEvents().single()).a("history").objects().last()
            assertEquals("loc", pcLoc.s("type"))
            assertEquals(52.520008, pcLoc.o("loc").getDouble("lat"), 1e-6)
            a.updateLocation(room, locUid, 52.525, 13.41, 10.0)
            val pcLocUpd = pc.receive(a.takeEvents().single()).a("history").objects().last()
            assertEquals(52.525, pcLocUpd.o("loc").getDouble("lat"), 1e-6)
            a.stopLocation(room, locUid)
            val pcLocStop = pc.receive(a.takeEvents().single()).a("history").objects().last()
            assertTrue(pcLocStop.o("loc").optBoolean("stopped"))
        }
    }

    @Test
    fun postsAndEncryptedReportsInteropWithDesktop() {
        Linux().use { pc ->
            pc.cmd("tor")
            val a = mobile()
            val room = a.accept(pc.cmd("group").s("link"))
            val joined = pc.receive(a.takeEvents().single())
            joined.events().filter { Wire.destination(it) in a.subscriptions() }.forEach { a.incoming(it) }

            // Desktop (admin) posts -> Android sees it in feed, replies, takes, and sends encrypted report
            val postEv =
                pc.cmd(
                    "perform",
                    "action" to "post",
                    "input" to obj("text" to "Desktop news", "category" to "news", "shareable" to true),
                ).events().single()
            assertTrue(a.incoming(postEv))
            val feedPost = a.project().posts.single()
            assertEquals("Desktop news", feedPost.text)
            assertTrue(a.project().newPosts)

            a.postAction(room, feedPost.uid, "post-reply", "From Android")
            val pcAfterReply = pc.receive(a.takeEvents().single())
            assertEquals("From Android", pcAfterReply.a("history").objects().last().a("replies").getJSONObject(0).s("text"))

            a.postAction(room, feedPost.uid, "post-take", "useful")
            val pcAfterTake = pc.receive(a.takeEvents().single())
            assertTrue(pcAfterTake.a("history").objects().last().o("takes").length() == 1)

            // Encrypted MLS leaf HPKE post-report from Android -> Desktop admin opens it
            a.postAction(room, feedPost.uid, "post-report", "spam")
            val pcAfterReport = pc.receive(a.takeEvents().single())
            val reports = pcAfterReport.a("history").objects().last().a("reports")
            assertEquals(1, reports.length())
            assertEquals("spam", reports.getJSONObject(0).s("r"))
        }
    }

    @Test
    fun botInviteAndCardInteropWithDesktop() {
        Linux().use { pc ->
            pc.cmd("tor")
            val botCred =
                obj(
                    "d" to "Friendly Echo bot",
                    "op" to "bots.elixirecho.org",
                    "cmds" to arr(obj("c" to "help", "d" to "Show commands")),
                )
            val offer = pc.cmd("botInvite", "name" to "HelperBot", "bot" to botCred)
            val link = offer.s("link")
            val hello = offer.events().single()
            val inv = Invites.parse(link)
            assertTrue(inv.optBoolean("bot"))

            val a = mobile()
            val c = a.accept(link)
            assertTrue(a.incoming(hello))
            val reply = pc.receive(a.takeEvents().single())
            reply.events().forEach { assertTrue(a.incoming(it)) }

            val view = a.project().chats.single()
            assertTrue(view.bot)
            assertFalse(view.callable)
            assertEquals("bots.elixirecho.org", view.botInfo!!.domain)
            assertEquals("help", view.commands.single().command)

            // Bot sends interactive card -> Android presses button -> Bot edits card
            val cardEv =
                pc.cmd(
                    "payload",
                    "payload" to
                        obj(
                            "t" to "card",
                            "text" to "Pick an option",
                            "buttons" to arr(arr("Yes", "yes"), arr("No", "no")),
                        ),
                ).events().single()
            assertTrue(a.incoming(cardEv))
            val cardLine = a.project().chats.single().messages.last()
            assertEquals(2, cardLine.buttons.size)
            a.pressCard(c, cardLine.uid, "yes")
            assertEquals("yes", a.project().chats.single().messages.last().pressed)
            a.takeEvents().forEach { pc.receive(it) }

            val editCardEv =
                pc.cmd(
                    "rawPayload",
                    "payload" to
                        obj(
                            "t" to "edit",
                            "to" to ref(cardLine.uid),
                            "text" to "Confirmed",
                            "buttons" to arr(arr("Done", "done")),
                        ),
                ).events().single()
            assertTrue(a.incoming(editCardEv))
            val editedCard = a.project().chats.single().messages.last()
            assertEquals("Confirmed", editedCard.text)
            assertEquals(1, editedCard.buttons.size)
            assertEquals("", editedCard.pressed)
        }
    }
}
