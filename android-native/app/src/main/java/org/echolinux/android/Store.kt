package org.echolinux.android

import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.ByteArrayOutputStream

// Keep the v1 pages until the first successful transaction has written
// all v2 rows. A crash between schema migration and import is retryable.
@Entity(tableName = "snapshot")
internal data class Page(@PrimaryKey val position: Int, val payload: ByteArray)

@Entity(tableName = "parts", primaryKeys = ["part", "position"])
internal data class Part(val part: String, val position: Int, val payload: ByteArray)

@Entity(
    tableName = "history",
    primaryKeys = ["room", "uid"],
    indices = [Index("room", "stamp", "uid"), Index("room", "event"), Index("room", "pending")],
)
internal data class StoredLine(
    val room: String,
    val uid: String,
    val stamp: Long,
    val event: String?,
    val pending: Boolean,
    val payload: ByteArray,
)

@Entity(tableName = "processed")
internal data class Processed(@PrimaryKey val event: String, val ordinal: Long)

@Dao
internal interface Storage {
    @Query("SELECT * FROM snapshot ORDER BY position") fun legacy(): List<Page>

    @Query("DELETE FROM snapshot") fun clearLegacy()

    @Query("SELECT * FROM parts WHERE part = :name ORDER BY position")
    fun parts(name: String): List<Part>

    @Query("DELETE FROM parts WHERE part = :name") fun dropPart(name: String)

    @Query("DELETE FROM parts") fun clearParts()

    @Insert fun insert(value: Part)

    @Query("SELECT * FROM processed ORDER BY ordinal") fun seen(): List<Processed>

    @Insert fun insertSeen(values: List<Processed>)

    @Query("DELETE FROM processed WHERE event IN (:ids)") fun forget(ids: List<String>)

    @Query("DELETE FROM processed") fun clearSeen()

    @Query("SELECT payload FROM history WHERE room=:room AND uid=:uid")
    fun find(room: String, uid: String): ByteArray?

    @Query("SELECT payload FROM history WHERE room=:room AND event=:event LIMIT 1")
    fun byEvent(room: String, event: String): ByteArray?

    @Query("SELECT payload FROM history WHERE room=:room AND pending=1 ORDER BY stamp, uid")
    fun pending(room: String): List<ByteArray>

    @Query(
        "SELECT payload FROM history WHERE room=:room AND pending=0 AND (stamp < :time OR (stamp=:time AND uid < :uid)) ORDER BY stamp DESC, uid DESC LIMIT :limit"
    )
    fun before(room: String, time: Long, uid: String, limit: Int): List<ByteArray>

    @Insert(onConflict = OnConflictStrategy.REPLACE) fun put(line: StoredLine)

    @Query("DELETE FROM history WHERE room=:room AND uid=:uid")
    fun remove(room: String, uid: String)

    @Query("DELETE FROM history WHERE room=:room") fun removeChat(room: String)

    @Query("DELETE FROM history") fun clearHistory()
}

internal val migrateToRows =
    object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE parts (part TEXT NOT NULL, position INTEGER NOT NULL, payload BLOB NOT NULL, PRIMARY KEY(part, position))"
            )
            db.execSQL(
                "CREATE TABLE processed (event TEXT NOT NULL PRIMARY KEY, ordinal INTEGER NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE history (room TEXT NOT NULL, uid TEXT NOT NULL, stamp INTEGER NOT NULL, event TEXT, pending INTEGER NOT NULL, payload BLOB NOT NULL, PRIMARY KEY(room, uid))"
            )
            db.execSQL("CREATE INDEX index_history_room_stamp_uid ON history(room, stamp, uid)")
            db.execSQL("CREATE INDEX index_history_room_event ON history(room, event)")
            db.execSQL("CREATE INDEX index_history_room_pending ON history(room, pending)")
        }
    }

@Database(
    entities = [Page::class, Part::class, StoredLine::class, Processed::class],
    version = 2,
    exportSchema = true,
)
internal abstract class EchoDb : RoomDatabase() {
    abstract fun storage(): Storage
}

private fun ByteArray.decodeRecord(): Obj =
    try {
        Obj(decodeToString(throwOnInvalidSequence = true))
    } finally {
        fill(0)
    }

private fun combine(rows: List<Pair<Int, ByteArray>>): ByteArray {
    val out = ByteArrayOutputStream()
    for ((position, payload) in rows) {
        check(position == out.size() && payload.isNotEmpty())
        out.write(payload)
        payload.fill(0)
    }
    return out.toByteArray()
}

