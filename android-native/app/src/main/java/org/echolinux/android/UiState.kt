package org.echolinux.android

/**
 * Projection only. Keystore material, MLS snapshots, file keys and push endpoints stay on the
 * serial worker, outside observable Compose state.
 */
internal data class BotCommand(
    val command: String,
    val description: String,
    val botName: String = "",
)

internal data class BotInfoView(
    val description: String,
    val operator: String,
    val domain: String,
    val fingerprint: String,
    val commands: List<BotCommand>,
)

internal data class PollView(
    val options: List<String>,
    val multi: Boolean,
    val votes: Map<String, List<Int>>,
    val ownChoices: List<Int>,
    val closed: Boolean,
)

internal data class PaymentView(
    val amt: Long,
    val cur: String,
    val iban: String,
    val name: String,
    val why: String,
    val status: String,
    val changed: String,
    val paid: Map<String, Long>,
    val ownPaid: Boolean,
)

internal data class LocationView(
    val lat: Double,
    val lon: Double,
    val acc: Int?,
    val until: Long,
    val updated: Long,
    val stopped: Boolean,
)

internal data class CardButton(val label: String, val value: String)

internal data class ChatView(
    val id: String,
    val title: String,
    val net: String,
    val group: Boolean,
    val active: Boolean,
    val ready: Boolean,
    val closed: Boolean,
    val admin: Boolean,
    val number: String,
    val verified: Boolean,
    val invite: String,
    val unread: Int,
    val time: Long,
    val people: List<Person>,
    val messages: List<Line>,
    val notify: Boolean,
    val blocked: Boolean,
    val leaf: String,
    val leaves: Set<String>,
    val verifyAgain: Boolean = false,
    val recovering: Boolean = false,
    val keyExpired: Boolean = false,
    val partial: Boolean = false,
    val older: Boolean = false,
    val me: String = "",
    val creator: String = "",
    val bot: Boolean = false,
    val botInfo: BotInfoView? = null,
    val commands: List<BotCommand> = emptyList(),
) {
    val callable
        get() = active && !blocked && ready && people.size in 2..8 && people.none { it.bot }
}

internal data class Person(
    val id: String,
    val name: String,
    val mine: Boolean,
    val admin: Boolean,
    val bot: Boolean,
    val botInfo: BotInfoView? = null,
)

internal data class DeviceView(
    val id: String,
    val label: String,
    val code: String,
    val offer: String,
    val confirmed: Boolean,
    val incoming: Boolean,
    val count: Int,
)

internal data class Attachment(
    val name: String,
    val mime: String,
    val size: Int,
    val voice: Boolean,
    val seconds: Int,
)

internal data class Line(
    val uid: String,
    val mine: Boolean,
    val sender: String,
    val text: String,
    val time: Long,
    val pending: Boolean,
    val failed: Boolean,
    val delivery: String,
    val deleted: Boolean,
    val edited: Boolean,
    val reply: String,
    val reactions: List<String>,
    val ownReaction: String,
    val file: Attachment?,
    val link: String,
    val expires: Boolean,
    val person: String = "",
    val poll: PollView? = null,
    val pay: PaymentView? = null,
    val loc: LocationView? = null,
    val buttons: List<CardButton> = emptyList(),
    val pressed: String = "",
)

internal data class PostReplyView(
    val id: String,
    val sender: String,
    val by: String,
    val time: Long,
    val mine: Boolean,
    val text: String,
)

internal data class PostReportView(val by: String, val name: String, val reason: String)

internal data class PostTakeView(
    val person: String,
    val name: String,
    val word: String,
    val mine: Boolean,
)

internal data class PostView(
    val chatId: String,
    val groupName: String,
    val uid: String,
    val author: String,
    val sender: String,
    val mine: Boolean,
    val time: Long,
    val visibleAt: Long,
    val category: String,
    val text: String,
    val shareable: Boolean,
    val sharedFrom: String,
    val shareHops: Int,
    val canShare: Boolean,
    val folded: String,
    val pending: Boolean,
    val failed: Boolean,
    val thumb: String,
    val file: Attachment?,
    val takes: List<PostTakeView>,
    val ownTake: String,
    val replies: List<PostReplyView>,
    val reports: List<PostReportView>,
    val admin: Boolean,
)

internal data class MutedAuthorView(
    val chatId: String,
    val groupName: String,
    val person: String,
    val name: String,
)

