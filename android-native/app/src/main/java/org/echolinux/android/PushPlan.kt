package org.echolinux.android

import com.google.crypto.tink.HybridEncrypt
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.hybrid.HpkeParameters
import com.google.crypto.tink.hybrid.HybridConfig2026
import java.security.SecureRandom

internal const val LEASE_SECONDS = 14L * 86400
internal const val WATCH_CONTEXT = "echo/push/v2/lease"
internal const val DELIVERY_CONTEXT = "echo/push/v2/delivery"
internal const val CONTROL_PREFIX = "echo-push:2:"
internal const val CATALOG_LIMIT = 65536

// The Watcher must not see that several requests come from one phone. They go
// out one at a time, with a random pause after each.
private const val PAUSE_MIN = 3000L
private const val PAUSE_MAX = 12000L
private const val MINUTE = 60000L
private const val HOUR = 60 * MINUTE
private const val DAY = 24 * HOUR
private const val MOVE = 6 * HOUR
private const val CHANGE = 2 * MINUTE // the Watcher accepts ten in ten minutes
private const val RENEW_MIN = 8 * DAY
private const val RENEW_MAX = 11 * DAY
// Pauses for a chat that has no subscription yet.
private val FIRST_RETRIES = listOf(2 * MINUTE, 10 * MINUTE, 30 * MINUTE, 2 * HOUR)
internal const val PUSH_SILENT = 3 // requests without an answer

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

    /** A catalog with a single mistake is rejected as a whole. Only the signed list may be [empty]. */
    fun parse(catalog: String, empty: Boolean = false): Servers {
        val list = parseObj(catalog, CATALOG_LIMIT)
        val watchers = list.a("watchers").objects()
        val gateways = list.a("gateways").objects()
        val servers = Servers(watchers, gateways)
        if (empty && watchers.isEmpty() && gateways.isEmpty()) return servers
        require(watchers.size in 1..64 && gateways.size in 1..64)
        val all = watchers + gateways
        require(all.map { it.s("id") }.distinct().size == all.size)
        watchers.forEach { validate(it, false) }
        gateways.forEach { validate(it, true) }
        require(!servers.isEmpty)
        return servers
    }

    fun select(catalog: String): Obj = parse(catalog).select()

    private fun seal(node: Obj, data: Obj, context: String, size: Int): String {
        val plain = data.bytes()
        require(plain.size <= size)
        val padded = ByteArray(size) { 32 }
        plain.copyInto(padded)
        return encryptor(node).encrypt(padded, context.toByteArray()).url64()
    }

    /** An address for the Gateway, valid for a random time. Only the Gateway can read it. */
    fun grant(gateway: Obj, sub: Obj, tag: String, time: Long): Obj {
        require(tag.isHex(32))
        checkSubscription(sub)
        val expiry = spread(time + 12 * DAY, time + 14 * DAY) / HOUR * 3600
        val hidden =
            obj(
                "endpoint" to sub.s("endpoint"),
                "auth" to sub.s("auth"),
                "p256dh" to sub.s("p256dh"),
                "expires" to expiry,
                "gateway" to gateway.s("id"),
            )
        return obj(
            "tag" to tag,
            "expires" to expiry,
            "gateway" to gateway.s("id"),
            "box" to seal(gateway, hidden, DELIVERY_CONTEXT, 1536),
        )
    }

    fun envelope(watcher: Obj, command: Obj): Obj {
        val sealed = seal(watcher, command, WATCH_CONTEXT, 3072)
        return Wire.packet(watcher.s("id"), CONTROL_PREFIX + sealed, LEASE_SECONDS.toInt())
    }
}

/** The servers of a catalog. Those of one pair have different names of the operator. */
internal class Servers(private val watchers: List<Obj>, private val gateways: List<Obj>) {
    private val pairs = watchers.flatMap { w ->
        gateways
            .filter {
                it.s("id") != w.s("id") &&
                    !w.s("operator").clean(64).equals(it.s("operator").clean(64), true)
            }
            .map { w to it }
    }

    val isEmpty
        get() = pairs.isEmpty()