private const val BLOCK = 256 * 1024

// Metadata, ratchets, posts, future ciphertexts, jobs and queue entries are
// independent, paged records. Each message has its own indexed row.
// A constant record is skipped while it is the same object. "strict" also
// checks that nobody has changed it in place, which would never be saved.
internal class ProfileStore(private val db: EchoDb, private val strict: Boolean = true) :
    HistorySource {
    private val dao = db.storage()
    private var fingerprints = mapOf<String, ByteArray>()
    private var immutable = mapOf<String, Obj>()
    private var known = setOf<String>()
    private var ordinal = 0L
    private var rooms = setOf<String>()

    override fun find(chat: String, uid: String) = dao.find(chat, uid)?.decodeRecord()

    override fun byEvent(chat: String, event: String) = dao.byEvent(chat, event)?.decodeRecord()

    override fun before(chat: String, stamp: Long, uid: String, count: Int) =
        dao.before(chat, stamp, uid, count).map { it.decodeRecord() }

    private fun revision(): String? {
        val parts = dao.parts("writer")
        if (parts.isEmpty()) return null
        return parts.single().payload.decodeRecord().getString("id")
    }

    fun read(): Account = db.runInTransaction(java.util.concurrent.Callable { readAll() })

    private fun readAll(): Account {
        val pages = dao.legacy()
        if (pages.isNotEmpty()) {
            val old = combine(pages.map { it.position to it.payload }).decodeRecord()
            check(old.getInt("v") == 1 && dao.parts("root").isEmpty())
            val account = Account(old)
            // Discard duplicate pending IDs from the old seen list. Replayed
            // ciphertext must remain eligible for authentication.
            val buffered = account.chats.flatMap { it.a("future").objects() }
            val ids = buffered.map { it.s("event") }.toSet()
            old.put("seen", Arr(old.a("seen").strings().filterNot { it in ids }))
            for (c in account.chats) {
                if (c.a("future").length() > 0 && !c.has("behind")) c.put("behind", now())
            }
            commit(account)
        }
        val hashes = mutableMapOf<String, ByteArray>()
        val fixed = mutableMapOf<String, Obj>()
        fun part(name: String, constant: Boolean = false): Obj {
            val bytes = combine(dao.parts(name).map { it.position to it.payload })
            check(bytes.isNotEmpty())
            hashes[name] = bytes.sha()
            return bytes.decodeRecord().also { if (constant) fixed[name] = it }
        }
        if (dao.parts("root").isEmpty()) {
            check(
                !db.openHelper.readableDatabase
                    .query(
                        "SELECT 1 FROM parts UNION ALL SELECT 1 FROM history UNION ALL SELECT 1 FROM processed LIMIT 1"
                    )
                    .use { it.moveToFirst() }
            )
            return Account().also { it.historySource = this }
        }
        val root = part("root")
        check(root.getInt("v") == 1)
        val a = Account(root)
        a.revision = revision()
        val seen = dao.seen()
        known = seen.mapTo(linkedSetOf()) { it.event }
        ordinal = seen.lastOrNull()?.ordinal ?: 0L
        root.put("seen", Arr(known))
        val chats =
            root.a("chats").strings().map { room ->
                val c = part("chat/$room")
                check(c.getString("id") == room)
                val waiting = c.a("future").strings().map { part("wait/$room/$it", true) }
                c.put("future", Arr(waiting))
                // Older versions kept the posts in the chat record. The next commit moves them.
                val posts = c.optJSONArray("posts") ?: arr()
                c.put(
                    "posts",
                    Arr(
                        (0 until posts.length()).map {
                            posts.optJSONObject(it)
                                ?: part("post/$room/" + posts.getString(it), true)
                        }
                    ),
                )
                val batch = before(room, Long.MAX_VALUE, "~", WINDOW + 1)
                if (batch.size > WINDOW) a.more.add(room)
                val pending = dao.pending(room).map { it.decodeRecord() }
                c.put("messages", Arr(batch.take(WINDOW).asReversed() + pending))
            }
        root.put("chats", Arr(chats))
        rooms = chats.mapTo(mutableSetOf()) { it.s("id") }
        for (kind in listOf("queue", "jobs")) {
            val records = root.a(kind).strings().map { part("$kind/$it", kind == "jobs") }
            root.put(kind, Arr(records))
        }
        fingerprints = hashes
        immutable = fixed
        a.historySource = this
        return a
    }

    private fun saveLine(room: String, line: Obj) {
        if (line.has("expires")) return
        val bytes = line.bytes()
        try {
            check(bytes.size <= BLOCK)
            val saved =
                StoredLine(
                    room,
                    line.getString("uid"),
                    line.optLong("ts"),
                    if (line.has("event")) line.getString("event") else null,
                    line.optBoolean("pending"),
                    bytes,
                )
            dao.put(saved)
        } finally {
            bytes.fill(0)
        }
    }

    fun commit(a: Account) {
        // A detached, freshly constructed account is a complete snapshot.
        // A loaded one contains only windows and explicit message changes.
        val replace = a.historySource == null
        val nextRevision = randomBytes(16).hex()
        if (!replace && a.historySource !== this) {
            // A re-opened profile may only commit changes to the same history.
            check(dao.parts("root").isNotEmpty())
            if (fingerprints.isEmpty()) read()
        }
        val hashes = mutableMapOf<String, ByteArray>()
        val fixed = mutableMapOf<String, Obj>()
        val ids = a.chats.mapTo(linkedSetOf()) { it.getString("id") }
        val seen = a.data.a("seen").strings().toCollection(linkedSetOf())
        var sequence = if (replace) 0 else ordinal
        fun store(name: String, record: Obj, constant: Boolean = false) {
            check(name !in hashes)
            if (constant) {
                fixed[name] = record
                if (!replace && immutable[name] === record) {
                    val hash = fingerprints.getValue(name)
                    check(!strict || record.bytes().sha().contentEquals(hash))
                    hashes[name] = hash
                    return
                }
            }
            val bytes = record.bytes()
            try {
                val hash = bytes.sha()
                hashes[name] = hash
                if (!replace && hash.contentEquals(fingerprints[name])) return
                if (!replace && name in fingerprints) dao.dropPart(name)
                var position = 0
                while (position < bytes.size) {
                    val end = minOf(position + BLOCK, bytes.size)
                    val page = bytes.copyOfRange(position, end)
                    try {
                        dao.insert(Part(name, position, page))
                    } finally {
                        page.fill(0)
                    }
                    position = end
                }
            } finally {
                bytes.fill(0)
            }
        }
        db.runInTransaction {
            // Two overlapping activities must never publish from the same
            // MLS state. A stale writer must reload before it can commit.
            check(revision() == a.revision)
            if (replace) {
                check(dao.parts("root").isEmpty())
                dao.clearParts()
                dao.clearSeen()
                dao.clearHistory()
            }
            val root = a.data.without("chats", "queue", "jobs", "seen").put("chats", Arr(ids))
            for (c in a.chats) {
                val room = c.getString("id")
                val waiting =
                    c.a("future").objects().map {
                        val id = it.s("event").ifEmpty { it.s("body").shaHex() }
                        store("wait/$room/$id", it, true)
                        id
                    }
                val posts =
                    c.posts().map {
                        val uid = it.getString("uid")
                        store("post/$room/$uid", it, true)
                        uid
                    }
                store(
                    "chat/$room",
                    c.without("messages", "posts", "future")
                        .put("posts", Arr(posts))
                        .put("future", Arr(waiting)),
                )
                if (replace) for (m in c.history()) saveLine(room, m)
            }
            for (kind in listOf("queue", "jobs")) {
                val list =
                    a.data.a(kind).objects().map {
                        val key =
                            if (kind == "queue") it.o("event").getString("id")
                            else it.getString("id")
                        store("$kind/$key", it, kind == "jobs")
                        key
                    }
                root.put(kind, Arr(list))
            }
            store("root", root)
            if (!replace) {
                for (key in fingerprints.keys - hashes.keys) dao.dropPart(key)
                for (room in rooms - ids) dao.removeChat(room)
                for ((key, line) in a.dirty) {
                    if (key.first !in ids) continue
                    if (line == null) dao.remove(key.first, key.second)
                    else saveLine(key.first, line)
                }
                for (batch in (known - seen).chunked(400)) dao.forget(batch)
            }
            val added = if (replace) seen else seen - known
            if (added.isNotEmpty()) dao.insertSeen(added.map { Processed(it, ++sequence) })
            dao.dropPart("writer")
            dao.insert(Part("writer", 0, obj("id" to nextRevision).bytes()))
            if (replace) dao.clearLegacy()
        }
        // Never update the writer cache before COMMIT succeeds.
        known = seen
        ordinal = sequence
        fingerprints = hashes
        immutable = fixed
        rooms = ids
        a.historySource = this
        a.revision = nextRevision
        a.dirty.clear()
    }
}
