package org.echolinux.android

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

internal typealias Obj = JSONObject

internal typealias Arr = JSONArray

internal fun obj(vararg values: Pair<String, Any?>) =
    Obj().also { o ->
        values.forEach { (k, v) -> if (v != null) o.put(k, v) }
    }

internal fun arr(vararg values: Any) = Arr().also { a -> values.forEach { a.put(it) } }

internal fun Obj.s(k: String): String = opt(k) as? String ?: ""

internal fun Obj.o(k: String): Obj = getJSONObject(k)

internal fun Obj.a(k: String): Arr = getJSONArray(k)

internal fun Obj.bin(k: String): ByteArray = s(k).un64()

internal fun Obj.bytes() = toString().toByteArray()

internal fun Obj.copy() = Obj(toString())

// Copy containers without serialising the entire profile or duplicating
// large immutable strings (e.g. MLS snapshots). Only the account worker
// may mutate a candidate. The old account remains usable on rollback.
internal fun Obj.fork(): Obj =
    obj().also { out ->
        for (key in namesList()) out.put(key, forkValue(get(key)))
    }

private fun forkValue(value: Any): Any =
    when (value) {
        is Obj -> value.fork()
        is Arr ->
            arr().also { copy ->
                for (i in 0 until value.length()) copy.put(forkValue(value.get(i)))
            }
        else -> value
    }

internal fun Obj.without(vararg fields: String) =
    obj().also { out ->
        for (key in namesList()) if (key !in fields) out.put(key, get(key))
    }

internal fun Arr.objects() = (0 until length()).map { getJSONObject(it) }

internal fun Arr.strings() = (0 until length()).map { getString(it) }

internal fun Arr.bounded(v: Any, n: Int) {
    put(v)
    while (length() > n) remove(0)
}

internal fun Obj.namesList() = keys().asSequence().toList()

internal fun ByteArray.b64(): String = Base64.getEncoder().encodeToString(this)

internal fun String.un64(): ByteArray = Base64.getDecoder().decode(this)

internal fun ByteArray.url64(): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(this)

internal fun String.unUrl(): ByteArray =
    Base64.getUrlDecoder().decode(this).also { require(it.url64() == this) }

internal fun ByteArray.hex() =
    buildString(size * 2) {
        val digits = "0123456789abcdef"
        for (b in this@hex) {
            append(digits[(b.toInt() shr 4) and 15])
            append(digits[b.toInt() and 15])
        }
    }

internal fun String.isHex(n: Int) = length == n && all { it in 'a'..'f' || it in '0'..'9' }

internal fun String.fromHex(): ByteArray {
    require(length % 2 == 0 && isHex(length))
    return ByteArray(length / 2) { substring(2 * it, 2 * it + 2).toInt(16).toByte() }
}

internal fun ByteArray.sha(): ByteArray = MessageDigest.getInstance("SHA-256").digest(this)

internal fun String.shaHex() = toByteArray().sha().hex()

internal fun now() = System.currentTimeMillis()

private val random = SecureRandom()

internal fun randomBytes(n: Int) = ByteArray(n).also(random::nextBytes)

internal fun id() = randomBytes(8).hex()

private val controls =
    Regex("[\\x00-\\x1f\\x7f-\\x9f\u061c\u200b-\u200f\u2028-\u202e\u2060-\u2069\ufeff]")

internal fun String.clean(limit: Int = 40) =
    take(2 * limit).replace(controls, "").trim().take(limit).dropLastWhile { it.isHighSurrogate() }

// Bound nesting before handing untrusted JSON to Android's recursive parser.
internal fun parseObj(text: String, max: Int = 131072): Obj {
    require(text.length in 2..max)
    var depth = 0
    var quote = false
    var escape = false
    for (c in text) {
        if (escape) {
            escape = false
            continue
        }
        if (quote && c == '\\') {
            escape = true
            continue
        }
        if (c == '"') quote = !quote
        if (!quote)
            when (c) {
                '[',
                '{' -> require(++depth <= 32)
                ']',
                '}' -> require(--depth >= 0)
                '\'',
                '/',
                '#' -> throw IllegalArgumentException("Invalid JSON")
            }
    }
    require(!quote && depth == 0)
    return Obj(text)
}

internal object Native {
    init {
        System.loadLibrary("echo")
    }

    private external fun exchange(input: ByteArray): ByteArray

    fun run(op: String, vararg args: Pair<String, Any?>): Obj =
        Obj(exchange(obj(*args).put("op", op).bytes()).decodeToString())

