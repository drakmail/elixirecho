package org.echolinux.android

internal val reactionChoices = listOf("❤️", "👍", "😂", "😮", "😢", "🙏")

internal fun ref(uid: String): Obj {
    val key = uid.substringBefore(':')
    val mid = uid.substringAfter(':', "")
    require(key.isHex(16) && mid.length in 1..32 && mid.isHex(mid.length))
    return obj("k" to key, "i" to mid)
}

internal fun Obj.asUid() = s("k") + ":" + s("i")

internal fun Obj.history() = a("messages").objects()

// "ts" is only the sender's claim. The web client and the desktop use the same
// rule: a time before Echo existed, or more than five minutes ahead, becomes the
// time of receipt.
internal fun Obj.sentAt(time: Long = now()): Long {
    val ts = optLong("ts")
    return if (ts > 1_700_000_000_000L && ts <= time + 300_000L) ts else time
}

/**
 * The ratchet advances even for disappearing messages. Their contents must never enter a database
 * snapshot or a linked-device history export.
 */
internal fun Account.persistent(): Obj {
    check(more.isEmpty()) { "Partial history cannot be exported as a snapshot" }
    fun shallow(o: Obj) = obj().also { copy -> o.namesList().forEach { copy.put(it, o.get(it)) } }
    val rooms = chats.map { c ->
        val lines = c.history()
        if (lines.none { it.has("expires") }) c
        else shallow(c).put("messages", Arr(lines.filterNot { it.has("expires") }))
    }
    return shallow(data).put("chats", Arr(rooms))
}

internal fun Account.transmit(c: Obj, payload: Obj, ttl: Int = Wire.MONTH): String {
    require(
        writable(c) || (payload.s("t") == "rejoin" && active(c) && c.has("state") && !c.has("left"))
    )
    if (!payload.has("id")) payload.put("id", id())
    if (!payload.has("ts")) payload.put("ts", now())
    // Relays do not keep other events, and no Watcher listens to them.
    val mark = if (ttl <= 0) "" else if (payload.isLoud()) LOUD else QUIET
    if (mark == LOUD) shareWake(c, payload)
    val body = Mls.protect(c.o("state"), payload)
    payload.remove("wake") // not a part of the message in the history
    return queue(c, c.s("tag"), body, ttl, mark)
}

internal fun Account.send(c: Obj, text: String, replyUid: String? = null) {
    require(active(c) && text.isNotBlank() && text.length <= 10000)
    val p = obj("id" to id(), "text" to text, "ts" to now())
    if (replyUid != null) {
        require(line(c, replyUid)?.let { !it.has("expires") && !it.optBoolean("deleted") } == true)
        p.put("re", ref(replyUid))
    }
    if (!c.has("state")) {
        require(c.has("keys") && replyUid == null && c.a("messages").length() < 200)
        appendLine(c, p.put("pending", true).put("uid", "pending:" + p.s("id")).put("mine", true))
        return
    }
    sendVisible(c, p)
}

internal fun Account.sendVisible(c: Obj, p: Obj) {
    require(canSend(c))
    val event = transmit(c, p)
    applyPayload(c, Mls.self(c.o("state")), p, event)
}

internal fun Account.sendPoll(c: Obj, question: String, options: List<String>, multi: Boolean) {
    val q = question.trim().take(300)
    val choices = options.map { it.trim().take(80) }.filter { it.isNotEmpty() }.take(10)
    require(canSend(c) && q.isNotEmpty() && choices.size >= 2)
    sendVisible(c, obj("t" to "poll", "q" to q, "opts" to Arr(choices), "multi" to multi))
}

internal fun Account.votePoll(c: Obj, uid: String, choices: List<Int>) {
    val target = checkNotNull(line(c, uid))
    val poll = requireNotNull(target.optJSONObject("poll"))
    require(canSend(c) && !target.optBoolean("deleted") && !poll.optBoolean("closed"))
    val count = poll.a("options").length()
    val clean = choices.filter { it in 0 until count }.distinct()
    val finalChoices = if (poll.optBoolean("multi")) clean else clean.take(1)
    val p = obj("t" to "vote", "to" to ref(uid), "c" to Arr(finalChoices))
    transmit(c, p)
    applyPayload(c, Mls.self(c.o("state")), p)
}

