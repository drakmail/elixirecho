package org.echolinux.android

// Two separate pools wait in "future". Packets of a later epoch carry an
// unauthenticated header until MLS can unwrap them, so anyone who sees the relay
// traffic can forge them. Packets of a known epoch have a "generation", which
// takes the keys of that epoch to read. A forged packet may only displace other
// unauthenticated ones, and never delays recovery or blocks sending.
// The limits apply to each pool. Never put an evicted event in the replay cache.
internal const val WAITING_LIMIT = 512
internal const val WAITING_BYTES = 6 * 1024 * 1024 // per chat
internal const val WAITING_TOTAL = 2 * WAITING_BYTES // all chats
internal const val FUTURE_EPOCHS = 200
private const val MISSING_IDS = 4096
internal const val REORDER_MS = 8000L
private const val RETRY_MS = 60000L
internal const val RECOVERY_BATCH = 64
internal const val RECOVERY_INTERVAL_MS = 30000L

// When IDs have been evicted, allow at least one full round of recovery
// requests plus a response interval before skipping a generation. A short
// reorder timer alone can expire before the first request even goes out.
private fun Obj.reorderDelay(): Long {
    val count = optJSONArray("retryEvents")?.length() ?: return REORDER_MS
    val batches = (count + RECOVERY_BATCH - 1) / RECOVERY_BATCH
    return (batches + 1) * RECOVERY_INTERVAL_MS
}

private fun Obj.rememberMissing(event: String) {
    if (event.isEmpty()) {
        put("partial", true)
        return
    }
    val retry = optJSONArray("retryEvents") ?: arr().also { put("retryEvents", it) }
    if (event !in retry.strings()) {
        if (retry.length() == MISSING_IDS) put("partial", true)
        retry.bounded(event, MISSING_IDS)
    }
}

private fun Obj.recovered(event: String) {
    keepEvicted { it.s("event") != event }
    val retry = optJSONArray("retryEvents") ?: return
    val index = retry.strings().indexOf(event)
    if (index >= 0) retry.remove(index)
    if (retry.length() == 0) {
        remove("retryEvents")
    }
}

private fun Account.remember(c: Obj, id: String) {
    if (id.isEmpty()) return // old buffered record from v1
    data.a("seen").bounded(id, 3000)
    c.recovered(id)
}

// "created" is only a hint, but it keeps the start of an epoch when a relay
// answers newest first, so an honest backlog loses its tail and not its keys.
private val deliveryOrder =
    compareBy<Obj> { it.getLong("epoch") }
        .thenBy { it.optLong("generation", -1) }
        .thenBy { it.optLong("created") }

private fun Obj.authenticated() = has("generation")

private fun Obj.waiting(authenticated: Boolean) =
    a("future").objects().filter { it.authenticated() == authenticated }

private fun List<Obj>.bytes() = sumOf { it.s("body").length }

private fun Obj.keepEvicted(condition: (Obj) -> Boolean) {
    val list = optJSONArray("evicted") ?: return
    val left = list.objects().filter(condition)
    if (left.isEmpty()) remove("evicted") else if (left.size < list.length()) put("evicted", Arr(left))
}

private fun Obj.pruneEvicted() {
    val oldest = o("state").getLong("epoch") - PAST_EPOCHS
    keepEvicted { it.getLong("epoch") >= oldest }
}

private fun Obj.rememberEvicted(packet: Obj) {
    if (packet.s("event").isEmpty()) return
    pruneEvicted()
    val list = optJSONArray("evicted") ?: arr().also { put("evicted", it) }
    list.put(packet.without("body"))
    if (list.length() > WAITING_LIMIT) list.remove(list.objects().lastIndexInOrder())
}

/** Evicted packets that can be authenticated by now, in the order of delivery. */
internal fun Obj.evictedEvents(): List<String> {
    val epoch = optJSONObject("state")?.getLong("epoch") ?: return emptyList()
    val list = optJSONArray("evicted")?.objects() ?: return emptyList()
    return list
        .filter { it.getLong("epoch") in (epoch - PAST_EPOCHS)..epoch }
        .sortedWith(deliveryOrder)
        .map { it.s("event") }
}

// Only the administrator advances the epoch. It answered a request that we
// sent at this time, so a packet that was already here cannot belong to an
// epoch after the answer: its header was forged.
internal fun Obj.dropForgedEpochs(epoch: Long, requested: Long) {
    fun possible(packet: Obj) =
        packet.getLong("epoch") <= epoch || packet.optLong("at") >= requested
    val waiting = a("future").objects()
    val left = waiting.filter(::possible)
    if (waiting.size - left.size >= JUNK) put("noisy", now())
    put("future", Arr(left))
    keepEvicted(::possible)
}

