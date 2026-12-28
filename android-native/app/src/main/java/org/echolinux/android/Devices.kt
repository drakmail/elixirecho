package org.echolinux.android

import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import javax.crypto.KeyAgreement

// Welcomes that wait for the archive with their keys, for each linked device.
internal const val WELCOME_LIMIT = 100
internal const val WELCOME_BYTES = 6 * 1024 * 1024

private const val ARCHIVE_LIMIT = 1000

internal object P256 {
    fun generate() =
        KeyPairGenerator.getInstance("EC")
            .apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }
            .generateKeyPair()

    private fun scalar(v: BigInteger) = (ByteArray(32) + v.toByteArray()).takeLast(32).toByteArray()

    fun raw(pub: ECPublicKey) = byteArrayOf(4) + scalar(pub.w.affineX) + scalar(pub.w.affineY)

    fun agree(priv: ByteArray, peer: ByteArray): ByteArray {
        require(peer.size == 65 && peer[0].toInt() == 4)
        val kf = KeyFactory.getInstance("EC")
        val sk =
            kf.generatePrivate(PKCS8EncodedKeySpec(priv)) as java.security.interfaces.ECPrivateKey
        val point =
            ECPoint(BigInteger(1, peer.copyOfRange(1, 33)), BigInteger(1, peer.copyOfRange(33, 65)))
        val pub = kf.generatePublic(ECPublicKeySpec(point, sk.params))
        return KeyAgreement.getInstance("ECDH").run {
            init(sk)
            doPhase(pub, true)
            generateSecret()
        }
    }
}

internal fun Account.devicesForNetwork() =
    data.a("devices").objects().filter {
        it.s("net") == net && (it.optBoolean("confirmed") || now() - it.optLong("created") < 600000)
    }

private fun Obj.linkRole(incoming: Boolean) = if (incoming == getBoolean("new")) "new" else "old"

internal fun Obj.linkTag(incoming: Boolean, welcome: Boolean = false) =
    Wire.tag(bin("salt"), (if (welcome) "link/welcome-" else "link/to-") + linkRole(incoming))

private fun Obj.welcomeKey(incoming: Boolean) =
    Wire.derive(bin("key"), "link/wk-" + linkRole(incoming))

internal fun Obj.linkCode() = Wire.number(Wire.derive(bin("key"), "link/code", 4), 2)

private fun Account.sendDevice(
    d: Obj,
    body: Obj,
    pub: ByteArray? = null,
    urgent: Boolean = false,
) {
    val envelope = obj("b" to Wire.seal(d.bin("key"), "link", body), "e" to pub?.url64())
    queue(d, d.linkTag(false), envelope.toString(), urgent = urgent)
}

internal fun isDeviceLink(link: String): Boolean =
    link.length < 2048 &&
        (link.startsWith(Wire.BASE + "#l=") || link.startsWith(Wire.BASE.trimEnd('/') + "#l="))

/** What the QR code of another device says. The web client and the desktop omit "net". */
internal fun deviceOffer(link: String): Obj {
    require(isDeviceLink(link))
    return parseObj(link.substringAfter("#l=").substringBefore('&').unUrl().decodeToString())
}

internal fun Account.linkDevice(link: String = ""): Obj {
    require(data.a("devices").length() < 4)
    val pair = P256.generate()
    val pub = P256.raw(pair.public as ECPublicKey)
    val d =
        obj(
            "id" to id(),
            "net" to net,
            "created" to now(),
            "new" to link.isBlank(),
            "keys" to obj(),
            "welcomes" to arr(),
            "pending" to arr(),
            "buffer" to arr(),
        )
    if (link.isBlank()) {
        val salt = randomBytes(16)
        val offer =
            obj(
                "v" to 1,
                "net" to net,
                "s" to salt.url64(),
                "k" to pub.url64(),
                "d" to "Android",
            )
        d.put("salt", salt.b64())
            .put("private", pair.private.encoded.b64())
            .put("offer", Wire.BASE + "#l=" + offer.bytes().url64())
    } else {
        val o = deviceOffer(link)
        require(!o.has("net") || o.s("net") == net)
        val salt = o.s("s").unUrl()
        require(
            salt.size == 16 &&
                o.getInt("v") == 1 &&
                data.a("devices").objects().none { it.s("salt") == salt.b64() }
        )
        val dh = P256.agree(pair.private.encoded, o.s("k").unUrl())
        d.put("salt", salt.b64())
            .put("key", Wire.derive(dh + salt, "link/key").b64())
            .put("label", o.s("d").clean(30))
        sendDevice(d, obj("t" to "hello", "n" to name, "d" to "Android"), pub)
    }
    data.a("devices").put(d)
    return d
}

