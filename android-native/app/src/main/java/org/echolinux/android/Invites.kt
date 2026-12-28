package org.echolinux.android

/**
 * The link is a capability. Only advertise the short-lived rendezvous tag on relays. No
 * subscription, gateway address or push setting goes in it.
 */
internal object Invites {
    // One bit for each relay.
    private fun mask(hosts: List<String>) = hosts.sumOf { 1 shl Wire.knownRelays.indexOf(it) }

    private val regularMask = mask(Wire.relays)

    // github.io is the old address of the web client. Its links are still in use, and the desktop
    // accepts them too. The manifest doesn't declare that host, so they come by paste, QR or Share.
    private val link =
        Regex(
            """^(?:(?:https://(?:elixirecho\.org/app|leag1234\.github\.io/echo-app/app)/?)?#?i=)?([a-zA-Z0-9_-]{16,})(?:&c=[0-9a-f]{24,64})?$"""
        )

    /** The result has "onion" if the link names only .onion relays and so needs Tor mode. */
    fun parse(raw: String): Obj {
        require(raw.length <= 4096)
        val data = requireNotNull(link.matchEntire(raw.trim())).groupValues[1].unUrl()
        if (data.first() == '{'.code.toByte()) {
            val o = parseObj(data.decodeToString())
            require(o.getInt("v") in 1..2)
            val hosts = o.a("r").strings()
            val regular = hosts.any { it in Wire.relays }
            require(regular || hosts.any { it in Wire.onions })
            val secret = o.s("s").unUrl()
            val fp = o.s("f").unUrl()
            require(secret.size == 16 && fp.size == 16)
            return obj(
                "suite" to if (o.getInt("v") == 2) Wire.PQ else Wire.CLASSIC,
                "name" to o.s("n").clean(),
                "secret" to secret.b64(),
                "fp" to fp.b64(),
                "bot" to o.optBoolean("bot"),
                "onion" to if (regular) null else true,
            )
        }
        val tag = data[0].toInt() and 0xff
        require(data.size in 34..58 && tag in 2..5)
        val relays = data[33].toInt()
        return obj(
            "suite" to if (tag >= 4) Wire.PQ else Wire.CLASSIC,
            "secret" to data.copyOfRange(1, 17).b64(),
            "fp" to data.copyOfRange(17, 33).b64(),
            "name" to data.decodeToString(34, data.size, true).clean(),
            "bot" to ((tag and 1) == 1),
            "onion" to if (relays == 0 || relays and regularMask != 0) null else true,
        )
    }

    /** In Tor mode the link also names the .onion relays, which Tor Browser needs. */
    fun make(name: String, key: ByteArray, suite: Int, tor: Boolean = false): String {
        var nick = name.clean()
        while (nick.toByteArray().size > 24) nick =
            nick.dropLast(1).dropLastWhile { it.isHighSurrogate() }
        val data =
            byteArrayOf(if (suite == Wire.PQ) 4 else 2) +
                randomBytes(16) +
                key.sha().copyOf(16) +
                (if (tor) mask(Wire.knownRelays) else regularMask).toByte() +
                nick.toByteArray()
        return Wire.BASE + "#i=" + data.url64()
    }

    fun signed(inv: Obj, purpose: String, data: String): ByteArray {
        val channel =
            when (purpose) {
                "hello" -> "hello"
                "welcome-back" -> "join"
                else -> "welcome"
            }
        return ("oc/v1/$purpose|" + Wire.tag(inv.bin("secret"), channel) + "|" + data).toByteArray()
    }

    fun verify(inv: Obj, body: Obj, purpose: String, data: String) {
        if (purpose != "welcome-back")
            require(body.bin("spk").sha().copyOf(16).b64() == inv.s("fp"))
        Mls.verify(inv.getInt("suite"), body.s("spk"), signed(inv, purpose, data), body.s("sig"))
    }

    fun hello(inv: Obj, keys: Obj, groupName: String?): Obj {
        val body = obj("n" to inv.s("name"))
        val publicKey =
            if (groupName == null) {
                body.put("k", keys.s("kp"))
                keys.s("key")
            } else {
                body.put("g", obj("name" to groupName, "ap" to 0)).put("t", now())
                Mls.self(keys).s("key")
            }
        val encoded = body.toString()
        return obj(
            "h" to encoded,
            "spk" to publicKey,
            "sig" to Mls.sign(keys, signed(inv, "hello", encoded)),
        )
    }

    fun readHello(inv: Obj, body: Obj): Obj {
        verify(inv, body, "hello", body.s("h"))
        val h = parseObj(body.s("h"))
        // The web client writes null for what this hello does not have.
        h.namesList().filter(h::isNull).forEach(h::remove)
        if (!inv.optBoolean("bot") && h.has("k"))
            require(Mls.inspect(inv.getInt("suite"), h.s("k")).s("key") == body.s("spk"))
        return h
    }
}