private fun List<Obj>.lastIndexInOrder() =
    indices.maxWith(compareBy<Int, Obj>(deliveryOrder) { this[it] }.thenBy { it })

private fun Account.evict(c: Obj, authenticated: Boolean) {
    val waiting = c.a("future")
    // Make room for earlier generations if the relay sent newest first.
    val dropped = c.waiting(authenticated).let { it[it.lastIndexInOrder()] }
    waiting.remove(waiting.objects().indexOfFirst { it === dropped })
    val epoch = dropped.getLong("epoch")
    if (epoch > c.o("state").getLong("epoch"))
        c.put("farEpoch", maxOf(c.optLong("farEpoch"), epoch))
    if (!authenticated) c.rememberEvicted(dropped)
    // Relays do not store ephemeral events, so there is nothing to wait for.
    else if (!dropped.optBoolean("ephemeral")) c.rememberMissing(dropped.s("event"))
}

private fun Account.hold(c: Obj, entry: Obj) {
    val waiting = c.a("future")
    if (waiting.objects().any { it.s("body") == entry.s("body") }) return
    waiting.put(entry)
    c.recovered(entry.s("event"))
    val pool = entry.authenticated()
    while (c.waiting(pool).let { it.size > WAITING_LIMIT || it.bytes() > WAITING_BYTES })
        evict(c, pool)
    // Always charge the largest queue. A flood in some chats then cannot take
    // the space that the others need.
    while (true) {
        val usage = chats.associateWith { it.waiting(pool).bytes() }
        if (usage.values.sum() <= WAITING_TOTAL) break
        evict(usage.maxBy { it.value }.key, pool)
    }
}

internal fun Account.acceptCiphertext(c: Obj, event: Obj, body: String): Boolean {
    val id = event.s("id")
    val stored = event.getInt("kind") == 445
    val packet =
        obj(
            "body" to body,
            "event" to id,
            "at" to now(),
            "created" to event.getLong("created_at"),
            "key" to event.s("pubkey"),
        )
    if (!stored) packet.put("ephemeral", true)
    val pending = receiveOne(c, packet, false)
    if (pending == null) {
        remember(c, id)
        if (c.has("state") && c.a("future").length() > 0) drain(c)
        return true
    }
    val epoch = c.o("state").getLong("epoch")
    val claimed = pending.getLong("epoch")
    if (claimed > epoch) {
        // Nobody can be ahead of the administrator, who makes every commit.
        // Ephemeral events cannot be requested again and must not start a
        // recovery. Another relay may still deliver a copy after the commit.
        require(stored && !c.isAdmin())
        if (!c.has("behind")) c.put("behind", now())
        if (claimed > epoch + FUTURE_EPOCHS) {
            c.put("farEpoch", epoch + FUTURE_EPOCHS + 1)
            return true
        }
    }
    hold(c, pending)
    return true
}

private fun Account.receiveOne(c: Obj, entry: Obj, allowGap: Boolean): Obj? {
    val state = c.o("state")
    val body = entry.s("body")
    val current = state.getLong("epoch")
    val r =
        Mls.receive(
            state,
            c.getInt("admin"),
            body,
            c.o("past"),
            allowGap,
            ordered = c.a("future").objects().any { it.getLong("epoch") <= current },
            held = entry.authenticated(),
        )
    when {
        r.has("future") -> {
            val epoch = r.getLong("future")
            require(epoch >= 0 && body.length <= MAX_RELAY_BLOB)
            return entry.without().put("epoch", epoch).apply {
                if (r.has("generation")) put("generation", r.getLong("generation"))
            }
        }
        r.optBoolean("ignored") -> return null
        r.optBoolean("unreadable") -> {
            c.put("partial", true)
            return null
        }
        r.optBoolean("removed") -> {
            if (
                r.optBoolean("readmitted") &&
                    (c.has("renewal") || c.has("renewals") || c.has("rejoin"))
            ) {
                // Only the new Welcome can restore the sending state.
                c.put("awaitingWelcome", true)
                if (!c.has("behind")) c.put("behind", now())
            } else close(c)
        }
        r.has("plaintext") -> {
            state.put("snapshot", r.s("snapshot"))
            if (r.has("reader")) c.o("past").put(r.getLong("readEpoch").toString(), r.s("reader"))
            if (r.optBoolean("skipped")) c.put("partial", true)
            if (!c.has("left")) {
                val payload =
                    parseObj(r.bin("plaintext").decodeToString(throwOnInvalidSequence = true))
                val epoch = if (r.has("reader")) r.getLong("readEpoch") else current
                val sender = Mls.member(state, r.getInt("sender"))
                (payload.remove("wake") as? Obj)?.let { c.receiveWake(it, epoch) }
                if (!entry.has("ephemeral") && payload.isLoud())
                    c.rememberMark(sender.s("key"), entry.s("key"))
                applyPayload(c, sender, payload)
            }
        }
        else -> installCommit(c, r)
    }
    return null
}

