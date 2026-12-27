package org.echolinux.android

import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.hybrid.HybridConfig
import com.google.crypto.tink.hybrid.HybridConfig2026
import com.google.crypto.tink.subtle.Ed25519Sign
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.security.interfaces.ECPublicKey
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

private const val HOUR = 3600000L
private const val DAY = 24 * HOUR

/**
 * Everybody can calculate this key, testKey in services/push/internal/lists does the same. The
 * check of a release refuses it, see tools/check-push-remote.
 */
internal class TestKey(name: String) {
    private val seed = "echo test catalog key, never ship: $name".toByteArray().sha()
    val public = Ed25519Sign.KeyPair.newKeyPairFromSeed(seed).publicKey.url64()

    fun sign(version: Any, list: String, context: String = "echo/push/catalog/v1|"): ByteArray {
        val signature = Ed25519Sign(seed).sign("$context$version|$list".toByteArray())
        return file(version, public, signature.url64(), list)
    }
}

private fun file(version: Any, key: String, signature: String, list: String) =
    "echo-push-catalog 1\nversion $version\nkey $key\nsignature $signature\n\n$list".toByteArray()

class PushCatalogTest {
    private val primary = TestKey("primary")
    private val backup = TestKey("backup")
    private val next = TestKey("next")
    private val keys = listOf(primary.public, backup.public)

    private fun node(name: String, gateway: Boolean = false): Obj {
        HybridConfig.register()
        val config = HybridConfig2026.get()
        val handle = KeysetHandle.generateNew(PushPlan.parameters, config).publicKeysetHandle
        val key = TinkProtoKeysetFormat.serializeKeysetWithoutSecret(handle, config)
        return obj("operator" to name, "id" to key.sha().hex().take(32), "key" to key.url64()).also {
            if (gateway)
                it.put("vapid", P256.raw(P256.generate().public as ECPublicKey).url64())
        }
    }

    private val w1 = node("Alpha")
    private val w2 = node("Second \"\\ / Б 👋")
    private val g1 = node("Beta", true)
    private val g2 = node("Gamma", true)

    private fun list(watchers: List<Obj>, gateways: List<Obj>) =
        Servers(watchers, gateways).canonical()

    private val full = list(listOf(w1, w2), listOf(g1, g2))
    private val empty = list(emptyList(), emptyList())

    private class Memory(var file: ByteArray? = null) : CatalogStore {
        var broken = false
        var writes = 0

        override fun read() = if (broken) throw IOException("test") else file

        override fun write(file: ByteArray) {
            if (broken) throw IOException("test")
            writes++
            this.file = file
        }

        override var plan = 0L to 0
    }