internal fun Account.closePoll(c: Obj, uid: String) {
    val target = checkNotNull(line(c, uid))
    val poll = requireNotNull(target.optJSONObject("poll"))
    val self = Mls.self(c.o("state"))
    require(
        canSend(c) &&
            !target.optBoolean("deleted") &&
            !poll.optBoolean("closed") &&
            uid.substringBefore(':') == self.s("id")
    )
    val p = obj("t" to "poll-close", "to" to ref(uid))
    transmit(c, p)
    applyPayload(c, self, p)
}

internal fun Account.sendPayment(c: Obj, amount: String, holder: String, iban: String, why: String) {
    val pay =
        requireNotNull(
            Content.payment(
                obj(
                    "amt" to Content.cents(amount),
                    "cur" to "EUR",
                    "iban" to iban,
                    "name" to holder,
                    "why" to why,
                )
            )
        )
    pay.put("t", "pay")
    sendVisible(c, pay)
}

internal fun Account.markPaid(c: Obj, uid: String, on: Boolean) {
    val target = checkNotNull(line(c, uid))
    val pay = requireNotNull(target.optJSONObject("pay"))
    require(
        canSend(c) && !target.optBoolean("deleted") && !target.optBoolean("mine") && !pay.has("st")
    )
    val p = obj("t" to "paid", "to" to ref(uid), "on" to on)
    transmit(c, p)
    applyPayload(c, Mls.self(c.o("state")), p)
}

internal fun Account.closePayment(c: Obj, uid: String, status: String) {
    require(status == "done" || status == "cancel")
    val target = checkNotNull(line(c, uid))
    val pay = requireNotNull(target.optJSONObject("pay"))
    val self = Mls.self(c.o("state"))
    require(
        canSend(c) &&
            !target.optBoolean("deleted") &&
            uid.substringBefore(':') == self.s("id") &&
            !pay.has("st")
    )
    val p = obj("t" to "pay-close", "to" to ref(uid), "st" to status)
    transmit(c, p)
    applyPayload(c, self, p)
}

internal fun Account.sendLocation(
    c: Obj,
    lat: Double,
    lon: Double,
    acc: Double? = null,
    seconds: Int = 0,
): String {
    val input = obj("lat" to lat, "lon" to lon)
    if (acc != null) input.put("acc", acc)
    val point = requireNotNull(Content.position(input))
    require(canSend(c) && seconds in 0..(8 * 3600))
    val mid = id()
    val ts = now()
    if (seconds > 0) point.put("until", ts + seconds * 1000L)
    point.put("t", "loc").put("id", mid).put("ts", ts)
    sendVisible(c, point)
    return Mls.self(c.o("state")).s("id") + ":" + mid
}

internal fun Account.updateLocation(c: Obj, uid: String, lat: Double, lon: Double, acc: Double? = null) {
    val target = checkNotNull(line(c, uid))
    val loc = requireNotNull(target.optJSONObject("loc"))
    val self = Mls.self(c.o("state"))
    require(
        canSend(c) &&
            !target.optBoolean("deleted") &&
            uid.substringBefore(':') == self.s("id") &&
            loc.optLong("until") > now() &&
            !loc.optBoolean("stopped")
    )
    val input = obj("lat" to lat, "lon" to lon)
    if (acc != null) input.put("acc", acc)
    val point = requireNotNull(Content.position(input))
    point.put("t", "loc-update").put("to", ref(uid))
    transmit(c, point)
    applyPayload(c, self, point)
}

