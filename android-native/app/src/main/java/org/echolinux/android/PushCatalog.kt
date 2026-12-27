package org.echolinux.android

import android.content.Context
import android.util.AtomicFile
import androidx.core.content.edit
import com.google.crypto.tink.subtle.Ed25519Verify
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

private const val HOUR = 3600000L
private const val TOR_WAIT = 180000L
private const val REQUEST_SECONDS = 60L
private const val DAILY = 28 * HOUR // the longest pause between two checks

internal fun Context.rawText(id: Int) =
    resources.openRawResource(id).bufferedReader().use { it.readText() }

/**
 * Where the signed list of servers is published and which keys may sign it: the primary one, then
 * the backup. Both are in res/raw/push_remote.json. While it is empty, Echo downloads nothing.
 */
internal class CatalogSource(val addresses: List<String>, val keys: List<String>) {
    companion object {
        fun load(ctx: Context) = parse(ctx.rawText(R.raw.push_remote))

        fun parse(text: String): CatalogSource {
            val root = parseObj(text)
            require(root.namesList().toSet() == setOf("addresses", "keys"))
            val source = CatalogSource(root.a("addresses").strings(), root.a("keys").strings())
            if (source.addresses.isEmpty() && source.keys.isEmpty()) return source
            for (list in listOf(source.addresses, source.keys))
                require(list.size == 2 && list.distinct().size == 2)
            require(source.keys.all { it.unUrl().size == 32 })
            for (address in source.addresses) {
                val url = address.toHttpUrl()
                require(url.isHttps && url.port == 443 && '.' in url.host && !url.host.isOnion())
                require(url.username.isEmpty() && url.password.isEmpty())
                require(url.query == null && url.fragment == null && url.toString() == address)
            }
            return source
        }
    }
}

/**
 * Which of two lists counts. [key] is the place of the key among our own. A later key replaces the
 * earlier ones for good, whatever the versions are: who has stolen the primary key can sign any
 * version with it. For the same key the higher version counts.
 */
internal data class CatalogStamp(val key: Int, val version: Long) : Comparable<CatalogStamp> {
    override fun compareTo(other: CatalogStamp) =
        compareValuesBy(this, other, CatalogStamp::key, CatalogStamp::version)
}

/**
 * A list of servers, signed with the program in services/push. Nobody trusts the hosts that publish
 * it, so all depends on the signature. It covers the version and the exact bytes of the list.
 */
internal class SignedCatalog
private constructor(val file: ByteArray, val stamp: CatalogStamp, val servers: Servers) {
    companion object {
        const val CONTEXT = "echo/push/catalog/v1|"
        private val header =
            Regex(
                "echo-push-catalog 1\n" +
                    "version ([1-9][0-9]{0,11})\n" +
                    "key ([A-Za-z0-9_-]{43})\n" +
                    "signature ([A-Za-z0-9_-]{86})\n\n"
            )

        private fun head(file: ByteArray): MatchResult {
            require(file.size <= CATALOG_LIMIT)
            // One byte is one character here, so positions in the text and in the file are the same.
            return requireNotNull(header.matchAt(file.toString(Charsets.ISO_8859_1), 0))
        }

        private fun stamp(head: MatchResult, keys: List<String>): CatalogStamp? {
            val place = keys.indexOf(head.groupValues[2])
            return if (place < 0) null else CatalogStamp(place, head.groupValues[1].toLong())
        }

        /** What our own copy says about itself. Null if its key is no longer among [keys]. */
        fun stamp(file: ByteArray, keys: List<String>): CatalogStamp? =
            runCatching { stamp(head(file), keys) }.getOrNull()

        /** Checks everything or throws. */
        fun open(file: ByteArray, keys: List<String>): SignedCatalog {
            val head = head(file)
            val stamp = requireNotNull(stamp(head, keys))
            val (version, key, signature) = head.destructured
            val list = file.copyOfRange(head.value.length, file.size)
            Ed25519Verify(key.unUrl())
                .verify(signature.unUrl(), "$CONTEXT$version|".toByteArray() + list)
            val text = list.decodeToString(throwOnInvalidSequence = true)
            val servers = PushPlan.parse(text, empty = true)
            // The parser of Android ignores repeated names, unknown fields and text after the end.
            require(servers.canonical() == text)
            return SignedCatalog(file, stamp, servers)
        }
    }
}

/** The last accepted list and the time of the next check. They do not belong to a profile. */
internal interface CatalogStore {
    /** Null only if there is no file. */
    fun read(): ByteArray?

    /** Replaces the file as a whole or throws. */
    fun write(file: ByteArray)

    /** When to check again and how many checks have failed in a row. */
    var plan: Pair<Long, Int>
}

internal class CatalogFile(ctx: Context) : CatalogStore {
    private val file = AtomicFile(File(ctx.noBackupFilesDir, "push-catalog"))
    private val prefs = ctx.getSharedPreferences("push-catalog", Context.MODE_PRIVATE)

    override fun read(): ByteArray? =
        try {
            file.readFully()
        } catch (e: FileNotFoundException) {
            if (file.baseFile.exists()) throw e
            null
        }

    override fun write(file: ByteArray) {
        val output = this.file.startWrite()
        try {
            output.write(file)
            output.fd.sync()
            this.file.finishWrite(output)
        } catch (e: Exception) {
            this.file.failWrite(output)
            throw e
        }
        // AtomicFile only logs when it can't rename the file.
        check(this.file.readFully().contentEquals(file))
    }

