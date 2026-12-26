package org.echolinux.android

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient

/**
 * OkHttp must never call the system resolver for a Tor destination. A loopback sentinel carries the
 * original hostname to this socket. Each socket authenticates to the per-process Arti listener
 * before TLS is layered on it. No global Authenticator or system proxy settings are changed.
 */
internal class ArtiSockets(private val port: Int, private val password: String) :
    SocketFactory(), Dns {
    init {
        require(port in 1..65535 && password.isHex(32))
    }

    private val loopback = byteArrayOf(127, 0, 0, 1)
    private val endpoint = InetSocketAddress(InetAddress.getByAddress(loopback), port)
    private val hostPattern = Regex("[A-Za-z0-9.-]{1,253}")

    override fun lookup(hostname: String): List<InetAddress> {
        if (!hostPattern.matches(hostname) || '.' !in hostname || hostname.none { it.isLetter() })
            throw IOException("DNS name required")
        return listOf(InetAddress.getByAddress(hostname, loopback))
    }

    override fun createSocket() =
        object : Socket(Proxy.NO_PROXY) {
            override fun connect(remote: SocketAddress, timeout: Int) {
                val addr = remote as? InetSocketAddress ?: throw SocketException("Invalid address")
                if (addr.port != 443 || addr.address?.address?.contentEquals(loopback) != true)
                    throw SocketException("Invalid Tor destination")
                val host = addr.hostString
                lookup(host)
                try {
                    super.connect(endpoint, timeout)
                    val before = soTimeout
                    soTimeout = if (timeout > 0) timeout else 45000
                    handshake(this, host)
                    soTimeout = before
                } catch (e: Exception) {
                    close()
                    throw IOException("Arti connection failed", e)
                }
            }
        }

    private fun handshake(socket: Socket, hostname: String) {
        val input = DataInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        fun expect(version: Int, result: Int) {
            if (input.readUnsignedByte() != version || input.readUnsignedByte() != result)
                throw IOException("Arti rejected the request")
        }
        output.write(byteArrayOf(5, 1, 2))
        expect(5, 2)
        output.write(
            byteArrayOf(1, 4) + "echo".toByteArray() + byteArrayOf(32) + password.toByteArray()
        )
        expect(1, 0)
        val host = hostname.toByteArray()
        output.write(
            byteArrayOf(5, 1, 0, 3, host.size.toByte()) + host + byteArrayOf(1, 0xbb.toByte())
        )
        expect(5, 0)
        expect(0, 1) // fixed-size IPv4 bind reply from src/tor/src/socks.rs
        input.readFully(ByteArray(6))
    }

    private fun unsupported(): Socket =
        throw SocketException("Only explicit Tor connects are supported")

    override fun createSocket(host: String, port: Int) = unsupported()

    override fun createSocket(host: InetAddress, port: Int) = unsupported()

    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int) =
        unsupported()

    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int) =
        unsupported()
}

/**
 * A background job can hold the client of a stopped route and start another request with it, for
 * example to the second Blossom server. After a switch from Direct to Tor that would reveal the IP.
 * OkHttp registers a call before the interceptors run, so a call is either cancelled or refused.
 */
private class RouteGate : Interceptor {
    @Volatile var closed = false

    override fun intercept(chain: Interceptor.Chain) =
        if (closed) throw IOException("The route is stopped") else chain.proceed(chain.request())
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
            addInterceptor(RouteGate())
            proxy(Proxy.NO_PROXY)
            followRedirects(false)
            followSslRedirects(false)
            connectTimeout(if (tor != null) 50L else 15L, TimeUnit.SECONDS)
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

internal class Routes(private val root: String) {
    var client: OkHttpClient? = null
        private set

    var progress = 0
        private set

    var issue = 0
        private set

    private var retryAt = 0L
    private var password = ""
    private var port = 0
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
                if (password.isEmpty()) {
                    began = now()
                    password = randomBytes(16).hex()
                    Native.run("torStart", "root" to root, "password" to password)
                } else Native.run("torStatus")
            progress = status.getInt("progress")
            issue = status.getInt("issue")
            val nextPort = status.getInt("port")
            if (
                progress < 0 ||
                    (progress < 100 && now() - began > 180000) ||
                    (port != 0 && nextPort != port)
            ) {
                retry()
                return
            }
            if (progress == 100 && client == null) {
                port = nextPort
                client = httpClient(ArtiSockets(port, password))
            }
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
        if (password.isNotEmpty()) Native.run("torStop")
        password = ""
        mode = ""
        retryAt = 0
        port = 0
        progress = 0
        issue = 0
    }
}
