package org.echolinux.android

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.concurrent.thread
import okhttp3.Dns
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class RoutesTest {
    private val torPage = Request.Builder().url("http://relay.invalid:443/").build()

    @Test
    fun stopEndsTorStreamsAndOldClients() {
        ServerSocket(0, 4, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { server ->
            server.soTimeout = 5000
            val tor = FakeTor(server.localPort)
            val routes = Routes("unused", tor).apply { start("tor") }
            val old = checkNotNull(routes.client)
            val sockets = old.socketFactory
            val waiting = FutureTask { runCatching { old.newCall(torPage).execute().close() } }
            thread(isDaemon = true) { waiting.run() }
            // The server never answers.
            server.accept().use {
                assertEquals(1, tor.active)
                routes.stop()
                assertEquals(0, tor.active)
                assertTrue(waiting.get(3, TimeUnit.SECONDS).isFailure)
            }
            assertNull(routes.client)

            // A new session doesn't serve the sockets of the old one.
            routes.start("tor")
            assertNotSame(old, routes.client)
            assertTrue(runCatching { old.newCall(torPage).execute().close() }.isFailure)
            val address = InetSocketAddress(old.dns.lookup("relay.invalid").single(), 443)
            assertTrue(runCatching { sockets.createSocket().use { it.connect(address) } }.isFailure)
            assertEquals(1, tor.opened.size)
            routes.start("clear")
            assertEquals(0L, tor.running)
        }
    }

    @Test
    fun torFailureDoesNotFallBack() {
        val tor = FakeTor().apply { progress = 40 }
        val routes = Routes("unused", tor).apply { start("tor") }
        assertNull(routes.client)
        assertEquals(40, routes.progress)
        tor.progress = 100
        routes.tick()
        val client = checkNotNull(routes.client)
        val page = Request.Builder().url("https://refused.invalid/").build()
        assertTrue(runCatching { client.newCall(page).execute().close() }.isFailure)
        assertEquals(listOf("refused.invalid" to 443), tor.opened.toList())
        assertSame(client, routes.client)
        // A diagnosis alone keeps the client, a stopped worker doesn't.
        tor.issue = 3
        routes.tick()
        assertEquals(3, routes.issue)
        assertSame(client, routes.client)
        tor.progress = -1
        routes.tick()
        assertNull(routes.client)
        assertEquals("tor", routes.mode)
        assertEquals(3, routes.issue)
        assertEquals(0L, tor.running)
        assertTrue(runCatching { client.newCall(page).execute().close() }.isFailure)
        assertEquals(1, tor.opened.size)
    }

    @Test
    fun secondRouteCannotStopTheFirst() {
        val tor = FakeTor()
        val chat = Routes("unused", tor).apply { start("tor") }
        val push = Routes("unused", tor).apply { start("tor") }
        assertNull(push.client)
        assertEquals(1, push.issue)
        push.stop()
        chat.tick()
        assertNotNull(chat.client)
        assertEquals(0, chat.issue)
        chat.stop()
        push.start("tor")
        assertNotNull(push.client)
        push.stop()
    }

    @Test
    fun noMixingNetworkModes() {
        val a = mobile()
        val tor = a.newDirect("Tor")
        a.send(tor, "queued")
        val held = a.outbox().single()
        val labels = a.subscriptions()
        a.profile("mobile", "clear")
        assertTrue(a.outbox().isEmpty())
        assertTrue(a.subscriptions().isEmpty())
        assertFalse(a.ack(held.s("id")))
        assertTrue(runCatching { a.send(tor, "wrong network") }.isFailure)
        a.newDirect("Plain")
        a.profile("mobile", "tor")
        assertEquals(labels, a.subscriptions())
        assertEquals(held.s("id"), a.outbox().single().s("id"))
    }

    @Test
    fun stopCancelsClientAndShutsDownExecutor() {
        val routes = Routes(java.io.File(System.getProperty("java.io.tmpdir") ?: "/tmp").absolutePath)
        routes.start("clear")
        val old = routes.client
        assertNotNull(old)
        assertFalse(old!!.dispatcher.executorService.isShutdown)
        routes.stop()
        assertNull(routes.client)
        assertEquals("", routes.mode)
        assertTrue(old.dispatcher.executorService.isShutdown)
    }

    /** Records connection attempts and refuses them. The first one can hang until it is closed. */
    private class Recorder(private val hang: Boolean = false) : SocketFactory(), Dns {
        val hosts = CopyOnWriteArrayList<String>()
        val connecting = CountDownLatch(1)

        override fun lookup(hostname: String) =
            listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))

        override fun createSocket() =
            object : Socket() {
                private val closed = CountDownLatch(1)

                override fun connect(remote: SocketAddress, timeout: Int) {
                    hosts += (remote as InetSocketAddress).hostString
                    connecting.countDown()
                    if (hang && hosts.size == 1) closed.await(10, TimeUnit.SECONDS)
                    throw IOException("Recorded")
                }

                override fun close() {
                    closed.countDown()
                    super.close()
                }
            }

        private fun unsupported(): Socket = throw IOException("Unexpected connect")

        override fun createSocket(host: String, port: Int) = unsupported()

        override fun createSocket(host: InetAddress, port: Int) = unsupported()

        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int) =
            unsupported()

        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int) =
            unsupported()
    }

    private val blob =
        obj(
            "x" to "a".repeat(64),
            "size" to 10,
            "iv" to ByteArray(12).b64(),
            "k" to ByteArray(32).b64(),
        )

    private fun Routes.recorded(net: Recorder) =
        checkNotNull(client).newBuilder().dns(net).socketFactory(net).build()

    @Test
    fun queuedJobCannotUseStoppedRoute() {
        val routes = Routes("unused").apply { start("clear") }
        val net = Recorder()
        val client = routes.recorded(net)
        assertTrue(runCatching { Blobs.download(client, blob) }.isFailure)
        assertEquals(listOf("nostr.download", "blossom.yakihonne.com"), net.hosts.toList())
        net.hosts.clear()
        routes.stop()
        assertTrue(runCatching { Blobs.download(client, blob) }.isFailure)
        assertEquals("unavailable", Bot.fetchDirectory(client, "example.com", "a".repeat(22)))
        assertEquals(emptyList<String>(), net.hosts.toList())
    }

    @Test
    fun cancelledTransferDoesNotTryNextServer() {
        val routes = Routes("unused").apply { start("clear") }
        val net = Recorder(hang = true)
        val client = routes.recorded(net)
        val job = thread { runCatching { Blobs.download(client, blob) } }
        assertTrue(net.connecting.await(5, TimeUnit.SECONDS))
        routes.stop()
        job.join(5000)
        assertFalse(job.isAlive)
        assertEquals(listOf("nostr.download"), net.hosts.toList())
    }
}