    override var plan: Pair<Long, Int>
        get() = prefs.getLong("next", 0L) to prefs.getInt("failures", 0)
        set(value) =
            prefs.edit {
                putLong("next", value.first)
                putInt("failures", value.second)
            }
}

internal enum class ListState {
    OFF, // this build has no addresses
    LOADING,
    FAILED,
    EMPTY,
    READY,
}

/**
 * The list of servers that Echo chooses from: the last signed one that this phone has accepted, or
 * the one in the APK. Everything except the requests runs on the account's serial executor.
 */
internal class PushCatalog(
    private val source: CatalogSource,
    bundled: String,
    private val store: CatalogStore,
    private val dispatch: (() -> Unit) -> Unit,
    private val clock: () -> Long = ::now,
) {
    val remote = source.addresses.isNotEmpty()
    val bundled: Servers by lazy {
        runCatching { PushPlan.parse(bundled) }.getOrElse { Servers(emptyList(), emptyList()) }
    }
    private var loaded = false
    private var stamp: CatalogStamp? = null
    private var accepted: SignedCatalog? = null
    private var running: Check? = null
    private var since = 0L

    /** The file is the whole state: its key, its version and the list can't get separated. */
    private fun load() {
        if (loaded || !remote) return
        // An error here must not look like a phone that has never seen a list.
        val file = store.read()
        stamp = file?.let { SignedCatalog.stamp(it, source.keys) }
        accepted = file?.let { runCatching { SignedCatalog.open(it, source.keys) }.getOrNull() }
        loaded = true
    }

    val signed: Servers?
        get() {
            runCatching { load() }
            return accepted?.servers
        }

    val servers: Servers
        get() = signed ?: bundled

    val due: Boolean
        get() {
            if (!remote) return false
            val (next, failures) = store.plan
            // A clock that was moved back must not stop the checks.
            return next - clock() !in 1..DAILY || (signed == null && failures == 0)
        }

    val state: ListState
        get() =
            when {
                !remote -> ListState.OFF
                due -> ListState.LOADING
                !servers.isEmpty -> ListState.READY
                store.plan.second > 0 -> ListState.FAILED
                else -> ListState.EMPTY
            }

    /** The user asks for a check now. */
    fun refresh() {
        if (remote) store.plan = 0L to 0
    }

    /** Call it every few seconds while the list is due. There is no [client] until Tor is ready. */
    fun sync(client: OkHttpClient?) {
        if (running != null || !due) return
        val time = clock()
        if (since == 0L) since = time
        if (client != null) Check(client).also { running = it }.start()
        else if (time - since !in 0..TOR_WAIT) finish(emptyList())
    }

    fun stop() {
        running?.cancel()
        running = null
        since = 0
    }

    private fun accept(found: SignedCatalog): Boolean {
        load()
        val old = stamp
        // Our copy can be damaged. Then the same version repairs it.
        val current = old != null && found.stamp == old && accepted != null
        if (current) return true
        if (old != null && found.stamp < old) return false
        store.write(found.file)
        stamp = found.stamp
        accepted = found
        return true
    }

    // One of the hosts can be stale or hijacked, so the best of all answers counts.
    private fun finish(found: List<SignedCatalog>) {
        stop()
        val best = found.maxByOrNull { it.stamp }
        val done = best != null && runCatching { accept(best) }.getOrDefault(false)
        val failures = if (done) 0 else store.plan.second + 1
        val pause =
            when (failures) {
                0 -> spread(20 * HOUR, DAILY)
                1 -> spread(HOUR / 12, HOUR / 6)
                2 -> spread(HOUR / 2, HOUR)
                3 -> spread(2 * HOUR, 4 * HOUR)
                else -> spread(8 * HOUR, 12 * HOUR)
            }
        store.plan = clock() + pause to failures
    }

    /** Asks all addresses at the same time. The requests end together with the Tor route. */
    private inner class Check(client: OkHttpClient) : Callback {
        private val found = mutableListOf<SignedCatalog>()
        private val calls: List<Call>

        init {
            // Even in direct mode the hosts must not see who uses notifications.
            check(client.socketFactory is ArtiSockets)
            val http = client.newBuilder().callTimeout(REQUEST_SECONDS, TimeUnit.SECONDS).build()
            calls =
                source.addresses.map {
                    // The same for every phone and every version of Echo.
                    val request =
                        Request.Builder()
                            .url(it)
                            .header("User-Agent", "Echo")
                            .header("Accept-Encoding", "identity")
                            .build()
                    http.newCall(request)
                }
        }

        private var left = calls.size

        fun start() = calls.forEach { it.enqueue(this) }

        fun cancel() = calls.forEach { it.cancel() }

        private fun answer(catalog: SignedCatalog?) = dispatch {
            if (running !== this) return@dispatch
            if (catalog != null) found += catalog
            if (--left == 0) finish(found)
        }

        override fun onResponse(call: Call, response: Response) =
            answer(
                runCatching {
                    response.use {
                        require(it.code == 200)
                        val file = it.body.byteStream().boundedBytes(CATALOG_LIMIT)
                        SignedCatalog.open(file, source.keys)
                    }
                }
                    .getOrNull()
            )

        override fun onFailure(call: Call, e: IOException) = answer(null)
    }
}