internal fun Account.confirmDevice(d: Obj, history: Boolean) {
    require(d in devicesForNetwork() && !d.optBoolean("confirmed") && d.has("key"))
    d.put("confirmed", true).put("history", history)
    if (d.optBoolean("new") && chats.isEmpty()) profile(d.s("name"), net)
    shareChats(d)
}

private fun Account.archive(c: Obj, kp: Obj, history: Boolean): Obj {
    val state = c.o("state")
    val messages = arr()
    if (history)
        for (m in archiveLines(c)) {
            if (m.has("expires") || m.has("pending") || m.optBoolean("deleted") || m.has("link"))
                continue
            val out =
                obj(
                    "uid" to m.s("uid"),
                    "id" to m.s("uid"),
                    "sender" to m.s("sender"),
                    "from" to if (m.optBoolean("mine")) "me" else "peer",
                    "ts" to m.optLong("ts"),
                    "text" to m.s("text"),
                    "file" to m.optJSONObject("file"),
                    "status" to "sent",
                )
            if (m.has("reply")) out.put("re", ref(m.s("reply")))
            messages.put(out)
        }
    val entry =
        obj(
            "groupId" to state.s("gid"),
            "name" to c.s("title"),
            "peerName" to c.s("title"),
            "tag" to c.s("tag"),
            "net" to c.s("net"),
            "role" to "member",
            "messages" to messages,
            "creator" to Mls.member(state, c.getInt("admin")).bin("key").hex(),
            "kind" to if (c.optBoolean("group")) "group" else "direct",
            "certs" to c.a("certs"),
            "verified" to c.optBoolean("verified"),
            "code" to state.s("number"),
            "kp" to kp.bin("kp").drop(4).toByteArray().b64(),
            "priv" to kp.s("secret"),
        )
    while (entry.bytes().size > Blobs.LIMIT - 1024 && messages.length() > 0) repeat(
        maxOf(1, messages.length() / 4)
    ) {
        messages.remove(0)
    }
    return entry
}

internal fun Account.shareChats(d: Obj): Boolean {
    require(d in devicesForNetwork() && d.optBoolean("confirmed"))
    val entries = arr()
    var bytes = 64
    for (c in chats.filter(::writable)) {
        val s = c.o("state")
        val me = Mls.self(s)
        if (me.s("id") != me.s("person") || me.optBoolean("bot") || d.o("keys").has(c.s("id")))
            continue
        if (Mls.members(s).count { it.s("person") == me.s("person") } >= 5) continue
        val kp = Mls.device(s, d.s("label"))
        val entry = archive(c, kp, d.optBoolean("history"))
        bytes += entry.bytes().size + 1
        if (bytes > Blobs.LIMIT || entries.length() >= 100) break
        requestChange(
            c,
            obj(
                "type" to "device-add",
                "kp" to kp.s("kp"),
                "key" to kp.bin("key").hex(),
                "wt" to d.linkTag(false, true),
                "wk" to d.welcomeKey(false).b64(),
            ),
        )
        d.o("keys").put(c.s("id"), kp.bin("key").hex())
        entries.put(entry)
    }
    if (entries.length() == 0) return false
    data
        .a("jobs")
        .put(
            obj(
                "id" to id(),
                "device" to d.s("id"),
                "net" to net,
                "put" to obj("v" to 1, "convs" to entries),
            )
        )
    return true
}

private fun Account.deviceMessage(d: Obj, content: String) {
    val b = parseObj(content)
    if (!d.has("key")) {
        if (!b.has("e")) {
            d.a("buffer").bounded(content, 12)
            return
        }
        val dh = P256.agree(d.bin("private"), b.s("e").unUrl())
        val key = Wire.derive(dh + d.bin("salt"), "link/key")
        val hello = Wire.open(key, "link", b.s("b"))
        require(hello.s("t") == "hello" && hello.s("n").clean().isNotBlank())
        d.put("key", key.b64())
            .put("label", hello.s("d").clean(30))
            .put("name", hello.s("n").clean())
        d.remove("private")
        d.remove("offer")
        for (item in d.a("buffer").strings()) runCatching { deviceMessage(d, item) }
        d.put("buffer", arr())
        return
    }
    val body = Wire.open(d.bin("key"), "link", b.s("b"))
    when (body.s("t")) {
        "unlinked" -> unlink(d, false)
        "share" -> {
            require(Blobs.valid(body.o("a")) && data.a("jobs").length() < 60)
            require(!body.has("net") || body.s("net") == net)
            // Anyone can publish the same envelope again under a new event ID.
            val received = d.optJSONArray("received") ?: arr().also { d.put("received", it) }
            val hash = body.o("a").s("x")
            require(hash !in received.strings())
            received.bounded(hash, ARCHIVE_LIMIT)
            data
                .a("jobs")
                .put(obj("id" to id(), "device" to d.s("id"), "net" to net, "meta" to body.o("a")))
        }
    }
}

