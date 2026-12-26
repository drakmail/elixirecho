package org.echolinux.android

/**
 * Group posts feed protocol and moderation logic (src/domain/posts.cpp, src/application/posts.cpp).
 * Posts stay in each group's "posts" list rather than chat message history so chat pagination
 * (WINDOW = 64) and unread counts remain isolated from the 30-day feed.
 */
internal object Posts {
    const val MAX_POSTS = 500
    const val MAX_REPLIES = 500
    const val MAX_HOPS = 3
    const val LIFETIME_MS = 30L * 86_400_000L
    const val HOUR_MS = 3_600_000L

    // Any member can send a report that does not open, so the answers are limited.
    const val RESTALES_PER_REPORT = 3 // the reporter does not resend it more often
    const val RESTALES_PER_PERSON = 10 // an hour
    const val RESTALES_PER_CHAT = 30 // an hour
    const val RESTALE_LOG = 100

    val categories = listOf("news", "opinion", "humour", "photo", "question", "good", "help")
    val takes = listOf("insightful", "funny", "touching", "useful", "aggressive", "dubious")
    val reasons =
        listOf("minors", "prostitution", "weapons", "fraud", "harassment", "spam", "other")

    private val jpegThumb = Regex("^data:image/jpeg;base64,[a-zA-Z0-9+/=]+$")

    fun validCategory(key: String) = key in categories

    fun validTake(word: String) = word in takes

    fun validReason(reason: String) = reason in reasons

    fun validThumb(thumb: String) = thumb.length < 60_000 && jpegThumb.matches(thumb)

    fun canShare(post: Obj): Boolean {
        if (post.optBoolean("deleted")) return false
        val share = post.optJSONObject("share")
        val hops = share?.optInt("h", 0) ?: 0
        val allowed = post.optBoolean("shareable") || (post.optBoolean("mine") && share == null)
        return allowed && hops < MAX_HOPS
    }

    fun visibleAt(post: Obj): Long {
        val hops = if (post.optBoolean("mine")) 0 else post.optJSONObject("share")?.optInt("h", 0) ?: 0
        val delay =
            when (hops) {
                3 -> 3L * HOUR_MS
                2 -> HOUR_MS
                else -> 0L
            }
        return post.optLong("ts") + delay
    }

    fun folded(post: Obj, adminPerson: String): String {
        if (post.optBoolean("mine")) return ""
        val takesObj = post.optJSONObject("takes") ?: return ""
        var aggressive = 0
        var dubious = 0
        for (who in takesObj.namesList()) {
            val word = takesObj.s(who)
            when (word) {
                "aggressive" -> aggressive++
                "dubious" -> dubious++
                else -> continue
            }
            if (who == adminPerson) return word
        }
        val negative = aggressive + dubious
        if (negative < 3 || 2 * negative <= takesObj.length()) return ""
        return if (dubious > aggressive) "dubious" else "aggressive"
    }

    fun populate(m: Obj, p: Obj, time: Long): Boolean {
        if (time - m.optLong("ts") > LIFETIME_MS) return false
        val text = p.s("text").take(4000).trim()
        if (text.isEmpty() && !m.has("file")) return false
        val sh = p.optJSONObject("sh")
        if (sh != null) {
            val label = sh.s("n").clean(40)
            val hops = sh.optInt("h", 0)
            if (label.isEmpty() || hops !in 1..MAX_HOPS) return false
            m.put("share", obj("n" to label, "h" to hops))
        }
        val type = p.s("p")
        m.put("category", if (validCategory(type)) type else "news")
        m.put("shareable", p.optBoolean("os"))
        m.put("text", text)
        m.put("replies", arr())
        m.put("arrived", time)
        return true
    }

