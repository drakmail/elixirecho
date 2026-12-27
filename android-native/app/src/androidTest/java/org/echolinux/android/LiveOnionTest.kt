package org.echolinux.android

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Explicit opt-in test. It publishes events and files of invented people on the public relays,
 * through the real Tor network and, after a mode switch, directly.
 */
class LiveOnionTest {
    private val app
        get() =
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
                as Application

    private val onions = Wire.onions.map { "ws://$it" }
    private val regular = Wire.relays.map { "wss://$it" }
    private val store = ViewModelStore()
    private val closing = mutableListOf<AutoCloseable>()

    @Before
    fun optIn() =
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveOnion") == "1")

    @After
    fun close() {
        closing.forEach { it.close() }
        InstrumentationRegistry.getInstrumentation().runOnMainSync { store.clear() }
    }

    /** The sockets report their end even after the executor has stopped. */
    private fun Executor.dispatcher(): (() -> Unit) -> Unit = { task ->
        runCatching { execute(task) }
    }

    private fun log(text: String) = android.util.Log.i("EchoTest", text)

    private fun wait(what: String, seconds: Int = 180, condition: () -> Boolean) {
        val start = now()
        while (!condition()) {
            assertTrue(what, now() - start < seconds * 1000L)
            Thread.sleep(200)
        }
        log("$what: ${now() - start} ms")
    }

    /** Somebody else. With only the .onion relays this is a person in Tor Browser. */
    private inner class Peer(net: String, urls: List<String>) : AutoCloseable {
        private val account = Account().apply { profile("Peer", net) }
        private val work = Executors.newSingleThreadScheduledExecutor()
        private var client: OkHttpClient? = null
        @Volatile var files = 0
        private val relays = Relays(work.dispatcher(), ::take, { account.ack(it) }, urls)

        init {
            closing += this
            work.scheduleWithFixedDelay({ runCatching { step() } }, 0, 1, TimeUnit.SECONDS)
        }

        private fun step() {
            for (c in account.chats) if (account.maintenanceDue(c, now()))
                account.maintainChat(c, now())
            relays.sync(client, account.subscriptions(), account.outbox())
        }

        private fun take(e: Obj) {
            if (account.seen(e)) return
            val content = e.s("content")
            val body =
                if (!content.startsWith("~blob ")) null
                else {
                    val meta = parseObj(content.substring(6))
                    files++
                    Blobs.download(client!!, meta, MAX_RELAY_BLOB).decodeToString()
                }
            account.incoming(e, body)
        }

        fun <T> run(action: Account.() -> T): T = work.submit(Callable { account.action() }).get()

        fun connect(next: OkHttpClient) = run { client = next }

        fun heard(text: String) =
            run { chats.any { c -> c.history().any { it.s("text") == text } } }

        fun ready() = run { chats.single().has("state") }

        fun say(text: String) = run { send(chats.single(), text) }

        override fun close() {
            run { relays.stop() }
            work.shutdownNow()
        }
    }

