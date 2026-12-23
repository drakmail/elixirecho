package org.echolinux.android

// A secret of the chat that marks its messages, so that a Watcher can wake
// phones for them at once and hold back what strangers send to the same label.
// See nostr.cpp and services/watcher.py. The mark hides in the one-time key of
// the event, relays do not see it. The secret itself travels as an extra field
// of an ordinary message, which other clients ignore.
//
// chat.wake: k is the secret, v grows with every change, "from" is the first
// epoch without a removed member, "tell" is the epoch of a new member who may
// not know the secret yet, "told" is the last time when somebody repeated it.

private const val WAKE_REPEAT = 7 * 86400000L
private const val WAKE_PATIENCE = 3600000L

private val loud =
    setOf("", "file", "group-invite", "poll", "pay", "loc", "card", "post", "post-reply")

internal fun Obj.wakeKey(): ByteArray? = optJSONObject("wake")?.s("k")?.ifEmpty { null }?.unUrl()

/** What people read. Receipts, reactions and settings can wait for the next message. */
internal fun Obj.isLoud(): Boolean =
    s("t") in loud || (s("t") == "call" && s("k") in setOf("offer", "ring"))

/** Put the secret into a message if somebody may not have it. */
internal fun Account.shareWake(c: Obj, payload: Obj) {
    val time = now()
    val old = c.optJSONObject("wake")
    if (payload.s("t") == "call") return
    if (old?.has("k") == true && !old.has("tell") && time - old.optLong("told") in 0..WAKE_REPEAT)
        return
    // A new member hears the secret from the others, if they have one.
    if (
        old == null &&
            !c.isAdmin() &&
            c.o("state").a("members").length() > 2 &&
            time - c.optLong("created") in 0..WAKE_PATIENCE
    )
        return
    val wake = old ?: obj()
    if (!wake.has("k"))
        wake.put("k", randomBytes(32).url64()).put("v", maxOf(time, wake.optLong("v") + 1))
    wake.remove("tell")
    c.put("wake", wake.put("told", time))
    payload.put("wake", obj("k" to wake.s("k"), "v" to wake.getLong("v")))
}

/** Members can choose a secret at the same moment. The highest version wins, then the secret. */
internal fun Obj.receiveWake(p: Obj, epoch: Long) {
    val key = p.s("k")
    val version = p.optLong("v")
    if (runCatching { key.unUrl().size }.getOrNull() != 32) return
    if (version !in 1..(now() + 86400000L)) return
    val old = optJSONObject("wake") ?: obj()
    // A removed member could have sent or read this one.
    if (epoch < old.optLong("from")) return
    val before = old.optLong("v")
    if (version < before || (version == before && (!old.has("k") || key < old.s("k")))) return
    val next = obj("k" to key, "v" to version, "told" to now())
    if (old.has("from")) next.put("from", old.getLong("from"))
    if (old.has("tell") && epoch < old.getLong("tell")) next.put("tell", old.getLong("tell"))
    put("wake", next)
}

/** Forget the secret when somebody leaves. Repeat it when somebody joins. */
internal fun Obj.updateWake(before: Obj, after: Obj) {
    fun keys(state: Obj) = state.a("members").objects().map { it.s("key") }.toSet()
    val old = keys(before)
    val new = keys(after)
    val epoch = after.getLong("epoch")
    val wake = optJSONObject("wake")
    if (!new.containsAll(old)) put("wake", obj("v" to (wake?.optLong("v") ?: 0L), "from" to epoch))
    else if (wake?.has("k") == true && !old.containsAll(new)) wake.put("tell", epoch)
}