internal fun Account.devicePacket(tag: String, content: String): Boolean {
    for (d in devicesForNetwork()) {
        when (tag) {
            d.linkTag(true, true) -> return receiveWelcome(d, content)
            d.linkTag(true) -> deviceMessage(d, content)
            else -> continue
        }
        return true
    }
    return false
}

internal fun Account.deviceJobs() =
    data.a("jobs").objects().filter { job ->
        job.s("net") == net &&
            devicesForNetwork().any { it.s("id") == job.s("device") && it.optBoolean("confirmed") }
    }

/** Archives of older clients may name only the relays of a chat, not its network. */
private fun Obj.network(): String {
    if (has("net")) return s("net")
    val relays = optJSONArray("relays")?.strings().orEmpty()
    return if (relays.isNotEmpty() && relays.all { it.isOnion() }) "tor" else "clear"
}

internal fun Account.finishJob(jobId: String, result: Obj) {
    val job = deviceJobs().single { it.s("id") == jobId }
    val d = devicesForNetwork().single { it.s("id") == job.s("device") }
    if (job.has("put")) {
        require(Blobs.valid(result))
        sendDevice(
            d,
            obj(
                "t" to "share",
                "net" to net,
                "a" to result,
                "n" to job.o("put").a("convs").length(),
            ),
        )
    } else {
        require(result.getInt("v") == 1)
        val foreign = foreignTags()
        for (entry in result.a("convs").objects().take(100)) {
            if (
                entry.network() != net ||
                    entry.s("tag") in foreign ||
                    !entry.s("tag").isHex(32) ||
                    !entry.s("groupId").isHex(32) ||
                    chats.any { it.s("tag") == entry.s("tag") } ||
                    d.a("pending").objects().any { it.s("groupId") == entry.s("groupId") }
            )
                continue
            d.a("pending").bounded(entry, 500)
        }
        matchWelcomes(d)
    }
    data.a("jobs").remove(data.a("jobs").objects().indexOf(job))
}

private fun Obj.openWelcome(content: String) =
    Wire.open(welcomeKey(true), "device-welcome", content)

// All members of the chats shared with this device can read the key of its
// Welcomes. Never let a new packet replace an older one. The caller does not
// mark a refused event as seen, so relays deliver it again after the next
// subscription. By then its archive is usually here and it needs no space.
private fun Account.receiveWelcome(d: Obj, content: String): Boolean {
    if (!d.optBoolean("confirmed")) return false
    if (joinWelcome(d, d.openWelcome(content))) return true
    val waiting = d.a("welcomes").strings()
    if (
        content in waiting ||
            waiting.size >= WELCOME_LIMIT ||
            waiting.sumOf { it.length } + content.length > WELCOME_BYTES
    )
        return false
    d.a("welcomes").put(content)
    return true
}

private fun Account.matchWelcomes(d: Obj) {
    val waiting = d.a("welcomes")
    for (i in waiting.length() - 1 downTo 0) {
        val body = runCatching { d.openWelcome(waiting.getString(i)) }.getOrNull()
        if (body == null || joinWelcome(d, body)) waiting.remove(i)
    }
}

/** Opens the chat of this Welcome. Returns false if its archive has not arrived yet. */
private fun Account.joinWelcome(d: Obj, welcome: Obj): Boolean {
    val pending = d.a("pending")
    for (j in pending.length() - 1 downTo 0) {
        val entry = pending.getJSONObject(j)
        val joined =
            runCatching {
                val kp = entry.bin("kp")
                val keys =
                    obj(
                        "kp" to (byteArrayOf(0, 1, 0, 5) + kp).b64(),
                        "secret" to entry.s("priv"),
                        "suite" to ((kp[2].toInt() and 255) * 256 + (kp[3].toInt() and 255)),
                    )
                val result =
                    controlJoin(
                        keys,
                        entry.s("groupId"),
                        entry.s("creator").fromHex().b64(),
                        welcome,
                    )
                Mls.roster(result.state, result.admin)
                require(Mls.self(result.state).let { it.s("id") != it.s("person") })
                result
            }
                .getOrNull() ?: continue
        pending.remove(j)
        if (chats.none { it.s("tag") == entry.s("tag") }) restoreChat(d, entry, joined)
        return true
    }
    return false
}

