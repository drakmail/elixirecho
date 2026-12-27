package org.echolinux.android

import android.Manifest
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow

@Composable
internal fun NotifyChoice(c: ChatView, push: PushView, vm: EchoModel) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                c.displayTitle(),
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val state =
                when (push.chats[c.id]) {
                    PushState.READY -> R.string.push_chat_ready
                    PushState.WAITING -> R.string.push_chat_waiting
                    PushState.SILENT -> R.string.push_chat_silent
                    null -> null
                }
            if (state != null) Note(stringResource(state))
        }
        Switch(checked = c.notify, onCheckedChange = { vm.notifyChat(c.id, it) })
    }
}

@Composable
internal fun PushSettings(s: Screen, vm: EchoModel, back: () -> Unit) {
    val push = s.push
    var catalog by remember { mutableStateOf("") }
    var scan by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    val camera =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            scan = it
            if (!it)
                Toast.makeText(ctx, R.string.push_paste_catalog_manually, Toast.LENGTH_SHORT).show()
        }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (it) vm.enablePush(catalog)
            else
                Toast.makeText(ctx, R.string.push_allow_in_android_settings, Toast.LENGTH_LONG)
                    .show()
        }
    Form(stringResource(R.string.notifications), back) {
        Title(stringResource(R.string.notification_updates_text))
        Note(stringResource(R.string.push_preview_note))
        Note(stringResource(R.string.push_privacy_note))
        if (push.enabled) {
            HorizontalDivider()
            Note(stringResource(R.string.push_operators_summary, push.watcher, push.gateway))
            Text(
                stringResource(
                    when (push.status) {
                        "ready" ->
                            when {
                                // Echo never changes the servers of the user, only they can.
                                push.silent > 0 && push.silent == push.chats.size && !push.ours ->
                                    R.string.push_status_silent_catalog
                                push.silent > 0 -> R.string.push_status_silent
                                push.waiting > 0 && s.protection ->
                                    R.string.push_status_confirming_locked
                                push.waiting > 0 -> R.string.push_status_confirming
                                push.pending > 0 -> R.string.push_status_syncing
                                else -> R.string.push_status_connected
                            }
                        "pending" -> R.string.push_status_pending
                        "error" -> R.string.push_status_error
                        else -> R.string.push_status_manual
                    }
                ),
                fontWeight = FontWeight.SemiBold,
            )
            val chats = s.chats.filter { it.ready && !it.closed }
            if (chats.isEmpty()) Note(stringResource(R.string.push_no_chats_note))
            else {
                Note(stringResource(R.string.push_select_chats_note))
                chats.forEach { NotifyChoice(it, push, vm) }
            }
            TextButton(onClick = vm::disablePush) {
                Text(stringResource(R.string.push_disable), color = colors.error)
            }
            HorizontalDivider()
        }
        if (push.expecting) {
            HorizontalDivider()
            Text(
                stringResource(
                    when (push.list) {
                        ListState.FAILED -> R.string.push_list_failed
                        ListState.EMPTY -> R.string.push_list_empty
                        ListState.READY -> R.string.push_allow_in_android_settings
                        else -> R.string.push_list_loading
                    }
                ),
                fontWeight = FontWeight.SemiBold,
            )
            if (push.list == ListState.LOADING) LinearProgressIndicator(Modifier.fillMaxWidth())
            TextButton(onClick = vm::disablePush) {
                Text(stringResource(R.string.push_disable), color = colors.error)
            }
            HorizontalDivider()
        }
        if (!push.available) Note(stringResource(R.string.push_no_bundled_note))
        if (scan) {
            QrScanner(
                {
                    scan = false
                    catalog = it
                },
                { scan = false },
            )
            TextButton(onClick = { scan = false }) { Text(stringResource(R.string.close_camera)) }
        } else
            Option(Icons.Default.QrCodeScanner, stringResource(R.string.push_scan_catalog)) {
                camera.launch(Manifest.permission.CAMERA)
            }
        Entry(catalog, stringResource(R.string.push_catalog_label), { catalog = it.take(65536) }, false)
        // Echo's own servers may have one owner. Only a catalog of the user can promise more.
        val ours = catalog.isBlank() && if (push.enabled) push.ours else push.available
        Note(stringResource(if (ours) R.string.push_echo_list_note else R.string.push_operators_note))
        Primary(
            stringResource(
                if (push.enabled || push.expecting) R.string.push_refresh_connection
                else R.string.push_enable_google
            ),
            push.available || catalog.isNotBlank() || push.enabled,
        ) {
            if (Build.VERSION.SDK_INT >= 33)
                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            else vm.enablePush(catalog)
        }
    }
}
