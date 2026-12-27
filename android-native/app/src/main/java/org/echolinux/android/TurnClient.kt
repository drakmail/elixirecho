package org.echolinux.android

import java.net.Proxy
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal data class IceServerSpec(
    val urls: List<String>,
    val username: String = "",
    val credential: String = "",
) {
    constructor(url: String) : this(listOf(url))
}

/**
 * Fetches short-lived ICE/TURN credentials from a Cloudflare Realtime TURN Worker endpoint. Must
 * only be called after direct-media consent. Any network or parsing error returns an empty list so
 * calls fall back to the built-in STUN pool.
 */
internal class TurnClient(
    private val endpoint: String,
    private val allowLocalHttp: Boolean = false,
    private val clock: () -> Long = ::now,
) {
    private val client =
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(2500, TimeUnit.MILLISECONDS)
            .writeTimeout(2500, TimeUnit.MILLISECONDS)
            .callTimeout(3000, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

    private var cached: List<IceServerSpec> = emptyList()
    private var expiresAt: Long = 0L

    private fun allowedEndpoint(): Boolean {
        val url = endpoint.trim()
        if (url.length !in 10..512 || url.any(Char::isWhitespace)) return false
        if (url.startsWith("https://")) return true
        return allowLocalHttp &&
            (url.startsWith("http://127.0.0.1:") || url.startsWith("http://localhost:"))
    }

    @Synchronized
    fun fetch(): List<IceServerSpec> {
        val currentTime = clock()
        if (cached.isNotEmpty() && currentTime < expiresAt) return cached
        if (!allowedEndpoint()) return emptyList()
        return runCatching {
                val request =
                    Request.Builder()
                        .url(endpoint.trim())
                        .post(
                            obj("ttl" to DEFAULT_TTL_SECONDS)
                                .toString()
                                .toRequestBody("application/json; charset=utf-8".toMediaType())
                        )
                        .header("Accept", "application/json")
                        .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@runCatching emptyList()
                    val body =
                        response.body.byteStream().use { it.boundedBytes(MAX_RESPONSE_BYTES) }
                            .decodeToString(throwOnInvalidSequence = true)
                    val (servers, ttlSeconds) = parseIceServers(body)
                    if (servers.isNotEmpty()) {
                        cached = servers
                        expiresAt = currentTime + (ttlSeconds - SAFETY_MARGIN_SECONDS) * 1000L
                    }
                    servers
                }
            }
            .getOrDefault(emptyList())
    }

    /** Waits for a request in progress, so it must not run on the main thread. */
    @Synchronized
    fun clear() {
        cached = emptyList()
        expiresAt = 0L
        client.connectionPool.evictAll()
    }

    companion object {
        private const val DEFAULT_TTL_SECONDS = 3600L
        private const val MIN_TTL_SECONDS = 120L
        private const val MAX_TTL_SECONDS = 86400L
        private const val SAFETY_MARGIN_SECONDS = 60L
        private const val MAX_RESPONSE_BYTES = 32768
        private val ALLOWED_SCHEMES = listOf("stun:", "stuns:", "turn:", "turns:")

        private fun validIceUrl(url: String): Boolean =
            url.length in 6..512 &&
                url.none { it <= ' ' || it == '\u007f' } &&
                ALLOWED_SCHEMES.any { url.startsWith(it, ignoreCase = true) }

        internal fun parseIceServers(body: String): Pair<List<IceServerSpec>, Long> {
            val root = parseObj(body, MAX_RESPONSE_BYTES)
            val ttl = root.optLong("ttl", DEFAULT_TTL_SECONDS).coerceIn(MIN_TTL_SECONDS, MAX_TTL_SECONDS)
            val raw = root.opt("iceServers") ?: return emptyList<IceServerSpec>() to ttl
            val entries =
                when (raw) {
                    is Arr -> raw.objects().take(8)
                    is Obj -> listOf(raw)
                    else -> emptyList()
                }
            val parsed =
                entries.mapNotNull { entry ->
                    val rawUrls = entry.opt("urls")
                    val urls =
                        when (rawUrls) {
                            is String -> listOf(rawUrls)
                            is Arr -> rawUrls.strings().take(16)
                            else -> emptyList()
                        }.filter(::validIceUrl)
                    if (urls.isEmpty()) return@mapNotNull null
                    val user = entry.s("username")
                    val cred = entry.s("credential")
                    if (user.length > 512 || cred.length > 512) return@mapNotNull null
                    IceServerSpec(urls, user, cred)
                }
            return parsed to ttl
        }
    }
}