    fun applyChange(post: Obj, p: Obj, senderKey: String, person: String, name: String, mine: Boolean, ts: Long): Boolean {
        return when (p.s("t")) {
            "post-reply" -> {
                val text = p.s("text").take(2000).trim()
                if (text.isEmpty()) return false
                val mid = p.s("id")
                val uid = "$senderKey:$mid"
                val refObj = obj("k" to senderKey, "i" to mid)
                val replies = post.optJSONArray("replies") ?: arr().also { post.put("replies", it) }
                var pos = 0
                for (i in 0 until replies.length()) {
                    val existing = replies.getJSONObject(i)
                    if (existing.optJSONObject("ref")?.asUid() == uid || existing.s("id") == uid)
                        return false
                    if (existing.optLong("ts") <= ts) pos++
                }
                val item =
                    obj(
                        "id" to uid,
                        "sender" to name,
                        "ts" to ts,
                        "by" to person,
                        "ref" to refObj,
                        "name" to name,
                        "mine" to mine,
                        "text" to text,
                    )
                val list = replies.objects().toMutableList()
                list.add(pos, item)
                while (list.size > MAX_REPLIES) list.removeAt(0)
                post.put("replies", Arr(list))
                true
            }
            "post-take" -> {
                if (post.s("author") == person) return false
                val takesObj = post.optJSONObject("takes") ?: obj()
                val versions = post.optJSONObject("takeHistory") ?: obj()
                if (versions.optJSONObject(person)?.optLong("ts", 0L)?.let { it >= ts } == true)
                    return false
                val word = p.s("e")
                if (validTake(word)) takesObj.put(person, word) else takesObj.remove(person)
                versions.put(person, obj("ts" to ts, "name" to name))
                post.put("takes", takesObj).put("takeHistory", versions)
                true
            }
            "post-report" -> {
                val reason = p.s("r")
                if (mine || !validReason(reason)) return false
                val reports = post.optJSONArray("reports") ?: arr()
                if (reports.objects().any { it.s("by") == person }) return false
                reports.bounded(obj("by" to person, "name" to name, "r" to reason), 100)
                post.put("reports", reports)
                true
            }
            else -> false
        }
    }

    fun replyIndex(post: Obj, uid: String) =
        post.optJSONArray("replies")?.objects().orEmpty().indexOfFirst {
            (it.optJSONObject("ref")?.asUid() ?: it.s("id")) == uid
        }

    fun removeReply(post: Obj, targetUid: String, person: String, admin: Boolean): Boolean {
        val index = replyIndex(post, targetUid)
        if (index < 0) return false
        val replies = post.a("replies")
        if (replies.getJSONObject(index).s("by") != person && !admin) return false
        replies.remove(index)
        return true
    }
}

/** For reading only. Every change goes through [updatePost]. */
internal fun Obj.posts(): List<Obj> = optJSONArray("posts")?.objects().orEmpty()

/**
 * Changes a copy of the post and puts it in place of the original. Saved posts are shared by all
 * candidates, and the store recognises a changed post only by its new object. A change in place
 * would survive a rollback and never reach the database. Without a change return false.
 */
internal fun Obj.updatePost(uid: String, change: (Obj) -> Boolean): Boolean {
    val index = posts().indexOfFirst { it.s("uid") == uid }
    if (index < 0) return false
    val copy = a("posts").getJSONObject(index).fork()
    if (!change(copy)) return false
    a("posts").put(index, copy)
    return true
}

private fun Obj.findPost(uid: String): Obj? = posts().firstOrNull { it.s("uid") == uid }

private fun Obj.creatorPerson(): String =
    Mls.member(o("state"), getInt("admin")).s("person")

// The web client also does this only when a post arrives. The preview is a part of the post, and
// Android never saves the photo itself, so there are no files to remove.
private fun Obj.prunePosts(time: Long) {
    val all = posts()
    val keep =
        all.filter { time - it.optLong("ts") <= Posts.LIFETIME_MS }
            .sortedBy { it.optLong("ts") }
            .takeLast(Posts.MAX_POSTS)
    if (keep.size < all.size) put("posts", Arr(keep))
}

internal fun Account.sendPost(
    c: Obj,
    text: String,
    category: String,
    shareable: Boolean,
    fileMeta: Obj? = null,
    thumb: String = "",
): String {
    require(canSend(c) && c.optBoolean("group"))
    val trimmed = text.trim()
    require(trimmed.length <= 4000 && (trimmed.isNotEmpty() || fileMeta != null))
    val mid = id()
    val payload =
        obj(
            "t" to "post",
            "id" to mid,
            "ts" to now(),
            "p" to if (Posts.validCategory(category)) category else "news",
            "text" to trimmed,
            "os" to shareable,
        )
    if (fileMeta != null) {
        require(Blobs.valid(fileMeta) && fileMeta.s("mime").startsWith("image/"))
        val attached = fileMeta.copy()
        if (thumb.isNotEmpty() && Posts.validThumb(thumb)) attached.put("thumb", thumb)
        payload.put("file", attached)
    }
    val event = transmit(c, payload)
    receivePost(c, Mls.self(c.o("state")), payload, event)
    return Mls.self(c.o("state")).s("id") + ":" + mid
}

