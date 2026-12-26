package org.echolinux.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class CallParty(
    val key: String,
    val name: String,
    val connected: Boolean = false,
    val video: VideoFeed? = null,
)

internal data class CallView(
    val chat: String,
    val title: String,
    val cid: String,
    val group: Boolean,
    val tor: Boolean,
    val video: Boolean,
    val incoming: Boolean,
    val caller: String,
    val waiting: Boolean = true,
    val status: UiText = UiText.Empty,
    val muted: Boolean = false,
    val camera: Boolean = false,
    val speaker: Boolean = false,
    val preview: VideoFeed? = null,
    val peers: List<CallParty> = emptyList(),
)

/**
 * Owns call state on the main thread, independently of Activity recreation. No PeerConnection, STUN
 * lookup, camera or mic until accept(cid).
 */
internal class CallController(
    private val ctx: Context,
    private val send: (String, Obj) -> Unit,
    private val notice: (UiText) -> Unit,
    private val captureAudio: Boolean = true,
    private val turn: TurnClient? = null,
    private val ice: () -> List<IceServerSpec> = { RtcEngine.stunPool() },
) : RtcEngine.Listener {
    private class Peer(
        var view: CallParty,
        val offered: Boolean,
        val created: Long = now(),
        var answered: Boolean = false,
        val remoteTs: Long = 0L,
    )

    private class Group(
        val cid: String,
        val video: Boolean,
        val seen: MutableMap<String, Long> = mutableMapOf(),
    )

    private val main = Handler(Looper.getMainLooper())
    private val turnExec =
        Executors.newSingleThreadExecutor { task ->
            Thread(task, "echo-turn").apply { isDaemon = true }
        }
    private val _call = MutableStateFlow<CallView?>(null)
    val state = _call.asStateFlow()
    private var current: CallView?
        get() = _call.value
        set(value) {
            _call.value = value
        }

    private val peers = mutableMapOf<String, Peer>()
    private val live = mutableMapOf<String, Group>()
    internal var engine: RtcEngine? = null
        private set

    private var self = ""
    private var remote = ""
    private var offer = ""
    private var joining = false
    private var started = 0L
    private var connectedAt = 0L
    private var lastHere = 0L
    private var visible = true

    private fun clock() = SystemClock.elapsedRealtime()

    fun foreground(show: Boolean) {
        visible = show
        if (!show) {
            hangup()
            live.clear()
        }
    }

    private fun onTurn(task: () -> Unit) {
        try {
            turnExec.execute(task)
        } catch (_: RejectedExecutionException) {
            /* closed */
        }
    }

    /** Does not wait: the credentials go after any request in progress. */
    fun forgetTurn() = onTurn { turn?.clear() }

    fun close() {
        forgetTurn()
        turnExec.shutdown() // still runs what is queued
    }

    private fun prepare(
        c: ChatView,
        cid: String,
        video: Boolean,
        name: String,
        incoming: Boolean,
        join: Boolean,
    ) {
        started = clock()
        lastHere = started
        joining = join
        self = c.leaf
        current = CallView(c.id, c.title, cid, c.group, c.net == "tor", video, incoming, name)
        main.postDelayed(::tick, 1000)
    }

    fun dial(c: ChatView, video: Boolean) {
        if (!visible || !c.callable || current != null) return
        val group =
            live[c.id]?.takeIf {
                c.group &&
                    it.seen.any { entry ->
                        entry.key in c.leaves && clock() - entry.value < 90000
                    }
            }
        prepare(c, group?.cid ?: id(), group?.video ?: video, "", false, group != null)
    }

    fun accept(cid: String) {
        val c = current ?: return
        if (!visible || !c.waiting || c.cid != cid) return
        started = clock()
        lastHere = started
        val ready =
            c.copy(
                waiting = false,
                status = UiText.Resource(R.string.call_status_connecting),
                camera = c.video,
                speaker = c.video,
            )
        val client = turn
        if (client == null) {
            startEngine(ready, ice())
            return
        }
        // The controls already work while the credentials load. startEngine applies them.
        current = ready
        onTurn {
            val fetched = runCatching { client.fetch() }.getOrDefault(emptyList())
            main.post {
                val active = current ?: return@post
                if (!visible || active.cid != cid || engine != null) return@post
                startEngine(active, fetched + ice())
            }
        }
    }

    private fun startEngine(c: CallView, servers: List<IceServerSpec>) {
        try {
            val media = RtcEngine(ctx, c.video, servers, this, captureAudio)
            engine = media
            media.start(micOn = !c.muted, cameraOn = c.camera, speakerOn = c.speaker)
            current = c.copy(preview = media.preview)
            if (c.group) {
                remote = ""
                signal(if (joining) "join" else "ring")
            } else connect("direct", c.title, offer)
        } catch (_: Exception) {
            mediaError()
        }
    }

    fun hangup() {
        end(if (current?.waiting == true) "declined" else "hangup", true)
    }

    private fun end(reason: String, notify: Boolean) {
        val c = current ?: return
        current = null
        main.removeCallbacksAndMessages(null)
        if (notify && (!c.waiting || c.incoming && !c.group)) {
            val p = obj("k" to if (c.group) "leave" else "end", "cid" to c.cid)
            if (!c.group) p.put("r", reason)
            send(c.chat, p)
        }
        peers.clear()
        offer = ""
        remote = ""
        self = ""
        connectedAt = 0
        engine?.close()
        engine = null
    }

    private fun signal(kind: String, key: String = "", sdp: String = "") {
        val c = current ?: return
        if (c.waiting) return
        val p = obj("k" to kind, "cid" to c.cid, "video" to c.video)
        if (c.group && key.isNotEmpty()) p.put("to", key)
        if (sdp.isNotEmpty()) p.put("sdp", sdp)
        send(c.chat, p)
    }

    private fun redraw() {
        val c = current ?: return
        val elapsed = (clock() - connectedAt) / 1000
        val line =
            when {
                connectedAt != 0L ->
                    UiText.Raw(
                        (elapsed / 60).toString() +
                            ":" +
                            (elapsed % 60).toString().padStart(2, '0')
                    )
                c.group && peers.isEmpty() -> UiText.Resource(R.string.call_status_waiting_peers)
                else -> c.status
            }
        current = c.copy(status = line, peers = peers.values.map { it.view })
    }

    private fun tick() {
        val c = current ?: return
        val t = clock()
        if (connectedAt == 0L && t - started >= 45000) {
            end("noAnswer", !c.waiting)
            if (!c.waiting) notice(UiText.Resource(R.string.call_notice_no_answer))
            return
        }
        if (c.group && !c.waiting && t - lastHere >= 40000) {
            lastHere = t
            signal("here")
        }
        if (connectedAt != 0L) redraw()
        main.postDelayed(::tick, 1000)
    }

    private fun connect(key: String, label: String, sdp: String, remoteTs: Long = 0L) {
        if (key !in peers && peers.size >= 7) return
        peers[key] = Peer(CallParty(key, label), sdp.isEmpty(), remoteTs = remoteTs)
        runCatching { checkNotNull(engine).connect(key, sdp) }.onFailure { failed(key) }
        redraw()
    }

    private fun drop(key: String) {
        if (peers.remove(key) == null) return
        engine?.drop(key)
        if (connectedAt != 0L && peers.isEmpty()) end("hangup", true) else redraw()
    }

    override fun description(key: String, sdp: String) {
        val peer = peers[key] ?: return
        val c = current ?: return
        if (!c.group && peer.offered)
            current = c.copy(status = UiText.Resource(R.string.call_status_ringing))
        signal(if (peer.offered) "offer" else "answer", key, sdp)
    }

    override fun connected(key: String) {
        val peer = peers[key] ?: return
        peer.view = peer.view.copy(connected = true)
        if (connectedAt == 0L) connectedAt = clock()
        redraw()
    }

    override fun remoteVideo(key: String, feed: VideoFeed) {
        val peer = peers[key] ?: return
        peer.view = peer.view.copy(video = feed)
        redraw()
    }

    override fun failed(key: String) {
        if (current?.group == true) drop(key)
        else {
            end("failed", true)
            notice(UiText.Resource(R.string.call_notice_failed))
        }
    }

    override fun mediaError() {
        end("media", true)
        notice(UiText.Resource(R.string.call_notice_media_error))
    }

    fun mute() {
        val c = current ?: return
        engine?.microphone(c.muted)
        current = c.copy(muted = !c.muted)
    }

    fun camera() {
        val c = current ?: return
        runCatching {
            engine?.camera(!c.camera)
            current = c.copy(camera = !c.camera)
        }
            .onFailure { mediaError() }
    }

    fun speaker() {
        val c = current ?: return
        engine?.speaker(!c.speaker)
        current = c.copy(speaker = !c.speaker)
    }

    // MLS removes future message access. Tear down existing media too.
    fun refresh(chats: List<ChatView>) {
        live.keys.toList().forEach { key ->
            val room = chats.find { it.id == key && it.callable }
            val seen = live[key]?.seen ?: return@forEach
            seen.entries.removeAll {
                room == null || it.key !in room.leaves || clock() - it.value > 90000
            }
            if (seen.isEmpty()) live.remove(key)
        }
        val c = current ?: return
        val room = chats.find { it.id == c.chat && it.callable }
        if (room == null || room.leaf != self || remote.isNotEmpty() && remote !in room.leaves) {
            end("closed", false)
            return
        }
        if (c.group) peers.keys.filter { it !in room.leaves }.forEach(::drop)
    }

    fun incoming(c: ChatView, msg: Obj) {
        if (!visible || !c.callable || c.id != msg.s("chat")) return
        val key = msg.s("peer")
        val label = msg.s("name")
        val p = msg.o("data")
        val kind = p.s("k")
        val cid = p.s("cid")
        val sdp = p.s("sdp")
        val ts = p.optLong("ts")
        val mine = msg.optBoolean("mine")
        val video = p.optBoolean("video")
        if (!cid.isHex(16) || key !in c.leaves || key == c.leaf || now() - ts !in -30000..90000)
            return
        if (kind in setOf("offer", "answer") && !RtcEngine.valid(sdp, video)) return
        if (c.group && !mine)
            when (kind) {
                "join",
                "ring",
                "here" -> {
                    if (live[c.id]?.cid != cid) live[c.id] = Group(cid, video)
                    live[c.id]?.seen?.put(key, clock())
                }
                "leave" -> if (live[c.id]?.cid == cid) live[c.id]?.seen?.remove(key)
            }
        val active = current
        if (kind == (if (c.group) "ring" else "offer")) {
            if (mine || now() - ts > 60000) return
            if (active != null) {
                if (!c.group && (active.cid != cid || active.chat != c.id))
                    send(c.id, obj("k" to "end", "cid" to cid, "r" to "busy"))
                return
            }
            remote = key
            offer = sdp
            prepare(c, cid, video, label, true, true)
            return
        }
        if (active == null || active.chat != c.id || cid != active.cid || c.group != active.group)
            return
        if (mine) {
            if (active.waiting && active.incoming && kind in setOf("answer", "end", "join"))
                end("elsewhere", false)
            return
        }
        when {
            kind == "end" && !c.group -> {
                end("hangup", false)
                if (p.s("r") == "busy") notice(UiText.Resource(R.string.call_notice_busy))
                if (p.s("r") == "declined") notice(UiText.Resource(R.string.call_notice_declined))
            }
            kind == "leave" && c.group -> {
                if (active.waiting && live[c.id]?.seen.isNullOrEmpty()) end("cancelled", false)
                else drop(key)
            }
            active.waiting || engine == null || video != active.video -> return
            kind == "join" && c.group -> {
                if ((peers[key]?.remoteTs ?: 0L) < ts) connect(key, label, "", ts)
            }
            kind == "offer" && c.group && p.s("to") == self -> {
                val peer = peers[key]
                if (peer != null && peer.offered && !peer.answered && self < key) return
                connect(key, label, sdp, ts)
            }
            kind == "answer" && (!c.group || p.s("to") == self) -> {
                val target = if (c.group) key else "direct"
                val peer = peers[target] ?: return
                if (!peer.offered || peer.answered) return
                peer.answered = true
                if (!c.group) remote = key
                if (connectedAt == 0L)
                    current = active.copy(status = UiText.Resource(R.string.call_status_connecting))
                runCatching { engine?.answer(target, sdp) }.onFailure { failed(target) }
            }
        }
    }
}
