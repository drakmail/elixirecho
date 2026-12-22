package org.echolinux.android

import android.app.Activity
import android.app.KeyguardManager
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

internal enum class AuthAction {
    Open,
    Enable,
    Disable,
}

// The platform owns the prompt. No app password, PIN or biometric data
// passes through Compose, saved instance state or the account JSON.
@Suppress("DEPRECATION")
@Composable
private fun authentication(vm: EchoModel): (AuthAction) -> Unit {
    val ctx = LocalContext.current
    val resources = LocalResources.current
    val view = LocalView.current
    var pending by remember { mutableStateOf<AuthAction?>(null) }
    var cancel by remember { mutableStateOf<CancellationSignal?>(null) }
    val older =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val action = pending
            pending = null
            // API 26-29 may deliver the result during super.onStart(), before
            // the activity has notified our serial worker of the resume.
            if (it.resultCode == Activity.RESULT_OK && action != null)
                view.post { vm.authenticated(action) }
        }
    DisposableEffect(vm) {
        onDispose { cancel?.cancel() }
    }
    return prompt@{ action ->
        if (pending != null) return@prompt
        val lock = ctx.getSystemService(KeyguardManager::class.java)
        if (!lock.isDeviceSecure) {
            Toast.makeText(ctx, R.string.error_device_not_secure, Toast.LENGTH_LONG).show()
            return@prompt
        }
        val title =
            resources.getString(
                when (action) {
                    AuthAction.Open -> R.string.auth_title_open
                    AuthAction.Enable -> R.string.auth_title_enable
                    AuthAction.Disable -> R.string.auth_title_disable
                }
            )
        pending = action
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                val signal = CancellationSignal()
                cancel = signal
                BiometricPrompt.Builder(ctx)
                    .setTitle(title)
                    .setAllowedAuthenticators(
                        Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL
                    )
                    .build()
                    .authenticate(
                        signal,
                        ctx.mainExecutor,
                        object : BiometricPrompt.AuthenticationCallback() {
                            override fun onAuthenticationSucceeded(
                                result: BiometricPrompt.AuthenticationResult
                            ) {
                                if (!signal.isCanceled && pending == action) {
                                    pending = null
                                    vm.authenticated(action)
                                }
                            }

                            override fun onAuthenticationError(code: Int, message: CharSequence) {
                                if (cancel === signal) pending = null
                            }
                        },
                    )
            } else {
                older.launch(checkNotNull(lock.createConfirmDeviceCredentialIntent(title, null)))
            }
        } catch (_: Exception) {
            pending = null
            Toast.makeText(ctx, R.string.error_auth_prompt, Toast.LENGTH_LONG).show()
        }
    }
}

@Composable
internal fun UnlockScreen(vm: EchoModel, failed: Boolean) {
    val authenticate = authentication(vm)
    Surface(Modifier.fillMaxSize(), color = colors.background) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
            Column(
                Modifier.widthIn(max = 440.dp).padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                Icon(Icons.Default.Lock, null, Modifier.size(48.dp), colors.primary)
                Title(stringResource(R.string.unlock_title))
                if (failed) Note(stringResource(R.string.unlock_failed_note))
                Primary(stringResource(R.string.unlock)) { authenticate(AuthAction.Open) }
            }
        }
    }
}

@Composable
internal fun ProfileLock(vm: EchoModel, enabled: Boolean) {
    val authenticate = authentication(vm)
    var confirm by remember { mutableStateOf(false) }
    Option(
        Icons.Default.Lock,
        stringResource(R.string.app_lock),
        stringResource(
            if (enabled) R.string.app_lock_enabled_detail else R.string.app_lock_disabled_detail
        ),
    ) {
        confirm = true
    }
    if (enabled) Option(Icons.Default.LockClock, stringResource(R.string.lock_now)) { vm.lock() }
    if (confirm)
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = {
                Text(
                    stringResource(
                        if (enabled) R.string.app_lock_disable_title
                        else R.string.app_lock_enable_title
                    )
                )
            },
            text = {
                Text(
                    stringResource(
                        if (enabled) R.string.app_lock_disable_body
                        else R.string.app_lock_enable_body
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirm = false
                        authenticate(if (enabled) AuthAction.Disable else AuthAction.Enable)
                    }
                ) {
                    Text(stringResource(if (enabled) R.string.disable else R.string.enable))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
}