internal data class Screen(
    val loaded: Boolean = false,
    val locked: Boolean = false,
    val protection: Boolean = false,
    val needsUnlock: Boolean = false,
    val authFailed: Boolean = false,
    val started: Boolean = false,
    val name: String = "",
    val net: String = "tor",
    val chats: List<ChatView> = emptyList(),
    val devices: List<DeviceView> = emptyList(),
    val posts: List<PostView> = emptyList(),
    val newPosts: Boolean = false,
    val hiddenCategories: Set<String> = emptySet(),
    val mutedAuthors: List<MutedAuthorView> = emptyList(),
    val botChecks: Map<String, String> = emptyMap(),
    val canCheckBots: Boolean = false,
    val status: UiText = UiText.Empty,
    val connected: Boolean = false,
    val busy: Boolean = false,
    val push: PushView = PushView(),
)

internal fun Obj.keyExpired(): Boolean {
    if (isAdmin() || optBoolean("closed") || has("left")) return false
    val s = optJSONObject("state") ?: return false
    if (!has("rejoin") && !has("awaitingWelcome")) return false
    val local = s.optLong("epoch", -1L)
    if (local < 0) return false
    val future =
        maxOf(
            optLong("farEpoch", -1L),
            a("future").objects().maxOfOrNull { it.optLong("epoch", -1L) } ?: -1L,
        )
    return future > local + PAST_EPOCHS
}

private fun projectBotInfo(raw: Obj?, botName: String = ""): BotInfoView? {
    if (raw == null) return null
    val cmds =
        raw.optJSONArray("commands")?.objects()?.map {
            BotCommand(it.s("command"), it.s("description"), botName)
        } ?: emptyList()
    return BotInfoView(
        description = raw.s("description"),
        operator = raw.s("operator"),
        domain = raw.s("domain"),
        fingerprint = raw.s("fingerprint"),
        commands = cmds,
    )
}