internal fun Account.sharePost(sourceId: String, uid: String, targetId: String): String {
    require(sourceId != targetId)
    val from = chat(sourceId)
    val to = chat(targetId)
    require(from.optBoolean("group") && canSend(from) && to.optBoolean("group") && canSend(to))
    val post = requireNotNull(from.findPost(uid))
    require(Posts.canShare(post) && Posts.visibleAt(post) <= now())
    val origin = obj("chat" to sourceId, "uid" to uid)
    require(
        to.posts().none {
            val s = it.optJSONObject("source")
            s != null && s.s("chat") == sourceId && s.s("uid") == uid
        }
    )
    val label = post.optJSONObject("share")?.s("n")?.ifEmpty { null } ?: post.s("sender").ifEmpty { name }
    val hops = (post.optJSONObject("share")?.optInt("h", 0) ?: 0) + 1
    val mid = id()
    val payload =
        obj(
            "t" to "post",
            "p" to post.s("category"),
            "text" to post.s("text"),
            "id" to mid,
            "ts" to now(),
            "sh" to obj("n" to label, "h" to hops),
            "os" to post.optBoolean("shareable"),
        )
    post.optJSONObject("file")?.let { file ->
        require(Blobs.valid(file))
        val copy = file.copy()
        if (post.s("thumb").isNotEmpty()) copy.put("thumb", post.s("thumb"))
        payload.put("file", copy)
    }
    val event = transmit(to, payload)
    val self = Mls.self(to.o("state"))
    receivePost(to, self, payload, event)
    val newUid = self.s("id") + ":" + mid
    to.updatePost(newUid) {
        it.put("source", origin)
        true
    }
    return newUid
}

private fun Account.sealForPerson(c: Obj, person: String, label: String, body: Obj): Arr {
    require(c.optBoolean("group") && canSend(c))
    val state = c.o("state")
    val boxes = arr()
    for (leaf in Mls.members(state)) {
        if (leaf.s("person") == person) {
            boxes.put(Mls.sealFor(state, leaf.getInt("index"), label, body))
            if (boxes.length() == 10) break
        }
    }
    require(boxes.length() > 0)
    return boxes
}

private fun openFromSender(c: Obj, sender: Obj, label: String, boxes: Arr): Obj? {
    if (!c.has("state") || !c.optBoolean("group")) return null
    val state = c.o("state")
    val meIndex = state.getInt("me")
    for (i in 0 until minOf(boxes.length(), 10)) {
        val box = boxes.optJSONObject(i) ?: continue
        if (box.optInt("l", -1) == meIndex) {
            return Mls.openFrom(state, sender.getInt("index"), label, box)
        }
    }
    return null
}

private fun Account.sendPostReport(c: Obj, post: Obj, reportId: String, reason: String) {
    val postRef = ref(post.s("uid"))
    val adminPerson = c.creatorPerson()
    val boxes =
        sealForPerson(
            c,
            adminPerson,
            "post-report",
            obj("r" to reason, "k" to postRef.s("k"), "i" to postRef.s("i")),
        )
    transmit(c, obj("t" to "post-report", "id" to reportId, "to" to postRef, "b" to boxes))
}

private fun Obj.erasePost(uid: String) =
    updatePost(uid) {
        for (k in listOf("text", "file", "thumb", "replies", "takes", "takeHistory", "reports", "share"))
            it.remove(k)
        it.put("deleted", true).put("text", "")
        true
    }

/**
 * Withdraws the copies that we shared to other groups, and the copies of those copies. They are
 * deleted here at once. The request to the other members waits in "withdrawals" while the group
 * can't send or the outbox is full, because a failure here would undo receiving the deletion.
 */
