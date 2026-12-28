package org.echolinux.android

import java.io.File
import org.junit.Assert.*
import org.junit.Test

private const val ROOT = "../.."

/** The web client of this repository, see shared-native/web/peer.js. Deno refuses it the network. */
private class Web(net: String = "clear") :
    OtherClient(
        "deno",
        "run",
        "--no-prompt",
        "--no-remote",
        "--config=$ROOT/bots/deno.json",
        "$ROOT/shared-native/web/peer.js",
        net,
    )

class WebTest {
    // The same messages for all native clients.
    private val samples = Obj(File("$ROOT/shared-native/web/samples.json").readText())
    private val suites = listOf(Wire.PQ, Wire.CLASSIC)

    private fun Account.receive(answer: Obj) =
        answer
            .events()
            .filter { Wire.destination(it) in subscriptions() }
            .forEach { incoming(it) }

    private fun Account.events() = Arr(takeEvents())

    private fun Obj.texts() = a("texts").strings()

    private fun link(answer: Obj) = Wire.BASE + "#i=" + answer.s("fragment")

    private fun fragment(link: String) = link.substringAfter("#i=")

    /** Both sides have the same members and can read each other. */
    private fun Web.talk(a: Account, chat: Obj, text: String) {
        a.send(chat, "Android $text")
        val answer = ask("events" to a.events(), "say" to "Web $text")
        assertTrue("Android $text" in answer.texts())
        a.receive(answer)
        assertEquals("Web $text", chat.history().last().s("text"))
        val state = chat.o("state")
        assertEquals(answer.s("tag"), chat.s("tag"))
        assertEquals(answer.s("code"), state.s("number"))
        assertEquals(answer.getInt("epoch"), state.getInt("epoch"))
    }

    @Test
    fun webInvites() {
        for (suite in suites) for (preview in listOf(true, false)) Web().use { web ->
            val a = mobile()
            val offer = web.ask("create" to true, "pq" to (suite == Wire.PQ))
            val invite = Invites.parse(link(offer))
            assertEquals(suite, invite.getInt("suite"))
            assertFalse(invite.has("onion"))
            val hello = offer.events().single()
            val body = Wire.open(invite.bin("secret"), "hello", hello.s("content"))
            val chat = a.accept(link(offer), if (preview) body else null)
            if (!preview) assertTrue(a.incoming(hello))
            a.receive(web.ask("events" to a.events()))
            assertEquals("Hola!", chat.history().first().s("text"))
            web.talk(a, chat, "1")
            if (chat.isAdmin()) a.renew(chat)
            a.receive(web.ask("events" to a.events(), "rotate" to !chat.isAdmin()))
            web.talk(a, chat, "2")
            assertEquals(2, chat.o("state").getInt("epoch"))
        }
    }

    @Test
    fun androidInvites() {
        for (suite in suites) Web().use { web ->
            val a = mobile()
            val chat = a.newDirect("Zoë", suite)
            val invite = fragment(chat.s("link"))
            web.ask("invite" to invite, "events" to a.events())
            a.receive(web.ask("accept" to invite))
            web.ask("events" to a.events())
            web.talk(a, chat, "1")
            a.renew(chat)
            web.talk(a, chat, "2")
        }
    }

    /** Each client can be in another network. Tor Browser reaches only the .onion relays. */
    @Test
    fun differentNetworks() {
        for (net in listOf("tor", "clear")) for (mode in listOf("clear", "tor", "tor-browser")) Web(
                mode
            )
            .use { web ->
                val a = mobile()
                a.profile(a.name, net)
                val offer = web.ask("create" to true, "pq" to true)
                val onlyOnion = mode == "tor-browser"
                assertEquals(onlyOnion, Invites.parse(link(offer)).optBoolean("onion"))
                if (onlyOnion && net == "clear") {
                    assertTrue(runCatching { a.accept(link(offer)) }.isFailure)
                    return@use
                }
                val chat = a.accept(link(offer))
                a.receive(offer)
                a.receive(web.ask("events" to a.events()))
                web.talk(a, chat, "1")
                assertEquals(net, chat.s("net"))
                val other = web.ask("say" to "Bye")
                assertEquals(if (mode == "clear") "clear" else "tor", other.s("net"))
                a.receive(other)
                assertEquals("Bye", chat.history().last().s("text"))
            }
    }

