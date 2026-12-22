package org.echolinux.android

import com.google.crypto.tink.HybridEncrypt
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.hybrid.HpkeParameters
import com.google.crypto.tink.hybrid.HybridConfig2026
import java.security.SecureRandom

internal const val LEASE_SECONDS = 14L * 86400
internal const val WATCH_CONTEXT = "echo/push/v1/lease"
internal const val DELIVERY_CONTEXT = "echo/push/v1/delivery"
internal const val CONTROL_PREFIX = "echo-push:1:"

internal object PushPlan {
    private val url =
        Regex("""https://fcm\.googleapis\.com/(fcm/send|wp)/[A-Za-z0-9._:=-]{1,1024}""")
    private val config by lazy { HybridConfig2026.get() }
    val parameters: HpkeParameters by lazy {
        HpkeParameters.builder()
            .setKemId(HpkeParameters.KemId.DHKEM_X25519_HKDF_SHA256)
            .setKdfId(HpkeParameters.KdfId.HKDF_SHA256)
            .setAeadId(HpkeParameters.AeadId.AES_256_GCM)
            .setVariant(HpkeParameters.Variant.TINK)
            .build()
    }

    fun checkSubscription(sub: Obj) {
        require(url.matches(sub.s("endpoint")) && sub.s("auth").unUrl().size == 16)
        val key = sub.s("p256dh").unUrl()
        require(key.size == 65 && key.first().toInt() == 4)
    }

    private fun encryptor(node: Obj): HybridEncrypt {
        val raw = node.s("key").unUrl()
        require(raw.size in 64..1024 && node.s("id") == raw.sha().hex().take(32))
        val handle = TinkProtoKeysetFormat.parseKeysetWithoutSecret(raw, config)
        require(handle.size() == 1 && handle.primary.key.parameters == parameters)
        return handle.getPrimitive(config, HybridEncrypt::class.java)
    }

    private fun validate(node: Obj, gateway: Boolean) {
        val name = node.s("operator")
        require(name.isNotBlank() && name == name.clean(64))
        val expected =
            if (gateway) setOf("id", "operator", "key", "vapid") else setOf("id", "operator", "key")
        require(node.namesList().toSet() == expected)
        if (gateway) {
            val key = node.s("vapid").unUrl()
            require(key.size == 65 && key[0].toInt() == 4)
        }
        encryptor(node)
    }

    fun select(catalog: String): Obj {
        val list = parseObj(catalog, 65536)
        val watchers = list.a("watchers").objects()
        val gateways = list.a("gateways").objects()
        require(watchers.size in 1..64 && gateways.size in 1..64)
        val all = watchers + gateways
        require(all.map { it.s("id") }.distinct().size == all.size)
        watchers.forEach { validate(it, false) }
        gateways.forEach { validate(it, true) }
        val pairs = watchers.flatMap { w ->
            gateways
                .filter {
                    it.s("id") != w.s("id") &&
                        !w.s("operator").clean(64).equals(it.s("operator").clean(64), true)
                }
                .map { w to it }
        }
        require(pairs.isNotEmpty())
        val chosen = pairs[SecureRandom().nextInt(pairs.size)]
        return obj("watcher" to chosen.first, "gateway" to chosen.second)
    }

    private fun seal(node: Obj, data: Obj, context: String, size: Int): String {
        val plain = data.bytes()
        require(plain.size <= size)
        val padded = ByteArray(size) { 32 }
        plain.copyInto(padded)
        return encryptor(node).encrypt(padded, context.toByteArray()).url64()
    }

    fun grant(pair: Obj, sub: Obj, tag: String, owner: String, version: Long): Obj {
        require(tag.isHex(32) && owner.unUrl().size == 32)
        checkSubscription(sub)
        val gateway = pair.o("gateway")
        val expiry = now() / 1000 + LEASE_SECONDS
        val hidden =
            obj(
                "endpoint" to sub.s("endpoint"),
                "auth" to sub.s("auth"),
                "p256dh" to sub.s("p256dh"),
                "expires" to expiry,
                "gateway" to gateway.s("id"),
            )
        val box = seal(gateway, hidden, DELIVERY_CONTEXT, 1536)
        return obj(
            "op" to "set",
            "revision" to version,
            "owner" to owner,
            "tag" to tag,
            "expires" to expiry,
            "gateway" to gateway.s("id"),
            "box" to box,
        )
    }

