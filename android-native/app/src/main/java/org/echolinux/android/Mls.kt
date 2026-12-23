package org.echolinux.android

/**
 * Only locally persisted MLS snapshots enter this interface. Peers supply wire messages and key
 * packages. Each operation returns a candidate for the caller to save in the same transaction as
 * its history, inbox and outbox changes.
 */
internal const val PAST_EPOCHS = 4

internal object Mls {
    fun identity(name: String, suite: Int = Wire.PQ): Obj =
        Native.run(
            "generate",
            "suite" to suite,
            "credential" to obj("n" to name.clean(), "d" to id()).bytes().b64(),
        )

    fun inspect(suite: Int, kp: String) = Native.run("package", "suite" to suite, "kp" to kp)

    private fun withKeys(op: String, keys: Obj, vararg args: Pair<String, Any?>) =
        Native.run(
            op,
            "suite" to keys.getInt("suite"),
            "kp" to keys.getString("kp"),
            "secret" to keys.getString("secret"),
            *args,
        )

    private fun op(op: String, state: Obj, vararg args: Pair<String, Any?>) =
        Native.run(op, "snapshot" to state.getString("snapshot"), *args)

    fun sign(keys: Obj, data: ByteArray): String {
        val sig =
            if (keys.has("snapshot")) op("sign", keys, "data" to data.b64())
            else withKeys("sign", keys, "data" to data.b64())
        return sig.getString("sig")
    }

    fun verify(suite: Int, key: String, data: ByteArray, sig: String) {
        Native.run("verify", "suite" to suite, "key" to key, "data" to data.b64(), "sig" to sig)
    }

    fun create(keys: Obj) = withKeys("create", keys)

    fun join(keys: Obj, welcome: String) = withKeys("join", keys, "welcome" to welcome)

    fun export(state: Obj, label: String) =
        op("export", state, "label" to "oc/v1/$label").bin("secret")

    fun commit(
        state: Obj,
        add: List<String> = emptyList(),
        remove: List<Int> = emptyList(),
        aad: String? = null,
    ): Obj {
        val out =
            op(
                "commit",
                state,
                "add" to Arr(add),
                "remove" to Arr(remove),
                "aad" to aad?.toByteArray()?.b64(),
            )
        return out
    }

    fun device(state: Obj, label: String): Obj {
        val me = self(state)
        require(me.s("person") == me.s("id") && !me.optBoolean("bot"))
        val cred = parseObj(me.bin("credential").decodeToString())
        cred
            .put("d", id())
            .put("dv", label.clean(30))
            .put("o", ref(state.getInt("suite"), me.bin("key")))
        return op("device", state, "credential" to cred)
    }

    fun renew(state: Obj) = op("renew", state)

    fun protect(state: Obj, payload: Obj): String {
        val clear = payload.bytes()
        require(clear.size <= 93000)
        val out = op("protect", state, "data" to clear.b64())
        state.put("snapshot", out.getString("snapshot"))
        return out.getString("body")
    }

    fun sealFor(state: Obj, recipient: Int, label: String, body: Obj): Obj {
        val clear = body.bytes()
        require(clear.isNotEmpty() && clear.size < 2200)
        return op(
            "sealFor",
            state,
            "recipient" to recipient,
            "label" to label,
            "data" to clear.b64(),
        )
    }

    fun openFrom(state: Obj, sender: Int, label: String, box: Obj): Obj? {
        val out = op("openFrom", state, "sender" to sender, "label" to label, "box" to box)
        val plain = out.s("plaintext")
        if (plain.isEmpty()) return null
        return runCatching {
            parseObj(plain.un64().decodeToString(throwOnInvalidSequence = true), 4096)
        }
            .getOrNull()
    }

    fun receive(
        state: Obj,
        admin: Int,
        body: String,
        past: Obj,
        allowGap: Boolean = false,
        ordered: Boolean = false,
        held: Boolean = false,
    ) =
        op(
            "receive",
            state,
            "admin" to admin,
            "body" to body,
            "past" to past,
            "allowGap" to allowGap,
            "ordered" to ordered,
            "held" to held,
        )

