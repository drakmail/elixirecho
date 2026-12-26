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

    // Alice wrote a post. Bob shared it from group to group, and Alice sees his copies there.
    private class Copies(count: Int) {
        val alice: Account
        val bob: Account
        val source: Obj
        val sourceB: Obj
        val post: String
        val groups = mutableListOf<Pair<Obj, Obj>>() // the same group of Alice and of Bob

        init {
            val (a, b, rooms) = pairAccounts()
            alice = a
            bob = b
            source = rooms.first
            sourceB = rooms.second
            post = alice.sendPost(source, "Пост", "news", shareable = true)
            assertTrue(bob.incoming(alice.takeEvents().single()))
            var from = sourceB
            var uid = post
            repeat(count) {
                val room = bob.newGroup("Группа $it")
                val member = alice.accept(bob.createInvite(room))
                bob.takeEvents()
                assertTrue(bob.incoming(alice.takeEvents().single()))
                assertTrue(alice.incoming(bob.takeEvents().first()))
                uid = bob.sharePost(from.s("id"), uid, room.s("id"))
                assertTrue(alice.incoming(bob.takeEvents().single()))
                groups.add(member to room)
                from = room
            }
        }

        fun deletion(): Obj {
            alice.postAction(source, post, "post-del")
            return alice.takeEvents().single()
        }

        /** The deletion arrives before the commit of its epoch and waits. Returns the commit. */
        fun holdDeletion(): Obj {
            alice.renew(source)
            val commit = alice.takeEvents().single()
            assertTrue(bob.incoming(deletion()))
            assertEquals(1, sourceB.a("future").length())
            return commit
        }

        fun receiveDeletion(delayed: Boolean) {
            assertTrue(bob.incoming(if (delayed) holdDeletion() else deletion()))
            assertEquals(0, sourceB.a("future").length())
            assertTrue(sourceB.posts().first { it.s("uid") == post }.optBoolean("deleted"))
        }

        fun deliver(from: Account = bob) =
            from.takeEvents().onEach { assertTrue(alice.incoming(it)) }.size

        /** Whether each copy is deleted for Alice. Bob must not see any of them. */
        fun withdrawn(): List<Boolean> {
            for ((_, room) in groups) assertTrue(room.posts().single().optBoolean("deleted"))
            return groups.map { (room, _) -> room.posts().single().optBoolean("deleted") }
        }
    }

    @Test
    fun deletionWithdrawsAChainOfCopies() {
        for (delayed in listOf(false, true)) with(Copies(Posts.MAX_HOPS)) {
            receiveDeletion(delayed)
            assertEquals(3, deliver())
            assertEquals(listOf(true, true, true), withdrawn())
            assertTrue(bob.chats.none { it.has("withdrawals") || bob.maintenanceDue(it, now()) })
        }
    }

    @Test
    fun delayedDeletionWithdrawsACopyInTheSameGroup() =
        with(Copies(2)) {
            // The chain ends in the group where it started.
            val last = groups.last().second
            bob.sharePost(last.s("id"), last.posts().single().s("uid"), sourceB.s("id"))
            assertEquals(1, deliver())
            assertEquals(2, source.posts().size)

            val commit = holdDeletion()
            bob.rolledBack("waiting deletion") { assertTrue(incoming(commit)) }
            assertTrue(bob.incoming(commit))
            assertEquals(3, deliver())
            assertEquals(listOf(true, true), withdrawn())
            for (room in listOf(source, sourceB))
                assertTrue(room.posts().all { it.optBoolean("deleted") })
        }

    @Test
    fun fullOutboxDelaysTheWithdrawalOfCopies() {
        for (delayed in listOf(false, true)) for (free in listOf(0, 101)) with(Copies(2)) {
            while (bob.outbox().size < OUTBOX_LIMIT - free)
                bob.queue(sourceB, randomBytes(16).hex(), "x")
            receiveDeletion(delayed)
            // The last 100 places are kept for the messages of the user.
            val sent = if (free > 100) 1 else 0
            assertEquals(OUTBOX_LIMIT - free + sent, bob.outbox().size)
            for ((_, room) in groups) {
                assertTrue(room.posts().single().optBoolean("deleted"))
                assertFalse(bob.maintenanceDue(room, now()))
            }

            // The rest is not lost when the app restarts.
            val restored = Account(bob.persistent().copy())
            val queue = restored.data.a("queue").objects()
            restored.data.put("queue", Arr(queue.takeLast(sent)))
            assertEquals(2 - sent, restored.chats.count { restored.maintenanceDue(it, now()) })
            for (room in restored.chats) restored.maintainChat(room, now())
            assertTrue(restored.chats.none { restored.maintenanceDue(it, now()) })
            assertEquals(2, deliver(restored))
            assertEquals(listOf(true, true), withdrawn())
        }
    }

    @Test
    fun copyIsWithdrawnWhenItsGroupCanSendAgain() {
        for (delayed in listOf(false, true)) with(Copies(3)) {
            val (paused, closed) = groups.map { it.second }
            paused.put("verifyAgain", true)
            bob.close(closed)
            receiveDeletion(delayed)
            // The chain does not stop at a group that can't send.
            assertEquals(1, deliver())
            assertEquals(listOf(false, false, true), withdrawn())
            assertFalse(closed.has("withdrawals"))
            assertFalse(bob.maintenanceDue(paused, now()))

            paused.remove("verifyAgain")
            assertTrue(bob.maintenanceDue(paused, now()))
            bob.maintainChat(paused, now())
            assertEquals(1, deliver())
            assertEquals(listOf(true, false, true), withdrawn())
            assertFalse(bob.maintenanceDue(paused, now()))
        }
    }

    @Test
    fun badWaitingPacketKeepsTheCommitAndTheWithdrawal() =
        with(Copies(1)) {
            fun bad(): Obj {
                alice.transmit(source, obj("t" to "file"))
                return alice.takeEvents().single()
            }
            alice.renew(source)
            val commit = alice.takeEvents().single()
            for (packet in listOf(bad(), deletion(), bad())) assertTrue(bob.incoming(packet))
            assertEquals(3, sourceB.a("future").length())
            assertTrue(bob.incoming(commit))
            val epoch = source.o("state").getLong("epoch")
            assertEquals(epoch, sourceB.o("state").getLong("epoch"))

            // The bad packet leaves a gap before the deletion.
            bob.maintainChat(sourceB, now() + REORDER_MS + 10)
            assertEquals(0, sourceB.a("future").length())
            assertEquals(epoch, sourceB.o("state").getLong("epoch"))
            assertEquals(1, deliver())
            assertEquals(listOf(true), withdrawn())
        }

    /**
     * Runs [action] on a candidate and drops it, as after a failed write. A post changed in place
     * would show up in the account, and the store would skip it as unchanged.
     */
    private fun Account.rolledBack(name: String, action: Account.() -> Unit) {
        val saved = persistent().toString()
        val next = candidate()
        next.action()
        assertNotEquals(name, saved, next.persistent().toString())
        assertEquals(name, saved, persistent().toString())
    }

    @Test
    fun rolledBackPostActionsLeaveTheAccountIntact() {
        val (alice, bob, rooms) = pairAccounts()
        val (groupA, groupB) = rooms
        val work = alice.newGroup("Работа").s("id")
        val roomA = groupA.s("id")
        val roomB = groupB.s("id")
        fun toAlice() = assertTrue(alice.incoming(bob.takeEvents().single()))
        fun toBob() = assertTrue(bob.incoming(alice.takeEvents().single()))

        val hers = alice.sendPost(groupA, "От Алисы", "news", shareable = true)
        toBob()
        val his = bob.sendPost(groupB, "От Боба", "news", shareable = true)
        toAlice()
        alice.sharePost(roomA, his, work)
        alice.takeEvents()
        bob.postAction(groupB, his, "post-reply", "Ответ")
        toAlice()
        val reply = groupA.posts().last().a("replies").getJSONObject(0).s("id")
        alice.postAction(groupA, his, "post-take", "useful")
        toBob()
        bob.rolledBack("report") { postAction(chat(roomB), hers, "post-report", "spam") }
        bob.postAction(groupB, hers, "post-report", "spam")
        toAlice()

        // Our own actions.
        alice.rolledBack("hide") { postAction(chat(roomA), his, "hide") }
        alice.rolledBack("dismiss") { postAction(chat(roomA), hers, "dismissReports") }
        alice.rolledBack("take") { postAction(chat(roomA), his, "post-take", "funny") }
        alice.rolledBack("take back") { postAction(chat(roomA), his, "post-take") }
        alice.rolledBack("reply") { postAction(chat(roomA), his, "post-reply", "Ещё") }
        alice.rolledBack("delete reply") { postAction(chat(roomA), his, "post-del", reply) }
        alice.rolledBack("delete") { postAction(chat(roomA), his, "post-del") }
        alice.rolledBack("post") { sendPost(chat(roomA), "Новый", "news", false) }
        alice.rolledBack("share") { sharePost(roomA, hers, work) }

        // The same from the other side, and the state of our own packets.
        fun Account.receives(name: String, room: String, action: () -> Unit) {
            action()
            val event = (if (this === alice) bob else alice).takeEvents().single()
            rolledBack(name) {
                assertTrue(incoming(event))
                assertEquals(0, chat(room).a("future").length())
            }
            assertTrue(incoming(event))
        }
        alice.receives("incoming take", roomA) {
            bob.postAction(groupB, hers, "post-take", "funny")
        }
        alice.receives("incoming reply", roomA) {
            bob.postAction(groupB, his, "post-reply", "И ещё")
        }
        alice.receives("incoming post", roomA) { bob.sendPost(groupB, "Новый", "news", false) }
        alice.receives("incoming deletion of a reply", roomA) {
            bob.postAction(groupB, his, "post-del", reply)
        }
        alice.receives("incoming deletion", roomA) { bob.postAction(groupB, his, "post-del") }
        assertTrue(alice.chat(work).posts().single().optBoolean("deleted"))
        alice.takeEvents()

        val report = groupB.posts().first { it.s("uid") == hers }.o("reported").s("id")
        bob.receives("request to report again", roomB) {
            val person = Mls.self(groupB.o("state")).s("person")
            alice.transmit(groupA, obj("t" to "post-restale", "to" to person, "r" to report))
        }
        bob.takeEvents()
        assertEquals(1, groupB.posts().first { it.s("uid") == hers }.o("reported").getInt("tries"))

        val mine = alice.sendPost(groupA, "В очереди", "news", shareable = false)
        val event = alice.outbox().single().s("id")
        alice.rolledBack("acknowledgement") { assertTrue(ack(event)) }
        alice.rolledBack("expiry") { assertTrue(expire(now() + 31L * ROTATION_MS)) }
        assertEquals(event, groupA.posts().first { it.s("uid") == mine }.s("event"))
        bob.incoming(alice.takeEvents().single())
        assertFalse(groupA.posts().first { it.s("uid") == mine }.has("event"))

        // A packet that arrived before the commit of its epoch is read by drain().
        val other = bob.sendPost(groupB, "Ещё один", "news", shareable = false)
        toAlice()
        alice.renew(groupA)
        val commit = alice.takeEvents().single()
        alice.postAction(groupA, other, "post-take", "funny")
        toBob()
        assertEquals(1, groupB.a("future").length())
        bob.rolledBack("waiting take") {
            assertTrue(incoming(commit))
            assertEquals(0, chat(roomB).a("future").length())
            val post = chat(roomB).posts().first { it.s("uid") == other }
            assertEquals(1, post.o("takes").length())
        }
    }

    @Test
    fun newPostRemovesOldPostsAndKeepsTheNewestFiveHundred() {
        val (alice, bob, rooms) = pairAccounts()
        val (groupA, groupB) = rooms
        fun receive(action: () -> Unit) {
            action()
            assertTrue(alice.incoming(bob.takeEvents().single()))
        }
        fun texts() = groupA.posts().map { it.s("text") }
        fun age(uid: String, time: Long) = groupA.updatePost(uid) { it.put("ts", time) != null }
        val start = now()
        for (name in listOf("старый", "скрытый", "удалённый", "свежий"))
            receive { bob.sendPost(groupB, name, "news", shareable = false) }
        val (old, hidden, deleted, fresh) = groupA.posts().map { it.s("uid") }
        alice.postAction(groupA, hidden, "hide")
        receive { bob.postAction(groupB, deleted, "post-del") }
        for (uid in listOf(old, hidden, deleted)) age(uid, start - Posts.LIFETIME_MS - 1000)
        age(fresh, start - Posts.LIFETIME_MS + 600_000)
        val other = alice.newGroup("Другая группа")
        other.put("posts", Arr(groupA.posts()))

        // Nothing except a new post starts the cleaning.
        receive { bob.postAction(groupB, fresh, "post-reply", "Ответ") }
        receive { bob.send(groupB, "Сообщение") }
        assertEquals(4, groupA.posts().size)

        receive { bob.sendPost(groupB, "новый", "news", shareable = false) }
        assertEquals(listOf("свежий", "новый"), texts())
        assertEquals(1, groupA.posts().first().a("replies").length())
        assertEquals(4, other.posts().size)

        // The time of a post counts, not its place in the list.
        val many = (1..Posts.MAX_POSTS).map { obj("uid" to "$it", "text" to "$it", "ts" to start - it) }
        groupA.put("posts", Arr(many))
        val previous = alice.candidate()
        receive { bob.sendPost(groupB, "ещё", "news", shareable = false) }
        assertEquals((Posts.MAX_POSTS - 1 downTo 1).map { "$it" } + "ещё", texts())
        assertEquals(many.map { it.s("text") }, previous.chat(groupA.s("id")).posts().map { it.s("text") })
    }
}
