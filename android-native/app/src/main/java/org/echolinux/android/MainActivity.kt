package org.echolinux.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model by viewModels<EchoModel>()
    private var incoming by mutableStateOf("")
    private val screenOff =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_OFF) model.lock()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        if (Build.VERSION.SDK_INT >= 30)
            window.decorView.importantForContentCapture =
                View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        if (Build.VERSION.SDK_INT >= 31) window.setHideOverlayWindows(true)
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        ContextCompat.registerReceiver(
            this,
            screenOff,
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        acceptIntent(intent)
        setContent { EchoTheme { EchoApp(model, incoming) { incoming = "" } } }
    }

    override fun onDestroy() {
        unregisterReceiver(screenOff)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        acceptIntent(intent)
    }

    private fun acceptIntent(source: Intent?) {
        val link =
            when (source?.action) {
                    Intent.ACTION_VIEW -> source.dataString
                    Intent.ACTION_SEND ->
                        if (source.type == "text/plain") source.getStringExtra(Intent.EXTRA_TEXT)
                        else null
                    else -> return
                }
                .orEmpty()
                .trim()
        source.data = null
        source.removeExtra(Intent.EXTRA_TEXT)
        if (
            link.length <= 4096 &&
                (isDeviceLink(link) || runCatching { Invites.parse(link) }.isSuccess)
        )
            incoming = link
    }

    override fun onStart() {
        super.onStart()
        Presence.open(this)
        if (!model.screen.value.needsUnlock) model.calls.foreground(true)
        model.foreground(true)
    }

    override fun onStop() {
        if (!isChangingConfigurations) {
            Presence.visible = false
            model.calls.foreground(false)
        }
        model.foreground(false, isChangingConfigurations)
        super.onStop()
    }
}

@Composable
internal fun EchoApp(vm: EchoModel, incoming: String, consumed: () -> Unit) {
    // Observing the lock also while stopped disposes any open dialog,
    // photo, microphone, and in-memory draft as soon as the vault closes.
    val s by vm.screen.collectAsState()
    val covered by vm.covered.collectAsState()
    if (covered) {
        Surface(Modifier.fillMaxSize(), color = colors.background) {}
        return
    }
    if (s.needsUnlock) {
        UnlockScreen(vm, s.authFailed)
        return
    }
    Session(vm, s, incoming, consumed)
}