    private fun List<Pair<Obj, Obj>>.any(): Obj {
        val chosen = this[SecureRandom().nextInt(size)]
        return obj("watcher" to chosen.first, "gateway" to chosen.second)
    }

    /**
     * The pairs that are not among the silent ones. Nobody knows which of two servers was silent,
     * so the best pairs share no server with them.
     */
    private fun others(failed: List<Pair<String, String>>): List<Pair<Obj, Obj>> {
        val left = pairs.filter { (w, g) -> (w.s("id") to g.s("id")) !in failed }
        fun doubts(pair: Pair<Obj, Obj>) =
            failed.count { (w, g) -> w == pair.first.s("id") || g == pair.second.s("id") }
        val least = left.minOfOrNull(::doubts)
        return left.filter { doubts(it) == least }
    }

    fun select(failed: List<Pair<String, String>> = emptyList()): Obj {
        require(pairs.isNotEmpty())
        return others(failed).ifEmpty { pairs }.any()
    }

    private fun same(a: Obj, b: Obj) = listOf("id", "key", "vapid").all { a.s(it) == b.s(it) }

    /** The same two servers as they are listed here. Only the names can differ. */
    fun find(pair: Obj): Obj? =
        pairs
            .firstOrNull { same(it.first, pair.o("watcher")) && same(it.second, pair.o("gateway")) }
            ?.let { listOf(it).any() }

    /**
     * Another pair, or null if all of them have [failed]. If nothing speaks against a server that is
     * still listed, it stays, first of all the Gateway.
     */
    fun replace(pair: Obj, failed: List<Pair<String, String>> = emptyList()): Obj? {
        val others = others(failed)
        val gateway = others.filter { same(it.second, pair.o("gateway")) }
        val watcher = others.filter { same(it.first, pair.o("watcher")) }
        return listOf(gateway, watcher, others).firstOrNull { it.isNotEmpty() }?.any()
    }

    /** Whether both servers are here, by their numbers alone. */
    fun knows(pair: Obj) =
        watchers.any { it.s("id") == pair.o("watcher").s("id") } &&
            gateways.any { it.s("id") == pair.o("gateway").s("id") }

    /**
     * What becomes of a pair from an earlier list. It stays while both servers are listed. If not, it
     * gets a random time to leave, so that the phones do not move all at once. Then comes another
     * pair, if possible not one of the [failed], or null if there is none.
     */
    fun review(pair: Obj, time: Long, failed: List<Pair<String, String>> = emptyList()): Obj? {
        val listed = find(pair)
        if (listed != null) {
            val named = listOf("watcher", "gateway").all {
                listed.o(it).s("operator") == pair.o(it).s("operator")
            }
            return if (named && !pair.has("leave")) pair else listed.put("ours", true)
        }
        // A clock that was moved back must not put this off for long.
        if (!pair.has("leave") || pair.getLong("leave") - time > MOVE)
            return pair.without().put("leave", spread(time, time + MOVE))
        if (time < pair.getLong("leave")) return pair
        return (replace(pair, failed) ?: replace(pair))?.put("ours", true)
    }