internal fun Exception.isBadPacket() =
    this is IllegalArgumentException ||
        this is org.json.JSONException ||
        this is NoSuchElementException ||
        this is java.nio.charset.CharacterCodingException ||
        this is java.security.GeneralSecurityException ||
        this is IndexOutOfBoundsException

internal fun Obj.readyToDrain(time: Long): Boolean {
    val state = optJSONObject("state") ?: return false
    val delay = reorderDelay()
    return a("future").objects().any {
        it.getLong("epoch") <= state.getLong("epoch") &&
            time >= it.optLong("retry", it.optLong("at") + delay)
    }
}

// One invalid waiting packet must not roll back a valid Commit. Speculate
// on this chat only, then merge the ratchet, messages and new queue entries.
internal fun Account.drain(c: Obj, time: Long = now()) {
    var waiting = c.a("future").objects()
    var progress: Boolean
    do {
        progress = false
        var discovered = false
        val left = mutableListOf<Obj>()
        for (entry in waiting.sortedWith(deliveryOrder)) {
            if (!c.has("state")) return
            val epoch = c.o("state").getLong("epoch")
            if (entry.getLong("epoch") > epoch) {
                left.add(entry)
                continue
            }
            val target = c.forkChat()
            val root =
                data
                    .without("chats", "queue", "seen")
                    .put("chats", arr(target))
                    .put("seen", arr())
                    .put("queue", Arr(data.a("queue").objects()))
            val trial =
                Account(root).also {
                    it.historySource = historySource
                    it.more.addAll(more)
                    it.dirty.putAll(dirty)
                    it.deletedPosts = mutableListOf()
                }
            // The wait for a new epoch can be much longer than the
            // reordering grace period. First learn the generations using
            // that epoch's sender data, then sort before allowing any gap.
            // Otherwise the newest packet can evict still-buffered keys.
            val allowGap =
                entry.has("generation") &&
                    !discovered &&
                    time - entry.optLong("at") >= c.reorderDelay()
            val pending =
                try {
                    trial.receiveOne(target, entry, allowGap)
                } catch (_: OutboxFull) {
                    left.add(entry.without().put("retry", time + 5000))
                    continue
                } catch (e: Exception) {
                    // Local database failures must abort the entire transaction.
                    if (!e.isBadPacket()) throw e
                    if (
                        entry.getLong("epoch") < epoch &&
                            !c.o("past").has(entry.getLong("epoch").toString())
                    )
                        c.put("partial", true)
                    continue
                }
            if (pending != null) {
                if (!entry.has("generation") && pending.has("generation")) {
                    discovered = true
                    progress = true
                    // Evicted packets may already have been requested by ID.
                    if (c.has("retryEvents") || c.evictedEvents().isNotEmpty())
                        pending.put("at", time)
                } else if (allowGap) {
                    pending.put("retry", time + RETRY_MS)
                    if (pending.has("generation")) c.put("partial", true)
                }
                left.add(pending)
                continue
            }
            c.namesList().forEach { c.remove(it) }
            target.namesList().forEach { c.put(it, target.get(it)) }
            data.put("queue", root.a("queue"))
            for (id in root.a("seen").strings()) data.a("seen").bounded(id, 3000)
            remember(c, entry.s("event"))
            calls.addAll(trial.calls)
            dirty.putAll(trial.dirty)
            for (uid in trial.deletedPosts.orEmpty()) forgetPostCopies(c.s("id"), uid)
            progress = true
        }
        if (!c.has("state")) return
        waiting = left
        c.put("future", Arr(left))
    } while (progress && waiting.isNotEmpty())
    c.pruneEvicted()
    if (
        !c.has("awaitingWelcome") &&
            c.optLong("farEpoch", -1L) <= c.o("state").getLong("epoch") &&
            waiting.none { it.getLong("epoch") > c.o("state").getLong("epoch") }
    ) {
        c.remove("behind")
        c.remove("rejoin")
        c.remove("farEpoch")
    }
}
