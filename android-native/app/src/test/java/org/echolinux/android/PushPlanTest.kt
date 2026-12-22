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

    @Test
    fun locallyRevokedRegistrationCannotBeRestoredByStaleDatabase() {
        val watcher = Node("First")
        val gateway = Node("Second", true)
        val a = mobile()
        a.data.put("push", pair(watcher, gateway))
        a.newGroup("Чат").put("notify", true)
        assertTrue(a.syncPush(sub))
        val original = watcher.command(a.pushQueue().single())
        assertEquals("set", original.s("op"))
        val stale = Account(a.persistent().copy())
        assertTrue(stale.syncPush(sub, consent = false))
        assertFalse(stale.data.has("push"))
        assertFalse(stale.chats.single().has("notify"))
        val revoke = watcher.command(stale.pushQueue().single())
        assertEquals("drop", revoke.s("op"))
        assertEquals(original.s("owner"), revoke.s("owner"))
        assertTrue(stale.ackPush(stale.pushQueue().single().s("id")))
        assertFalse(stale.syncPush(sub, consent = false))
        assertTrue(stale.pushQueue().isEmpty())
    }

    @Test
    fun renewAndRotateWithoutKeepingAnyOldGrantsQueued() {
        val w = Node("First")
        val other = Node("Second")
        val g = Node("Third", true)
        val a = mobile("Яна")
        val c = a.newGroup("Чат")
        a.data.put("push", pair(w, g))
        assertFalse(a.syncPush(sub))
        c.put("notify", true)
        assertTrue(a.syncPush(sub))
        val initial = a.pushQueue().single()
        assertFalse(a.syncPush(sub))
        val lease = w.command(initial)
        assertEquals(c.s("tag"), lease.s("tag"))
        assertFalse(lease.has("endpoint"))
        val clear = g.open(lease.s("box"), DELIVERY_CONTEXT, 1536)
        assertEquals(sub.s("endpoint"), clear.s("endpoint"))
        assertFalse(clear.has("tag"))
        val newSub = sub.copy().put("endpoint", sub.s("endpoint") + "2")
        val restored = Account(a.persistent().copy())
        assertTrue(restored.syncPush(newSub))
        val next = w.command(restored.pushQueue().single())
        assertEquals(lease.s("owner"), next.s("owner"))
        assertTrue(next.getLong("revision") > lease.getLong("revision"))
        assertNotEquals(lease.s("box"), next.s("box"))
        restored.data.put("push", pair(other, g))
        assertTrue(restored.syncPush(newSub))
        val (drop, grant) = restored.pushQueue()
        val cancel = w.command(drop)
        assertEquals("drop", cancel.s("op"))
        assertEquals(lease.s("owner"), cancel.s("owner"))
        val moved = other.command(grant)
        assertEquals("set", moved.s("op"))
        assertNotEquals(lease.s("owner"), moved.s("owner"))
        restored.pushQueue().forEach { assertTrue(restored.ackPush(it.s("id"))) }
        val newGateway = Node("Fourth", true)
        restored.data.put("push", pair(other, newGateway))
        assertTrue(restored.syncPush(null))
        assertEquals("drop", other.command(restored.pushQueue().single()).s("op"))
        assertTrue(restored.syncPush(newSub))
        val last = other.command(restored.pushQueue().last())
        assertEquals(newGateway.node.s("id"), last.s("gateway"))
        restored.close(restored.chats.single())
        assertTrue(restored.syncPush(newSub))
        assertTrue(restored.pushQueue().all { other.command(it).s("op") == "drop" })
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
