package org.echolinux.android

import java.io.DataInputStream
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
    @Test
    fun hostnameAndPasswordOnlyGoToArti() {
        val password = "a".repeat(32)
        ServerSocket(0, 4, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { server ->
            server.soTimeout = 5000
            val worker = FutureTask {
                server.accept().use { socket ->
                    val input = DataInputStream(socket.getInputStream())
                    val out = socket.getOutputStream()
                    fun read(n: Int) = ByteArray(n).also { input.readFully(it) }
                    assertArrayEquals(byteArrayOf(5, 1, 2), read(3))
                    out.write(byteArrayOf(5, 2))
                    assertEquals(1, input.readUnsignedByte())
                    assertEquals("echo", read(input.readUnsignedByte()).decodeToString())
                    assertEquals(password, read(input.readUnsignedByte()).decodeToString())
                    out.write(byteArrayOf(1, 0))
                    assertArrayEquals(byteArrayOf(5, 1, 0, 3), read(4))
                    assertEquals(
                        "no-such-host.invalid",
                        read(input.readUnsignedByte()).decodeToString(),
                    )
                    assertEquals(443, input.readUnsignedShort())
                    out.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                    val reader = input.bufferedReader()
                    assertEquals("GET /test HTTP/1.1", reader.readLine())
                    while (reader.readLine().isNotEmpty()) {}
                    out.write(
                        "HTTP/1.1 302 Found\r\nLocation: https://other.invalid\r\nContent-Length: 0\r\n\r\n"
                            .toByteArray()
                    )
                }
            }
            Thread(worker).start()
            val route = ArtiSockets(server.localPort, password)
            val client = httpClient(route)
            client
                .newCall(Request.Builder().url("http://no-such-host.invalid:443/test").build())
                .execute()
                .use { assertEquals(302, it.code) }
            worker.get(6, TimeUnit.SECONDS)
            assertTrue(runCatching { route.lookup("127.0.0.1") }.isFailure)
            assertTrue(
                runCatching {
                        route.createSocket().use { it.connect(InetSocketAddress("127.0.0.1", 80)) }
                    }
                    .isFailure
            )
        }
    }

    @Test
    fun downProxyCannotReachDestination() {
        val port = ServerSocket(0).use { it.localPort }
        val route = ArtiSockets(port, randomBytes(16).hex())
        val result = runCatching {
            route.createSocket().use {
                it.connect(InetSocketAddress(route.lookup("blocked.invalid").single(), 443), 300)
            }
        }
        assertTrue(result.isFailure)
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
