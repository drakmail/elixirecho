package org.echolinux.pushlab

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

internal const val INSTANCE = "test"
private const val CHANNEL = "web-push"
internal val Context.state get() = getSharedPreferences("lab", Context.MODE_PRIVATE)
internal val Context.notifications get() = getSystemService(NotificationManager::class.java)!!

internal fun Context.createChannel() {
    notifications.createNotificationChannel(
        NotificationChannel(CHANNEL, "Web Push", NotificationManager.IMPORTANCE_HIGH)
    )
}

internal fun Context.canNotify() =
    notifications.areNotificationsEnabled() &&
        notifications.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

internal fun Context.registrationError(reason: String) {
    state.edit().remove("started").remove("endpoint").putString("error", reason).apply()
}

class LabService : PushService() {
    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        if (instance != INSTANCE) return
        val keys = endpoint.pubKeySet
        if (keys == null || runCatching { WebPush(endpoint.url, keys.pubKey, keys.auth) }.isFailure) {
            registrationError("FCM не вернул корректную подписку. Повторите подключение.")
            return
        }
        state.edit().remove("started").remove("error").putString("endpoint", endpoint.url).apply()
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        registrationError(when (reason) {
            FailedReason.ACTION_REQUIRED -> "Установите или включите сервисы Google Play."
            FailedReason.NETWORK -> "Нет подключения к сети. Проверьте интернет."
            FailedReason.VAPID_REQUIRED -> "Ошибка ключа VAPID. Повторите подключение."
            FailedReason.INTERNAL_ERROR -> "Ошибка регистрации FCM. Проверьте сеть и сервисы Google Play."
        })
    }

    override fun onUnregistered(instance: String) = registrationError("Подписка отключена.")

    override fun onMessage(message: PushMessage, instance: String) {
        if (instance != INSTANCE) return
        val text = if (message.decrypted) {
            runCatching { message.content.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
        } else null
        if (text.isNullOrBlank()) {
            state.edit().putString("delivery", "Ошибка расшифровки или пустой текст. Обновите команду.").apply()
            return
        }
        createChannel()
        if (!canNotify() || (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)) {
            state.edit().putString("delivery", "Сообщение получено, но уведомления отключены.").apply()
            return
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(0xff155bcd.toInt())
            .setContentTitle("Web Push")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        val count = state.getInt("count", 0) + 1
        notifications.notify(count, notification)
        state.edit().putInt("count", count).remove("delivery").apply()
    }
}
