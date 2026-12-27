package org.echolinux.android

import android.content.Context
import java.io.File
import okhttp3.OkHttpClient

internal data class PushView(
    val enabled: Boolean = false,
    val available: Boolean = false,
    val watcher: String = "",
    val gateway: String = "",
    val ours: Boolean = false, // the pair is from Echo's own list
    val status: String = "",
    val pending: Int = 0,
    val waiting: Int = 0,
    val silent: Int = 0,
    val chats: Map<String, PushState> = emptyMap(),
    val expecting: Boolean = false, // allowed, but there is no pair of servers yet
    val list: ListState = ListState.OFF,
)

/** Everything about notifications goes through Tor. In direct mode it needs a client of its own. */
internal class PushRoute(private val own: Routes) {
    fun client(net: String, chats: Routes): OkHttpClient? {
        if (net == "tor") {
            check(chats.mode == "tor")
            return chats.client
        }
        if (own.mode.isEmpty()) own.start("tor") else own.tick()
        return own.client
    }

    fun stop() {
        if (own.mode.isNotEmpty()) own.stop()
    }
}

/** What the user has allowed on this phone, apart from the profile. */
internal interface PushConsent {
    /** Notifications are on, but there are no servers yet. */
    val expected: Boolean
    /** Android may show notifications. */
    val permitted: Boolean

    /** There is a registration with Google for the Gateway with this key. */
    fun matches(vapid: String): Boolean
}

/** Decides which pair of servers to use. It changes neither the profile nor the registration. */
internal class PushChoice(
    private val catalog: PushCatalog,
    private val consent: PushConsent,
    private val clock: () -> Long = ::now,
) {
    // Older profiles have no mark.
    fun ours(pair: Obj) =
        if (pair.has("ours")) pair.getBoolean("ours") else catalog.bundled.knows(pair)

    /**
     * The user turns notifications on or refreshes them. Null means that Echo has to wait for the
     * list. A pair from a catalog of the user stays as it is.
     */
    fun choose(a: Account): Obj? {
        val pair = a.data.optJSONObject("push")
        if (pair != null && !ours(pair)) return pair
        catalog.refresh()
        val failed = a.failedPairs(clock())
        if (pair == null)
            return if (catalog.remote) null else catalog.servers.select(failed).put("ours", true)
        val signed = catalog.signed
        val servers = catalog.servers
        return when {
            signed != null && signed.find(pair) == null ->
                (signed.replace(pair, failed) ?: signed.replace(pair))?.put("ours", true)
            // The servers do not answer.
            a.pushWaiting(clock()).second > 0 && !servers.isEmpty ->
                (servers.replace(pair, failed + pair.servers())
                        ?: servers.select(listOf(pair.servers())))
                    .put("ours", true)
            else -> pair
        }
    }

    /**
     * The pair that the signed list leads to: the same object if nothing changes, or null if there
     * are no servers for us. The user has already agreed to notifications. If the servers are silent,
     * only the signed list can offer others, so a build without it keeps its pair.
     */
    fun review(a: Account, phone: Phone = Phone.READY): Obj? {
        val pair = a.data.optJSONObject("push")
        if (!catalog.remote) return pair
        val failed = a.failedPairs(clock())
        if (pair == null) {
            val ready = consent.expected && !catalog.due && !catalog.servers.isEmpty
            return if (ready && consent.permitted) catalog.servers.select(failed).put("ours", true)
            else null
        }
        if (!consent.matches(pair.o("gateway").s("vapid"))) return pair
        if (!pair.has("ours")) return pair.without().put("ours", ours(pair))
        val signed = catalog.signed
        if (!pair.getBoolean("ours") || signed == null) return pair
        val next = signed.review(pair, clock(), failed)
        if (next == null || next.has("leave")) return next
        if (signed.find(pair) != null) {
            if (next !== pair || phone != Phone.READY || !a.mayMove(clock())) return next
            return signed.replace(pair, failed + pair.servers())?.put("ours", true) ?: pair
        }
        // Another pair. Without the system permission do not register with Google again.
        return next.takeIf { consent.permitted }
    }

    /**
     * Whether to look for a new list now. [open] tells whether the user is in Echo. The list matters
     * only to those who use our servers or wait for them.
     */
    fun checking(a: Account, open: Boolean): Boolean {
        if (!open || !catalog.remote) return false
        val pair = a.data.optJSONObject("push")
        return (if (pair != null) ours(pair) else consent.expected) && catalog.due
    }
}

