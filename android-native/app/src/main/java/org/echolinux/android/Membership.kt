package org.echolinux.android

private fun certKey(state: Obj, key: String, cert: Obj): String {
    val target = cert.s("k")
    require(target.isHex(2 * key.un64().size) && key.un64().hex() != target)
    Mls.verify(
        state.getInt("suite"),
        key,
        ("oc/v1/admin|" + state.s("gid") + "|" + target).toByteArray(),
        cert.s("s"),
    )
    return target.fromHex().b64()
}

internal fun Arr.appendCert(cert: Obj) {
    val sig = cert.s("s")
    if (objects().any { it.s("s") == sig }) return
    bounded(obj("k" to cert.s("k"), "s" to sig), 20)
}

internal fun Account.installCommit(c: Obj, next: Obj) {
    val old = c.o("state")
    var admin = c.getInt("admin")
    if (next.s("aad").isNotEmpty()) {
        require(c.optBoolean("group"))
        val cert = Wire.open(Mls.export(old, "ctl"), "admin", next.bin("aad").decodeToString())
        val key = certKey(old, Mls.member(old, admin).s("key"), cert)
        admin = cert.getInt("l")
        require(Mls.member(next, admin).s("key") == key)
        c.a("certs").appendCert(cert)
    }
    Mls.install(c, next, admin)
    if (!c.isAdmin() && c.optBoolean("out")) {
        c.remove("invite")
        c.remove("link")
    }
    retryMembership(c)
}

internal fun Account.renameGroup(c: Obj, title: String) {
    val name = title.clean(60)
    require(writable(c) && c.isAdmin() && c.optBoolean("group") && name.isNotBlank())
    val version = maxOf(now(), c.optLong("nameV") + 1)
    transmit(c, obj("t" to "gname", "n" to name, "v" to version))
    c.put("nameV", version).put("title", name)
}

internal fun Account.leaveGroup(c: Obj) {
    require(writable(c) && c.optBoolean("group"))
    val state = c.o("state")
    val me = Mls.self(state)
    // Any device may ask: this is how a person removes a lost main device
    // without help. The administrator's own device can't be removed this way.
    require(Mls.member(state, c.getInt("admin")).s("person") != me.s("person"))
    requestChange(c, obj("type" to "leave", "target" to me.bin("key").hex()))
    c.put("left", true).put("past", obj())
    c.remove("notify")
    c.remove("invite")
    c.remove("link")
}

internal fun Account.handOver(c: Obj, person: String) {
    require(writable(c) && c.isAdmin() && c.optBoolean("group"))
    val state = c.o("state")
    val target = Mls.members(state).first { it.s("id") == person && it.s("person") == person }
    val key = target.bin("key").hex()
    require(target.getInt("index") != state.getInt("me") && !target.optBoolean("bot"))
    val cert =
        obj(
            "l" to target.getInt("index"),
            "k" to key,
            "s" to
                Mls.sign(
                    state,
                    ("oc/v1/admin|" + state.s("gid") + "|" + key).toByteArray(),
                ),
        )
    val aad = Wire.seal(Mls.export(state, "ctl"), "admin", cert)
    val change = Mls.commit(state, aad = aad)
    queue(c, c.s("tag"), change.s("body"))
    change.put("aad", aad.toByteArray().b64())
    installCommit(c, change)
}

private fun signedRequest(s: Obj, r: Obj): ByteArray {
    val type = r.s("type")
    if (type == "rejoin") {
        val head = "oc/v1/rejoin|" + s.s("gid") + "|" + r.s("wt") + "|" + r.s("wk") + "|"
        return head.toByteArray() + r.bin("kp")
    }
    var data =
        "oc/v1/" + type + "|" + s.s("gid") + "|" + s.getLong("epoch") + "|" + r.getInt("leaf")
    if (type == "leave") return data.toByteArray()
    if (type == "device-remove") return (data + "|" + r.s("target")).toByteArray()
    require(type == "device-add" || type == "rekey")
    if (type == "device-add") data += "|" + r.s("wt") + "|" + r.s("wk")
    return (data + "|").toByteArray() + r.bin("kp")
}

