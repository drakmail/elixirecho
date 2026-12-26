package org.echolinux.android

import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.random.Random
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

private const val REPLAY_PAGE = 128
private const val MAX_PAGES = 128

// A relay can refuse an event for good. After a reconnect it gets the event at once.
private const val LATE_PAUSE = 600000L

/**
 * Relay callbacks are delivered on the account's serial executor. Closing a generation invalidates
 * late callbacks, including confirmations from old routes.
 *
 * In Tor mode there are also [onions], the .onion relays. Someone in Tor Browser reads nothing
 * else, and everybody else reads the other relays, so an event must reach both kinds. The .onion
 * ones can be slow or down, and nothing waits for them: once enough of the others have the event,
 * [stored] is called instead of [accepted].
 */
internal class Relays(
    private val dispatch: (() -> Unit) -> Unit,
    private val incoming: (Obj) -> Unit,
    private val accepted: (String) -> Unit,
    private val urls: List<String>,
    private val onions: List<String> = emptyList(),
    private val stored: (String) -> Unit = {},
    private val caughtUp: (String) -> Unit = {},
) {
    private var tags = emptySet<String>()
    private var pending = emptyList<Obj>()
    private var late = emptyList<Obj>()
    private var current: OkHttpClient? = null
    // Backpressure the socket readers instead of repeatedly cancelling
    // large subscriptions at the same point in a relay's replay.
    private val slots = Semaphore(64, true)
    private var peers = emptyList<Peer>()
    private var requested = emptySet<String>()
    private var evicted = emptySet<String>()
    private var lastRecovery = 0L
    private var cursor = 0

    private class Receipt {
        var at = 0L
        val sources = mutableSetOf<String>()
        var onion = false
    }

    private val receipts = mutableMapOf<String, Receipt>()
    private val multipleRelays = urls.distinct().size >= 2
    private var syncStartedAt = 0L
    var caughtUpOnce = false
        private set

    private fun updateCaughtUp() {
        if (caughtUpOnce || peers.isEmpty()) return
        val regular = peers.filterNot { it.onion }
        val done = regular.count { it.caughtUpDone }
        val elapsed = now() - syncStartedAt
        if (
            done == regular.size ||
                (done >= minOf(2, regular.size) &&
                    (regular.filter { it.ready }.all { it.caughtUpDone } || elapsed >= 15000)) ||
                (peers.any { it.caughtUpDone } && elapsed >= 20000)
        ) {
            caughtUpOnce = true
        }
    }

    val online
        get() = peers.count { it.ready }

    /** Whether we would hear a reply from someone who does not use Tor. */
    val hearsEveryone
        get() = peers.any { it.ready && !it.onion }

    private val sub = "echo"
    private val recovery = "missed"
    private val refetching = "evicted-"

    fun recover(missing: List<String>) {
        if (missing.isEmpty()) {
            if (requested.isNotEmpty())
                peers
                    .filter { it.ready }
                    .forEach {
                        it.ws?.send(arr("CLOSE", recovery).toString())
                    }
            requested = emptySet()
            cursor = 0
            return
        }
        if (online == 0 || now() - lastRecovery < RECOVERY_INTERVAL_MS) return
        lastRecovery = now()
        val start = cursor % missing.size
        requested = (missing.drop(start) + missing.take(start)).take(RECOVERY_BATCH).toSet()
        cursor = (start + requested.size) % missing.size
        val req = arr("REQ", recovery, obj("ids" to Arr(requested))).toString()
        peers.filter { it.ready }.forEach { it.ws?.send(req) }
    }

    /**
     * Requests packets that a bounded queue dropped before they could be authenticated. Some may be
     * forged, so they do not share the slots of [recover], and each connection asks only once.
     */
    fun refetch(ids: List<String>) {
        evicted = ids.toSet()
        peers.filter { it.ready }.forEach { it.refetch(ids) }
    }

    fun stop() {
        peers.forEach {
            it.ws?.cancel()
            it.ws = null
            it.caughtUpDone = false
            it.authWaitUntil = 0L
        }
        peers = emptyList()
        tags = emptySet()
        pending = emptyList()
        late = emptyList()
        current = null
        caughtUpOnce = false
        syncStartedAt = 0L
        requested = emptySet()
        evicted = emptySet()
        lastRecovery = 0
        cursor = 0
        receipts.clear()
    }

    /** [missing] are the events that only the .onion relays still need. */
    fun sync(
        client: OkHttpClient?,
        labels: Set<String>,
        events: List<Obj>,
        tor: Boolean = false,
        missing: List<Obj> = emptyList(),
    ) {
        if (client == null || (labels.isEmpty() && events.isEmpty() && missing.isEmpty())) {
            stop()
            return
        }
        if (current !== client) {
            stop()
            current = client
            peers = urls.map { Peer(it, false) }
            if (tor) peers += onions.map { Peer(it, true) }
            syncStartedAt = now()
        }
        val updated = labels != tags
        if (updated) {
            caughtUpOnce = false
            syncStartedAt = now()
            peers.forEach { it.caughtUpDone = false }
        } else if (syncStartedAt == 0L) {
            syncStartedAt = now()
        }
        tags = labels
        pending = events
        late = missing
        val ids = pending.map { it.s("id") }.toSet()
        val lateIds = late.map { it.s("id") }.toSet()
        receipts.keys.retainAll(ids)
        for (p in peers) {
            p.sent.keys.retainAll { it in ids || (p.onion && it in lateIds) }
            if (p.ws == null && p.next <= now()) p.open(client)
            if (p.ready) {
                if (updated) p.subscribe()
                p.flush()
            }
        }
        updateCaughtUp()
    }

    private inner class Peer(private val url: String, val onion: Boolean) {
        @Volatile var ws: WebSocket? = null
        var ready = false
        var next = 0L
        var failures = 0
        var authId = ""
        var authAt = 0L
        var authWaitUntil = 0L
        var caughtUpDone = false
        val sent = mutableMapOf<String, Long>()
        private val asked = mutableSetOf<String>()
        private var since = 0L
        private var page = ""
        private var pages = 0
        private var serial = 0L
        private var until = Long.MAX_VALUE
        private var limit = REPLAY_PAGE
        private var oldest = Long.MAX_VALUE
        private var count = 0

        fun open(http: OkHttpClient) {
            ws =
                http.newWebSocket(
                    Request.Builder().url(url).build(),
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) = dispatch {
                            if (webSocket === ws) {
                                ready = true
                                failures = 0
                                subscribe()
                                flush()
                            }
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            if (text.length !in 3..131072) return
                            while (!slots.tryAcquire(2, TimeUnit.SECONDS)) {
                                if (webSocket !== ws) return
                            }
                            dispatch {
                                try {
                                    if (webSocket === ws) receive(text)
                                } catch (_: Exception) {
                                    // Malformed or unauthenticated packets have no effect.
                                } finally {
                                    slots.release()
                                }
                            }
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                            lost(webSocket)
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) =
                            lost(webSocket)

                        override fun onFailure(
                            webSocket: WebSocket,
                            t: Throwable,
                            response: Response?,
                        ) = lost(webSocket)
                    },
                )
        }

        fun lost(socket: WebSocket) = dispatch {
            if (socket === ws) {
                ready = false
                ws = null
                sent.clear()
                asked.clear()
                authId = ""
                authWaitUntil = 0L
                caughtUpDone = false
                next = now() + (1000L shl min(6, failures++)) + Random.nextLong(1500)
            }
        }

        fun refetch(ids: List<String>) {
            asked.retainAll(evicted)
            val batch = ids.filter { it !in asked }.take(WAITING_LIMIT)
            if (batch.isEmpty()) return
            val req = arr("REQ", refetching + ++serial)
            for (part in batch.chunked(RECOVERY_BATCH)) req.put(obj("ids" to Arr(part)))
            if (ws?.send(req.toString()) == true) asked.addAll(batch)
        }

        fun subscribe() {
            if (page.isNotEmpty() && page != sub) ws?.send(arr("CLOSE", page).toString())
            page = ""
            caughtUpDone = false
            authWaitUntil = 0L
            if (tags.isEmpty()) {
                ws?.send(arr("CLOSE", sub).toString())
                return
            }
            since = now() / 1000 - Wire.MONTH
            pages = 0
            requestPage(sub, Long.MAX_VALUE, REPLAY_PAGE)
        }

        private fun requestPage(name: String, through: Long, size: Int) {
            page = name
            pages++
            until = through
            limit = size
            oldest = Long.MAX_VALUE
            count = 0
            val req = arr("REQ", name)
            for (batch in tags.chunked(100)) req.put(
                obj(
                    "kinds" to arr(445, 21445),
                    "#h" to Arr(batch),
                    "since" to since,
                    "until" to through.takeIf { it != Long.MAX_VALUE },
                    "limit" to size,
                )
            )
            ws?.send(req.toString())
        }

        // NIP-01 uses inclusive second timestamps. Overlap the boundary
        // instead of skipping the rest of a busy second. Keep the live
        // subscription active throughout all historical queries.
        private fun finishedPage(name: String) {
            if (name != page || page.isEmpty()) return
            if (name != sub) ws?.send(arr("CLOSE", name).toString())
            page = ""
            if (count >= limit && oldest != Long.MAX_VALUE && pages < MAX_PAGES) {
                if (oldest < until) {
                    requestPage("older-" + ++serial, oldest, REPLAY_PAGE)
                    return
                }
                if (limit < 512) {
                    requestPage("older-" + ++serial, oldest, 2 * limit)
                    return
                }
                if (oldest > since) {
                    requestPage("older-" + ++serial, oldest - 1, REPLAY_PAGE)
                    return
                }
            }
            caughtUpDone = true
            updateCaughtUp()
            caughtUp(url)
        }

        fun flush() {
            val socket = ws ?: return
            val time = now()
            if (authWaitUntil > 0 && time > authWaitUntil && authId.isEmpty()) {
                authWaitUntil = 0L
                socket.cancel()
                lost(socket)
                return
            }
            var budget = 25
            for (e in if (onion) late + pending else pending) {
                if (socket.queueSize() > 524288 || budget == 0) break
                val id = e.s("id")
                val pause = if (e in late) LATE_PAUSE else 15000L
                if (time - (sent[id] ?: 0L) < pause) continue
                if (socket.send(arr("EVENT", e).toString())) sent[id] = time
                budget--
            }
        }

        fun receive(frame: String) {
            val msg = parseObj("{\"m\":" + frame + "}", 131100).a("m")
            val refetched = msg.optString(1).startsWith(refetching)
            when (msg.optString(0)) {
                "EVENT" ->
                    if (
                        msg.optString(1) == sub ||
                            msg.optString(1) == recovery ||
                            refetched ||
                            (page.isNotEmpty() && msg.optString(1) == page)
                    ) {
                        val e = msg.getJSONObject(2)
                        if (msg.optString(1) == recovery && e.s("id") !in requested) return
                        if (refetched && e.s("id") !in asked) return
                        if (
                            e.a("tags").length() <= 64 &&
                                (0 until e.a("tags").length()).any {
                                    val tag = e.a("tags").getJSONArray(it)
                                    tag.optString(0) == "h" && tag.optString(1) in tags
                                }
                        ) {
                            if (
                                msg.optString(1) == page && e.optLong("created_at") in since..until
                            ) {
                                count++
                                oldest = minOf(oldest, e.optLong("created_at"))
                            }
                            incoming(e)
                        }
                    }
                "EOSE" ->
                    if (msg.optString(1) == recovery || refetched)
                        ws?.send(arr("CLOSE", msg.optString(1)).toString())
                    else finishedPage(msg.optString(1))
                "CLOSED" -> {
                    val closedSub = msg.optString(1)
                    val reason = msg.optString(2)
                    if (closedSub == sub || (page.isNotEmpty() && closedSub == page)) {
                        if (authId.isNotEmpty() || reason.startsWith("auth-required:")) {
                            authWaitUntil = now() + 15000
                        } else if (closedSub == sub) {
                            ws?.let {
                                it.cancel()
                                lost(it)
                            }
                        } else {
                            page = ""
                            caughtUpDone = true
                            updateCaughtUp()
                            caughtUp(url)
                        }
                    }
                }
                "OK" -> {
                    val id = msg.getString(1)
                    if (id == authId && id.isNotEmpty()) {
                        authId = ""
                        authWaitUntil = 0L
                        if (msg.optBoolean(2)) {
                            sent.clear()
                            subscribe()
                            flush()
                        }
                    } else if (
                        id in sent &&
                            (msg.opt(2) == true ||
                                (msg.opt(2) == false && msg.optString(3).startsWith("duplicate:")))
                    ) {
                        val packet = pending.firstOrNull { it.s("id") == id }
                        if (packet == null && late.none { it.s("id") == id }) return
                        if (packet?.optInt("kind") == 445 && multipleRelays) {
                            val receipt = receipts.getOrPut(id) { Receipt() }
                            if (onion) receipt.onion = true
                            else {
                                if (receipt.sources.isEmpty()) receipt.at = now()
                                receipt.sources.add(url)
                            }
                            if (receipt.sources.isEmpty()) return
                            // One fast relay should not discard a durable chat
                            // event before a second one has had a chance to store
                            // it. Keep retrying while only one relay is available.
                            if (
                                tags.isNotEmpty() &&
                                    receipt.sources.size < 2 &&
                                    now() - receipt.at < 45000
                            )
                                return
                            if (!receipt.onion && peers.any { it.onion }) {
                                stored(id)
                                return
                            }
                        }
                        accepted(id)
                    }
                }
                "AUTH" -> {
                    val challenge = msg.getString(1)
                    if (now() - authAt < 5000 || challenge.length !in 1..1024) return
                    authWaitUntil = 0L
                    authAt = now()
                    val proof =
                        Wire.event(22242, arr(arr("relay", url), arr("challenge", challenge)), "")
                    authId = proof.s("id")
                    ws?.send(arr("AUTH", proof).toString())
                }
            }
        }
    }
}
