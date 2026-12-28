package org.echolinux.android

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun Settings(
    vm: EchoModel,
    s: Screen,
    nav: (String) -> Unit,
    back: () -> Unit,
    extra: @Composable () -> Unit = {},
) {
    var mode by remember(s.net) { mutableStateOf(s.net) }
    var nick by remember(s.name) { mutableStateOf(s.name) }
    var switching by remember(s.net) { mutableStateOf(false) }
    if (switching) SwitchMode(mode, { switching = false }) { vm.start(nick, mode) }
    Form(stringResource(R.string.settings), back) {
        Entry(nick, stringResource(R.string.settings_name_label), { nick = it.take(40) })
        ChooseRoute(mode) { mode = it }
        if (mode != s.net || nick != s.name) {
            Note(stringResource(R.string.settings_mode_switch_note))
            Primary(stringResource(R.string.apply), nick.clean().isNotBlank()) {
                if (mode != s.net) switching = true else vm.start(nick, mode)
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { NetworkLine(s) }
                TextButton(onClick = vm::reconnect) { Text(stringResource(R.string.reconnect)) }
            }
        }
        HorizontalDivider()
        ProfileLock(vm, s.protection)
        Option(
            Icons.Default.Devices,
            stringResource(R.string.linked_devices),
            stringResource(R.string.linked_devices_detail),
        ) {
            nav("devices")
        }
        extra()
        Option(Icons.Default.Description, stringResource(R.string.licenses)) { nav("licenses") }
        Note(stringResource(R.string.settings_about_note))
    }
}

/** Shows the file [name] from licenses/ here or in shared-native/, or the list of these files. */
@Composable
internal fun Licenses(name: String, nav: (String) -> Unit, back: () -> Unit) {
    val assets = LocalContext.current.assets
    if (name.isEmpty())
        Form(stringResource(R.string.licenses), back) {
            // Android and the libraries put files without this extension beside them.
            val files = remember { assets.list("").orEmpty().filter { it.endsWith(".txt") } }
            files.sortedBy { it.lowercase() }.forEach { file ->
                val title = file.removeSuffix(".txt")
                Option(Icons.Default.Description, title) { nav("licenses/$title") }
            }
        }
    else
        Column(Modifier.fillMaxSize()) {
            Header(name, back)
            val lines =
                remember(name) {
                    assets.open("$name.txt").bufferedReader().use { it.readLines() }
                }
            // The longest text has thousands of lines.
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(22.dp, 12.dp)) {
                items(lines) { Text(it, fontSize = 13.sp, lineHeight = 18.sp) }
            }
        }
}

