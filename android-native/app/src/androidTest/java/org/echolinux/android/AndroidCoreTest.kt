package org.echolinux.android

import android.os.ParcelFileDescriptor
import android.security.NetworkSecurityPolicy
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants.EAGAIN
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.channels.ServerSocketChannel
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

/** The sockets of this process, and the non-blocking ones of them that listen for connections. */
internal fun sockets(): Pair<Int, List<String>> {
    val open =
        File("/proc/self/fd").list().orEmpty().filter {
            runCatching { Os.readlink("/proc/self/fd/$it") }.getOrDefault("").startsWith("socket:")
        }
    val listening =
        open.filter { number ->
            val copy = runCatching { ParcelFileDescriptor.fromFd(number.toInt()) }.getOrNull()
            copy?.use {
                try {
                    Os.accept(it.fileDescriptor, null)
                    true
                } catch (e: ErrnoException) {
                    e.errno == EAGAIN
                }
            } ?: false
        }
    return open.size to listening
}

class AndroidCoreTest {
    private val ctx
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun nativeMlsAndEncryptedRestore() {
        val a = Account().apply { profile("Аня", "tor") }
        val b = Account().apply { profile("Борис", "tor") }
        val c = a.newDirect("Борис")
        val d = b.accept(c.s("link"))
        a.incoming(b.outbox().single())
        a.outbox().forEach { if (Wire.destination(it) in b.subscriptions()) b.incoming(it) }
        assertEquals(c.o("state").s("number"), d.o("state").s("number"))
        val secret = "Secret conversation ☀"
        a.send(c, secret)
        val name = "test.snapshot"
        ctx.deleteDatabase(name)
        Vault(ctx, name).use { it.commit(a) }
        val raw = ctx.getDatabasePath(name).readBytes()
        assertFalse(raw.decodeToString().contains(secret))
        assertFalse(raw.decodeToString().startsWith("SQLite format 3"))
        val restored = Vault(ctx, name).use { it.read() }
        assertEquals(secret, restored.chats.single().history().last().s("text"))
        assertTrue(b.incoming(restored.outbox().last()))
        assertEquals(secret, d.history().last().s("text"))
        b.send(d, "🚀")
        assertTrue(restored.incoming(b.outbox().last()))
        assertEquals("🚀", restored.chats.single().history().last().s("text"))
        val sample = randomBytes(2400000).b64()
        restored.data.put("multiPage", sample)
        Vault(ctx, name).use { it.commit(restored) }
        assertEquals(sample, Vault(ctx, name).use { it.read().data.s("multiPage") })
    }

    @Test
    fun artiLifecycle() {
        val routes = Routes(File(ctx.noBackupFilesDir, "test-tor").absolutePath)
        try {
            routes.start("tor")
            assertNull(routes.client)
            Thread.sleep(2000)
            routes.tick()
            assertEquals(0, routes.issue)
            assertEquals(emptyList<String>(), sockets().second)
            ServerSocketChannel.open().use {
                it.configureBlocking(false)
                it.bind(InetSocketAddress("127.0.0.1", 0))
                assertEquals(1, sockets().second.size)
            }
            // Another instance neither gets this client nor stops it.
            val other = Routes(File(ctx.noBackupFilesDir, "test-tor").absolutePath)
            other.start("tor")
            assertEquals(1, other.issue)
            other.stop()
            routes.tick()
            assertEquals(0, routes.issue)
            routes.start("clear")
            assertNotNull(routes.client)
            assertEquals("clear", routes.mode)
            // Waits until the previous client has stopped.
            routes.start("tor")
            assertNull(routes.client)
            assertEquals(0, routes.issue)
        } finally {
            routes.stop()
        }
        assertNull(routes.client)
    }

    @Test
    fun onlyTheOnionRelaysMayUseCleartext() {
        val policy = NetworkSecurityPolicy.getInstance()
        assertFalse(policy.isCleartextTrafficPermitted)
        for (host in Wire.onions) {
            assertTrue(policy.isCleartextTrafficPermitted(host))
            assertFalse(policy.isCleartextTrafficPermitted("www.$host"))
        }
        val others = listOf("example.onion", "elixirecho.org", "localhost", "127.0.0.1")
        for (host in Wire.relays + others) assertFalse(policy.isCleartextTrafficPermitted(host))
    }