internal fun Account.forgetPostCopies(chatId: String, uid: String) {
    deletedPosts?.let {
        it.add(uid)
        return
    }
    val pending = ArrayDeque<Pair<String, String>>()
    pending.addLast(chatId to uid)
    while (pending.isNotEmpty()) {
        val (cid, puid) = pending.removeFirst()
        for (other in chats) {
            if (!other.optBoolean("group")) continue
            val copies =
                other.posts().filter { item ->
                    val src = item.optJSONObject("source")
                    src != null &&
                        src.s("chat") == cid &&
                        src.s("uid") == puid &&
                        item.optBoolean("mine") &&
                        !item.optBoolean("deleted")
                }
            for (copy in copies) {
                val copyUid = copy.s("uid")
                other.erasePost(copyUid)
                pending.addLast(other.s("id") to copyUid)
                if (!other.has("state")) continue // nobody can be told from a closed group
                val waiting =
                    other.optJSONArray("withdrawals") ?: arr().also { other.put("withdrawals", it) }
                waiting.put(copyUid)
            }
        }
    }
    for (other in chats) sendWithdrawals(other)
}

internal fun Account.withdrawalsDue(c: Obj) =
    c.has("withdrawals") && canSend(c) && data.a("queue").length() < OUTBOX_LIMIT - 100

internal fun Account.sendWithdrawals(c: Obj) {
    while (withdrawalsDue(c)) {
        val waiting = c.a("withdrawals")
        transmit(c, obj("t" to "post-del", "to" to ref(waiting.getString(0))))
        waiting.remove(0)
        if (waiting.length() == 0) c.remove("withdrawals")
    }
}

internal fun Account.postAction(c: Obj, uid: String, kind: String, value: String? = null) {
    require(c.optBoolean("group") && canSend(c))
    val post = requireNotNull(c.findPost(uid))
    require(!post.optBoolean("deleted"))
    val self = Mls.self(c.o("state"))
    val isAdmin = c.creatorPerson() == self.s("person")
    when (kind) {
        "hide" -> {
            c.updatePost(uid) {
                it.put("hidden", true)
                true
            }
            return
        }
        "dismissReports" -> {
            require(isAdmin)
            c.updatePost(uid) { it.remove("reports") != null }
            return
        }
        "post-report" -> {
            val reason = value.orEmpty()
            require(Posts.validReason(reason) && !isAdmin && !post.optBoolean("mine"))
            val reportId = id()
            sendPostReport(c, post, reportId, reason)
            c.updatePost(uid) {
                it.put("reported", obj("id" to reportId, "r" to reason, "tries" to 0))
                it.put("hidden", true)
                true
            }
            return
        }
    }
    val payload = obj("t" to kind, "id" to id(), "ts" to now(), "to" to ref(uid))
    when (kind) {
        "post-take" -> {
            require(!post.optBoolean("mine") && (value.isNullOrEmpty() || Posts.validTake(value)))
            if (!value.isNullOrEmpty()) payload.put("e", value) else payload.put("e", Obj.NULL)
            val prevTs =
                post.optJSONObject("takeHistory")?.optJSONObject(self.s("person"))?.optLong("ts", 0L)
                    ?: 0L
            payload.put("ts", maxOf(now(), prevTs + 1))
        }
        "post-reply" -> {
            val trimmed = value.orEmpty().trim()
            require(trimmed.isNotEmpty() && trimmed.length <= 2000)
            payload.put("text", trimmed)
        }
        "post-del" -> {
            if (value.isNullOrEmpty()) {
                require(post.optBoolean("mine") || isAdmin)
            } else {
                val targetRef = ref(value)
                val targetUid = targetRef.asUid()
                val allowed =
                    post.optJSONArray("replies")?.objects()?.any { r ->
                        (r.optJSONObject("ref")?.asUid() == targetUid || r.s("id") == targetUid) &&
                            (r.s("by") == self.s("person") || isAdmin)
                    } == true
                require(allowed)
                payload.put("to", targetRef)
            }
        }
        else -> throw IllegalArgumentException("Unknown post action: $kind")
    }
    receivePost(c, self, payload)
    transmit(c, payload)
    if (kind == "post-del" && value.isNullOrEmpty()) {
        forgetPostCopies(c.s("id"), uid)
    }
}

/**
 * Asks the reporter to seal a report again: our key has changed since. The request waits in
 * "restales" while the outbox is full, because a failure here would undo receiving the report.
 */
