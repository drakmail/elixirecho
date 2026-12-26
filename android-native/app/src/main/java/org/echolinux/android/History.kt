package org.echolinux.android

// The live window is small. Updates to a receipt, reaction or old message
// still address the complete encrypted history by (chat, uid).
internal const val WINDOW = 64

internal interface HistorySource {
    fun find(chat: String, uid: String): Obj?

    fun byEvent(chat: String, event: String): Obj?

    fun before(chat: String, stamp: Long, uid: String, count: Int): List<Obj>

    fun search(chat: String, query: String): Boolean {
        var stamp = Long.MAX_VALUE
        var uid = "~"
        while (true) {
            val page = before(chat, stamp, uid, 256)
            if (page.isEmpty()) return false
            for (m in page) {
                if (
                    !m.optBoolean("deleted") &&
                        (m.s("text").contains(query, ignoreCase = true) ||
                            m.optJSONObject("file")?.s("name")?.contains(query, ignoreCase = true) ==
                                true)
                )
                    return true
            }
            if (page.size < 256) return false
            val last = page.last()
            stamp = last.optLong("ts")
            uid = last.s("uid")
        }
    }
}

internal fun Account.searchChats(query: String): Set<String> {
    val q = query.trim()
    if (q.isEmpty()) return chats.mapTo(mutableSetOf()) { it.s("id") }
    return buildSet {
        for (c in chats) {
            val id = c.s("id")
            val localMatch =
                c.s("title").contains(q, true) ||
                    c.history().any {
                        !it.optBoolean("deleted") &&
                            (it.s("text").contains(q, true) ||
                                it.optJSONObject("file")?.s("name")?.contains(q, true) == true)
                    }
            if (localMatch || (id in more && historySource?.search(id, q) == true)) add(id)
        }
    }
}

internal val byTime = compareBy<Obj> { it.optLong("ts") }.thenBy { it.s("uid") }

internal fun Account.line(c: Obj, uid: String): Obj? {
    val room = c.s("id")
    val key = room to uid
    if (dirty.containsKey(key)) return dirty[key]
    return c.history().firstOrNull { it.s("uid") == uid }
        ?: if (room in more) historySource?.find(room, uid) else null
}

internal fun Account.appendLine(c: Obj, m: Obj) {
    c.a("messages").put(m)
    if (historySource != null && !m.has("expires")) dirty[c.s("id") to m.s("uid")] = m
}

// All mutations of previously published messages use copy-on-write.
internal fun Account.updateLine(c: Obj, original: Obj, change: (Obj) -> Unit) {
    val room = c.s("id")
    val uid = original.getString("uid")
    val copy = original.fork()
    change(copy)
    val index = c.history().indexOfFirst { it.s("uid") == uid }
    if (index >= 0) c.a("messages").put(index, copy)
    if (historySource != null && !copy.has("expires")) {
        if (uid != copy.s("uid")) dirty[room to uid] = null
        dirty[room to copy.s("uid")] = copy
    }
}

internal fun Account.updateEvent(c: Obj, event: String, change: (Obj) -> Unit) {
    val room = c.s("id")
    val m =
        c.history().firstOrNull { it.s("event") == event }
            ?: if (room in more) historySource?.byEvent(room, event) else null
    if (m != null) updateLine(c, m, change)
}

internal fun Account.older(c: Obj, count: Int = WINDOW): Boolean {
    val room = c.s("id")
    if (room !in more) return false
    val old = c.history()
    val first =
        old.filterNot { it.has("expires") || it.optBoolean("pending") }.minWithOrNull(byTime)
    val batch =
        checkNotNull(historySource)
            .before(
                room,
                first?.optLong("ts") ?: Long.MAX_VALUE,
                first?.s("uid") ?: "~",
                count + 1,
            )
    if (batch.size <= count) more.remove(room)
    val known = old.mapTo(mutableSetOf()) { it.s("uid") }
    val prepend = batch.take(count).filter { known.add(it.s("uid")) }.asReversed()
    c.put("messages", Arr(prepend + old))
    return true
}

internal fun Account.trimWindow(c: Obj, limit: Int) {
    if (historySource == null || c.a("messages").length() <= limit) return
    val (transient, saved) = c.history().partition { it.has("expires") || it.optBoolean("pending") }
    if (saved.size <= limit) return
    c.put("messages", Arr(saved.sortedWith(byTime).takeLast(limit) + transient))
    more.add(c.s("id"))
}

// Bound both the number of messages and the bytes we materialise for a
// linked-device export. This never truncates local history.
internal fun Account.archiveLines(c: Obj): List<Obj> {
    val result = mutableListOf<Obj>()
    val room = c.s("id")
    // Disappearing and pending messages stay in the window whatever their age.
    // They must not move the cursor past the saved history.
    var page =
        c.history()
            .filterNot { it.has("expires") || it.optBoolean("pending") }
            .sortedWith(byTime.reversed())
    var bytes = 0
    while (page.isNotEmpty()) {
        for (m in page) {
            if (m.has("expires") || m.has("pending") || m.optBoolean("deleted") || m.has("link"))
                continue
            bytes += m.bytes().size
            if (bytes > Blobs.LIMIT || result.size >= 10000) return result.asReversed()
            result.add(m)
        }
        if (room !in more) break
        val last = page.last()
        page = checkNotNull(historySource).before(room, last.optLong("ts"), last.s("uid"), WINDOW)
    }
    return result.asReversed()
}