private fun Account.offer(chat: Obj, channel: String, payload: Obj) {
    val secret = chat.o("invite").bin("secret")
    queue(chat, Wire.tag(secret, channel), Wire.seal(secret, channel, payload))
}

internal fun Account.newDirect(label: String, suite: Int = Wire.PQ): Obj {
    val chat = newChat(label.clean(), false)
    chat.put("keys", Mls.identity(name, suite))
    createInvite(chat)
    return chat
}

internal fun Account.newGroup(title: String): Obj {
    require(title.clean(60).isNotEmpty())
    val chat = newChat(title.clean(60), true)
    Mls.install(chat, Mls.create(Mls.identity(name)))
    chat.put("tag", randomBytes(16).hex())
    return chat
}

internal fun Account.createInvite(chat: Obj): String {
    require(active(chat))
    val group = chat.optBoolean("group")
    val keys = if (group) chat.o("state") else chat.o("keys")
    if (group) require(keys.getInt("me") == chat.getInt("admin"))
    val key = if (group) Mls.self(keys).bin("key") else keys.bin("key")
    val link = Invites.make(name, key, keys.getInt("suite"), net == "tor")
    val inv = Invites.parse(link)
    chat.put("invite", inv).put("link", link).put("out", true)
    offer(chat, "hello", Invites.hello(inv, keys, if (group) chat.s("title") else null))
    return link
}

/** The chat that this link has opened before, in any network. */
internal fun Account.opened(link: String): Obj? {
    val source = Invites.parse(link).bin("secret").sha().hex()
    return chats.firstOrNull { it.s("source") == source && !it.optBoolean("closed") }
}

// A normal join without a preview works when the original hello has expired.
// If the signed hello is already available, use Echo's single-roundtrip Welcome.
internal fun Account.accept(link: String, preview: Obj? = null): Obj {
    val inv = Invites.parse(link)
    require(net == "tor" || !inv.optBoolean("onion"))
    val secret = inv.bin("secret")
    val source = secret.sha().hex()
    require(
        chats.none {
            it.s("source") == source || it.optJSONObject("invite")?.s("secret") == inv.s("secret")
        }
    )
    val hello = preview?.let { Invites.readHello(inv, it) }
    val keys = Mls.identity(name, inv.getInt("suite"))
    val title = hello?.optJSONObject("g")?.s("name") ?: inv.s("name")
    val chat = newChat(title.clean(60), hello?.has("g") == true)
    chat.put("invite", inv).put("source", source).put("out", false).put("keys", keys)
    if (inv.optBoolean("bot")) chat.put("bot", true)
    if (hello != null) receiveHello(chat, preview)
    if (hello != null && !inv.optBoolean("bot") && hello.has("k") && !hello.has("g")) {
        val next = Mls.commit(Mls.create(keys), listOf(hello.s("k")))
        val signed = next.bin("welcome").sha().hex() + "|" + name
        offer(
            chat,
            "join",
            obj(
                "z" to 1,
                "n" to name,
                "w" to next.s("welcome"),
                "spk" to keys.s("key"),
                "sig" to Mls.sign(next, Invites.signed(inv, "welcome-back", signed)),
            ),
        )
        activate(chat, next, 0)
        chat.remove("invite")
    } else {
        offer(chat, "join", obj("n" to name, "kp" to keys.s("kp")))
    }
    return chat
}

private fun Account.receiveHello(chat: Obj, body: Obj) {
    val inv = chat.o("invite")
    val h = Invites.readHello(inv, body)
    h.optJSONObject("b")?.let { b ->
        Bot.info(b, inv.bin("fp"))?.let { info ->
            chat.put("bot", true).put("botInfo", info)
        }
    }
    // Once joined, only the Welcome tells whether this is a group.
    if (h.has("g") && !chat.has("nameV") && !chat.has("state")) {
        chat.put("title", h.o("g").s("name").clean(60)).put("group", true)
    } else if (h.has("m") && !chat.optBoolean("group")) {
        val first = h.o("m")
        if (
            first.s("text").isNotBlank() &&
                first.s("id").length in 1..32 &&
                first.s("id").isHex(first.s("id").length)
        ) {
            chat.put(
                "first",
                obj(
                    "id" to first.s("id"),
                    "text" to first.s("text").take(10000),
                    "ts" to first.sentAt(),
                ),
            )
            if (chat.has("state")) addFirst(chat)
        }
    }
    chat.put("helloSeen", true)
}

