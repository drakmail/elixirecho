package org.echolinux.android

import android.Manifest
import android.media.AudioManager
import android.media.RingtoneManager
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

@Composable
internal fun CallScreen(c: CallView, controller: CallController) =
    key(c.cid) {
        val ctx = LocalContext.current
        val permission =
            rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) { result ->
                if (
                    result[Manifest.permission.RECORD_AUDIO] == true &&
                        (!c.video || result[Manifest.permission.CAMERA] == true)
                )
                    controller.accept(c.cid)
                else
                    Toast.makeText(
                            ctx,
                            if (c.video) R.string.call_need_mic_and_camera
                            else R.string.call_need_mic,
                            Toast.LENGTH_SHORT,
                        )
                        .show()
            }
        DisposableEffect(c.incoming && c.waiting) {
            val ring =
                if (
                    c.incoming &&
                        c.waiting &&
                        ctx.getSystemService(AudioManager::class.java).ringerMode ==
                            AudioManager.RINGER_MODE_NORMAL
                )
                    runCatching {
                        RingtoneManager.getRingtone(
                                ctx,
                                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                            )
                            ?.apply { play() }
                    }
                        .getOrNull()
                else null
            onDispose { ring?.stop() }
        }
        Dialog(
            onDismissRequest = controller::hangup,
            properties =
                DialogProperties(
                    dismissOnClickOutside = false,
                    usePlatformDefaultWidth = false,
                    securePolicy = SecureFlagPolicy.SecureOn,
                ),
        ) {
            val window = (LocalView.current.parent as? DialogWindowProvider)?.window
            DisposableEffect(window) {
                window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            }
            Surface(Modifier.fillMaxSize(), color = colors.background) {
                Column(
                    Modifier.fillMaxSize()
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .padding(18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    val kind = stringResource(if (c.video) R.string.video_call else R.string.audio_call)
                    val callTitle = c.title.ifBlank { stringResource(R.string.new_chat) }
                    Text(
                        if (c.waiting && c.incoming) stringResource(R.string.call_incoming)
                        else kind,
                        color = colors.primary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        callTitle,
                        fontWeight = FontWeight.Bold,
                        fontSize = 27.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                    if (c.waiting) {
                        if (c.incoming)
                            Note(
                                if (c.group)
                                    stringResource(
                                        R.string.call_incoming_group_detail,
                                        kind,
                                        c.caller,
                                    )
                                else kind
                            )
                        Column(
                            Modifier.weight(1f)
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Spacer(Modifier.height(16.dp))
                            Avatar(callTitle, c.chat, c.group, 106)
                            Spacer(Modifier.height(28.dp))
                            Surface(color = colors.surface, shape = RoundedCornerShape(22.dp)) {
                                Column(
                                    Modifier.padding(19.dp),
                                    verticalArrangement = Arrangement.spacedBy(9.dp),
                                ) {
                                    Icon(Icons.Default.Public, null, tint = colors.primary)
                                    Title(
                                        stringResource(
                                            if (c.tor) R.string.call_outside_tor_title
                                            else R.string.call_direct_title
                                        )
                                    )
                                    Text(
                                        stringResource(
                                            if (c.tor) R.string.call_direct_notice_tor
                                            else R.string.call_direct_notice
                                        ),
                                        lineHeight = 22.sp,
                                    )
                                    Note(stringResource(R.string.call_background_note))
                                }
                            }
                            Spacer(Modifier.height(22.dp))
                        }
                        Primary(
                            stringResource(
                                if (c.incoming) R.string.call_answer_directly
                                else R.string.call_dial_directly
                            ),
                            icon = if (c.video) Icons.Default.Videocam else Icons.Default.Call,
                        ) {
                            permission.launch(
                                if (c.video)
                                    arrayOf(
                                        Manifest.permission.RECORD_AUDIO,
                                        Manifest.permission.CAMERA,
                                    )
                                else arrayOf(Manifest.permission.RECORD_AUDIO)
                            )
                        }
                        TextButton(
                            onClick = controller::hangup,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                        ) {
                            Text(
                                stringResource(if (c.incoming) R.string.decline else R.string.cancel),
                                color = colors.error,
                            )
                        }
                    } else {
                        Note(c.status.asString())
                        Column(
                            Modifier.weight(1f).fillMaxWidth().padding(vertical = 10.dp),
                            verticalArrangement =
                                Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            if (!c.video && !c.group) Avatar(callTitle, c.chat, c.group, 116)
                            else {
                                val all =
                                    c.peers +
                                        CallParty(
                                            c.chat,
                                            stringResource(R.string.you),
                                            true,
                                            if (c.camera) c.preview else null,
                                        )
                                all.chunked(if (all.size > 2) 2 else 1).forEach { row ->
                                    Row(
                                        Modifier.weight(1f),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        for (p in row) key(p.key) {
                                            Box(
                                                Modifier.weight(1f)
                                                    .fillMaxHeight()
                                                    .background(
                                                        colors.surface,
                                                        RoundedCornerShape(16.dp),
                                                    ),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                val feed = p.video
                                                if (feed != null)
                                                    key(feed) { VideoTile(feed, p.key == c.chat) }
                                                else Avatar(p.name, p.key, false, 56)
                                                Text(
                                                    p.name,
                                                    Modifier.align(Alignment.BottomStart)
                                                        .padding(6.dp)
                                                        .background(
                                                            Color(0x99000000),
                                                            RoundedCornerShape(10.dp),
                                                        )
                                                        .padding(6.dp),
                                                    color = Color.White,
                                                    fontSize = 13.sp,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CallButton(
                                if (c.muted) Icons.Default.MicOff else Icons.Default.Mic,
                                stringResource(
                                    if (c.muted) R.string.call_unmute_mic
                                    else R.string.call_mute_mic
                                ),
                                c.muted,
                                controller::mute,
                            )
                            if (c.video)
                                CallButton(
                                    if (c.camera) Icons.Default.Videocam
                                    else Icons.Default.VideocamOff,
                                    stringResource(
                                        if (c.camera) R.string.call_camera_off
                                        else R.string.call_camera_on
                                    ),
                                    !c.camera,
                                    controller::camera,
                                )
                            CallButton(
                                if (c.speaker) Icons.AutoMirrored.Filled.VolumeUp
                                else Icons.Default.Hearing,
                                stringResource(R.string.call_speaker),
                                c.speaker,
                                controller::speaker,
                            )
                            FilledIconButton(
                                onClick = controller::hangup,
                                modifier = Modifier.size(60.dp),
                                colors =
                                    IconButtonDefaults.filledIconButtonColors(
                                        containerColor = Color(0xffc73541)
                                    ),
                            ) {
                                Icon(
                                    Icons.Default.CallEnd,
                                    stringResource(R.string.call_hangup),
                                    tint = Color.White,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

@Composable
private fun CallButton(icon: ImageVector, name: String, active: Boolean, click: () -> Unit) {
    FilledTonalIconButton(
        onClick = click,
        modifier = Modifier.size(52.dp),
        colors =
            IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = if (active) colors.primary else colors.surface,
                contentColor = if (active) colors.onPrimary else colors.onSurface,
            ),
    ) {
        Icon(icon, name)
    }
}

@Composable
private fun VideoTile(feed: VideoFeed, mirror: Boolean) {
    AndroidView(
        factory = { ctx ->
            SurfaceViewRenderer(ctx).apply {
                init(feed.context, null)
                setMirror(mirror)
                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                feed.attach(this)
            }
        },
        modifier = Modifier.fillMaxSize(),
        onRelease = { view ->
            feed.detach(view)
            view.release()
        },
    )
}
