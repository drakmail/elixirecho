package org.echolinux.android

import android.content.Context
import java.io.File

internal data class PushView(
    val enabled: Boolean = false,
    val available: Boolean = false,
    val watcher: String = "",
    val gateway: String = "",
    val status: String = "",
    val pending: Int = 0,
    val waiting: Int = 0,
    val silent: Int = 0,
    val chats: Map<String, PushState> = emptyMap(),
)

/**
 * Publication of subscription changes always uses Arti, even for a direct conversation. When the
 * foreground chat mode is Tor we reuse its client.
 */
internal class PushControl(
    ctx: Context,
    dispatch: (() -> Unit) -> Unit,
    ack: (String) -> Unit,
    urls: List<String>,
) {
    val registration = Registration(ctx)
    val bundled =
        ctx.resources.openRawResource(R.raw.push_catalog).bufferedReader().use { it.readText() }
    private val available =
        Obj(bundled).a("watchers").length() > 0 && Obj(bundled).a("gateways").length() > 0
    private val sender = Relays(dispatch, {}, ack, urls)
    private val arti = Routes(File(ctx.noBackupFilesDir, "arti").absolutePath)
    private var revision = -1L
    private var checked = 0L
    private var used = 0L
    private var restored: Obj? = null
    private var previous = ""

    fun view(a: Account): PushView {
        val pair = a.data.optJSONObject("push")
        val (waiting, silent) = a.pushWaiting()
        return PushView(
            pair != null,
            available,
            pair?.o("watcher")?.s("operator").orEmpty(),
            pair?.o("gateway")?.s("operator").orEmpty(),
            registration.state,
            a.pushQueue().size,
            waiting,
            silent,
            if (pair == null) emptyMap()
            else a.chats.filter { it.notifies() }.associate { it.s("id") to a.pushState(it.s("id")) },
        )
    }

    /** Something would stay unfinished if Echo disconnected now. */
    fun busy(a: Account): Boolean =
        a.pushBusy(restored) || (a.data.has("push") && registration.state == "pending")

    fun refreshDue(a: Account): Boolean =
        (a.data.has("push") &&
            (revision != registration.version ||
                registration.hasCodes ||
                now() - checked > 3600000)) || a.pushDue(restored)

    /** Another pair from our own catalog, if the servers of this one do not answer. */
    fun replacement(a: Account): Obj? {
        val pair = a.data.optJSONObject("push") ?: return null
        val known = Obj(bundled)
        val ours =
            listOf("watchers" to "watcher", "gateways" to "gateway").all { (list, role) ->
                known.a(list).objects().any { it.s("id") == pair.o(role).s("id") }
            }
        return if (ours && a.pushWaiting().second > 0) PushPlan.select(bundled) else null
    }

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
        return a.syncPush(restored, consent, codes)
    }

    fun sync(a: Account, chatRoute: Routes) {
        val events = a.pushQueue()
        val gateway = a.data.optJSONObject("push")?.o("gateway")
        if (events.isNotEmpty()) used = now()
        // Requests go out one by one. Do not restart Tor for each of them.
        if (
            now() - used !in 0..60000 ||
                (gateway != null && !registration.matches(gateway.s("vapid")))
        ) {
            stop()
            return
        }
        val tor =
            if (a.net == "tor") {
                check(chatRoute.mode == "tor")
                chatRoute.client
            } else {
                if (arti.mode.isEmpty()) arti.start("tor") else arti.tick()
                arti.client
            }
        sender.sync(tor, emptySet(), events)
    }

    fun stop() {
        sender.stop()
        if (arti.mode.isNotEmpty()) arti.stop()
    }

    fun clearSession() {
        stop()
        restored = null
        previous = ""
        revision = -1
        checked = 0
    }
}
