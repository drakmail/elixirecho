package org.echolinux.android

// Future packets carry an unauthenticated epoch until MLS can unwrap them.
// Bound both memory and work. Never put an evicted event in the replay cache.
internal const val WAITING_LIMIT = 512
internal const val WAITING_BYTES = 6 * 1024 * 1024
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

private val deliveryOrder =
    compareBy<Obj> { it.getLong("epoch") }.thenBy { it.optLong("generation", -1) }

private fun Account.hold(c: Obj, entry: Obj) {
    val waiting = c.a("future")
    val list = waiting.objects()
    if (list.any { it.s("body") == entry.s("body") }) return
    var bytes = list.sumOf { it.s("body").length } + entry.s("body").length
    val otherRooms =
        chats
            .filterNot { it === c }
            .sumOf { room ->
                room.a("future").objects().sumOf { it.s("body").length }
            }
    waiting.put(entry)
    c.recovered(entry.s("event"))
    val maxBytes = (2 * WAITING_BYTES - otherRooms).coerceIn(0, WAITING_BYTES)
    while (waiting.length() > WAITING_LIMIT || bytes > maxBytes) {
        // Make room for earlier generations if the relay sent newest first.
        val index =
            (0 until waiting.length()).maxWith(
                compareBy<Int, Obj>(deliveryOrder) { waiting.getJSONObject(it) }.thenBy { it }
            )
        val dropped = waiting.remove(index) as Obj
        bytes -= dropped.s("body").length
        if (!c.isAdmin() && dropped.getLong("epoch") > c.o("state").getLong("epoch") + PAST_EPOCHS)
            c.put("farEpoch", maxOf(c.optLong("farEpoch"), dropped.getLong("epoch")))
        c.rememberMissing(dropped.s("event"))
    }
    if (
        !c.has("behind") &&
            waiting.objects().any { it.getLong("epoch") > c.o("state").getLong("epoch") }
    )
        c.put("behind", now())
}

internal fun Account.acceptCiphertext(c: Obj, event: String, body: String): Boolean {
    val packet = obj("body" to body, "event" to event, "at" to now())
    val pending = receiveOne(c, packet, false)
    if (pending != null) hold(c, pending)
    else {
        remember(c, event)
        if (c.has("state") && c.a("future").length() > 0) drain(c)
    }
    return true
}

private fun Account.receiveOne(c: Obj, entry: Obj, allowGap: Boolean): Obj? {
    val state = c.o("state")
    val body = entry.s("body")
    val r =
        Mls.receive(
            state,
            c.getInt("admin"),
            body,
            c.o("past"),
            allowGap,
            c.a("future").length() > 0,
        )
    when {
        r.has("future") -> {
            val epoch = r.getLong("future")
            require(epoch >= 0 && body.length <= MAX_RELAY_BLOB)
            if (epoch > state.getLong("epoch") + 200) {
                require(!c.isAdmin())
                c.put("farEpoch", maxOf(c.optLong("farEpoch"), epoch))
                if (!c.has("behind")) c.put("behind", now())
                return null
            }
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
                applyPayload(c, Mls.member(state, r.getInt("sender")), payload)
            }
        }
        else -> installCommit(c, r)
    }
    return null
}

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
                    if (
                        e !is IllegalArgumentException &&
                            e !is org.json.JSONException &&
                            e !is NoSuchElementException &&
                            e !is java.nio.charset.CharacterCodingException &&
                            e !is java.security.GeneralSecurityException &&
                            e !is IndexOutOfBoundsException
                    )
                        throw e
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
                    if (c.has("retryEvents")) pending.put("at", time)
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
            progress = true
        }
        if (!c.has("state")) return
        waiting = left
        c.put("future", Arr(left))
    } while (progress && waiting.isNotEmpty())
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
