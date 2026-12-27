package org.echolinux.android

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.platform.app.InstrumentationRegistry
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.Assert.*
import org.junit.Test

class StoreTest {
    private val ctx
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun concurrentFirstOpenUsesOneKeyAndRejectsChangedWrapper() {
        val name = "guard-" + id() + ".db"
        val file = java.io.File(ctx.noBackupFilesDir, "$name.wrap")
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        val gate = java.util.concurrent.CyclicBarrier(4)
        val first = mutableListOf<ByteArray>()
        try {
            val jobs =
                List(4) {
                    pool.submit<ByteArray> {
                        gate.await(10, java.util.concurrent.TimeUnit.SECONDS)
                        ProfileKeys(ctx, name).read(false)
                    }
                }
            for (job in jobs) first.add(job.get(20, java.util.concurrent.TimeUnit.SECONDS))
            for (key in first) assertArrayEquals(first.first(), key)
            val original = file.readBytes()
            val changed = original.copyOf()
            changed[3] = 1
            file.writeBytes(changed)
            assertTrue(runCatching { ProfileKeys(ctx, name).read(true) }.isFailure)
            assertArrayEquals(changed, file.readBytes())
            file.writeBytes(original)
            assertArrayEquals(first.first(), ProfileKeys(ctx, name).read(false))
        } finally {
            pool.shutdownNow()
            first.forEach { it.fill(0) }
            file.delete()
            val store = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            store
                .aliases()
                .asSequence()
                .filter { it.startsWith("org.echolinux.$name.wrap.") }
                .toList()
                .forEach { store.deleteEntry(it) }
        }
    }

    @Test
    fun interruptedWriteKeepsTheLastCatalog() {
        val file = java.io.File(ctx.noBackupFilesDir, "push-catalog")
        val unfinished = java.io.File("$file.new")
        fun clean() {
            file.deleteRecursively()
            unfinished.delete()
            ctx.deleteSharedPreferences("push-catalog")
        }
        clean()
        try {
            assertNull(CatalogFile(ctx).read())
            assertEquals(0L to 0, CatalogFile(ctx).plan)
            CatalogFile(ctx).write(byteArrayOf(1, 2, 3))
            CatalogFile(ctx).plan = 5L to 2
            // Echo has been killed in the middle of the next write.
            unfinished.writeBytes(byteArrayOf(9))
            assertArrayEquals(byteArrayOf(1, 2, 3), CatalogFile(ctx).read())
            CatalogFile(ctx).write(byteArrayOf(4))
            assertArrayEquals(byteArrayOf(4), CatalogFile(ctx).read())
            assertEquals(5L to 2, CatalogFile(ctx).plan)
            // A file that Echo cannot read is not the same as no file.
            file.delete()
            file.mkdir()
            java.io.File(file, "x").writeBytes(byteArrayOf(1))
            assertTrue(runCatching { CatalogFile(ctx).read() }.isFailure)
            assertTrue(runCatching { CatalogFile(ctx).write(byteArrayOf(5)) }.isFailure)
        } finally {
            clean()
        }
    }

    private inline fun EchoDb.use(block: (EchoDb) -> Unit) {
        try {
            block(this)
        } finally {
            close()
        }
    }

    private fun db(file: String, key: ByteArray): EchoDb =
        Room.databaseBuilder(ctx, EchoDb::class.java, file)
            .openHelperFactory(EncryptedHelper(key.copyOf()))
            .addMigrations(migrateToRows)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .build()