private fun Account.restoreChat(d: Obj, entry: Obj, joined: ControlJoin) {
    val (next, admin, followed) = joined
    val c = newChat(entry.s("name").clean(60), entry.s("kind") == "group")
    c.put("tag", entry.s("tag")).put("via", d.s("id"))
    Mls.install(c, next, admin)
    val keyHexLen = 2 * Mls.self(c.o("state")).bin("key").size
    for (cert in entry.optJSONArray("certs")?.objects().orEmpty()) {
        if (cert.s("k").isHex(keyHexLen) && cert.s("s").length < 8000) {
            c.a("certs").appendCert(cert)
        }
    }
    for (cert in followed) c.a("certs").appendCert(cert)
    if (entry.optBoolean("verified") && entry.s("code") == next.s("number"))
        c.put("verified", true)
    val byId = Mls.members(c.o("state")).associateBy { it.s("id") }
    val myPerson = Mls.self(c.o("state")).s("person")
    val peer = byId.values.singleOrNull { it.s("person") != myPerson && it.s("id") == it.s("person") }
    val imported = mutableSetOf<String>()
    for (m in entry.optJSONArray("messages")?.objects().orEmpty().takeLast(10000)) {
        if (m.has("eph") || m.has("kind") || m.optBoolean("deleted") || m.has("inv"))
            continue
        val mine = m.s("from") == "me"
        // The web client writes no uid for messages sent from that device and
        // for the first message of an invitation.
        val author = if (mine) myPerson else m.s("vk").ifEmpty { peer?.s("id").orEmpty() }
        val uid = m.s("uid").ifEmpty { author + ":" + m.s("id") }
        if (runCatching { ref(uid) }.isFailure || !imported.add(uid)) continue
        val key = uid.substringBefore(':')
        val person = byId[key]?.s("person") ?: if (mine) myPerson else key
        val item =
            obj(
                "id" to uid.substringAfter(':'),
                "uid" to uid,
                "mine" to mine,
                "person" to person,
                "sender" to m.s("sender").clean(),
                "text" to m.s("text").take(10000),
                "ts" to m.optLong("ts"),
                "reply" to
                    m.optJSONObject("re")?.asUid()?.takeIf {
                        runCatching { ref(it) }.isSuccess
                    },
            )
        m.optJSONObject("file")?.takeIf(Blobs::valid)?.let {
            item.put("file", Blobs.attachment(it))
        }
        appendLine(c, item)
    }
}

internal fun Account.unlink(d: Obj, inform: Boolean = true) {
    require(d.s("net") == net)
    for (array in listOf(data.a("queue"), data.a("jobs"))) {
        for (i in array.length() - 1 downTo 0) {
            val item = array.getJSONObject(i)
            if (item.s("chat") == d.s("id") || item.s("device") == d.s("id")) array.remove(i)
        }
    }
    for (c in chats) {
        if (c.s("via") == d.s("id")) close(c)
        val key = d.o("keys").s(c.s("id"))
        if (!c.has("state") || key.isEmpty()) continue
        val requests = c.optJSONArray("requests")
        var pending = false
        if (requests != null)
            for (i in requests.length() - 1 downTo 0) if (
                requests.getJSONObject(i).s("key") == key
            ) {
                requests.remove(i)
                pending = true
            }
        unqueue(c, "adding", key)
        if (Mls.members(c.o("state")).any { it.bin("key").hex() == key }) {
            if (!c.isAdmin()) c.put("revoking", true)
            requestChange(c, obj("type" to "device-remove", "target" to key))
        } else if (pending) {
            // An administrator may already have seen the request. On the
            // next epoch revoke the device if the addition won the race.
            // Until then it can't read this chat, so sending stays allowed.
            requests!!.put(obj("type" to "device-remove", "target" to key, "at" to now()))
        }
    }
    if (inform && d.has("key")) sendDevice(d, obj("t" to "unlinked"), urgent = true)
    data.a("devices").remove(data.a("devices").objects().indexOf(d))
}
