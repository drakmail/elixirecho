package org.echolinux.android

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.content.edit
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

internal const val CHANNEL = "updates"
internal const val NOTICE_ID = 210
internal const val SIGNAL = "echo:v2"
private const val MAX_CODES = 64

/** What the running app knows. Google delivers signals to the same process. */
internal object Presence {
    @Volatile var visible = false

    /** Until this time, in milliseconds since the boot, a signal is only an echo of our own message. */
    @Volatile var coveredUntil = 0L

    val quiet
        get() = visible || SystemClock.elapsedRealtime() < coveredUntil

    fun open(ctx: Context) {
        visible = true
        // A notification that stays would make the next ones silent.
        ctx.getSystemService(NotificationManager::class.java).cancel(NOTICE_ID)
    }
}

/** The same text for every message. */
internal fun Context.showUpdates() {
    if (
        Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
    )
        return
    val manager = getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(
        NotificationChannel(
            CHANNEL,
            getString(R.string.notification_channel_updates),
            NotificationManager.IMPORTANCE_HIGH,
        )
    )
    if (!manager.areNotificationsEnabled()) return
    val open =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    manager.notify(
        NOTICE_ID,
        Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_brand))
            .setContentText(getString(R.string.notification_updates_text))
            .setColor(0xff284fe7.toInt())
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build(),
    )
}

internal class PushRegistrationGate(private val clock: () -> Long = { System.currentTimeMillis() }) {
    var unregistering: String? = null
        private set

    var unregisterAt: Long = 0L
        private set

    var pendingRegister: Pair<String, Int>? = null
        private set

    private var generation = 0L

    fun beginUnregister(old: String?) {
        pendingRegister = null
        if (old != null) {
            unregistering = old
            unregisterAt = clock()
        } else {
            unregistering = null
            unregisterAt = 0L
        }
    }

    /** Returns a timer generation token if registration should wait for unregister confirmation. */
    fun deferIfUnregistering(vapid: String, retries: Int): Long? {
        if (unregistering == null) return null
        if (clock() - unregisterAt >= 5000L) {
            unregistering = null
            unregisterAt = 0L
            pendingRegister = null
            return null
        }
        pendingRegister = vapid to retries
        return ++generation
    }

    /** Returns the deferred (vapid, retries) to launch immediately when [token] finishes unregistering. */
    fun onUnregistered(token: String): Pair<String, Int>? {
        if (token != unregistering) return null
        unregistering = null
        unregisterAt = 0L
        val next = pendingRegister
        pendingRegister = null
        return next
    }

    /** Returns the deferred (vapid, retries) if [expected] is still the latest pending registration. */
    fun onFallbackTimeout(expected: Long): Pair<String, Int>? {
        if (expected != generation) return null
        val next = pendingRegister ?: return null
        unregistering = null
        unregisterAt = 0L
        pendingRegister = null
        return next
    }
}

internal class Registration(private val ctx: Context) : PushConsent {
    private companion object {
        val lock = Any()
        val gate = PushRegistrationGate { now() }
        val codeFormat = Regex("[A-Za-z0-9_-]{30}")
    }

    private val prefs = ctx.getSharedPreferences("webpush", Context.MODE_PRIVATE)
    private val alias = "org.echolinux.push.key.v1"
    val instance: String?
        get() = synchronized(lock) { prefs.getString("instance", null) }

    val state: String
        get() = synchronized(lock) {
            val status = prefs.getString("status", "").orEmpty()
            if (status == "pending" && now() - prefs.getLong("attempt", 0L) > 60000) "error"
            else status
        }

    override fun matches(vapid: String): Boolean = synchronized(lock) {
        prefs.getString("instance", null) != null &&
            prefs.getString("key", null) == vapid.shaHex()
    }

