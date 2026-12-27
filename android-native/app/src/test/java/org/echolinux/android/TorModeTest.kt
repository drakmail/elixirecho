package org.echolinux.android

import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

/** The .onion relays, their links and the separation of the two networks. */
class TorModeTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    private fun label() = id() + id()

    private fun switch(net: String, vararg accounts: Account) =
        accounts.forEach { it.profile(it.name, net) }

    // Destinations

    @Test
    fun onlyTheOnionRelaysMayUseCleartext() {
        val xml = File("src/main/res/xml/network_security.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml)
        fun all(name: String) =
            doc.getElementsByTagName(name).let { list ->
                (0 until list.length).map { list.item(it) as Element }
            }
        val base = all("base-config").single()
        assertEquals("false", base.getAttribute("cleartextTrafficPermitted"))
        val exception = all("domain-config").single()
        assertEquals("true", exception.getAttribute("cleartextTrafficPermitted"))
        assertEquals(Wire.onions, all("domain").map { it.textContent })
        assertTrue(all("domain").all { it.getAttribute("includeSubdomains") == "false" })
        assertTrue(all("trust-anchors").isEmpty() && all("debug-overrides").isEmpty())
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue("android:networkSecurityConfig=\"@xml/network_security\"" in manifest)

        // The native library has the same list and refuses everything else.
        val rust = File("../../linux-native/src/tor/src/streams.rs").readText()
        val list = rust.substringAfter("const ONION_RELAYS").substringBefore("];")
        val hosts = Regex("\"([^\"]+)\"").findAll(list).map { it.groupValues[1] }
        assertEquals(Wire.onions, hosts.toList())
    }

    private fun failure(client: OkHttpClient, url: String): String? {
        val call = client.newCall(Request.Builder().url(url).build())
        return runCatching { call.execute().close() }.exceptionOrNull()?.message
    }

    @Test
    fun onionNamesNeverReachTheSystemResolver() {
        val asked = CopyOnWriteArrayList<String>()
        val dns = Dns { host ->
            asked += host
            throw IOException("Recorded")
        }
        val client = httpClient().newBuilder().dns(dns).build()
        for (host in Wire.onions + "example.onion" + "Example.ONION.") {
            for (scheme in listOf("http", "https"))
                assertEquals("Unknown .onion address", failure(client, "$scheme://$host/"))
            val failed = LinkedBlockingQueue<String>()
            val listener =
                object : WebSocketListener() {
                    override fun onFailure(
                        webSocket: WebSocket,
                        t: Throwable,
                        response: okhttp3.Response?,
                    ) {
                        failed += t.message.orEmpty()
                    }
                }
            client.newWebSocket(Request.Builder().url("ws://$host").build(), listener)
            assertEquals("Unknown .onion address", failed.poll(5, TimeUnit.SECONDS))
        }
        assertEquals(emptyList<String>(), asked.toList())
        assertEquals("Recorded", failure(client, "https://relay.invalid/"))
        assertEquals(listOf("relay.invalid"), asked.toList())
    }

    @Test
    fun torOpensOnionRelaysOnlyOnTheirPort() {
        ServerSocket(0, 4, loopback).use { server ->
            val tor = FakeTor(server.localPort)
            val route = ArtiSockets(tor, tor.start("unused").session)
            val client = httpClient(route)
            val known = Wire.onions.first()
            for (url in
                listOf(
                    "https://$known/",
                    "http://$known:443/",
                    "http://$known:8080/",
                    "http://www.$known/",
                    "http://$known./",
                    "http://example.onion/",
                    "https://example.onion/",
                ))
                assertEquals(url, "Unknown .onion address", failure(client, url))
            // Other names have no exception for port 80.
            assertEquals("Invalid Tor destination", failure(client, "http://relay.invalid/"))
            assertEquals(0, tor.opened.size)

            // The sockets check it as well.
            assertTrue(runCatching { route.lookup("example.onion") }.isFailure)
            fun connect(host: String, port: Int) =
                runCatching {
                    route.createSocket().use {
                        it.connect(InetSocketAddress(route.lookup(host).single(), port), 1000)
                    }
                }
            for (host in Wire.onions) {
                for (port in listOf(443, 81)) assertTrue(connect(host, port).isFailure)
                assertTrue(connect(host, 80).isSuccess)
            }
            assertTrue(connect("nostr.girino.org", 80).isFailure)
            assertEquals(Wire.onions.map { it to 80 }, tor.opened.toList())
        }
    }

    // Invitations

    private fun compact(mask: Int, tag: Int = 4): String {
        val data = byteArrayOf(tag.toByte()) + randomBytes(32) + mask.toByte() + "Аня".toByteArray()
        return Wire.BASE + "#i=" + data.url64()
    }

    private fun json(vararg hosts: String): String {
        val key = ByteArray(16).url64()
        val inv = obj("v" to 2, "n" to "Аня", "s" to key, "f" to key, "r" to arr(*hosts))
        return Wire.BASE + "#i=" + inv.bytes().url64()
    }

    @Test
    fun linksNameTheRelaysOfTheirMode() {
        fun mask(link: String) = link.substringAfter("#i=").unUrl()[33].toInt() and 0xff
        assertEquals(0xe7, mask(Invites.make("Аня", randomBytes(32), Wire.PQ)))
        assertEquals(0xff, mask(Invites.make("Аня", randomBytes(32), Wire.PQ, true)))
        val a = mobile()
        assertEquals(0xff, mask(a.createInvite(a.newGroup("Tor"))))
        switch("clear", a)
        assertEquals(0xe7, mask(a.createInvite(a.newGroup("Direct"))))
    }

    @Test
    fun onionOnlyLinksNeedTor() {
        fun onion(link: String) = Invites.parse(link).optBoolean("onion")
        for (mask in listOf(0, 0xe7, 0xff, 0x01, 0x19, 0x80))
            assertFalse("$mask", onion(compact(mask)))
        for (mask in listOf(0x18, 0x08, 0x10)) assertTrue("$mask", onion(compact(mask)))
        val regular = Wire.relays.first()
        assertFalse(onion(json(regular)))
        assertFalse(onion(json(Wire.onions.first(), regular)))
        assertTrue(onion(json(Wire.onions.first())))
        assertTrue(onion(json(Wire.onions.last(), "other.invalid")))
        for (hosts in listOf(listOf(), listOf("other.invalid"), listOf("example.onion")))
            assertTrue(runCatching { Invites.parse(json(*hosts.toTypedArray())) }.isFailure)

        // Links of the web client in Tor Browser: of a person and of a group.
        val person = "BAcHBwcHBwcHBwcHBwcHBwcJCQkJCQkJCQkJCQkJCQkJGFdlYiBUb3I"
        val group =
            "eyJ2IjoyLCJuIjoiV2ViIFRvciIsInMiOiJCd2NIQndjSEJ3Y0hCd2NIQndjSEJ3IiwiZiI6IkNRa0pDUWtK" +
                "Q1FrSkNRa0pDUWtKQ1EiLCJyIjpbImJpdGNvaW5yNmRlNWxrdng0dHB3ZG16cmRmZHBsYTVzeWEyYWZ3" +
                "cGNhYmp1cDJ4cGk1ZHVsYmFkLm9uaW9uIiwiZ25vc3RyMmpuYXBrNzJtbmFncTNjdXlrZm9uNzN0ZW16" +
                "cDc3aGNibmNuNHNpbGd0Nzdib3J1aWQub25pb24iXSwiZ2wiOjF9"
        for (link in listOf(person, group)) {
            assertEquals("Web Tor", Invites.parse(link).s("name"))
            val b = mobile("Борис")
            switch("clear", b)
            assertTrue(runCatching { b.accept(link) }.isFailure)
            assertTrue(b.chats.isEmpty() && b.outbox().isEmpty() && b.subscriptions().isEmpty())
            switch("tor", b)
            assertEquals("tor", b.accept(link).s("net"))
            assertEquals(1, b.outbox().size)
        }
    }

    @Test
    fun anOpenedLinkStaysInItsNetwork() {
        val b = mobile("Борис")
        val link = compact(0xff)
        assertNull(b.opened(link))
        val chat = b.accept(link)
        for (net in listOf("tor", "clear")) {
            switch(net, b)
            assertSame(chat, b.opened(link))
            assertTrue(runCatching { b.accept(link) }.isFailure)
        }
        assertEquals("tor", b.chats.single().s("net"))
        assertTrue(b.outbox().isEmpty() && b.subscriptions().isEmpty())
        b.close(chat)
        assertNull(b.opened(link))
        assertTrue(runCatching { b.accept(link) }.isFailure)
    }

    // Separation

    /** A record of the other network with the same labels, for example from an older version. */
    private fun Account.twin(chat: Obj, net: String) =
        chat.copy().also { data.a("chats").put(it.put("id", id()).put("net", net)) }

    @Test
    fun labelsOfTheOtherNetworkAreNotUsed() {
        val (a, _, rooms) = pairAccounts()
        val room = rooms.first
        val pending = a.newDirect("Bob")
        val device = a.linkDevice()
        a.takeEvents()
        assertEquals(4, a.subscriptions().size)
        val twins = listOf(a.twin(room, "clear"), a.twin(pending, "clear"))
        device.copy().put("id", id()).put("net", "clear").let { a.data.a("devices").put(it) }
        assertTrue(a.subscriptions().isEmpty())

        val other = a.newGroup("Other")
        a.send(room, "Hidden")
        a.send(other, "Visible")
        assertEquals(listOf(other.s("tag")), a.outbox().map(Wire::destination))
        assertEquals(setOf(other.s("tag"), other.controlTag()), a.subscriptions())
        assertEquals(2, a.queued())
        assertTrue(a.large().isEmpty())

        // A closed chat has no state, but its label is still known.
        twins.forEach(a::close)
        assertFalse(room.s("tag") in a.subscriptions())
        assertEquals(1, a.outbox().size)
        twins.forEach(a::forget)
        a.data.a("devices").remove(1)
        assertTrue(a.subscriptions().containsAll(setOf(room.s("tag"), other.s("tag"))))
        assertEquals(2, a.outbox().size)
    }

    @Test
    fun aRejoinStaysInItsNetwork() {
        val (_, b, rooms) = pairAccounts()
        val room = rooms.second
        val tag = label()
        room.put("rejoin", obj("wt" to tag))
        assertTrue(tag in b.subscriptions())
        val copy = b.twin(room, "clear")
        copy.put("tag", label())
        assertFalse(tag in b.subscriptions())
        assertTrue(room.s("tag") in b.subscriptions())
    }

    @Test
    fun aGroupCannotMoveToTheOtherNetwork() {
        for (closed in listOf(false, true)) {
            val (a, b, rooms) = pairAccounts()
            val (admin, member) = rooms
            val tag = member.s("tag")
            if (closed) b.close(member)
            a.takeEvents()
            switch("clear", a, b)
            admin.put("net", "clear")
            admin.remove("link")
            val second = b.accept(a.createInvite(admin))
            assertTrue(a.incoming(b.takeEvents().single()))
            val refused = a.takeEvents().count { runCatching { b.incoming(it) }.isFailure }
            assertEquals(1, refused)
            assertFalse(second.has("state"))
            assertEquals(closed, member.optBoolean("closed"))
            assertFalse(tag in b.subscriptions())
        }
    }

    @Test
    fun devicesAreLinkedInOneNetwork() {
        val phone = mobile("Телефон")
        val owner = mobile("Борис")
        val offer = phone.linkDevice().s("offer")
        assertEquals("tor", deviceOffer(offer).s("net"))
        switch("clear", owner)
        assertTrue(runCatching { owner.linkDevice(offer) }.isFailure)
        assertTrue(owner.outbox().isEmpty() && owner.subscriptions().isEmpty())
        switch("tor", owner)
        owner.linkDevice(offer)
        assertEquals(1, owner.outbox().size)
        // The web client and the desktop don't name the network.
        val old = deviceOffer(mobile().linkDevice().s("offer")).without("net")
        switch("clear", owner)
        owner.linkDevice(Wire.BASE + "#l=" + old.bytes().url64())
    }

    @Test
    fun archivesWithoutANetworkFollowTheirRelays() {
        fun accepted(net: String, change: Obj.() -> Unit): Boolean {
            val phone = mobile("Телефон")
            switch(net, phone)
            val device = phone.linkDevice()
            device.put("key", randomBytes(32).b64()).put("confirmed", true)
            phone.data
                .a("jobs")
                .put(obj("id" to "job", "device" to device.s("id"), "net" to net, "meta" to obj()))
            val entry = obj("tag" to label(), "groupId" to label()).apply(change)
            phone.finishJob("job", obj("v" to 1, "convs" to arr(entry)))
            return device.a("pending").length() == 1
        }
        for (net in listOf("tor", "clear")) {
            assertTrue(accepted(net) { put("net", net) })
            assertEquals(net == "tor", accepted(net) { put("net", "tor") })
            assertEquals(net == "clear", accepted(net) {})
            assertFalse(accepted(net) { put("net", "i2p") })
            val onions = Arr(Wire.onions)
            assertEquals(net == "tor", accepted(net) { put("relays", onions) })
            val both = Arr(Wire.onions + Wire.relays)
            assertEquals(net == "clear", accepted(net) { put("relays", both) })
        }
    }

    // Large events

    @Test
    fun largeServiceEventsBecomeFilesEarlierInTorMode() {
        for ((net, service) in listOf("tor" to 60000, "clear" to 100000)) {
            val a = mobile()
            switch(net, a)
            val c = a.newGroup("Room")
            fun large(size: Int, mark: String): Boolean {
                a.queue(c, c.s("tag"), "x".repeat(size), mark = mark)
                val event = a.outbox().single()
                return a.large().any { it === event }.also { a.takeEvents() }
            }
            assertFalse(large(service, ""))
            assertTrue(large(service + 1, ""))
            for (mark in listOf(LOUD, QUIET)) {
                assertFalse(large(100000, mark))
                assertTrue(large(100001, mark))
            }
        }
    }

    // Delivery

    @Test
    fun onionRelaysGetTheirCopyLater() {
        val (a, _, rooms) = pairAccounts()
        val room = rooms.first
        a.takeEvents()
        a.send(room, "Hi")
        val event = a.outbox().single()
        val id = event.s("id")
        assertTrue(a.ack(id, false))
        assertFalse(room.history().last().has("event"))
        assertTrue(a.outbox().isEmpty())
        assertEquals(0, a.queued())
        assertSame(event, a.late().single())
        assertFalse(a.ack(id, false))

        // It belongs to its network and survives a restart.
        switch("clear", a)
        assertTrue(a.late().isEmpty())
        assertFalse(a.ack(id))
        val next = Account(a.persistent().copy())
        switch("tor", next)
        assertEquals(id, next.late().single().s("id"))
        assertTrue(next.ack(id))
        assertTrue(next.late().isEmpty())

        // The message was sent, so the end of the wait is not a failure.
        switch("tor", a)
        assertTrue(a.expire(now() + 40 * 86400000L))
        assertEquals(0, a.data.a("queue").length())
        assertFalse(room.history().last().has("failed"))
    }

    @Test
    fun missedCopiesAreLimited() {
        val a = mobile()
        val c = a.newGroup("Room")
        val ids = List(503) { a.queue(c, c.s("tag"), "$it") }
        ids.forEach { assertTrue(a.ack(it, false)) }
        assertEquals(ids.takeLast(500), a.late().map { it.s("id") })
    }

    /** A relay that stores nothing. It answers only while [answers] is set. */
    private class Relay : AutoCloseable {
        val events = CopyOnWriteArrayList<String>()
        val requests = CopyOnWriteArrayList<Set<String>>()
        @Volatile var answers = true
        private val server = MockWebServer()
        private val listener =
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val msg = Arr(text)
                    if (msg.optString(0) == "EVENT") {
                        val id = msg.getJSONObject(1).s("id")
                        events += id
                        if (answers) webSocket.send(arr("OK", id, true, "").toString())
                    } else if (msg.optString(0) == "REQ") {
                        requests += msg.getJSONObject(2).a("#h").strings().toSet()
                        if (answers) webSocket.send(arr("EOSE", msg.getString(1)).toString())
                    }
                }
            }

        val url: String

        init {
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest) =
                        MockResponse.Builder().webSocketUpgrade(listener).build()
                }
            server.start()
            url = server.url("/").toString().replace("http:", "ws:")
        }

        override fun close() = server.close()
    }

    private class Pool(regular: Int, onions: Int) : AutoCloseable {
        val regular = List(regular) { Relay() }
        val onions = List(onions) { Relay() }
        val accepted = mutableListOf<String>()
        val stored = mutableListOf<String>()
        private val todo = LinkedBlockingQueue<() -> Unit>()
        val client = httpClient()
        val relays =
            Relays(
                { todo.add(it) },
                {},
                { accepted += it },
                this.regular.map { it.url },
                this.onions.map { it.url },
                { stored += it },
            )

        fun run(millis: Long = 6000, condition: () -> Boolean = { false }): Boolean {
            val start = now()
            while (!condition() && now() - start < millis) todo
                .poll(50, TimeUnit.MILLISECONDS)
                ?.invoke()
            return condition()
        }

        override fun close() {
            relays.stop()
            (regular + onions).forEach { it.close() }
        }
    }

    @Test
    fun directModeDoesNotUseOnionRelays() =
        Pool(2, 2).use { pool ->
            val event = Wire.packet(label(), "x")
            pool.relays.sync(pool.client, setOf(label()), listOf(event), false)
            assertTrue(pool.run { pool.accepted.isNotEmpty() })
            assertEquals(listOf(event.s("id")), pool.accepted)
            pool.run(300)
            assertEquals(2, pool.relays.online)
            assertTrue(pool.onions.all { it.requests.isEmpty() && it.events.isEmpty() })
            assertTrue(pool.stored.isEmpty())
        }

    @Test
    fun aSilentOnionRelayDelaysNothing() =
        Pool(2, 1).use { pool ->
            val onion = pool.onions.single()
            onion.answers = false
            val tag = label()
            val event = Wire.packet(tag, "x")
            val id = event.s("id")
            pool.relays.sync(pool.client, setOf(tag), listOf(event), true)
            assertTrue(pool.run { pool.stored.isNotEmpty() && onion.events.isNotEmpty() })
            assertTrue(pool.run { pool.relays.caughtUpOnce })
            assertTrue(pool.accepted.isEmpty())
            assertTrue(pool.relays.hearsEveryone)

            // Its copy goes only to this relay, and the next answer ends the wait.
            pool.relays.sync(pool.client, setOf(tag), emptyList(), true, listOf(event))
            pool.run(300)
            assertEquals(listOf(id), pool.regular.flatMap { it.events }.distinct())
            assertEquals(2, pool.regular.sumOf { it.events.size })
            onion.answers = true
            pool.relays.stop()
            pool.stored.clear()
            pool.relays.sync(pool.client, setOf(tag), emptyList(), true, listOf(event))
            assertTrue(pool.run { pool.accepted.isNotEmpty() })
            assertEquals(listOf(id), pool.accepted)
            assertEquals(2, pool.regular.sumOf { it.events.size })
            assertTrue(pool.stored.isEmpty())
        }

    @Test
    fun onionRelaysAloneDoNotConfirmAnEvent() =
        Pool(2, 2).use { pool ->
            pool.regular.forEach { it.answers = false }
            val tag = label()
            val event = Wire.packet(tag, "x")
            pool.relays.sync(pool.client, setOf(tag), listOf(event), true)
            assertTrue(pool.run { pool.onions.all { it.events.isNotEmpty() } })
            pool.run(500)
            assertTrue(pool.accepted.isEmpty() && pool.stored.isEmpty())
            pool.regular.forEach { it.answers = true }
            pool.regular.forEach { it.events.clear() }
            // The event goes to a relay again after a reconnect.
            pool.relays.stop()
            pool.relays.sync(pool.client, setOf(tag), listOf(event), true)
            assertTrue(pool.run { pool.accepted.isNotEmpty() })
            assertTrue(pool.regular.all { it.events.isNotEmpty() })
        }
}
