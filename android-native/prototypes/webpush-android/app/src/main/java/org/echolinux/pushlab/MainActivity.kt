package org.echolinux.pushlab

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.keys.DefaultKeyManager
import java.util.concurrent.Executors

class MainActivity : Activity(), SharedPreferences.OnSharedPreferenceChangeListener {
    private lateinit var action: Button
    private lateinit var save: Button
    private lateinit var retry: Button
    private lateinit var editable: CheckBox
    private lateinit var message: EditText
    private val timeout = Runnable { render() }
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        createChannel()
        setContentView(R.layout.main)
        findViewById<View>(R.id.screen).setOnApplyWindowInsetsListener { v, insets ->
            @Suppress("DEPRECATION")
            v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            insets
        }
        action = findViewById(R.id.main_action)
        retry = findViewById(R.id.retry)
        save = findViewById(R.id.save)
        message = findViewById(R.id.message)
        editable = findViewById(R.id.editable)
        editable.setOnCheckedChangeListener { _, _ -> render() }
        retry.setOnClickListener { register() }
        save.setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "text/plain"
                putExtra(Intent.EXTRA_TITLE, "echo-push.txt")
            }, 2)
        }
    }

    override fun onResume() {
        super.onResume()
        state.registerOnSharedPreferenceChangeListener(this)
        render()
    }

    override fun onPause() {
        action.removeCallbacks(timeout)
        state.unregisterOnSharedPreferenceChangeListener(this)
        super.onPause()
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) = render()

    private fun render() {
        val age = System.currentTimeMillis() - state.getLong("started", 0L)
        val waiting = age in 0L..<30_000L
        action.removeCallbacks(timeout)
        if (waiting) action.postDelayed(timeout, 30_001L - age)
        val error = state.getString("error", null) ?: if (!waiting && state.contains("started")) {
            "Сервисы Google Play не ответили за 30 секунд. Проверьте интернет."
        } else null
        val denied = state.getBoolean("asked", false) && !canNotify()
        val ready = state.contains("endpoint") && !denied
        val status = findViewById<TextView>(R.id.status)
        status.text = when {
            denied -> "Уведомления отключены"
            waiting -> "Регистрация в FCM…"
            error != null -> "Не удалось подключиться"
            ready -> "FCM подключён  ·  Получено ${state.getInt("count", 0)}"
            else -> "Проверка Web Push"
        }
        status.setTextColor(when {
            denied || error != null -> 0xffa33b15.toInt()
            ready -> 0xff087555.toInt()
            else -> 0xff155bcd.toInt()
        })
        findViewById<TextView>(R.id.detail).text = when {
            denied -> "Включите уведомления приложения и канала Web Push в настройках Android."
            error != null -> error
            ready -> getString(if (editable.isChecked) R.string.desktop else R.string.standard)
            else -> getString(R.string.intro)
        }
        findViewById<View>(R.id.editor).visibility = if (ready) View.VISIBLE else View.GONE
        message.visibility = if (editable.isChecked) View.GONE else View.VISIBLE
        findViewById<View>(R.id.label).visibility = message.visibility
        save.visibility = if (ready) View.VISIBLE else View.GONE
        retry.visibility = save.visibility
        action.setText(when {
            waiting -> R.string.waiting
            denied -> R.string.permission
            ready -> R.string.copy
            else -> R.string.connect
        })
        action.isEnabled = !waiting && !busy
        action.alpha = if (action.isEnabled) 1f else 0.6f
        save.isEnabled = !busy
        retry.isEnabled = !busy
        findViewById<TextView>(R.id.hint).text = state.getString("delivery", null)
            ?: getString(if (ready) R.string.secret else R.string.privacy)
        action.setOnClickListener {
            when {
                denied -> startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                ready -> generate(null)
                Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED ->
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
                !canNotify() -> state.edit().putBoolean("asked", true).apply()
                else -> register()
            }
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code != 1) return
        state.edit().putBoolean("asked", true).apply()
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) register()
    }

    private fun register() {
        state.edit().remove("endpoint").remove("error").remove("delivery")
            .putBoolean("asked", true).putLong("started", System.currentTimeMillis()).apply()
        val ctx = applicationContext
        worker.execute {
            try {
                val key = SigningKey.get().publicVapid()
                // Force the embedded distributor even when ntfy or another provider is installed.
                UnifiedPush.saveDistributor(ctx, ctx.packageName)
                UnifiedPush.register(ctx, instance = INSTANCE, vapid = key)
            } catch (e: Exception) {
                ctx.registrationError("Ошибка подключения (${e.javaClass.simpleName}). Попробуйте ещё раз.")
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 2 && resultCode == RESULT_OK) data?.data?.let { generate(it) }
    }

    private fun generate(destination: android.net.Uri?) {
        val endpoint = state.getString("endpoint", null) ?: return
        val text = message.text.toString()
        val dynamic = editable.isChecked
        if (!dynamic && (text.isBlank() || text.toByteArray().size > 3993)) {
            message.error = "Введите от 1 до 3993 байт текста в UTF-8"
            return
        }
        busy = true
        render()
        worker.execute {
            val result = runCatching {
                val keys = checkNotNull(DefaultKeyManager(applicationContext).getPublicKeySet(INSTANCE))
                val command = WebPush(endpoint, keys.pubKey, keys.auth)
                    .command(SigningKey.get(), System.currentTimeMillis() / 1000, text, dynamic)
                if (destination != null) {
                    checkNotNull(contentResolver.openOutputStream(destination, "wt")).bufferedWriter().use {
                        it.write(command + "\n")
                    }
                }
                command
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                busy = false
                render()
                result.onSuccess {
                    if (destination == null) {
                        val clip = ClipData.newPlainText("Echo Web Push", it)
                        clip.description.extras = PersistableBundle().apply {
                            putBoolean("android.content.extra.IS_SENSITIVE", true)
                        }
                        getSystemService(ClipboardManager::class.java)!!.setPrimaryClip(clip)
                        if (Build.VERSION.SDK_INT < 33) toast("Команда скопирована")
                    } else toast("Команда сохранена")
                }.onFailure { toast("Ошибка (${it.javaClass.simpleName}). Попробуйте ещё раз.") }
            }
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    companion object {
        private val worker = Executors.newSingleThreadExecutor()
    }
}
