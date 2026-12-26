package org.echolinux.android

import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

internal fun String.isOnion() = trimEnd('.').endsWith(".onion", ignoreCase = true)

/**
 * A background job can hold the client of a stopped route and start another request with it, for
 * example to the second Blossom server. After a switch from Direct to Tor that would reveal the IP.
 * OkHttp registers a call before the interceptors run, so a call is either cancelled or refused.
 *
 * The .onion relays are the only addresses without TLS and exist only in Tor mode. The interceptors
 * run before the DNS lookup, so the system resolver never sees such a name.
 */
private class RouteGate(private val tor: Boolean) : Interceptor {
    @Volatile var closed = false

    private fun allowed(url: HttpUrl) =
        !url.host.isOnion() || (tor && url.host in Wire.onions && !url.isHttps && url.port == 80)

    override fun intercept(chain: Interceptor.Chain): Response {
        if (closed) throw IOException("The route is stopped")
        if (!allowed(chain.request().url)) throw IOException("Unknown .onion address")
        return chain.proceed(chain.request())
    }
}

/** Clients derived with newBuilder share the gate and the dispatcher, so they stop as well. */
private fun OkHttpClient.retire() {
    // Close first: a call that cancelAll does not see must find the gate closed.
    interceptors.filterIsInstance<RouteGate>().forEach { it.closed = true }
    dispatcher.cancelAll()
    connectionPool.evictAll()
    dispatcher.executorService.shutdown()
}

internal fun httpClient(tor: ArtiSockets? = null) =
    OkHttpClient.Builder()
        .apply {
            addInterceptor(RouteGate(tor != null))
            proxy(Proxy.NO_PROXY)
            followRedirects(false)
            followSslRedirects(false)
            connectTimeout(if (tor != null) 60L else 15L, TimeUnit.SECONDS)
            writeTimeout(90, TimeUnit.SECONDS)
            readTimeout(90, TimeUnit.SECONDS)
            pingInterval(45, TimeUnit.SECONDS)
            if (tor != null) {
                dns(tor)
                socketFactory(tor)
                // The sentinel must not permit TLS origin coalescing across hosts.
                protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            }
        }
        .build()

/** Several instances can exist, but only one of them at a time can use Tor. */
internal class Routes(private val root: String, private val tor: TorClient = NativeTor) {
    var client: OkHttpClient? = null
        private set

    var progress = 0
        private set

    var issue = 0
        private set

    private var retryAt = 0L
    private var session = 0L
    private var began = 0L
    var mode = ""
        private set

    fun start(route: String) {
        require(route == "tor" || route == "clear")
        stop()
        mode = route
        if (route == "clear") client = httpClient() else tick()
    }

    fun tick() {
        if (mode != "tor" || now() < retryAt) return
        try {
            val status =
                if (session == 0L) {
                    began = now()
                    tor.start(root)
                } else tor.status(session)
            session = status.session
            progress = status.progress
            issue = status.issue
            if (progress < 0 || (progress < 100 && now() - began > 180000)) {
                retry()
                return
            }
            if (progress == 100 && client == null) client = httpClient(ArtiSockets(tor, session))
        } catch (_: Exception) {
            retry()
        }
    }

    private fun retry() {
        val reason = issue
        stop()
        issue = if (reason == 0) 1 else reason
        mode = "tor"
        retryAt = now() + 15000
    }

    fun stop() {
        val old = client
        client = null
        old?.retire()
        if (session != 0L) tor.stop(session)
        session = 0
        mode = ""
        retryAt = 0
        progress = 0
        issue = 0
    }
}