    private fun open(seed: Account): EchoModel {
        app.deleteDatabase("live.db")
        Vault(app, "live.db").use { it.commit(seed) }
        val factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    EchoModel(app, "live.db", regular, onions) as T
            }
        lateinit var vm: EchoModel
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            vm = ViewModelProvider(store, factory)[EchoModel::class.java]
        }
        vm.foreground(true)
        wait("Profile") { vm.screen.value.loaded }
        return vm
    }

    private fun EchoModel.go(net: String) {
        start("Яна", net)
        wait("Mode $net") { screen.value.net == net && client() != null }
    }

    private fun EchoModel.client(): OkHttpClient? {
        val route = EchoModel::class.java.getDeclaredField("route").apply { isAccessible = true }
        return (route.get(this) as Routes).client
    }

    private fun EchoModel.view(id: String) = screen.value.chats.first { it.id == id }

    private fun EchoModel.heard(id: String, text: String) =
        view(id).messages.any { it.text == text }

    private fun EchoModel.say(id: String, text: String) = submit(id, text, null, null) {}

    /** The link as the web client makes it in Tor Browser. */
    private fun onionOnly(link: String): String {
        val data = link.substringAfter("#i=").unUrl()
        assertEquals(0xff.toByte(), data[33])
        data[33] = 0x18
        return Wire.BASE + "#i=" + data.url64()
    }

    @Test
    fun bothRelaysAcceptAndReturnAnEvent() {
        val routes = Routes(File(app.noBackupFilesDir, "test-tor").absolutePath)
        val work = Executors.newSingleThreadExecutor()
        try {
            routes.start("tor")
            wait("Bootstrap") {
                routes.tick()
                routes.client != null
            }
            val client = checkNotNull(routes.client)
            for (url in onions) {
                val tag = randomBytes(16).hex()
                val event = Wire.packet(tag, randomBytes(200).b64())
                val accepted = CopyOnWriteArrayList<String>()
                val returned = CopyOnWriteArrayList<String>()
                fun use(relays: Relays, tags: Set<String>, events: List<Obj>, done: () -> Boolean) {
                    try {
                        wait(url.takeLast(20)) {
                            work.submit { relays.sync(client, tags, events) }.get()
                            done()
                        }
                    } finally {
                        work.submit { relays.stop() }.get()
                    }
                }
                val writer = Relays(work.dispatcher(), {}, { accepted += it }, listOf(url))
                use(writer, emptySet(), listOf(event)) { accepted.isNotEmpty() }
                val reader =
                    Relays(work.dispatcher(), { returned += it.s("id") }, {}, listOf(url))
                use(reader, setOf(tag), emptyList()) { returned.isNotEmpty() }
                assertEquals(listOf(event.s("id")), returned.distinct())
            }
            assertEquals(emptyList<String>(), sockets().second)
        } finally {
            routes.stop()
            work.shutdown()
        }
    }

    @Test
    fun invitationFromTorBrowserAndModeSwitches() {
        val vm = open(Account().apply { profile("Яна", "tor") })
        vm.go("tor")
        val browser = Peer("tor", onions)
        browser.connect(vm.client()!!)
        val link = onionOnly(browser.run { newDirect("Яна").s("link") })
        assertTrue(Invites.parse(link).getBoolean("onion"))
        vm.accept(link)
        wait("Accepted") { vm.screen.value.chats.isNotEmpty() }
        val torChat = vm.screen.value.chats.single().id
        wait("Joined") { browser.ready() && vm.view(torChat).ready }
        vm.say(torChat, "Из приложения")
        wait("Message to Tor Browser") { browser.heard("Из приложения") }
        browser.say("Из браузера")
        wait("Message from Tor Browser") { vm.heard(torChat, "Из браузера") }
        assertEquals(emptyList<String>(), sockets().second)

        // Files in both directions
        val photo = randomBytes(150000)
        val events = CopyOnWriteArrayList<UiEvent>()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        scope.launch { vm.events.collect { events += it } }
        val meta =
            Blobs.upload(vm.client()!!, photo, obj("name" to "a.png", "mime" to "image/png"))
        browser.run {
            sendVisible(chats.single(), obj("t" to "file", "file" to meta, "text" to ""))
        }
        wait("File message") { vm.view(torChat).messages.any { it.file != null } }
        val uid = vm.view(torChat).messages.first { it.file != null }.uid
        vm.download(torChat, uid, null)
        wait("Download") { events.any { it is UiEvent.Photo } }
        assertArrayEquals(photo, events.filterIsInstance<UiEvent.Photo>().single().bytes)
        val voice = randomBytes(90000)
        vm.upload(torChat, null, voice, 3)
        fun sent() =
            browser.run {
                chats.single().history().mapNotNull { it.optJSONObject("file") }.firstOrNull {
                    it.s("name") == "voice.m4a"
                }
            }
        wait("Upload") { sent() != null }
        assertArrayEquals(voice, Blobs.download(vm.client()!!, sent()!!))
        scope.cancel()

        // Direct mode pauses this chat and has its own.
        vm.go("clear")
        assertFalse(vm.view(torChat).active)
        val friend = Peer("clear", regular)
        friend.connect(httpClient())
        val direct = friend.run { newDirect("Яна").s("link") }
        vm.accept(direct)
        wait("Second chat") { vm.screen.value.chats.size == 2 }
        val plainChat = vm.screen.value.chats.first { it.id != torChat }.id
        wait("Joined directly") { friend.ready() && vm.view(plainChat).ready }
        vm.say(plainChat, "Напрямую")
        wait("Direct message") { friend.heard("Напрямую") }
        val refused = CopyOnWriteArrayList<Boolean>()
        vm.submit(torChat, "Не сейчас", null, null) { refused += it }
        wait("Refused") { refused.isNotEmpty() }
        assertEquals(listOf(false), refused.toList())

        // Back in Tor mode the chats change places.
        vm.go("tor")
        browser.connect(vm.client()!!)
        assertTrue(vm.view(torChat).active)
        assertFalse(vm.view(plainChat).active)
        friend.say("Ждёт прямого режима")
        browser.say("Снова в Tor")
        wait("Tor chat again") { vm.heard(torChat, "Снова в Tor") }
        vm.say(torChat, "Слышу")
        wait("Tor answer") { browser.heard("Слышу") }
        assertFalse(vm.heard(plainChat, "Ждёт прямого режима"))
        assertEquals(emptyList<String>(), sockets().second)
        vm.go("clear")
        wait("Direct chat again") { vm.heard(plainChat, "Ждёт прямого режима") }
    }

    /** The Welcome of this group is over 60 KB, so it goes through the file servers. */
    @Test
    fun largeWelcomeReachesTheOnionRelays() {
        val admin = Account().apply { profile("Яна", "tor") }
        val group = admin.newGroup("Большая группа")
        repeat(7) {
            val b = Account().apply { profile("Участник $it", "tor") }
            b.accept(admin.createInvite(group))
            admin.outbox().forEach { e -> admin.ack(e.s("id")) }
            admin.incoming(b.outbox().single())
            admin.outbox().forEach { e -> admin.ack(e.s("id")) }
        }
        val link = onionOnly(admin.createInvite(group))
        val vm = open(admin)
        vm.go("tor")
        val browser = Peer("tor", onions)
        browser.connect(vm.client()!!)
        browser.run { accept(link) }
        wait("Joined the group", 300) { browser.ready() }
        assertTrue(browser.files > 0)
        vm.say(vm.screen.value.chats.single().id, "Всем привет")
        wait("Group message") { browser.heard("Всем привет") }
    }
}
