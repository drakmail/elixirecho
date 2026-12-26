package org.echolinux.android

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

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
}

/**
 * Explicit opt-in test. Bootstrap and read the Tor Project IP check, without publishing an Echo
 * event or accessing a personal account.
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
            } finally {
                work.submit { peers.stop() }.get()
                work.shutdown()
            }
            routes.stop()
            assertNull(routes.client)
            val disconnected = runCatching { client.newCall(request).execute().use { it.code } }
            assertTrue("Old transport must fail closed", disconnected.isFailure)
        } finally {
            routes.stop()
        }
    }
}
