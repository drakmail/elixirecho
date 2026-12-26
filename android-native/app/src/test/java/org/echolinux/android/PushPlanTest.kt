package org.echolinux.android

import com.google.crypto.tink.HybridDecrypt
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.hybrid.HybridConfig
import com.google.crypto.tink.hybrid.HybridConfig2026
import java.security.interfaces.ECPublicKey
import org.junit.Assert.*
import org.junit.Test

class PushPlanTest {
    private class Node(val operator: String, gateway: Boolean = false) {
        val config = HybridConfig2026.get()

        init {
            HybridConfig.register()
        }

        private val secret = KeysetHandle.generateNew(PushPlan.parameters, config)
        private val pub =
            TinkProtoKeysetFormat.serializeKeysetWithoutSecret(secret.publicKeysetHandle, config)
        val node =
            obj("operator" to operator, "key" to pub.url64(), "id" to pub.sha().hex().take(32))

        init {
            if (gateway) node.put("vapid", P256.raw(P256.generate().public as ECPublicKey).url64())
        }

        fun open(box: String, context: String, size: Int): Obj {
            val clear =
                secret
                    .getPrimitive(config, HybridDecrypt::class.java)
                    .decrypt(box.unUrl(), context.toByteArray())
            assertEquals(size, clear.size)
            return Obj(clear.decodeToString())
        }

        fun command(event: Obj): Obj {
            assertEquals(node.s("id"), Wire.destination(event))
            return open(event.s("content").removePrefix(CONTROL_PREFIX), WATCH_CONTEXT, 3072)
        }
    }

    private fun pair(w: Node, g: Node) =
        PushPlan.select(obj("watchers" to arr(w.node), "gateways" to arr(g.node)).toString())

    private val sub =
        obj(
            "endpoint" to "https://fcm.googleapis.com/wp/fake",
            "auth" to randomBytes(16).url64(),
            "p256dh" to P256.raw(P256.generate().public as ECPublicKey).url64(),
        )

    @Test
    fun rejectSharedOperatorAndUnexpectedSubscription() {
        assertThrows(IllegalArgumentException::class.java) {
            pair(Node("Alpha"), Node("alpha", true))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PushPlan.checkSubscription(
                sub.copy().put("endpoint", "https://fcm.googleapis.com@other.invalid/wp/a")
            )
        }
        val modified = Node("Alpha")
        modified.node.put("id", "0".repeat(32))
        assertTrue(runCatching { pair(modified, Node("Beta", true)) }.isFailure)
    }

    /** The operator's tools must accept the same names, see test_push.py. */
    @Test
    fun operatorNameMustBeClean() {
        val watcher = Node("Alpha")
        val gateway = Node("Beta", true)
        fun select(name: String) {
            gateway.node.put("operator", name)
            assertEquals(name, pair(watcher, gateway).o("gateway").s("operator"))
        }
        val b63 = "b".repeat(63)
        val good =
            listOf("B", "Оператор 1", "a\u00adb", b63 + "b", "👋".repeat(32), b63.drop(1) + "👋")
        val bad =
            listOf("", " ", "\u3000", " B", "B ", "\u00a0B", "B\u2003") +
                listOf("a\nb", "a\tb", "B\u0000", "a\u007fb", "a\u0085b") +
                listOf("a\u200bb", "\u200eB", "a\u202eb", "B\u2060", "\ufeffB", "\u061cB") +
                listOf("\u200b", b63 + "bb", "👋".repeat(33), b63 + "👋", b63 + "\ud83d")
        good.forEach(::select)
        for (name in bad) assertThrows(name, IllegalArgumentException::class.java) { select(name) }
    }

    @Test
    fun retryRegistrationRequiresConsentAndBacksOffAfterErrors() {
        for ((attempt, delay) in listOf(60000L, 300000L, 1800000L, 86400000L).withIndex()) {
            assertFalse(shouldRefreshPush("error", attempt, delay - 1, true))
            assertTrue(shouldRefreshPush("error", attempt, delay, true))
            assertFalse(shouldRefreshPush("error", attempt, delay, false))
            assertFalse(shouldRefreshPush("pending", attempt, delay, true))
            assertFalse(shouldRefreshPush("manual", attempt, delay, true))
        }
        assertFalse(shouldRefreshPush("ready", 0, 1800000L, true))
        assertTrue(shouldRefreshPush("ready", 0, 86400000L, true))
        assertFalse(shouldRefreshPush("ready", 0, 86400000L, false))
    }

    /** The Watcher answers with a code that only the owner of the envelope receives. */
    private fun code(command: Obj) =
        (command.s("box").toByteArray().sha().copyOf(6) + randomBytes(16)).url64()