internal fun Account.stopLocation(c: Obj, uid: String) {
    val target = checkNotNull(line(c, uid))
    val loc = requireNotNull(target.optJSONObject("loc"))
    val self = Mls.self(c.o("state"))
    require(
        canSend(c) &&
            !target.optBoolean("deleted") &&
            uid.substringBefore(':') == self.s("id") &&
            loc.optLong("until") > now() &&
            !loc.optBoolean("stopped")
    )
    val p = obj("t" to "loc-update", "to" to ref(uid), "stop" to true)
    transmit(c, p)
    applyPayload(c, self, p)
}

internal fun Account.pressCard(c: Obj, uid: String, value: String) {
    val target = checkNotNull(line(c, uid))
    val buttons = requireNotNull(target.optJSONArray("buttons"))
    require(canSend(c) && !target.optBoolean("deleted") && value.isNotEmpty())
    val valid =
        (0 until buttons.length()).any { buttons.optJSONArray(it)?.optString(1) == value }
    require(valid)
    val p = obj("t" to "press", "to" to ref(uid), "b" to value)
    transmit(c, p)
    updateLine(c, target) { it.put("pressed", value) }
}

internal fun Account.retryLine(c: Obj, uid: String) {
    val m = checkNotNull(line(c, uid))
    require(
        canSend(c) &&
            m.optBoolean("mine") &&
            m.optBoolean("failed") &&
            !m.optBoolean("deleted") &&
            !m.has("event") &&
            m.s("delivery").isEmpty() &&
            !m.has("poll") &&
            !m.has("pay") &&
            !m.has("loc") &&
            !m.has("buttons") &&
            Mls.self(c.o("state")).s("id") == uid.substringBefore(':')
    )
    // Preserve the original UID. A peer who received the message before
    // the ACK was lost must not display a second copy.
    val payload = obj("id" to m.getString("id"), "ts" to m.getLong("ts"), "text" to m.s("text"))
    if (m.has("reply")) payload.put("re", ref(m.s("reply")))
    if (m.has("file")) payload.put("t", "file").put("file", m.o("file"))
    val event = transmit(c, payload)
    updateLine(c, m) {
        it.remove("failed")
        it.put("event", event)
    }
}

internal fun Account.change(c: Obj, uid: String, kind: String, value: String = "") {
    require(kind in setOf("edit", "del", "react"))
    val target = checkNotNull(line(c, uid))
    require(canSend(c) && !target.optBoolean("deleted") && !target.has("expires"))
    require(target.optBoolean("mine") || kind == "react")
    val p = obj("t" to kind, "to" to ref(uid))
    if (kind == "react") {
        require(value.isEmpty() || value in reactionChoices)
        p.put("e", value)
    }
    if (kind == "edit") {
        require(
            !target.has("file") &&
                !target.has("link") &&
                !target.has("poll") &&
                !target.has("pay") &&
                !target.has("loc") &&
                !target.has("buttons") &&
                value.isNotBlank() &&
                value.length <= 4000
        )
        p.put("text", value)
    }
    transmit(c, p)
    applyPayload(c, Mls.self(c.o("state")), p)
}

internal fun Account.signal(c: Obj, p: Obj) {
    require(canSend(c) && Mls.members(c.o("state")).none { it.optBoolean("bot") })
    val ttl =
        when (p.s("k")) {
            "offer" -> if (c.optBoolean("group")) 0 else 90
            "ring" -> 90
            "here",
            "join" -> 60
            else -> 0
        }
    transmit(c, p.put("t", "call"), ttl)
}

private fun Account.previousPaymentIban(c: Obj, person: String, ts: Long): String? {
    val inMemory =
        c.history()
            .filter { it.s("person") == person && it.has("pay") && it.optLong("ts") <= ts }
            .maxWithOrNull(byTime)
            ?.optJSONObject("pay")
            ?.s("iban")
    if (!inMemory.isNullOrEmpty()) return inMemory
    val room = c.s("id")
    if (room !in more) return null
    val src = historySource ?: return null
    var stamp = ts
    var uid = "~"
    repeat(2) {
        val page = src.before(room, stamp, uid, 256)
        if (page.isEmpty()) return null
        val hit =
            page.firstOrNull {
                it.s("person") == person && it.has("pay") && it.optLong("ts") <= ts
            }
        if (hit != null) return hit.optJSONObject("pay")?.s("iban")
        if (page.size < 256) return null
        stamp = page.last().optLong("ts")
        uid = page.last().s("uid")
    }
    return null
}