    fun reader(state: Obj) = op("reader", state).getString("reader")

    fun members(state: Obj) = state.a("members").objects()

    fun member(state: Obj, i: Int) = members(state).single { it.getInt("index") == i }

    fun self(state: Obj) = member(state, state.getInt("me"))

    fun ref(suite: Int, key: ByteArray) = (if (suite == Wire.PQ) key.sha() else key).hex()

    fun roster(state: Obj, admin: Int) {
        val peers = members(state)
        val suite = state.getInt("suite")
        val creds = peers.associateWith { parseObj(it.bin("credential").decodeToString(), 65536) }
        val byRef = peers.associateBy { ref(suite, it.bin("key")) }
        require(peers.map { it.bin("key").hex().take(16) }.distinct().size == peers.size)
        member(state, admin)
        val keys = sortedSetOf<String>()
        for ((m, c) in creds) {
            val owner = byRef[c.s("o")]
            val principal =
                if (owner != null && owner !== m && !creds.getValue(owner).has("o")) {
                    val data = "oc/v1/device|" + state.s("gid") + "|" + m.bin("key").hex()
                    if (
                        runCatching {
                                verify(suite, owner.s("key"), data.toByteArray(), c.s("c"))
                            }
                            .isSuccess
                    )
                        owner
                    else m
                } else m
            val pub = principal.bin("key").hex()
            keys.add(pub)
            val person = creds.getValue(principal)
            val botInfo =
                person.optJSONObject("b")?.let { b ->
                    Bot.info(b, principal.bin("key").sha().copyOf(16))
                }
            m.put("id", m.bin("key").hex().take(16))
                .put("person", pub.take(16))
                .put("name", person.s("n").clean().ifBlank { "?" })
                .put("bot", botInfo != null)
                .put("device", if (m === principal) "" else c.s("dv").clean(30))
            if (botInfo != null) m.put("botInfo", botInfo) else m.remove("botInfo")
        }
        val digest =
            ("oc/v1/safety|" + state.s("gid") + "|" + keys.joinToString("|")).toByteArray().sha()
        state.put("number", Wire.number(digest)).put("digest", digest.hex())
    }

    fun install(chat: Obj, next: Obj, admin: Int = chat.optInt("admin")) {
        val old = chat.optJSONObject("state")
        if (old != null) {
            require(old.s("gid") == next.s("gid") && old.getLong("epoch") < next.getLong("epoch"))
            chat.updateWake(old, next)
        }
        val state = obj()
        for (k in listOf("suite", "me", "gid", "epoch", "snapshot", "members")) state.put(
            k,
            next.get(k),
        )
        roster(state, admin)
        if (old != null) {
            // The safety digest covers full signing keys of people, folding in certified devices.
            if (old.s("digest") != state.s("digest")) {
                require(chat.optBoolean("group"))
                if (chat.optBoolean("verified")) chat.put("verifyAgain", true)
                chat.remove("verified")
            }
            val past = chat.o("past")
            if (next.has("reader")) past.put(old.getLong("epoch").toString(), next.s("reader"))
            past.namesList().sortedByDescending { it.toLong() }.drop(PAST_EPOCHS).forEach {
                past.remove(it)
            }
        }
        chat.remove("renewal")
        chat.remove("renewals")
        chat.remove("awaitingWelcome")
        chat.remove("farEpoch")
        if (chat.a("future").length() == 0) {
            chat.remove("behind")
            chat.remove("rejoin")
        }
        chat.put("state", state).put("admin", admin)
        if (!chat.has("tag")) chat.put("tag", export(state, "nostr-tag").hex())
        require(chat.s("tag").isHex(32))
        if (!chat.optBoolean("group")) {
            val other = members(state).firstOrNull { it.s("person") != self(state).s("person") }
            if (other != null) chat.put("title", other.s("name"))
        }
        chat.remove("keys")
        if (!chat.optBoolean("group") || !chat.optBoolean("out")) chat.remove("link")
        chat.remove("waiting")
        chat.put("rotated", now())
    }
}