    private fun Account.next(w: Node, sub: Obj?, time: Long, codes: List<String> = emptyList()): Obj {
        assertTrue(syncPush(sub, codes = codes, time = time))
        val event = pushQueue().single()
        assertTrue(ackPush(event.s("id")))
        data.remove("pushNext")
        return w.command(event)
    }

    private fun Account.lease() = data.o("leases").let { it.o(it.namesList().first()) }

    private fun Account.connect(w: Node, sub: Obj, time: Long): Obj {
        val ask = next(w, sub, time)
        val confirmed = next(w, sub, time, listOf(code(ask)))
        assertTrue(confirmed.has("code"))
        return confirmed
    }

    private val day = 86400000L

    @Test
    fun locallyRevokedRegistrationCannotBeRestoredByStaleDatabase() {
        val watcher = Node("First")
        val gateway = Node("Second", true)
        val a = mobile()
        a.data.put("push", pair(watcher, gateway))
        a.newGroup("Чат")
        val original = a.connect(watcher, sub, now())
        assertEquals("set", original.s("op"))
        val stale = Account(a.persistent().copy())
        assertTrue(stale.syncPush(sub, consent = false))
        assertFalse(stale.data.has("push"))
        val revoke = watcher.command(stale.pushQueue().single())
        assertEquals("drop", revoke.s("op"))
        assertEquals(original.s("owner"), revoke.s("owner"))
        assertEquals(original.s("code"), revoke.s("code"))
        assertTrue(revoke.getLong("revision") > original.getLong("revision"))
        assertTrue(stale.ackPush(stale.pushQueue().single().s("id")))
        assertFalse(stale.syncPush(sub, consent = false))
        assertTrue(stale.pushQueue().isEmpty())
        assertFalse(stale.pushDue(sub, now() + day))
    }

    @Test
    fun confirmRenewAndRotate() {
        val w = Node("First")
        val g = Node("Third", true)
        val a = mobile("Яна")
        val c = a.newGroup("Чат")
        val start = now()
        assertFalse(a.syncPush(sub))
        a.data.put("push", pair(w, g))
        // Nobody has to choose chats, but one can be switched off.
        assertTrue(a.pushDue(sub))
        c.put("notify", false)
        assertFalse(a.pushDue(sub))
        assertFalse(a.syncPush(sub))
        c.remove("notify")
        assertEquals(1 to 0, a.pushWaiting())

        val ask = a.next(w, sub, start)
        assertFalse(ask.has("code"))
        assertEquals(c.s("tag"), ask.s("tag"))
        assertFalse(ask.has("endpoint"))
        assertEquals(32, ask.s("wake").unUrl().size)
        assertEquals(0, ask.getLong("expires") % 3600)
        assertTrue(ask.getLong("expires") * 1000 in (start + 12 * day - 3600000)..(start + 14 * day))
        val clear = g.open(ask.s("box"), DELIVERY_CONTEXT, 1536)
        assertEquals(sub.s("endpoint"), clear.s("endpoint"))
        assertFalse(clear.has("tag"))
        // Codes for other envelopes change nothing.
        val foreign = code(obj("box" to "another"))
        assertFalse(a.syncPush(sub, codes = listOf(foreign, "nonsense", ""), time = start))
        assertEquals(1 to 0, a.pushWaiting())

        val answer = code(ask)
        val confirmed = a.next(w, sub, start, listOf(answer))
        assertEquals(answer, confirmed.s("code"))
        for (k in listOf("owner", "tag", "expires", "gateway", "box"))
            assertEquals(ask.get(k), confirmed.get(k))
        assertTrue(confirmed.getLong("revision") > ask.getLong("revision"))
        assertEquals(0 to 0, a.pushWaiting())
        assertFalse(a.pushDue(sub, start + 8 * day - 1))
        assertTrue(a.pushDue(sub, start + 11 * day))
        assertEquals(1 to 0, a.pushWaiting(start + 14 * day))

        // The old address stays until the new one is confirmed.
        val newSub = sub.copy().put("endpoint", sub.s("endpoint") + "2")
        val restored = Account(a.persistent().copy())
        val again = restored.next(w, newSub, start)
        assertEquals(ask.s("owner"), again.s("owner"))
        assertNotEquals(ask.s("box"), again.s("box"))
        assertFalse(again.has("code"))
        assertEquals(confirmed.s("box"), restored.lease().o("live").s("box"))
        assertEquals(0 to 0, restored.pushWaiting())
        restored.next(w, newSub, start, listOf(code(again)))
        assertEquals(again.s("box"), restored.lease().o("live").s("box"))
        assertFalse(restored.lease().has("ask"))

        // A drop names the last confirmed lease. The same vector is in test_push.py.
        restored.close(restored.chats.single())
        val drop = restored.next(w, newSub, start)
        assertEquals("drop", drop.s("op"))
        assertEquals(
            listOf(again.s("tag"), again.s("gateway"), again.get("expires"), again.s("box"))
                .joinToString("|")
                .shaHex(),
            drop.s("lease"),
        )
        assertFalse(restored.data.o("leases").keys().hasNext())
    }