    /** Some versions of Android let TLS use the descriptor of a socket and bypass its streams. */
    @Test
    fun tlsUsesTheTorStream() {
        val sent = ByteArrayOutputStream()
        val tor =
            object : TorClient by NativeTor {
                override fun open(session: Long, host: String, port: Int) = 1L

                override fun connect(stream: Long, timeout: Int) = 0

                override fun read(
                    stream: Long,
                    bytes: ByteArray,
                    offset: Int,
                    length: Int,
                    timeout: Int,
                ) = 0

                override fun write(stream: Long, bytes: ByteArray, offset: Int, length: Int): Int {
                    sent.write(bytes, offset, length)
                    return 0
                }

                override fun shutdown(stream: Long, output: Boolean) = Unit

                override fun close(stream: Long) = Unit
            }
        val host = "relay.invalid"
        val route = ArtiSockets(tor, 1)
        val socket = route.createSocket()
        socket.connect(InetSocketAddress(route.lookup(host).single(), 443), 1000)
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val tls = factory.createSocket(socket, host, 443, true) as SSLSocket
        assertTrue(runCatching { tls.startHandshake() }.isFailure)
        tls.close()
        assertTrue(socket.isClosed)
        val hello = sent.toByteArray()
        assertEquals(22, hello.first().toInt()) // TLS Handshake
        assertTrue(host in String(hello, Charsets.ISO_8859_1))
    }
}

/**
 * Explicit opt-in test. Bootstrap, read the Tor Project IP check and transfer a random file, without
 * publishing an Echo event or accessing a personal account.
 */
class LiveTorTest {
    @Test
    fun torExit() {
        org.junit.Assume.assumeTrue(
            InstrumentationRegistry.getArguments().getString("liveTor") == "1"
        )
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val routes = Routes(File(ctx.noBackupFilesDir, "test-tor").absolutePath)
        try {
            // The first client leaves a few sockets of the runtime behind, so count after it.
            routes.start("tor")
            routes.stop()
            Thread.sleep(3000)
            val before = sockets().first
            routes.start("tor")
            val start = now()
            var last = -1
            while (routes.client == null && now() - start < 160000) {
                Thread.sleep(1000)
                routes.tick()
                if (routes.progress != last) {
                    last = routes.progress
                    android.util.Log.i("EchoTest", "bootstrap $last, issue " + routes.issue)
                }
            }
            val client =
                checkNotNull(routes.client) {
                    "Tor progress " + routes.progress + " issue " + routes.issue
                }
            val request = Request.Builder().url("https://check.torproject.org/api/ip").build()
            client.newCall(request).execute().use { r ->
                assertTrue(r.isSuccessful)
                assertTrue(Obj(r.body.string()).getBoolean("IsTor"))
            }
            // Read-only query with a random label, no EVENT publications.
            val relayRead = java.util.concurrent.CountDownLatch(1)
            val work = java.util.concurrent.Executors.newSingleThreadExecutor()
            val peers =
                Relays(
                    { task -> runCatching { work.execute(task) } },
                    {},
                    {},
                    Wire.relays.map { "wss://$it" },
                ) {
                    relayRead.countDown()
                }
            try {
                work.submit { peers.sync(client, setOf(randomBytes(16).hex()), emptyList()) }.get()
                assertTrue(
                    "No EOSE over Tor",
                    relayRead.await(75, java.util.concurrent.TimeUnit.SECONDS),
                )
                val file = randomBytes(300000)
                val meta = Blobs.upload(client, file, obj("name" to "test.bin"))
                assertArrayEquals(file, Blobs.download(client, meta))
                val (open, listening) = sockets()
                android.util.Log.i("EchoTest", "$open sockets while connected")
                assertEquals(emptyList<String>(), listening)
            } finally {
                work.submit { peers.stop() }.get()
                work.shutdown()
            }
            routes.stop()
            assertNull(routes.client)
            val disconnected = runCatching { client.newCall(request).execute().use { it.code } }
            assertTrue("Old transport must fail closed", disconnected.isFailure)
            val stopped = now()
            while (sockets().first > before && now() - stopped < 10000) Thread.sleep(100)
            assertTrue("Leaked descriptors", sockets().first <= before)
        } finally {
            routes.stop()
        }
    }
}
