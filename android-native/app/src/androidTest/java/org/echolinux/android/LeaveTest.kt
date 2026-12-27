package org.echolinux.android

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.hybrid.HybridConfig2026
import java.security.interfaces.ECPublicKey
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

internal fun pushNode(operator: String) =
    TinkProtoKeysetFormat.serializeKeysetWithoutSecret(
            KeysetHandle.generateNew(PushPlan.parameters, HybridConfig2026.get())
                .publicKeysetHandle,
            HybridConfig2026.get(),
        )
        .let { obj("operator" to operator, "key" to it.url64(), "id" to it.sha().hex().take(32)) }

/** What Echo does after the user leaves. There are no relays and no registration with Google. */
class LeaveTest {
    private val app =
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    private val notice = app.getSystemService(NotificationManager::class.java)
    private val prefs = app.getSharedPreferences("webpush", Context.MODE_PRIVATE)
    private val store = ViewModelStore()
    private lateinit var vm: EchoModel
    private val peer = Account().apply { profile("Борис", "clear") }
    private lateinit var room: Obj

    @Before
    fun prepare() {
        require(Registration(app).instance == null) { "Use a fresh test emulator" }
        if (Build.VERSION.SDK_INT >= 33)
            grantTestPermission(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun clean() {
        store.clear()
        wait("The job has not ended") { !FinishJob.active }
        prefs.edit().clear().commit()
        Presence.visible = false
        notice.cancel(NOTICE_ID)
    }

    private fun wait(message: String, seconds: Int = 12, condition: () -> Boolean) {
        val start = now()
        while (!condition()) {
            assertTrue(message, now() - start < seconds * 1000L)
            Thread.sleep(100)
        }
    }

    private fun shown() = notice.activeNotifications.any { it.id == NOTICE_ID }

    private fun saved() = Vault(app, "screens.db").use { it.read() }.chats.single()

    /** A chat of two people. With [asked] it waits for a code since that time. */
    private fun open(push: Boolean, asked: Long? = null) {
        val a = Account().apply { profile("Аня", "clear") }
        val chat = a.newGroup("Дом") // unlike a direct chat it sends no receipts
        room = peer.accept(a.createInvite(chat))
        a.outbox().forEach { a.ack(it.s("id")) }
        a.incoming(peer.outbox().single())
        peer.incoming(a.outbox().first { Wire.destination(it) in peer.subscriptions() })
        for (one in listOf(a, peer)) one.outbox().forEach { one.ack(it.s("id")) }
        if (push) {
            val vapid = P256.raw(P256.generate().public as ECPublicKey).url64()
            a.data.put(
                "push",
                obj(
                    "watcher" to pushNode("Alpha"),
                    "gateway" to pushNode("Beta").put("vapid", vapid),
                ),
            )
            prefs.edit().putString("instance", "test").putString("key", vapid.shaHex()).commit()
            if (asked != null)
                a.data.put(
                    "leases",
                    obj(
                        chat.s("id") to
                            obj(
                                "owner" to randomBytes(32).url64(),
                                "watcher" to a.data.o("push").o("watcher"),
                                "gateway" to a.data.o("push").o("gateway").s("id"),
                                "ask" to obj("tag" to chat.s("tag"), "box" to "waiting"),
                                "asked" to asked,
                            )
                    ),
                )
        }
        app.deleteDatabase("screens.db")
        Vault(app, "screens.db").use { it.commit(a) }
        val factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    EchoModel(app, "screens.db", emptyList()) as T
            }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            vm = ViewModelProvider(store, factory)[EchoModel::class.java]
        }
        vm.foreground(true)
        wait("The profile is not open") { vm.screen.value.loaded }
        vm.start("Аня", "clear")
        wait("Echo has not started") { vm.screen.value.started }
    }

    /** The same path as for an event from a relay. */
    private fun receive(e: Obj) {
        val main = EchoModel::class.java.getDeclaredField("main").apply { isAccessible = true }
        val receive =
            EchoModel::class.java.getDeclaredMethod("receive", Obj::class.java).apply {
                isAccessible = true
            }
        (main.get(vm) as ExecutorService)
            .submit(Callable { runCatching { receive.invoke(vm, e) } })
            .get(10, TimeUnit.SECONDS)
    }

    private fun message(text: String): Obj {
        peer.send(room, text)
        return peer.outbox().single().also { peer.ack(it.s("id")) }
    }

    @Test
    fun disconnectsAtOnceWithoutNotifications() {
        open(push = false)
        vm.foreground(false)
        Thread.sleep(4000)
        assertFalse(FinishJob.active)
        receive(message("Это придёт позже"))
        assertEquals(0, saved().history().size)
        assertFalse(shown())
    }

    @Test
    fun staysUntilTheAnswerFromGoogleAndTellsAboutMessages() {
        open(push = true, asked = now() - 70000)
        vm.foreground(false)
        wait("Android has not started the job") { FinishJob.active }
        receive(message("Привет"))
        assertEquals("Привет", saved().history().single().s("text"))
        wait("No notification") { shown() }
        // Nothing came in the usual time, so there is no reason to wait longer.
        wait("Echo is still connected", 25) { !FinishJob.active }
        receive(message("Это придёт позже"))
        assertEquals(1, saved().history().size)
        // Opening Echo in any way removes the notification, or the next one would be silent.
        Presence.open(app)
        wait("The notification has not gone") { !shown() }
    }

    @Test
    fun deliversTheLastMessageAndStopsOnReturn() {
        open(push = true)
        vm.submit(vm.screen.value.chats.single().id, "Уже ухожу", null, null) {}
        wait("The message is not saved") { vm.screen.value.chats.single().messages.size == 1 }
        vm.foreground(false)
        wait("Android has not started the job") { FinishJob.active }
        assertFalse(shown())
        vm.foreground(true)
        wait("The job has not ended") { !FinishJob.active }
        assertEquals(1, vm.screen.value.chats.single().messages.size)
    }

    @Test
    fun remembersJunk() {
        open(push = true)
        val sample = message("Образец")
        repeat(JUNK) {
            assertFalse(saved().has("noisy"))
            val raw = sample.s("content").un64()
            randomBytes(raw.size - 80).copyInto(raw, 80)
            receive(Wire.packet(Wire.destination(sample), raw.b64()))
        }
        assertTrue(saved().has("noisy"))
        receive(sample)
        assertEquals("Образец", saved().history().single().s("text"))
    }
}