internal fun Account.project(): Screen {
    val time = now()
    val prefs = data.optJSONObject("prefs")
    val mutedSet = prefs?.optJSONArray("postsMuted")?.strings()?.toSet().orEmpty()
    val hiddenCats = prefs?.optJSONArray("postsHiddenTypes")?.strings()?.toSet().orEmpty()
    val postsSeen = prefs?.optLong(if (net == "tor") "torPostsSeen" else "postsSeen", 0L) ?: 0L
    val feed = mutableListOf<PostView>()
    var unreadPosts = false
    val chatById = mutableMapOf<String, ChatView>()

    val chats =
        chats
            .map { c ->
                val s = c.optJSONObject("state")
                val me = s?.let { Mls.self(it).s("person") }.orEmpty()
                val creator =
                    s?.let { runCatching { Mls.member(it, c.getInt("admin")).s("person") }.getOrNull() }
                        .orEmpty()
                val people =
                    if (s == null) emptyList()
                    else
                        Mls.members(s)
                            .groupBy { it.s("person") }
                            .map { (key, list) ->
                                val member = list.first()
                                val bInfo =
                                    if (member.optBoolean("bot"))
                                        projectBotInfo(member.optJSONObject("botInfo"), member.s("name"))
                                    else null
                                Person(
                                    key,
                                    member.s("name"),
                                    key == me,
                                    list.any { it.getInt("index") == c.getInt("admin") },
                                    member.optBoolean("bot"),
                                    bInfo,
                                )
                            }
                val isGroup = c.optBoolean("group")
                val botPerson = if (!isGroup) people.firstOrNull { it.bot && !it.mine } else null
                val isBotChat =
                    if (botPerson != null) true else (!isGroup && c.optBoolean("bot"))
                val chatBotInfo =
                    botPerson?.botInfo
                        ?: if (!isGroup) projectBotInfo(c.optJSONObject("botInfo"), c.s("title")) else null
                val botCommands =
                    people
                        .filter { it.bot && !it.mine }
                        .flatMap { it.botInfo?.commands.orEmpty() }

                val lines =
                    c.history()
                        .sortedWith(byTime)
                        .map { m ->
                            val reactions = m.optJSONObject("reactions") ?: Obj()
                            val pollView =
                                m.optJSONObject("poll")?.let { po ->
                                    val votesObj = po.optJSONObject("votes") ?: Obj()
                                    val votesMap =
                                        votesObj.namesList().associateWith { voter ->
                                            val arr = votesObj.optJSONArray(voter)
                                            if (arr == null) emptyList()
                                            else (0 until arr.length()).map { arr.optInt(it) }
                                        }
                                    PollView(
                                        options = po.optJSONArray("options")?.strings().orEmpty(),
                                        multi = po.optBoolean("multi"),
                                        votes = votesMap,
                                        ownChoices = votesMap[me].orEmpty(),
                                        closed = po.optBoolean("closed"),
                                    )
                                }
                            val payView =
                                m.optJSONObject("pay")?.let { py ->
                                    val paidObj = py.optJSONObject("paid") ?: Obj()
                                    val paidMap =
                                        paidObj.namesList().associateWith { paidObj.optLong(it) }
                                    PaymentView(
                                        amt = py.optLong("amt"),
                                        cur = py.s("cur"),
                                        iban = py.s("iban"),
                                        name = py.s("name"),
                                        why = py.s("why"),
                                        status = py.s("st"),
                                        changed = py.s("changed"),
                                        paid = paidMap,
                                        ownPaid = paidMap.containsKey(me),
                                    )
                                }
                            val locView =
                                m.optJSONObject("loc")?.let { lo ->
                                    LocationView(
                                        lat = lo.optDouble("lat"),
                                        lon = lo.optDouble("lon"),
                                        acc = if (lo.has("acc")) lo.optInt("acc") else null,
                                        until = lo.optLong("until"),
                                        updated = lo.optLong("updated"),
                                        stopped = lo.optBoolean("stopped"),
                                    )
                                }
                            val buttons =
                                m.optJSONArray("buttons")?.let { arr ->
                                    (0 until arr.length()).mapNotNull { i ->
                                        val pair = arr.optJSONArray(i) ?: return@mapNotNull null
                                        if (pair.length() == 2)
                                            CardButton(pair.optString(0), pair.optString(1))
                                        else null
                                    }
                                } ?: emptyList()
                            Line(
                                m.s("uid"),
                                m.optBoolean("mine"),
                                m.s("sender"),
                                m.s("text"),
                                m.optLong("ts"),
                                m.optBoolean("pending") || m.has("event"),
                                m.optBoolean("failed"),
                                m.s("delivery"),
                                m.optBoolean("deleted"),
                                m.has("editedAt"),
                                m.s("reply"),
                                reactions.namesList().map { reactions.s(it) },
                                reactions.s(me),
                                m.optJSONObject("file")?.let { f ->
                                    Attachment(
                                        f.s("name").clean(180),
                                        f.s("mime").clean(64),
                                        f.optInt("size"),
                                        f.optBoolean("voice"),
                                        f.optInt("dur"),
                                    )
                                },
                                m.s("link"),
                                m.has("expires"),
                                person = m.s("person"),
                                poll = pollView,
                                pay = payView,
                                loc = locView,
                                buttons = buttons,
                                pressed = m.s("pressed"),
                            )
                        }
                val view =
                    ChatView(
                        c.s("id"),
                        c.s("title"),
                        c.s("net"),
                        isGroup,
                        active(c) && !c.has("left"),
                        s != null && !c.has("left"),
                        c.optBoolean("closed") || c.has("left"),
                        c.isAdmin(),
                        s?.s("number").orEmpty(),
                        c.optBoolean("verified"),
                        c.s("link"),
                        c.optInt("unread"),
                        lines.lastOrNull()?.time ?: c.optLong("created"),
                        people,
                        lines,
                        c.optBoolean("notify"),
                        c.has("revoking") ||
                            c.has("awaitingWelcome") ||
                            c.has("rejoin") ||
                            c.optBoolean("verifyAgain"),
                        s?.let { Mls.self(it).s("id") }.orEmpty(),
                        s?.let { Mls.members(it).map { m -> m.s("id") }.toSet() }.orEmpty(),
                        verifyAgain = c.optBoolean("verifyAgain"),
                        recovering = c.has("awaitingWelcome") || c.has("rejoin"),
                        keyExpired = c.keyExpired(),
                        partial = c.optBoolean("partial") || c.has("retryEvents"),
                        older = c.s("id") in more,
                        me = me,
                        creator = creator,
                        bot = isBotChat,
                        botInfo = chatBotInfo,
                        commands = botCommands,
                    )
                chatById[view.id] = view

                if (isGroup && canSend(c) && s != null) {
                    val isCreatorMe = creator.isNotEmpty() && creator == me
                    for (post in c.posts()) {
                        if (post.optBoolean("deleted") || post.optBoolean("hidden")) continue
                        if (time - post.optLong("ts") > Posts.LIFETIME_MS) continue
                        val author = post.s("author")
                        if ("${c.s("id")}:$author" in mutedSet) continue
                        val visibleAt = Posts.visibleAt(post)
                        if (visibleAt > time) continue
                        val arrived = post.optLong("arrived", post.optLong("ts"))
                        if (!post.optBoolean("mine") && maxOf(visibleAt, arrived) > postsSeen) {
                            unreadPosts = true
                        }
                        val takesObj = post.optJSONObject("takes") ?: Obj()
                        val takeHist = post.optJSONObject("takeHistory") ?: Obj()
                        val ownTake = takesObj.s(me)
                        val takeViews =
                            takesObj.namesList().mapNotNull { who ->
                                val word = takesObj.s(who)
                                if (who != me && (word == "aggressive" || word == "dubious"))
                                    return@mapNotNull null
                                PostTakeView(
                                    person = who,
                                    name =
                                        if (who == me) ""
                                        else takeHist.optJSONObject(who)?.s("name").orEmpty().ifEmpty { "?" },
                                    word = word,
                                    mine = who == me,
                                )
                            }
                        val replyViews =
                            post.optJSONArray("replies")?.objects()?.map { r ->
                                PostReplyView(
                                    id = r.optJSONObject("ref")?.asUid() ?: r.s("id"),
                                    sender = r.s("sender").ifEmpty { "?" },
                                    by = r.s("by"),
                                    time = r.optLong("ts"),
                                    mine = r.optBoolean("mine"),
                                    text = r.s("text"),
                                )
                            } ?: emptyList()
                        val reportViews =
                            if (isCreatorMe)
                                post.optJSONArray("reports")?.objects()?.map { rep ->
                                    PostReportView(rep.s("by"), rep.s("name"), rep.s("r"))
                                } ?: emptyList()
                            else emptyList()
                        val share = post.optJSONObject("share")
                        feed.add(
                            PostView(
                                chatId = c.s("id"),
                                groupName = c.s("title"),
                                uid = post.s("uid"),
                                author = author,
                                sender = post.s("sender"),
                                mine = post.optBoolean("mine"),
                                time = post.optLong("ts"),
                                visibleAt = visibleAt,
                                category = post.s("category").ifEmpty { "news" },
                                text = post.s("text"),
                                shareable = post.optBoolean("shareable"),
                                sharedFrom = share?.s("n").orEmpty(),
                                shareHops = share?.optInt("h", 0) ?: 0,
                                canShare = Posts.canShare(post),
                                folded = Posts.folded(post, creator),
                                pending = post.has("event"),
                                failed = post.optBoolean("failed"),
                                thumb = post.s("thumb"),
                                file =
                                    post.optJSONObject("file")?.let { f ->
                                        Attachment(
                                            f.s("name").clean(180),
                                            f.s("mime").clean(64),
                                            f.optInt("size"),
                                            false,
                                            0,
                                        )
                                    },
                                takes = takeViews,
                                ownTake = ownTake,
                                replies = replyViews,
                                reports = reportViews,
                                admin = isCreatorMe,
                            )
                        )
                    }
                }
                view
            }
            .sortedWith(compareByDescending<ChatView> { it.active }.thenByDescending { it.time })

    feed.sortByDescending { it.visibleAt }

    val mutedAuthors =
        mutedSet.mapNotNull { entry ->
            val chatId = entry.substringBefore(':', "")
            val personId = entry.substringAfter(':', "")
            val group = chatById[chatId] ?: return@mapNotNull null
            val personName = group.people.firstOrNull { it.id == personId }?.name ?: "?"
            MutedAuthorView(chatId, group.title, personId, personName)
        }

    val devices =
        devicesForNetwork().map { d ->
            val code = if (!d.optBoolean("confirmed") && d.has("key")) d.linkCode() else ""
            DeviceView(
                d.s("id"),
                d.s("label"),
                code,
                d.s("offer"),
                d.optBoolean("confirmed"),
                d.optBoolean("new"),
                d.o("keys").length(),
            )
        }
    return Screen(
        loaded = true,
        name = name,
        net = net,
        chats = chats,
        devices = devices,
        posts = feed,
        newPosts = unreadPosts,
        hiddenCategories = hiddenCats,
        mutedAuthors = mutedAuthors,
    )
}
