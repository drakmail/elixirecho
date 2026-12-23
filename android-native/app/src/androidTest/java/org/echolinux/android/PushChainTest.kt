package org.echolinux.android

import android.app.Notification
import android.app.NotificationManager
import androidx.test.platform.app.InstrumentationRegistry
import java.net.Socket
import org.junit.Assert.*
import org.junit.Test

/**
 * Run only with the disposable operator pair in services/chain_test.py. No server secrets or Google
 * endpoints cross the test-control socket.
 */
class PushChainTest {
    @Test
    fun desktopToPush() {
        val args = InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue(args.getString("pushChain") == "1")
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val reg = Registration(ctx)
        require(reg.instance == null) { "Use a fresh test emulator" }
        val notice = ctx.getSystemService(NotificationManager::class.java)
        Socket("127.0.0.1", 18125).use { socket ->
            socket.soTimeout = 75000
            val input = socket.getInputStream().bufferedReader()
            val output = socket.getOutputStream().bufferedWriter()
            fun ask(request: Obj): Obj {
                output.write(request.toString())
                output.newLine()
                output.flush()
                return Obj(checkNotNull(input.readLine()))
            }
            val init = ask(obj("op" to "hello"))
            val pair = PushPlan.select(init.o("catalog").toString())
            val key = pair.o("gateway").s("vapid")
            val a = Account().apply { profile("Android", "tor") }
            val chat = a.accept(init.s("link"))
            val welcome = ask(obj("op" to "join", "event" to a.outbox().single()))
            assertTrue(a.incoming(welcome.o("event")))
            assertEquals(welcome.s("code"), chat.o("state").s("number"))
            var parked = false
            try {
                reg.register(key)
                reg.allow(true)
                val started = now()
                while (reg.state == "pending" && now() - started < 45000) Thread.sleep(250)
                assertEquals("ready", reg.state)
                val sub = checkNotNull(reg.subscription(key))
                a.data.put("push", pair)
                chat.put("notify", true)
                val other = a.newGroup("Другая группа").put("notify", true)
                val control = PushControl(ctx, { it() }, {}, emptyList())
                while (a.pushWaiting().first > 0) {
                    assertTrue(control.refreshDue(a))
                    assertTrue(control.reconcile(a))
                    val event = a.pushQueue().single()
                    assertFalse(event.toString().contains(chat.s("tag")))
                    assertFalse(event.toString().contains(sub.s("endpoint")))
                    a.ackPush(event.s("id"))
                    assertFalse(a.pushDue(sub))
                    a.data.remove("pushNext")
                    val answer = ask(obj("op" to "register", "event" to event))
                    val wait = now()
                    // The code arrives through Google and shows no notification.
                    if (answer.getBoolean("asked"))
                        while (!reg.hasCodes && now() - wait < 40000) Thread.sleep(200)
                    assertEquals(answer.getBoolean("asked"), reg.hasCodes)
                }
                assertTrue(notice.activeNotifications.none { it.id == NOTICE_ID })
                var result = ask(obj("op" to "watch"))
                if (!result.optBoolean("park")) {
                    assertTrue(result.getBoolean("queued"))
                    val wait = now()
                    while (
                        notice.activeNotifications.none { it.id == NOTICE_ID } &&
                            now() - wait < 40000
                    ) Thread.sleep(300)
                    val n = notice.activeNotifications.single { it.id == NOTICE_ID }.notification
                    assertEquals(
                        ctx.getString(R.string.notification_updates_text),
                        n.extras.getString(Notification.EXTRA_TEXT),
                    )
                    assertTrue(a.incoming(result.o("event")))
                    assertEquals("С компьютера", chat.history().last().s("text"))
                    if (args.getString("doze") == "1") {
                        notice.cancel(NOTICE_ID)
                        result = ask(obj("op" to "standby"))
                    }
                }
                if (args.getString("doze") == "1") {
                    assertTrue(result.getBoolean("park"))
                    ctx.getSharedPreferences("doze-test", 0)
                        .edit()
                        .putString("fixture", reg.instance)
                        .commit()
                    parked = true
                    return
                }
                val stale = a.candidate()
                chat.put("notify", false)
                other.put("notify", false)
                val drops =
                    List(2) {
                        a.data.remove("pushNext")
                        assertTrue(a.syncPush(sub))
                        a.pushQueue().single().also { a.ackPush(it.s("id")) }
                    }
                val dropped = ask(obj("op" to "revoke", "events" to Arr(drops)))
                assertTrue(dropped.getBoolean("empty"))
                reg.unregister()
                reg.refresh(key)
                assertNull(reg.instance)
                assertFalse(reg.allowed)
                assertTrue(control.reconcile(stale))
                assertFalse(stale.data.has("push"))
                assertEquals(1, stale.pushQueue().size)
            } finally {
                if (!parked) {
                    reg.unregister()
                    notice.cancel(NOTICE_ID)
                }
            }
        }
    }
}

class DropDozeFixture {
    @Test
    fun unregisterFixture() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("doze") == "1")
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val reg = Registration(ctx)
        val prefs = ctx.getSharedPreferences("doze-test", 0)
        val expected = prefs.getString("fixture", null)
        if (expected != null && expected == reg.instance) {
            reg.unregister()
            prefs.edit().clear().commit()
        }
    }
}