private fun Account.requestReport(c: Obj, person: String, target: String, report: String) {
    val post = c.findPost(target)
    if (
        post != null &&
            (post.optBoolean("deleted") ||
                post.optJSONArray("reports")?.objects().orEmpty().any { it.s("by") == person })
    )
        return
    val log = c.optJSONArray("restales") ?: arr().also { c.put("restales", it) }
    val time = now()
    val recent =
        log.objects().filter {
            it.optBoolean("waiting") || time - it.optLong("at") in 0 until Posts.HOUR_MS
        }
    if (
        log.objects().count { it.s("by") == person && it.s("report") == report } >=
            Posts.RESTALES_PER_REPORT ||
            recent.count { it.s("by") == person } >= Posts.RESTALES_PER_PERSON ||
            recent.size >= Posts.RESTALES_PER_CHAT
    )
        return
    log.bounded(
        obj("by" to person, "report" to report, "at" to time, "waiting" to true),
        Posts.RESTALE_LOG,
    )
    sendRestales(c)
}

internal fun Account.restalesDue(c: Obj) =
    c.isAdmin() &&
        canSend(c) &&
        data.a("queue").length() < OUTBOX_LIMIT - 100 &&
        c.optJSONArray("restales")?.objects().orEmpty().any { it.optBoolean("waiting") }

internal fun Account.sendRestales(c: Obj) {
    while (restalesDue(c)) {
        val entry = c.a("restales").objects().first { it.optBoolean("waiting") }
        transmit(c, obj("t" to "post-restale", "to" to entry.s("by"), "r" to entry.s("report")))
        entry.put("at", now()).remove("waiting")
    }
}

private fun deferPostControl(c: Obj, sender: Obj, p: Obj, ts: Long, isAdmin: Boolean) {
    if (p.bytes().size > 12_000) return
    val deferred = c.optJSONArray("postDeferred") ?: arr().also { c.put("postDeferred", it) }
    val entry =
        obj(
            "payload" to p,
            "key" to sender.s("id"),
            "person" to sender.s("person"),
            "name" to sender.s("name"),
            "admin" to isAdmin,
            "ts" to ts,
        )
    deferred.bounded(entry, 100)
}

private fun Account.replayPostDeferred(c: Obj, targetUid: String) {
    val deferred = c.optJSONArray("postDeferred") ?: return
    val matching = mutableListOf<Obj>()
    for (i in deferred.length() - 1 downTo 0) {
        val entry = deferred.getJSONObject(i)
        if (entry.optJSONObject("payload")?.optJSONObject("to")?.asUid() == targetUid) {
            matching.add(entry)
            deferred.remove(i)
        }
    }
    matching.sortBy { it.optLong("ts") }
    for (entry in matching) {
        val p = entry.o("payload")
        val fakeSender =
            obj(
                "id" to entry.s("key"),
                "person" to entry.s("person"),
                "name" to entry.s("name"),
            )
        applyPostControl(c, fakeSender, p, entry.optLong("ts"), entry.optBoolean("admin"), defer = false)
    }
}

private fun Account.applyPostControl(
    c: Obj,
    sender: Obj,
    p: Obj,
    ts: Long,
    isAdmin: Boolean,
    defer: Boolean,
): Boolean {
    val targetUid = p.optJSONObject("to")?.asUid() ?: return false
    if (runCatching { ref(targetUid) }.isFailure) return false
    val kind = p.s("t")
    val self = Mls.self(c.o("state"))
    val key = sender.s("id")
    val person = sender.s("person")
    val name = sender.s("name")
    val mine = person == self.s("person")

    val post = c.findPost(targetUid)
    if (post == null) {
        if (kind == "post-del") {
            val parent =
                c.posts().firstOrNull {
                    !it.optBoolean("deleted") && Posts.replyIndex(it, targetUid) >= 0
                }
            if (
                parent != null &&
                    c.updatePost(parent.s("uid")) {
                        Posts.removeReply(it, targetUid, person, isAdmin)
                    }
            )
                return true
        }
        if (defer) deferPostControl(c, sender, p, ts, isAdmin)
        return false
    }
    if (post.optBoolean("deleted")) return false
    if (kind == "post-del") {
        val owner = post.s("author") == person
        if (!owner && !isAdmin) return false
        c.erasePost(targetUid)
        forgetPostCopies(c.s("id"), targetUid)
        return true
    }
    val changed =
        c.updatePost(targetUid) { Posts.applyChange(it, p, key, person, name, mine, ts) }
    if (changed && kind == "post-reply") {
        replayPostDeferred(c, "$key:${p.s("id")}")
    }
    return changed
}