    fun refresh(vapid: String) = synchronized(lock) {
        // A previous DB snapshot is not permission to re-register after
        // the user opted out. Only the settings action may create a token.
        val attempts = prefs.getInt("retries", 0)
        val elapsed = now() - prefs.getLong("attempt", 0L)
        if (!shouldRefreshPush(state, attempts, elapsed, matches(vapid))) return@synchronized
        if (!permitted) return@synchronized
        request(vapid, if (state == "error") (attempts + 1).coerceAtMost(3) else 0)
    }

    val version: Long
        get() = synchronized(lock) { prefs.getLong("version", 0L) }

    val allowed: Boolean
        get() = synchronized(lock) { prefs.getBoolean("allowed", false) }

    fun allow(enabled: Boolean) = synchronized(lock) {
        if (enabled == allowed) return@synchronized
        prefs.edit(commit = true) { putBoolean("allowed", enabled) }
        if (!enabled) ctx.getSystemService(NotificationManager::class.java).cancel(NOTICE_ID)
    }

    // Like the registration this is not in the profile, so an old copy can't turn them on again.
    override val expected: Boolean
        get() = synchronized(lock) { prefs.getBoolean("expected", false) }

    fun expect(on: Boolean) = synchronized(lock) {
        if (on != expected) prefs.edit(commit = true) { putBoolean("expected", on) }
    }