@Composable
internal fun Info(
    vm: EchoModel,
    s: Screen,
    c: ChatView,
    back: () -> Unit,
    openJoin: () -> Unit = {},
    extra: @Composable () -> Unit = {},
) {
    var confirm by remember { mutableStateOf("") }
    var title by remember(c.title) { mutableStateOf(c.title) }
    var person by remember { mutableStateOf<Person?>(null) }
    val chatTitle = c.displayTitle()
    Form(stringResource(R.string.chat_details), back) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Avatar(chatTitle, c.id, c.group, 58)
            Column(Modifier.padding(start = 14.dp)) {
                Title(chatTitle)
                Note(stringResource(if (c.net == "tor") R.string.tor_chat else R.string.regular_chat))
            }
        }
        if (c.keyExpired) {
            HorizontalDivider()
            Text(
                stringResource(
                    if (c.group) R.string.info_keys_expired_group
                    else R.string.info_keys_expired_direct
                ),
                color = colors.error,
            )
            Primary(
                stringResource(R.string.open_new_invitation),
                icon = Icons.Default.QrCodeScanner,
            ) {
                openJoin()
            }
        } else if (c.recovering) {
            HorizontalDivider()
            Note(stringResource(R.string.info_recovering_keys))
            Option(Icons.Default.QrCodeScanner, stringResource(R.string.open_new_invitation)) {
                openJoin()
            }
        }
        if (c.bot) {
            HorizontalDivider()
            BotInfoSection(
                info = c.botInfo,
                group = false,
                paused = !c.active,
                screen = s,
                onCheck = vm::checkBot,
            )
        }
        if (c.ready && !c.bot) {
            HorizontalDivider()
            Text(
                stringResource(R.string.safety_code),
                fontWeight = FontWeight.SemiBold,
                fontSize = 18.sp,
            )
            if (c.verifyAgain)
                Text(stringResource(R.string.safety_code_changed), color = colors.error)
            Note(stringResource(R.string.safety_code_note))
            Text(
                c.number,
                Modifier.fillMaxWidth()
                    .background(colors.primaryContainer, RoundedCornerShape(16.dp))
                    .padding(vertical = 18.dp, horizontal = 10.dp),
                color = colors.onPrimaryContainer,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            if (!c.verified)
                Primary(stringResource(R.string.codes_match)) { vm.verify(c.id, c.number) }
            else
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Verified, null, tint = colors.primary)
                    Text(
                        stringResource(R.string.safety_code_verified),
                        Modifier.padding(start = 9.dp),
                    )
                }
            extra()
        }
        if (c.active && c.group && c.admin && !c.blocked) {
            Option(Icons.Default.Edit, stringResource(R.string.rename_group)) {
                title = c.title
                confirm = "title"
            }
        }
        if (c.invite.isNotEmpty() || (c.active && c.group && c.admin)) {
            Option(
                Icons.Default.PersonAdd,
                stringResource(
                    if (c.invite.isEmpty()) R.string.invite_member else R.string.show_invitation
                ),
            ) {
                vm.invite(c.id)
            }
        }
        if (c.people.isNotEmpty()) {
            HorizontalDivider()
            Text(
                stringResource(R.string.members),
                fontWeight = FontWeight.SemiBold,
                fontSize = 18.sp,
            )
            c.people.forEach { p ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Avatar(p.name, p.id, false, 40)
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text(
                            if (p.mine) stringResource(R.string.member_self, p.name) else p.name,
                            fontWeight = FontWeight.Medium,
                        )
                        if (p.admin && c.group) Note(stringResource(R.string.administrator))
                        else if (p.bot) Note(stringResource(R.string.bot))
                    }
                    if (c.group && !p.mine && ((c.admin && c.active) || p.bot))
                        ActionIcon(
                            Icons.Default.MoreHoriz,
                            stringResource(R.string.manage_member),
                        ) {
                            person = p
                        }
                }
            }
        }
        if (c.group && c.active && c.ready && (!c.blocked || c.verifyAgain)) {
            // Another device of this person may be the administrator.
            val admin = c.people.any { it.mine && it.admin }
            if (admin && c.people.size > 1)
                Note(
                    stringResource(
                        if (c.admin) R.string.leave_group_admin_note
                        else R.string.leave_group_other_device_note
                    )
                )
            else if (!admin)
                Option(
                    Icons.AutoMirrored.Filled.ExitToApp,
                    stringResource(R.string.leave_group),
                    danger = true,
                ) {
                    confirm = "leave"
                }
        }
        Option(
            Icons.Default.DeleteOutline,
            stringResource(R.string.delete_chat_local),
            danger = true,
        ) {
            confirm = "forget"
        }
    }
    person?.let { p ->
        if (confirm.isEmpty())
            AlertDialog(
                onDismissRequest = { person = null },
                title = { Text(p.name) },
                text = {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (p.bot) {
                            BotInfoSection(
                                info = p.botInfo,
                                group = true,
                                paused = !c.active,
                                screen = s,
                                onCheck = vm::checkBot,
                            )
                        }
                        if (c.admin && c.active) {
                            if (!p.bot) {
                                Option(
                                    Icons.Default.VerifiedUser,
                                    stringResource(R.string.transfer_admin),
                                ) {
                                    confirm = "admin"
                                }
                            }
                            Option(
                                Icons.Default.PersonRemove,
                                stringResource(R.string.remove_from_group),
                                danger = true,
                            ) {
                                confirm = "remove"
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { person = null }) {
                        Text(stringResource(R.string.cancel))
                    }
                },
            )
    }
    if (confirm == "title")
        AlertDialog(
            onDismissRequest = { confirm = "" },
            title = { Text(stringResource(R.string.group_name)) },
            text = { Entry(title, stringResource(R.string.name), { title = it.take(60) }) },
            confirmButton = {
                TextButton(
                    enabled = title.clean(60).isNotBlank(),
                    onClick = {
                        vm.rename(c.id, title)
                        confirm = ""
                    },
                ) {
                    Text(stringResource(R.string.save))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirm = "" }) { Text(stringResource(R.string.cancel)) }
            },
        )
    else if (confirm.isNotBlank())
        AlertDialog(
            onDismissRequest = {
                confirm = ""
                person = null
            },
            title = {
                Text(
                    when (confirm) {
                        "forget" -> stringResource(R.string.confirm_forget_chat)
                        "leave" -> stringResource(R.string.confirm_leave_group)
                        "admin" ->
                            stringResource(
                                R.string.confirm_transfer_admin,
                                person?.name.orEmpty(),
                            )
                        else ->
                            stringResource(
                                R.string.confirm_remove_member,
                                person?.name.orEmpty(),
                            )
                    }
                )
            },
            text = {
                if (confirm == "leave") Text(stringResource(R.string.confirm_leave_group_body))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (confirm == "forget") vm.forget(c.id)
                        else if (confirm == "leave") vm.leave(c.id)
                        else person?.let { vm.member(c.id, it.id, confirm == "admin") }
                        confirm = ""
                        person = null
                    }
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        confirm = ""
                        person = null
                    }
                ) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
}

