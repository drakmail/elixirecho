package org.echolinux.android

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val day =
    lightColorScheme(
        primary = Color(0xff284fe7),
        onPrimary = Color.White,
        primaryContainer = Color(0xffe7edff),
        onPrimaryContainer = Color(0xff1337b4),
        background = Color(0xfff4f6fc),
        onBackground = Color(0xff141a30),
        surface = Color.White,
        onSurface = Color(0xff141a30),
        surfaceVariant = Color(0xffedf0f8),
        onSurfaceVariant = Color(0xff5c6780),
        outlineVariant = Color(0xffdce1ef),
        outline = Color(0xff8d98b3),
    )
private val night =
    darkColorScheme(
        primary = Color(0xffb6c6ff),
        onPrimary = Color(0xff102767),
        primaryContainer = Color(0xff263963),
        onPrimaryContainer = Color(0xffdee6ff),
        background = Color(0xff101525),
        onBackground = Color(0xfff2f4ff),
        surface = Color(0xff171e31),
        onSurface = Color(0xfff2f4ff),
        surfaceVariant = Color(0xff252e46),
        onSurfaceVariant = Color(0xffb0bbd5),
        outlineVariant = Color(0xff35415e),
        outline = Color(0xff8997b7),
    )

internal val colors
    @Composable get() = MaterialTheme.colorScheme

@Composable
internal fun EchoTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) night else day, content = content)

@Composable
internal fun Brand(large: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Image(painterResource(R.drawable.echo), null, Modifier.size(if (large) 76.dp else 40.dp))
        Spacer(Modifier.width(if (large) 14.dp else 9.dp))
        Text(
            stringResource(R.string.app_brand),
            fontWeight = FontWeight.Black,
            fontSize = if (large) 48.sp else 27.sp,
            letterSpacing = if (large) (-2.2).sp else (-1).sp,
        )
    }
}

@Composable
internal fun ActionIcon(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    action: () -> Unit,
) {
    IconButton(onClick = action, enabled = enabled) { Icon(icon, label) }
}

@Composable
internal fun Header(title: String, back: () -> Unit, action: @Composable RowScope.() -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 62.dp).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ActionIcon(
            Icons.AutoMirrored.Filled.ArrowBack,
            stringResource(R.string.back),
            action = back,
        )
        Text(
            title,
            Modifier.weight(1f).padding(horizontal = 6.dp),
            fontSize = 21.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        action()
    }
}

@Composable
internal fun Form(title: String, back: () -> Unit, body: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Header(title, back)
        Column(
            Modifier.weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp)
                .padding(top = 12.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(15.dp),
            content = body,
        )
    }
}

@Composable
internal fun Primary(
    label: String,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    click: () -> Unit,
) {
    Button(
        onClick = click,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        shape = RoundedCornerShape(18.dp),
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
        }
        Text(
            label,
            fontWeight = FontWeight.SemiBold,
            fontSize = 16.sp,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
internal fun Note(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, color = colors.onSurfaceVariant, fontSize = 14.sp, lineHeight = 20.sp)
}

@Composable
internal fun Title(text: String) {
    Text(text, fontWeight = FontWeight.Bold, fontSize = 21.sp, letterSpacing = (-.35).sp)
}

@Composable
internal fun Option(
    icon: ImageVector,
    label: String,
    detail: String = "",
    danger: Boolean = false,
    enabled: Boolean = true,
    click: () -> Unit,
) {
    val tint =
        when {
            !enabled -> colors.outline
            danger -> colors.error
            else -> colors.primary
        }
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, onClick = click)
            .padding(vertical = 11.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(25.dp))
        Column(Modifier.padding(start = 16.dp, end = 6.dp).weight(1f)) {
            Text(
                label,
                fontSize = 16.sp,
                color = if (danger || !enabled) tint else colors.onSurface,
                fontWeight = FontWeight.Medium,
            )
            if (detail.isNotEmpty()) Note(detail)
        }
        Icon(
            Icons.Default.ChevronRight,
            null,
            tint = colors.outline,
            modifier = Modifier.size(22.dp),
        )
    }
}