private fun Account.publishChange(c: Obj, req: Obj) {
    val s = c.o("state")
    val body = req.copy().put("leaf", s.getInt("me")).put("epoch", s.getLong("epoch").toString())
    body.put("sig", Mls.sign(s, signedRequest(s, body)))
    if (c.isAdmin()) applyRequest(c, body, true)
    else {
        // A full outbox must not keep a revoked device in the chat. Requests
        // for past epochs are useless, so at most one per device is queued.
        val removal = req.s("type") == "device-remove"
        if (removal) unqueue(c, "removing", req.s("target"))
        val content = Wire.seal(Mls.export(s, "ctl"), "rekey", body)
        queue(c, c.controlTag(), content, urgent = removal)
        val item = data.a("queue").objects().last()
        if (removal) item.put("removing", req.s("target"))
        if (req.s("type") == "device-add") item.put("adding", req.s("key"))
    }
}

internal fun Account.requestChange(c: Obj, req: Obj) {
    require(active(c) && c.has("state"))
    if (!c.isAdmin() && req.s("type") in listOf("device-remove", "device-add", "leave")) {
        val pending = c.optJSONArray("requests") ?: arr().also { c.put("requests", it) }
        // Removals of devices that were never added wait for the next epoch.
        // They must not prevent other removals or leaving the group.
        require(
            req.s("type") == "device-remove" ||
                pending.objects().count { it.s("type") != "device-remove" } < 12
        )
        pending.put(req.put("at", now()))
    }
    publishChange(c, req)
}

private fun Account.retryMembership(c: Obj) {
    val pending = c.optJSONArray("requests") ?: return
    for (i in pending.length() - 1 downTo 0) {
        val req = pending.getJSONObject(i)
        val at = req.optLong("at")
        if (req.s("type") != "device-remove" && at > 0 && now() - at >= 30L * 86400_000L) {
            pending.remove(i)
            continue
        }
        val keys = Mls.members(c.o("state")).map { it.bin("key").hex() }
        val done =
            if (req.s("type") == "device-add") req.s("key") in keys else req.s("target") !in keys
        if (done) {
            pending.remove(i)
            continue
        }
        if (c.isAdmin() && req.s("type") == "leave") {
            // A simultaneous transfer of ownership requires a new admin.
            c.remove("left")
            pending.remove(i)
            continue
        }
        try {
            publishChange(c, req)
            if (c.isAdmin()) pending.remove(i)
        } catch (_: OutboxFull) {
            // Leave req in pending to retry later.
        } catch (e: Exception) {
            if (
                e !is IllegalArgumentException &&
                    e !is org.json.JSONException &&
                    e !is NoSuchElementException &&
                    e !is IllegalStateException
            )
                throw e
            pending.remove(i)
        }
    }
    val keys = Mls.members(c.o("state")).map { it.bin("key").hex() }
    if (pending.objects().any { it.s("type") == "device-remove" && it.s("target") in keys })
        c.put("revoking", true)
    else c.remove("revoking")
}

private fun signedWelcome(gid: String, body: String) =
    ("oc/v1/request-welcome|" + gid + "|" + body.un64().sha().hex()).toByteArray()

internal data class ControlJoin(val state: Obj, val admin: Int, val followed: List<Obj>)

internal fun controlJoin(keys: Obj, gid: String, creator: String, body: Obj): ControlJoin {
    require(gid.isHex(32))
    val certs = body.optJSONArray("c") ?: arr()
    require(certs.length() <= 20)
    var pub = creator
    val followed = mutableListOf<Obj>()
    for (cert in certs.objects()) {
        val next =
            runCatching { certKey(obj("gid" to gid, "suite" to keys.getInt("suite")), pub, cert) }
                .getOrNull() ?: continue
        pub = next
        if (followed.none { it.s("s") == cert.s("s") }) {
            followed.add(obj("k" to cert.s("k"), "s" to cert.s("s")))
            if (followed.size > 20) followed.removeAt(0)
        }
    }
    Mls.verify(keys.getInt("suite"), pub, signedWelcome(gid, body.s("w")), body.s("sig"))
    val state = Mls.join(keys, body.s("w"))
    val admin = body.optInt("a")
    require(state.s("gid") == gid && Mls.member(state, admin).s("key") == pub)
    return ControlJoin(state, admin, followed)
}