@Composable
internal fun Devices(vm: EchoModel, s: Screen, nav: (String) -> Unit, back: () -> Unit) {
    var unlink by remember { mutableStateOf("") }
    Form(stringResource(R.string.devices_title), back) {
        Note(stringResource(R.string.devices_intro))
        if (s.devices.none { !it.confirmed }) {
            Primary(stringResource(R.string.show_my_qr), s.devices.size < 4, Icons.Default.QrCode) {
                vm.device("")
            }
            Option(Icons.Default.QrCodeScanner, stringResource(R.string.link_new_device)) {
                nav("link")
            }
        }
        for (d in s.devices) key(d.id) {
            var history by remember { mutableStateOf(false) }
            HorizontalDivider()
            Title(d.displayLabel())
            when {
                d.offer.isNotBlank() -> {
                    Note(stringResource(R.string.device_offer_note))
                    LinkCode(d.offer)
                }
                d.code.isNotBlank() -> {
                    Text(
                        d.code,
                        Modifier.fillMaxWidth(),
                        fontWeight = FontWeight.Bold,
                        color = colors.primary,
                        fontSize = 32.sp,
                        textAlign = TextAlign.Center,
                    )
                    Note(stringResource(R.string.device_confirm_note))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(history, { history = it })
                        Text(stringResource(R.string.device_transfer_history))
                    }
                    Primary(stringResource(R.string.codes_match)) {
                        vm.manage(d.id, "confirm", history)
                    }
                }
                else -> {
                    Note(stringResource(R.string.device_link_confirmed))
                    Option(Icons.Default.Sync, stringResource(R.string.device_share_new_chats)) {
                        vm.manage(d.id, "share")
                    }
                }
            }
            TextButton(onClick = { unlink = d.id }) {
                Text(
                    stringResource(if (d.confirmed) R.string.unlink else R.string.cancel),
                    color = colors.error,
                )
            }
        }
    }
    if (unlink.isNotEmpty())
        AlertDialog(
            onDismissRequest = { unlink = "" },
            title = { Text(stringResource(R.string.confirm_unlink_title)) },
            text = { Text(stringResource(R.string.confirm_unlink_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.manage(unlink, "unlink")
                        unlink = ""
                    }
                ) {
                    Text(stringResource(R.string.unlink))
                }
            },
            dismissButton = {
                TextButton(onClick = { unlink = "" }) { Text(stringResource(R.string.back)) }
            },
        )
}