internal fun Account.receivePost(c: Obj, sender: Obj, p: Obj, outgoing: String? = null) {
    if (!c.optBoolean("group") || !c.has("state")) return
    val state = c.o("state")
    val self = Mls.self(state)
    val key = sender.s("id")
    val person = sender.s("person")
    val mine = person == self.s("person")
    val isAdmin = c.creatorPerson() == person
    val kind = p.s("t")
    val time = now()
    val ts = p.sentAt(time)

    if (kind == "post-restale") {
        if (!canSend(c) || mine || !isAdmin || p.s("to") != self.s("person") || p.s("r").isEmpty())
            return
        for (post in c.posts()) {
            val report = post.optJSONObject("reported") ?: continue
            if (report.s("id") != p.s("r") || report.optInt("tries") >= 3) continue
            sendPostReport(c, post, p.s("r"), report.s("r"))
            c.updatePost(post.s("uid")) {
                it.o("reported").put("tries", report.optInt("tries") + 1)
                true
            }
            return
        }
        return
    }

    if (kind == "post-report") {
        val targetUid = p.optJSONObject("to")?.asUid() ?: return
        if (
            mine ||
                runCatching { ref(targetUid) }.isFailure ||
                c.creatorPerson() != self.s("person")
        )
            return
        val boxes = p.optJSONArray("b")?.takeIf { it.length() > 0 } ?: return
        val opened = openFromSender(c, sender, "post-report", boxes)
        if (opened == null) {
            if (c.isAdmin() && canSend(c)) requestReport(c, person, targetUid, p.s("id"))
            return
        }
        if (opened.asUid() != targetUid || !Posts.validReason(opened.s("r"))) return
        val verified =
            obj("t" to "post-report", "id" to p.s("id"), "to" to p.o("to"), "ts" to ts, "r" to opened.s("r"))
        applyPostControl(c, sender, verified, ts, isAdmin, defer = true)
        return
    }

    if (kind == "post-take" || kind == "post-reply" || kind == "post-del") {
        applyPostControl(c, sender, p, ts, isAdmin, defer = true)
        return
    }

    if (kind != "post") return
    val mid = p.s("id")
    val uid = "$key:$mid"
    if (c.findPost(uid) != null) return

    val m =
        obj(
            "uid" to uid,
            "id" to mid,
            "author" to person,
            "sender" to sender.s("name"),
            "mine" to mine,
            "ts" to ts,
            "event" to outgoing,
        )
    if (p.has("file")) {
        val f = p.optJSONObject("file") ?: return
        if (!Blobs.valid(f) || !f.s("mime").startsWith("image/")) return
        val thumb = f.s("thumb")
        if (thumb.isNotEmpty() && Posts.validThumb(thumb)) m.put("thumb", thumb)
        m.put("file", Blobs.attachment(f))
    }
    if (!Posts.populate(m, p, time)) return

    val items = c.posts().toMutableList()
    val insertPos = items.indexOfFirst { it.optLong("ts") > ts }.let { if (it < 0) items.size else it }
    items.add(insertPos, m)
    c.put("posts", Arr(items))
    replayPostDeferred(c, uid)
    c.prunePosts(time)
}

internal fun Account.postFilter(key: String, uid: String, enabled: Boolean, chatId: String = "") {
    val isPerson = key == "postsMuted"
    require(isPerson || key == "postsHiddenTypes")
    val item =
        if (isPerson) {
            require(chat(chatId).optBoolean("group") && uid.isHex(16))
            "$chatId:$uid"
        } else {
            require(Posts.validCategory(uid))
            uid
        }
    val prefs = data.optJSONObject("prefs") ?: obj().also { data.put("prefs", it) }
    val list = prefs.optJSONArray(key)?.strings()?.filterNot { it == item }?.toMutableList()
        ?: mutableListOf()
    if (enabled) list.add(item)
    prefs.put(key, Arr(list))
}

internal fun Account.markPostsSeen() {
    val prefs = data.optJSONObject("prefs") ?: obj().also { data.put("prefs", it) }
    prefs.put(if (net == "tor") "torPostsSeen" else "postsSeen", now())
}