private fun Account.addFirst(chat: Obj) {
    val first = chat.remove("first") as? Obj ?: return
    if (chat.optBoolean("group")) return
    val state = chat.o("state")
    val peer =
        Mls.members(state).firstOrNull { it.s("person") != Mls.self(state).s("person") } ?: return
    applyPayload(chat, peer, first)
    // The signed hello can arrive after a locally queued reply.
    val firstUid = peer.s("id") + ":" + first.s("id")
    chat.put("messages", Arr(chat.history().sortedBy { it.s("uid") != firstUid }))
}

private fun Account.activate(chat: Obj, state: Obj, admin: Int) {
    Mls.install(chat, state, admin)
    require(chats.none { it !== chat && it.s("tag") == chat.s("tag") })
    addFirst(chat)
    for (item in chat.a("messages").objects().filter { it.optBoolean("pending") }) {
        val payload =
            obj("id" to item.s("id"), "text" to item.s("text"), "ts" to item.getLong("ts"))
        val me = Mls.self(chat.o("state"))
        updateLine(chat, item) { line ->
            line.remove("pending")
            line
                .put("uid", me.s("id") + ":" + item.s("id"))
                .put("person", me.s("person"))
                .put("sender", me.s("name"))
                .put("event", transmit(chat, payload))
        }
    }
}

internal fun Account.handleInvite(chat: Obj, channel: String, envelope: String) {
    val inv = chat.o("invite")
    val b = Wire.open(inv.bin("secret"), channel, envelope)
    when (channel) {
        "hello" -> {
            receiveHello(chat, b)
            if (chat.has("state")) {
                chat.remove("invite")
                chat.remove("inviteUntil")
            }
        }
        "join" -> {
            require(chat.optBoolean("out") && chat.has("link"))
            val group = chat.optBoolean("group")
            if (b.optInt("z") == 1) {
                require(!group)
                Invites.verify(inv, b, "welcome-back", b.bin("w").sha().hex() + "|" + b.s("n"))
                val state = Mls.join(chat.o("keys"), b.s("w"))
                require(
                    state.getInt("me") == 1 &&
                        Mls.members(state).size == 2 &&
                        Mls.member(state, 0).s("key") == b.s("spk")
                )
                activate(chat, state, 0)
            } else {
                val state = if (group) chat.o("state") else Mls.create(chat.o("keys"))
                require(state.getInt("me") == chat.optInt("admin"))
                val hash = b.bin("kp").sha().hex()
                val next = Mls.commit(state, listOf(b.s("kp")))
                val meta = obj("n" to name)
                if (group)
                    meta
                        .put("g", obj("name" to chat.s("title"), "tag" to chat.s("tag")))
                        .put("a", chat.getInt("admin"))
                val text = next.bin("welcome").sha().hex() + "|" + hash + "|" + meta
                offer(
                    chat,
                    "welcome",
                    obj(
                        "w" to next.s("welcome"),
                        "m" to meta.toString(),
                        "sig" to Mls.sign(next, Invites.signed(inv, "welcome", text)),
                        "spk" to Mls.self(next).s("key"),
                        "kpHash" to hash,
                    ),
                )
                if (group) queue(chat, chat.s("tag"), next.s("body"))
                activate(chat, next, chat.optInt("admin"))
            }
            chat.remove("invite")
            chat.remove("link")
        }
        "welcome" -> {
            val keys = chat.o("keys")
            val hash = keys.bin("kp").sha().hex()
            require(b.s("kpHash") == hash)
            if (b.has("refused")) {
                Invites.verify(inv, b, "refused", hash)
                chat.put("closed", true)
                chat.remove("invite")
                chat.remove("keys")
                return
            }
            Invites.verify(inv, b, "welcome", b.bin("w").sha().hex() + "|" + hash + "|" + b.s("m"))
            val meta = parseObj(b.s("m"))
            val group = meta.has("g")
            val state = Mls.join(keys, b.s("w"))
            val admin = if (group) meta.optInt("a") else 0
            require(state.getInt("me") != admin && Mls.member(state, admin).s("key") == b.s("spk"))
            if (group) {
                val groupTag = meta.o("g").s("tag")
                // A group stays in the network where we joined it, even if this chat is closed.
                require(groupTag !in foreignTags())
                chats
                    .firstOrNull {
                        it !== chat &&
                            it.s("tag") == groupTag &&
                            !it.isAdmin() &&
                            (it.has("rejoin") || it.has("awaitingWelcome"))
                    }
                    ?.let(::close)
                chat
                    .put("group", true)
                    .put("tag", groupTag)
                    .put("title", meta.o("g").s("name").clean(60))
            } else {
                require(Mls.members(state).size == 2 && state.getInt("me") == 1)
                chat.put("group", false)
            }
            activate(chat, state, admin)
            if (group || chat.optBoolean("helloSeen")) {
                chat.remove("invite")
                chat.remove("inviteUntil")
            } else {
                chat.put("inviteUntil", now() + 5 * 60_000L)
            }
        }
    }
}
