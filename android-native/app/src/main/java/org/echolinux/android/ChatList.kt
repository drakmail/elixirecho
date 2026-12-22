package org.echolinux.android

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun clockText(time: Long, withDate: Boolean = false): String {
    val locale = Locale.getDefault()
    val pattern =
        if (withDate && !android.text.format.DateUtils.isToday(time))
            android.text.format.DateFormat.getBestDateTimePattern(locale, "MMMd")
        else "HH:mm"
    return SimpleDateFormat(pattern, locale).format(Date(time))
}

@Composable
internal fun NetworkLine(s: Screen) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier.size(7.dp)
                .background(if (s.connected) Color(0xff16ae78) else colors.outline, CircleShape)
        )
        Text(
            s.status.asString(),
            fontSize = 13.sp,
            color = colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun EmptyChats(nav: (String) -> Unit) {
    Column(
        Modifier.fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 32.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(250.dp, 154.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val path =
                    Path().apply {
                        moveTo(size.width * .03f, size.height * .58f)
                        cubicTo(
                            size.width * .1f,
                            0f,
                            size.width * .49f,
                            size.height * .44f,
                            size.width * .23f,
                            size.height * .69f,
                        )
                        cubicTo(
                            size.width * .11f,
                            size.height * .87f,
                            size.width * .45f,
                            size.height * 1.13f,
                            size.width * .96f,
                            size.height * .18f,
                        )
                    }
                drawPath(
                    path,
                    Color(0xff829cf7),
                    style =
                        Stroke(
                            2.dp.toPx(),
                            pathEffect =
                                PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 5.dp.toPx())),
                        ),
                )
                drawCircle(
                    Color(0xff284fe7),
                    5.dp.toPx(),
                    Offset(size.width * .96f, size.height * .18f),
                )
            }
            Image(painterResource(R.drawable.echo), null, Modifier.size(82.dp))
        }
        Text(
            stringResource(R.string.empty_chats_title),
            fontSize = 25.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-.6).sp,
        )
        Spacer(Modifier.height(10.dp))
        Text(
            stringResource(R.string.empty_chats_body),
            textAlign = TextAlign.Center,
            fontSize = 16.sp,
            lineHeight = 23.sp,
            color = colors.onSurfaceVariant,
        )
        Spacer(Modifier.height(30.dp))
        Primary(stringResource(R.string.create_chat), icon = Icons.Default.Add) { nav("create") }
        TextButton(onClick = { nav("join") }, modifier = Modifier.padding(top = 6.dp)) {
            Icon(Icons.Default.QrCodeScanner, null)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(R.string.open_invitation), fontSize = 16.sp)
        }
    }
}

@Composable
internal fun ChatList(
    s: Screen,
    nav: (String) -> Unit,
    matches: Set<String>? = null,
    onSearch: (String) -> Unit = {},
) {
    var query by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth()
                    .padding(start = 20.dp, end = 8.dp, top = 14.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    Modifier.weight(1f).clickable { nav("settings") },
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Brand()
                    NetworkLine(s)
                }
                if (s.chats.isNotEmpty())
                    ActionIcon(Icons.Default.Search, stringResource(R.string.search)) {
                        searching = !searching
                        query = ""
                        onSearch("")
                    }
                ActionIcon(
                    Icons.Default.QrCodeScanner,
                    stringResource(R.string.open_link_or_qr),
                ) {
                    nav("join")
                }
                ActionIcon(Icons.Default.Settings, stringResource(R.string.settings)) {
                    nav("settings")
                }
            }
            if (searching)
                Box(Modifier.padding(horizontal = 18.dp, vertical = 6.dp)) {
                    Entry(
                        query,
                        stringResource(R.string.search_placeholder),
                        {
                            query = it
                            onSearch(it)
                        },
                    )
                }
            if (s.chats.isEmpty()) EmptyChats(nav)
            else {
                val list =
                    if (query.isBlank()) s.chats
                    else if (matches != null) s.chats.filter { it.id in matches }
                    else
                        s.chats.filter { c ->
                            c.title.contains(query, true) ||
                                c.messages.any {
                                    !it.deleted &&
                                        (it.text.contains(query, true) ||
                                            it.file?.name?.contains(query, true) == true)
                                }
                        }
                LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 104.dp),
                ) {
                    if (list.isEmpty())
                        item {
                            Note(stringResource(R.string.nothing_found), Modifier.padding(22.dp))
                        }
                    for ((paused, section) in list.groupBy { it.net != s.net }) {
                        item {
                            Text(
                                stringResource(
                                    if (paused) R.string.paused
                                    else if (s.net == "tor") R.string.tor_chats
                                    else R.string.regular_chats
                                ),
                                Modifier.padding(start = 20.dp, top = 16.dp, bottom = 8.dp),
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurfaceVariant,
                                fontSize = 14.sp,
                            )
                        }
                        items(section, key = { it.id }) { c ->
                            val last = c.messages.lastOrNull()
                            val chatTitle = c.displayTitle()
                            val preview =
                                when {
                                    c.closed -> stringResource(R.string.chat_closed)
                                    c.keyExpired ->
                                        stringResource(R.string.chat_preview_keys_expired)
                                    last != null -> {
                                        val body = last.previewText()
                                        when {
                                            last.mine ->
                                                stringResource(R.string.chat_preview_you, body)
                                            c.group ->
                                                stringResource(
                                                    R.string.chat_preview_sender,
                                                    last.sender,
                                                    body,
                                                )
                                            else -> body
                                        }
                                    }
                                    c.invite.isNotEmpty() ->
                                        stringResource(R.string.chat_preview_invite_ready)
                                    !c.ready -> stringResource(R.string.waiting_for_confirmation)
                                    else -> stringResource(R.string.chat_preview_empty)
                                }
                            Row(
                                Modifier.fillMaxWidth()
                                    .clickable { nav("chat/" + c.id) }
                                    .padding(horizontal = 18.dp, vertical = 13.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Avatar(chatTitle, c.id, c.group, 54)
                                Column(Modifier.padding(horizontal = 14.dp).weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            chatTitle,
                                            Modifier.weight(1f, false),
                                            fontSize = 17.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (c.verified)
                                            Icon(
                                                Icons.Default.Verified,
                                                stringResource(R.string.verified),
                                                Modifier.padding(start = 5.dp).size(17.dp),
                                                colors.primary,
                                            )
                                    }
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        preview,
                                        fontSize = 15.sp,
                                        color =
                                            if (c.keyExpired && !c.closed) colors.error
                                            else colors.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(
                                        clockText(c.time, true),
                                        fontSize = 12.sp,
                                        color = colors.onSurfaceVariant,
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    if (c.unread > 0)
                                        Text(
                                            c.unread.toString(),
                                            Modifier.background(colors.primary, CircleShape)
                                                .padding(horizontal = 7.dp, vertical = 2.dp),
                                            color = colors.onPrimary,
                                            fontSize = 12.sp,
                                        )
                                    else if (paused)
                                        Icon(
                                            Icons.Default.Pause,
                                            stringResource(R.string.paused),
                                            Modifier.size(17.dp),
                                            colors.onSurfaceVariant,
                                        )
                                    else Spacer(Modifier.height(16.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
        if (s.chats.isNotEmpty())
            FloatingActionButton(
                onClick = { nav("create") },
                containerColor = colors.primary,
                contentColor = colors.onPrimary,
                modifier = Modifier.align(Alignment.BottomEnd).padding(20.dp),
            ) {
                Icon(Icons.Default.Edit, stringResource(R.string.create_chat))
            }
    }
}