    /** The only spelling that a signed list may have, the same as in services/catalog.py. */
    fun canonical(): String {
        fun quoted(text: String) = '"' + text.replace("\\", "\\\\").replace("\"", "\\\"") + '"'
        fun list(nodes: List<Obj>, vararg fields: String) =
            nodes.joinToString(",", "[", "]") { node ->
                fields.joinToString(",", "{", "}") { quoted(it) + ":" + quoted(node.s(it)) }
            }
        return "{\"watchers\":" +
            list(watchers, "operator", "id", "key") +
            ",\"gateways\":" +
            list(gateways, "operator", "id", "key", "vapid") +
            "}"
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

private fun Account.pushItems() =
    data.optJSONArray("pushEvents")?.objects().orEmpty().filter {
        it.optLong("expires") > now() / 1000
    }

internal fun Account.pushQueue() = pushItems().map { it.o("event") }

/** A relay has accepted the event. */
internal fun Account.ackPush(id: String, time: Long = now()): Boolean {
    val q = data.optJSONArray("pushEvents") ?: return false
    val n = q.objects().indexOfFirst { it.o("event").s("id") == id }
    if (n < 0) return false
    val item = q.getJSONObject(n)
    q.remove(n)
    val leases = data.optJSONObject("leases")
    if (leases != null && item.optBoolean("ask"))
        leases.namesList().map(leases::o).find { it.s("owner") == item.s("owner") }?.let {
            pushSent(it, time)
        }
    data.put("pushNext", time + spread(PAUSE_MIN, PAUSE_MAX))
    return true
}

/** Every chat notifies unless the user has switched it off. */
internal fun Obj.notifies() = has("state") && !has("left") && optBoolean("notify", true)

private val spreading = SecureRandom()

internal fun spread(from: Long, to: Long) = from + ((to - from) * spreading.nextDouble()).toLong()

private fun Obj.fingerprint() =
    (s("endpoint") + "|" + s("auth") + "|" + s("p256dh")).shaHex()

// The Watcher sends a code through Google, so that nobody can subscribe the
// phone of someone else. The start of the code names the envelope.
private fun Obj.expects(code: String): Boolean {
    val raw = runCatching { code.unUrl() }.getOrNull() ?: return false
    return raw.size == 22 && raw.copyOf(6).contentEquals(s("box").toByteArray().sha().copyOf(6))
}

private fun Obj.leaseId() =
    (s("tag") + "|" + s("gateway") + "|" + getLong("expires") + "|" + s("box")).shaHex()

internal fun Account.notified(): Map<String, Obj> =
    if (!data.has("push")) emptyMap()
    else chats.filter { it.notifies() }.associateBy { it.s("id") }

private enum class PushTask {
    DROP,
    CONFIRM,
    ASK,
    CHANGE,
    CHECK, // renew early to see whether the servers answer
}

// A lease has "live", the address that the Watcher has accepted, and "ask", a
// newer address that waits for its code. Until then the old one keeps working.
private fun Account.pushTasks(
    sub: Obj?,
    time: Long,
    phone: Phone = Phone.UNSURE,
): List<Pair<String, PushTask>> {
    val leases = data.optJSONObject("leases") ?: obj()
    val chosen = notified()
    val pair = data.optJSONObject("push")
    val fingerprint = sub?.fingerprint()
    val (kept, drops) =
        leases.namesList().partition { it in chosen && leases.o(it).isFor(pair) }
    val checks =
        if (sub == null || phone != Phone.READY) emptyList()
        else checks(kept.filter { leases.o(it).works(chosen.getValue(it), fingerprint, time) }, time)
    return drops.map { it to PushTask.DROP } +
        chosen
            .filterKeys { it !in drops }
            .mapNotNull { (cid, c) ->
                pushTask(c, leases.optJSONObject(cid), fingerprint, time)?.let { cid to it }
            } +
        checks.map { it to PushTask.CHECK }
}

private fun Obj.fits(c: Obj, sub: String?) =
    s("tag") == c.s("tag") && (sub == null || s("sub") == sub)

/** The Watcher has accepted this subscription, and it is too early to renew it. */
private fun Obj.works(c: Obj, sub: String?, time: Long): Boolean {
    val live = optJSONObject("live") ?: return false
    if (live.getLong("expires") <= time / 1000) return false
    // Further in the future it can be only after the clock has been moved back.
    return live.fits(c, sub) && live.getLong("renew") - time in 1..RENEW_MAX + DAY
}

private fun pushTask(c: Obj, lease: Obj?, sub: String?, time: Long): PushTask? {
    val live = lease?.optJSONObject("live")
    val ask = lease?.optJSONObject("ask")?.takeIf { it.fits(c, sub) }
    if (ask?.has("code") == true) return PushTask.CONFIRM
    val due =
        lease?.works(c, sub, time) != true &&
            (ask == null || !ahead(lease.optLong("next"), time, RETRIES.last()))
    if (sub != null && due) return PushTask.ASK
    if (live == null || time - lease.optLong("changed") in 0 until CHANGE) return null
    val key = c.optJSONObject("wake")?.s("k").orEmpty()
    val same = if (key.isEmpty()) lease.optBoolean("own") else lease.s("wake") == key
    return if (same && lease.optInt("pace") == c.pace(time)) null else PushTask.CHANGE
}

internal fun Account.pushDue(
    sub: Obj?,
    time: Long = now(),
    phone: Phone = Phone.UNSURE,
): Boolean =
    verdictDue(phone, time) ||
        (pushQueue().isEmpty() && !paused(time) && pushTasks(sub, time, phone).isNotEmpty())

private fun Account.paused(time: Long) = data.optLong("pushNext") - time in 1..PAUSE_MAX

/**
 * Whether it makes sense to stay connected until the subscriptions are complete. A check can wait:
 * the old subscription works, and an answer comes through Google without Echo.
 */
internal fun Account.pushBusy(sub: Obj?, time: Long = now()): Boolean {
    val leases = data.optJSONObject("leases") ?: obj()
    val chosen = notified()
    val fingerprint = sub?.fingerprint()
    fun works(cid: String) =
        chosen[cid]?.let { leases.optJSONObject(cid)?.works(it, fingerprint, time) } == true
    return pushItems().any { !it.optBoolean("early") } ||
        pushTasks(sub, time + CHANGE).any { (cid, task) ->
            task != PushTask.CONFIRM || !works(cid)
        } ||
        leases.namesList().any {
            val lease = leases.o(it)
            lease.has("ask") && !works(it) && time - lease.optLong("asked") in 0 until ANSWER
        }
}

internal enum class PushState {
    READY,
    WAITING,
    SILENT, // no answer from the servers, now or for a long time
}

internal fun Account.pushState(chat: String, time: Long = now()): PushState {
    val lease = data.optJSONObject("leases")?.optJSONObject(chat)
    val live = lease?.optJSONObject("live")
    return when {
        pushSilent() -> PushState.SILENT
        live != null && live.getLong("expires") > time / 1000 -> PushState.READY
        (lease?.optInt("tries") ?: 0) >= PUSH_SILENT -> PushState.SILENT
        else -> PushState.WAITING
    }
}

/** Chats without a working subscription, and how many of them get no answer. */
internal fun Account.pushWaiting(time: Long = now()): Pair<Int, Int> {
    val states = notified().keys.map { pushState(it, time) }
    return states.count { it != PushState.READY } to states.count { it == PushState.SILENT }
}

/** Make the next request to the Watcher. Each chat has its own secret owner token. */
internal fun Account.syncPush(
    sub: Obj?,
    consent: Boolean = true,
    codes: Collection<String> = emptyList(),
    time: Long = now(),
    phone: Phone = Phone.UNSURE,
): Boolean {
    var changed = !consent && data.has("push")
    if (changed) data.remove("push")
    if (!data.has("push") && !data.has("leases") && !data.has("pushEvents")) return changed
    val leases = data.optJSONObject("leases") ?: obj().also { data.put("leases", it) }
    val q = data.optJSONArray("pushEvents") ?: arr().also { data.put("pushEvents", it) }
    fun cancel(condition: (Obj) -> Boolean) {
        for (i in q.length() - 1 downTo 0) if (condition(q.getJSONObject(i))) {
            q.remove(i)
            changed = true
        }
    }
    // An event from the future has no use, but it would hold up all others.
    cancel { it.getLong("expires") - time / 1000 !in 1..LEASE_SECONDS + 600 }
    for (cid in leases.namesList()) {
        val lease = leases.o(cid)
        val ask = lease.optJSONObject("ask") ?: continue
        val code = codes.firstOrNull(ask::expects) ?: continue
        ask.put("code", code)
        lease.remove("sent")
        if (lease.isFor(data.optJSONObject("push"))) pushAnswered(lease.optLong("asked"))
        changed = true
    }
    if (countMisses(phone, time)) changed = true
    for ((cid, task) in pushTasks(sub, time)) {
        if (task != PushTask.DROP) continue
        val lease = leases.o(cid)
        cancel { it.s("owner") == lease.s("owner") && !it.optBoolean("drop") }
        // The Watcher keeps nothing about a request without a code.
        if (!lease.has("live")) {
            leases.remove(cid)
            changed = true
        }
    }
    val tasks = pushTasks(sub, time, phone)
    if (tasks.isEmpty() || q.length() > 0 || paused(time)) return changed
    val urgent = tasks.minOf { it.second }
    val (cid, task) = tasks.filter { it.second == urgent }.random()
    val lease =
        leases.optJSONObject(cid)
            ?: obj(
                    "owner" to randomBytes(32).url64(),
                    "watcher" to data.o("push").o("watcher"),
                    "gateway" to data.o("push").o("gateway").s("id"),
                )
                .also { leases.put(cid, it) }
    val chat = chatOrNull(cid)
    val early = chat != null && lease.works(chat, sub?.fingerprint(), time)
    val key = chat?.optJSONObject("wake")?.s("k").orEmpty()
    // Without a common secret use one of our own. The Watcher sees no difference.
    val wake =
        key.ifEmpty { if (lease.optBoolean("own")) lease.s("wake") else randomBytes(32).url64() }
    val revision = maxOf(now(), lease.optLong("revision") + 1)
    val command = obj("owner" to lease.s("owner"), "revision" to revision)
    fun set(grant: Obj) {
        command.put("op", "set").put("wake", wake).put("pace", chat?.pace(time) ?: PACE)
        for (k in listOf("tag", "expires", "gateway", "box", "code")) if (grant.has(k))
            command.put(k, grant.get(k))
    }
    lease.put("revision", revision)
    when (task) {
        PushTask.DROP -> {
            val live = lease.o("live")
            command
                .put("op", "drop")
                .put("expires", time / 1000 + LEASE_SECONDS)
                .put("lease", live.leaseId())
                .put("code", live.s("code"))
            leases.remove(cid)
        }
        PushTask.CONFIRM,
        PushTask.CHANGE -> {
            if (task == PushTask.CONFIRM) {
                val live = lease.o("ask")
                // The answer may have come days after the first request. The end does not move.
                val end = live.getLong("expires") * 1000
                val renew =
                    minOf(spread(time + RENEW_MIN, time + RENEW_MAX), spread(end - 2 * DAY, end - DAY))
                lease.put("live", live.put("renew", renew))
                for (k in listOf("ask", "next", "tries", "asked", "sent", "changed"))
                    lease.remove(k)
            } else lease.put("changed", time)
            set(lease.o("live"))
            lease.put("wake", wake).put("own", key.isEmpty()).put("pace", command.getInt("pace"))
        }
        PushTask.ASK,
        PushTask.CHECK -> {
            val room = checkNotNull(chat)
            val fingerprint = checkNotNull(sub).fingerprint()
            val same =
                lease.optJSONObject("ask")?.takeIf {
                    it.s("sub") == fingerprint &&
                        it.s("tag") == room.s("tag") &&
                        it.getLong("expires") * 1000 - time in 3 * DAY..15 * DAY
                }
            val ask =
                same
                    ?: PushPlan.grant(data.o("push").o("gateway"), sub, room.s("tag"), time)
                        .put("sub", fingerprint)
            if (same == null) lease.remove("tries")
            lease.remove("sent")
            val tries = lease.optInt("tries")
            val pauses = if (lease.has("live") || pushSilent()) RETRIES else FIRST_RETRIES
            lease
                .put("ask", ask)
                .put("tries", tries + 1)
                .put("asked", time)
                .put("next", later(time, pauses[tries.coerceAtMost(pauses.size - 1)]))
            pushAsked(time)
            set(ask)
        }
    }
    q.put(
        obj(
            "owner" to command.s("owner"),
            "expires" to time / 1000 + LEASE_SECONDS,
            "drop" to (task == PushTask.DROP).takeIf { it },
            "ask" to (task == PushTask.ASK || task == PushTask.CHECK).takeIf { it },
            "early" to (early && (task == PushTask.CONFIRM || task == PushTask.CHECK)).takeIf { it },
            "event" to PushPlan.envelope(lease.o("watcher"), command),
        )
    )
    return true
}
