package org.echolinux.android

import org.junit.Assert.*
import org.junit.Test

class PostsTest {
    // Bob is a member and Alice is the administrator.
    private class Reports {
        val alice: Account
        val bob: Account
        val groupA: Obj
        val groupB: Obj
        val post: String

        init {
            val (a, b, rooms) = pairAccounts()
            alice = a
            bob = b
            groupA = rooms.first
            groupB = rooms.second
            post = alice.sendPost(groupA, "Пост", "news", shareable = false)
            assertTrue(bob.incoming(alice.takeEvents().single()))
        }

        /** Sends a report that nobody can open. Returns the number of answers. */
        fun flood(report: String = id(), boxes: Arr = arr(obj("l" to 99))): Int {
            val before = alice.outbox().size
            bob.transmit(
                groupB,
                obj("t" to "post-report", "id" to report, "to" to ref(post), "b" to boxes),
            )
            assertTrue(alice.incoming(bob.takeEvents().single()))
            return alice.outbox().size - before
        }

        fun log() = groupA.a("restales").objects()
    }

    @Test
    fun unreadableReportsCannotFloodTheOutbox() =
        with(Reports()) {
            assertEquals(0, flood(boxes = arr()))
            assertFalse(groupA.has("restales"))

            val report = id()
            assertEquals(3, List(5) { flood(report) }.sum())
            // A new ID every time does not help.
            assertEquals(7, List(20) { flood() }.sum())
            assertEquals(10, log().size)

            // An hour later the person may ask again, but not about the same report.
            for (entry in log()) entry.put("at", now() - Posts.HOUR_MS)
            assertEquals(0, flood(report))
            assertEquals(1, flood())

            // The other members share one limit.
            repeat(Posts.RESTALES_PER_CHAT - 3) {
                groupA.a("restales").put(obj("by" to id(), "report" to id(), "at" to now()))
            }
            assertEquals(2, List(5) { flood() }.sum())

            for (entry in log()) entry.put("at", now() - Posts.HOUR_MS)
            repeat(2 * Posts.RESTALE_LOG) {
                groupA.a("restales").bounded(
                    obj("by" to id(), "report" to id(), "at" to 0),
                    Posts.RESTALE_LOG,
                )
            }
            assertEquals(1, flood())
            assertEquals(Posts.RESTALE_LOG, log().size)

            alice.close(groupA)
            assertFalse(groupA.has("restales"))
        }

    @Test
    fun unreadableReportOnAModeratedPostIsNotAnswered() =
        with(Reports()) {
            bob.postAction(groupB, post, "post-report", "spam")
            assertTrue(alice.incoming(bob.takeEvents().single()))
            assertEquals(1, alice.project().posts.single().reports.size)
            assertEquals(0, flood())

            alice.postAction(groupA, post, "dismissReports")
            assertEquals(1, flood())
            alice.postAction(groupA, post, "post-del")
            alice.takeEvents()
            assertEquals(0, flood())
        }

    @Test
    fun honestReportIsAnsweredThreeTimes() =
        with(Reports()) {
            bob.postAction(groupB, post, "post-report", "fraud")
            repeat(3) {
                // The key changes while the report is on its way.
                alice.renew(groupA)
                assertTrue(alice.incoming(bob.takeEvents().single()))
                val events = alice.takeEvents()
                assertEquals(2, events.size)
                for (event in events) assertTrue(bob.incoming(event))
            }
            assertTrue(alice.project().posts.single().reports.isEmpty())
            assertTrue(alice.incoming(bob.takeEvents().single()))
            assertEquals("fraud", alice.project().posts.single().reports.single().reason)
            assertTrue(alice.takeEvents().isEmpty())
        }

    @Test
    fun fullOutboxDelaysTheAnswerToAnUnreadableReport() =
        with(Reports()) {
            bob.postAction(groupB, post, "post-report", "fraud")
            alice.renew(groupA)
            assertTrue(bob.incoming(alice.takeEvents().single()))
            while (alice.outbox().size < OUTBOX_LIMIT)
                alice.queue(groupA, randomBytes(16).hex(), "x")

            val report = bob.takeEvents().single()
            assertTrue(alice.incoming(report))
            assertTrue(alice.seen(report))
            assertEquals(OUTBOX_LIMIT, alice.outbox().size)
            // Waiting requests count towards the limits too.
            repeat(20) { assertEquals(0, flood()) }
            assertEquals(Posts.RESTALES_PER_PERSON, log().size)
            assertFalse(alice.maintenanceDue(groupA, now()))

            alice.data.put("queue", arr())
            assertTrue(alice.maintenanceDue(groupA, now()))
            alice.maintainChat(groupA, now())
            assertFalse(alice.maintenanceDue(groupA, now()))
            val answers = alice.takeEvents()
            assertEquals(Posts.RESTALES_PER_PERSON, answers.size)
            // The ratchet has no gap: every packet is read at once.
            for (answer in answers) assertTrue(bob.incoming(answer))
            assertEquals(0, groupB.a("future").length())
            assertTrue(alice.incoming(bob.takeEvents().single()))
            assertEquals("fraud", alice.project().posts.single().reports.single().reason)
        }
}