internal fun Account.handleControl(c: Obj, content: String, rejoin: Boolean = false) {
    val s = c.o("state")
    if (c.isAdmin()) {
        require(!rejoin)
        applyRequest(c, Wire.open(Mls.export(s, "ctl"), "rekey", content), false)
    } else {
        val pending = if (rejoin) listOf(c.o("rejoin")) else c.pendingKeys()
        require(pending.isNotEmpty())
        val reply =
            if (rejoin) Wire.open(c.o("rejoin").bin("wk"), "rejoin-welcome", content)
            else Wire.open(Mls.export(s, "ctl"), "rekey-welcome", content)
        val creator = Mls.member(s, c.getInt("admin")).s("key")
        val joined =
            requireNotNull(
                pending.asReversed().firstNotNullOfOrNull {
                    runCatching { controlJoin(it, s.s("gid"), creator, reply) }.getOrNull()
                }
            )
        val (next, admin, followed) = joined
        require(Mls.self(next).s("key") == Mls.self(s).s("key"))
        next.put("reader", Mls.reader(s))
        if (rejoin) c.dropForgedEpochs(next.getLong("epoch"), c.o("rejoin").getLong("at"))
        Mls.install(c, next, admin)
        if (next.getLong("epoch") > s.getLong("epoch") + 1) c.put("partial", true)
        for (cert in followed) c.a("certs").appendCert(cert)
        c.remove("rejoin")
        retryMembership(c)
        drain(c)
        // Packets that arrived in the meantime get the full waiting period
        // again. Otherwise each of them could trigger another rejoin at once.
        if (rejoin && c.has("behind")) c.put("behind", now())
    }
}

private fun Obj.pendingKeys() =
    optJSONArray("renewals")?.objects() ?: listOfNotNull(optJSONObject("renewal"))

internal fun Account.renew(c: Obj, time: Long = now()) {
    require(writable(c))
    if (c.isAdmin()) {
        val change = Mls.commit(c.o("state"))
        queue(c, c.s("tag"), change.s("body"))
        Mls.install(c, change)
        c.put("rotated", time)
    } else {
        val kp = Mls.renew(c.o("state")).put("at", time)
        val outstanding = Arr(c.pendingKeys())
        outstanding.bounded(kp, 3)
        c.remove("renewal")
        c.put("renewals", outstanding)
        requestChange(c, obj("type" to "rekey", "kp" to kp.s("kp")))
    }
}

internal const val ROTATION_MS = 86400000L
internal const val RECOVER_MS = 120000L
internal const val REJOIN_RETRY_MS = 600000L

internal fun Account.maintenanceDue(c: Obj, time: Long): Boolean {
    if (!active(c) || !c.has("state") || c.has("left") || data.a("queue").length() >= OUTBOX_LIMIT)
        return false
    if (c.readyToDrain(time) || restalesDue(c) || withdrawalsDue(c)) return true
    if (!c.isAdmin() && c.has("behind"))
        return time - c.getLong("behind") >= RECOVER_MS &&
            time - (c.optJSONObject("rejoin")?.optLong("at") ?: 0) >= REJOIN_RETRY_MS
    if (!writable(c) || time - c.optLong("rotated") < ROTATION_MS) return false
    return if (c.isAdmin()) Mls.members(c.o("state")).size > 1
    else time - (c.pendingKeys().lastOrNull()?.optLong("at") ?: 0) >= ROTATION_MS
}

internal fun Account.maintainChat(c: Obj, time: Long) {
    if (!maintenanceDue(c, time)) return
    if (c.readyToDrain(time)) {
        drain(c, time)
        return
    }
    if (restalesDue(c)) {
        sendRestales(c)
        return
    }
    if (withdrawalsDue(c)) {
        sendWithdrawals(c)
        return
    }
    if (!c.isAdmin() && c.has("behind")) {
        val state = c.o("state")
        val keys =
            Mls.renew(state)
                .put("at", time)
                .put("wt", randomBytes(16).hex())
                .put("wk", randomBytes(32).b64())
        val req =
            obj(
                "type" to "rejoin",
                "kp" to keys.s("kp"),
                "wt" to keys.s("wt"),
                "wk" to keys.s("wk"),
            )
        val sig = Mls.sign(state, signedRequest(state, req))
        req.remove("type")
        transmit(c, req.put("t", "rejoin").put("sig", sig))
        c.put("rejoin", keys)
    } else renew(c, time)
}

