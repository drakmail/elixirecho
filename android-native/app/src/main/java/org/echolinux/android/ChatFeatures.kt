package org.echolinux.android

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlinx.coroutines.delay

internal fun applyEmojiCompletion(
    value: TextFieldValue,
    match: EmojiMatch,
    index: Int = 0,
): TextFieldValue {
    val item = match.items.getOrNull(index) ?: return value
    val symbol = item.symbol
    val before = value.text.substring(0, match.start)
    val after = value.text.substring(match.end)
    val nextText = before + symbol + after
    val cursor = match.start + symbol.length
    return TextFieldValue(nextText, TextRange(cursor))
}

internal fun tryAutoSubstituteEmoji(
    previous: TextFieldValue,
    next: TextFieldValue,
    emoji: EmojiIndex,
): TextFieldValue? {
    if (!previous.selection.collapsed || !next.selection.collapsed) return null
    val cursor = next.selection.start
    if (next.text.length != previous.text.length + 1 || cursor < 3) return null
    if (next.text[cursor - 1] != ':') return null
    val prevCursor = cursor - 1
    if (previous.text.substring(0, prevCursor) != next.text.substring(0, prevCursor)) return null
    val match = emoji.suggest(previous.text, prevCursor) ?: return null
    if (!match.exact) return null
    val symbol = match.items.first().symbol
    val before = next.text.substring(0, match.start)
    val after = next.text.substring(cursor)
    val replaced = before + symbol + after
    return TextFieldValue(replaced, TextRange(match.start + symbol.length))
}

@Composable
internal fun EmojiSuggestionsBar(
    match: EmojiMatch,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        shape = RoundedCornerShape(24.dp),
        color = colors.surfaceVariant,
        tonalElevation = 1.dp,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LazyRow(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                itemsIndexed(match.items) { index, item ->
                    Row(
                        Modifier.clip(RoundedCornerShape(18.dp))
                            .background(if (index == 0) colors.primaryContainer else Color.Transparent)
                            .clickable { onSelect(index) }
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(item.symbol, fontSize = 22.sp)
                        if (index == 0) {
                            Text(
                                ":${item.name}:",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onPrimaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Default.Close, stringResource(R.string.close), Modifier.size(18.dp))
            }
        }
    }
}

@Composable
internal fun PollBubble(
    poll: PollView,
    enabled: Boolean,
    ink: Color,
    sub: Color,
    onVote: (List<Int>) -> Unit,
) {
    val totalVoters = poll.votes.size
    Column(
        Modifier.widthIn(min = 210.dp).fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        poll.options.forEachIndexed { index, option ->
            val picked = index in poll.ownChoices
            val count = poll.votes.values.count { index in it }
            val fraction = if (totalVoters > 0) count.toFloat() / totalVoters.toFloat() else 0f
            Box(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(ink.copy(alpha = 0.08f))
                    .clickable(enabled = enabled && !poll.closed) {
                        val next =
                            if (picked) poll.ownChoices.filterNot { it == index }
                            else if (poll.multi) poll.ownChoices + index
                            else listOf(index)
                        onVote(next)
                    }
            ) {
                if (fraction > 0f) {
                    Box(
                        Modifier.matchParentSize()
                            .fillMaxWidth(fraction)
                            .background(ink.copy(alpha = 0.14f))
                    )
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        if (picked) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                        null,
                        Modifier.size(18.dp),
                        tint = ink,
                    )
                    Text(
                        option,
                        Modifier.weight(1f),
                        color = ink,
                        fontSize = 15.sp,
                        fontWeight = if (picked) FontWeight.Bold else FontWeight.Normal,
                    )
                    Text(count.toString(), color = sub, fontSize = 13.sp)
                }
            }
        }
        Text(
            if (poll.closed) stringResource(R.string.poll_closed)
            else stringResource(R.string.poll_votes_count, totalVoters),
            color = sub,
            fontSize = 12.sp,
        )
    }
}

