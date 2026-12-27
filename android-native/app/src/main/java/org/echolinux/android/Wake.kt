package org.echolinux.android

import java.nio.ByteBuffer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// A secret of the chat that marks its messages, so that a Watcher can wake
// phones for them at once and hold back what strangers send to the same label.
// See shared-native/core/nostr.cpp and services/push/internal/watcher. The mark hides in the
// one-time key of the event, relays do not see it. The secret itself travels as
// an extra field of an ordinary message, which other clients ignore.
//
// Receipts, reactions and settings carry another mark, "quiet". They wake nobody.
//
// chat.wake: k is the secret, v grows with every change, "from" is the first
// epoch without a removed member, "tell" is the epoch of a new member who may
// not know the secret yet, "told" is the last time when somebody repeated it.

private const val WAKE_REPEAT = 7 * 86400000L
private const val WAKE_PATIENCE = 3600000L
internal const val LOUD = "loud"
internal const val QUIET = "quiet"

internal class Mark(val wake: ByteArray, val quiet: Boolean = false)

private val loud =
    setOf("", "file", "group-invite", "poll", "pay", "loc", "card", "post", "post-reply")

internal fun Obj.wakeKey(): ByteArray? = optJSONObject("wake")?.s("k")?.ifEmpty { null }?.unUrl()

internal fun Obj.mark(kind: String): Mark? =
    if (kind.isEmpty()) null else wakeKey()?.let { Mark(it, kind == QUIET) }

/** The same check as marked in services/push/internal/watcher. */
internal fun Mark.fits(pubkey: String): Boolean {
    if (!pubkey.isHex(64)) return false
    val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(wake, "HmacSHA256")) }
    mac.update((if (quiet) "echo/quiet/v1|" else "echo/wake/v1|").toByteArray())
    return ByteBuffer.wrap(mac.doFinal(pubkey.fromHex())).int ushr 20 == 0
}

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

// ---- Junk
//
// Anyone who watches a relay can send junk with the label of a chat, and every
// event has a new key, so there is no sender to block. But members can tell
// junk from messages. A phone that finds much of it asks its Watcher to wake it
// less often for events without a mark in this chat. Marked messages still
// come at once, and nothing is lost: a late signal stands for all messages.
//
// chat.noisy is the time when the phone last found junk, chat.marks tells for
// each member whether the last message had a mark.

internal const val JUNK = 10 // undecryptable events in a day
private const val JUNK_DAY = 86400000L
private const val JUNK_MEMORY = 3 * JUNK_DAY
private const val JOINING = 600000L
internal const val PACE = 120
private const val PACE_JUNK = 900
private const val PACE_MARKED = 3600 // nobody in the chat needs the slow lane

internal fun Obj.rememberMark(member: String, pubkey: String) {
    val marked = mark(LOUD)?.fits(pubkey) == true
    val marks = optJSONObject("marks") ?: obj().also { put("marks", it) }
    if (!marks.has(member) || marks.getBoolean(member) != marked) marks.put(member, marked)
}

/** Seconds between signals for events without a mark. The Watcher knows the same values. */
internal fun Obj.pace(time: Long = now()): Int {
    if (time - optLong("noisy") !in 0 until JUNK_MEMORY) return PACE
    val state = optJSONObject("state") ?: return PACE
    val marks = optJSONObject("marks")
    val others = Mls.members(state).filter { it.getInt("index") != state.getInt("me") }
    return if (others.all { marks?.optBoolean(it.s("key")) == true }) PACE_MARKED else PACE_JUNK
}

/** The epoch of a packet that looks like a message to a Watcher, from the public header of MLS. */
private fun messageEpoch(content: String): Long? = runCatching {
        val head = ByteBuffer.wrap(content.take(88).un64())
        require(head.int == 0x00010002)
        val id = head.get().toInt()
        require(id in 0..63)
        head.position(head.position() + id)
        head.long.takeIf { head.get().toInt() == 1 }
    }
    .getOrNull()

/** The chat of an event that could wake the phone, although no member can have sent it. */
internal fun Account.junkChat(e: Obj, time: Long = now()): Obj? {
    if (!data.has("push") || e.optInt("kind") != 445) return null
    val created = e.optLong("created_at") * 1000
    if (time - created !in -300000..JUNK_DAY) return null
    val tag = runCatching { Wire.destination(e) }.getOrNull() ?: return null
    val c = chats.find { it.s("tag") == tag && it.notifies() } ?: return null
    if (c.has("behind") || c.has("awaitingWelcome")) return null
    if (time - c.optLong("noisy") in 0 until JUNK_DAY / 2) return null // already known
    val content = e.s("content")
    if (content.startsWith("~blob ")) return c
    val epoch = messageEpoch(content) ?: return null
    // A new member cannot read what the others wrote before.
    return c.takeIf {
        epoch >= c.o("state").getLong("epoch") || created > c.optLong("created") + JOINING
    }
}

/** Relays repeat junk after each connection, so it is enough to count in memory. */
internal class JunkCounter {
    private val found = mutableMapOf<String, MutableSet<String>>()

    /** True if the chat has just collected enough. */
    fun add(chat: String, event: String): Boolean {
        val events = found.getOrPut(chat) { mutableSetOf() }
        events.add(event)
        if (events.size < JUNK) return false
        found.remove(chat)
        return true
    }

    fun clear() = found.clear()
}