    private fun writeLegacy(file: String, key: ByteArray, value: ByteArray) {
        val config =
            SupportSQLiteOpenHelper.Configuration.builder(ctx)
                .name(file)
                .callback(
                    object : SupportSQLiteOpenHelper.Callback(1) {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            db.execSQL(
                                "CREATE TABLE snapshot (position INTEGER NOT NULL PRIMARY KEY, payload BLOB NOT NULL)"
                            )
                            db.execSQL(
                                "CREATE TABLE room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)"
                            )
                            db.execSQL(
                                "INSERT INTO room_master_table (id,identity_hash) VALUES (42,'cf31cd29c88e1cbd8efcf4cdd333cad4')"
                            )
                        }

                        override fun onUpgrade(
                            db: SupportSQLiteDatabase,
                            oldVersion: Int,
                            newVersion: Int,
                        ) = error("not expected")
                    }
                )
                .build()
        SupportOpenHelperFactory(key.copyOf()).create(config).use { helper ->
            val sql = helper.writableDatabase
            for (start in value.indices step 262144) {
                val bytes = value.copyOfRange(start, minOf(start + 262144, value.size))
                sql.execSQL(
                    "INSERT INTO snapshot(position,payload) VALUES(?,?)",
                    arrayOf(start, bytes),
                )
            }
        }
    }

    private fun fixture(run: (String, ByteArray) -> Unit) {
        System.loadLibrary("sqlcipher")
        val file = "migration-" + id() + ".db"
        val key = randomBytes(32)
        try {
            run(file, key)
        } finally {
            key.fill(0)
            ctx.deleteDatabase(file)
        }
    }

    @Test
    fun staleWriterCannotOverwriteAnotherRatchet() = fixture { file, key ->
        val a = Account().apply { profile("Анна", "tor") }
        a.newGroup("Чат")
        db(file, key).use { db ->
            val store = ProfileStore(db)
            store.commit(a)
            val stale = store.read()
            val active = store.read()
            active.send(active.chats.single(), "Сохранено")
            store.commit(active)
            stale.send(stale.chats.single(), "Старая копия")
            assertTrue(runCatching { store.commit(stale) }.isFailure)
            assertTrue(runCatching { store.commit(Account()) }.isFailure)
            assertEquals("Сохранено", store.read().chats.single().history().single().s("text"))
        }
    }

    @Test
    fun wrongDatabaseKeyLeavesOriginalFileAndProfileUntouched() = fixture { file, key ->
        db(file, key).use { db ->
            val a = Account().apply { profile("Кира", "tor") }
            ProfileStore(db).commit(a)
        }
        val original = ctx.getDatabasePath(file).readBytes()
        db(file, randomBytes(32)).use { db ->
            assertTrue(runCatching { ProfileStore(db).read() }.isFailure)
        }
        assertArrayEquals(original, ctx.getDatabasePath(file).readBytes())
        db(file, key).use { db -> assertEquals("Кира", ProfileStore(db).read().name) }
    }

    @Test
    fun archivedDeletionAndLargeFutureQueueSurviveColdStart() = fixture { file, key ->
        val a = Account().apply { profile("Анна", "tor") }
        val b = Account().apply { profile("Борис", "tor") }
        val c = a.newGroup("Чат")
        b.accept(a.createInvite(c))
        a.outbox().forEach { a.ack(it.s("id")) }
        a.incoming(b.outbox().single())
        b.incoming(a.outbox().first())
        a.outbox().forEach { a.ack(it.s("id")) }
        a.renew(c)
        val update = a.outbox().single()
        a.ack(update.s("id"))
        val events =
            List(100) { i ->
                a.send(c, "Пакет $i")
                a.outbox().single().also { a.ack(it.s("id")) }
            }
        db(file, key).use { db ->
            val store = ProfileStore(db)
            store.commit(b)
            var account = b
            for (event in events.reversed()) {
                account = account.candidate()
                account.incoming(event)
                account.chats.single().a("future").objects().last().put("at", now() - 60000)
                store.commit(account)
            }
        }
        val first = c.history().first().s("uid")
        db(file, key).use { db ->
            val store = ProfileStore(db)
            val next = store.read().candidate()
            assertEquals(100, next.chats.single().a("future").length())
            next.incoming(update)
            assertEquals(100, next.chats.single().history().size)
            store.commit(next)
            val trial = store.read().candidate()
            assertEquals(WINDOW, trial.chats.single().history().size)
            a.change(c, first, "del")
            trial.incoming(a.outbox().single())
            store.commit(trial)
        }
        db(file, key).use { db ->
            val restored = ProfileStore(db).read()
            val room = restored.chats.single()
            assertTrue(restored.older(room))
            assertEquals(100, room.history().size)
            assertTrue(restored.line(room, first)!!.optBoolean("deleted"))
            assertFalse(restored.line(room, first)!!.has("text"))
            assertFalse(restored.incoming(events.first()))
        }
    }

    @Test
    fun migrationKeepsTenThousandMessagesQueueAndRatchet() = fixture { file, key ->
        val a = Account().apply { profile("Анна", "tor") }
        val c = a.newGroup("Чат")
        val b = Account().apply { profile("Борис", "tor") }
        val d = b.accept(a.createInvite(c))
        a.outbox().forEach { a.ack(it.s("id")) }
        a.incoming(b.outbox().single())
        b.incoming(a.outbox().first())
        a.outbox().forEach { a.ack(it.s("id")) }
        val me = Mls.self(c.o("state"))
        val first = me.s("id") + ":1"
        repeat(9999) { i ->
            val mid = (i + 1).toString(16)
            c.a("messages")
                .put(
                    obj(
                        "uid" to (me.s("id") + ":" + mid),
                        "id" to mid,
                        "person" to me.s("person"),
                        "sender" to "Анна",
                        "mine" to true,
                        "text" to "Приватная история " + i,
                        "ts" to 1000L + i / 150,
                    )
                )
        }
        a.send(c, "В очереди до обновления")
        val event = a.outbox().single()
        val room = c.s("id")
        writeLegacy(file, key, a.persistent().bytes())
        db(file, key).use { db ->
            val store = ProfileStore(db)
            val loaded = store.read()
            assertTrue(db.storage().legacy().isEmpty())
            assertEquals(WINDOW, loaded.chat(room).history().size)
            assertTrue(room in loaded.more)
            assertEquals("Приватная история 0", loaded.line(loaded.chat(room), first)?.s("text"))
            assertEquals(event.s("id"), loaded.outbox().single().s("id"))
            assertTrue(b.incoming(loaded.outbox().single()))
            val candidate = loaded.candidate()
            val next = candidate.chat(room)
            candidate.ack(event.s("id"))
            candidate.send(next, "После обновления")
            candidate.change(next, first, "edit", "Исправлено")
            candidate.applyPayload(next, me, obj("id" to id(), "text" to "Не хранить", "x" to 60))
            store.commit(candidate)
            assertTrue(b.incoming(candidate.outbox().first()))
            assertEquals("После обновления", d.history().last().s("text"))
            val count =
                db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM history").use {
                    it.moveToFirst()
                    it.getInt(0)
                }
            assertEquals(10001, count)
        }
        db(file, key).use { db ->
            val store = ProfileStore(db)
            val a2 = store.read()
            val chat = a2.chat(room)
            assertEquals("Исправлено", a2.line(chat, first)?.s("text"))
            assertFalse(chat.history().any { it.s("text") == "Не хранить" })
            assertEquals(2, a2.outbox().size)
            assertTrue(a2.older(chat))
            assertEquals(WINDOW * 2, chat.history().size)
            assertEquals(WINDOW * 2, chat.history().map { it.s("uid") }.distinct().size)
            a2.forget(chat)
            store.commit(a2)
            assertTrue(store.read().chats.isEmpty())
            assertNull(store.find(room, first))
        }
        assertFalse(
            ctx.getDatabasePath(file).readBytes().decodeToString().contains("Приватная история")
        )
    }

    @Test
    fun interruptedImportKeepsLegacyPagesAndNextAttemptSucceeds() = fixture { file, key ->
        val a = Account().apply { profile("Анна", "tor") }
        a.send(a.newDirect("Борис"), "В очереди")
        writeLegacy(file, key, a.persistent().bytes())
        db(file, key).use { db ->
            db.openHelper.writableDatabase.execSQL(
                "CREATE TEMP TRIGGER fail_import BEFORE INSERT ON history BEGIN SELECT RAISE(ABORT,'interrupted'); END"
            )
            assertTrue(runCatching { ProfileStore(db).read() }.isFailure)
            assertTrue(db.storage().legacy().isNotEmpty())
            assertTrue(db.storage().parts("root").isEmpty())
        }
        db(file, key).use { db ->
            val store = ProfileStore(db)
            val loaded = store.read()
            assertEquals("В очереди", loaded.chats.single().history().single().s("text"))
            assertTrue(db.storage().legacy().isEmpty())
            val b = Account().apply { profile("Борис", "tor") }
            b.accept(loaded.chats.single().s("link"))
            loaded.incoming(b.outbox().single())
            store.commit(loaded)
            val reopened = store.read()
            assertFalse(reopened.chats.single().history().single().has("pending"))
        }
    }

    @Test
    fun partialWriteRollsBackRatchetAndOutboxAndDoesNotPoisonCache() = fixture { file, key ->
        val a = Account().apply { profile("Вера", "tor") }
        val c = a.newGroup("Чат")
        db(file, key).use { db ->
            val store = ProfileStore(db)
            store.commit(a)
            val candidate = a.candidate()
            candidate.send(candidate.chats.single(), "Вместе")
            db.openHelper.writableDatabase.execSQL(
                "CREATE TEMP TRIGGER fail_write BEFORE INSERT ON history BEGIN SELECT RAISE(ABORT,'interrupted'); END"
            )
            assertTrue(runCatching { store.commit(candidate) }.isFailure)
            val verify = ProfileStore(db).read()
            assertEquals(c.o("state").s("snapshot"), verify.chats.single().o("state").s("snapshot"))
            assertTrue(verify.outbox().isEmpty())
            assertTrue(verify.chats.single().history().isEmpty())
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_write")
            store.commit(candidate)
            val reloaded = store.read()
            assertEquals("Вместе", reloaded.chats.single().history().single().s("text"))
            assertEquals(1, reloaded.outbox().size)
        }
    }

    private val EchoDb.sql
        get() = openHelper.writableDatabase

    private fun EchoDb.postRows() =
        sql.query("SELECT DISTINCT part FROM parts WHERE part LIKE 'post/%'").use { rows ->
            buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
        }

    /** Logs the posts that a commit writes or removes. */
    private fun EchoDb.watchPosts() {
        sql.execSQL("CREATE TEMP TABLE touched (part TEXT NOT NULL)")
        for ((event, row) in listOf("INSERT" to "NEW", "DELETE" to "OLD")) sql.execSQL(
            "CREATE TEMP TRIGGER watch_$event AFTER $event ON parts WHEN $row.part LIKE 'post/%' " +
                "BEGIN INSERT INTO touched VALUES($row.part); END"
        )
    }

    private fun EchoDb.touchedPosts(): Set<String> {
        val parts =
            sql.query("SELECT part FROM touched").use { rows ->
                buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
            }
        sql.execSQL("DELETE FROM touched")
        return parts
    }

    private class Feed {
        val a = Account().apply { profile("Анна", "tor") }
        val b = Account().apply { profile("Борис", "tor") }
        val c = a.newGroup("Чат")
        val d = b.accept(a.createInvite(c))
        val room = c.s("id")

        init {
            a.outbox().forEach { a.ack(it.s("id")) }
            a.incoming(b.outbox().single())
            b.incoming(a.outbox().first())
            a.outbox().forEach { a.ack(it.s("id")) }
            b.outbox().forEach { b.ack(it.s("id")) }
        }

        fun fromBoris(action: Account.() -> Unit): Obj {
            b.action()
            return b.outbox().single().also { b.ack(it.s("id")) }
        }

        fun row(uid: String) = "post/$room/$uid"
    }

    private fun Account.post(uid: String) = chats.single().posts().single { it.s("uid") == uid }

    @Test
    fun postsOfAnOlderVersionMoveToTheirOwnRows() = fixture { file, key ->
        val feed = Feed()
        val a = feed.a
        val room = feed.room
        // Large enough for several pages in the old record.
        val thumb = "data:image/jpeg;base64," + "A".repeat(50_000)
        repeat(6) { a.incoming(feed.fromBoris { sendPost(feed.d, "Пост $it", "news", false) }) }
        for (post in feed.c.posts()) post.put("thumb", thumb)
        val own = a.sendPost(feed.c, "Свой", "news", shareable = false)
        val event = a.outbox().single().s("id")
        val uids = feed.c.posts().map { it.s("uid") }
        val expected = feed.c.posts().map { it.toString() }
        db(file, key).use { db ->
            ProfileStore(db).commit(a)
            assertEquals(uids.map(feed::row).toSet(), db.postRows())
            // Restore the layout of the older version.
            val name = "chat/$room"
            val pages = db.storage().parts(name)
            val chat = Obj(pages.map { it.payload }.reduce(ByteArray::plus).decodeToString())
            assertEquals(uids, chat.a("posts").strings())
            val old = chat.put("posts", feed.c.a("posts")).bytes()
            db.runInTransaction {
                db.sql.execSQL("DELETE FROM parts WHERE part LIKE 'post/%'")
                db.storage().dropPart(name)
                for (start in old.indices step 262144) db.storage().insert(
                    Part(name, start, old.copyOfRange(start, minOf(start + 262144, old.size)))
                )
            }
            assertTrue(db.storage().parts(name).size > 1)
        }
        db(file, key).use { db ->
            val store = ProfileStore(db)
            val loaded = store.read()
            assertEquals(expected, loaded.chats.single().posts().map { it.toString() })
            assertTrue(db.postRows().isEmpty())
            val next = loaded.candidate()
            next.postAction(next.chat(room), uids[0], "post-take", "funny")
            // A crash in the middle keeps the old record.
            db.sql.execSQL(
                "CREATE TEMP TRIGGER fail_move BEFORE INSERT ON parts WHEN NEW.part = '${feed.row(uids[3])}' BEGIN SELECT RAISE(ABORT,'interrupted'); END"
            )
            assertTrue(runCatching { store.commit(next) }.isFailure)
            assertTrue(db.postRows().isEmpty())
            val intact = ProfileStore(db).read().chats.single()
            assertEquals(expected, intact.posts().map { it.toString() })
            db.sql.execSQL("DROP TRIGGER fail_move")
            store.commit(next)
            assertEquals(uids.map(feed::row).toSet(), db.postRows())
            assertTrue(db.storage().parts("chat/$room").sumOf { it.payload.size } < 100_000)
        }
        fun step(action: (Account) -> Unit, check: (Account) -> Unit) =
            db(file, key).use { db ->
                val store = ProfileStore(db)
                val next = store.read().candidate()
                action(next)
                store.commit(next)
                val reloaded = ProfileStore(db).read()
                assertEquals(uids, reloaded.chats.single().posts().map { it.s("uid") })
                check(reloaded)
            }
        step({ assertTrue(it.ack(event)) }) {
            assertEquals("funny", it.post(uids[0]).o("takes").let { t -> t.s(t.keys().next()) })
            assertFalse(it.post(own).has("event"))
        }
        val deletion = feed.fromBoris { postAction(feed.d, uids[1], "post-del") }
        step({ assertTrue(it.incoming(deletion)) }) {
            assertTrue(it.post(uids[1]).optBoolean("deleted"))
            assertFalse(it.post(uids[1]).has("thumb"))
            assertEquals(thumb, it.post(uids[2]).s("thumb"))
        }
        db(file, key).use { db ->
            val store = ProfileStore(db)
            val next = store.read().candidate()
            next.forget(next.chat(room))
            store.commit(next)
            assertTrue(db.postRows().isEmpty())
        }
    }

    @Test
    fun commitWritesOnlyTheChangedPosts() = fixture { file, key ->
        val feed = Feed()
        val a = feed.a
        repeat(5) { a.incoming(feed.fromBoris { sendPost(feed.d, "Пост $it", "news", false) }) }
        val uids = feed.c.posts().map { it.s("uid") }
        db(file, key).use { db ->
            val store = ProfileStore(db)
            store.commit(a)
            db.watchPosts()
            var current = a
            fun commit(action: Account.(Obj) -> Unit): Set<String> {
                val next = current.candidate()
                next.action(next.chat(feed.room))
                store.commit(next)
                current = next
                return db.touchedPosts()
            }
            // These only move the ratchet or start a new epoch.
            val message = feed.fromBoris { send(feed.d, "Привет") }
            assertTrue(commit { assertTrue(incoming(message)) }.isEmpty())
            assertTrue(commit { send(it, "Ответ") }.isEmpty())
            assertTrue(commit { renew(it) }.isEmpty())
            // The same with a profile that has just been read.
            current = store.read()
            assertTrue(commit { send(it, "После запуска") }.isEmpty())

            assertEquals(
                setOf(feed.row(uids[2])),
                commit { postAction(it, uids[2], "post-reply", "Комментарий") },
            )
            val saved = ProfileStore(db).read()
            assertEquals("Комментарий", saved.post(uids[2]).a("replies").getJSONObject(0).s("text"))
            assertEquals("Ответ", saved.chats.single().history()[1].s("text"))

            // A new post also removes the row of an expired one.
            commit { it.updatePost(uids[1]) { p -> p.put("ts", now() - Posts.LIFETIME_MS - 1000) != null } }
            val post = feed.fromBoris { sendPost(feed.d, "Новый", "news", false) }
            val touched = commit { assertTrue(incoming(post)) }
            val added = current.chats.single().posts().last().s("uid")
            assertEquals(setOf(feed.row(uids[1]), feed.row(added)), touched)
            assertEquals((uids - uids[1] + added).map(feed::row).toSet(), db.postRows())

            // A post changed in place would be lost, so a debug build refuses to go on.
            val wrong = current.candidate()
            wrong.post(uids[0]).put("hidden", true)
            assertTrue(runCatching { store.commit(wrong) }.isFailure)
        }
    }
}