    // Only on Android, see TorClient.
    external fun torOpen(session: Long, host: ByteArray, port: Int): Long

    external fun torConnect(stream: Long, timeout: Int): Int

    external fun torRead(
        stream: Long,
        bytes: ByteArray,
        offset: Int,
        length: Int,
        timeout: Int,
    ): Int

    external fun torWrite(stream: Long, bytes: ByteArray, offset: Int, length: Int): Int

    external fun torShutdown(stream: Long, output: Boolean)

    external fun torClose(stream: Long)
}

internal object Wire {
    const val PQ = 0xf017
    const val CLASSIC = 0xf013
    const val MONTH = 30 * 86400
    const val BASE = "https://elixirecho.org/app/"
    val relays =
        listOf(
            "nos.lol",
            "relay.primal.net",
            "nostr.mom",
            "relay.snort.social",
            "relay.nostr.net",
            "nostr.girino.org",
        )

    /**
     * Only for Tor mode. These relays serve ws:// on port 80: Tor encrypts the stream up to the
     * service, and the address contains its public key. Keep in sync with
     * linux-native/src/tor/src/streams.rs and network_security.xml.
     */
    val onions =
        listOf(
            "bitcoinr6de5lkvx4tpwdmzrdfdpla5sya2afwpcabjup2xpi5dulbad.onion",
            "gnostr2jnapk72mnagq3cuykfon73temzp77hcbncn4silgt77boruid.onion",
        )

    // Echo uses RFC 5869 with SHA-256 and a single output block.
    fun derive(secret: ByteArray, label: String, size: Int = 32): ByteArray {
        require(secret.isNotEmpty() && size in 1..32)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk = mac.doFinal(secret)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        prk.fill(0)
        return mac.doFinal("oc/v1/$label\u0001".toByteArray()).copyOf(size)
    }

    fun tag(secret: ByteArray, label: String) = derive(secret, "tag/$label", 16).hex()

    fun crypt(mode: Int, key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        require(key.size == 32 && iv.size == 12)
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            doFinal(data)
        }
    }

    fun seal(secret: ByteArray, label: String, payload: Obj): String {
        val iv = randomBytes(12)
        return (iv + crypt(Cipher.ENCRYPT_MODE, derive(secret, "key/$label"), iv, payload.bytes()))
            .b64()
    }

    fun open(secret: ByteArray, label: String, body: String): Obj {
        val b = body.un64()
        require(b.size >= 28)
        return parseObj(
            crypt(
                    Cipher.DECRYPT_MODE,
                    derive(secret, "key/$label"),
                    b.copyOf(12),
                    b.copyOfRange(12, b.size),
                )
                .decodeToString(throwOnInvalidSequence = true),
            4194304,
        )
    }

    fun number(digest: ByteArray, count: Int = 5): String {
        val data = ByteBuffer.wrap(digest)
        return List(count) { ((data.short.toInt() and 65535) % 10000).toString().padStart(4, '0') }
            .joinToString(" ")
    }

    /** The one-time key of the event is random. With a [mark] members recognise it, see Wake.kt. */
    fun event(kind: Int, tags: Arr, content: String, mark: Mark? = null): Obj =
        Native.run(
            "nostrSign",
            "event" to
                obj(
                    "kind" to kind,
                    "tags" to tags,
                    "content" to content,
                    "created_at" to now() / 1000,
                ),
            "wake" to mark?.wake?.b64(),
            "quiet" to mark?.quiet,
        )

    fun packet(tag: String, body: String, ttl: Int = MONTH, mark: Mark? = null): Obj {
        require(tag.isHex(32))
        val tags = arr(arr("h", tag))
        if (ttl > 0) tags.put(arr("expiration", (now() / 1000 + ttl).toString()))
        return event(if (ttl > 0) 445 else 21445, tags, body, mark)
    }

    fun destination(e: Obj): String {
        require(e.optInt("kind") in setOf(445, 21445) && e.s("id").isHex(64))
        require(e.optLong("created_at") in (now() / 1000 - MONTH - 86400)..(now() / 1000 + 300))
        require(e.s("content").length in 1..131072)
        val tags = e.a("tags")
        require(tags.length() in 1..64)
        var dest = ""
        for (i in 0 until tags.length()) {
            val t = tags.getJSONArray(i)
            when (t.optString(0)) {
                "h" -> {
                    require(dest.isEmpty())
                    dest = t.getString(1)
                }
                "expiration" -> require(t.getString(1).toLong() >= now() / 1000)
            }
        }
        require(dest.isHex(32))
        Native.run("nostrVerify", "event" to e)
        return dest
    }
}