@Composable
internal fun PollCreateDialog(
    onDismiss: () -> Unit,
    onSend: (question: String, options: List<String>, multi: Boolean) -> Unit,
) {
    var question by remember { mutableStateOf("") }
    var multi by remember { mutableStateOf(false) }
    val options = remember { mutableStateListOf("", "") }
    val validOptions = options.map { it.trim() }.filter { it.isNotEmpty() }
    val canSend = question.trim().isNotEmpty() && validOptions.size >= 2

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.new_poll)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Entry(question, stringResource(R.string.poll_question), { question = it.take(300) }, false)
                options.forEachIndexed { idx, value ->
                    Entry(
                        value,
                        stringResource(R.string.poll_option_n, idx + 1),
                        { options[idx] = it.take(80) },
                    )
                }
                if (options.size < 10) {
                    TextButton(onClick = { options.add("") }) {
                        Icon(Icons.Default.Add, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.poll_add_option))
                    }
                }
                Row(
                    Modifier.fillMaxWidth().clickable { multi = !multi },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.poll_allow_multiple), Modifier.weight(1f), fontSize = 15.sp)
                    Switch(multi, { multi = it })
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = canSend,
                onClick = {
                    onSend(question.trim(), validOptions, multi)
                    onDismiss()
                },
            ) {
                Text(stringResource(R.string.send_poll))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
internal fun PaymentBubble(pay: PaymentView, ink: Color, sub: Color, onOpen: () -> Unit) {
    Column(
        Modifier.widthIn(min = 190.dp).fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            Content.formatEur(pay.amt),
            color = ink,
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
        )
        val detail = pay.why.ifBlank { pay.name }
        if (detail.isNotBlank()) {
            Text(detail, color = ink, fontSize = 15.sp)
        }
        Row(
            Modifier.clip(RoundedCornerShape(10.dp))
                .background(ink.copy(alpha = 0.12f))
                .clickable(onClick = onOpen)
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(Icons.Default.Payments, null, Modifier.size(18.dp), tint = ink)
            Text(
                stringResource(
                    when (pay.status) {
                        "done" -> R.string.payment_settled
                        "cancel" -> R.string.payment_cancelled
                        else -> R.string.payment_request
                    }
                ),
                color = ink,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        if (pay.paid.isNotEmpty() && pay.status.isEmpty()) {
            Text(
                stringResource(R.string.payment_marked_paid_count, pay.paid.size),
                color = sub,
                fontSize = 12.sp,
            )
        }
    }
}

@Composable
internal fun PaymentCreateDialog(
    busy: Boolean,
    onDismiss: () -> Unit,
    onSend: (amount: String, holder: String, iban: String, why: String) -> Unit,
) {
    var amount by remember { mutableStateOf("") }
    var holder by remember { mutableStateOf("") }
    var iban by remember { mutableStateOf("") }
    var reason by remember { mutableStateOf("") }
    val valid =
        !busy &&
            Content.cents(amount) > 0L &&
            holder.clean(70).isNotEmpty() &&
            Content.validIban(iban.replace(Regex("[\\s.-]"), "").uppercase(Locale.ROOT))

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.request_money)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Note(stringResource(R.string.payment_privacy_note))
                OutlinedTextField(
                    amount,
                    { amount = it.take(12) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.payment_amount_eur)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    shape = RoundedCornerShape(17.dp),
                )
                Entry(holder, stringResource(R.string.payment_account_holder), { holder = it.take(70) })
                Entry(iban, stringResource(R.string.payment_iban), { iban = it.take(80) })
                Entry(reason, stringResource(R.string.payment_reason_optional), { reason = it.take(140) })
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid,
                onClick = { onSend(amount, holder, iban, reason) },
            ) {
                Text(stringResource(R.string.payment_send_request))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
internal fun PaymentDetailDialog(
    line: Line,
    chat: ChatView,
    onDismiss: () -> Unit,
    onMarkPaid: (Boolean) -> Unit,
    onClosePayment: (String) -> Unit,
) {
    val pay = line.pay ?: return
    val ctx = LocalContext.current
    val open = pay.status.isEmpty() && chat.active && !chat.blocked && chat.ready
    val owner = line.mine && line.uid.startsWith("${chat.leaf}:")
    val epc =
        remember(pay) {
            if (pay.status.isEmpty())
                Content.epcText(
                    obj(
                        "amt" to pay.amt,
                        "cur" to pay.cur,
                        "iban" to pay.iban,
                        "name" to pay.name,
                        "why" to pay.why,
                    )
                )
            else ""
        }
    val qr = remember(epc) { if (epc.isNotEmpty()) qrBitmap(epc).asImageBitmap() else null }
    val payers =
        chat.people.filter { it.id in pay.paid }.map { it.name }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.payment_request)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(Content.formatEur(pay.amt), fontSize = 26.sp, fontWeight = FontWeight.Bold)
                Text(pay.name, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                if (pay.why.isNotEmpty()) Text(pay.why, fontSize = 15.sp)
                Text(pay.iban, fontFamily = FontFamily.Monospace, fontSize = 14.sp)
                if (pay.changed.isNotEmpty()) {
                    Text(
                        stringResource(R.string.payment_iban_changed, pay.changed),
                        color = colors.error,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                    )
                }
                Note(
                    stringResource(
                        when (pay.status) {
                            "done" -> R.string.payment_settled
                            "cancel" -> R.string.payment_cancelled
                            else -> R.string.payment_disclaimer
                        }
                    )
                )
                if (qr != null) {
                    Image(
                        qr,
                        stringResource(R.string.payment_qr_label),
                        Modifier.align(Alignment.CenterHorizontally)
                            .widthIn(max = 220.dp)
                            .fillMaxWidth()
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(16.dp)),
                        filterQuality = FilterQuality.None,
                    )
                }
                OutlinedButton(
                    onClick = { copyText(ctx, "IBAN", pay.iban) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.ContentCopy, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.payment_copy_iban))
                }
                for (payer in payers) {
                    Note(stringResource(R.string.payment_marked_as_paid_by, payer))
                }
                if (open && !line.mine) {
                    Primary(
                        stringResource(
                            if (pay.ownPaid) R.string.payment_undo_paid
                            else R.string.payment_mark_paid
                        )
                    ) {
                        onMarkPaid(!pay.ownPaid)
                    }
                }
                if (open && owner) {
                    Primary(stringResource(R.string.payment_mark_settled)) {
                        onClosePayment("done")
                    }
                    OutlinedButton(
                        onClick = { onClosePayment("cancel") },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.payment_cancel_request))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}