    @Test
    fun changedServersGetNewOwners() {
        val w = Node("First")
        val other = Node("Second")
        val g = Node("Third", true)
        val a = mobile()
        a.newGroup("Чат")
        a.data.put("push", pair(w, g))
        val first = a.connect(w, sub, now())
        a.data.put("push", pair(other, g))
        val cancel = a.next(w, sub, now())
        assertEquals("drop", cancel.s("op"))
        assertEquals(first.s("owner"), cancel.s("owner"))
        val moved = a.next(other, sub, now())
        assertEquals("set", moved.s("op"))
        assertNotEquals(first.s("owner"), moved.s("owner"))
        // The Watcher keeps nothing about an unconfirmed lease, so just forget it.
        val newGateway = Node("Fourth", true)
        a.data.put("push", pair(other, newGateway))
        val last = a.next(other, sub, now())
        assertEquals("set", last.s("op"))
        assertEquals(newGateway.node.s("id"), last.s("gateway"))
        assertNotEquals(moved.s("owner"), last.s("owner"))
    }

    @Test
    fun unansweredRequestsBackOffWithTheSameEnvelope() {
        val w = Node("First")
        val a = mobile()
        a.newGroup("Чат")
        a.data.put("push", pair(w, Node("Second", true)))
        val start = now()
        var time = start
        val first = a.next(w, sub, time)
        val pauses =
            List(6) {
                val before = time
                while (!a.pushDue(sub, time)) time += 60000
                val again = a.next(w, sub, time)
                assertEquals(first.s("box"), again.s("box"))
                (time - before) / 60000
            }
        assertEquals(pauses.take(4).sorted(), pauses.take(4))
        assertTrue(pauses.first() in 2..3 && pauses.last() in 120..151)
        assertEquals(1 to 1, a.pushWaiting())
        // A late code still works. An envelope that ends soon is replaced.
        assertTrue(Account(a.data.copy()).next(w, sub, time, listOf(code(first))).has("code"))
        assertNotEquals(first.s("box"), a.next(w, sub, start + 12 * day).s("box"))
    }

    @Test
    fun requestsOfOnePhoneAreSpreadInTime() {
        val w = Node("First")
        val a = mobile()
        a.data.put("push", pair(w, Node("Second", true)))
        repeat(3) { a.newGroup("Чат $it") }
        assertTrue(a.syncPush(sub))
        // Nothing else goes out until a relay has accepted the first one.
        assertFalse(a.syncPush(sub, time = now() + 60000))
        assertEquals(1, a.pushQueue().size)
        assertTrue(a.ackPush(a.pushQueue().single().s("id")))
        val pause = a.data.getLong("pushNext") - now()
        assertTrue(pause in 2000..12000)
        assertFalse(a.pushDue(sub))
        assertFalse(a.syncPush(sub))
        assertTrue(a.pushDue(sub, now() + pause + 1))
        // A clock that was moved back cannot stop everything.
        assertTrue(a.pushDue(sub, now() - day))
        // Owners, addresses and secrets of the chats have nothing in common.
        val found = mutableListOf(a.lease().s("owner"))
        repeat(2) { a.data.remove("pushNext"); found += a.next(w, sub, now()).s("owner") }
        assertEquals(3, found.distinct().size)
        assertEquals(3 to 0, a.pushWaiting())
    }

    @Test
    fun watcherLearnsTheSecretOfTheChatAndForgetsOldOnes() {
        val w = Node("First")
        val a = mobile()
        val c = a.newGroup("Чат")
        a.data.put("push", pair(w, Node("Second", true)))
        val start = now()
        val private = a.connect(w, sub, start).s("wake")
        assertFalse(a.pushDue(sub, start + 700000))
        a.send(c, "Привет")
        val key = c.o("wake").s("k")
        assertNotEquals(private, key)
        // The first change goes out at once.
        val update = a.next(w, sub, start)
        assertEquals(key, update.s("wake"))
        assertTrue(update.has("code"))
        assertFalse(a.pushDue(sub, start + 700000))
        // A member who keeps changing the secret cannot make the phone talk all the time.
        c.put("wake", obj("v" to 1, "from" to 5))
        assertFalse(a.pushDue(sub, start + 60000))
        val hidden = a.next(w, sub, start + 120000).s("wake")
        assertFalse(hidden in listOf(private, key))
        assertFalse(a.pushDue(sub, start + 700000))
    }

