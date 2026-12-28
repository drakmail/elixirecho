package org.echolinux.android

import java.io.FileDescriptor
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketImpl
import java.net.SocketOptions
import java.net.SocketTimeoutException
import javax.net.SocketFactory
import okhttp3.Dns

/**
 * The embedded Tor client. It has no proxy and does not listen, not even locally. A stream is a
 * number in the native library that is never reused, and [ArtiSockets] turns it into a socket. The
 * JVM tests use a fake client.
 */
internal interface TorClient {
    class Status(val session: Long, val progress: Int, val issue: Int)

    /** Waits until the previous client has stopped. Fails while another session is running. */
    fun start(root: String): Status

    fun status(session: Long): Status

    /** Ends all streams of this session before it returns. Other sessions are not affected. */
    fun stop(session: Long)

    /** Returns the number of a new stream, or 0 if it is refused. Does not wait for Tor. */
    fun open(session: Long, host: String, port: Int): Long

    // These calls return TIMED_OUT, FAILED or else 0 or a number of bytes. They accept any stream
    // number. A timeout of 0 means no limit.
    fun connect(stream: Long, timeout: Int): Int

    /** Returns 0 at the end of the data. A broken or stopped stream fails instead. */
    fun read(stream: Long, bytes: ByteArray, offset: Int, length: Int, timeout: Int): Int

    fun write(stream: Long, bytes: ByteArray, offset: Int, length: Int): Int

    fun shutdown(stream: Long, output: Boolean)

    /** Wakes all calls that wait for this stream. */
    fun close(stream: Long)

    companion object {
        // Keep in sync with shared-native/tor/streams/src/lib.rs.
        const val TIMED_OUT = -1
        const val FAILED = -2
    }
}

internal object NativeTor : TorClient {
    private fun status(reply: Obj) =
        TorClient.Status(reply.getLong("session"), reply.getInt("progress"), reply.getInt("issue"))

    override fun start(root: String) = status(Native.run("torStart", "root" to root))

    override fun status(session: Long) = status(Native.run("torStatus", "session" to session))

    override fun stop(session: Long) {
        Native.run("torStop", "session" to session)
    }

    override fun open(session: Long, host: String, port: Int) =
        Native.torOpen(session, host.toByteArray(), port)

    override fun connect(stream: Long, timeout: Int) = Native.torConnect(stream, timeout)

    override fun read(stream: Long, bytes: ByteArray, offset: Int, length: Int, timeout: Int) =
        Native.torRead(stream, bytes, offset, length, timeout)

    override fun write(stream: Long, bytes: ByteArray, offset: Int, length: Int) =
        Native.torWrite(stream, bytes, offset, length)

    override fun shutdown(stream: Long, output: Boolean) = Native.torShutdown(stream, output)

    override fun close(stream: Long) = Native.torClose(stream)
}

/**
 * OkHttp must never call the system resolver for a Tor destination. A loopback sentinel carries the
 * original hostname to the socket, which gives it to Arti. The sockets belong to one session of the
 * client and fail after it has stopped. No global Authenticator or system proxy settings are
 * changed.
 */
