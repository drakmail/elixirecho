package org.echolinux.android

import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.*
import org.junit.Test

/**
 * Stands in for the native library. Streams lead to [server] on this computer, whatever the name.
 * "hang.invalid" never connects and "refused.invalid" fails.
 */
internal class FakeTor(private val server: Int = 0) : TorClient {
    private class Stream(val session: Long, val host: String) {
        val socket = Socket()
        val closed = CountDownLatch(1)
    }

    private val streams = ConcurrentHashMap<Long, Stream>()
    private val numbers = AtomicLong()
    val opened = CopyOnWriteArrayList<Pair<String, Int>>()
    var limit = 64
    var progress = 100
    var issue = 0
    @Volatile
    var running = 0L
        private set

    val active
        get() = streams.size

    override fun start(root: String): TorClient.Status {
        check(running == 0L)
        running = numbers.incrementAndGet()
        return status(running)
    }

    override fun status(session: Long): TorClient.Status {
        check(session == running)
        return TorClient.Status(session, progress, issue)
    }

    override fun stop(session: Long) {
        if (session == running) running = 0
        streams.filterValues { it.session == session }.keys.forEach { close(it) }
    }

    override fun open(session: Long, host: String, port: Int): Long {
        if (session != running || streams.size >= limit) return 0
        opened += host to port
        return numbers.incrementAndGet().also { streams[it] = Stream(session, host) }
    }

    private fun attempt(stream: Long, call: (Stream) -> Int): Int {
        val target = streams[stream] ?: return TorClient.FAILED
        return try {
            call(target)
        } catch (_: SocketTimeoutException) {
            TorClient.TIMED_OUT
        } catch (_: IOException) {
            TorClient.FAILED
        }
    }

    override fun connect(stream: Long, timeout: Int) = attempt(stream) {
        when (it.host) {
            "refused.invalid" -> TorClient.FAILED
            "hang.invalid" -> {
                val limit = if (timeout == 0) Long.MAX_VALUE else timeout.toLong()
                if (it.closed.await(limit, TimeUnit.MILLISECONDS)) TorClient.FAILED
                else TorClient.TIMED_OUT
            }
            else -> {
                val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
                it.socket.connect(InetSocketAddress(loopback, server), timeout)
                0
            }
        }
    }

    override fun read(stream: Long, bytes: ByteArray, offset: Int, length: Int, timeout: Int) =
        attempt(stream) {
            it.socket.soTimeout = timeout
            it.socket.getInputStream().read(bytes, offset, length).coerceAtLeast(0)
        }

    override fun write(stream: Long, bytes: ByteArray, offset: Int, length: Int) =
        attempt(stream) {
            it.socket.getOutputStream().write(bytes, offset, length)
            0
        }

    override fun shutdown(stream: Long, output: Boolean) {
        attempt(stream) {
            if (output) it.socket.shutdownOutput() else it.socket.shutdownInput()
            0
        }
    }

    override fun close(stream: Long) {
        streams.remove(stream)?.run {
            closed.countDown()
            socket.close()
        }
    }
}

class ArtiSocketsTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    private fun FakeTor.sockets() = ArtiSockets(this, start("unused").session)

    private fun ArtiSockets.address(host: String) = InetSocketAddress(lookup(host).single(), 443)

    /** Runs a test with a connected socket and the other end of its stream. */
    private fun connected(test: (FakeTor, Socket, Socket) -> Unit) =
        ServerSocket(0, 4, loopback).use { server ->
            server.soTimeout = 5000
            val tor = FakeTor(server.localPort)
            val route = tor.sockets()
            route.createSocket().use { socket ->
                socket.connect(route.address("relay.invalid"), 5000)
                server.accept().use { test(tor, socket, it) }
            }
            assertEquals(0, tor.active)
        }

    /** The failure of a call that must block until [action]. */
    private fun interrupted(call: () -> Unit, action: () -> Unit): Throwable? {
        val task = FutureTask { runCatching(call).exceptionOrNull() }
        thread(isDaemon = true) { task.run() }
        Thread.sleep(150)
        assertFalse(task.isDone)
        action()
        return task.get(3, TimeUnit.SECONDS)
    }

    @Test
    fun hostnameGoesToArtiUnchanged() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse.Builder()
                    .code(302)
                    .addHeader("Location", "https://other.invalid")
                    .build()
            )
            server.start(loopback, 0)
            val tor = FakeTor(server.port)
            val route = tor.sockets()
            httpClient(route)
                .newCall(Request.Builder().url("http://no-such-host.invalid:443/test").build())
                .execute()
                .use { assertEquals(302, it.code) }
            assertEquals("/test", server.takeRequest().target)
            assertEquals(listOf("no-such-host.invalid" to 443), tor.opened.toList())

            for (host in listOf("127.0.0.1", "::1", "localhost", "a_b.invalid", ""))
                assertTrue(host, runCatching { route.lookup(host) }.isFailure)
            val wrong =
                listOf(
                    InetSocketAddress(loopback, 443),
                    InetSocketAddress(route.lookup("relay.invalid").single(), 80),
                    InetSocketAddress(
                        InetAddress.getByAddress("relay.invalid", byteArrayOf(10, 0, 0, 1)),
                        443,
                    ),
                    InetSocketAddress.createUnresolved("relay.invalid", 443),
                )
            for (address in wrong)
                assertTrue(
                    address.toString(),
                    runCatching { route.createSocket().use { it.connect(address) } }.isFailure,
                )
            assertEquals(1, tor.opened.size)
        }
    }

    @Test
    fun tlsAndWebSocketUseTheStream() {
        val folder = Files.createTempDirectory("echo-tls").toFile()
        val password = "password".toCharArray()
        val store = File(folder, "store.p12")
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val options =
            "-genkeypair -alias a -keyalg EC -groupname secp256r1 -validity 2 -storetype PKCS12 " +
                "-dname CN=relay.example -ext san=dns:relay.example -storepass password -keystore"
        val status =
            ProcessBuilder(listOf(keytool) + options.split(" ") + store.path)
                .redirectErrorStream(true)
                .redirectOutput(File(folder, "log"))
                .start()
                .waitFor()
        assertEquals(0, status)
        val keys = KeyStore.getInstance("PKCS12")
        store.inputStream().use { keys.load(it, password) }
        folder.deleteRecursively()
        val identity = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        identity.init(keys, password)
        val trusted = KeyStore.getInstance("PKCS12").apply { load(null) }
        trusted.setCertificateEntry("a", keys.getCertificate("a"))
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        trust.init(trusted)
        val tls = SSLContext.getInstance("TLS")
        tls.init(identity.keyManagers, trust.trustManagers, null)

        MockWebServer().use { server ->
            server.useHttps(tls.socketFactory)
            val payload = "x".repeat(300000)
            repeat(2) { server.enqueue(MockResponse(body = payload)) }
            server.enqueue(
                MockResponse.Builder()
                    .webSocketUpgrade(
                        object : WebSocketListener() {
                            override fun onMessage(webSocket: WebSocket, text: String) {
                                webSocket.send("$text back")
                            }
                        }
                    )
                    .build()
            )
            server.start(loopback, 0)
            val tor = FakeTor(server.port)
            val client =
                httpClient(tor.sockets())
                    .newBuilder()
                    .sslSocketFactory(
                        tls.socketFactory,
                        trust.trustManagers.filterIsInstance<X509TrustManager>().single(),
                    )
                    .build()
            repeat(2) {
                client
                    .newCall(Request.Builder().url("https://relay.example/file").build())
                    .execute()
                    .use { assertEquals(payload, it.body.string()) }
            }
            // The connection was still healthy and served both requests.
            assertEquals(listOf("relay.example" to 443), tor.opened.toList())

            val messages = CopyOnWriteArrayList<String>()
            val done = CountDownLatch(1)
            val socket =
                client.newWebSocket(
                    Request.Builder().url("wss://relay.example").build(),
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send("there and")
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            messages += text
                            done.countDown()
                        }

                        override fun onFailure(
                            webSocket: WebSocket,
                            t: Throwable,
                            response: Response?,
                        ) = done.countDown()
                    },
                )
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("there and back"), messages.toList())
            socket.cancel()
            client.connectionPool.evictAll()
            for (i in 1..300) if (tor.active > 0) Thread.sleep(10)
            assertEquals(0, tor.active)
        }
    }

    @Test
    fun timeoutsLeaveAnOpenStreamUsable() = connected { _, socket, peer ->
        assertTrue(socket.isConnected)
        assertFalse(socket.isClosed)
        // OkHttp checks idle connections like this.
        socket.soTimeout = 1
        assertEquals(1, socket.soTimeout)
        val input = socket.getInputStream()
        assertTrue(runCatching { input.read() }.exceptionOrNull() is SocketTimeoutException)
        assertFalse(socket.isClosed)
        socket.soTimeout = 5000
        peer.getOutputStream().write(byteArrayOf(-1, 2, 3))
        assertEquals(255, input.read())
        assertArrayEquals(byteArrayOf(2, 3), input.readNBytes(2))
        peer.close()
        assertEquals(-1, input.read())
        assertEquals(-1, input.read())
    }

    @Test
    fun halfCloseKeepsTheOtherDirection() {
        connected { _, socket, peer ->
            socket.getOutputStream().write("request".toByteArray())
            socket.shutdownOutput()
            assertTrue(socket.isOutputShutdown)
            assertFalse(socket.isClosed)
            assertEquals("request", peer.getInputStream().readBytes().decodeToString())
            peer.getOutputStream().write("reply".toByteArray())
            peer.shutdownOutput()
            assertEquals("reply", socket.getInputStream().readBytes().decodeToString())
        }
        connected { _, socket, peer ->
            val input = socket.getInputStream()
            socket.shutdownInput()
            assertTrue(socket.isInputShutdown)
            assertEquals(-1, input.read())
            socket.getOutputStream().write(7)
            assertEquals(7, peer.getInputStream().read())
        }
    }

    @Test
    fun closeInterruptsConnectReadAndWrite() {
        val tor = FakeTor()
        val route = tor.sockets()
        val socket = route.createSocket()
        val connect = interrupted({ socket.connect(route.address("hang.invalid"), 0) }, socket::close)
        assertTrue(connect is SocketException)
        assertTrue(socket.isClosed)
        assertFalse(socket.isConnected)
        assertEquals(0, tor.active)

        connected { _, open, _ ->
            val input = open.getInputStream()
            val read = interrupted({ input.read() }, open::close)
            assertEquals("Socket closed", (read as SocketException).message)
            assertTrue(open.isClosed)
            assertTrue(runCatching { input.read() }.exceptionOrNull() is SocketException)
        }
        connected { _, open, _ ->
            val output = open.getOutputStream()
            val data = ByteArray(1 shl 20)
            assertTrue(interrupted({ while (true) output.write(data) }, output::close) is IOException)
            assertTrue(open.isClosed)
        }
    }

    @Test
    fun failedConnectionsCloseTheSocket() {
        val tor = FakeTor()
        val route = tor.sockets()
        fun failure(host: String): Throwable? {
            val socket = route.createSocket()
            val result = runCatching { socket.connect(route.address(host), 100) }
            assertTrue(socket.isClosed)
            assertFalse(socket.isConnected)
            assertEquals(0, tor.active)
            return result.exceptionOrNull()
        }
        assertTrue(failure("hang.invalid") is SocketTimeoutException)
        assertTrue(failure("refused.invalid") is ConnectException)
        // The library refuses streams above its limit.
        tor.limit = 0
        assertTrue(failure("hang.invalid") is ConnectException)
        assertEquals(2, tor.opened.size)

        val closed = route.createSocket().apply { close() }
        tor.limit = 64
        assertTrue(
            runCatching { closed.connect(route.address("relay.invalid"), 100) }.isFailure
        )
        assertEquals(2, tor.opened.size)
    }

    @Test
    fun stopBreaksOpenStreams() = connected { tor, socket, _ ->
        val input = socket.getInputStream()
        // Not the end of the data: the message could be incomplete.
        val read = interrupted({ input.read() }) { tor.stop(tor.running) }
        assertEquals("Connection reset", (read as SocketException).message)
        assertTrue(runCatching { socket.getOutputStream().write(1) }.isFailure)
    }
}