    private val main = Executors.newSingleThreadExecutor()
    private val web = MockWebServer()
    private val answers = ConcurrentHashMap<String, MockResponse>()
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private var time = 1_800_000_000_000L
    private val addresses = listOf("http://one.invalid:443/list", "http://two.invalid:443/list")
    private val tor by lazy {
        web.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests += request
                    return answers[request.headers["Host"]!!.substringBefore('.')]
                        ?: MockResponse(code = 404)
                }
            }
        web.start(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0)
        FakeTor(web.port)
    }
    private val route by lazy { Routes("unused", tor).apply { start("tor") } }

    @After
    fun close() {
        route.stop()
        main.shutdownNow()
        web.close()
    }

    private fun <T> onMain(work: () -> T): T = main.submit(Callable(work)).get()

    private fun answer(file: ByteArray, code: Int = 200) =
        MockResponse.Builder().code(code).body(Buffer().write(file)).build()

    private fun phone(
        store: Memory = Memory(),
        keys: List<String> = this.keys,
        bundled: String = empty,
        addresses: List<String> = this.addresses,
    ) = PushCatalog(CatalogSource(addresses, keys), bundled, store, { main.execute(it) }, { time })

    /** One check, with these files at the two addresses. */
    private fun PushCatalog.check(one: Any?, two: Any? = null): PushCatalog {
        answers.clear()
        for ((host, file) in listOf("one" to one, "two" to two))
            when (file) {
                is ByteArray -> answers[host] = answer(file)
                is MockResponse -> answers[host] = file
            }
        val client = checkNotNull(route.client)
        onMain { refresh() }
        val started = now()
        while (onMain { due }) {
            assertTrue(now() - started < 20000)
            onMain { sync(client) }
            Thread.sleep(5)
        }
        return this
    }

    private fun PushCatalog.has(vararg nodes: Obj) = onMain {
        nodes.all { node ->
            signed!!.canonical().contains(node.s("id"))
        }
    }

    private fun Memory.stamp(keys: List<String> = this@PushCatalogTest.keys) =
        SignedCatalog.stamp(checkNotNull(file), keys)

    private val failures: PushCatalog.(Memory) -> Int = { onMain { it.plan.second } }

    @Test
    fun backupKeyReplacesThePrimaryOneForGood() {
        val store = Memory()
        val max = 999_999_999_999
        val stolen = primary.sign(max, full)
        val rescue = backup.sign(1, list(listOf(w1), listOf(g1)))
        phone(store).check(stolen)
        assertEquals(CatalogStamp(0, max), store.stamp())
        // The thief still controls one of the addresses.
        phone(store).check(stolen, rescue)
        assertEquals(CatalogStamp(1, 1), store.stamp())
        for (phone in listOf(phone(store), phone(store))) {
            for (file in listOf(stolen, primary.sign(5, full))) {
                phone.check(file, file)
                assertEquals(CatalogStamp(1, 1), store.stamp())
                assertFalse(phone.has(w2))
                assertTrue(phone.has(w1, g1))
            }
        }
        assertEquals(2, store.writes)
        // On a new phone the order of the addresses does not matter.
        for ((one, two) in listOf(stolen to rescue, rescue to stolen)) {
            val fresh = Memory()
            phone(fresh).check(one, two)
            assertEquals(CatalogStamp(1, 1), fresh.stamp())
        }
    }

    @Test
    fun onlyHigherVersionsOfTheSameKeyCount() {
        val store = Memory()
        val old = primary.sign(3, full)
        phone(store).check(old)
        val new = primary.sign(4, empty)
        val phone = phone(store).check(old, new)
        assertTrue(onMain { phone.signed!!.isEmpty })
        assertEquals(0, phone.failures(store))
        // A replay, the same version with another list, then the same file.
        for (file in listOf(old, primary.sign(4, full))) {
            phone.check(file)
            assertArrayEquals(new, store.file)
            assertTrue(onMain { phone.signed!!.isEmpty })
        }
        phone(store).check(old, new)
        assertEquals(2, store.writes)
        assertEquals(0, phone.failures(store))
        phone(store).check(old, old)
        assertEquals(1, phone.failures(store))
        assertArrayEquals(new, store.file)
    }

    @Test
    fun anUpdateOfTheAppPromotesTheBackupKey() {
        val updated = listOf(backup.public, next.public)
        val store = Memory()
        phone(store).check(backup.sign(5, full))
        // Its versions continue.
        val phone = phone(store, updated)
        assertTrue(phone.has(w1, w2))
        phone.check(backup.sign(5, empty), backup.sign(4, empty))
        assertEquals(CatalogStamp(0, 5), store.stamp(updated))
        assertTrue(phone.has(w1, w2))
        phone.check(backup.sign(6, empty))
        assertEquals(CatalogStamp(0, 6), store.stamp(updated))
        phone.check(primary.sign(999, full), next.sign(1, full))
        assertEquals(CatalogStamp(1, 1), store.stamp(updated))
        phone.check(backup.sign(999, empty))
        assertEquals(CatalogStamp(1, 1), store.stamp(updated))

        // The last list has a key that the update has dropped.
        val left = Memory(primary.sign(999, full))
        val fresh = phone(left, updated)
        assertNull(onMain { fresh.signed })
        assertTrue(onMain { fresh.due })
        fresh.check(primary.sign(1000, full))
        assertNull(onMain { fresh.signed })
        fresh.check(backup.sign(1, full))
        assertEquals(CatalogStamp(0, 1), left.stamp(updated))
    }

    @Test
    fun aDamagedCopyDoesNotForgetTheKey() {
        val good = backup.sign(3, full)
        val store = Memory(good.copyOf().also { it[it.size - 5] = 'x'.code.toByte() })
        val phone = phone(store)
        assertNull(onMain { phone.signed })
        assertTrue(onMain { phone.due })
        phone.check(primary.sign(9, full), backup.sign(2, full))
        assertNull(onMain { phone.signed })
        phone.check(good)
        assertTrue(phone.has(w1, g2))
        assertArrayEquals(good, store.file)

        // A read or write error changes nothing.
        store.broken = true
        val restarted = phone(store)
        restarted.check(primary.sign(9, empty))
        phone.check(backup.sign(4, empty))
        assertTrue(phone.has(w1, g2))
        assertArrayEquals(good, store.file)
        store.broken = false
        assertTrue(restarted.has(w1, g2))
    }

    @Test
    fun acceptsFilesOfThePythonTool() {
        fun sample(name: String) =
            checkNotNull(javaClass.getResourceAsStream("/push-catalog/$name")).readBytes()
        val servers = PushPlan.parse(sample("servers.json").decodeToString())
        val max = SignedCatalog.open(sample("primary-max.signed"), keys)
        val first = SignedCatalog.open(sample("backup-1.signed"), keys)
        val none = SignedCatalog.open(sample("backup-2-empty.signed"), keys)
        assertEquals(CatalogStamp(0, 999_999_999_999), max.stamp)
        assertEquals(CatalogStamp(1, 1), first.stamp)
        assertEquals(CatalogStamp(1, 2), none.stamp)
        for (file in listOf(max, first)) {
            assertEquals(servers.canonical(), file.servers.canonical())
            assertNotNull(servers.find(file.servers.select()))
        }
        assertTrue(none.servers.isEmpty)
        assertTrue(none.stamp > first.stamp && first.stamp > max.stamp)
        assertArrayEquals(
            sample("backup-1.signed"),
            backup.sign(1, servers.canonical()),
        )
    }

    private fun refused(file: ByteArray) =
        assertTrue(file.decodeToString(), runCatching { SignedCatalog.open(file, keys) }.isFailure)

    @Test
    fun everyChangeIsRefused() {
        val small = list(listOf(w1), listOf(g1))
        val good = primary.sign(12, small)
        SignedCatalog.open(good, keys)
        for (i in good.indices) refused(good.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() })
        val text = good.decodeToString()
        val signature = text.substringAfter("signature ").substringBefore('\n')
        val changed =
            listOf(
                "",
                " $text",
                "$text\n",
                text.dropLast(1),
                text.replace("\n", "\r\n"),
                text.replace("version 12\n", ""),
                text.replace("version 12\n", "version 12\nversion 12\n"),
                text.replace("version 12", "version 012"),
                text.replace("version 12", "version +12"),
                text.replace("version 12", "version ١٢"),
                text.replace("version 12", "version 13"),
                text.replace("\n\n", "\nextra 1\n\n"),
                text.replace(primary.public, backup.public),
                text.replace(signature, "$signature=="),
                text.replace("version 12", "version 1").replace("\n\n", "\n\n2|"),
            )
        for (other in changed) refused(other.toByteArray())
        refused(next.sign(1, small))
        refused(primary.sign(1, small, "echo/push/catalog/v2|"))
        for (version in listOf("0", "-1", "01", "1.0", "1e3", "1000000000000", ""))
            refused(primary.sign(version, small))
        SignedCatalog.open(primary.sign(999_999_999_999, small), keys)
    }

    @Test
    fun signedListMustBeStrict() {
        val small = list(listOf(w1), listOf(g1))
        val watcher = w1.s("id")
        val lists =
            listOf(
                "",
                "[]",
                "{}",
                "$small ",
                "$small{}",
                " $small",
                small.replace("{\"watchers\"", "{\"more\":[],\"watchers\""),
                small.replace("{\"watchers\"", "{\"gateways\":[],\"watchers\""),
                small.replace("\"id\":\"$watcher\"", "\"id\":\"$watcher\",\"id\":\"$watcher\""),
                small.replace("\"operator\":\"Alpha\",", ""),
                small.replace("\"Alpha\"", "5"),
                small.replace("\"Alpha\"", "\"\\u0041lpha\""),
                small.replace("\"Alpha\"", "\"Beta\""),
                small.replace("\"Alpha\"", "\"Alpha \""),
                small.replace("\"Alpha\"", "Alpha"),
                small.replace(watcher, "0".repeat(32)),
                small.replace("[{", "[{\"more\":\"1\","),
                list(listOf(w1), emptyList()),
                list(listOf(w1, w1), listOf(g1)),
                "{\"watchers\":5,\"gateways\":[]}",
                "{\"gateways\":[],\"watchers\":[]}",
            )
        for (text in lists) refused(primary.sign(1, text))
        val invalid = primary.sign(1, small).copyOf()
        refused(invalid.also { it[it.size - 3] = 0xff.toByte() })
        // The same text without a signature stays possible for a catalog of the user.
        assertFalse(PushPlan.parse(" $small ").isEmpty)
        assertThrows(IllegalArgumentException::class.java) { PushPlan.parse(empty) }
    }

    @Test
    fun oneBadAddressCannotHoldBackAnUpdate() {
        val good = primary.sign(2, full)
        val padding = ByteArray(CATALOG_LIMIT) { ' '.code.toByte() }
        val chunked =
            MockResponse.Builder().chunkedBody(Buffer().write(good + padding), 1000).build()
        val moved =
            MockResponse.Builder()
                .code(302)
                .addHeader("Location", "http://three.invalid:443/list")
                .build()
        val cut =
            MockResponse.Builder()
                .body(Buffer().write(good))
                .onResponseBody(SocketEffect.ShutdownConnection)
                .build()
        val bad =
            listOf(
                null,
                primary.sign(1, empty),
                next.sign(9, empty),
                good + padding,
                chunked,
                moved,
                cut,
                answer(good, 500),
                answer(good, 206),
                ByteArray(0),
            )
        for (other in bad) for (swap in listOf(false, true)) {
            val store = Memory()
            val phone = phone(store)
            if (swap) phone.check(good, other) else phone.check(other, good)
            assertEquals(CatalogStamp(0, 2), store.stamp())
            assertEquals(0, phone.failures(store))
        }
        for (other in bad.filter { it !is ByteArray || it.size > CATALOG_LIMIT || it.isEmpty() }) {
            val store = Memory()
            assertEquals(1, phone(store).check(other, other).failures(store))
            assertNull(store.file)
        }
        assertTrue(tor.opened.all { it.first in listOf("one.invalid", "two.invalid") })
    }

    @Test
    fun requestsSayNothingAboutThePhone() {
        val file =
            MockResponse.Builder()
                .addHeader("Set-Cookie", "a=b; Max-Age=99999")
                .addHeader("ETag", "\"abc\"")
                .body(Buffer().write(primary.sign(1, full)))
                .build()
        val phone = phone()
        repeat(2) { phone.check(file, file) }
        assertEquals(4, requests.size)
        for (request in requests) {
            assertEquals("GET", request.method)
            assertEquals("/list", request.target)
            assertEquals(
                setOf("Host", "Connection", "User-Agent", "Accept-Encoding"),
                request.headers.names(),
            )
            assertEquals("Echo", request.headers["User-Agent"])
        }
    }

    @Test
    fun checksOnceADayAndWaitsLongerAfterFailures() {
        val store = Memory()
        val phone = phone(store)
        assertEquals(ListState.LOADING, onMain { phone.state })
        val pauses = List(6) { phone.check(null).run { store.plan.first - time } }
        assertTrue(pauses.all { it in HOUR / 12..HOUR / 6 })
        assertEquals(ListState.FAILED, onMain { phone.state })
        val longer =
            List(4) { failures ->
                store.plan = time to failures
                val old = store.plan
                val client = checkNotNull(route.client)
                while (store.plan == old) {
                    onMain { phone.sync(client) }
                    Thread.sleep(5)
                }
                assertEquals(failures + 1, store.plan.second)
                store.plan.first - time
            }
        assertEquals(longer.sorted(), longer)
        assertTrue(longer.last() in 8 * HOUR..12 * HOUR)

        phone.check(primary.sign(1, empty))
        assertEquals(ListState.EMPTY, onMain { phone.state })
        assertTrue(store.plan.first - time in 20 * HOUR..28 * HOUR)
        requests.clear()
        time += 20 * HOUR - 1
        val restarted = phone(store)
        onMain { restarted.sync(route.client) }
        assertFalse(onMain { restarted.due })
        time += 8 * HOUR + 1
        assertTrue(onMain { restarted.due })
        // A clock that was moved back does not stop the checks.
        time -= 30 * DAY
        assertTrue(onMain { restarted.due })
        assertTrue(requests.isEmpty())
    }

    @Test
    fun givesUpIfTorDoesNotStart() {
        val store = Memory()
        val phone = phone(store)
        onMain { phone.sync(null) }
        time += 179000
        onMain { phone.sync(null) }
        assertTrue(onMain { phone.due })
        // Another connection starts from the beginning.
        onMain { phone.stop() }
        time += 5000
        onMain { phone.sync(null) }
        assertTrue(onMain { phone.due })
        time += 181000
        onMain { phone.sync(null) }
        assertEquals(ListState.FAILED, onMain { phone.state })
        assertEquals(1, store.plan.second)
    }

    @Test
    fun stoppedCheckIsNoFailureAndEndsAtOnce() {
        val store = Memory()
        val hanging = listOf("http://hang.invalid:443/list", "http://one.invalid:443/list")
        val phone = phone(store, addresses = hanging)
        answers["one"] = answer(primary.sign(1, full))
        onMain { phone.sync(route.client) }
        val started = now()
        while (tor.opened.size < 2 || requests.isEmpty()) {
            assertTrue(now() - started < 10000)
            Thread.sleep(5)
        }
        val stopped = now()
        onMain { phone.stop() }
        route.stop()
        assertTrue(now() - stopped < 2000)
        assertEquals(0, tor.active)
        Thread.sleep(200)
        assertEquals(0L to 0, onMain { store.plan })
        assertNull(store.file)
        assertTrue(onMain { phone.due })
    }

    @Test
    fun directModeStillUsesTor() {
        val chats = Routes("unused", FakeTor()).apply { start("clear") }
        val direct = checkNotNull(chats.client)
        val push = PushRoute(Routes("unused", tor))
        val phone = phone()
        answers["one"] = answer(primary.sign(1, full))
        // The list refuses a client without Tor.
        assertTrue(runCatching { onMain { phone.sync(direct) } }.isFailure)
        assertTrue(tor.opened.isEmpty())
        val client = checkNotNull(push.client("clear", chats))
        assertNotSame(direct, client)
        assertSame(client, push.client("clear", chats))
        while (onMain { phone.due }) {
            onMain { phone.sync(push.client("clear", chats)) }
            Thread.sleep(5)
        }
        assertEquals(
            setOf("one.invalid" to 443, "two.invalid" to 443),
            tor.opened.toSet(),
        )
        assertTrue(phone.has(w1))
        push.stop()
        assertEquals(0L, tor.running)
        // Until Tor is ready there is no client, not even in between.
        tor.progress = 40
        assertNull(push.client("clear", chats))
        push.stop()
        chats.start("tor")
        assertSame(chats.client, push.client("tor", chats))
        assertEquals(0L, tor.running)
        chats.start("clear")
        assertTrue(runCatching { push.client("tor", chats) }.isFailure)
        chats.stop()
    }

    private class Consent(
        override var expected: Boolean = false,
        override var permitted: Boolean = true,
        var key: String = "",
    ) : PushConsent {
        override fun matches(vapid: String) = vapid == key
    }

    private fun pair(w: Obj, g: Obj, ours: Boolean? = true) =
        obj("watcher" to w, "gateway" to g, "ours" to ours)

    private fun account(pair: Obj?) = mobile().also { if (pair != null) it.data.put("push", pair) }

    @Test
    fun nothingIsDownloadedWithoutAReason() {
        val phone = phone()
        val on = Consent(expected = true, key = g1.s("vapid"))
        val off = Consent()
        fun asks(pair: Obj?, consent: Consent, open: Boolean = true, catalog: PushCatalog = phone) =
            onMain { PushChoice(catalog, consent) { time }.checking(account(pair), open) }

        assertTrue(asks(null, on))
        assertTrue(asks(pair(w1, g1), on))
        assertTrue(asks(pair(w1, g1), off))
        // Off, in the background, with a catalog of the user.
        assertFalse(asks(null, off))
        assertFalse(asks(null, on, open = false))
        assertFalse(asks(pair(w1, g1), on, open = false))
        assertFalse(asks(pair(w1, g1, false), on))
        assertFalse(asks(pair(w1, g1, null), on))
        // An older profile has no mark, so the list in the APK decides.
        assertTrue(asks(pair(w1, g1, null), on, catalog = phone(bundled = full)))
        // A build without addresses.
        val none = Memory().apply { broken = true }
        val plain = phone(none, emptyList(), full, emptyList())
        for (pair in listOf(null, pair(w1, g1), pair(w1, g1, null)))
            assertFalse(asks(pair, on, catalog = plain))
        onMain {
            plain.refresh()
            assertFalse(plain.due)
            plain.sync(route.client)
        }
        assertEquals(ListState.OFF, onMain { plain.state })
        assertTrue(tor.opened.isEmpty())
        assertEquals(0L to 0, none.plan)
    }

    @Test
    fun buildWithoutAddressesWorksAsBefore() {
        val plain = phone(keys = emptyList(), addresses = emptyList(), bundled = full)
        val consent = Consent(key = g1.s("vapid"))
        val choice = PushChoice(plain, consent) { time }
        assertTrue(choice.choose(account(null))!!.getBoolean("ours"))
        for (pair in listOf(pair(w1, g1, null), pair(node("Other"), g1, null), null)) {
            val a = account(pair)
            if (pair != null) assertSame(a.data.o("push"), choice.choose(a))
            assertSame(a.data.optJSONObject("push"), choice.review(a))
        }
        val bare = phone(keys = emptyList(), addresses = emptyList())
        assertTrue(runCatching { PushChoice(bare, consent).choose(account(null)) }.isFailure)
        // Servers that do not answer
        val a = account(pair(w1, g1, null))
        val c = a.newGroup("Чат")
        a.data.put("leases", obj(c.s("id") to obj("tries" to PUSH_SILENT)))
        assertNotSame(a.data.o("push"), choice.choose(a))
        assertSame(a.data.o("push"), PushChoice(bare, consent).choose(a))
    }

    @Test
    fun pairStaysWhileBothServersAreListed() {
        val store = Memory()
        val phone = phone(store).check(primary.sign(1, full))
        val consent = Consent(key = g1.s("vapid"))
        val choice = PushChoice(phone, consent) { time }
        fun review(a: Account) = onMain { choice.review(a) }
        val a = account(pair(w1, g1))
        assertSame(a.data.o("push"), review(a))
        assertSame(a.data.o("push"), onMain { choice.choose(a) })

        // Another operator name is not another server.
        phone.check(primary.sign(2, list(listOf(w1.copy().put("operator", "New")), listOf(g1))))
        val renamed = review(a)!!
        assertEquals("New", renamed.o("watcher").s("operator"))
        assertFalse(renamed.has("leave"))
        a.data.put("push", renamed)
        assertSame(renamed, review(a))

        // The Watcher is gone. The pair leaves later, at a random time that a restart keeps.
        phone.check(primary.sign(3, list(listOf(w2), listOf(g1, g2))))
        val times = List(30) { review(a)!!.getLong("leave") }
        assertTrue(times.all { it in time..time + 6 * HOUR })
        assertTrue(times.max() - times.min() > HOUR)
        val leaving = review(a)!!
        assertEquals(w1.s("id"), leaving.o("watcher").s("id"))
        val restored = Account(a.data.copy()).also { it.data.put("push", leaving.copy()) }
        assertSame(restored.data.o("push"), review(restored))
        time = leaving.getLong("leave")
        val moved = review(restored)!!
        assertEquals(w2.s("id"), moved.o("watcher").s("id"))
        // The Gateway stays, so Google does not have to register the phone again.
        assertEquals(g1.s("id"), moved.o("gateway").s("id"))
        assertTrue(moved.getBoolean("ours") && !moved.has("leave"))
        restored.data.put("push", moved)
        assertSame(moved, review(restored))

        // The servers are back before that.
        phone.check(primary.sign(4, full))
        a.data.put("push", leaving)
        assertFalse(review(a)!!.has("leave"))
        // The user does not have to wait.
        phone.check(primary.sign(5, list(listOf(w2), listOf(g2))))
        a.data.put("push", pair(w1, g1))
        assertEquals(g2.s("id"), onMain { choice.choose(a) }!!.o("gateway").s("id"))
    }

    @Test
    fun changedKeysAndLostServersMoveThePair() {
        val phone = phone()
        val consent = Consent(key = g1.s("vapid"))
        val choice = PushChoice(phone, consent) { time }
        fun left(pair: Obj): Obj? {
            val a = account(pair)
            a.data.put("push", onMain { choice.review(a) })
            assertTrue(a.data.o("push").has("leave"))
            time = a.data.o("push").getLong("leave")
            return onMain { choice.review(a) }
        }
        val rotated = g1.copy().put("vapid", g2.s("vapid"))
        phone.check(primary.sign(1, list(listOf(w1), listOf(rotated))))
        assertEquals(g2.s("vapid"), left(pair(w1, g1))!!.o("gateway").s("vapid"))
        // Android does not allow notifications, so wait instead of a new registration.
        consent.permitted = false
        assertNull(left(pair(w1, g1)))
        consent.permitted = true
        phone.check(primary.sign(2, empty))
        assertNull(left(pair(w1, g1)))
        val a = account(pair(w1, g1))
        assertNull(onMain { choice.choose(a) })
        // One operator has bought the other server.
        val bought = g1.copy().put("operator", "Alpha")
        phone.check(primary.sign(3, list(listOf(w1), listOf(bought, g2))))
        assertEquals(g2.s("id"), left(pair(w1, g1))!!.o("gateway").s("id"))
    }

    @Test
    fun catalogOfTheUserIsNeverTouched() {
        val phone = phone().check(primary.sign(1, list(listOf(w2), listOf(g2))))
        val consent = Consent(key = g1.s("vapid"))
        val choice = PushChoice(phone, consent) { time }
        val a = account(pair(w1, g1, false))
        assertSame(a.data.o("push"), onMain { choice.review(a) })
        assertSame(a.data.o("push"), onMain { choice.choose(a) })
        // An older profile gets its mark once and keeps it, even if the servers appear in the list.
        a.data.put("push", pair(w1, g1, null))
        val marked = onMain { choice.review(a) }!!
        assertFalse(marked.getBoolean("ours"))
        a.data.put("push", marked)
        phone.check(primary.sign(2, full))
        assertSame(marked, onMain { choice.review(a) })
        phone.check(primary.sign(3, empty))
        assertSame(marked, onMain { choice.review(a) })
    }

    @Test
    fun withoutASignedListNobodyMoves() {
        // After an update with other keys the old list is gone until the next check.
        val store = Memory(primary.sign(1, full)).apply { plan = time + HOUR to 1 }
        val phone = phone(store, listOf(backup.public, next.public))
        val a = account(pair(w1, g1))
        val choice = PushChoice(phone, Consent(key = g1.s("vapid"))) { time }
        assertSame(a.data.o("push"), onMain { choice.review(a) })
    }

    @Test
    fun notificationsStartWhenServersAppear() {
        val store = Memory()
        val phone = phone(store)
        val consent = Consent()
        val choice = PushChoice(phone, consent) { time }
        val a = account(null)
        fun review() = onMain { choice.review(a) }
        // The first press only starts the download.
        assertNull(onMain { choice.choose(a) })
        assertNull(review())
        consent.expected = true
        assertNull(review())
        assertEquals(ListState.LOADING, onMain { phone.state })
        phone.check(null)
        assertNull(review())
        assertEquals(ListState.FAILED, onMain { phone.state })
        phone.check(primary.sign(1, empty))
        assertNull(review())
        assertEquals(ListState.EMPTY, onMain { phone.state })
        phone.check(primary.sign(2, full))
        assertEquals(ListState.READY, onMain { phone.state })
        assertTrue(review()!!.getBoolean("ours"))
        consent.permitted = false
        assertNull(review())
        consent.permitted = true
        // Notifications that are off stay off.
        consent.expected = false
        assertNull(review())
        // Turned on again: look for a new list first, then take the last one if that fails.
        consent.expected = true
        assertNull(onMain { choice.choose(a) })
        assertNull(review())
        phone.check(null)
        assertNotNull(review())
    }

    @Test
    fun anotherPairWithdrawsTheOldSubscriptions() {
        val phone = phone().check(primary.sign(1, list(listOf(w1), listOf(g1))))
        val choice = PushChoice(phone, Consent(expected = true, key = g1.s("vapid"))) { time }
        val sub =
            obj(
                "endpoint" to "https://fcm.googleapis.com/wp/fake",
                "auth" to randomBytes(16).url64(),
                "p256dh" to P256.raw(P256.generate().public as ECPublicKey).url64(),
            )
        val a = account(onMain { choice.review(account(null)) })
        val c = a.newGroup("Чат")
        assertTrue(a.syncPush(sub))
        val ask = a.data.o("leases").o(c.s("id"))
        val code = (ask.o("ask").s("box").toByteArray().sha().copyOf(6) + ByteArray(16)).url64()
        a.ackPush(a.pushQueue().single().s("id"))
        a.data.remove("pushNext")
        assertTrue(a.syncPush(sub, codes = listOf(code)))
        a.ackPush(a.pushQueue().single().s("id"))
        a.data.remove("pushNext")
        assertEquals(0 to 0, a.pushWaiting())

        fun drops(): Boolean {
            assertTrue(a.syncPush(sub))
            val event = a.data.a("pushEvents").objects().single()
            assertEquals(w1.s("id"), Wire.destination(event.o("event")))
            return event.getBoolean("drop")
        }
        val before = a.data.copy()
        phone.check(primary.sign(2, list(listOf(w2), listOf(g1))))
        a.data.put("push", onMain { choice.review(a) })
        // Nothing happens until the time has come.
        assertFalse(a.pushDue(sub))
        time = a.data.o("push").getLong("leave")
        a.data.put("push", onMain { choice.review(a) })
        assertTrue(drops())
        a.ackPush(a.pushQueue().single().s("id"))
        a.data.remove("pushNext")
        assertTrue(a.syncPush(sub))
        assertEquals(w2.s("id"), Wire.destination(a.pushQueue().single()))

        // No servers at all: only the withdrawal is left.
        for (name in a.data.namesList()) a.data.remove(name)
        for (name in before.namesList()) a.data.put(name, before.get(name))
        a.data.remove("push")
        assertTrue(a.syncPush(null, consent = false))
        assertEquals(w1.s("id"), Wire.destination(a.pushQueue().single()))
        a.ackPush(a.pushQueue().single().s("id"))
        assertFalse(a.pushDue(null, now() + DAY))
    }

    @Test
    fun configurationIsEmptyOrComplete() {
        val resource = File("src/main/res/raw/push_remote.json").readText()
        val source = CatalogSource.parse(resource)
        assertEquals(source.addresses.size, source.keys.size)
        PushPlan.parse(File("src/main/res/raw/push_catalog.json").readText(), empty = true)

        val urls = listOf("https://a.test/list", "https://b.test/dir/list.txt")
        fun text(urls: List<Any>, keys: List<Any>) =
            obj("addresses" to Arr(urls), "keys" to Arr(keys)).toString()
        val good = CatalogSource.parse(text(urls, keys))
        assertEquals(urls to keys, good.addresses to good.keys)
        assertTrue(CatalogSource.parse(text(emptyList(), emptyList())).addresses.isEmpty())
        val wrongKeys =
            listOf(emptyList(), keys.take(1), listOf(keys[0], keys[0]), keys + next.public) +
                listOf(listOf(keys[0], "abc"), listOf(keys[0], keys[1] + "="), listOf(keys[0], 5))
        val wrongUrls =
            listOf(emptyList(), urls.take(1), listOf(urls[0], urls[0]), urls + "https://c.test/x") +
                listOf(
                        "http://b.test/list",
                        "https://b.test:444/list",
                        "https://localhost/list",
                        "https://a@b.test/list",
                        "https://b.test/list?a",
                        "https://b.test/list#a",
                        "https://b.test/a list",
                        "https://${Wire.onions[0]}/list",
                        "b.test/list",
                        "",
                    )
                    .map { listOf(urls[0], it) }
        val wrong =
            wrongKeys.map { text(urls, it) } +
                wrongUrls.map { text(it, keys) } +
                listOf("", "{}", "[]", text(urls, keys).dropLast(1) + ",\"a\":1}")
        for (config in wrong)
            assertTrue(config, runCatching { CatalogSource.parse(config) }.isFailure)
    }
}