// Only accept rejoin from a fully authenticated MLS application message.
// The old epoch may still be readable, but the member must still exist.
internal fun Account.acceptRejoin(c: Obj, sender: Obj, payload: Obj) {
    require(c.isAdmin() && writable(c))
    applyRequest(c, payload.without().put("type", "rejoin"), false, sender.getInt("index"))
}

private fun Account.applyRequest(c: Obj, r: Obj, local: Boolean, rejoinSender: Int? = null) {
    val s = c.o("state")
    val rejoin = rejoinSender != null
    require(c.isAdmin() && (rejoin || r.s("epoch") == s.getLong("epoch").toString()))
    require((r.s("type") == "rejoin") == rejoin)
    val leaf = rejoinSender ?: r.getInt("leaf")
    require((s.getInt("me") == leaf) == local)
    val sender = Mls.member(s, leaf)
    val suite = s.getInt("suite")
    Mls.verify(suite, sender.s("key"), signedRequest(s, r), r.s("sig"))
    val own = Mls.members(s).filter { it.s("person") == sender.s("person") }
    var added = emptyList<String>()
    var remove = emptyList<Int>()
    val device = r.s("type") == "device-add"
    when (r.s("type")) {
        "leave" -> {
            require(!local)
            remove = own.filter { it.getInt("index") != s.getInt("me") }.map { it.getInt("index") }
            require(remove.isNotEmpty())
        }
        "device-remove" -> {
            require(sender.s("id") == sender.s("person"))
            val target = own.single { it.bin("key").hex() == r.s("target") }
            require(target.getInt("index") != leaf && target.getInt("index") != s.getInt("me"))
            remove = listOf(target.getInt("index"))
        }
        "device-add",
        "rejoin",
        "rekey" -> {
            val kp = Mls.inspect(suite, r.s("kp"))
            if (device || rejoin) require(r.s("wt").isHex(32) && r.bin("wk").size == 32)
            if (device) {
                require(sender.s("id") == sender.s("person") && own.size < 5)
                val cred = parseObj(kp.bin("credential").decodeToString())
                require(cred.s("o") == Mls.ref(suite, sender.bin("key")))
                val input = "oc/v1/device|" + s.s("gid") + "|" + kp.bin("key").hex()
                Mls.verify(suite, sender.s("key"), input.toByteArray(), cred.s("c"))
            } else {
                require(
                    !local &&
                        kp.s("key") == sender.s("key") &&
                        kp.s("credential") == sender.s("credential")
                )
                remove = listOf(leaf)
            }
            added = listOf(r.s("kp"))
        }
        else -> error("Invalid membership request")
    }
    val urgent = local && r.s("type") == "device-remove"
    if (!urgent && data.a("queue").length() + (if (added.isNotEmpty()) 2 else 1) > OUTBOX_LIMIT)
        throw OutboxFull()
    val change = Mls.commit(s, added, remove)
    Mls.install(c, change)
    queue(c, c.s("tag"), change.s("body"), urgent = urgent)
    if (added.isNotEmpty()) {
        val w = change.s("welcome")
        val reply =
            obj(
                "w" to w,
                "a" to c.getInt("admin"),
                "c" to c.a("certs"),
                "sig" to Mls.sign(s, signedWelcome(s.s("gid"), w)),
            )
        if (rejoin) queue(c, r.s("wt"), Wire.seal(r.bin("wk"), "rejoin-welcome", reply))
        else if (device) queue(c, r.s("wt"), Wire.seal(r.bin("wk"), "device-welcome", reply))
        else queue(c, c.controlTag(), Wire.seal(Mls.export(s, "ctl"), "rekey-welcome", reply))
    }
}
