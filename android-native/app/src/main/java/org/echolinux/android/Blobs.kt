package org.echolinux.android

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import javax.crypto.Cipher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal const val MAX_RELAY_BLOB = 4 * 1024 * 1024

// A relay can deliver more large MLS envelopes at once than the HTTP
// worker pool can download. Remember only IDs of verified relay events
// and ask again while the original subscription and route are active.
internal class RelayDownloads {
    private class Item(val label: String) {
        var attempts = 0
        var due = 0L
        var active = false

        fun ready(time: Long) = !active && attempts < 3 && due <= time
    }

    private val items = linkedMapOf<String, Item>()
    private val starts = ArrayDeque<Long>()

    private fun available(time: Long): Boolean {
        while (starts.isNotEmpty() && time - starts.first() >= 600000) starts.removeFirst()
        return starts.size < 30
    }

    fun reserve(id: String, label: String, time: Long, hasCapacity: Boolean): Boolean {
        if (id !in items && items.size >= 512) {
            val oldest = items.entries.firstOrNull { !it.value.active } ?: return false
            items.remove(oldest.key)
        }
        val item = items.getOrPut(id) { Item(label) }
        if (!item.ready(time) || !hasCapacity || !available(time)) return false
        starts.addLast(time)
        item.active = true
        item.attempts++
        return true
    }

    fun done(id: String, success: Boolean, time: Long) {
        val item = items[id] ?: return
        item.active = false
        if (success) items.remove(id) else item.due = time + 60000
    }

    fun pending(labels: Set<String>, time: Long): List<String> {
        items.values.removeAll { it.label !in labels }
        if (!available(time)) return emptyList()
        return items.filterValues { it.ready(time) }.keys.toList()
    }

    fun disconnect() = items.clear()

    fun clear() {
        disconnect()
        starts.clear()
    }
}

internal fun InputStream.boundedBytes(max: Int): ByteArray {
    val bytes = ByteArrayOutputStream()
    val chunk = ByteArray(32768)
    while (true) {
        val n = read(chunk)
        if (n < 0) return bytes.toByteArray()
        require(bytes.size() + n <= max)
        bytes.write(chunk, 0, n)
    }
}

internal fun InputStream.readExact(expected: Int): ByteArray {
    require(expected >= 0)
    val out = ByteArray(expected)
    var offset = 0
    while (offset < expected) {
        val n = read(out, offset, expected - offset)
        if (n < 0) throw IllegalArgumentException("Unexpected end of stream")
        offset += n
    }
    require(read() == -1) { "Unexpected trailing bytes" }
    return out
}

internal object Blobs {
    const val LIMIT = 20 * 1024 * 1024
    private val hosts = listOf("https://nostr.download", "https://blossom.yakihonne.com")

    fun valid(info: Obj) = runCatching {
        info.s("x").isHex(64) &&
            info.getLong("size") in 0..LIMIT.toLong() &&
            info.bin("iv").size == 12 &&
            info.bin("k").size == 32
    }
        .getOrDefault(false)

    // Keep bounded display fields and the authenticated download metadata.
    // Unknown peer-controlled fields must not become oversized history rows.
    fun attachment(info: Obj): Obj {
        require(valid(info))
        val file =
            obj(
                "x" to info.s("x"),
                "k" to info.s("k"),
                "iv" to info.s("iv"),
                "size" to info.getInt("size"),
                "name" to
                    info
                        .s("name")
                        .substringAfterLast('/')
                        .substringAfterLast('\\')
                        .clean(180),
                "mime" to info.s("mime").clean(100),
            )
        if (info.optBoolean("voice"))
            file.put("voice", true).put("dur", info.optInt("dur").coerceIn(0, 86400))
        val allowed = hosts.map { it + "/" + info.s("x") }
        val advertised = info.optJSONArray("urls")
        if (advertised != null) {
            val urls = (0 until minOf(16, advertised.length())).map { advertised.optString(it) }
            file.put("urls", Arr(urls.filter { it in allowed }.distinct()))
        }
        return file
    }

    fun pack(data: ByteArray, attrs: Obj): Pair<Obj, ByteArray> {
        require(data.size <= LIMIT)
        val k = randomBytes(32)
        val iv = randomBytes(12)
        val cipher = Wire.crypt(Cipher.ENCRYPT_MODE, k, iv, data)
        return attrs
            .copy()
            .put("x", cipher.sha().hex())
            .put("k", k.b64())
            .put("iv", iv.b64())
            .put("size", data.size) to cipher
    }

    fun unpack(info: Obj, data: ByteArray): ByteArray {
        require(
            valid(info) && data.size == info.getInt("size") + 16 && data.sha().hex() == info.s("x")
        )
        return Wire.crypt(Cipher.DECRYPT_MODE, info.bin("k"), info.bin("iv"), data)
    }

    fun upload(client: OkHttpClient, clear: ByteArray, attrs: Obj): Obj {
        val (meta, cipher) = pack(clear, attrs)
        val x = meta.s("x")
        for (host in hosts) {
            val auth =
                Wire.event(
                    24242,
                    arr(
                        arr("t", "upload"),
                        arr("x", x),
                        arr("expiration", (now() / 1000 + 600).toString()),
                    ),
                    "Upload",
                )
            val req =
                Request.Builder()
                    .url("$host/upload")
                    .header("Authorization", "Nostr " + auth.bytes().b64())
                    .put(cipher.toRequestBody("application/octet-stream".toMediaType()))
                    .build()
            try {
                client.newCall(req).execute().use { response ->
                    if (response.isSuccessful) {
                        val result =
                            parseObj(
                                response.body.byteStream().boundedBytes(32768).decodeToString()
                            )
                        if (result.s("sha256") == x) return meta.put("urls", arr("$host/$x"))
                    }
                }
            } catch (_: Exception) {
                // A malformed success response also warrants trying the other server.
            }
        }
        throw IOException("Blossom upload failed")
    }

    fun download(client: OkHttpClient, meta: Obj, limit: Int = LIMIT): ByteArray {
        require(valid(meta) && meta.getLong("size") <= limit)
        // Never follow a URL supplied by a peer, including redirects.
        for (host in hosts) {
            val req = Request.Builder().url(host + "/" + meta.s("x")).build()
            try {
                client.newCall(req).execute().use { r ->
                    if (r.isSuccessful)
                        return unpack(
                            meta,
                            r.body.byteStream().readExact(meta.getInt("size") + 16),
                        )
                }
            } catch (_: Exception) {
                // An invalid length, hash or authentication tag must not block the other replica.
            }
        }
        throw IOException("Blossom download failed")
    }
}
