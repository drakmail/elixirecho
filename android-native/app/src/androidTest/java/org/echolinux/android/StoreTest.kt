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
}