@Composable
internal fun Avatar(title: String, id: String, group: Boolean, size: Int = 48) {
    val palette = listOf(0xff254ad7, 0xff087c73, 0xffa93d6f, 0xff7142bf, 0xffbc482a, 0xff23669a)
    val color = Color(palette[Math.floorMod(id.hashCode(), palette.size)])
    Box(
        Modifier.size(size.dp)
            .background(color, if (group) RoundedCornerShape((size / 3).dp) else CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (group)
            Icon(
                Icons.Default.Groups,
                null,
                tint = Color.White,
                modifier = Modifier.size((size * 0.59).dp),
            )
        else
            Text(
                title
                    .trim()
                    .take(1)
                    .dropLastWhile { it.isHighSurrogate() }
                    .uppercase()
                    .ifEmpty { "E" },
                color = Color.White,
                fontSize = (size * 0.44).sp,
                fontWeight = FontWeight.SemiBold,
            )
    }
}

@Composable
internal fun Entry(value: String, label: String, change: (String) -> Unit, single: Boolean = true) {
    OutlinedTextField(
        value,
        change,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        singleLine = single,
        maxLines = if (single) 1 else 5,
        shape = RoundedCornerShape(17.dp),
        colors =
            OutlinedTextFieldDefaults.colors(
                unfocusedBorderColor = colors.outlineVariant,
                focusedContainerColor = colors.surface,
                unfocusedContainerColor = colors.surface,
            ),
    )
}

@Composable
internal fun ChooseRoute(initial: String, change: (String) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.connection), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        for (tor in listOf(true, false)) {
            val mode = if (tor) "tor" else "clear"
            val selected = initial == mode
            val shape = RoundedCornerShape(18.dp)
            Row(
                Modifier.fillMaxWidth()
                    .clip(shape)
                    .background(if (selected) colors.primaryContainer else colors.surface)
                    .border(
                        if (selected) 1.6.dp else 1.dp,
                        if (selected) colors.primary else colors.outlineVariant,
                        shape,
                    )
                    .clickable { change(mode) }
                    .padding(start = 16.dp, end = 4.dp, top = 15.dp, bottom = 15.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    if (tor) Icons.Default.Shield else Icons.Default.Language,
                    null,
                    tint = if (selected) colors.primary else colors.onSurfaceVariant,
                )
                Column(
                    Modifier.weight(1f).padding(start = 13.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        stringResource(if (tor) R.string.mode_tor else R.string.mode_direct),
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 17.sp,
                    )
                    Note(
                        stringResource(
                            if (tor) R.string.mode_tor_detail else R.string.mode_direct_detail
                        )
                    )
                }
                RadioButton(
                    selected,
                    onClick = null,
                    modifier = Modifier.padding(horizontal = 14.dp),
                )
            }
        }
    }
}

/** Asks before a switch to [mode], because it pauses the chats of the other one. */
@Composable
internal fun SwitchMode(mode: String, close: () -> Unit, switch: () -> Unit) {
    val tor = mode == "tor"
    AlertDialog(
        onDismissRequest = close,
        title = {
            Text(
                stringResource(
                    if (tor) R.string.turn_on_tor_title else R.string.turn_off_tor_title
                )
            )
        },
        text = {
            Text(stringResource(if (tor) R.string.turn_on_tor_body else R.string.turn_off_tor_body))
        },
        confirmButton = {
            TextButton(
                onClick = {
                    close()
                    switch()
                }
            ) {
                Text(
                    stringResource(if (tor) R.string.connect_via_tor else R.string.connect_directly)
                )
            }
        },
        dismissButton = {
            TextButton(onClick = close) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
internal fun Welcome(s: Screen, connect: (String, String) -> Unit) {
    var nick by remember(s.name) { mutableStateOf(s.name) }
    var route by remember(s.net) { mutableStateOf(s.net) }
    var busy by remember { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxHeight < 710.dp
        Column(
            Modifier.fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = if (compact) 18.dp else 26.dp)
                .padding(
                    top = if (compact) 12.dp else 42.dp,
                    bottom = if (compact) 12.dp else 24.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 20.dp),
        ) {
            Brand(!compact)
            if (!compact) Spacer(Modifier.height(3.dp))
            if (s.name.isBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Title(stringResource(R.string.welcome_name_title))
                    Note(stringResource(R.string.welcome_name_note))
                    Entry(nick, stringResource(R.string.welcome_name_label), { nick = it.take(40) })
                }
            } else {
                Title(stringResource(R.string.welcome_back, s.name))
                Note(stringResource(R.string.welcome_mode_switch_note))
            }
            ChooseRoute(route) { route = it }
            if (!compact) Spacer(Modifier.height(4.dp))
            Primary(
                stringResource(
                    if (route == "tor") R.string.connect_via_tor else R.string.connect_directly
                ),
                !busy && nick.clean().isNotBlank(),
            ) {
                busy = true
                connect(nick, route)
            }
        }
    }
    if (busy)
        LaunchedEffect(Unit) {
            kotlinx.coroutines.delay(1800)
            busy = false
        }
}
