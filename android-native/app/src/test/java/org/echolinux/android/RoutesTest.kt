package org.echolinux.android

import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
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
}