internal class PushControl(
    ctx: Context,
    dispatch: (() -> Unit) -> Unit,
    ack: (String) -> Unit,
    urls: List<String>,
    source: CatalogSource = CatalogSource.load(ctx),
    tor: TorClient = NativeTor,
    private val open: () -> Boolean = { true }, // the user is in Echo
    private val online: () -> Boolean = { true },
) {
    val registration = Registration(ctx)
    private val catalog =
        PushCatalog(source, ctx.rawText(R.raw.push_catalog), CatalogFile(ctx), dispatch)
    val choice = PushChoice(catalog, registration)
    private val sender = Relays(dispatch, {}, ack, urls)
    private val route = PushRoute(Routes(File(ctx.noBackupFilesDir, "arti").absolutePath, tor))
    private var revision = -1L
    private var checked = 0L
    private var used = 0L
    private var restored: Obj? = null
    private var previous = ""

    fun view(a: Account): PushView {
        val pair = a.data.optJSONObject("push")
        val (waiting, silent) = a.pushWaiting()
        val expecting = pair == null && catalog.remote && registration.expected
        val list = if (expecting) catalog.state else ListState.OFF
        return PushView(
            pair != null,
            catalog.remote || !catalog.bundled.isEmpty,
            pair?.o("watcher")?.s("operator").orEmpty(),
            pair?.o("gateway")?.s("operator").orEmpty(),
            pair != null && choice.ours(pair),
            registration.state,
            a.pushQueue().size,
            waiting,
            silent,
            if (pair == null) emptyMap()
            else a.chats.filter { it.notifies() }.associate { it.s("id") to a.pushState(it.s("id")) },
            expecting,
            if (list == ListState.READY && registration.permitted) ListState.LOADING else list,
        )
    }

    private val phone: Phone
        get() {
            val state = registration.state
            return when {
                state != "ready" && state != "pending" -> Phone.FAULTY
                !online() -> Phone.OFFLINE
                !open() || state == "pending" -> Phone.UNSURE
                !registration.permitted -> Phone.FAULTY
                else -> Phone.READY
            }
        }

    /** The pair to use from now on, see [PushChoice.review]. */
    fun review(a: Account): Obj? = choice.review(a, phone)

    /** Something would stay unfinished if Echo disconnected now. */
    fun busy(a: Account): Boolean =
        a.pushBusy(restored) || (a.data.has("push") && registration.state == "pending")

    fun refreshDue(a: Account): Boolean =
        (a.data.has("push") &&
            (revision != registration.version ||
                registration.hasCodes ||
                now() - checked > 3600000)) || a.pushDue(restored, phone = phone)

    /** From now until the registration for [pair] Echo may choose servers itself. */
    fun expect(pair: Obj) = registration.expect(catalog.remote && pair.optBoolean("ours"))

    fun reconcile(a: Account, enrolling: Boolean = false): Boolean {
        val key = a.data.optJSONObject("push")?.o("gateway")?.s("vapid").orEmpty()
        val consent = key.isNotBlank() && (enrolling || registration.matches(key))
        if (previous != key || revision != registration.version) {
            revision = registration.version
            previous = key
            restored =
                if (!consent) null else runCatching { registration.subscription(key) }.getOrNull()
        }
        checked = now()
        // The codes belong to the profile that has registered this phone.
        val codes = if (consent) registration.takeCodes() else emptyList()
        return a.syncPush(restored, consent, codes, phone = phone)
    }

    /** [open] tells whether the user is in Echo. The list never keeps it connected. */
    fun sync(a: Account, chats: Routes, open: Boolean) {
        val events = a.pushQueue()
        val gateway = a.data.optJSONObject("push")?.o("gateway")
        val checking = choice.checking(a, open)
        if (events.isNotEmpty() || checking) used = now()
        // Requests go out one by one. Do not restart Tor for each of them.
        if (
            now() - used !in 0..60000 ||
                (gateway != null && !registration.matches(gateway.s("vapid")))
        ) {
            stop()
            return
        }
        val tor = route.client(a.net, chats)
        sender.sync(tor, emptySet(), events)
        if (checking) catalog.sync(tor) else catalog.stop()
    }

    fun stop() {
        sender.stop()
        catalog.stop()
        route.stop()
    }

    fun clearSession() {
        stop()
        restored = null
        previous = ""
        revision = -1
        checked = 0
    }
}
