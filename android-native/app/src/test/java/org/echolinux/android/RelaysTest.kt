package org.echolinux.android

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.*
import org.junit.Test

class RelaysTest {
    // Linking a device depends on this: its Welcomes are requested only after confirmation.
    @Test
    fun aNewTagReturnsEventsStoredEarlier() {
        val todo = LinkedBlockingQueue<() -> Unit>()
        val (old, new) = List(2) { id() + id() }
        val time = now() / 1000 - 3 * 86400
        val stored =
            listOf(old, new).map {
                obj("tags" to arr(arr("h", it)), "content" to it, "created_at" to time)
            }
        val server = MockWebServer()
        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val msg = Arr(text)
                            if (msg.optString(0) != "REQ") return
                            val filter = msg.getJSONObject(2)
                            for (e in stored) {
                                if (e.s("content") !in filter.a("#h").strings()) continue
                                if (e.getLong("created_at") < filter.getLong("since")) continue
                                webSocket.send(arr("EVENT", msg.getString(1), e).toString())
                            }
                            webSocket.send(arr("EOSE", msg.getString(1)).toString())
                        }
                    }
                )
                .build()
        )
        server.start()
        val received = mutableListOf<String>()
        val client = httpClient()
        val relays =
            Relays(
                { todo.add(it) },
                { received.add(it.s("content")) },
                {},
                listOf(server.url("/").toString().replace("http:", "ws:")),
            )
        try {
            for (tags in listOf(setOf(old), setOf(old, new))) {
                relays.sync(client, tags, emptyList())
                val start = now()
                while (!relays.caughtUpOnce && now() - start < 8000) todo
                    .poll(100, TimeUnit.MILLISECONDS)
                    ?.invoke()
            }
            assertEquals(listOf(old, old, new), received)
        } finally {
            relays.stop()
            server.close()
        }
    }

    @Test
    fun backfillOverlapsBusySecondWithoutClosingLiveSubscription() {
        val todo = LinkedBlockingQueue<() -> Unit>()
        val tag = id() + id()
        val second = now() / 1000 - 30
        val events =
            List(351) { i ->
                obj(
                    "tags" to arr(arr("h", tag)),
                    "content" to "$i",
                    "created_at" to if (i < 180) second else second - 1 - (i - 180),
                )
            }
        val server = MockWebServer()
        val closed = java.util.concurrent.ConcurrentLinkedQueue<String>()
        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val msg = Arr(text)
                            val name = msg.optString(1)
                            if (msg.optString(0) == "CLOSE") closed.add(name)
                            if (msg.optString(0) != "REQ") return
                            val filter = msg.getJSONObject(2)
                            val until = filter.optLong("until", Long.MAX_VALUE)
                            val count = filter.getInt("limit")
                            for (e in
                                events.filter { it.getLong("created_at") <= until }.take(count)) {
                                webSocket.send(arr("EVENT", name, e).toString())
                            }
                            if (name != "echo")
                                webSocket.send(
                                    arr(
                                            "EVENT",
                                            "echo",
                                            obj(
                                                "tags" to arr(arr("h", tag)),
                                                "content" to "live",
                                                "created_at" to second + 1,
                                            ),
                                        )
                                        .toString()
                                )
                            webSocket.send(arr("EOSE", name).toString())
                        }
                    }
                )
                .build()
        )
        server.start()
        val received = mutableSetOf<String>()
        val relays =
            Relays(
                { todo.add(it) },
                { received.add(it.s("content")) },
                {},
                listOf(server.url("/").toString().replace("http:", "ws:")),
            )
        try {
            relays.sync(httpClient(), setOf(tag), emptyList())
            val start = now()
            while (!relays.caughtUpOnce && now() - start < 8000) todo
                .poll(100, TimeUnit.MILLISECONDS)
                ?.invoke()
            assertTrue(relays.caughtUpOnce)
            assertEquals(events.map { it.s("content") }.toSet() + "live", received)
            assertTrue(closed.size in 2..8)
            assertFalse("echo" in closed)
        } finally {
            relays.stop()
            server.close()
        }
    }

    @Test
    fun oneRelayCannotConfirmTwiceAndMissingIdsAreRecovered() {
        val todo = LinkedBlockingQueue<() -> Unit>()
        val tag = id() + id()
        val sent = Wire.packet(tag, "payload")
        val remote = Wire.packet(tag, "recovered")
        val servers = listOf(MockWebServer(), MockWebServer())
        val sockets = java.util.concurrent.ConcurrentHashMap<Int, WebSocket>()
        val accepted = mutableListOf<String>()
        val received = mutableListOf<String>()
        var caught = 0
        for ((i, server) in servers.withIndex()) {
            server.enqueue(
                MockResponse.Builder()
                    .webSocketUpgrade(
                        object : WebSocketListener() {
                            override fun onMessage(webSocket: WebSocket, text: String) {
                                val m = Arr(text)
                                if (m.optString(0) == "EVENT") {
                                    sockets[i] = webSocket
                                    if (i == 0)
                                        repeat(2) {
                                            webSocket.send(
                                                arr("OK", sent.s("id"), true, "").toString()
                                            )
                                        }
                                    else
                                        webSocket.send(
                                            arr("OK", sent.s("id"), false, "blocked: denied")
                                                .toString()
                                        )
                                    webSocket.send(arr("EOSE", "echo").toString())
                                }
                                if (
                                    m.optString(0) == "REQ" &&
                                        m.optString(1) == "missed" &&
                                        i == 0 &&
                                        m.getJSONObject(2).a("ids").strings() ==
                                            listOf(remote.s("id"))
                                ) {
                                    webSocket.send(
                                        arr("EVENT", "missed", Wire.packet(tag, "not requested"))
                                            .toString()
                                    )
                                    webSocket.send(arr("EVENT", "missed", remote).toString())
                                    webSocket.send(arr("EOSE", "missed").toString())
                                }
                            }
                        }
                    )
                    .build()
            )
            server.start()
        }
        val relays =
            Relays(
                { todo.add(it) },
                { received.add(it.s("id")) },
                { accepted.add(it) },
                servers.map { it.url("/").toString().replace("http:", "ws:") },
            ) {
                caught++
            }
        fun until(condition: () -> Boolean) {
            val then = now()
            while (!condition() && now() - then < 6000) todo
                .poll(100, TimeUnit.MILLISECONDS)
                ?.invoke()
            assertTrue(condition())
        }
        try {
            relays.sync(httpClient(), setOf(tag), listOf(sent))
            until { caught == 2 }
            assertTrue(relays.caughtUpOnce)
            assertTrue(accepted.isEmpty())
            relays.recover(listOf(remote.s("id")))
            until { received.isNotEmpty() }
            assertEquals(listOf(remote.s("id")), received)
            sockets.getValue(1).send(arr("OK", sent.s("id"), true, "").toString())
            until { accepted.isNotEmpty() }
            assertEquals(listOf(sent.s("id")), accepted)
        } finally {
            relays.stop()
            servers.forEach { it.close() }
        }
    }

    @Test
    fun evictedIdsAreRequestedOncePerConnection() {
        val todo = LinkedBlockingQueue<() -> Unit>()
        val tag = id() + id()
        val wanted = List(RECOVERY_BATCH + 1) { Wire.packet(tag, "$it") }
        val requests = LinkedBlockingQueue<Arr>()
        val closed = LinkedBlockingQueue<String>()
        val server = MockWebServer()
        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val m = Arr(text)
                            val name = m.optString(1)
                            if (m.optString(0) == "CLOSE") closed.add(name)
                            if (m.optString(0) != "REQ") return
                            if (name != "echo") {
                                requests.add(m)
                                val other = Wire.packet(tag, "not requested")
                                for (e in listOf(other) + wanted)
                                    webSocket.send(arr("EVENT", name, e).toString())
                            }
                            webSocket.send(arr("EOSE", name).toString())
                        }
                    }
                )
                .build()
        )
        server.start()
        val received = mutableListOf<String>()
        val relays =
            Relays(
                { todo.add(it) },
                { received.add(it.s("id")) },
                {},
                listOf(server.url("/").toString().replace("http:", "ws:")),
            )
        fun until(condition: () -> Boolean) {
            val start = now()
            while (!condition() && now() - start < 6000) todo
                .poll(100, TimeUnit.MILLISECONDS)
                ?.invoke()
            assertTrue(condition())
        }
        try {
            relays.sync(httpClient(), setOf(tag), emptyList())
            until { relays.caughtUpOnce }
            val ids = wanted.map { it.s("id") }
            repeat(3) { relays.refetch(ids) }
            until { closed.isNotEmpty() }
            assertEquals(ids, received)
            val request = requests.single()
            assertEquals(
                ids.chunked(RECOVERY_BATCH),
                (2 until request.length()).map { request.getJSONObject(it).a("ids").strings() },
            )
            assertEquals(request.optString(1), closed.single())
        } finally {
            relays.stop()
            server.close()
        }
    }

    @Test
    fun burstLargerThanOldReaderQueueIsProcessedInOrder() {
        val todo = LinkedBlockingQueue<() -> Unit>()
        val tag = id() + id()
        val server = MockWebServer()
        val posted = java.util.concurrent.CountDownLatch(1)
        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            if (Arr(text).optString(0) != "REQ") return
                            repeat(400) { i ->
                                webSocket.send(
                                    arr(
                                            "EVENT",
                                            "echo",
                                            obj("content" to "$i", "tags" to arr(arr("h", tag))),
                                        )
                                        .toString()
                                )
                            }
                            webSocket.send(arr("EOSE", "echo").toString())
                            posted.countDown()
                        }
                    }
                )
                .build()
        )
        server.start()
        val received = mutableListOf<Int>()
        val relays =
            Relays(
                { todo.add(it) },
                { received.add(it.s("content").toInt()) },
                {},
                listOf(server.url("/").toString().replace("http:", "ws:")),
            )
        try {
            relays.sync(httpClient(), setOf(tag), emptyList())
            todo.poll(5, TimeUnit.SECONDS)!!.invoke()
            assertTrue(posted.await(5, TimeUnit.SECONDS))
            assertTrue(todo.size <= 64)
            val started = now()
            while (!relays.caughtUpOnce && now() - started < 6000) todo
                .poll(100, TimeUnit.MILLISECONDS)
                ?.invoke()
            assertEquals((0..399).toList(), received)
        } finally {
            relays.stop()
            server.close()
        }
    }

    @Test
    fun socketSubscriptionAuthAndReliableOutbox() {
        val todo = LinkedBlockingQueue<() -> Unit>()
        val sent = Wire.packet(id() + id(), randomBytes(12).b64())
        val tag = Wire.destination(sent)
        val remote = Wire.packet(tag, randomBytes(16).b64())
        var count = 0
        var ack = ""
        var auth = false
        val server = MockWebServer()
        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send(arr("AUTH", "challenge").toString())
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val msg = Arr(text)
                            when (msg.getString(0)) {
                                "REQ" ->
                                    if (
                                        auth &&
                                            msg.getJSONObject(2).a("#h").strings() == listOf(tag)
                                    ) {
                                        webSocket.send(
                                            arr("EVENT", "echo", Wire.packet(id() + id(), "x"))
                                                .toString()
                                        )
                                        webSocket.send(arr("EVENT", "echo", remote).toString())
                                    }
                                "AUTH" -> {
                                    val proof = msg.getJSONObject(1)
                                    Native.run("nostrVerify", "event" to proof)
                                    auth = proof.optInt("kind") == 22242
                                    webSocket.send(arr("OK", proof.s("id"), true, "").toString())
                                }
                                "EVENT" ->
                                    if (auth) {
                                        webSocket.send(
                                            arr(
                                                    "OK",
                                                    msg.getJSONObject(1).s("id"),
                                                    false,
                                                    "duplicate: ok",
                                                )
                                                .toString()
                                        )
                                    }
                            }
                        }
                    }
                )
                .build()
        )
        server.start()
        val relays =
            Relays(
                { todo.add(it) },
                { if (Wire.destination(it) == tag) count++ },
                { ack = it },
                listOf(server.url("/").toString().replace("http:", "ws:")),
            )
        try {
            relays.sync(httpClient(), setOf(tag), listOf(sent))
            val start = now()
            while ((count == 0 || ack.isEmpty()) && now() - start < 7000) {
                todo.poll(150, TimeUnit.MILLISECONDS)?.invoke()
            }
            assertTrue(auth)
            assertEquals(sent.s("id"), ack)
            assertEquals(1, count)
        } finally {
            relays.stop()
            server.close()
        }
    }

    @Test
    fun closedOnPaginationFinishesAndSetsCaughtUp() {
        val todo = LinkedBlockingQueue<() -> Unit>()
        val tag = id() + id()
        val second = now() / 1000 - 30
        val events =
            List(130) { i ->
                obj(
                    "tags" to arr(arr("h", tag)),
                    "content" to "$i",
                    "created_at" to second - i,
                )
            }
        val closed = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val requested = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val server = MockWebServer()
        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val msg = Arr(text)
                            val name = msg.optString(1)
                            if (msg.optString(0) == "CLOSE") closed.add(name)
                            if (msg.optString(0) != "REQ") return
                            requested.add(name)
                            if (name == "echo") {
                                for (e in events.take(128)) {
                                    webSocket.send(arr("EVENT", name, e).toString())
                                }
                                webSocket.send(arr("EOSE", name).toString())
                            } else {
                                webSocket.send(
                                    arr("CLOSED", name, "rate-limited: slow down").toString()
                                )
                            }
                        }
                    }
                )
                .build()
        )
        server.start()
        var caught = 0
        val relays =
            Relays(
                { todo.add(it) },
                {},
                {},
                listOf(server.url("/").toString().replace("http:", "ws:")),
            ) {
                caught++
            }
        try {
            relays.sync(httpClient(), setOf(tag), emptyList())
            val start = now()
            while (!relays.caughtUpOnce && now() - start < 6000) todo
                .poll(100, TimeUnit.MILLISECONDS)
                ?.invoke()
            assertTrue(relays.caughtUpOnce)
            assertEquals(1, caught)
            assertTrue("older-1" in requested)
            assertFalse("echo" in closed)
        } finally {
            relays.stop()
            server.close()
        }
    }

    @Test
    fun closedAuthRequiredWaitsForAuthChallenge() {
        val todo = LinkedBlockingQueue<() -> Unit>()
        val tag = id() + id()
        val remote = Wire.packet(tag, randomBytes(16).b64())
        val opens = java.util.concurrent.atomic.AtomicInteger(0)
        var auth = false
        var challenged = false
        var count = 0
        val server = MockWebServer()
        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            opens.incrementAndGet()
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val msg = Arr(text)
                            when (msg.optString(0)) {
                                "REQ" ->
                                    if (!auth) {
                                        webSocket.send(
                                            arr(
                                                    "CLOSED",
                                                    msg.optString(1),
                                                    "auth-required: authenticate first",
                                                )
                                                .toString()
                                        )
                                        if (!challenged) {
                                            challenged = true
                                            webSocket.send(arr("AUTH", "challenge").toString())
                                        }
                                    } else {
                                        webSocket.send(
                                            arr("EVENT", msg.optString(1), remote).toString()
                                        )
                                        webSocket.send(arr("EOSE", msg.optString(1)).toString())
                                    }
                                "AUTH" -> {
                                    val proof = msg.getJSONObject(1)
                                    Native.run("nostrVerify", "event" to proof)
                                    auth = proof.optInt("kind") == 22242
                                    webSocket.send(arr("OK", proof.s("id"), true, "").toString())
                                }
                            }
                        }
                    }
                )
                .build()
        )
        server.start()
        val relays =
            Relays(
                { todo.add(it) },
                { if (Wire.destination(it) == tag) count++ },
                {},
                listOf(server.url("/").toString().replace("http:", "ws:")),
            )
        try {
            relays.sync(httpClient(), setOf(tag), emptyList())
            val start = now()
            while (!relays.caughtUpOnce && now() - start < 7000) todo
                .poll(100, TimeUnit.MILLISECONDS)
                ?.invoke()
            assertTrue(auth)
            assertEquals(1, opens.get())
            assertEquals(1, count)
            assertTrue(relays.caughtUpOnce)
        } finally {
            relays.stop()
            server.close()
        }
    }

    @Test
    fun multiRelayCaughtUpWaitsForBothRelays() {
        val todo = LinkedBlockingQueue<() -> Unit>()
        val tag = id() + id()
        val servers = listOf(MockWebServer(), MockWebServer())
        val sockets = java.util.concurrent.ConcurrentHashMap<Int, WebSocket>()
        var caught = 0
        for ((i, server) in servers.withIndex()) {
            server.enqueue(
                MockResponse.Builder()
                    .webSocketUpgrade(
                        object : WebSocketListener() {
                            override fun onMessage(webSocket: WebSocket, text: String) {
                                val msg = Arr(text)
                                if (msg.optString(0) == "REQ" && msg.optString(1) == "echo") {
                                    sockets[i] = webSocket
                                    if (i == 0) webSocket.send(arr("EOSE", "echo").toString())
                                }
                            }
                        }
                    )
                    .build()
            )
            server.start()
        }
        val relays =
            Relays(
                { todo.add(it) },
                {},
                {},
                servers.map { it.url("/").toString().replace("http:", "ws:") },
            ) {
                caught++
            }
        fun until(condition: () -> Boolean) {
            val then = now()
            while (!condition() && now() - then < 6000) todo
                .poll(100, TimeUnit.MILLISECONDS)
                ?.invoke()
            assertTrue(condition())
        }
        try {
            relays.sync(httpClient(), setOf(tag), emptyList())
            until { caught == 1 && sockets.containsKey(1) }
            assertFalse(relays.caughtUpOnce)
            sockets.getValue(1).send(arr("EOSE", "echo").toString())
            until { caught == 2 }
            assertTrue(relays.caughtUpOnce)
        } finally {
            relays.stop()
            servers.forEach { it.close() }
        }
    }
}