@Composable
internal fun LocationBubble(loc: LocationView, ink: Color, onOpen: () -> Unit) {
    var tick by remember { mutableLongStateOf(now()) }
    LaunchedEffect(loc.until, loc.stopped) {
        while (!loc.stopped && loc.until > tick) {
            delay(10_000L)
            tick = now()
        }
    }
    val live = !loc.stopped && loc.until > tick
    Column(
        Modifier.widthIn(min = 190.dp).fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            String.format(Locale.ROOT, "%.6f, %.6f", loc.lat, loc.lon),
            color = ink,
            fontWeight = FontWeight.SemiBold,
            fontSize = 15.sp,
        )
        Row(
            Modifier.clip(RoundedCornerShape(10.dp))
                .background(ink.copy(alpha = 0.12f))
                .clickable(onClick = onOpen)
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(Icons.Default.LocationOn, null, Modifier.size(18.dp), tint = ink)
            Text(
                if (live) stringResource(R.string.location_live_until, clockText(loc.until))
                else stringResource(R.string.location),
                color = ink,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
internal fun LocationCreateDialog(
    chatId: String,
    tor: Boolean,
    vm: EchoModel,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val trackerState by vm.location.state.collectAsState()
    var latitude by remember { mutableStateOf("") }
    var longitude by remember { mutableStateOf("") }
    var seconds by remember { mutableIntStateOf(0) }

    DisposableEffect(Unit) { onDispose { vm.location.cancel() } }

    LaunchedEffect(trackerState.lat, trackerState.lon, trackerState.sharing) {
        if (trackerState.detected) {
            latitude = String.format(Locale.ROOT, "%.6f", trackerState.lat!!)
            longitude = String.format(Locale.ROOT, "%.6f", trackerState.lon!!)
        }
    }

    val permLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val granted =
                result[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                    result[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            if (granted) vm.location.locate(tor)
            else Toast.makeText(ctx, R.string.error_location_unavailable, Toast.LENGTH_LONG).show()
        }

    val parsedLat = latitude.trim().replace(',', '.').toDoubleOrNull()
    val parsedLon = longitude.trim().replace(',', '.').toDoubleOrNull()
    val validCoords =
        parsedLat != null &&
            parsedLon != null &&
            parsedLat in -90.0..90.0 &&
            parsedLon in -180.0..180.0

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.location)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Note(stringResource(R.string.location_compose_note))
                if (tor) Note(stringResource(R.string.location_tor_note))
                if (!trackerState.sharing) {
                    OutlinedButton(
                        enabled = !trackerState.waiting,
                        onClick = {
                            val fine =
                                ContextCompat.checkSelfPermission(
                                    ctx,
                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                ) == PackageManager.PERMISSION_GRANTED
                            val coarse =
                                ContextCompat.checkSelfPermission(
                                    ctx,
                                    Manifest.permission.ACCESS_COARSE_LOCATION,
                                ) == PackageManager.PERMISSION_GRANTED
                            if (fine || coarse) vm.location.locate(tor)
                            else
                                permLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.ACCESS_FINE_LOCATION,
                                        Manifest.permission.ACCESS_COARSE_LOCATION,
                                    )
                                )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Default.MyLocation, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            stringResource(
                                if (trackerState.waiting) R.string.location_finding
                                else R.string.location_use_mine
                            )
                        )
                    }
                }
                OutlinedTextField(
                    latitude,
                    {
                        latitude = it.take(16)
                        vm.location.cancel()
                        seconds = 0
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.location_latitude)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    shape = RoundedCornerShape(17.dp),
                )
                OutlinedTextField(
                    longitude,
                    {
                        longitude = it.take(16)
                        vm.location.cancel()
                        seconds = 0
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.location_longitude)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    shape = RoundedCornerShape(17.dp),
                )
                if (trackerState.detected) {
                    Text(
                        stringResource(R.string.location_share_for),
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp,
                    )
                    val choices =
                        listOf(
                            0 to R.string.location_just_once,
                            900 to R.string.location_15m,
                            3600 to R.string.location_1h,
                            28800 to R.string.location_8h,
                        )
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for ((dur, labelRes) in choices) {
                            FilterChip(
                                selected = seconds == dur,
                                onClick = { seconds = dur },
                                label = { Text(stringResource(labelRes)) },
                            )
                        }
                    }
                    if (seconds > 0) Note(stringResource(R.string.location_live_privacy_note))
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = validCoords && !trackerState.waiting,
                onClick = {
                    if (trackerState.detected) {
                        val prepared = vm.location.prepareSend(chatId, seconds)
                        if (prepared != null) {
                            vm.sendLocation(
                                chatId,
                                prepared.first,
                                prepared.second,
                                prepared.third,
                                seconds,
                            ) { uid ->
                                vm.location.sent(uid)
                            }
                        }
                    } else if (parsedLat != null && parsedLon != null) {
                        vm.sendLocation(chatId, parsedLat, parsedLon)
                    }
                    onDismiss()
                },
            ) {
                Text(
                    stringResource(
                        if (seconds > 0) R.string.location_share_live
                        else R.string.location_send
                    )
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
internal fun LocationDetailDialog(
    line: Line,
    chat: ChatView,
    vm: EchoModel,
    onDismiss: () -> Unit,
) {
    val loc = line.loc ?: return
    val ctx = LocalContext.current
    val trackerState by vm.location.state.collectAsState()
    val isLive = trackerState.sharing && trackerState.uid == line.uid
    val coords = String.format(Locale.ROOT, "%.6f, %.6f", loc.lat, loc.lon)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.location)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    coords,
                    Modifier.fillMaxWidth(),
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                if (chat.active) {
                    Note(stringResource(R.string.location_osm_note))
                    Primary(stringResource(R.string.location_open_osm), icon = Icons.AutoMirrored.Filled.OpenInNew) {
                        val lat = String.format(Locale.ROOT, "%.6f", loc.lat)
                        val lon = String.format(Locale.ROOT, "%.6f", loc.lon)
                        val url = "https://www.openstreetmap.org/?mlat=$lat&mlon=$lon#map=16/$lat/$lon"
                        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                            .onFailure {
                                Toast.makeText(ctx, R.string.error_map_open, Toast.LENGTH_SHORT).show()
                            }
                    }
                }
                OutlinedButton(
                    onClick = { copyText(ctx, "Coordinates", coords) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.ContentCopy, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.location_copy_coords))
                }
                if (isLive) {
                    Button(
                        onClick = {
                            vm.location.stop()
                            onDismiss()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = colors.error),
                    ) {
                        Text(stringResource(R.string.location_stop_sharing))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        },
    )
}

@Composable
internal fun BotInfoSection(
    info: BotInfoView?,
    group: Boolean,
    paused: Boolean,
    screen: Screen,
    onCheck: (domain: String, fingerprint: String) -> Unit,
) {
    val host = info?.domain.orEmpty()
    val fingerprint = info?.fingerprint.orEmpty()
    val check = if (host.isNotEmpty() && fingerprint.isNotEmpty()) screen.botChecks["$host/$fingerprint"].orEmpty() else ""

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.bot), fontWeight = FontWeight.Bold, fontSize = 18.sp)
        if (!info?.description.isNullOrEmpty()) {
            Text(info.description, fontSize = 15.sp)
        }
        Text(
            stringResource(if (group) R.string.bot_warning_group else R.string.bot_warning_direct),
            color = colors.error,
            fontSize = 14.sp,
            lineHeight = 20.sp,
        )
        Text(
            if (!info?.operator.isNullOrEmpty())
                stringResource(R.string.bot_operator, info.operator)
            else stringResource(R.string.bot_no_operator),
            fontWeight = FontWeight.SemiBold,
            fontSize = 15.sp,
        )
        if (host.isNotEmpty() && !paused) {
            val statusText =
                when {
                    check == "listed" -> stringResource(R.string.bot_check_listed, host)
                    check == "missing" -> stringResource(R.string.bot_check_missing, host)
                    check == "unavailable" -> stringResource(R.string.bot_check_unavailable)
                    screen.canCheckBots && screen.net == "tor" ->
                        stringResource(R.string.bot_check_tor_note, host)
                    screen.canCheckBots -> stringResource(R.string.bot_check_direct_note, host)
                    else -> stringResource(R.string.bot_check_offline)
                }
            Text(
                statusText,
                fontSize = 14.sp,
                color = if (check == "listed") colors.primary else colors.onSurfaceVariant,
            )
            if (screen.canCheckBots) {
                OutlinedButton(
                    enabled = check != "checking",
                    onClick = { onCheck(host, fingerprint) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        if (check == "listed") Icons.Default.VerifiedUser else Icons.Default.Search,
                        null,
                        Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        stringResource(
                            if (check == "checking") R.string.bot_checking
                            else R.string.bot_check_operator
                        )
                    )
                }
            }
        }
        for (cmd in info?.commands.orEmpty()) {
            Text(
                "/${cmd.command}" + if (cmd.description.isNotEmpty()) " · ${cmd.description}" else "",
                fontSize = 14.sp,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

/** Android 13 and newer show their own confirmation, and hide sensitive text in it. */
internal fun copyText(
    ctx: Context,
    label: String,
    text: String,
    @StringRes done: Int = R.string.copied,
) {
    val clip = ClipData.newPlainText(label, text)
    clip.description.extras =
        PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    if (Build.VERSION.SDK_INT < 33) Toast.makeText(ctx, done, Toast.LENGTH_SHORT).show()
}