    override val permitted: Boolean
        get() = ctx.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    private fun cipher(iv: ByteArray? = null): Cipher {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(alias)) {
            require(iv == null)
            val spec =
                KeyGenParameterSpec.Builder(
                        alias,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            KeyGenerator.getInstance("AES", "AndroidKeyStore").apply { init(spec) }.generateKey()
        }
        val key = store.getKey(alias, null)
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            if (iv == null) init(Cipher.ENCRYPT_MODE, key)
            else init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        }
    }

    fun register(vapid: String) = synchronized(lock) { request(vapid, 0) }

    private fun launchRegister(token: String, vapid: String) {
        try {
            UnifiedPush.saveDistributor(ctx, ctx.packageName)
            UnifiedPush.register(ctx, instance = token, vapid = vapid)
        } catch (_: Exception) {
            failed(token)
        }
    }

    private fun completePending(expected: Long) = synchronized(lock) {
        val (vapid, _) = gate.onFallbackTimeout(expected) ?: return@synchronized
        val pendingToken = prefs.getString("instance", null) ?: return@synchronized
        if (prefs.getString("key", null) == vapid.shaHex()) launchRegister(pendingToken, vapid)
    }

    private fun request(vapid: String, retries: Int) {
        val fingerprint = vapid.shaHex()
        val oldInstance = prefs.getString("instance", null)
        val wasAllowed = prefs.getBoolean("allowed", false)
        val switching = oldInstance != null && prefs.getString("key", null) != fingerprint
        if (switching) unregister(expected)
        val token = prefs.getString("instance", null) ?: id()
        prefs.edit(commit = true) {
            putString("instance", token)
            putString("key", fingerprint)
            putString("status", "pending")
            putLong("attempt", now())
            putInt("retries", retries)
            if (switching && wasAllowed) putBoolean("allowed", true)
            remove("expected")
        }
        val gen = gate.deferIfUnregistering(vapid, retries)
        if (gen != null) {
            val appCtx = ctx.applicationContext
            Handler(Looper.getMainLooper()).postDelayed(
                { Registration(appCtx).completePending(gen) },
                3000L,
            )
            return
        }
        launchRegister(token, vapid)
    }

    fun failed(token: String, manual: Boolean = false) = synchronized(lock) {
        if (token == prefs.getString("instance", null))
            prefs.edit(commit = true) { putString("status", if (manual) "manual" else "error") }
    }

    fun unregistered(token: String) = synchronized(lock) {
        val deferred = gate.onUnregistered(token)
        if (deferred != null) {
            val (vapid, _) = deferred
            val pendingToken = prefs.getString("instance", null)
            if (pendingToken != null && prefs.getString("key", null) == vapid.shaHex()) {
                launchRegister(pendingToken, vapid)
            }
        }
        if (token == prefs.getString("instance", null)) {
            prefs.edit(commit = true) {
                remove("box")
                putLong("version", maxOf(now(), prefs.getLong("version", 0L) + 1))
                putString("status", "error")
            }
        }
    }

    // Confirmations can arrive while the vault is locked. Echo returns them to
    // the Watcher when it is open.
    val hasCodes: Boolean
        get() = synchronized(lock) { prefs.contains("codes") }

    fun addCode(token: String, code: String) = synchronized(lock) {
        if (token != prefs.getString("instance", null) || !code.matches(codeFormat))
            return@synchronized
        val codes = prefs.getString("codes", "").orEmpty().split(' ').filter { it.isNotEmpty() }
        prefs.edit(commit = true) {
            putString("codes", (codes - code + code).takeLast(MAX_CODES).joinToString(" "))
        }
    }

    fun takeCodes(): List<String> = synchronized(lock) {
        val codes = prefs.getString("codes", null) ?: return@synchronized emptyList()
        prefs.edit(commit = true) { remove("codes") }
        codes.split(' ')
    }

    /** Forgets everything. If Echo is only going to wait for other servers, it remembers that. */
    fun unregister(expect: Boolean = false) = synchronized(lock) {
        val old = prefs.getString("instance", null)
        gate.beginUnregister(old)
        prefs.edit(commit = true) {
            clear()
            if (expect) putBoolean("expected", true)
        }
        if (old != null) runCatching { UnifiedPush.unregister(ctx, old) }
        ctx.getSystemService(NotificationManager::class.java).cancel(NOTICE_ID)
    }

    fun save(token: String, value: Obj) = synchronized(lock) {
        if (token != prefs.getString("instance", null)) return@synchronized
        PushPlan.checkSubscription(value)
        val cipher = cipher()
        cipher.updateAAD(token.toByteArray())
        val box = (cipher.iv + cipher.doFinal(value.bytes())).b64()
        if (token == prefs.getString("instance", null))
            prefs.edit(commit = true) {
                putString("box", box)
                putLong("version", maxOf(now(), prefs.getLong("version", 0L) + 1))
                putString("status", "ready")
                putInt("retries", 0)
            }
    }

    fun subscription(vapid: String): Obj? = synchronized(lock) {
        if (prefs.getString("key", null) != vapid.shaHex()) return@synchronized null
        val raw = prefs.getString("box", null)?.un64() ?: return@synchronized null
        val cipher = cipher(raw.copyOf(12))
        cipher.updateAAD(checkNotNull(prefs.getString("instance", null)).toByteArray())
        return@synchronized Obj(cipher.doFinal(raw, 12, raw.size - 12).decodeToString())
    }
}

class Notifications : PushService() {
    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        val registration = Registration(this)
        try {
            val keys = requireNotNull(endpoint.pubKeySet)
            registration.save(
                instance,
                obj("endpoint" to endpoint.url, "p256dh" to keys.pubKey, "auth" to keys.auth),
            )
        } catch (_: Exception) {
            registration.failed(instance)
        }
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) =
        Registration(this)
            .failed(
                instance,
                manual =
                    reason == FailedReason.ACTION_REQUIRED || reason == FailedReason.VAPID_REQUIRED,
            )

    override fun onUnregistered(instance: String) = Registration(this).unregistered(instance)

    override fun onMessage(message: PushMessage, instance: String) {
        val reg = Registration(this)
        if (instance != reg.instance || !message.decrypted) return
        // The Gateway pads every message to the same size.
        val text = message.content.decodeToString().trimEnd(' ')
        if (text.startsWith("$SIGNAL:")) {
            reg.addCode(instance, text.substringAfterLast(':'))
            return
        }
        if (reg.allowed && text == SIGNAL && !Presence.quiet) showUpdates()
    }
}
