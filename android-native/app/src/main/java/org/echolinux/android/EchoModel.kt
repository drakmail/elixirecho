package org.echolinux.android

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient

internal sealed interface UiEvent {
    data class Error(val notice: UiText) : UiEvent

    data class Open(val page: String) : UiEvent

    data class Audio(val uid: String, val bytes: ByteArray) : UiEvent

    data class Photo(val name: String, val bytes: ByteArray, val mime: String = "") : UiEvent
}

internal class EchoModel(
    app: Application,
    private val profile: String,
    urls: List<String>,
    onions: List<String> = emptyList(),
    source: CatalogSource? = null,
    tor: TorClient = NativeTor,
) : AndroidViewModel(app) {
    constructor(
        app: Application
    ) : this(app, "echo.db", Wire.relays.map { "wss://$it" }, Wire.onions.map { "ws://$it" })

    private val ui = android.os.Handler(android.os.Looper.getMainLooper())
    val calls =
        CallController(
            app,
            ::signal,
            ::error,
            turn =
                app.getString(R.string.turn_endpoint)
                    .trim()
                    .takeIf { it.isNotEmpty() }
                    ?.let(::TurnClient),
        )
    val location: LocationTracker =
        LocationTracker(
            app,
            onUpdate = ::updateLocation,
            onStop = ::stopLocation,
            onUnavailable = { error(R.string.error_location_unavailable) },
        )
    val emoji: EmojiIndex by lazy {
        EmojiIndex.load(app.resources.openRawResource(R.raw.emoji))
    }
    private val main = Executors.newSingleThreadScheduledExecutor()
    private val io = Executors.newFixedThreadPool(3)
    private val route = Routes(File(app.noBackupFilesDir, "arti").absolutePath, tor)
    private val relays = Relays(::dispatch, ::receive, ::ack, urls, onions, { ack(it, false) })
    private val push =
        PushControl(
            app,
            ::dispatch,
            ::ackPush,
            urls,
            source ?: CatalogSource.load(app),
            tor,
            { foreground },
            { relays.online > 0 },
        )
    private val _screen = MutableStateFlow(Screen())
    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 24)
    val screen = _screen.asStateFlow()
    val events = _events.asSharedFlow()
    private var vault: Vault? = null
    private var a = Account()
    private var foreground = false
    // After the user leaves, Echo may stay connected to finish what it has begun.
    private var finishing = false
    private var leaving = false // the first two seconds
    private var leftAt = 0L
    private var spokeAt = 0L
    private val missedCalls = mutableListOf<Obj>()
    private val junk = JunkCounter()
    private val awake
        get() = foreground || leaving || finishing

    private var started = false
    private var selected = ""
    private var lastMaintenance = 0L
    private var nextReport = 0L
    private var nextPostRelease = Long.MAX_VALUE
    private var pageSize = WINDOW
    private val running = mutableSetOf<String>()
    private val retry = mutableMapOf<String, Long>()
    private val downloads = RelayDownloads()
    private var generation = 0
    private var pendingFile: (() -> Unit)? = null
    private var nextSync = 0L
    private val cache = mutableSetOf<String>()
    private val botChecks = linkedMapOf<String, String>()
    private var checkingBot = ""
    private var protectionEnabled = false
    private val _covered = MutableStateFlow(false)
    val covered = _covered.asStateFlow()
    private val _searchMatches = MutableStateFlow<Set<String>?>(null)
    val searchMatches = _searchMatches.asStateFlow()
    private var resumeOnUnlock = false
    private var pausedAt: Long? = null // UI thread, elapsed time includes deep sleep
    private val autoLock = Runnable { if (pausedAt != null) lock() }

    init {
        dispatch { openProfile(false) }
        main.scheduleWithFixedDelay(
            {
                if (started && awake)
                    runCatching { tick() }.onFailure { error(R.string.error_connection_refresh) }
                if (finishing && !unfinished()) disconnect()
            },
            1,
            1,
            TimeUnit.SECONDS,
        )
    }

    private fun openProfile(authenticated: Boolean) {
        check(vault == null)
        val app = getApplication<Application>()
        try {
            protectionEnabled = ProfileKeys(app, profile).locked
            if (protectionEnabled && !authenticated) {
                _screen.value = Screen(loaded = true, protection = true, needsUnlock = true)
                return
            }
            vault = Vault(app, profile, authenticated)
            a = checkNotNull(vault).read()
            if (a.expire()) vault!!.commit(a)
            cache.addAll(a.data.a("seen").strings())
            publish()
        } catch (_: android.security.keystore.UserNotAuthenticatedException) {
            _screen.value =
                Screen(loaded = true, protection = true, needsUnlock = true, authFailed = true)
        } catch (_: Exception) {
            runCatching { vault?.close() }
            vault = null
            a = Account()
            _screen.value = Screen(loaded = true, locked = true)
        }
    }

    fun authenticated(action: AuthAction) = dispatch {
        if (action == AuthAction.Open) {
            if (vault == null && _screen.value.needsUnlock && foreground) {
                openProfile(true)
                if (vault != null) {
                    ui.post { calls.foreground(true) }
                    if (resumeOnUnlock) {
                        resumeOnUnlock = false
                        started = true
                        publish()
                        if (foreground && route.mode.isEmpty()) connect()
                    }
                }
            }
            return@dispatch
        }
        if (!foreground || !started || vault == null) return@dispatch
        val enable = action == AuthAction.Enable
        if (enable == protectionEnabled) return@dispatch
        try {
            vault!!.protect(enable)
            protectionEnabled = enable
            status()
            error(if (enable) R.string.notice_lock_enabled else R.string.notice_lock_disabled)
        } catch (_: Exception) {
            protectionEnabled =
                runCatching { ProfileKeys(getApplication(), profile).locked }.getOrDefault(true)
            status()
            error(R.string.error_lock_change)
        }
    }

    fun lock() {
        if (!_screen.value.protection || _screen.value.needsUnlock) return
        _covered.value = true
        calls.foreground(false)
        calls.forgetTurn()
        ui.post { location.stop() }
        dispatch {
            if (_screen.value.needsUnlock) {
                _covered.value = false
                return@dispatch
            }
            resumeOnUnlock = started
            started = false
            selected = ""
            pageSize = WINDOW
            _searchMatches.value = null
            botChecks.clear()
            checkingBot = ""
            try {
                disconnect()
                push.clearSession()
            } finally {
                runCatching { vault?.close() }
                vault = null
                a = Account()
                cache.clear()
                junk.clear()
                missedCalls.clear()
                downloads.clear()
                _screen.value = Screen(loaded = true, protection = true, needsUnlock = true)
                _covered.value = false
            }
        }
    }

    private fun dispatch(block: () -> Unit) {
        try {
            main.execute(block)
        } catch (_: RejectedExecutionException) {
            /* closed */
        }
    }

    private fun error(text: UiText) {
        _events.tryEmit(UiEvent.Error(text))
    }

    private fun error(@StringRes id: Int, vararg args: Any) {
        error(UiText.Resource(id, *args))
    }

    private fun go(page: String) {
        _events.tryEmit(UiEvent.Open(page))
    }

    private class ProfileWriteFailure(cause: Exception) : IllegalStateException(cause)

    private fun commit(next: Account, enrolling: Boolean = false) {
        val visible = next.chatOrNull(selected)
        if (visible != null && foreground) visible.put("unread", 0)
        push.reconcile(next, enrolling)
        val news =
            !foreground &&
                next.chats.any { c ->
                    c.notifies() &&
                        c.optInt("unread") > (a.chatOrNull(c.s("id"))?.optInt("unread") ?: 0)
                }
        val db = checkNotNull(vault)
        try {
            db.commit(next)
        } catch (e: Exception) {
            if (now() >= nextReport) {
                error(R.string.error_storage_write)
                nextReport = now() + 10000
            }
            throw ProfileWriteFailure(e)
        }
        for (c in next.chats) next.trimWindow(c, if (c.s("id") == selected) pageSize else WINDOW)
        a = next
        if (next.spokeAt > 0) spokeAt = next.spokeAt
        next.spokeAt = 0
        if (profile == "echo.db")
            runCatching {
                push.registration.allow(
                    next.data.has("push") && next.chats.any { it.notifies() }
                )
            }
                .onFailure { error(R.string.error_check_notifications) }
        cache.clear()
        cache.addAll(a.data.a("seen").strings())
        publish()
        if (started && awake && route.mode == a.net)
            runCatching { sync() }.onFailure { error(R.string.error_connection_interrupted) }
        val signals = next.calls.toList()
        next.calls.clear()
        if (!foreground) {
            missedCalls += signals
            val ringing = signals.any {
                !it.optBoolean("mine") &&
                    it.o("data").isLoud() &&
                    next.chat(it.s("chat")).notifies()
            }
            if (a.data.has("push") && (news || ringing)) getApplication<Application>().showUpdates()
            return
        }
        deliverCalls(signals)
    }

    private fun deliverCalls(signals: List<Obj>) {
        val rooms = screen.value.chats
        ui.post {
            calls.refresh(rooms)
            location.refresh(rooms)
            for (message in signals) {
                rooms
                    .firstOrNull { it.id == message.s("chat") }
                    ?.let { calls.incoming(it, message) }
            }
        }
    }

    private fun computeNextPostRelease(): Long {
        val time = now()
        var next = Long.MAX_VALUE
        for (c in a.chats) {
            if (!c.optBoolean("group") || !a.canSend(c)) continue
            for (p in c.posts()) {
                if (p.optBoolean("deleted") || p.optBoolean("hidden")) continue
                val at = Posts.visibleAt(p)
                if (at > time && at < next) next = at
            }
        }
        return next
    }

    private fun publish() {
        nextPostRelease = computeNextPostRelease()
        status(a.project())
    }

    private fun status(base: Screen = _screen.value) {
        val online = relays.online > 0
        val status =
            when {
                !foreground || !started -> UiText.Empty
                a.net == "tor" && route.issue > 0 -> UiText.Resource(R.string.status_tor_unavailable)
                a.net == "tor" && route.client == null ->
                    UiText.Resource(R.string.status_tor_progress, route.progress.coerceIn(0, 99))
                online && a.net == "tor" -> UiText.Resource(R.string.status_online_tor)
                online -> UiText.Resource(R.string.status_online_direct)
                a.subscriptions().isEmpty() && a.outbox().isEmpty() ->
                    UiText.Resource(
                        if (a.net == "tor") R.string.status_tor_ready else R.string.mode_direct
                    )
                a.net == "tor" -> UiText.Resource(R.string.status_tor_connecting)
                else -> UiText.Resource(R.string.status_connecting)
            }
        val next =
            base.copy(
                protection = protectionEnabled,
                started = started,
                status = status,
                connected = online,
                push = push.view(a),
                busy = pendingFile != null || running.any { it.startsWith("file") },
                botChecks = botChecks.toMap(),
                canCheckBots = started && foreground && route.client != null,
            )
        if (_screen.value != next) _screen.value = next
    }

    private fun change(
        @StringRes message: Int = R.string.error_action_failed,
        completed: ((Boolean) -> Unit)? = null,
        action: Account.() -> String?,
    ) = dispatch {
        var saved = false
        try {
            val next = a.candidate()
            val page = next.action()
            commit(next)
            saved = true
            if (page != null) go(page)
        } catch (_: OutboxFull) {
            error(R.string.error_outbox_full)
        } catch (_: ProfileWriteFailure) {
            // commit already reported the storage error.
        } catch (_: Exception) {
            error(message)
        } finally {
            if (completed != null) ui.post { completed(saved) }
        }
    }

    fun foreground(on: Boolean, changingConfig: Boolean = false) {
        ui.removeCallbacks(autoLock)
        if (on) {
            if (pausedAt?.let { SystemClock.elapsedRealtime() - it >= LOCK_DELAY } == true) lock()
            pausedAt = null
        } else if (!changingConfig && _screen.value.protection && !_screen.value.needsUnlock) {
            pausedAt = SystemClock.elapsedRealtime()
            val app = getApplication<Application>()
            if (
                app.getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked ||
                    !app.getSystemService(android.os.PowerManager::class.java).isInteractive
            )
                lock()
            else ui.postDelayed(autoLock, LOCK_DELAY)
        }
        dispatch {
            foreground = on
            leaving = !on
            if (on) stay(false)
            if (started && on) {
                if (route.mode.isEmpty()) connect()
                val calls = missedCalls.filter { now() - it.o("data").optLong("ts") < 90000 }
                missedCalls.clear()
                if (calls.isNotEmpty()) deliverCalls(calls)
                // The open chat could get messages in the meantime. A commit marks them as read.
                if ((a.chatOrNull(selected)?.optInt("unread") ?: 0) > 0)
                    runCatching { commit(a.candidate()) }
            }
            if (!on) {
                leftAt = SystemClock.elapsedRealtime()
                // Allow a short activity transition.
                main.schedule(
                    {
                        leaving = false
                        if (!foreground && !finishing && vault != null) {
                            ui.post { location.stop() }
                            if (unfinished()) stay(true) else disconnect()
                        }
                    },
                    2,
                    TimeUnit.SECONDS,
                )
            }
        }
    }

    fun start(nick: String, mode: String) = dispatch {
        if (vault == null) return@dispatch
        try {
            val next = a.candidate()
            next.profile(nick, mode)
            botChecks.clear()
            checkingBot = ""
            disconnect()
            commit(next)
            started = true
            if (profile == "echo.db")
                a.data.optJSONObject("push")?.let {
                    push.registration.refresh(it.o("gateway").s("vapid"))
                }
            if (foreground) connect()
            publish()
        } catch (_: Exception) {
            error(R.string.error_profile_start)
            // The profile is as before, so return to its network.
            if (started && foreground && route.mode.isEmpty()) connect()
        }
    }

    /**
     * A subscription needs an answer through Google, and the Watcher also reports our own message.
     * While Echo is still connected it hears the replies itself.
     */
    private fun unfinished(): Boolean {
        val away = SystemClock.elapsedRealtime() - leftAt
        if (!started || away > FINISH_LIMIT) return false
        if (push.busy(a)) return true
        return a.data.has("push") &&
            (now() - spokeAt in 0..OWN_SIGNAL || (a.outbox().isNotEmpty() && away < OUTBOX_WAIT))
    }

    private fun stay(on: Boolean) {
        if (finishing == on) return
        finishing = on
        val app = getApplication<Application>()
        if (on) FinishJob.begin(app) { dispatch { if (!foreground && finishing) disconnect() } }
        else {
            Presence.coveredUntil = 0
            FinishJob.end(app)
        }
    }

    private fun disconnect() {
        leaving = false
        stay(false)
        generation++
        relays.stop()
        push.stop()
        route.stop()
        downloads.disconnect()
        running.clear()
        if (pendingFile != null) {
            pendingFile = null
            error(R.string.error_transfer_cancelled)
        }
        retry.clear()
        status()
    }

    private fun connect() {
        route.start(a.net)
        sync()
    }

    fun reconnect() = dispatch {
        if (started && foreground) {
            disconnect()
            connect()
        }
    }

    private fun sync() {
        if (route.mode != a.net) return
        val labels = a.subscriptions()
        val large = a.large().toSet()
        val events = a.outbox().filter { it !in large }
        relays.sync(route.client, labels, events, a.net == "tor", a.late())
        relays.recover(
            a.chats.filter(a::active).flatMap {
                it.optJSONArray("retryEvents")?.strings().orEmpty().asReversed()
            } + downloads.pending(labels, SystemClock.elapsedRealtime())
        )
        relays.refetch(a.chats.filter(a::active).flatMap { it.evictedEvents() })
        push.sync(a, route, foreground || leaving)
        status()
    }

    private fun tick() {
        val time = now()
        route.tick()
        if (!foreground)
            Presence.coveredUntil =
                if (relays.hearsEveryone && a.outbox().isEmpty() && time - spokeAt in 0..OWN_SIGNAL)
                    SystemClock.elapsedRealtime() + 3000
                else 0
        if (time >= nextPostRelease) publish()
        if (route.client != null) {
            val pending = pendingFile
            pendingFile = null
            pending?.invoke()
        }
        // This must not hold up messages. A failed commit has already been reported.
        if (foreground) runCatching { followList() }
        if (push.refreshDue(a)) {
            val next = a.candidate()
            if (push.reconcile(next)) commit(next)
        }
        if (time - lastMaintenance >= 5000) {
            lastMaintenance = time
            if (profile == "echo.db") {
                a.data.optJSONObject("push")?.let {
                    push.registration.refresh(it.o("gateway").s("vapid"))
                }
            }
            val due = a.hasExpired(time)
            if (due) {
                val next = a.candidate()
                if (next.expire(time)) commit(next)
            }
            val room =
                a.chats.firstOrNull { c ->
                    (c.readyToDrain(time) || relays.caughtUpOnce) && a.maintenanceDue(c, time)
                }
            if (room != null) {
                val next = a.candidate()
                next.maintainChat(next.chat(room.s("id")), time)
                commit(next)
            }
        }
        if (time >= nextSync) {
            nextSync = time + 3000
            sync()
            transfers()
        }
        status()
    }

    private fun ackPush(id: String) {
        if (!awake || !started) return
        val next = a.candidate()
        if (next.ackPush(id)) commit(next)
    }

    fun enablePush(catalog: String) = dispatch {
        try {
            val pair =
                if (catalog.isNotBlank()) PushPlan.select(catalog).put("ours", false)
                else push.choice.choose(a)
            usePair(pair, refresh = true)
        } catch (_: ProfileWriteFailure) {
            // commit already reported the storage error.
        } catch (_: Exception) {
            error(R.string.error_push_catalog)
        }
    }

    /**
     * The signed list can bring the first pair of servers, replace it or take it away. Echo also
     * leaves a pair that has not answered for long.
     */
    private fun followList() {
        val pair = push.review(a)
        if (pair !== a.data.optJSONObject("push")) usePair(pair, refresh = false)
    }

    /** Null means that there are no servers now, and notifications start when they appear. */
    private fun usePair(pair: Obj?, refresh: Boolean) {
        val registration = push.registration
        val next = a.candidate()
        if (pair == null) {
            registration.unregister(expect = true)
            next.changePush(null)
            commit(next)
            return
        }
        val vapid = pair.o("gateway").s("vapid")
        val known = registration.matches(vapid)
        // If Echo stops before it has registered again, it continues at the next start.
        if (!known) push.expect(pair)
        next.changePush(pair, again = refresh)
        commit(next, enrolling = true)
        if (refresh || !known) registration.register(vapid)
        registration.allow(a.chats.any { it.notifies() })
        status()
    }

    fun disablePush() = dispatch {
        // Stop pending grants before revoking locally. Even if the vault
        // write fails, the next open can only enqueue revocations.
        push.clearSession()
        push.registration.unregister()
        val next = a.candidate()
        next.data.remove("push")
        runCatching { commit(next) }.onFailure { error(R.string.error_push_revoke_save) }
        status()
    }

    fun notifyChat(chatId: String, enabled: Boolean) = change {
        require(data.has("push") && chat(chatId).has("state") && !chat(chatId).has("left"))
        chat(chatId).put("notify", enabled)
        null
    }

    private fun ack(id: String) = ack(id, true)

    private fun ack(id: String, onion: Boolean) {
        if (!started || !awake) return
        val waiting = if (onion) a.outbox() + a.late() else a.outbox()
        if (waiting.none { it.s("id") == id }) return
        val next = a.candidate()
        if (next.ack(id, onion)) commit(next)
    }

    private fun receive(e: Obj) {
        if (!started || !awake || e.s("id") in cache || a.seen(e)) return
        try {
            take(e)
        } catch (x: Exception) {
            if (x.isBadPacket()) suspect(e)
            throw x
        }
    }

    private fun suspect(e: Obj) {
        val id = a.junkChat(e)?.s("id") ?: return
        if (!junk.add(id, e.s("id"))) return
        val next = a.candidate()
        next.chat(id).put("noisy", now())
        commit(next)
    }

    private fun take(e: Obj) {
        if (e.s("content").startsWith("~blob ")) {
            val tag = Wire.destination(e)
            if (tag !in a.subscriptions()) return
            val meta = parseObj(e.s("content").substring(6))
            require(Blobs.valid(meta) && meta.getInt("size") <= MAX_RELAY_BLOB)
            val id = e.s("id")
            val hasCapacity = route.client != null && running.size < 5 && "event$id" !in running
            if (!downloads.reserve(id, tag, SystemClock.elapsedRealtime(), hasCapacity)) return
            background(
                "event$id",
                false,
                { client ->
                    Blobs.download(client, meta, MAX_RELAY_BLOB)
                        .decodeToString(throwOnInvalidSequence = true)
                },
                completed = { ok -> downloads.done(id, ok, SystemClock.elapsedRealtime()) },
            ) { next, body ->
                require(next.incoming(e, body))
            }
        } else {
            val next = a.candidate()
            if (next.incoming(e)) commit(next)
        }
    }

    private fun <T> background(
        key: String,
        user: Boolean,
        work: (OkHttpClient) -> T,
        completed: ((Boolean) -> Unit)? = null,
        commitResult: Boolean = true,
        finish: (Account, T) -> Unit,
    ) {
        val client = route.client
        if (user && (pendingFile != null || running.any { it.startsWith("file") })) {
            error(R.string.error_transfer_busy)
            return
        }
        if (client == null || !awake || !started) {
            if (user && started) {
                // A picker can stay open longer than the foreground Tor
                // session. Retain the request in memory on the same route.
                val token = generation
                pendingFile = {
                    if (generation == token)
                        background(key, true, work, completed, commitResult, finish)
                }
                status()
                error(
                    if (a.net == "tor") R.string.notice_transfer_waits_tor
                    else R.string.notice_waiting_connection
                )
            } else if (user) error(R.string.error_wait_network)
            return
        }
        if ((retry[key] ?: 0L) > now() || !running.add(key)) return
        val token = generation
        status()
        io.execute {
            val result = runCatching { work(client) }
            dispatch done@{
                if (token != generation) return@done
                running.remove(key)
                try {
                    if (commitResult) {
                        val next = a.candidate()
                        finish(next, result.getOrThrow())
                        commit(next)
                    } else {
                        finish(a, result.getOrThrow())
                    }
                    retry.remove(key)
                    completed?.invoke(true)
                } catch (_: Exception) {
                    if (user) error(R.string.error_transfer_failed)
                    if (completed != null) completed(false)
                    else if (!user) retry[key] = now() + 60000
                }
                status()
            }
        }
    }

    private fun transfers() {
        if (route.client == null) return
        for (job in a.deviceJobs().take(3)) {
            val id = job.s("id")
            background(
                "archive$id",
                false,
                { client ->
                    if (job.has("put"))
                        Blobs.upload(client, job.o("put").bytes(), obj("name" to "archive"))
                    else
                        parseObj(
                            Blobs.download(client, job.o("meta")).decodeToString(),
                            Blobs.LIMIT,
                        )
                },
            ) { next, body ->
                next.finishJob(id, body)
            }
        }
        for (event in a.large().take(2)) {
            val id = event.s("id")
            background(
                "upload$id",
                false,
                { client ->
                    Blobs.upload(client, event.s("content").toByteArray(), obj("name" to "event"))
                },
            ) { next, info ->
                val entry = next.data.a("queue").objects().single { it.o("event").s("id") == id }
                val tag = event.a("tags").getJSONArray(0).getString(1)
                val remaining = ((entry.getLong("until") - now()) / 1000L).toInt()
                require(remaining > 0)
                val small =
                    Wire.packet(
                        tag,
                        "~blob " + info,
                        if (event.optInt("kind") == 21445) 0 else remaining,
                        next.chatOrNull(entry.s("chat"))?.mark(entry.s("mark")),
                    )
                entry.put("event", small)
                next.data.a("seen").bounded(small.s("id"), 3000)
                next.chatOrNull(entry.s("chat"))?.let { c ->
                    next.updateEvent(c, id) { it.put("event", small.s("id")) }
                }
            }
        }
    }

    fun search(query: String) = dispatch {
        if (query.isBlank() || vault == null) {
            _searchMatches.value = null
            return@dispatch
        }
        _searchMatches.value = runCatching { a.searchChats(query) }.getOrNull()
    }

    fun read(chatId: String) = dispatch {
        if (selected != chatId) {
            a.chatOrNull(selected)?.let { a.trimWindow(it, WINDOW) }
            pageSize = WINDOW
        }
        selected = chatId
        val c = a.chatOrNull(chatId)
        if (c != null && c.optInt("unread") > 0) {
            val next = a.candidate()
            next.chat(chatId).put("unread", 0)
            runCatching { commit(next) }
        } else if (vault != null) publish()
    }

    fun earlier(chatId: String) = dispatch {
        if (selected != chatId) return@dispatch
        runCatching {
            if (a.older(a.chat(chatId))) {
                pageSize += WINDOW
                publish()
            }
        }
            .onFailure { error(R.string.error_history_read) }
    }

    fun create(title: String, group: Boolean) =
        change(R.string.error_create_chat) {
            val c = if (group) newGroup(title) else newDirect(title)
            if (group) createInvite(c)
            "invite/" + c.s("id")
        }

    fun accept(link: String) =
        change(R.string.error_accept_invite) {
            // A chat stays in the network where its link was opened. It shows if it is paused.
            "chat/" + (opened(link) ?: accept(link)).s("id")
        }

    fun submit(chat: String, text: String, reply: String?, edit: String?, done: (Boolean) -> Unit) =
        change(R.string.error_message_save, done) {
            if (edit == null) send(chat(chat), text, reply)
            else change(chat(chat), edit, "edit", text)
            null
        }

    fun retryMessage(chat: String, uid: String) =
        change(R.string.error_retry_send) {
            retryLine(chat(chat), uid)
            null
        }

    fun edit(chat: String, uid: String, kind: String, value: String = "") = change {
        change(chat(chat), uid, kind, value)
        null
    }

    fun verify(id: String, number: String) = change {
        val c = chat(id)
        require(number == c.o("state").s("number"))
        c.put("verified", true)
        c.remove("verifyAgain")
        null
    }

    fun invite(id: String) = change {
        val c = chat(id)
        if (!c.has("link")) createInvite(c)
        "invite/$id"
    }

    fun member(id: String, person: String, give: Boolean) = change {
        if (give) handOver(chat(id), person) else removeMember(chat(id), person)
        null
    }

    fun rename(id: String, title: String) = change {
        renameGroup(chat(id), title)
        null
    }

    fun leave(id: String) = change {
        leaveGroup(chat(id))
        "list"
    }

    fun forget(id: String) = change {
        forget(chat(id))
        "list"
    }

    fun device(link: String) =
        change(R.string.error_device_link) {
            linkDevice(link)
            "devices"
        }

    fun manage(id: String, action: String, history: Boolean = false) = change {
        val d = devicesForNetwork().single { it.s("id") == id }
        when (action) {
            "confirm" -> confirmDevice(d, history)
            "share" -> shareChats(d)
            "unlink" -> unlink(d)
        }
        null
    }

    fun upload(id: String, uri: Uri?, voice: ByteArray? = null, seconds: Int = 0) = dispatch {
        val c = a.chatOrNull(id)
        if (c == null || !a.canSend(c)) {
            error(R.string.error_wait_chat_join)
            return@dispatch
        }
        val digest = c.o("state").s("digest")
        background(
            "filePut",
            true,
            { client ->
                val resolver = getApplication<Application>().contentResolver
                val content =
                    voice
                        ?: requireNotNull(resolver.openInputStream(requireNotNull(uri))).use {
                            it.boundedBytes(Blobs.LIMIT)
                        }
                val attrs =
                    if (uri == null)
                        obj(
                            "name" to "voice.m4a",
                            "voice" to true,
                            "dur" to seconds,
                            "mime" to "audio/mp4",
                        )
                    else {
                        val title =
                            resolver
                                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                                ?.use { if (it.moveToFirst()) it.getString(0) else null }
                        obj(
                            "name" to
                                (title ?: getApplication<Application>().getString(R.string.file))
                                    .clean(180),
                            "mime" to (resolver.getType(uri) ?: "application/octet-stream"),
                        )
                    }
                Blobs.upload(client, content, attrs)
            },
        ) { next, meta ->
            val target = next.chat(id)
            require(target.o("state").s("digest") == digest)
            next.sendVisible(target, obj("t" to "file", "file" to meta, "text" to ""))
        }
    }

    fun download(id: String, uid: String, destination: Uri?) = dispatch {
        val c = a.chatOrNull(id) ?: return@dispatch
        if (!a.active(c)) return@dispatch
        val meta = a.line(c, uid)?.optJSONObject("file") ?: return@dispatch
        if (!Blobs.valid(meta)) return@dispatch
        background(
            "fileGet",
            true,
            work = { client ->
                val bytes = Blobs.download(client, meta)
                if (destination != null) {
                    saveDocument(getApplication(), destination, bytes)
                    null
                } else bytes
            },
            commitResult = false,
        ) { current, bytes ->
            require(current.line(current.chat(id), uid)?.has("file") == true)
            if (destination == null && meta.optBoolean("voice"))
                _events.tryEmit(UiEvent.Audio(uid, requireNotNull(bytes)))
            else if (destination == null && meta.s("mime").startsWith("image/"))
                _events.tryEmit(
                    UiEvent.Photo(meta.s("name").clean(180), requireNotNull(bytes), meta.s("mime"))
                )
            else error(R.string.file_saved)
        }
    }

    fun signal(id: String, body: Obj) =
        change(R.string.error_call_signal) {
            signal(chat(id), body)
            null
        }

    fun sendPoll(chatId: String, question: String, options: List<String>, multi: Boolean) =
        change(R.string.error_poll_invalid) {
            sendPoll(chat(chatId), question, options, multi)
            null
        }

    fun votePoll(chatId: String, uid: String, choices: List<Int>) = change {
        votePoll(chat(chatId), uid, choices)
        null
    }

    fun closePoll(chatId: String, uid: String) = change {
        closePoll(chat(chatId), uid)
        null
    }

    fun sendPayment(
        chatId: String,
        amount: String,
        holder: String,
        iban: String,
        why: String,
        done: (Boolean) -> Unit = {},
    ) =
        change(R.string.error_payment_invalid, done) {
            sendPayment(chat(chatId), amount, holder, iban, why)
            null
        }

    fun markPaid(chatId: String, uid: String, on: Boolean) = change {
        markPaid(chat(chatId), uid, on)
        null
    }

    fun closePayment(chatId: String, uid: String, status: String) = change {
        closePayment(chat(chatId), uid, status)
        null
    }

    fun sendLocation(
        chatId: String,
        lat: Double,
        lon: Double,
        acc: Double? = null,
        seconds: Int = 0,
        done: (String?) -> Unit = {},
    ) = dispatch {
        var sentUid: String? = null
        try {
            val next = a.candidate()
            sentUid = next.sendLocation(next.chat(chatId), lat, lon, acc, seconds)
            commit(next)
        } catch (_: OutboxFull) {
            error(R.string.error_outbox_full)
        } catch (_: ProfileWriteFailure) {
            // commit already reported storage error.
        } catch (_: Exception) {
            error(R.string.error_position_invalid)
        } finally {
            val uid = sentUid
            ui.post { done(uid) }
        }
    }

    fun updateLocation(chatId: String, uid: String, lat: Double, lon: Double, acc: Double?): Unit =
        dispatch {
            try {
                val next = a.candidate()
                next.updateLocation(next.chat(chatId), uid, lat, lon, acc)
                commit(next)
            } catch (_: Exception) {
                ui.post { location.stop() }
            }
        }

    fun stopLocation(chatId: String, uid: String) = dispatch {
        runCatching {
            val next = a.candidate()
            next.stopLocation(next.chat(chatId), uid)
            commit(next)
        }
    }

    fun pressCard(chatId: String, uid: String, value: String) = change {
        pressCard(chat(chatId), uid, value)
        null
    }

    fun checkBot(domain: String, fingerprint: String) = dispatch {
        val client = route.client
        if (!started || !foreground || client == null) return@dispatch
        if (domain.isEmpty() || Bot.domain(domain) != domain || fingerprint.length != 22) return@dispatch
        val known =
            screen.value.chats.any { chat ->
                !chat.closed &&
                    chat.active &&
                    (chat.botInfo?.let { it.domain == domain && it.fingerprint == fingerprint } == true ||
                        chat.people.any {
                            it.botInfo?.domain == domain && it.botInfo.fingerprint == fingerprint
                        })
            }
        if (!known) return@dispatch
        val key = "$domain/$fingerprint"
        if (checkingBot == key) return@dispatch
        if (checkingBot.isNotEmpty()) botChecks.remove(checkingBot)
        checkingBot = key
        botChecks[key] = "checking"
        status()
        val token = generation
        io.execute {
            val result = Bot.fetchDirectory(client, domain, fingerprint)
            dispatch {
                if (token != generation || checkingBot != key) return@dispatch
                checkingBot = ""
                botChecks[key] = result
                status()
            }
        }
    }

    fun publishPost(
        chatId: String,
        text: String,
        category: String,
        shareable: Boolean,
        photoUri: Uri? = null,
        done: (Boolean) -> Unit = {},
    ) = dispatch {
        val c = a.chatOrNull(chatId)
        if (c == null || !c.optBoolean("group") || !a.canSend(c)) {
            error(R.string.error_action_failed)
            ui.post { done(false) }
            return@dispatch
        }
        if (photoUri == null) {
            change(R.string.error_action_failed, done) {
                sendPost(chat(chatId), text, category, shareable)
                null
            }
            return@dispatch
        }
        val digest = c.o("state").s("digest")
        background(
            "filePost",
            true,
            work = { client ->
                val resolver = getApplication<Application>().contentResolver
                val raw =
                    requireNotNull(resolver.openInputStream(photoUri)).use {
                        it.boundedBytes(Blobs.LIMIT)
                    }
                val (jpeg, thumb) = encodePostPhoto(raw)
                val meta =
                    Blobs.upload(
                        client,
                        jpeg,
                        obj("name" to "photo.jpg", "mime" to "image/jpeg"),
                    )
                meta to thumb
            },
            completed = { ok -> ui.post { done(ok) } },
        ) { next, (meta, thumb) ->
            val target = next.chat(chatId)
            require(target.o("state").s("digest") == digest)
            next.sendPost(target, text, category, shareable, meta, thumb)
        }
    }

    fun sharePost(sourceChatId: String, uid: String, targetChatId: String) =
        change(R.string.error_post_share) {
            sharePost(sourceChatId, uid, targetChatId)
            null
        }

    fun postAction(chatId: String, uid: String, kind: String, value: String? = null) = change {
        postAction(chat(chatId), uid, kind, value)
        null
    }

    fun postFilter(key: String, uid: String, enabled: Boolean, chatId: String = "") = change {
        postFilter(key, uid, enabled, chatId)
        null
    }

    fun markPostsSeen() = dispatch {
        if (vault == null || !screen.value.newPosts) return@dispatch
        runCatching {
            val next = a.candidate()
            next.markPostsSeen()
            commit(next)
        }
    }

    fun downloadPostPhoto(chatId: String, uid: String) = dispatch {
        val c = a.chatOrNull(chatId) ?: return@dispatch
        if (!a.active(c)) return@dispatch
        val post = c.posts().firstOrNull { it.s("uid") == uid } ?: return@dispatch
        val meta = post.optJSONObject("file") ?: return@dispatch
        if (!Blobs.valid(meta)) return@dispatch
        background(
            "filePostGet",
            true,
            work = { client -> Blobs.download(client, meta) },
            commitResult = false,
        ) { _, bytes ->
            _events.tryEmit(
                UiEvent.Photo(meta.s("name").clean(180), bytes, meta.s("mime"))
            )
        }
    }

    override fun onCleared() {
        ui.removeCallbacksAndMessages(null)
        calls.foreground(false)
        calls.close()
        location.clear()
        main.execute {
            foreground = false
            disconnect()
            vault?.close()
            io.shutdownNow()
        }
        main.shutdown()
    }
}

internal const val LOCK_DELAY = 30000L
private const val OWN_SIGNAL = 30000L // the signal about our own message comes in this time
private const val OUTBOX_WAIT = 60000L
private const val FINISH_LIMIT = 600000L