    @Test
    fun botAndCards() =
        Web().use { web ->
            val a = mobile()
            val notice = web.ask("bot" to samples.o("bot"))
            assertTrue(Invites.parse(link(notice)).optBoolean("bot"))
            val chat = a.accept(link(notice))
            a.receive(notice)
            a.receive(web.ask("events" to a.events()))
            fun view() = a.project().chats.single()
            assertTrue(view().bot)
            assertFalse(view().callable)
            assertEquals("library.example.org", view().botInfo!!.domain)
            assertEquals("search", view().commands.single().command)
            a.send(chat, "/search Dune")
            val answer = web.ask("events" to a.events(), "card" to samples.o("card"))
            assertTrue("/search Dune" in answer.texts())
            a.receive(answer)
            val card = view().messages.last()
            assertEquals("Dune", card.text)
            a.pressCard(chat, card.uid, "book:1")
            assertEquals("book:1", view().messages.last().pressed)
            val pressed = web.ask("events" to a.events(), "waitPress" to true)
            assertEquals("book:1", pressed.s("pressed"))
        }

    @Test
    fun paymentsAndPlacesInAGroup() =
        Web().use { web ->
            val a = mobile()
            val room = a.newGroup("Readers")
            val invite = fragment(a.createInvite(room))
            web.ask("invite" to invite, "events" to a.events())
            a.receive(web.ask("accept" to invite))
            web.ask("events" to a.events())
            a.sendPayment(room, "12,50", "Test", "ZZ3900000000001", "")
            val request = room.history().last().s("uid")
            val place = a.sendLocation(room, 5.1, 12.3456789, 15.0, 900)
            var answer =
                web.ask(
                    "events" to a.events(),
                    "paid" to true,
                    "loc" to samples.o("loc"),
                    "pay" to samples.o("pay"),
                )
            assertEquals(1250, answer.a("payments").getJSONObject(0).getInt("amt"))
            assertEquals(12.345679, answer.a("places").getJSONObject(0).getDouble("lon"), 0.0)
            a.receive(answer)
            val lines = a.project().chats.single().messages
            assertEquals(1, lines.single { it.uid == request }.pay!!.paid.size)
            val fromWeb = lines.last { it.pay != null }
            assertEquals(2705L, fromWeb.pay!!.amt)
            assertEquals(5.5, lines.last { it.loc != null }.loc!!.lat, 0.0)

            a.markPaid(room, fromWeb.uid, true)
            a.updateLocation(room, place, 9.1, 4.5)
            a.closePayment(room, request, "done")
            answer = web.ask("events" to a.events())
            assertEquals("done", answer.a("payments").getJSONObject(0).s("st"))
            assertEquals(1, answer.a("payments").getJSONObject(1).o("paid").length())
            assertEquals(9.1, answer.a("places").getJSONObject(0).getDouble("lat"), 0.0)
        }

    @Test
    fun files() =
        Web().use { web ->
            val clear = randomBytes(16384)
            val (info, sealed) = Blobs.pack(clear, obj("name" to "test.bin"))
            val back = web.ask("file" to obj("meta" to info, "data" to sealed.b64()))
            assertArrayEquals(clear, Blobs.unpack(back.o("meta"), back.bin("ciphertext")))
        }

    @Test
    fun chatsMoveFromTheWeb() =
        Web("tor").use { web ->
            val friend = mobile()
            val offer = web.ask("create" to true, "pq" to true)
            val theirs = friend.accept(link(offer))
            friend.receive(offer)
            friend.receive(web.ask("events" to friend.events()))
            web.talk(friend, theirs, "1")

            val phone = mobile()
            val device = phone.linkDevice()
            val archive = web.ask("oldLink" to device.s("offer").substringAfter("#l="))
            phone.receive(archive)
            assertEquals(archive.s("linkCode"), device.linkCode())
            phone.confirmDevice(device, true)
            phone.receive(archive) // The new subscription returns the Welcome.
            val job = phone.deviceJobs().single()
            val sealed = archive.o("blobs").bin(job.o("meta").s("x"))
            val clear = Blobs.unpack(job.o("meta"), sealed).decodeToString()
            phone.finishJob(job.s("id"), Obj(clear))
            val chat = phone.chats.single()
            val expected = listOf("Hola!" to true, "Android 1" to false, "Web 1" to true)
            assertEquals(expected, chat.history().map { it.s("text") to it.optBoolean("mine") })
            // The web client names its own messages without their author. Replies need it.
            assertEquals(theirs.history().map { it.s("uid") }, chat.history().map { it.s("uid") })
            assertEquals("tor", chat.s("net"))
            friend.receive(archive)
            web.talk(phone, chat, "2")
        }
}