    fun envelope(watcher: Obj, command: Obj): Obj {
        val sealed = seal(watcher, command, WATCH_CONTEXT, 3072)
        return Wire.packet(watcher.s("id"), CONTROL_PREFIX + sealed, LEASE_SECONDS.toInt())
    }
}

// Delays between attempts, including time spent away from the app.
// Explicit opt-out and errors requiring user action never schedule work.
internal fun shouldRefreshPush(
    state: String,
    attempts: Int,
    elapsed: Long,
    consent: Boolean,
): Boolean {
    if (!consent || elapsed < 0) return false
    val after =
        when (state) {
            "ready" -> 86400000L
            "error" ->
                when (attempts) {
                    0 -> 60000L
                    1 -> 300000L
                    2 -> 1800000L
                    else -> 86400000L
                }
            else -> return false
        }
    return elapsed >= after
}

internal fun Account.pushQueue() =
    data
        .optJSONArray("pushEvents")
        ?.objects()
        .orEmpty()
        .filter { it.optLong("expires") > now() / 1000 }
        .map { it.o("event") }

internal fun Account.ackPush(id: String): Boolean {
    val q = data.optJSONArray("pushEvents") ?: return false
    val n = q.objects().indexOfFirst { it.o("event").s("id") == id }
    if (n < 0) return false
    q.remove(n)
    return true
}

internal fun Account.removePush() {
    data.remove("push")
    chats.forEach { it.remove("notify") }
}

// One revocation capability per lease, never shared between chats. A rotated
// subscription or changed operator triggers a fresh sealed envelope.
internal fun Account.syncPush(sub: Obj?, consent: Boolean = true): Boolean {
    val revoked = !consent && data.has("push")
    if (revoked) removePush()
    val pair = data.optJSONObject("push")
    if (pair == null && !data.has("leases") && !data.has("pushEvents")) return revoked
    val leases = data.optJSONObject("leases") ?: obj().also { data.put("leases", it) }
    val q = data.optJSONArray("pushEvents") ?: arr().also { data.put("pushEvents", it) }
    var changed = revoked
    val time = now() / 1000
    for (i in q.length() - 1 downTo 0) if (q.getJSONObject(i).getLong("expires") <= time) {
        q.remove(i)
        changed = true
    }
    fun request(watcher: Obj, command: Obj) {
        val owner = command.s("owner")
        for (i in q.length() - 1 downTo 0) if (q.getJSONObject(i).s("owner") == owner) q.remove(i)
        q.put(
            obj(
                "owner" to owner,
                "expires" to command.getLong("expires"),
                "event" to PushPlan.envelope(watcher, command),
            )
        )
        changed = true
    }
    val selected =
        chats.filter { it.optBoolean("notify") && it.has("state") }.associateBy { it.s("id") }
    for (cid in leases.namesList()) {
        val lease = leases.o(cid)
        if (
            pair != null &&
                cid in selected &&
                lease.s("gateway") == pair.o("gateway").s("id") &&
                lease.o("watcher").s("id") == pair.o("watcher").s("id")
        )
            continue
        request(
            lease.o("watcher"),
            obj(
                "op" to "drop",
                "owner" to lease.s("owner"),
                "revision" to maxOf(now(), lease.getLong("revision") + 1),
                "expires" to time + LEASE_SECONDS,
            ),
        )
        leases.remove(cid)
    }
    if (pair != null && sub != null) {
        val w = pair.o("watcher")
        val fingerprint = (sub.s("endpoint") + "|" + sub.s("auth") + "|" + sub.s("p256dh")).shaHex()
        for ((cid, c) in selected) {
            val old = leases.optJSONObject(cid)
            if (
                old != null &&
                    old.s("sub") == fingerprint &&
                    old.s("tag") == c.s("tag") &&
                    old.getLong("expires") > time + 3 * 86400
            )
                continue
            val owner = old?.s("owner") ?: randomBytes(32).url64()
            val version = maxOf(now(), (old?.optLong("revision") ?: 0) + 1)
            val command = PushPlan.grant(pair, sub, c.s("tag"), owner, version)
            request(w, command)
            leases.put(
                cid,
                obj(
                    "owner" to owner,
                    "revision" to version,
                    "watcher" to w,
                    "gateway" to command.s("gateway"),
                    "tag" to c.s("tag"),
                    "sub" to fingerprint,
                    "expires" to command.getLong("expires"),
                ),
            )
        }
    }
    return changed
}
