package org.echolinux.android

import android.Manifest
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.util.Locale
import kotlinx.coroutines.delay

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Bubble(
    m: Line,
    group: Boolean,
    senderIsBot: Boolean,
    canInteract: Boolean,
    quote: Line?,
    playing: Boolean,
    open: () -> Unit,
    actions: () -> Unit,
    onVote: (List<Int>) -> Unit,
    onOpenPayment: () -> Unit,
    onOpenLocation: () -> Unit,
    onPressCard: (String) -> Unit,
) {
    val mine = m.mine
    val text = if (mine) Color.White else colors.onSurface
    val minor = if (mine) Color(0xffdce5ff) else colors.onSurfaceVariant
    val bubble = if (mine) Color(0xff264fde) else colors.surface
    Row(
        Modifier.fillMaxWidth()
            .padding(start = if (mine) 40.dp else 0.dp, end = if (mine) 0.dp else 40.dp),
        horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start,
    ) {
        Column(
            Modifier.clip(
                    RoundedCornerShape(
                        21.dp,
                        21.dp,
                        if (mine) 5.dp else 21.dp,
                        if (mine) 21.dp else 5.dp,
                    )
                )
                .background(bubble)
                .combinedClickable(onClick = open, onLongClick = actions)
                .padding(horizontal = 14.dp, vertical = 9.dp)
        ) {
            if (group && !mine)
                Text(
                    if (senderIsBot) "${m.sender} · ${stringResource(R.string.bot)}" else m.sender,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    color = colors.primary,
                )
            if (quote != null) {
                Text(
                    quote.previewText(),
                    Modifier.clip(RoundedCornerShape(8.dp))
                        .background(text.copy(alpha = .12f))
                        .padding(8.dp),
                    color = text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    fontSize = 14.sp,
                )
                Spacer(Modifier.height(4.dp))
            }
            if (m.file != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val (icon, labelRes) =
                        when {
                            playing -> Icons.Default.StopCircle to R.string.stop_recording_playback
                            m.file.voice -> Icons.Default.PlayCircle to R.string.play
                            m.file.mime.startsWith("image/") ->
                                Icons.Default.Image to R.string.view_photo
                            else -> Icons.Default.Download to R.string.save_file
                        }
                    Icon(icon, stringResource(labelRes), Modifier.size(36.dp), tint = text)
                    Spacer(Modifier.width(9.dp))
                    Column(Modifier.weight(1f, false)) {
                        Text(
                            if (m.file.voice) stringResource(R.string.voice_message)
                            else m.file.displayName(),
                            fontWeight = FontWeight.SemiBold,
                            color = text,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            if (m.file.voice)
                                stringResource(R.string.duration_seconds, m.file.seconds)
                            else
                                android.text.format.Formatter.formatShortFileSize(
                                    LocalContext.current,
                                    m.file.size.toLong(),
                                ),
                            color = minor,
                            fontSize = 12.sp,
                        )
                    }
                }
            }
            if (m.text.isNotBlank() || m.deleted)
                Text(
                    if (m.deleted) stringResource(R.string.message_deleted) else m.text,
                    color = if (m.deleted) minor else text,
                    fontSize = 16.sp,
                    lineHeight = 22.sp,
                    fontWeight = if (m.poll != null && !m.deleted) FontWeight.Bold else FontWeight.Normal,
                )
            if (m.poll != null && !m.deleted) {
                Spacer(Modifier.height(6.dp))
                PollBubble(
                    poll = m.poll,
                    enabled = canInteract,
                    ink = text,
                    sub = minor,
                    onVote = onVote,
                )
            }
            if (m.pay != null && !m.deleted) {
                PaymentBubble(pay = m.pay, ink = text, sub = minor, onOpen = onOpenPayment)
            }
            if (m.loc != null && !m.deleted) {
                LocationBubble(loc = m.loc, ink = text, onOpen = onOpenLocation)
            }
            if (m.buttons.isNotEmpty() && !m.deleted) {
                Spacer(Modifier.height(6.dp))
                Column(
                    Modifier.widthIn(min = 180.dp).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    for (btn in m.buttons) {
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(text.copy(alpha = 0.12f))
                                .clickable(enabled = canInteract) { onPressCard(btn.value) }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            if (m.pressed == btn.value) {
                                Icon(Icons.Default.Check, null, Modifier.size(16.dp), tint = text)
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(
                                btn.label,
                                color = text,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
            if (m.link.isNotEmpty())
                Text(
                    stringResource(R.string.open_invitation),
                    color = minor,
                    fontWeight = FontWeight.Bold,
                )
            Row(
                Modifier.align(Alignment.End).padding(top = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                if (m.reactions.isNotEmpty())
                    Text(m.reactions.take(6).joinToString(""), fontSize = 14.sp)
                if (m.edited)
                    Text(
                        stringResource(R.string.message_edited_short),
                        fontSize = 11.sp,
                        color = minor,
                    )
                if (m.expires)
                    Icon(
                        Icons.Default.Timer,
                        stringResource(R.string.message_disappearing),
                        Modifier.size(14.dp),
                        minor,
                    )
                Text(clockText(m.time), fontSize = 12.sp, color = minor)
                if (m.mine) {
                    val (icon, labelRes) =
                        when {
                            m.delivery != "" -> Icons.Default.DoneAll to R.string.delivery_delivered
                            m.failed -> Icons.Default.ErrorOutline to R.string.delivery_failed
                            m.pending -> Icons.Default.Schedule to R.string.delivery_queued
                            else -> Icons.Default.Check to R.string.delivery_sent
                        }
                    Icon(
                        icon,
                        stringResource(labelRes),
                        Modifier.size(16.dp),
                        if (m.delivery == "r") Color(0xffe4ff5c) else minor,
                    )
                }
            }
        }
    }
}

@Composable
internal fun Conversation(
    vm: EchoModel,
    s: Screen,
    c: ChatView,
    voice: Voice,
    nav: (String) -> Unit,
    openLink: (String) -> Unit,
    back: () -> Unit,
    call: (Boolean) -> Unit,
) {
    val ctx = LocalContext.current
    val resources = LocalResources.current
    val scroll = rememberLazyListState()
    val playing by voice.playing.collectAsState()
    var field by remember { mutableStateOf(TextFieldValue("")) }
    var emojiDismissed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var reply by remember { mutableStateOf<Line?>(null) }
    var edit by remember { mutableStateOf<Line?>(null) }
    var menu by remember { mutableStateOf<Line?>(null) }
    var recording by remember { mutableStateOf(false) }
    var seconds by remember { mutableIntStateOf(0) }
    var file by remember { mutableStateOf<Line?>(null) }
    var attachments by remember { mutableStateOf(false) }
    var selectedFile by remember { mutableStateOf<Uri?>(null) }
    var pollCreate by remember { mutableStateOf(false) }
    var paymentCreate by remember { mutableStateOf(false) }
    var locationCreate by remember { mutableStateOf(false) }
    var openPaymentUid by remember { mutableStateOf<String?>(null) }
    var openLocationUid by remember { mutableStateOf<String?>(null) }

    val pick =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
            selectedFile = it?.takeIf { fileUri -> fileUri.scheme == "content" }
        }
    val save =
        rememberLauncherForActivityResult(SaveDocumentContract()) {
            val uid = file?.uid
            if (uid != null && it != null) vm.download(c.id, uid, it)
            file = null
        }
    val record =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (it && runCatching { voice.start() }.isSuccess) {
                recording = true
                seconds = 0
            } else
                Toast.makeText(ctx, R.string.error_microphone_unavailable, Toast.LENGTH_SHORT)
                    .show()
        }
    fun stopRecording(send: Boolean) {
        recording = false
        if (send) {
            runCatching { voice.finish() }
                .onSuccess { vm.upload(c.id, null, it.first, it.second) }
                .onFailure {
                    Toast.makeText(ctx, R.string.error_recording_short, Toast.LENGTH_SHORT).show()
                }
        } else voice.close()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { stopRecording(false) }
    DisposableEffect(c.id) { onDispose { voice.close() } }
    LaunchedEffect(recording) {
        while (recording) {
            delay(1000)
            seconds++
            if (seconds >= 590) stopRecording(false)
        }
    }
    val callState by vm.calls.state.collectAsState()
    LaunchedEffect(callState?.cid) { if (callState != null) stopRecording(false) }
    val canSend = c.active && !c.blocked
    val media = canSend && c.ready && !s.busy
    val chatTitle = c.displayTitle()
    val botIds = remember(c.people) { c.people.filter { it.bot }.map { it.id }.toSet() }
    val emojiMatch =
        remember(field, emojiDismissed, canSend, recording) {
            if (canSend && !recording && !emojiDismissed && field.selection.collapsed)
                vm.emoji.suggest(field.text, field.selection.start)
            else null
        }

    Column(Modifier.fillMaxSize().background(colors.background)) {
        Row(
            Modifier.fillMaxWidth()
                .background(colors.surface)
                .padding(horizontal = 4.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ActionIcon(
                Icons.AutoMirrored.Filled.ArrowBack,
                stringResource(R.string.back),
                action = back,
            )
            Row(
                Modifier.weight(1f).clickable { nav("info/" + c.id) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Avatar(chatTitle, c.id, c.group, 42)
                Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            chatTitle,
                            Modifier.weight(1f, false),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (c.bot) {
                            Surface(
                                color = colors.primaryContainer,
                                shape = RoundedCornerShape(8.dp),
                            ) {
                                Text(
                                    stringResource(R.string.bot),
                                    Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                    color = colors.onPrimaryContainer,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                    if (c.active && c.ready) NetworkLine(s)
                    else
                        Note(
                            stringResource(
                                when {
                                    c.closed -> R.string.chat_closed
                                    !c.active -> R.string.paused
                                    else -> R.string.waiting_for_confirmation
                                }
                            )
                        )
                }
            }
            if (c.callable && !recording) {
                ActionIcon(Icons.Default.Call, stringResource(R.string.audio_call)) { call(false) }
                ActionIcon(Icons.Default.Videocam, stringResource(R.string.video_call)) {
                    call(true)
                }
            }
            ActionIcon(Icons.Default.MoreVert, stringResource(R.string.chat_details)) {
                nav("info/" + c.id)
            }
        }
        if (c.invite.isNotBlank()) {
            TextButton(onClick = { nav("invite/" + c.id) }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.QrCode, null)
                Spacer(Modifier.width(9.dp))
                Text(stringResource(R.string.show_invitation))
            }
        }
        if (s.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (c.verifyAgain || c.keyExpired || c.recovering || c.partial) {
            Text(
                stringResource(
                    when {
                        c.verifyAgain -> R.string.banner_verify_again
                        c.keyExpired ->
                            if (c.group) R.string.banner_keys_expired_group
                            else R.string.banner_keys_expired_direct
                        c.recovering -> R.string.banner_recovering_keys
                        else -> R.string.banner_partial_history
                    }
                ),
                Modifier.fillMaxWidth().background(colors.errorContainer).padding(12.dp),
                color = colors.onErrorContainer,
                fontSize = 14.sp,
            )
        }
        if (c.messages.isEmpty()) {
            Box(
                Modifier.weight(1f).fillMaxWidth().padding(32.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Default.Lock, null, Modifier.size(28.dp), colors.primary)
                    Spacer(Modifier.height(10.dp))
                    Text(
                        stringResource(
                            if (c.ready) R.string.chat_empty_e2ee
                            else if (c.closed) R.string.chat_empty_readonly
                            else R.string.chat_empty_queued
                        ),
                        color = colors.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        } else {
            val indexed = remember(c.messages) { c.messages.associateBy { it.uid } }
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                state = scroll,
                reverseLayout = true,
                contentPadding = PaddingValues(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(c.messages.asReversed(), key = { it.uid }) { m ->
                    Bubble(
                        m = m,
                        group = c.group,
                        senderIsBot = m.person in botIds,
                        canInteract = canSend && c.ready && !m.deleted && !m.expires,
                        quote = indexed[m.reply],
                        playing = playing == m.uid,
                        open = {
                            when {
                                playing == m.uid -> voice.close()
                                m.pay != null && !m.deleted -> openPaymentUid = m.uid
                                m.loc != null && !m.deleted -> openLocationUid = m.uid
                                (m.file?.voice == true ||
                                    m.file?.mime?.startsWith("image/") == true) && c.active ->
                                    vm.download(c.id, m.uid, null)
                                m.file != null && c.active -> {
                                    file = m
                                    save.launch(
                                        m.file.name
                                            .substringAfterLast('/')
                                            .ifBlank { resources.getString(R.string.attachment) } to
                                            m.file.mime.ifBlank { "*/*" }
                                    )
                                }
                                m.link.isNotEmpty() -> openLink(m.link)
                                else -> menu = m
                            }
                        },
                        actions = { menu = m },
                        onVote = { choices -> vm.votePoll(c.id, m.uid, choices) },
                        onOpenPayment = { openPaymentUid = m.uid },
                        onOpenLocation = { openLocationUid = m.uid },
                        onPressCard = { value -> vm.pressCard(c.id, m.uid, value) },
                    )
                }
                if (c.older)
                    item(key = "older") {
                        TextButton(
                            onClick = { vm.earlier(c.id) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.show_earlier_messages))
                        }
                    }
            }
            LaunchedEffect(c.messages.lastOrNull()?.uid) {
                if (scroll.firstVisibleItemIndex <= 2 || c.messages.lastOrNull()?.mine == true)
                    scroll.scrollToItem(0)
            }
        }
        // Expired keys do not block sending, but only a new invitation restores the chat.
        if (canSend && c.keyExpired)
            TextButton(onClick = { nav("join") }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.open_new_invitation))
            }
        if (!canSend) {
            TextButton(
                onClick = {
                    when {
                        c.keyExpired -> nav("join")
                        !c.closed && !c.blocked -> nav("settings")
                        else -> nav("info/" + c.id)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    stringResource(
                        when {
                            c.closed -> R.string.chat_closed
                            c.keyExpired -> R.string.open_new_invitation
                            c.verifyAgain -> R.string.action_verify_new_code
                            c.recovering -> R.string.action_waiting_key_update
                            c.blocked -> R.string.action_waiting_device_removal
                            else -> R.string.action_switch_connection_mode
                        }
                    )
                )
            }
        } else
            Column(
                Modifier.fillMaxWidth()
                    .background(colors.surface)
                    .padding(horizontal = 4.dp, vertical = 6.dp)
            ) {
                if (c.commands.isNotEmpty() && edit == null && !recording) {
                    LazyRow(
                        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(c.commands) { cmd ->
                            SuggestionChip(
                                onClick = {
                                    val prefix = "/${cmd.command} "
                                    val cur = field.text
                                    val updated =
                                        if (cur.startsWith("/"))
                                            cur.replaceFirst(Regex("^/\\S*\\s?"), prefix)
                                        else prefix + cur
                                    field = TextFieldValue(updated, TextRange(updated.length))
                                },
                                label = { Text("/${cmd.command}", fontSize = 13.sp) },
                            )
                        }
                    }
                }
                if (emojiMatch != null) {
                    EmojiSuggestionsBar(
                        match = emojiMatch,
                        onSelect = { idx -> field = applyEmojiCompletion(field, emojiMatch, idx) },
                        onDismiss = { emojiDismissed = true },
                    )
                }
                val quote = reply ?: edit
                if (quote != null)
                    Row(
                        Modifier.padding(start = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            if (reply != null) Icons.AutoMirrored.Filled.Reply
                            else Icons.Default.Edit,
                            null,
                            tint = colors.primary,
                        )
                        Text(
                            quote.previewText(),
                            Modifier.weight(1f).padding(start = 10.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        ActionIcon(Icons.Default.Close, stringResource(R.string.cancel)) {
                            if (edit != null) field = TextFieldValue("")
                            edit = null
                            reply = null
                        }
                    }
                if (recording)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ActionIcon(
                            Icons.Default.Delete,
                            stringResource(R.string.cancel_recording),
                        ) {
                            stopRecording(false)
                        }
                        Text(
                            stringResource(
                                R.string.voice_recording_timer,
                                String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60),
                            ),
                            Modifier.weight(1f),
                            color = colors.error,
                        )
                        ActionIcon(
                            Icons.AutoMirrored.Filled.Send,
                            stringResource(R.string.send_voice_message),
                        ) {
                            stopRecording(true)
                        }
                    }
                else
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Box {
                            ActionIcon(
                                Icons.Default.AddCircleOutline,
                                stringResource(R.string.attachment),
                                media,
                            ) {
                                attachments = true
                            }
                            DropdownMenu(attachments, { attachments = false }) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.attach_photo_or_video)) },
                                    leadingIcon = { Icon(Icons.Default.Image, null) },
                                    onClick = {
                                        attachments = false
                                        pick.launch(arrayOf("image/*", "video/*"))
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.file)) },
                                    leadingIcon = { Icon(Icons.Default.AttachFile, null) },
                                    onClick = {
                                        attachments = false
                                        pick.launch(arrayOf("*/*"))
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.new_poll)) },
                                    leadingIcon = { Icon(Icons.Default.Poll, null) },
                                    onClick = {
                                        attachments = false
                                        pollCreate = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.location)) },
                                    leadingIcon = { Icon(Icons.Default.LocationOn, null) },
                                    onClick = {
                                        attachments = false
                                        locationCreate = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.request_money)) },
                                    leadingIcon = { Icon(Icons.Default.Payments, null) },
                                    onClick = {
                                        attachments = false
                                        paymentCreate = true
                                    },
                                )
                            }
                        }
                        TextField(
                            value = field,
                            onValueChange = { incoming ->
                                val limit = if (edit != null) 4000 else 10000
                                val capped =
                                    if (incoming.text.length > limit)
                                        incoming.copy(
                                            text = incoming.text.take(limit),
                                            selection =
                                                TextRange(
                                                    minOf(incoming.selection.start, limit),
                                                    minOf(incoming.selection.end, limit),
                                                ),
                                        )
                                    else incoming
                                if (emojiDismissed && capped.text.length > field.text.length) {
                                    val inserted =
                                        capped.text.substring(
                                            maxOf(
                                                0,
                                                capped.selection.start -
                                                    (capped.text.length - field.text.length),
                                            ),
                                            capped.selection.start,
                                        )
                                    if (':' in inserted) emojiDismissed = false
                                }
                                val substituted =
                                    if (!emojiDismissed)
                                        tryAutoSubstituteEmoji(field, capped, vm.emoji)
                                    else null
                                field = substituted ?: capped
                            },
                            modifier = Modifier.weight(1f),
                            placeholder = { Text(stringResource(R.string.message_placeholder)) },
                            shape = RoundedCornerShape(26.dp),
                            maxLines = 5,
                            colors =
                                TextFieldDefaults.colors(
                                    focusedContainerColor = colors.background,
                                    unfocusedContainerColor = colors.background,
                                    unfocusedIndicatorColor = Color.Transparent,
                                    focusedIndicatorColor = Color.Transparent,
                                ),
                        )
                        if (field.text.isBlank())
                            ActionIcon(
                                Icons.Default.Mic,
                                stringResource(R.string.voice_message),
                                media,
                            ) {
                                record.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        else
                            FilledIconButton(
                                enabled = !saving,
                                onClick = {
                                    val submitted = field.text
                                    val target = edit
                                    val quoted = reply
                                    saving = true
                                    vm.submit(c.id, submitted, quoted?.uid, target?.uid) { saved ->
                                        saving = false
                                        if (saved && target == edit && quoted == reply) {
                                            if (field.text == submitted) {
                                                field = TextFieldValue("")
                                                emojiDismissed = false
                                            }
                                            reply = null
                                            edit = null
                                        }
                                    }
                                },
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.Send,
                                    stringResource(R.string.send),
                                )
                            }
                    }
            }
    }
    selectedFile?.let { uri ->
        AlertDialog(
            onDismissRequest = { selectedFile = null },
            title = { Text(stringResource(R.string.send_file_confirm_title, chatTitle)) },
            text = { Text(stringResource(R.string.send_file_confirm_body)) },
            confirmButton = {
                TextButton(
                    enabled = media,
                    onClick = {
                        selectedFile = null
                        vm.upload(c.id, uri)
                    },
                ) {
                    Text(stringResource(R.string.send))
                }
            },
            dismissButton = {
                TextButton(onClick = { selectedFile = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
    if (pollCreate) {
        PollCreateDialog(
            onDismiss = { pollCreate = false },
            onSend = { question, options, multi ->
                vm.sendPoll(c.id, question, options, multi)
            },
        )
    }
    if (paymentCreate) {
        PaymentCreateDialog(
            busy = s.busy,
            onDismiss = { paymentCreate = false },
            onSend = { amount, holder, iban, why ->
                vm.sendPayment(c.id, amount, holder, iban, why) { ok ->
                    if (ok) paymentCreate = false
                }
            },
        )
    }
    if (locationCreate) {
        LocationCreateDialog(
            chatId = c.id,
            tor = c.net == "tor",
            vm = vm,
            onDismiss = { locationCreate = false },
        )
    }
    openPaymentUid?.let { uid ->
        val target = c.messages.firstOrNull { it.uid == uid && !it.deleted && it.pay != null }
        if (target == null) openPaymentUid = null
        else
            PaymentDetailDialog(
                line = target,
                chat = c,
                onDismiss = { openPaymentUid = null },
                onMarkPaid = { on -> vm.markPaid(c.id, uid, on) },
                onClosePayment = { status -> vm.closePayment(c.id, uid, status) },
            )
    }
    openLocationUid?.let { uid ->
        val target = c.messages.firstOrNull { it.uid == uid && !it.deleted && it.loc != null }
        if (target == null) openLocationUid = null
        else
            LocationDetailDialog(
                line = target,
                chat = c,
                vm = vm,
                onDismiss = { openLocationUid = null },
            )
    }
    menu?.let { m ->
        val interact =
            !m.deleted && c.ready && canSend && !m.uid.startsWith("pending") && !m.expires
        val isPlain =
            m.file == null &&
                m.link.isEmpty() &&
                m.poll == null &&
                m.pay == null &&
                m.loc == null &&
                m.buttons.isEmpty()
        AlertDialog(
            onDismissRequest = { menu = null },
            title = {
                Text(m.previewText().take(90), maxLines = 3, overflow = TextOverflow.Ellipsis)
            },
            text = {
                Column {
                    Note(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(m.time)))
                    if (interact) {
                        if (m.failed && m.mine && (isPlain || m.file != null)) {
                            Note(stringResource(R.string.retry_message_note))
                            Option(Icons.Default.Refresh, stringResource(R.string.retry_message)) {
                                vm.retryMessage(c.id, m.uid)
                                menu = null
                            }
                        }
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                            for (e in reactionChoices) Text(
                                e,
                                Modifier.clickable {
                                        vm.edit(
                                            c.id,
                                            m.uid,
                                            "react",
                                            if (m.ownReaction == e) "" else e,
                                        )
                                        menu = null
                                    }
                                    .padding(horizontal = 6.dp, vertical = 14.dp),
                                fontSize = 24.sp,
                            )
                        }
                        Option(Icons.AutoMirrored.Filled.Reply, stringResource(R.string.reply)) {
                            reply = m
                            edit = null
                            menu = null
                        }
                        if (
                            m.mine &&
                                m.poll != null &&
                                !m.poll.closed &&
                                m.uid.startsWith("${c.leaf}:")
                        ) {
                            Option(Icons.Default.Poll, stringResource(R.string.poll_close)) {
                                vm.closePoll(c.id, m.uid)
                                menu = null
                            }
                        }
                        if (m.mine) {
                            if (isPlain)
                                Option(Icons.Default.Edit, stringResource(R.string.edit)) {
                                    field = TextFieldValue(m.text, TextRange(m.text.length))
                                    emojiDismissed = ':' in m.text
                                    edit = m
                                    reply = null
                                    menu = null
                                }
                            Option(
                                Icons.Default.Delete,
                                stringResource(R.string.delete_for_everyone),
                                danger = true,
                            ) {
                                vm.edit(c.id, m.uid, "del")
                                menu = null
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { menu = null }) { Text(stringResource(R.string.close)) }
            },
        )
    }
}