internal class ArtiSockets(private val tor: TorClient, private val session: Long) :
    SocketFactory(), Dns {
    private val loopback = byteArrayOf(127, 0, 0, 1)
    private val hostPattern = Regex("[A-Za-z0-9.-]{1,253}")

    override fun lookup(hostname: String): List<InetAddress> {
        if (!hostPattern.matches(hostname) || '.' !in hostname || hostname.none { it.isLetter() })
            throw IOException("DNS name required")
        if (hostname.isOnion() && hostname !in Wire.onions)
            throw IOException("Unknown .onion address")
        return listOf(InetAddress.getByAddress(hostname, loopback))
    }

    override fun createSocket(): Socket = ArtiSocket(Stream())

    private class ArtiSocket(stream: Stream) : Socket(stream) {
        init {
            stream.owner = this
        }
    }

    /** [Socket] itself checks and reports whether it is connected, closed or shut down. */
    private inner class Stream : SocketImpl() {
        lateinit var owner: Socket
        private val lock = Any()
        @Volatile private var id = 0L
        @Volatile private var closed = false
        @Volatile private var inputEnded = false
        @Volatile private var readTimeout = 0

        override fun create(stream: Boolean) {
            if (!stream) unsupported()
        }

        override fun connect(remote: SocketAddress, timeout: Int) {
            val addr = remote as? InetSocketAddress ?: throw SocketException("Invalid address")
            val host = addr.hostString
            val known = if (host in Wire.onions) 80 else 443
            if (addr.port != known || addr.address?.address?.contentEquals(loopback) != true)
                throw SocketException("Invalid Tor destination")
            lookup(host)
            // From here on close can cancel the connection.
            synchronized(lock) {
                if (closed) throw SocketException("Socket closed")
                id = tor.open(session, host, addr.port)
            }
            val result = if (id == 0L) TorClient.FAILED else tor.connect(id, timeout)
            if (result != 0) {
                val cancelled = closed
                owner.close()
                throw when {
                    cancelled -> SocketException("Socket closed")
                    result == TorClient.TIMED_OUT -> SocketTimeoutException("Arti timed out")
                    else -> ConnectException("Arti connection failed")
                }
            }
            address = addr.address
            port = addr.port
        }

        override fun close() {
            synchronized(lock) { closed = true }
            tor.close(id)
        }

        private val input =
            object : InputStream() {
                override fun read(): Int {
                    val byte = ByteArray(1)
                    return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 255
                }

                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    checkRange(bytes, offset, length)
                    if (length == 0) return 0
                    val count = tor.read(id, bytes, offset, length, readTimeout)
                    return when {
                        closed -> throw SocketException("Socket closed")
                        count > 0 -> count
                        count == 0 || inputEnded -> -1
                        count == TorClient.TIMED_OUT ->
                            throw SocketTimeoutException("Read timed out")
                        else -> throw SocketException("Connection reset")
                    }
                }

                override fun close() = owner.close()
            }

        private val output =
            object : OutputStream() {
                override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    checkRange(bytes, offset, length)
                    if (length > 0 && tor.write(id, bytes, offset, length) != 0)
                        throw SocketException(if (closed) "Socket closed" else "Broken pipe")
                }

                override fun close() = owner.close()
            }

        private fun checkRange(bytes: ByteArray, offset: Int, length: Int) {
            if (offset < 0 || length < 0 || length > bytes.size - offset)
                throw IndexOutOfBoundsException()
        }

        override fun getInputStream(): InputStream = input

        override fun getOutputStream(): OutputStream = output

        override fun available() = 0

        override fun shutdownInput() {
            inputEnded = true
            tor.shutdown(id, false)
        }

        override fun shutdownOutput() = tor.shutdown(id, true)

        override fun setOption(option: Int, value: Any?) {
            // The other options tune TCP and have no meaning here.
            if (option == SocketOptions.SO_TIMEOUT) readTimeout = value as Int
        }

        override fun getOption(option: Int): Any =
            if (option == SocketOptions.SO_TIMEOUT) readTimeout else unsupported()

        // The TLS sockets of older Android versions bypass the streams above and use the descriptor
        // directly, unless this call fails.
        override fun getFileDescriptor(): FileDescriptor =
            throw UnsupportedOperationException("Not a system socket")

        override fun connect(host: String, port: Int) = unsupported()

        override fun connect(address: InetAddress, port: Int) = unsupported()

        override fun bind(host: InetAddress, port: Int) = unsupported()

        override fun listen(backlog: Int) = unsupported()

        override fun accept(socket: SocketImpl) = unsupported()

        override fun sendUrgentData(data: Int) = unsupported()
    }

    private fun unsupported(): Nothing =
        throw SocketException("Only explicit Tor connects are supported")

    override fun createSocket(host: String, port: Int) = unsupported()

    override fun createSocket(host: InetAddress, port: Int) = unsupported()

    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int) =
        unsupported()

    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int) =
        unsupported()
}