// Relays commonly return recent events first. A deletion, edit, vote, payment
// update or location update can arrive before its target.
private fun applyChange(m: Obj, change: Obj) {
    if (m.optBoolean("deleted") || m.has("expires")) return
    val who = change.s("person")
    val senderKey = change.s("key")
    val ts = change.getLong("time")
    val kind = change.s("kind")
    val owner = m.s("person") == who || m.s("uid").substringBefore(':') == senderKey
    val sameDevice = m.s("uid").substringBefore(':') == senderKey

    when (kind) {
        "react" -> {
            val stamps = m.optJSONObject("reactionTime") ?: obj()
            if (ts < stamps.optLong(who)) return
            val reactions = m.optJSONObject("reactions") ?: obj()
            val e = change.s("reaction")
            if (e in reactionChoices) reactions.put(who, e) else reactions.remove(who)
            m.put("reactions", reactions).put("reactionTime", stamps.put(who, ts))
        }
        "del" -> {
            if (!owner) return
            for (k in
                listOf(
                    "text",
                    "file",
                    "reply",
                    "reactions",
                    "link",
                    "reactionTime",
                    "editedAt",
                    "poll",
                    "voteTime",
                    "pay",
                    "paidTime",
                    "loc",
                    "buttons",
                    "pressed",
                )) m.remove(k)
            m.put("deleted", true)
        }
        "edit" -> {
            if (!owner || ts < m.optLong("editedAt")) return
            val isPlain =
                !m.has("file") &&
                    !m.has("link") &&
                    !m.has("poll") &&
                    !m.has("pay") &&
                    !m.has("loc") &&
                    !m.has("buttons")
            if (isPlain) {
                if (change.s("text").isNotBlank()) m.put("text", change.s("text")).put("editedAt", ts)
            } else if (m.has("buttons")) {
                m.put("text", change.s("text"))
                    .put("editedAt", ts)
                    .put("buttons", Content.cleanButtons(change.optJSONArray("buttons")))
                m.remove("pressed")
            }
        }
        "vote" -> {
            val poll = m.optJSONObject("poll") ?: return
            if (poll.optBoolean("closed")) return
            val stamps = m.optJSONObject("voteTime") ?: obj()
            if (ts < stamps.optLong(who)) return
            val optCount = poll.a("options").length()
            val multi = poll.optBoolean("multi")
            val raw = change.optJSONArray("c") ?: arr()
            val picked = mutableListOf<Int>()
            for (i in 0 until raw.length()) {
                val idx = raw.optInt(i, -1)
                if (idx in 0 until optCount && idx !in picked) {
                    picked.add(idx)
                    if (!multi) break
                }
            }
            val votes = poll.optJSONObject("votes") ?: obj()
            if (picked.isEmpty()) votes.remove(who) else votes.put(who, Arr(picked))
            poll.put("votes", votes)
            m.put("voteTime", stamps.put(who, ts))
        }
        "poll-close" -> {
            val poll = m.optJSONObject("poll") ?: return
            if (!sameDevice) return
            poll.put("closed", true)
        }
        "paid" -> {
            val pay = m.optJSONObject("pay") ?: return
            if (owner || pay.has("st") || !change.has("on")) return
            val stamps = m.optJSONObject("paidTime") ?: obj()
            if (ts < stamps.optLong(who)) return
            val paid = pay.optJSONObject("paid") ?: obj()
            if (change.optBoolean("on")) paid.put(who, ts) else paid.remove(who)
            pay.put("paid", paid)
            m.put("paidTime", stamps.put(who, ts))
        }
        "pay-close" -> {
            val pay = m.optJSONObject("pay") ?: return
            val st = change.s("st")
            if (!sameDevice || pay.has("st") || (st != "done" && st != "cancel")) return
            pay.put("st", st)
        }
        "loc-update" -> {
            val previous = m.optJSONObject("loc") ?: return
            val until = previous.optLong("until")
            if (!sameDevice || until <= 0L || ts < m.optLong("ts") || previous.optBoolean("stopped"))
                return
            if (change.optBoolean("stop")) {
                previous.put("until", minOf(until, ts)).put("stopped", true)
                m.put("loc", previous)
            } else {
                val next = Content.position(change) ?: return
                if (ts >= until || ts < previous.optLong("updated")) return
                next.put("updated", ts).put("until", until)
                m.put("loc", next)
            }
        }
    }
}

