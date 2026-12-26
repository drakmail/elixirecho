package org.echolinux.android

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class FeaturesTest {
    private fun pairAccounts(): Triple<Account, Account, Pair<Obj, Obj>> {
        val alice = mobile("Alice")
        val bob = mobile("Bob")
        val groupA = alice.newGroup("Friends")
        val link = alice.createInvite(groupA)
        alice.takeEvents()
        val groupB = bob.accept(link)
        val join = bob.takeEvents().single()
        assertTrue(alice.incoming(join))
        val welcome = alice.takeEvents().first { Wire.destination(it) in bob.subscriptions() }
        assertTrue(bob.incoming(welcome))
        return Triple(alice, bob, groupA to groupB)
    }

    @Test
    fun emojiSuggestionsMatchDesktopBehavior() {
        val tsv = File("src/main/res/raw/emoji.tsv")
        assertTrue("emoji.tsv must exist", tsv.isFile)
        val index = tsv.inputStream().use { EmojiIndex.load(it) }

        val smile = index.suggest("hello :smile", 12)
        assertNotNull(smile)
        assertTrue(smile!!.exact)
        assertEquals(6, smile.start)
        assertEquals(12, smile.end)
        assertEquals("😄", smile.items.first().symbol)

        // Russian alias and ё -> е folding
        val ru = index.suggest(":улыб", 5)
        assertNotNull(ru)
        assertTrue(ru!!.items.any { it.symbol == "😄" })

        // Closing colon included in range
        val closing = index.suggest("hi :smile: next", 9)
        assertNotNull(closing)
        assertEquals(3, closing!!.start)
        assertEquals(10, closing.end)

        // Non-boundary (time/URL) must not trigger
        assertNull(index.suggest("12:30", 5))
        assertNull(index.suggest("https:foo", 9))

        // Auto-substitution on closing colon
        val prev = TextFieldValue("hi :smile", TextRange(9))
        val next = TextFieldValue("hi :smile:", TextRange(10))
        val replaced = tryAutoSubstituteEmoji(prev, next, index)
        assertNotNull(replaced)
        assertEquals("hi 😄", replaced!!.text)
        assertEquals(TextRange(3 + "😄".length), replaced.selection)

        // Completion helper
        val manual = applyEmojiCompletion(prev, index.suggest(prev.text, 9)!!, 0)
        assertEquals("hi 😄", manual.text)
    }

    @Test
    fun contentValidationForPaymentsAndLocations() {
        assertEquals(1250L, Content.cents("12.50"))
        assertEquals(1250L, Content.cents("12,5"))
        assertEquals(1L, Content.cents("0.01"))
        assertEquals(0L, Content.cents("12.345"))
        assertEquals(0L, Content.cents("-5"))

        assertTrue(Content.validIban("DE89370400440532013000"))
        assertFalse(Content.validIban("DE89370400440532013001"))

        val pay =
            Content.payment(
                obj(
                    "amt" to 1250L,
                    "cur" to "EUR",
                    "iban" to "DE89 3704 0044 0532 0130 00",
                    "name" to "Alice",
                    "why" to "Dinner",
                )
            )
        assertNotNull(pay)
        assertEquals("DE89370400440532013000", pay!!.s("iban"))
        val epc = Content.epcText(pay)
        assertTrue(epc.startsWith("BCD\n002\n1\nSCT\n\nAlice\nDE89370400440532013000\nEUR12.50"))
        assertTrue(epc.endsWith("\n\n\nDinner"))

        val pos = Content.position(obj("lat" to 48.8566144, "lon" to 2.3522219, "acc" to 12.6))
        assertNotNull(pos)
        assertEquals(48.856614, pos!!.getDouble("lat"), 1e-7)
        assertEquals(2.352222, pos.getDouble("lon"), 1e-7)
        assertEquals(13, pos.getInt("acc"))
        assertNull(Content.position(obj("lat" to 91.0, "lon" to 0.0)))
    }

    @Test
    fun botDomainAndDirectoryVerification() {
        assertEquals("bots.example.org", Bot.domain("BOTS.Example.Org"))
        assertEquals("", Bot.domain("hidden.onion"))
        assertEquals("", Bot.domain("printer.local"))
        assertEquals("", Bot.domain("localhost"))

        val fp = randomBytes(16)
        val info =
            Bot.info(
                obj(
                    "d" to "Weather helper",
                    "op" to "bots.example.org",
                    "cmds" to
                        arr(
                            obj("c" to "forecast", "d" to "Show weather"),
                            obj("c" to "BAD CMD!", "d" to "ignored"),
                        ),
                ),
                fp,
            )
        assertNotNull(info)
        assertEquals("bots.example.org", info!!.s("domain"))
        assertEquals(1, info.a("commands").length())
        assertEquals("forecast", info.a("commands").getJSONObject(0).s("command"))
        val fp64 = info.s("fingerprint")
        assertEquals(22, fp64.length)

        val listedDoc = obj("bots" to arr(obj("fingerprint" to fp64))).bytes()
        val missingDoc = obj("bots" to arr(obj("fingerprint" to randomBytes(16).url64()))).bytes()
        assertEquals("listed", Bot.checkDirectory(listedDoc, fp64))
        assertEquals("missing", Bot.checkDirectory(missingDoc, fp64))
        assertEquals("unavailable", Bot.checkDirectory("not json".toByteArray(), fp64))
    }

    @Test
    fun pollsPaymentsAndLiveLocationLifecycle() {
        val (alice, bob, groups) = pairAccounts()
        val (groupA, groupB) = groups

        // Poll with single choice + out-of-order vote + close
        alice.sendPoll(groupA, "Lunch?", listOf("Pizza", "Sushi"), false)
        val pollEvent = alice.takeEvents().single()
        val pollUid = groupA.history().last().s("uid")
        assertTrue(bob.incoming(pollEvent))

        bob.votePoll(groupB, pollUid, listOf(1))
        assertTrue(alice.incoming(bob.takeEvents().single()))
        assertEquals(listOf(1), alice.project().chats.single().messages.last().poll!!.votes.values.single())

        alice.closePoll(groupA, pollUid)
        assertTrue(bob.incoming(alice.takeEvents().single()))
        assertTrue(bob.project().chats.single().messages.last().poll!!.closed)

        // Payment + paid + IBAN change detection + settle
        alice.sendPayment(groupA, "15.00", "Alice", "DE89370400440532013000", "Tickets")
        assertTrue(bob.incoming(alice.takeEvents().single()))
        val payUid = groupA.history().last().s("uid")
        assertEquals("", bob.project().chats.single().messages.last().pay!!.changed)

        bob.markPaid(groupB, payUid, true)
        assertTrue(alice.incoming(bob.takeEvents().single()))
        assertEquals(1, alice.project().chats.single().messages.last().pay!!.paid.size)

        alice.closePayment(groupA, payUid, "done")
        assertTrue(bob.incoming(alice.takeEvents().single()))
        assertEquals("done", bob.project().chats.single().messages.last().pay!!.status)

        // Second payment with a different IBAN triggers changed warning on recipient
        alice.sendPayment(groupA, "5.00", "Alice", "FR7630006000011234567890189", "Coffee")
        assertTrue(bob.incoming(alice.takeEvents().single()))
        assertEquals("3000", bob.project().chats.single().messages.last().pay!!.changed)

        // Live location + update + stop
        val locUid = alice.sendLocation(groupA, 48.8566, 2.3522, 10.0, 900)
        assertTrue(bob.incoming(alice.takeEvents().single()))
        alice.updateLocation(groupA, locUid, 48.8600, 2.3600, 8.0)
        assertTrue(bob.incoming(alice.takeEvents().single()))
        val updatedLoc = bob.project().chats.single().messages.last().loc!!
        assertEquals(48.86, updatedLoc.lat, 1e-6)
        assertFalse(updatedLoc.stopped)

        alice.stopLocation(groupA, locUid)
        assertTrue(bob.incoming(alice.takeEvents().single()))
        assertTrue(bob.project().chats.single().messages.last().loc!!.stopped)
    }

    @Test
    fun postsFeedRepliesTakesFoldingReportAndShareCascade() {
        val (alice, bob, groups) = pairAccounts()
        val (groupA, groupB) = groups

        // Create a second group for Alice to test cross-group sharing & cascading deletion
        val groupA2 = alice.newGroup("Work")

        // Bob publishes a shareable post
        val postUid = bob.sendPost(groupB, "Hello from Bob!", "good", shareable = true)
        assertTrue(alice.incoming(bob.takeEvents().single()))

        val aliceScreen = alice.project()
        assertTrue(aliceScreen.newPosts)
        assertEquals(1, aliceScreen.posts.size)
        assertEquals("Hello from Bob!", aliceScreen.posts.single().text)
        assertEquals("good", aliceScreen.posts.single().category)
        // Posts must not leak into chat messages or chat unread counter
        assertTrue(aliceScreen.chats.first { it.id == groupA.s("id") }.messages.isEmpty())
        assertEquals(0, aliceScreen.chats.first { it.id == groupA.s("id") }.unread)

        // Mark posts seen clears unread dot
        alice.markPostsSeen()
        assertFalse(alice.project().newPosts)

        // Alice replies & takes
        alice.postAction(groupA, postUid, "post-reply", "Nice news!")
        assertTrue(bob.incoming(alice.takeEvents().single()))
        assertEquals("Nice news!", bob.project().posts.single().replies.single().text)

        // Admin marking post as aggressive folds it for non-author viewers
        alice.postAction(groupA, postUid, "post-take", "aggressive")
        assertTrue(bob.incoming(alice.takeEvents().single()))
        assertEquals("aggressive", alice.project().posts.single().folded)
        // Author never sees own post folded
        assertEquals("", bob.project().posts.single().folded)

        // Alice shares Bob's post to Work group
        val copyUid = alice.sharePost(groupA.s("id"), postUid, groupA2.s("id"))
        alice.takeEvents()
        assertEquals(2, alice.project().posts.size)
        val sharedView = alice.project().posts.first { it.uid == copyUid }
        assertEquals("Bob", sharedView.sharedFrom)
        assertEquals(1, sharedView.shareHops)

        // Alice publishes a post and Bob reports it to Alice (admin) using MLS sealFor/openFrom
        val alicePostUid = alice.sendPost(groupA, "Admin post", "news", shareable = false)
        assertTrue(bob.incoming(alice.takeEvents().single()))
        bob.postAction(groupB, alicePostUid, "post-report", "spam")
        assertTrue(alice.incoming(bob.takeEvents().single()))
        // Reporter has it hidden locally
        assertTrue(bob.project().posts.none { it.uid == alicePostUid })
        // Admin sees decrypted report
        val reported = alice.project().posts.first { it.uid == alicePostUid }
        assertEquals(1, reported.reports.size)
        assertEquals("spam", reported.reports.single().reason)
        alice.postAction(groupA, alicePostUid, "dismissReports")
        assertTrue(alice.project().posts.first { it.uid == alicePostUid }.reports.isEmpty())

        // Bob deletes original post -> Alice cascades deletion to Work copy!
        bob.postAction(groupB, postUid, "post-del")
        assertTrue(alice.incoming(bob.takeEvents().single()))
        assertTrue(alice.project().posts.none { it.uid == postUid || it.uid == copyUid })
    }

    @Test
    fun implausibleSenderTimeBecomesTheTimeOfReceipt() {
        val (alice, bob, rooms) = pairAccounts()
        val (groupA, groupB) = rooms
        fun receive(payload: Obj) {
            bob.transmit(groupB, payload)
            assertTrue(alice.incoming(bob.takeEvents().single()))
        }

        val plausible = now() - 20 * 86_400_000L
        receive(obj("text" to "Из офлайна", "ts" to plausible))
        assertEquals(plausible, groupA.history().single().getLong("ts"))
        val target = groupA.history().single().s("uid")

        // Zero, negative, seconds instead of milliseconds, and the far future.
        for (claimed in listOf(0L, -5L, now() / 1000, now() + 3_600_000L)) {
            val before = now()
            receive(obj("text" to "Сообщение", "ts" to claimed))
            receive(obj("t" to "post", "p" to "news", "text" to "Пост", "ts" to claimed))
            receive(obj("t" to "edit", "to" to ref(target), "text" to "Правка", "ts" to claimed))
            val received = before..now()
            assertTrue("message $claimed", groupA.history().last().getLong("ts") in received)
            assertTrue("post $claimed", groupA.posts().last().getLong("ts") in received)
            val edited = groupA.history().first { it.s("uid") == target }
            assertTrue("edit $claimed", edited.getLong("editedAt") in received)
        }
        assertEquals(4, groupA.posts().size)
    }
}
