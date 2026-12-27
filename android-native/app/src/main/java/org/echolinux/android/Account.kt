package org.echolinux.android

/**
 * Single writer. The repository runs commands on a private candidate, then commits it before
 * exposing any new event to the network or the UI.
 */
internal class Account(
    val data: Obj =
        obj(
            "v" to 1,
            "name" to "",
            "net" to "tor",
            "chats" to Arr(),
            "queue" to Arr(),
            "seen" to Arr(),
            "devices" to Arr(),
            "jobs" to Arr(),
        )
) {
    val chats
        get() = data.a("chats").objects()

    val net
        get() = data.getString("net")

    val name
        get() = data.getString("name")

    val calls = mutableListOf<Obj>() // never serialized as plaintext
    var spokeAt = 0L // the last message of our own in this transaction

    // The vault owns older messages. In-memory messages, posts and queued
    // ciphertexts are immutable once committed. See History.kt and updatePost.
    internal var historySource: HistorySource? = null
    internal var revision: String? = null
    internal val dirty = mutableMapOf<Pair<String, String>, Obj?>()
    internal val more = mutableSetOf<String>()

    // Only in a trial of drain(), which has a single chat: the deleted posts whose
    // copies in the other groups are withdrawn when the trial succeeds.
    internal var deletedPosts: MutableList<String>? = null

    fun candidate(): Account {
        val root = data.without("chats", "queue", "jobs", "seen").fork()
        root.put("seen", Arr(data.a("seen").strings()))
        root.put("jobs", Arr(data.a("jobs").objects()))
        root.put("queue", Arr(data.a("queue").objects().map { it.without() }))
        root.put("chats", Arr(chats.map { it.forkChat() }))
        return Account(root).also {
            it.historySource = historySource
            it.revision = revision
            it.more.addAll(more)
        }
    }

    fun profile(n: String, route: String) {
        require(n.clean().isNotEmpty() && route in listOf("tor", "clear"))
        data.put("name", n.clean()).put("net", route)
    }

    fun newChat(title: String, group: Boolean): Obj {
        require(name.isNotEmpty())
        val c =
            obj(
                "id" to id(),
                "title" to title,
                "group" to group,
                "net" to net,
                "created" to now(),
                "past" to obj(),
                "future" to Arr(),
                "messages" to Arr(),
                "posts" to Arr(),
                "certs" to Arr(),
            )
        data.a("chats").put(c)
        return c
    }

    fun chat(id: String) = chats.single { it.s("id") == id }

    fun active(c: Obj) = c.s("net") == net && !c.optBoolean("closed")

    fun writable(c: Obj) =
        active(c) &&
            c.has("state") &&
            !c.has("revoking") &&
            !c.has("left") &&
            !c.has("awaitingWelcome")

    // A pending "rejoin" must not block sending. It is requested because of
    // epoch headers that nobody has authenticated, and peers keep the keys
    // of past epochs. An authenticated removal sets "awaitingWelcome".
    fun canSend(c: Obj) = writable(c) && !c.optBoolean("verifyAgain")

    fun forget(c: Obj) {
        val q = data.a("queue")
        for (i in q.length() - 1 downTo 0) if (q.getJSONObject(i).s("chat") == c.s("id"))
            q.remove(i)
        data.a("chats").remove(chats.indexOf(c))
        more.remove(c.s("id"))
        dirty.keys.removeAll { it.first == c.s("id") }
    }

    fun seen(event: Obj): Boolean {
        val id = event.s("id")
        val ids = data.a("seen")
        for (i in ids.length() - 1 downTo 0) if (ids.getString(i) == id) return true
        return chats.any { c ->
            val waiting = c.a("future")
            (0 until waiting.length()).any { waiting.getJSONObject(it).s("event") == id }
        }
    }

    fun queue(
        c: Obj,
        tag: String,
        content: String,
        ttl: Int = Wire.MONTH,
        mark: String = "",
        urgent: Boolean = false,
    ): String {
        require(active(c))
        if (!urgent && queued() >= OUTBOX_LIMIT) throw OutboxFull()
        val e = Wire.packet(tag, content, ttl, c.mark(mark))
        if (mark == LOUD) spokeAt = now()
        data
            .a("queue")
            .put(
                obj(
                    "chat" to c.s("id"),
                    "net" to net,
                    "event" to e,
                    "until" to now() + (if (ttl == 0) 20 else ttl) * 1000L,
                    "mark" to mark.ifEmpty { null },
                )
            )
        data.a("seen").bounded(e.s("id"), 3000)
        return e.s("id")
    }

    // Local request metadata lets us withdraw a packet before it is published.
    fun unqueue(c: Obj, field: String, key: String) {
        val q = data.a("queue")
        for (i in q.length() - 1 downTo 0) {
            val item = q.getJSONObject(i)
            if (item.s("chat") == c.s("id") && item.s(field) == key) q.remove(i)
        }
    }

    /**
     * Labels of the chats, invitations and devices of the other network. A relay must never see the
     * same label both through Tor and from the user's IP address, even if a chat or device of this
     * network has it too.
     */
    fun foreignTags(): Set<String> = buildSet {
        for (chat in chats.filter { it.s("net") != net }) {
            for (tag in listOf(chat.s("tag"), chat.s("closedTag")).filter { it.isNotEmpty() }) {
                add(tag)
                add(controlTag(tag))
            }
            chat.optJSONObject("rejoin")?.let { add(it.s("wt")) }
            chat.optJSONObject("invite")?.let { inv ->
                for (name in listOf("hello", "join", "welcome"))
                    add(Wire.tag(inv.bin("secret"), name))
            }
        }
        for (device in data.a("devices").objects().filter { it.s("net") != net }) {
            for (incoming in listOf(true, false)) {
                add(device.linkTag(incoming))
                add(device.linkTag(incoming, true))
            }
        }
    }

    private fun current(late: Boolean): List<Obj> {
        val time = now()
        val items =
            data.a("queue").objects().filter {
                it.s("net") == net && it.has("late") == late && it.getLong("until") > time
            }
        if (items.isEmpty()) return items
        val foreign = foreignTags()
        return items.filter { it.o("event").label() !in foreign }
    }

    /** The events that wait to be sent. The [late] ones are not among them. */
    fun outbox() = current(false).map { it.o("event") }

    /** Those of them that are too large for some relay. A file replaces their content. */
    fun large(): List<Obj> {
        val tor = net == "tor"
        return current(false)
            .filter { it.o("event").s("content").length > if (tor) it.torLimit() else INLINE }
            .map { it.o("event") }
    }

    /** Tor mode only: the events that the .onion relays have missed so far. */
    fun late() = current(true).map { it.o("event") }

    /** How many events wait to be sent in this network, without the [late] ones. */
    fun queued() = data.a("queue").objects().count { it.s("net") == net && !it.has("late") }

    /**
     * Relays have stored the event. If [onion] is false, the .onion relays still miss it: the
     * message is sent, but the event stays in the queue for them.
     */
    fun ack(eventId: String, onion: Boolean = true): Boolean {
        val q = data.a("queue")
        val i = q.objects().indexOfFirst { it.s("net") == net && it.o("event").s("id") == eventId }
        if (i < 0) return false
        val item = q.getJSONObject(i)
        if (item.has("late")) {
            if (onion) q.remove(i)
            return onion
        }
        val chatId = item.s("chat")
        if (item.s("mark") == LOUD) spokeAt = now()
        if (onion) q.remove(i)
        else {
            item.put("late", true)
            // These relays may be gone for good.
            val late = q.objects().filter { it.has("late") }
            if (late.size > LATE_LIMIT) q.remove(q.objects().indexOf(late.first()))
        }
        chatOrNull(chatId)?.let { c ->
            updateEvent(c, eventId) { m -> m.remove("event") }
            c.posts().firstOrNull { it.s("event") == eventId }?.let { p ->
                c.updatePost(p.s("uid")) { it.remove("event") != null }
            }
        }
        return true
    }

    fun expiredDevice(time: Long) =
        data.a("devices").objects().any {
            !it.optBoolean("confirmed") && time - it.optLong("created") >= 600000
        }

    private fun expiredInvite(chat: Obj, time: Long) =
        chat.has("state") &&
            chat.has("invite") &&
            !chat.optBoolean("out") &&
            (chat.optBoolean("group") ||
                chat.optBoolean("helloSeen") ||
                !chat.has("inviteUntil") ||
                time >= chat.optLong("inviteUntil"))

    fun hasExpired(time: Long): Boolean =
        expiredDevice(time) ||
            data.a("queue").objects().any { it.getLong("until") <= time } ||
            chats.any { chat ->
                expiredInvite(chat, time) ||
                    chat.a("messages").objects().any {
                        it.optLong("expires", Long.MAX_VALUE) <= time
                    }
            }

    fun expire(time: Long = now()): Boolean {
        var changed = false
        val devices = data.a("devices")
        val expired = mutableSetOf<String>()
        for (i in devices.length() - 1 downTo 0) {
            val d = devices.getJSONObject(i)
            if (d.optBoolean("confirmed") || time - d.optLong("created") < 600000) continue
            expired.add(d.s("id"))
            devices.remove(i)
            changed = true
        }
        val jobs = data.a("jobs")
        for (i in jobs.length() - 1 downTo 0) if (jobs.getJSONObject(i).s("device") in expired)
            jobs.remove(i)
        val q = data.a("queue")
        for (i in q.length() - 1 downTo 0) {
            val item = q.getJSONObject(i)
            if (item.getLong("until") > time && item.s("chat") !in expired) continue
            q.remove(i)
            chatOrNull(item.s("chat"))?.let { c ->
                val eid = item.o("event").s("id")
                updateEvent(c, eid) { m ->
                    m.remove("event")
                    if (m.s("delivery").isEmpty()) m.put("failed", true)
                }
                c.posts().firstOrNull { it.s("event") == eid }?.let { p ->
                    c.updatePost(p.s("uid")) {
                        it.remove("event")
                        it.put("failed", true)
                        true
                    }
                }
            }
            changed = true
        }
        for (chat in chats) {
            if (expiredInvite(chat, time)) {
                chat.remove("invite")
                chat.remove("inviteUntil")
                changed = true
            }
            val messages = chat.a("messages")
            for (i in messages.length() - 1 downTo 0) {
                if (messages.getJSONObject(i).optLong("expires", Long.MAX_VALUE) <= time) {
                    messages.remove(i)
                    changed = true
                }
            }
        }
        return changed
    }

    fun chatOrNull(id: String) = chats.find { it.s("id") == id }

    private fun inviteChannels(chat: Obj): Map<String, String> {
        val inv = chat.optJSONObject("invite") ?: return emptyMap()
        if (
            chat.has("state") &&
                !chat.optBoolean("out") &&
                (chat.optBoolean("group") ||
                    chat.optBoolean("helloSeen") ||
                    (chat.has("inviteUntil") && now() >= chat.optLong("inviteUntil")))
        )
            return emptyMap()
        val names =
            if (chat.optBoolean("out")) listOf("join")
            else
                listOfNotNull(
                    if (!chat.optBoolean("helloSeen")) "hello" else null,
                    if (chat.has("keys")) "welcome" else null,
                )
        return names.associateBy { Wire.tag(inv.bin("secret"), it) }
    }

    fun subscriptions(): Set<String> = buildSet {
        for (chat in chats.filter(::active)) {
            addAll(inviteChannels(chat).keys)
            if (chat.has("state")) {
                add(chat.s("tag"))
                if (chat.isAdmin() || chat.has("renewal") || chat.has("renewals"))
                    add(chat.controlTag())
                chat.optJSONObject("rejoin")?.let { add(it.s("wt")) }
            }
        }
        for (device in devicesForNetwork()) {
            add(device.linkTag(true))
            // Relays store Welcomes. The subscription changes on confirmation,
            // and that request also returns the ones sent before it.
            if (device.optBoolean("confirmed")) add(device.linkTag(true, true))
        }
        removeAll(foreignTags())
    }

    fun incoming(event: Obj, unpacked: String? = null): Boolean {
        if (seen(event)) return false
        val tag = Wire.destination(event)
        require(event.s("content").startsWith("~blob ") == (unpacked != null))
        val body = unpacked ?: event.s("content")
        for (c in chats.filter(::active)) {
            val channel = inviteChannels(c)[tag]
            when {
                c.has("state") && c.s("tag") == tag ->
                    return acceptCiphertext(c, event, body)
                event.getInt("kind") != 445 -> continue
                channel != null -> handleInvite(c, channel, body)
                c.has("state") && tag == c.controlTag() -> handleControl(c, body)
                c.has("state") && tag == c.optJSONObject("rejoin")?.s("wt") ->
                    handleControl(c, body, true)
                else -> continue
            }
            data.a("seen").bounded(event.s("id"), 3000)
            return true
        }
        if (event.getInt("kind") == 445 && devicePacket(tag, body)) {
            data.a("seen").bounded(event.s("id"), 3000)
            return true
        }
        return false
    }

    fun close(c: Obj) {
        c.put("closed", true).put("past", obj()).put("future", Arr())
        // The other network must not use the label of this chat later, see foreignTags.
        if (c.has("tag")) c.put("closedTag", c.s("tag"))
        for (k in
            listOf(
                "state",
                "tag",
                "invite",
                "inviteUntil",
                "keys",
                "link",
                "renewal",
                "renewals",
                "rejoin",
                "behind",
                "farEpoch",
                "awaitingWelcome",
                "verifyAgain",
                "retryEvents",
                "evicted",
                "revoking",
                "first",
                "requests",
                "notify",
                "deferred",
                "restales",
                "withdrawals",
                "wake",
                "marks",
                "noisy",
            )) c.remove(k)
        val q = data.a("queue")
        for (i in q.length() - 1 downTo 0) if (q.getJSONObject(i).s("chat") == c.s("id"))
            q.remove(i)
    }

    fun removeMember(c: Obj, person: String) {
        require(writable(c) && c.optBoolean("group") && c.isAdmin())
        val state = c.o("state")
        require(person != Mls.self(state).s("person"))
        val remove =
            Mls.members(state).filter { it.s("person") == person }.map { it.getInt("index") }
        require(remove.isNotEmpty())
        val next = Mls.commit(state, remove = remove)
        queue(c, c.s("tag"), next.s("body"))
        Mls.install(c, next)
    }
}

internal fun Obj.isAdmin() = has("state") && o("state").getInt("me") == getInt("admin")

internal fun Obj.controlTag() = controlTag(s("tag"))

private fun controlTag(tag: String) = ("oc/v1/ctl|$tag").shaHex().take(32)

internal const val OUTBOX_LIMIT = 2000
private const val LATE_LIMIT = 500

private const val INLINE = 100_000 // characters of the content that every regular relay accepts
private const val INLINE_TOR = 60_000

// An .onion relay refuses events over 64 KB. As in the web client only commits, Welcomes and other
// service events become files earlier. Tor Browser can't download files, so messages stay as they
// are while the other relays accept them. Only messages have a mark, see transmit.
private fun Obj.torLimit() = if (has("mark")) INLINE else INLINE_TOR

private fun Obj.label() =
    a("tags").let { tags ->
        (0 until tags.length()).map { tags.getJSONArray(it) }.first { it.optString(0) == "h" }
    }.getString(1)

internal class OutboxFull : IllegalStateException()

internal fun Obj.forkChat(): Obj =
    without("messages", "posts", "future")
        .fork()
        .put("messages", Arr(history()))
        .put("posts", Arr(posts()))
        .put("future", Arr(a("future").objects()))
