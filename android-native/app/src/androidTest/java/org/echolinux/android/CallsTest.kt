package org.echolinux.android

import android.Manifest
import android.os.Handler
import android.os.Looper
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class CallsTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val main = Handler(Looper.getMainLooper())

    private fun onMain(block: () -> Unit) = inst.runOnMainSync(block)

    private val issues = ConcurrentLinkedQueue<String>()
    private val media = AtomicInteger()
    private val participants = mutableListOf<Endpoint>()

    private fun waitFor(label: String, predicate: () -> Boolean) {
        val deadline = now() + 13000
        while (now() < deadline && issues.isEmpty() && !predicate()) Thread.sleep(70)
        assertTrue(issues.toString(), issues.isEmpty())
        assertTrue(label, predicate())
    }

    private inner class Endpoint(val name: String) {
        val a = Account().apply { profile(this@Endpoint.name, "tor") }
        val room
            get() = a.project().chats.single()

        val chat
            get() = a.chats.single()

        // API 26 permits one capture session. The simulated recipient uses
        // receive-only audio there. DesktopCallsTest exercises both directions.
        val calls =
            CallController(
                ctx,
                ::send,
                { issues.add(it.format(ctx)) },
                captureAudio = name == "А" || android.os.Build.VERSION.SDK_INT >= 29,
            ) {
                media.incrementAndGet()
                emptyList()
            }
        val view
            get() = calls.state.value

        var ring: Obj? = null

        fun send(chat: String, p: Obj) {
            val c = a.chat(chat)
            a.signal(c, p)
            val event = a.outbox().last()
            main.post {
                for (other in participants.filter { it != this }) {
                    try {
                        if (!other.a.incoming(event)) continue
                        for (message in other.a.calls) {
                            if (message.o("data").s("k") == "offer") other.ring = message
                            other.calls.incoming(other.room, message)
                        }
                        other.a.calls.clear()
                    } catch (e: Exception) {
                        issues.add(e.javaClass.simpleName)
                    }
                }
            }
        }

        fun confirm() = calls.accept(checkNotNull(view).cid)

        fun ack() = a.outbox().forEach { a.ack(it.s("id")) }
    }

    private fun prepare(group: Boolean): Pair<Endpoint, Endpoint> {
        val caller = Endpoint("А")
        val recipient = Endpoint("Б")
        participants.addAll(listOf(caller, recipient))
        val link =
            if (group) caller.a.createInvite(caller.a.newGroup("Клуб"))
            else caller.a.newDirect("Б").s("link")
        recipient.a.accept(link)
        caller.ack()
        caller.a.incoming(recipient.a.outbox().single())
        recipient.a.incoming(caller.a.outbox().first())
        caller.ack()
        recipient.ack()
        return caller to recipient
    }

    @Test
    fun meshKeepsOtherPeersWhenOneLeaves() {
        grantCapturePermission(Manifest.permission.RECORD_AUDIO)
        val (a, b) = prepare(true)
        val third = Endpoint("В")
        participants.add(third)
        third.a.accept(a.a.createInvite(a.chat))
        a.ack()
        a.a.incoming(third.a.outbox().single())
        val (welcome, commit) = a.a.outbox()
        third.a.incoming(welcome)
        b.a.incoming(commit)
        third.ack()
        a.ack()
        try {
            onMain {
                a.calls.dial(a.room, false)
                a.confirm()
            }
            waitFor("two rings") { b.view?.waiting == true && third.view?.waiting == true }
            onMain { b.confirm() }
            waitFor("first pair") { a.view?.peers?.singleOrNull()?.connected == true }
            onMain { third.confirm() }
            waitFor("three connected pairs") {
                participants.all { e ->
                    e.view?.peers?.let { it.size == 2 && it.all(CallParty::connected) } == true
                }
            }
            onMain { b.calls.hangup() }
            waitFor("remaining pair") {
                a.view?.peers?.singleOrNull()?.connected == true &&
                    third.view?.peers?.singleOrNull()?.connected == true
            }
        } finally {
            onMain {
                val all = participants.toList()
                participants.clear()
                all.forEach { it.calls.foreground(false) }
            }
        }
    }

    @Test fun directAndConsent() = connect(false)

    @Test fun groupAndRevocation() = connect(true)

    @Test
    fun audioControlsWorkWhileTurnLoads() =
        whileTurnLoads(false) { calls, load ->
            onMain {
                calls.mute()
                calls.speaker()
            }
            load()
            assertFalse("Muted mic is live", calls.engine!!.micOn)
            assertTrue(calls.state.value!!.muted && calls.state.value!!.speaker)
            onMain { calls.mute() }
            assertTrue(calls.engine!!.micOn)
            assertFalse(calls.state.value!!.muted)
        }

    @Test
    fun videoControlsWorkWhileTurnLoads() =
        whileTurnLoads(true) { calls, load ->
            assertTrue(calls.state.value!!.camera && calls.state.value!!.speaker)
            onMain {
                calls.mute()
                calls.camera()
                calls.speaker()
            }
            load()
            assertFalse("Muted mic is live", calls.engine!!.micOn)
            assertFalse("Disabled camera is live", calls.engine!!.cameraOn)
            val view = calls.state.value!!
            assertTrue(view.muted && !view.camera && !view.speaker)
        }

    @Test
    fun lockAndCloseDoNotWaitForTurn() =
        whileTurnLoads(false) { calls, _ ->
            val done = CountDownLatch(1)
            main.post {
                calls.foreground(false)
                calls.forgetTurn()
                calls.close()
                calls.forgetTurn() // too late, but harmless
                done.countDown()
            }
            assertTrue("The main thread waits for TURN", done.await(2, TimeUnit.SECONDS))
            assertNull(calls.state.value)
        }

    /** Confirms a call and holds the TURN request until the test calls load. */
    private fun whileTurnLoads(video: Boolean, check: (CallController, () -> Unit) -> Unit) {
        grantCapturePermission(Manifest.permission.RECORD_AUDIO)
        if (video) grantCapturePermission(Manifest.permission.CAMERA)
        val room = prepare(false).first.room
        val gate = CountDownLatch(1)
        val turn =
            TurnClient(
                "",
                clock = {
                    gate.await()
                    now()
                },
            )
        val calls =
            CallController(ctx, { _, _ -> }, { issues.add(it.format(ctx)) }, turn = turn) {
                emptyList()
            }
        try {
            onMain {
                calls.dial(room, video)
                calls.accept(calls.state.value!!.cid)
            }
            assertFalse(calls.state.value!!.waiting)
            assertNull(calls.engine)
            check(calls) {
                gate.countDown()
                waitFor("media did not start") { calls.engine != null }
                // The engine is assigned before it starts. Let that main thread task finish.
                onMain {}
            }
            assertTrue(issues.toString(), issues.isEmpty())
        } finally {
            gate.countDown()
            onMain { calls.foreground(false) }
        }
    }

    private fun connect(group: Boolean) {
        grantCapturePermission(Manifest.permission.RECORD_AUDIO)
        val (a, b) = prepare(group)
        try {
            onMain {
                a.calls.dial(a.room, false)
                a.calls.accept("stale")
            }
            assertTrue(a.view!!.waiting)
            assertEquals(0, media.get())
            onMain { a.confirm() }
            waitFor("missing encrypted call") { b.view != null }
            assertTrue(b.view!!.waiting && b.view!!.tor && b.view!!.incoming)
            assertEquals("Inbound SDP must not start WebRTC", 1, media.get())
            assertTrue(b.a.chats.single().history().isEmpty())
            onMain { b.confirm() }
            waitFor("missing DTLS pair") {
                a.view?.peers?.singleOrNull()?.connected == true &&
                    b.view?.peers?.singleOrNull()?.connected == true
            }
            assertEquals(2, media.get())
            onMain { a.calls.mute() }
            assertTrue(a.view!!.muted)
            if (group) {
                onMain {
                    a.a.removeMember(a.chat, Mls.self(b.chat.o("state")).s("person"))
                    a.calls.refresh(a.a.project().chats)
                }
                assertNull(a.view)
            } else {
                onMain { b.calls.foreground(false) }
                waitFor("peer did not hang up") { a.view == null && b.view == null }
                val old = b.ring!!.copy()
                old.o("data").put("ts", now() - 120000)
                onMain {
                    b.calls.foreground(true)
                    b.calls.incoming(b.room, old)
                }
                assertNull(b.view)
            }
        } finally {
            onMain {
                participants.clear()
                a.calls.foreground(false)
                b.calls.foreground(false)
            }
        }
    }
}