    @Test
    fun watcherLearnsAboutJunkAndItsEnd() {
        val w = Node("First")
        val a = mobile()
        val c = a.newGroup("Чат")
        a.data.put("push", pair(w, Node("Second", true)))
        val start = now()
        assertEquals(120, a.connect(w, sub, start).getInt("pace"))
        c.put("noisy", start)
        val slower = a.next(w, sub, start)
        assertEquals(3600, slower.getInt("pace")) // nobody else is in the chat
        assertTrue(slower.has("code"))
        assertFalse(a.pushDue(sub, start + day))
        assertEquals(120, a.next(w, sub, start + 3 * day).getInt("pace"))
    }

    @Test
    fun staysConnectedOnlyWhileAnAnswerCanCome() {
        val w = Node("First")
        val a = mobile()
        a.data.put("push", pair(w, Node("Second", true)))
        val start = now()
        assertFalse(a.pushBusy(sub, start))
        val c = a.newGroup("Чат")
        assertTrue(a.pushBusy(sub, start))
        assertEquals(PushState.WAITING, a.pushState(c.s("id"), start))
        var time = start
        val first = a.next(w, sub, time)
        assertTrue(a.pushBusy(sub, time + 80000))
        // It asks once more in this time and then gives up until the next visit.
        while (!a.pushDue(sub, time)) time += 10000
        assertTrue(time - start < 160000)
        a.next(w, sub, time)
        assertTrue(a.pushBusy(sub, time + 80000))
        assertFalse(a.pushBusy(sub, time + 100000))
        while (!a.pushDue(sub, time)) time += 60000
        a.next(w, sub, time)
        assertEquals(PushState.SILENT, a.pushState(c.s("id"), time))
        a.next(w, sub, time, listOf(code(first)))
        assertEquals(PushState.READY, a.pushState(c.s("id"), time))
        assertFalse(a.pushBusy(sub, time))
        c.put("notify", false)
        assertTrue(a.pushBusy(sub, time))
        a.next(w, sub, time)
        assertFalse(a.pushBusy(sub, time))
    }

    @Test
    fun registrationGateSerializesUnregisterAndDeferredRegister() {
        var time = 1000L
        val gate = PushRegistrationGate { time }

        // Defer register while unregister is in flight, then launch on matching onUnregistered.
        gate.beginUnregister("old-1")
        val gen1 = gate.deferIfUnregistering("vapid-a", 0)
        assertNotNull(gen1)
        assertEquals("vapid-a" to 0, gate.pendingRegister)
        assertNull(gate.onUnregistered("other"))
        assertEquals("vapid-a" to 0, gate.onUnregistered("old-1"))
        assertNull(gate.pendingRegister)
        assertNull(gate.unregistering)
        // Fallback timer after onUnregistered is a no-op.
        assertNull(gate.onFallbackTimeout(gen1!!))

        // Fallback timer launches deferred registration if onUnregistered never arrives.
        time = 2000L
        gate.beginUnregister("old-2")
        val gen2 = gate.deferIfUnregistering("vapid-b", 1)
        assertNotNull(gen2)
        val gen3 = gate.deferIfUnregistering("vapid-c", 2)
        assertNotNull(gen3)
        // Stale timer is ignored.
        assertNull(gate.onFallbackTimeout(gen2!!))
        assertEquals("vapid-c" to 2, gate.onFallbackTimeout(gen3!!))
        assertNull(gate.pendingRegister)
        assertNull(gate.unregistering)

        // Explicit unregister clears pending deferred registration.
        time = 3000L
        gate.beginUnregister("old-3")
        val gen4 = gate.deferIfUnregistering("vapid-d", 0)
        assertNotNull(gen4)
        gate.beginUnregister(null)
        assertNull(gate.pendingRegister)
        assertNull(gate.onFallbackTimeout(gen4!!))

        // After 5000ms elapses, register proceeds immediately without deferring.
        time = 4000L
        gate.beginUnregister("old-4")
        time = 9000L
        assertNull(gate.deferIfUnregistering("vapid-e", 0))
        assertNull(gate.unregistering)
        assertNull(gate.pendingRegister)
    }
}
