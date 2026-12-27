package org.echolinux.android

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class UiMediaTest {
    private class FakeHistory(private val rows: Map<String, List<Obj>>) : HistorySource {
        override fun find(chat: String, uid: String) =
            rows[chat]?.firstOrNull { it.s("uid") == uid }

        override fun byEvent(chat: String, event: String) =
            rows[chat]?.firstOrNull { it.s("event") == event }

        override fun before(chat: String, stamp: Long, uid: String, count: Int): List<Obj> =
            rows[chat]
                .orEmpty()
                .filter {
                    val t = it.optLong("ts")
                    t < stamp || (t == stamp && it.s("uid") < uid)
                }
                .sortedWith(byTime.reversed())
                .take(count)
    }

    @Test
    fun readExactHandlesBounds() {
        val data = byteArrayOf(1, 2, 3, 4, 5)
        assertArrayEquals(data, ByteArrayInputStream(data).readExact(data.size))
        assertArrayEquals(ByteArray(0), ByteArrayInputStream(ByteArray(0)).readExact(0))

        assertThrows(IllegalArgumentException::class.java) {
            ByteArrayInputStream(data).readExact(data.size + 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ByteArrayInputStream(data).readExact(data.size - 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ByteArrayInputStream(byteArrayOf(1)).readExact(0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ByteArrayInputStream(ByteArray(0)).readExact(-1)
        }
    }

    @Test
    fun blobsPackUnpackRoundTripAndSizeValidation() {
        val clear = "Привет, Blossom!".toByteArray()
        val (meta, cipher) = Blobs.pack(clear, obj("name" to "note.txt", "mime" to "text/plain"))
        assertEquals(clear.size, meta.getInt("size"))
        assertEquals(clear.size + 16, cipher.size)
        assertArrayEquals(clear, Blobs.unpack(meta, cipher))

        val (emptyMeta, emptyCipher) = Blobs.pack(ByteArray(0), obj("name" to "empty"))
        assertEquals(16, emptyCipher.size)
        assertArrayEquals(ByteArray(0), Blobs.unpack(emptyMeta, emptyCipher))

        assertThrows(IllegalArgumentException::class.java) {
            Blobs.unpack(meta, cipher.copyOf(cipher.size - 1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            Blobs.unpack(meta, cipher + byteArrayOf(0))
        }
        val tampered = cipher.copyOf()
        tampered[0] = (tampered[0].toInt() xor 1).toByte()
        assertThrows(IllegalArgumentException::class.java) { Blobs.unpack(meta, tampered) }
    }

    @Test
    fun projectOrdersSameTimestampByUid() {
        val a = Account()
        a.profile("Анна", "tor")
        val c = a.newChat("Чат", true)
        c.put(
            "messages",
            Arr(
                listOf(
                    obj("uid" to "b", "ts" to 100L, "text" to "second"),
                    obj("uid" to "c", "ts" to 100L, "text" to "third"),
                    obj("uid" to "a", "ts" to 100L, "text" to "first"),
                    obj("uid" to "z", "ts" to 50L, "text" to "earliest"),
                )
            ),
        )
        val screen = a.project()
        assertEquals(listOf("z", "a", "b", "c"), screen.chats.single().messages.map { it.uid })
    }

    @Test
    fun searchChatsFindsPagedHistoryAndIgnoresDeleted() {
        val a = Account()
        a.profile("Анна", "tor")
        val c1 = a.newChat("Первый", true)
        val c2 = a.newChat("Второй", true)
        val id1 = c1.s("id")
        val id2 = c2.s("id")

        val archived1 =
            buildList {
                add(obj("uid" to "000", "ts" to 1L, "text" to "старый секретный якорь"))
                add(
                    obj(
                        "uid" to "001",
                        "ts" to 2L,
                        "text" to "удалённый токен",
                        "deleted" to true,
                    )
                )
                add(
                    obj(
                        "uid" to "002",
                        "ts" to 3L,
                        "text" to "",
                        "file" to obj("name" to "archive-report.pdf"),
                    )
                )
                for (i in 3 until 300) {
                    add(obj("uid" to i.toString().padStart(4, '0'), "ts" to i.toLong(), "text" to "ok"))
                }
            }
        c1.put("messages", Arr(archived1.takeLast(WINDOW)))
        c2.put(
            "messages",
            Arr(listOf(obj("uid" to "m1", "ts" to 10L, "text" to "удалённый токен", "deleted" to true))),
        )
        a.historySource = FakeHistory(mapOf(id1 to archived1, id2 to emptyList()))
        a.more.add(id1)

        assertEquals(setOf(id1), a.searchChats("секретный якорь"))
        assertEquals(setOf(id1), a.searchChats("archive-report.pdf"))
        assertTrue(a.searchChats("удалённый токен").isEmpty())
        assertTrue(a.searchChats("отсутствует").isEmpty())
        assertEquals(setOf(id1, id2), a.searchChats("   "))
    }

    @Test
    fun archiveContinuesFromTheOldestSavedMessage() {
        val a = Account()
        a.profile("Анна", "tor")
        val c = a.newChat("Чат", true)
        val room = c.s("id")
        val start = now() - 3_600_000L
        val saved =
            List(200) {
                obj("uid" to it.toString().padStart(4, '0'), "ts" to start + it, "text" to "ok")
            }
        // Neither is in the paged history, and both are older than all of it.
        val secret = obj("uid" to "x", "ts" to start - 2, "text" to "secret", "expires" to now() + 60000)
        val waiting = obj("uid" to "y", "ts" to start - 1, "text" to "waiting", "pending" to true)
        c.put("messages", Arr(saved.takeLast(WINDOW) + secret + waiting))
        a.historySource = FakeHistory(mapOf(room to saved))
        a.more.add(room)

        assertEquals(saved.map { it.s("uid") }, a.archiveLines(c).map { it.s("uid") })
    }

    @Test
    fun qrPixelsRoundTripAcrossManyRandomLinks() {
        val reader = QRCodeReader()
        fun check(link: String) {
            val (size, bits) = qrPixels(link)
            val decoded =
                reader.decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(size, size, bits))))
            assertEquals(link, decoded.text)
        }
        repeat(50) { i ->
            val invite = Invites.make("Яна$i", randomBytes(32), if (i % 2 == 0) Wire.PQ else Wire.CLASSIC)
            check(invite)
            val account = Account().apply { profile("Яна", "tor") }
            val offer = account.linkDevice().s("offer")
            check(offer)
        }
    }
}