@Composable
private fun Session(vm: EchoModel, s: Screen, incoming: String, consumed: () -> Unit) {
    val call by vm.calls.state.collectAsStateWithLifecycle()
    val searchMatches by vm.searchMatches.collectAsState()
    val ctx = LocalContext.current
    val resources = LocalResources.current
    var photo by remember { mutableStateOf<UiEvent.Photo?>(null) }
    val voice = remember { Voice(ctx.applicationContext) }
    val host = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var page by rememberSaveable { mutableStateOf("list") }
    var link by remember { mutableStateOf("") }
    val id = page.substringAfter('/', "")
    val c = s.chats.find { it.id == id }
    fun go(next: String) {
        if (next != "join" && next != "link") link = ""
        page = next
    }
    fun back() =
        go(
            when (page.substringBefore('/')) {
                "info",
                "invite" -> "chat/$id"
                "devices",
                "push" -> "settings"
                "licenses" -> if (id.isEmpty()) "settings" else "licenses"
                "link" -> "devices"
                else -> "list"
            }
        )
    fun openLink(value: String) {
        link = value
        page = if (link.contains("#l=")) "link" else "join"
    }
    LaunchedEffect(incoming, s.started) {
        if (incoming.isNotEmpty() && s.started) {
            openLink(incoming)
            consumed()
        }
    }
    LaunchedEffect(page, s.started) {
        if (s.started) vm.read(if (page.startsWith("chat/")) id else "")
    }
    LaunchedEffect(vm) {
        vm.events.collect { event ->
            when (event) {
                is UiEvent.Open -> go(event.page)
                is UiEvent.Error -> scope.launch { host.showSnackbar(event.notice.format(resources)) }
                is UiEvent.Photo -> photo = event
                is UiEvent.Audio ->
                    runCatching { voice.play(event.bytes, event.uid) }
                        .onFailure {
                            scope.launch {
                                host.showSnackbar(
                                    resources.getString(R.string.error_audio_playback)
                                )
                            }
                        }
            }
        }
    }
    DisposableEffect(Unit) { onDispose { voice.close() } }
    BackHandler(enabled = s.started && page != "list") { back() }
    Surface(
        Modifier.fillMaxSize(),
        color = if (page.startsWith("chat/")) colors.surface else colors.background,
    ) {
        Box(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Box(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
                when {
                    !s.loaded -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                    s.locked ->
                        Text(
                            stringResource(R.string.error_profile_open),
                            Modifier.align(Alignment.Center).padding(26.dp),
                            color = colors.error,
                        )
                    !s.started -> Welcome(s, vm::start)
                    page == "create" -> CreateScreen(vm, ::go, ::back)
                    page == "join" || page == "link" ->
                        JoinScreen(link, page == "link", vm, s, ::back)
                    page == "devices" -> Devices(vm, s, ::go, ::back)
                    page == "settings" ->
                        Settings(vm, s, ::go, ::back) {
                            Option(
                                Icons.Default.Notifications,
                                stringResource(R.string.notifications),
                                stringResource(
                                    when {
                                        s.push.enabled -> R.string.notifications_via_google_play
                                        s.push.expecting -> R.string.notifications_waiting
                                        else -> R.string.notifications_off
                                    }
                                ),
                            ) {
                                go("push")
                            }
                        }
                    page == "push" -> PushSettings(s, vm, ::back)
                    page.startsWith("licenses") -> Licenses(id, ::go, ::back)
                    c != null && page.startsWith("invite/") -> InvitationScreen(c, ::back)
                    c != null && page.startsWith("info/") ->
                        Info(vm, s, c, ::back, openJoin = { go("join") }) {
                            if (s.push.enabled)
                                NotifyChoice(
                                    c.copy(title = stringResource(R.string.notifications)),
                                    s.push,
                                    vm,
                                )
                        }
                    c != null && page.startsWith("chat/") ->
                        key(id) {
                            Conversation(vm, s, c, voice, ::go, ::openLink, ::back) { video ->
                                vm.calls.dial(c, video)
                            }
                        }
                    else ->
                        Column(Modifier.fillMaxSize()) {
                            Box(Modifier.weight(1f).fillMaxWidth()) {
                                if (page == "posts") PostsScreen(vm, s, ::go)
                                else ChatList(s, ::go, searchMatches, vm::search)
                            }
                            NavigationBar(containerColor = colors.surface) {
                                NavigationBarItem(
                                    selected = page != "posts",
                                    onClick = { go("list") },
                                    icon = { Icon(Icons.Default.ChatBubbleOutline, null) },
                                    label = { Text(stringResource(R.string.tab_chats)) },
                                )
                                NavigationBarItem(
                                    selected = page == "posts",
                                    onClick = { go("posts") },
                                    icon = {
                                        BadgedBox(
                                            badge = {
                                                if (s.newPosts) Badge()
                                            }
                                        ) {
                                            Icon(Icons.Default.DynamicFeed, null)
                                        }
                                    },
                                    label = { Text(stringResource(R.string.posts_title)) },
                                )
                            }
                        }
                }
            }
            // A write error must never cover the draft or the retry button.
            SnackbarHost(
                host,
                if (s.started && page.startsWith("chat/"))
                    Modifier.align(Alignment.TopCenter).padding(top = 64.dp)
                else Modifier.align(Alignment.BottomCenter),
            )
            photo?.let { Photo(it) { photo = null } }
            call?.let { CallScreen(it, vm.calls) }
        }
    }
}
