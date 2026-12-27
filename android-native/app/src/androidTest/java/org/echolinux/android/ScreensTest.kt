package org.echolinux.android

import android.content.ClipboardManager
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import java.io.File
import java.security.interfaces.ECPublicKey
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The test profile is unreachable from production, and has no relay URLs. */
class ScreensTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun model(
        seed: Account,
        source: CatalogSource? = null,
        tor: TorClient = NativeTor,
    ): EchoModel {
        val app = compose.activity.application
        app.deleteDatabase("screens.db")
        Vault(app, "screens.db").use { it.commit(seed) }
        return ViewModelProvider(
            compose.activity,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    EchoModel(
                        app,
                        "screens.db",
                        emptyList(),
                        source = source,
                        tor = tor,
                    )
                        as T
            },
        )[EchoModel::class.java]
    }

    private fun open(
        seed: Account,
        incoming: String = "",
        source: CatalogSource? = null,
        tor: TorClient = NativeTor,
    ): EchoModel {
        val vm = model(seed, source, tor)
        vm.foreground(true)
        compose.setContent { EchoTheme { EchoApp(vm, incoming, {}) } }
        compose.waitUntil(8000) { vm.screen.value.loaded }
        return vm
    }

    private fun shot(name: String) {
        compose.waitForIdle()
        val b = compose.onRoot().captureToImage().asAndroidBitmap()
        File(compose.activity.cacheDir, "$name.png").outputStream().use {
            b.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    private fun str(@StringRes id: Int, vararg args: Any) =
        if (args.isEmpty()) compose.activity.getString(id) else compose.activity.getString(id, *args)

    private fun visible(t: String) =
        compose.waitUntil(10000) {
            compose.onAllNodesWithText(t).fetchSemanticsNodes().isNotEmpty()
        }

    private fun visible(@StringRes id: Int) = visible(str(id))

    private fun tap(t: String) {
        visible(t)
        compose.onNodeWithText(t).performClick()
    }

    private fun tap(@StringRes id: Int) = tap(str(id))

    /** Opens the same profile next to the model. */
    private fun database(check: (EchoDb) -> Unit) {
        val ctx = compose.activity.application
        val password = ProfileKeys(ctx, "screens.db").read(false)
        val db =
            androidx.room.Room.databaseBuilder(ctx, EchoDb::class.java, "screens.db")
                .openHelperFactory(EncryptedHelper(password))
                .setJournalMode(androidx.room.RoomDatabase.JournalMode.TRUNCATE)
                .build()
        try {
            check(db)
        } finally {
            db.close()
            password.fill(0)
        }
    }

    @Test
    fun smallScreenShowsConnectionWithoutScrolling() {
        var selection: Pair<String, String>? = null
        compose.setContent {
            EchoTheme {
                Box(Modifier.requiredSize(360.dp, 560.dp)) {
                    Welcome(Screen()) { n, mode -> selection = n to mode }
                }
            }
        }
        val connect = compose.onNodeWithText(str(R.string.connect_via_tor))
        connect.assertIsDisplayed().assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextInput("Оля")
        connect.assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals("Оля" to "tor", selection) }
    }

    @Test
    fun onboardingAndGroup() {
        val vm = open(Account())
        visible(R.string.welcome_name_title)
        shot("welcome")
        compose.onNode(hasSetTextAction()).performTextInput("Ника")
        // The keyboard can cover this option.
        compose.onNodeWithText(str(R.string.mode_direct)).performScrollTo().performClick()
        compose.onNodeWithText(str(R.string.connect_directly)).performScrollTo().performClick()
        visible(R.string.empty_chats_title)
        shot("first")
        tap(R.string.create_chat)
        tap(R.string.chat_type_group)
        compose.onNode(hasSetTextAction()).performTextInput("Прогулки")
        tap(R.string.create_invitation)
        visible(R.string.invite_to_group)
        assertTrue(vm.screen.value.chats.single().invite.startsWith(Wire.BASE))
        compose.onNodeWithText(str(R.string.go_to_chat)).performScrollTo().performClick()
        visible(R.string.show_invitation)
    }

    @Test
    fun acceptsInviteQueuesReplyAndRestores() {
        val author = Account().apply { profile("Анна", "clear") }
        val original = author.newDirect("Яна")
        val hello = author.outbox().single()
        author.ack(hello.s("id"))
        val vm = open(Account().apply { profile("Яна", "clear") }, original.s("link"))
        tap(R.string.connect_directly)
        visible(R.string.accept_invitation)
        assertTrue(vm.screen.value.chats.isEmpty())
        compose.onNodeWithText(str(R.string.accept_invitation)).performScrollTo().performClick()
        visible("Анна")
        compose.onNode(hasSetTextAction()).performTextInput("Я здесь")
        compose.onNodeWithContentDescription(str(R.string.send)).performClick()
        visible("Я здесь")
        compose.onNodeWithContentDescription(str(R.string.delivery_queued)).assertExists()
        val account = Vault(compose.activity, "screens.db").use { it.read() }
        val request = account.outbox().single()
        assertTrue(author.incoming(request))
        account.ack(request.s("id"))
        account.incoming(hello)
        account.incoming(author.outbox().single())
        assertTrue(author.incoming(account.outbox().single()))
        assertEquals("Я здесь", original.history().single().s("text"))
        assertEquals(original.o("state").s("number"), account.chats.single().o("state").s("number"))
    }

    @Test
    fun onionOnlyInvitationNeedsTor() {
        val author = Account().apply { profile("Анна", "tor") }
        val data = author.newDirect("Яна").s("link").substringAfter("#i=").unUrl()
        data[33] = 0x18
        val link = Wire.BASE + "#i=" + data.url64()
        val vm = open(Account().apply { profile("Яна", "clear") }, link)
        tap(R.string.connect_directly)
        visible(R.string.invite_needs_tor)
        compose.onNodeWithText(str(R.string.accept_invitation)).assertDoesNotExist()
        // The dialog explains what stops, and nothing changes without it.
        compose.onNodeWithText(str(R.string.connect_via_tor)).performScrollTo().performClick()
        visible(R.string.turn_on_tor_body)
        shot("turn-on-tor")
        tap(R.string.cancel)
        compose.waitForIdle()
        assertEquals("clear", vm.screen.value.net)
        compose.onNodeWithText(str(R.string.connect_via_tor)).performScrollTo().performClick()
        visible(R.string.turn_on_tor_title)
        val confirm = hasText(str(R.string.connect_via_tor)) and hasAnyAncestor(isDialog())
        compose.onNode(confirm).performClick()
        compose.waitUntil(20000) { vm.screen.value.net == "tor" }
        visible(R.string.accept_invitation)
        compose.onNodeWithText(str(R.string.invite_needs_tor)).assertDoesNotExist()
        compose.onNodeWithText(str(R.string.accept_invitation)).performScrollTo().performClick()
        compose.waitUntil(8000) { vm.screen.value.chats.singleOrNull()?.net == "tor" }
        // The same link leads to the same chat.
        val chat = vm.screen.value.chats.single().id
        vm.start("Яна", "clear")
        compose.waitUntil(20000) { vm.screen.value.net == "clear" }
        assertFalse(vm.screen.value.chats.single().active)
        vm.accept(link)
        compose.waitForIdle()
        assertEquals(chat, vm.screen.value.chats.single().id)
    }

    @Test
    fun failedModeSwitchKeepsTheConnection() {
        val vm = open(Account().apply { profile("Анна", "clear") })
        tap(R.string.connect_directly)
        visible(R.string.empty_chats_title)
        compose.waitUntil(8000) { vm.screen.value.canCheckBots }
        database { db ->
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_mode BEFORE INSERT ON parts BEGIN SELECT RAISE(ABORT,'test'); END"
            )
            val notices = CopyOnWriteArrayList<Int>()
            val scope = CoroutineScope(Dispatchers.Unconfined)
            scope.launch {
                vm.events.collect { notices.add(((it as UiEvent.Error).notice as UiText.Resource).id) }
            }
            try {
                vm.start("Анна", "tor")
                compose.waitUntil(20000) { R.string.error_profile_start in notices }
                compose.waitUntil(8000) { vm.screen.value.canCheckBots }
                assertEquals("clear", vm.screen.value.net)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun torCallRequiresConfirmation() {
        val a = Account().apply { profile("Яна", "tor") }
        val b = Account().apply { profile("Оля", "tor") }
        val c = a.newDirect("Оля")
        b.accept(c.s("link"))
        a.incoming(b.outbox().single())
        val ctl =
            CallController(
                compose.activity.application,
                { _, _ -> fail("Unexpected signal") },
                { fail("Unexpected media error") },
                ice = { throw AssertionError("STUN before consent") },
            )
        val room = a.project().chats.single()
        compose.runOnUiThread { ctl.dial(room, true) }
        compose.setContent {
            EchoTheme {
                val view = ctl.state.collectAsState().value
                if (view != null) CallScreen(view, ctl)
            }
        }
        visible(R.string.call_outside_tor_title)
        compose.onNodeWithText("STUN", substring = true).assertExists()
        tap(R.string.cancel)
        compose.waitUntil(5000) { ctl.state.value == null }
    }

    @Test
    fun failedWriteLeavesDraftAndAllowsSingleRetry() {
        val seed = Account().apply { profile("Анна", "clear") }
        seed.newGroup("Сохранение")
        val vm = open(seed)
        tap(R.string.connect_directly)
        tap("Сохранение")
        database { db ->
            val sql = db.openHelper.writableDatabase
            sql.execSQL(
                "CREATE TRIGGER fail_composer BEFORE INSERT ON history BEGIN SELECT RAISE(ABORT,'test'); END"
            )
            compose.onNode(hasSetTextAction()).performTextInput("Оставить текст")
            compose.onNodeWithContentDescription(str(R.string.send)).performClick()
            visible(R.string.error_storage_write)
            compose.onNode(hasSetTextAction()).assertTextContains("Оставить текст")
            assertTrue(vm.screen.value.chats.single().messages.isEmpty())
            sql.execSQL("DROP TRIGGER fail_composer")
            compose.onNodeWithContentDescription(str(R.string.send)).assertIsEnabled().performClick()
            compose.waitUntil(8000) { vm.screen.value.chats.single().messages.size == 1 }
            compose.onNodeWithContentDescription(str(R.string.delivery_queued)).assertExists()
            compose.onNode(hasSetTextAction()).assertTextContains("")
            assertEquals(
                "Оставить текст",
                ProfileStore(db).read().chats.single().history().single().s("text"),
            )
        }
    }

    @Test
    fun failedPushWriteReportsOnlyStorage() {
        val vm = open(Account().apply { profile("Анна", "clear") })
        val vapid = P256.raw(P256.generate().public as ECPublicKey).url64()
        val catalog =
            obj(
                "watchers" to arr(pushNode("Alpha")),
                "gateways" to arr(pushNode("Beta").put("vapid", vapid)),
            )
        val notices = CopyOnWriteArrayList<Int>()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        scope.launch {
            vm.events.collect { notices.add(((it as UiEvent.Error).notice as UiText.Resource).id) }
        }
        try {
            database { db ->
                db.openHelper.writableDatabase.execSQL(
                    "CREATE TRIGGER fail_push BEFORE INSERT ON parts BEGIN SELECT RAISE(ABORT,'test'); END"
                )
                vm.enablePush("{}")
                vm.enablePush(catalog.toString())
                vm.notifyChat("", true) // fails as well, and shows that the calls above are over
                compose.waitUntil(8000) { R.string.error_action_failed in notices }
            }
            assertEquals(
                listOf(
                    R.string.error_push_catalog,
                    R.string.error_storage_write,
                    R.string.error_action_failed,
                ),
                notices.toList(),
            )
        } finally {
            scope.cancel()
        }
    }

    /** Tor starts, but every connection fails. */
    private class DeadTor : TorClient {
        @Volatile var progress = 40
        @Volatile var session = 0L
        val opened = CopyOnWriteArrayList<Pair<String, Int>>()

        override fun start(root: String): TorClient.Status = status(++session)

        override fun status(session: Long) = TorClient.Status(session, progress, 0)

        override fun stop(session: Long) {}

        override fun open(session: Long, host: String, port: Int): Long {
            opened += host to port
            return 0
        }

        override fun connect(stream: Long, timeout: Int) = TorClient.FAILED

        override fun read(stream: Long, bytes: ByteArray, offset: Int, length: Int, timeout: Int) =
            TorClient.FAILED

        override fun write(stream: Long, bytes: ByteArray, offset: Int, length: Int) =
            TorClient.FAILED

        override fun shutdown(stream: Long, output: Boolean) {}

        override fun close(stream: Long) {}
    }

    // The keys are for tests only, see PushCatalogTest.kt. Nothing opens these addresses.
    private val source =
        CatalogSource(
            listOf("https://one.invalid/list", "https://two.invalid/list"),
            listOf(
                "gbFQ11tQeYHAdgVOimYGMcjBAV6bcmMT6gc2i3M9VRc",
                "STxMpbO3cpuVfGpviz6i34a75OyQEyKxM-VCtrhs5kY",
            ),
        )

    private fun forgetCatalog() {
        val ctx = compose.activity.application
        File(ctx.noBackupFilesDir, "push-catalog").delete()
        ctx.deleteSharedPreferences("push-catalog")
        Registration(ctx).unregister()
    }

    private fun openNotifications() {
        tap(R.string.connect_directly)
        compose.onNodeWithContentDescription(str(R.string.settings)).performClick()
        compose.onNodeWithText(str(R.string.notifications)).performScrollTo().performClick()
    }

    @Test
    fun notificationsWaitForTheSignedList() {
        forgetCatalog()
        grantTestPermission(android.Manifest.permission.POST_NOTIFICATIONS)
        val tor = DeadTor()
        try {
            val vm = open(Account().apply { profile("Анна", "clear") }, source = source, tor = tor)
            openNotifications()
            val enable = compose.onNodeWithText(str(R.string.push_enable_google))
            enable.performScrollTo().performClick()
            visible(R.string.push_list_loading)
            shot("push-loading")
            assertTrue(tor.session > 0) // in direct mode
            assertTrue(tor.opened.isEmpty())
            tor.progress = 100
            visible(R.string.push_list_failed)
            shot("push-failed")
            assertEquals(source.addresses.size, tor.opened.size)
            assertTrue(tor.opened.all { it.first.endsWith(".invalid") && it.second == 443 })
            assertTrue(Registration(compose.activity).expected)
            tap(R.string.push_disable)
            compose.waitUntil(5000) { !vm.screen.value.push.expecting }
            assertFalse(Registration(compose.activity).expected)
        } finally {
            forgetCatalog()
        }
    }

    @Test
    fun emptySignedListIsNotAnError() {
        forgetCatalog()
        val ctx = compose.activity.application
        try {
            // The same as backup-2-empty.signed, which services/push/internal/lists checks.
            val file =
                "echo-push-catalog 1\nversion 2\nkey ${source.keys[1]}\nsignature " +
                    "x5aZ4OdcA0FoDGCVI9cI5nghFwn9ejNkW91AIcOwpgzxOKVemTyDXm9BzlQJgtMx" +
                    "-cbGZmXKZO18oHlRmO-7Cw\n\n{\"watchers\":[],\"gateways\":[]}"
            CatalogFile(ctx).apply {
                write(file.toByteArray())
                plan = now() + 3600000 to 0
            }
            Registration(ctx).expect(true)
            val tor = DeadTor()
            val vm = open(Account().apply { profile("Анна", "clear") }, source = source, tor = tor)
            openNotifications()
            visible(R.string.push_list_empty)
            shot("push-empty")
            compose.onNodeWithText(str(R.string.push_refresh_connection)).assertExists()
            assertFalse(vm.screen.value.push.enabled)
            Thread.sleep(4000)
            assertEquals(0L, tor.session) // the next check is not due yet
        } finally {
            forgetCatalog()
        }
    }

    @Test
    fun noteAboutOwnersDependsOnWhereTheServersComeFrom() {
        val vm = model(Account().apply { profile("Анна", "clear") })
        var push by mutableStateOf(PushView())
        compose.setContent { EchoTheme { PushSettings(Screen(push = push), vm) {} } }
        fun expect(@StringRes shown: Int) {
            for (id in listOf(R.string.push_echo_list_note, R.string.push_operators_note)) {
                val note = compose.onNodeWithText(str(id))
                if (id == shown) note.assertExists() else note.assertDoesNotExist()
            }
        }
        fun change(next: PushView) = compose.runOnIdle { push = next }
        expect(R.string.push_operators_note) // only a catalog of the user is possible
        change(PushView(available = true))
        expect(R.string.push_echo_list_note)
        val catalog = compose.onNode(hasSetTextAction())
        catalog.performTextInput("{}")
        expect(R.string.push_operators_note)
        catalog.performTextClearance()
        expect(R.string.push_echo_list_note)
        change(PushView(enabled = true, available = true, ours = true))
        expect(R.string.push_echo_list_note)
        change(PushView(enabled = true, available = true))
        expect(R.string.push_operators_note)
    }

    @Test
    fun silentServersOfTheUserAreNamed() {
        val vm = model(Account().apply { profile("Анна", "clear") })
        compose.waitUntil(8000) { vm.screen.value.loaded } // or it disturbs the next test
        val chats = mapOf("a" to PushState.SILENT, "b" to PushState.SILENT)
        val dead = PushView(enabled = true, status = "ready", waiting = 2, silent = 2, chats = chats)
        var push by mutableStateOf(dead)
        compose.setContent { EchoTheme { PushSettings(Screen(push = push), vm) {} } }
        fun expect(@StringRes shown: Int) {
            compose.waitForIdle()
            for (id in listOf(R.string.push_status_silent_catalog, R.string.push_status_silent)) {
                val note = compose.onNodeWithText(str(id))
                if (id == shown) note.assertExists() else note.assertDoesNotExist()
            }
        }
        expect(R.string.push_status_silent_catalog)
        compose.runOnIdle { push = dead.copy(ours = true) }
        expect(R.string.push_status_silent)
        // The servers answer, only not for this chat.
        compose.runOnIdle { push = dead.copy(silent = 1) }
        expect(R.string.push_status_silent)
    }

    @Test
    fun copiedTextIsMarkedAsSensitive() {
        val ctx = compose.activity
        compose.runOnUiThread { copyText(ctx, "IBAN", "DE00") }
        val clip = ctx.getSystemService(ClipboardManager::class.java).primaryClipDescription!!
        assertTrue(clip.extras.getBoolean("android.content.extra.IS_SENSITIVE"))
    }

    @Test
    fun changedVerifiedRosterBlocksSendingUntilCompared() {
        val seed = Account().apply { profile("Анна", "clear") }
        val c = seed.newGroup("Близкие")
        c.put("verified", true)
        val b = Account().apply { profile("Борис", "clear") }
        b.accept(seed.createInvite(c))
        seed.incoming(b.outbox().single())
        val vm = open(seed)
        tap(R.string.connect_directly)
        tap("Близкие")
        visible(R.string.action_verify_new_code)
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.onNodeWithContentDescription(str(R.string.audio_call)).assertDoesNotExist()
        tap(R.string.action_verify_new_code)
        compose.onNodeWithText(str(R.string.codes_match)).performScrollTo().performClick()
        compose.waitUntil(8000) { vm.screen.value.chats.single().verified }
        compose.onNodeWithContentDescription(str(R.string.back)).performClick()
        compose.onNode(hasSetTextAction()).assertExists()
        compose.onNodeWithContentDescription(str(R.string.audio_call)).assertExists()
    }

    @Test
    fun expiredKeysShowsNoticeAndOpensJoin() {
        val admin = Account().apply { profile("Анна", "clear") }
        val room = admin.newGroup("Старая группа")
        val member = Account().apply { profile("Борис", "clear") }
        val memberRoom = member.accept(admin.createInvite(room))
        admin.outbox().forEach { admin.ack(it.s("id")) }
        admin.incoming(member.outbox().single())
        val welcome = admin.outbox().first { Wire.destination(it) in member.subscriptions() }
        member.incoming(welcome)
        admin.outbox().forEach { admin.ack(it.s("id")) }
        repeat(5) {
            admin.renew(room)
            admin.outbox().forEach { admin.ack(it.s("id")) }
        }
        admin.send(room, "Эпоха +5")
        member.incoming(admin.outbox().single())
        member.maintainChat(memberRoom, now() + RECOVER_MS + 1)

        open(member)
        tap(R.string.connect_directly)
        tap("Старая группа")
        visible(R.string.open_new_invitation)
        compose.onNodeWithText(str(R.string.banner_keys_expired_group)).assertExists()
        compose.onNode(hasSetTextAction()).assertExists()
        tap(R.string.open_new_invitation)
        visible(R.string.accept_invitation)
    }

    @Test
    fun conversation() {
        val a = Account().apply { profile("Яна", "clear") }
        val b = Account().apply { profile("Анна", "clear") }
        val c = a.newDirect("Анна")
        val d = b.accept(c.s("link"))
        a.incoming(b.outbox().single())
        a.outbox().forEach { if (Wire.destination(it) in b.subscriptions()) b.incoming(it) }
        b.send(d, "Привет! Встречаемся завтра в парке?")
        a.incoming(b.outbox().last())
        a.send(c, "Да, к одиннадцати буду у пруда.")
        b.send(d, "Отлично, тогда до завтра ☀️")
        a.incoming(b.outbox().last())
        a.outbox().forEach { a.ack(it.s("id")) }
        a.newGroup("Книжный клуб")
        val vm = open(a)
        tap(R.string.connect_directly)
        visible("Анна")
        shot("list")
        tap("Анна")
        visible("Да, к одиннадцати буду у пруда.")
        compose.onNode(hasSetTextAction()).performTextInput("До встречи!")
        compose.onNodeWithContentDescription(str(R.string.send)).performClick()
        visible("До встречи!")
        compose.runOnIdle { compose.activity.currentFocus?.clearFocus() }
        compose.activity.runOnUiThread {
            androidx.core.view.WindowCompat.getInsetsController(
                    compose.activity.window,
                    compose.activity.window.decorView,
                )
                .hide(androidx.core.view.WindowInsetsCompat.Type.ime())
        }
        Thread.sleep(450)
        shot("conversation")
        compose.onNodeWithContentDescription(str(R.string.audio_call)).performClick()
        visible(R.string.call_dial_directly)
        assertTrue(vm.calls.state.value!!.waiting)
        tap(R.string.cancel)
        compose.waitUntil(5000) { vm.calls.state.value == null }
        val next = Vault(compose.activity, "screens.db").use { it.read() }
        assertTrue(vm.screen.value.chats.first().messages.last().pending)
        assertTrue(b.incoming(next.outbox().single()))
        assertEquals("До встречи!", d.history().last().s("text"))
        compose.onNodeWithContentDescription(str(R.string.chat_details)).performClick()
        visible(R.string.safety_code)
        tap(R.string.codes_match)
        visible(R.string.safety_code_verified)
    }
}