internal fun Account.applyPayload(c: Obj, sender: Obj, p: Obj, outgoing: String? = null) {
    val mid = p.s("id")
    if (mid.length !in 1..32 || !mid.isHex(mid.length)) return
    val state = c.o("state")
    val self = Mls.self(state)
    val key = sender.s("id")
    val who = sender.s("person")
    val mine = who == self.s("person")
    val uid = "$key:$mid"
    val type = p.s("t")
    if (type.startsWith("post")) {
        if (c.optBoolean("group")) receivePost(c, sender, p, outgoing)
        return
    }
    when (type) {
        "rejoin" ->
            if (c.isAdmin() && p.optLong("ts") in (now() - 7200000)..(now() + 300000))
                acceptRejoin(c, sender, p)
        "call" -> {
            if (
                !canSend(c) ||
                    key == self.s("id") ||
                    sender.optBoolean("bot") ||
                    !p.s("cid").isHex(16) ||
                    now() - p.optLong("ts") !in -30000..90000 ||
                    p.s("sdp").length > 30000 ||
                    (p.has("to") && p.s("to") != self.s("id"))
            )
                return
            calls.add(
                obj(
                    "chat" to c.s("id"),
                    "peer" to key,
                    "name" to sender.s("name"),
                    "mine" to mine,
                    "data" to p,
                )
            )
        }
        "gname" -> {
            val n = p.s("n").clean(60)
            if (
                sender.getInt("index") == c.getInt("admin") &&
                    c.optBoolean("group") &&
                    n.isNotBlank() &&
                    p.optLong("v") in (c.optLong("nameV") + 1)..(now() + 300000)
            )
                c.put("title", n).put("nameV", p.optLong("v"))
        }
        "rcpt" ->
            if (!mine && !c.optBoolean("group") && p.s("s") in setOf("d", "r")) {
                for (r in p.a("to").objects().take(200)) {
                    val m = line(c, r.asUid())?.takeIf { it.optBoolean("mine") } ?: continue
                    if (m.s("delivery") != "r")
                        updateLine(c, m) {
                            it.put("delivery", p.s("s"))
                            it.remove("failed")
                        }
                }
            }
        "del",
        "edit",
        "react",
        "vote",
        "poll-close",
        "paid",
        "pay-close",
        "loc-update" -> {
            val target = p.optJSONObject("to")?.asUid() ?: return
            if (runCatching { ref(target) }.isFailure) return
            val change =
                obj(
                    "key" to key,
                    "person" to who,
                    "target" to target,
                    "kind" to type,
                    "time" to p.sentAt(),
                )
            when (type) {
                "edit" -> {
                    if (p.opt("text") !is String || p.s("text").length > 4000) return
                    change.put("text", p.s("text"))
                    if (p.has("buttons")) change.put("buttons", Content.cleanButtons(p.optJSONArray("buttons")))
                }
                "react" -> change.put("reaction", p.s("e").take(8))
                "vote" -> change.put("c", p.optJSONArray("c") ?: arr())
                "paid" -> {
                    val on = p.opt("on") as? Boolean ?: return
                    change.put("on", on)
                }
                "pay-close" -> {
                    val st = p.s("st")
                    if (st != "done" && st != "cancel") return
                    change.put("st", st)
                }
                "loc-update" -> {
                    if (p.optBoolean("stop")) {
                        change.put("stop", true)
                    } else {
                        val pos = Content.position(p) ?: return
                        for (k in pos.namesList()) change.put(k, pos.get(k))
                    }
                }
            }
            val m = line(c, target)
            if (m != null) updateLine(c, m) { applyChange(it, change) }
            else {
                val pending = c.optJSONArray("deferred") ?: arr().also { c.put("deferred", it) }
                pending.bounded(change, 200)
            }
        }
        "",
        "file",
        "group-invite",
        "poll",
        "pay",
        "loc",
        "card" -> {
            if (line(c, uid) != null) return
            val ts = p.sentAt()
            val m =
                obj(
                    "uid" to uid,
                    "id" to mid,
                    "sender" to sender.s("name"),
                    "mine" to mine,
                    "person" to who,
                    "ts" to ts,
                    "text" to p.s("text").take(10000),
                    "reply" to
                        p.optJSONObject("re")?.asUid()?.takeIf {
                            runCatching { ref(it) }.isSuccess
                        },
                    "event" to outgoing,
                )
            when (type) {
                "file" -> m.put("file", Blobs.attachment(p.o("file")))
                "group-invite" -> {
                    val link = Wire.BASE + "#i=" + p.o("inv").bytes().url64()
                    Invites.parse(link)
                    m.put("link", link).put("text", p.s("g").clean(60))
                }
                "poll" -> {
                    val question = p.s("q").trim().take(300)
                    val choices = arr()
                    val rawOpts = p.optJSONArray("opts") ?: return
                    for (i in 0 until rawOpts.length()) {
                        val opt = rawOpts.optString(i).trim().take(80)
                        if (opt.isNotEmpty()) choices.put(opt)
                        if (choices.length() == 10) break
                    }
                    if (question.isEmpty() || choices.length() < 2) return
                    m.put("text", question)
                    m.put(
                        "poll",
                        obj(
                            "options" to choices,
                            "multi" to p.optBoolean("multi"),
                            "votes" to obj(),
                        ),
                    )
                }
                "pay" -> {
                    val pay = Content.payment(p) ?: return
                    pay.put("paid", obj()).put("pp", who)
                    if (!mine) {
                        val previous = previousPaymentIban(c, who, ts)
                        if (previous != null && previous != pay.s("iban")) {
                            pay.put("changed", previous.takeLast(4))
                        }
                    }
                    m.put("pay", pay).put("text", "")
                }
                "loc" -> {
                    val loc = Content.position(p) ?: return
                    val until = p.optLong("until")
                    if (until > ts && until <= ts + 8L * 3_600_000L) loc.put("until", until)
                    m.put("loc", loc).put("text", "")
                }
                "card" -> {
                    val buttons = Content.cleanButtons(p.optJSONArray("buttons"))
                    if (buttons.length() == 0 || p.opt("text") !is String) return
                    m.put("buttons", buttons)
                }
                else -> if (m.s("text").isBlank()) return
            }
            if (p.has("x")) {
                val ttl = p.optInt("x")
                if (ttl !in 1..86400 || ts + ttl * 1000L <= now()) return
                m.put("expires", ts + ttl * 1000L)
            }
            appendLine(c, m)
            val deferred = c.optJSONArray("deferred")
            if (deferred != null) {
                val changes =
                    deferred
                        .objects()
                        .filter { it.s("target") == uid }
                        .sortedBy { it.optLong("time") }
                for (action in changes) applyChange(m, action)
                for (i in deferred.length() - 1 downTo 0) if (
                    deferred.getJSONObject(i).s("target") == uid
                )
                    deferred.remove(i)
            }
            if (!mine && !m.optBoolean("deleted")) {
                c.put("unread", c.optInt("unread") + 1)
                if (
                    !c.optBoolean("group") &&
                        type != "group-invite" &&
                        canSend(c) &&
                        data.a("queue").length() < OUTBOX_LIMIT - 100
                )
                    transmit(c, obj("t" to "rcpt", "s" to "d", "to" to arr(ref(uid))))
            }
        }
    }
}
