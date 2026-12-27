package org.echolinux.android

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class LiveLocationState(
    val waiting: Boolean = false,
    val lat: Double? = null,
    val lon: Double? = null,
    val acc: Double? = null,
    val chatId: String = "",
    val uid: String = "",
    val until: Long = 0L,
) {
    val sharing: Boolean
        get() = chatId.isNotEmpty() && uid.isNotEmpty()

    val detected: Boolean
        get() = lat != null && lon != null && !sharing
}

/**
 * Foreground-only device location acquisition and live sharing
 * (linux-native/src/application/location.cpp).
 */
internal class LocationTracker(
    private val context: Context,
    private val onUpdate: (chatId: String, uid: String, lat: Double, lon: Double, acc: Double?) -> Unit,
    private val onStop: (chatId: String, uid: String) -> Unit,
    private val onUnavailable: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(LiveLocationState())
    val state = _state.asStateFlow()

    private var manager: LocationManager? = null
    private var providers = emptyList<String>()
    private var lastSent = 0L
    private var lastPoint: Obj? = null
    private var pendingChat = ""
    private var pendingUntil = 0L

    private val timeout = Runnable {
        val current = _state.value
        if (current.waiting) {
            clear()
            onUnavailable()
        } else if (current.sharing) {
            clear()
        }
    }

    private val listener =
        object : LocationListener {
            override fun onLocationChanged(location: Location) {
                received(location.latitude, location.longitude, if (location.hasAccuracy()) location.accuracy.toDouble() else null)
            }

            override fun onProviderDisabled(provider: String) {
                val mgr = manager ?: return
                val anyEnabled = providers.any { enabled(mgr, it) }
                if (!anyEnabled && (_state.value.waiting || _state.value.sharing)) {
                    stop()
                    onUnavailable()
                }
            }
        }

    private fun enabled(mgr: LocationManager, provider: String) =
        runCatching { mgr.isProviderEnabled(provider) }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    private fun startUpdates(): Boolean {
        val mgr = manager ?: return false
        var started = false
        for (provider in providers) {
            if (!enabled(mgr, provider)) continue
            runCatching {
                mgr.requestLocationUpdates(provider, 5_000L, 5f, listener, Looper.getMainLooper())
                started = true
            }
        }
        return started
    }

    private fun stopUpdates() {
        main.removeCallbacks(timeout)
        runCatching { manager?.removeUpdates(listener) }
    }

    fun clear() {
        stopUpdates()
        pendingChat = ""
        pendingUntil = 0L
        lastSent = 0L
        lastPoint = null
        _state.value = LiveLocationState()
    }

    /**
     * The network provider sends nearby Wi-Fi and cell identifiers to the location service of the
     * phone outside Tor, so a Tor chat uses GPS only.
     */
    @SuppressLint("MissingPermission")
    fun locate(tor: Boolean) {
        val current = _state.value
        if (current.sharing || pendingChat.isNotEmpty() || current.waiting) return
        val mgr = context.getSystemService(LocationManager::class.java)
        if (mgr == null) {
            onUnavailable()
            return
        }
        manager = mgr
        providers =
            if (tor) listOf(LocationManager.GPS_PROVIDER)
            else listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        _state.value = LiveLocationState(waiting = true)
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, 30_000L)
        if (!startUpdates()) {
            clear()
            onUnavailable()
            return
        }
        val fresh =
            providers
                .mapNotNull { runCatching { mgr.getLastKnownLocation(it) }.getOrNull() }
                .filter { now() - it.time in 0L..60_000L }
                .maxByOrNull { it.time }
        if (fresh != null) {
            received(
                fresh.latitude,
                fresh.longitude,
                if (fresh.hasAccuracy()) fresh.accuracy.toDouble() else null,
            )
        }
    }

    private fun received(lat: Double, lon: Double, acc: Double?) {
        val raw = obj("lat" to lat, "lon" to lon)
        if (acc != null) raw.put("acc", acc)
        val point = Content.position(raw) ?: return
        val time = now()
        val current = _state.value
        if (current.sharing) {
            if (time >= current.until) {
                clear()
                return
            }
            if (time - lastSent < 20_000L || point.toString() == lastPoint?.toString()) return
            lastSent = time
            lastPoint = point
            _state.value =
                current.copy(
                    lat = point.getDouble("lat"),
                    lon = point.getDouble("lon"),
                    acc = if (point.has("acc")) point.getDouble("acc") else null,
                )
            onUpdate(
                current.chatId,
                current.uid,
                point.getDouble("lat"),
                point.getDouble("lon"),
                if (point.has("acc")) point.getDouble("acc") else null,
            )
        } else if (current.waiting) {
            // The point waits for the user's decision. Live sharing starts the updates again.
            stopUpdates()
            lastPoint = point
            _state.value =
                LiveLocationState(
                    waiting = false,
                    lat = point.getDouble("lat"),
                    lon = point.getDouble("lon"),
                    acc = if (point.has("acc")) point.getDouble("acc") else null,
                )
        }
    }

    fun prepareSend(chatId: String, seconds: Int): Triple<Double, Double, Double?>? {
        val current = _state.value
        if (
            current.waiting ||
                current.sharing ||
                pendingChat.isNotEmpty() ||
                current.lat == null ||
                current.lon == null ||
                seconds !in 0..(8 * 3600)
        )
            return null
        pendingChat = chatId
        lastSent = now()
        pendingUntil = if (seconds > 0) lastSent + seconds * 1000L else 0L
        return Triple(current.lat, current.lon, current.acc)
    }

    fun sent(uid: String?) {
        if (pendingChat.isEmpty()) return
        val chatId = pendingChat
        val until = pendingUntil
        pendingChat = ""
        pendingUntil = 0L
        val remaining = until - now()
        if (uid.isNullOrEmpty() || until <= 0L || remaining <= 0L) {
            clear()
            return
        }
        val current = _state.value
        _state.value = current.copy(chatId = chatId, uid = uid, until = until)
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, remaining)
        if (!startUpdates()) {
            stop()
            onUnavailable()
        }
    }

    fun cancel() {
        val current = _state.value
        if (!current.sharing && pendingChat.isEmpty()) clear()
    }

    fun stop() {
        val current = _state.value
        val chatId = current.chatId
        val uid = current.uid
        clear()
        if (chatId.isNotEmpty() && uid.isNotEmpty()) onStop(chatId, uid)
    }

    fun refresh(chats: List<ChatView>) {
        val current = _state.value
        if (!current.sharing) return
        val chat = chats.firstOrNull { it.id == current.chatId }
        if (chat == null || !chat.active || chat.blocked || !chat.ready) {
            clear()
            return
        }
        val line = chat.messages.firstOrNull { it.uid == current.uid }
        val loc = line?.loc
        if (line == null || !line.mine || loc == null || loc.stopped || loc.until <= now()) {
            clear()
        }
    }
}
