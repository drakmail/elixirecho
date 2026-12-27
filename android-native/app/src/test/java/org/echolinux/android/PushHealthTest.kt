package org.echolinux.android

import java.security.interfaces.ECPublicKey
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

private const val SECOND = 1000L
private const val MINUTE = 60 * SECOND
private const val HOUR = 60 * MINUTE
private const val DAY = 24 * HOUR

/** Silent servers, in simulated time. The rules are in PushHealth.kt. */
class PushHealthTest {
    private val start = 1_900_000_000_000L // far enough from the real time
    private val luck = Random(47)

    private class Request(val time: Long, val command: Obj)

    /**
     * Watchers, Gateways, relays and Google. The answers follow services/push/internal/watcher,
     * where TestDailyChecksOfThePhone has the same pauses.
     */
    private inner class World(watchers: Int, gateways: Int) {
        val watchers = List(watchers) { Node("Watcher $it") }
        val gateways = List(gateways) { Node("Gateway $it", true) }
        val down = mutableSetOf<Node>()
        var google = true
        var relays = true
        var lost = 0.0
        val refused = mutableSetOf<String>() // labels of chats
        val requests = mutableListOf<Request>()
        private val leases = mutableMapOf<String, Obj>()
        private val budgets = mutableMapOf<String, Long>()
        private val key = TestKey("primary")
        private var version = 0
        private val store =
            object : CatalogStore {
                var file: ByteArray? = null

                override fun read() = file

                override fun write(file: ByteArray) = Unit

                override var plan = start + HOUR to 0
            }
        var catalog = catalog(remote = false)

        /** A new process with the list that the owner has just signed. */
        fun publish(watchers: List<Node> = this.watchers, gateways: List<Node> = this.gateways) {
            val list = Servers(watchers.map { it.node }, gateways.map { it.node }).canonical()
            store.file = key.sign(++version, list)
            catalog = catalog(remote = true)
        }

        fun catalog(remote: Boolean): PushCatalog {
            val source =
                if (remote)
                    CatalogSource(
                        listOf("https://one.invalid/", "https://two.invalid/"),
                        listOf(key.public, TestKey("backup").public),
                    )
                else CatalogSource(emptyList(), emptyList())
            val bundled = Servers(watchers.map { it.node }, gateways.map { it.node }).canonical()
            return PushCatalog(source, bundled, store, { it() }, { start })
        }

        init {
            publish()
        }

        /** The answer comes to the phone through Google. */
        fun receive(event: Obj, time: Long, ahead: Long): String? {
            val watcher = watchers.single { it.node.s("id") == Wire.destination(event) }
            val command = watcher.command(event)
            requests += Request(time, command)
            val left = command.getLong("expires") - time / 1000
            if (watcher in down || ahead > 5 * MINUTE || left !in 1..LEASE_SECONDS + 600) return null
            val owner = command.s("owner")
            if (command.s("op") == "drop") {
                leases.remove(owner)
                return null
            }
            if (command.has("code")) {
                leases[owner] = command.put("watcher", watcher.node.s("id"))
                return null
            }
            if (owner in leases) {
                // Three at once, then one an hour.
                val full = budgets[owner] ?: 0
                assertTrue("The Watcher refuses a renewal", full - time <= 2 * HOUR)
                budgets[owner] = maxOf(full, time) + HOUR
            } else if (command.s("tag") in refused) return null
            val gateway = gateways.single { it.node.s("id") == command.s("gateway") }
            if (gateway in down || !google || luck.nextDouble() < lost) return null
            return code(command.s("box"))
        }

        fun lease(owner: String) = leases[owner]

        fun serves(owner: String, time: Long): Boolean {
            val lease = leases[owner] ?: return false
            return google &&
                lease.getLong("expires") > time / 1000 &&
                down.none { it.node.s("id") in listOf(lease.s("watcher"), lease.s("gateway")) }
        }
    }

    private fun code(box: String) =
        (box.toByteArray().sha().copyOf(6) + randomBytes(16)).url64()

    private val point = P256.raw(P256.generate().public as ECPublicKey).url64()
    private val secret = randomBytes(16).url64()

    private inner class Device(val world: World, chats: Int = 3, pair: Obj? = null) {
        var a = mobile()
        var ahead = 0L // of the real time
        var phone = Phone.READY
        var permitted = true
        val moves = mutableListOf<Long>()
        private val inbox = mutableListOf<Pair<Long, String>>()
        private val consent =
            object : PushConsent {
                override val expected = true
                override val permitted
                    get() = this@Device.permitted

                override fun matches(vapid: String) = true
            }

        init {
            repeat(chats) { a.newGroup("Чат $it") }
            a.data.put("push", pair ?: world.catalog.servers.select().put("ours", true))
        }

        val pair
            get() = a.data.o("push")

        fun choice(time: Long) = PushChoice(world.catalog, consent) { time + ahead }

        /** Google gives another address for each Gateway. */
        val sub
            get() =
                a.data.optJSONObject("push")?.let {
                    val name = it.o("gateway").s("id")
                    obj(
                        "endpoint" to "https://fcm.googleapis.com/wp/$name",
                        "auth" to secret,
                        "p256dh" to point,
                    )
                }

        /** What EchoModel does every second. */
        fun tick(time: Long, open: Boolean = true) {
            val clock = time + ahead
            if (open) {
                val old = a.data.optJSONObject("push")
                val next = choice(time).review(a, phone)
                if (next !== old) {
                    if (old != null && next?.servers() != old.servers()) moves += time
                    a.changePush(next, time = clock)
                }
            }
            val codes = inbox.filter { it.first <= time }
            inbox -= codes.toSet()
            val now = if (open) phone else Phone.UNSURE
            if (codes.isNotEmpty() || a.pushDue(sub, clock, now))
                a.syncPush(sub, codes = codes.map { it.second }, time = clock, phone = now)
            if (!world.relays) return
            val event = a.pushQueue().singleOrNull() ?: return
            world.receive(event, time, ahead)?.let { inbox += time + 5 * SECOND to it }
            assertTrue(a.ackPush(event.s("id"), clock))
        }

        /** The process starts, the user looks at the chats and leaves. Returns the end. */
        fun visit(from: Long, length: Long, step: Long = 5 * SECOND): Long {
            a = Account(a.persistent().copy())
            var time = from + 15 * SECOND // Tor and the relays
            while (time < from + length) {
                tick(time)
                time += step
            }
            while (a.pushBusy(sub, time + ahead) && time < from + length + 10 * MINUTE) {
                tick(time, open = false)
                time += step
            }
            return time
        }

        fun works(time: Long): Boolean {
            val leases = a.data.optJSONObject("leases") ?: return false
            return a.chats.all { c ->
                !c.notifies() ||
                    leases.optJSONObject(c.s("id"))?.let { world.serves(it.s("owner"), time) } == true
            }
        }

        fun health() = a.data.optJSONObject("pushHealth") ?: obj()

        fun lease(chat: Int = 0) = a.data.o("leases").o(a.chats[chat].s("id"))
    }

    /** How somebody uses Echo: the times and lengths of the visits of one day. */
    private fun daily(minutes: Long): (Long) -> List<Pair<Long, Long>> {
        val usual = luck.nextLong(7 * HOUR, 22 * HOUR)
        return { day -> listOf(day + usual + luck.nextLong(-HOUR, HOUR) to minutes * MINUTE) }
    }

    private fun hours(): (Long) -> List<Pair<Long, Long>> = { day ->
        listOf(8, 13, 19).map { day + it * HOUR + luck.nextLong(-HOUR, HOUR) to 2 * HOUR }
    }

    private fun Device.live(
        days: IntRange,
        habit: (Long) -> List<Pair<Long, Long>>,
        seen: (Long) -> Unit = {},
    ) {
        for (day in days) for ((from, length) in habit(start + day * DAY)) {
            visit(from, length, if (length > HOUR) 2 * MINUTE else 5 * SECOND)
            seen(from + length)
        }
    }

    /** All chats are connected, and the first check is not due yet. */
    private fun World.device(chats: Int = 3, pair: Obj? = null) =
        Device(this, chats, pair).also {
            it.visit(start, 5 * MINUTE)
            assertTrue(it.works(start + 5 * MINUTE))
            requests.clear()
        }

    private fun pair(w: Node, g: Node, ours: Boolean = true) =
        obj("watcher" to w.node, "gateway" to g.node, "ours" to ours)

    private fun World.asks() = requests.filter { it.command.s("op") == "set" && !it.command.has("code") }

    @Test
    fun aCheckKeepsTheOldSubscription() {
        val world = World(3, 3)
        val device = world.device()
        val a = device.a
        val before = a.data.o("leases").copy()
        assertFalse(a.pushDue(device.sub, start + 15 * HOUR, Phone.READY))
        val time = start + DAY + HOUR
        // Only while Echo is open and everything works.
        for (phone in Phone.entries)
            assertEquals(phone == Phone.READY, a.pushDue(device.sub, time, phone))
        assertFalse(a.pushBusy(device.sub, time))

        assertTrue(a.syncPush(device.sub, time = time, phone = Phone.READY))
        // Nobody has to stay connected for a check, not even to send it.
        assertFalse(a.pushBusy(device.sub, time))
        val event = a.pushQueue().single()
        val answer = checkNotNull(world.receive(event, time, 0))
        assertTrue(a.ackPush(event.s("id"), time))
        assertFalse(a.pushBusy(device.sub, time + SECOND))
        val ask = world.requests.single().command
        assertFalse(ask.has("code"))
        val cid = before.namesList().single { before.o(it).s("owner") == ask.s("owner") }
        fun box() = world.lease(ask.s("owner"))!!.s("box")
        // The same subscription as before, on the phone and at the Watcher.
        assertEquals(before.o(cid).o("live").toString(), a.data.o("leases").o(cid).o("live").toString())
        assertEquals(before.o(cid).o("live").s("box"), box())
        assertEquals(0 to 0, a.pushWaiting(time))
        assertFalse(a.pushDue(device.sub, time + 20 * SECOND, Phone.READY))

        // The code can wait until the user opens Echo again.
        val later = time + 5 * HOUR
        assertTrue(a.syncPush(device.sub, codes = listOf(answer), time = later, phone = Phone.READY))
        assertFalse(a.pushBusy(device.sub, later))
        world.receive(a.pushQueue().single(), later, 0)
        assertTrue(a.ackPush(a.pushQueue().single().s("id"), later))
        assertEquals(ask.s("box"), box())
        assertEquals(ask.s("box"), a.data.o("leases").o(cid).o("live").s("box"))
        for (other in before.namesList() - cid)
            assertEquals(before.o(other).toString(), a.data.o("leases").o(other).toString())
        // The day starts with the request, not with the answer.
        assertFalse(a.checkDue(time + 16 * HOUR - 1))
        assertTrue(a.checkDue(time + DAY))
    }

    @Test
    fun workingServersSeeOneRequestADay() {
        val world = World(3, 3)
        for (chats in listOf(1, 3)) for (habit in listOf(daily(1), daily(4), hours())) {
            world.requests.clear()
            world.lost = 0.0
            val device = Device(world, chats)
            device.live(0..0, habit)
            world.lost = 0.1
            device.live(1..29, habit) { assertTrue(device.works(it)) }
            assertTrue(device.moves.isEmpty())
            val asks = world.asks().filter { it.time > start + 2 * DAY }
            // A few are repeated because every tenth answer gets lost.
            assertTrue("${asks.size}", asks.size in 24..42)
            // The Watcher does not see two chats of one phone together. Only two ordinary renewals
            // can meet by chance.
            val close = asks.zipWithNext().count { (one, two) ->
                one.command.s("owner") != two.command.s("owner") && two.time - one.time < 6 * HOUR
            }
            assertTrue("$close", close <= 2)
        }
    }

    @Test
    fun aRenewalCountsAsACheck() {
        val world = World(1, 1)
        val device = world.device(chats = 2)
        val time = start + 12 * DAY // both have to be renewed
        device.visit(time, 5 * MINUTE)
        assertEquals(2, world.asks().size)
        assertFalse(device.a.checkDue(time + 15 * HOUR))
        // Several requests at the same time do not make the silence longer.
        world.down += world.watchers[0]
        world.requests.clear()
        device.visit(time + 12 * DAY, 5 * MINUTE)
        assertEquals(2, world.asks().size)
        assertTrue(device.health().has("misses"))
        assertTrue(device.health().getLong("silent") < MINUTE)
    }

    /** Requests are repeated with the same envelope, so an answer can come shortly before its end. */
    @Test
    fun aLateAnswerDoesNotOutliveItsSubscription() {
        val world = World(1, 1)
        val device = world.device(chats = 1)
        world.google = false
        device.live(1..9, daily(4))
        assertTrue(device.works(start + 2 * DAY).not() && device.lease().has("ask"))
        world.google = true
        for (day in 10..40) {
            device.live(day..day, daily(4))
            val live = device.lease().o("live")
            assertTrue(live.getLong("renew") < live.getLong("expires") * 1000)
            assertTrue("day $day", device.works(start + (day + 1) * DAY))
        }
        // Such a state heals itself too.
        val live = device.lease().o("live")
        live.put("expires", (start + 41 * DAY) / 1000).put("renew", start + 50 * DAY)
        device.a.data.o("pushHealth").put("check", start + 42 * DAY + 23 * HOUR)
        device.visit(start + 42 * DAY, 4 * MINUTE)
        assertTrue(device.works(start + 43 * DAY))
    }

    private fun Device.leaveDeadServers(habit: (Long) -> List<Pair<Long, Long>>): Pair<Long, Long> {
        val dead = start + 3 * DAY
        live(0..2, habit)
        assertTrue(works(dead) && moves.isEmpty())
        world.down += if (luck.nextBoolean()) world.watchers[0] else world.gateways[0]
        var back = 0L
        live(3..12, habit) { if (back == 0L && works(it)) back = it }
        val old = world.watchers[0].node.s("id") to world.gateways[0].node.s("id")
        val new = pair.servers()
        // Nobody knows which server is silent, so both have changed. The old ones are avoided.
        assertTrue(old.first != new.first && old.second != new.second)
        assertEquals(listOf(old), a.failedPairs(moves.single() + 7 * DAY - 1))
        assertTrue(a.failedPairs(moves.single() + 7 * DAY).isEmpty())
        assertTrue(works(start + 13 * DAY))
        world.down.clear()
        return moves.single() - dead to back - dead
    }

    /** Every visit starts a new process with the saved profile. */
    @Test
    fun aDeadPairIsReplacedInDays() {
        val world = World(20, 10)
        val limits =
            listOf(
                Triple("a minute a day", { daily(1) }, 5 * DAY),
                Triple("four minutes a day", { daily(4) }, 4 * DAY),
                Triple("hours a day", ::hours, 2 * DAY + 16 * HOUR),
            )
        for ((name, habit, limit) in limits) {
            val found =
                List(15) {
                    Device(world, pair = pair(world.watchers[0], world.gateways[0]))
                        .leaveDeadServers(habit())
                }
            val back = found.map { it.second / HOUR }.sorted()
            println("$name: notifications are back after $back hours")
            assertTrue(back.last() * HOUR <= limit && back[back.size / 2] * HOUR <= limit - 18 * HOUR)
            // A night without an answer is not enough.
            assertTrue(found.all { it.first > 20 * HOUR })
        }
    }

    @Test
    fun phonesOfADeadPairDoNotMoveTogether() {
        val world = World(4, 4)
        val moves =
            List(60) {
                val device = Device(world, 1, pair(world.watchers[0], world.gateways[0]))
                val always = { day: Long -> listOf(day to DAY - MINUTE) }
                device.live(0..1, always)
                world.down += world.watchers[0]
                device.live(2..4, always)
                world.down.clear()
                (device.moves.single() - start) / HOUR
            }
        val busiest = moves.groupingBy { it }.eachCount().values.max()
        assertTrue("$busiest of ${moves.size} in an hour", busiest <= moves.size / 3)
        assertTrue(moves.max() - moves.min() >= 12)
    }

    /** Google, the relays or Tor can be down for everybody. */
    @Test
    fun anOutageDoesNotMakePhonesJump() {
        for (relays in listOf(true, false)) for (habit in listOf({ daily(1) }, { daily(4) }, ::hours)) {
            val world = World(20, 10)
            val devices = List(4) { Device(world) }
            val weeks = IntArray(5)
            for (device in devices) {
                val times = habit()
                world.google = true
                world.relays = true
                device.live(0..1, times)
                if (relays) world.google = false else world.relays = false
                device.live(2..36, times)
                for (week in weeks.indices) {
                    val from = start + (2 + 7 * week) * DAY
                    val count = device.moves.count { it in from until from + 7 * DAY }
                    weeks[week] = maxOf(weeks[week], count)
                }
                assertTrue(device.moves.zipWithNext().all { (one, two) -> two - one >= DAY })
                world.google = true
                world.relays = true
                // The subscriptions have ended long ago. One visit repairs everything.
                device.live(37..38, times)
                assertTrue(device.works(start + 39 * DAY))
                assertFalse(device.a.pushSilent() || device.health().has("moves"))
            }
            println("Moves of one phone in each week, at most: ${weeks.toList()}")
            // Requests that no relay has accepted say nothing.
            if (relays) assertTrue(weeks[0] in 1..3 && weeks[1] <= 2 && weeks.drop(2).all { it <= 1 })
            else assertEquals(0, weeks.sum())
        }
    }

    /** Asks until the servers look silent. Returns the time of the last miss. */
    private fun Device.silence(from: Long): Long {
        var time = from
        while (!a.pushSilent()) {
            assertTrue(time - from < 3 * DAY)
            time += MINUTE
            tick(time)
        }
        return time
    }

    @Test
    fun faultsOfThePhoneDoNotCount() {
        val world = World(3, 3)
        val time = start + 2 * DAY
        fun misses(change: Device.(Long) -> Unit): Int {
            val device = world.device()
            world.google = false
            device.tick(time)
            assertTrue((0..2).any { device.lease(it).has("sent") })
            device.change(time)
            device.phone = Phone.READY
            device.tick(time + 5 * MINUTE)
            world.google = true
            return device.health().optInt("misses")
        }
        assertEquals(1, misses {})
        // Until the user returns nothing happens.
        assertEquals(1, misses { tick(it + 2 * MINUTE, open = false) })
        assertEquals(0, misses { phone = Phone.OFFLINE; tick(it + MINUTE) })
        // The connection went later, when there was nothing to expect anymore.
        assertEquals(1, misses { phone = Phone.OFFLINE; tick(it + 2 * MINUTE) })
        assertEquals(0, misses { phone = Phone.FAULTY; tick(it + 2 * MINUTE) })
        assertEquals(0, misses { a.chats.forEach { c -> c.put("notify", false) } })

        // No relay has taken the request, or it was too late for an answer.
        for (accepted in listOf(false, true)) {
            val device = world.device()
            assertTrue(device.a.syncPush(device.sub, time = time, phone = Phone.READY))
            if (accepted) device.a.ackPush(device.a.pushQueue().single().s("id"), time + 11 * MINUTE)
            assertFalse(device.a.syncPush(device.sub, time = time + 20 * MINUTE, phone = Phone.READY))
            assertFalse(device.health().has("misses"))
        }

        // The servers are silent, but now Echo can't use others.
        world.google = false
        val device = world.device0()
        val last = device.silence(time)
        for (phone in Phone.entries - Phone.READY)
            assertSame(device.pair, device.choice(last).review(device.a, phone))
        assertNotSame(device.pair, device.choice(last).review(device.a))
        // Later it needs a new miss.
        assertSame(device.pair, device.choice(last + HOUR).review(device.a))
    }

    private fun World.device0(): Device {
        val google = google
        this.google = true
        return device().also { this.google = google }
    }

    @Test
    fun oneRefusedChatIsNoReasonToMove() {
        val world = World(3, 3)
        val device = world.device()
        val c = device.a.newGroup("Новый")
        world.refused += c.s("tag")
        device.live(1..10, hours()) { assertEquals(1 to 1, device.a.pushWaiting(it)) }
        assertTrue(device.moves.isEmpty())
        // Its requests do not cause more checks of the other chats.
        assertTrue(world.asks().count { it.command.s("tag") != c.s("tag") } in 8..14)
        // A phone with this chat alone can only judge by it.
        for (other in device.a.chats) other.put("notify", other.s("id") == c.s("id"))
        device.live(11..13, hours())
        assertTrue(device.moves.isNotEmpty())
    }

    @Test
    fun aLateAnswerCounts() {
        val world = World(3, 3)
        val device = world.device(chats = 1)
        world.google = false
        val last = device.silence(start + 2 * DAY)
        assertEquals(1 to 1, device.a.pushWaiting(last))
        val a = device.a
        val answer = code(device.lease().o("ask").s("box"))
        assertTrue(a.syncPush(device.sub, codes = listOf(answer), time = last, phone = Phone.READY))
        assertFalse(a.pushSilent() || device.health().has("misses"))
        assertEquals(0 to 0, a.pushWaiting(last))
        assertSame(device.pair, device.choice(last).review(a))
    }

    @Test
    fun aClockCannotMoveOrStopPhones() {
        val jumps = listOf(-400 * DAY, -3 * DAY, -HOUR, HOUR, 3 * DAY, 400 * DAY)
        for (jump in jumps) {
            // The wrong time for a day, then the right one. The servers work.
            val world = World(4, 4)
            val device = world.device()
            device.ahead = jump
            device.visit(start + 2 * DAY, 3 * HOUR, MINUTE)
            device.ahead = 0
            device.live(3..5, daily(4))
            assertTrue("$jump", device.moves.isEmpty() && device.works(start + 6 * DAY))
            assertFalse(device.health().has("misses"))
            val asks = world.asks().size
            device.live(6..9, daily(4))
            // Two visits can be closer than a day, then the second one makes no check.
            assertTrue(world.asks().size - asks in 2..6)

            // The servers are dead, and the clock jumps after the first miss.
            world.down += world.watchers + world.gateways
            device.visit(start + 11 * DAY, 4 * MINUTE)
            assertTrue(device.health().has("misses"))
            device.ahead = jump
            device.visit(start + 11 * DAY + HOUR, 5 * HOUR, MINUTE)
            assertTrue("$jump", device.moves.isEmpty())
            // It changes nothing for long: a move, and later another one.
            device.live(12..22, hours())
            assertTrue("$jump ${device.moves}", device.moves.size in 2..4)
            device.ahead = 0
            device.live(23..33, hours())
            assertTrue("$jump ${device.moves}", device.moves.size in 3..7)
            assertTrue(device.moves.zipWithNext().all { (one, two) -> two - one >= 20 * HOUR })
        }
    }

    @Test
    fun aPairOfTheUserStays() {
        for (remote in listOf(true, false)) {
            val world = World(3, 3)
            world.catalog = world.catalog(remote)
            // Without the signed list even Echo's own pair stays.
            val device = world.device(pair = pair(world.watchers[0], world.gateways[0], ours = !remote))
            val pair = device.pair
            world.down += world.watchers[0]
            device.live(1..20, hours())
            assertEquals(pair.toString(), device.pair.toString())
            assertTrue(device.a.pushSilent())
            // The user sees it before the subscriptions end.
            assertEquals(3 to 3, device.a.pushWaiting(start + 5 * DAY))
            val chosen = device.choice(start + 21 * DAY).choose(device.a)!!
            if (remote) assertSame(device.pair, chosen)
            else assertNotEquals(pair.servers().first, chosen.servers().first)
            // The button asks again at once.
            world.down.clear()
            world.requests.clear()
            device.a.changePush(chosen, again = true, time = start + 21 * DAY)
            device.visit(start + 21 * DAY, 4 * MINUTE)
            assertTrue(device.works(start + 21 * DAY + HOUR))
            assertFalse(device.a.pushSilent())
        }
    }

    @Test
    fun staysIfNothingElseIsLeft() {
        val world = World(1, 1)
        val device = world.device(chats = 1)
        world.down += world.watchers
        val always = { day: Long -> listOf(day to DAY - MINUTE) }
        device.live(1..20, always)
        assertTrue(device.moves.isEmpty())
        val asks = world.asks().map { it.time }
        // Twice a day, also after the subscription has ended. Only a new envelope, about every ten
        // days, starts with the short pauses again.
        for (day in listOf(5, 18))
            assertTrue(asks.count { it in start + day * DAY until start + (day + 2) * DAY } in 3..8)
        world.down.clear()
        device.live(21..21, always)
        assertTrue(device.works(start + 22 * DAY))

        // With two Gateways the other one is worth a try, and later the first one again.
        val small = World(1, 2)
        val other = small.device()
        small.down += small.watchers
        other.live(1..30, always)
        assertTrue("${other.moves}", other.moves.size in 3..5)
        assertTrue(other.health().toString().length < 1000)
    }

    @Test
    fun theSignedListStillDecides() {
        val world = World(3, 3)
        val (w, g) = world.watchers to world.gateways
        val time = start + 2 * DAY
        fun silent(): Pair<Device, Long> {
            world.publish()
            world.google = true
            val device = world.device(pair = pair(w[0], g[0]))
            world.google = false
            return device to device.silence(time)
        }
        fun ids(watcher: Node, gateway: Node) = watcher.node.s("id") to gateway.node.s("id")

        // The owner has removed the silent Watcher, so the Gateway is probably fine.
        val (first, noticed) = silent()
        world.publish(watchers = w.drop(1))
        first.a.changePush(first.choice(noticed).review(first.a), time = noticed)
        val leave = first.pair.getLong("leave")
        assertTrue(leave in noticed..noticed + 6 * HOUR)
        val moved = first.choice(leave).review(first.a)!!
        assertEquals(g[0].node.s("id"), moved.servers().second)
        assertTrue(moved.getBoolean("ours") && !moved.has("leave"))
        // It is back in the list, still silent.
        world.publish()
        first.a.changePush(first.choice(noticed).review(first.a), time = noticed)
        assertTrue(!first.pair.has("leave") && first.a.pushSilent())
        val other = first.choice(noticed).review(first.a)!!.servers()
        val old = first.pair.servers()
        assertTrue(other.first != old.first && other.second != old.second)

        // An empty list is stronger. Then the new servers come, and the silent pair is avoided.
        val (second, last) = silent()
        second.a.changePush(second.choice(last).review(second.a), time = last)
        val current = second.pair.servers()
        world.publish(emptyList(), emptyList())
        second.a.changePush(second.choice(last).review(second.a), time = last)
        assertTrue(second.pair.has("leave"))
        assertNull(second.choice(last + 6 * HOUR).review(second.a))
        second.a.changePush(null, time = last + 6 * HOUR)
        assertFalse(second.a.pushSilent())
        assertNull(second.choice(last + 7 * HOUR).review(second.a))
        world.publish(w.take(2), g.take(2))
        repeat(20) {
            val pair = second.choice(last + DAY).review(second.a)!!.servers()
            assertEquals(ids(w[1], g[1]), pair)
        }
        // After a week everything is possible again.
        val pairs = List(100) { second.choice(last + 8 * DAY).review(second.a)!!.servers() }
        assertTrue(ids(w[0], g[0]) in pairs)
        assertNotEquals(current, ids(w[0], g[0]))
        assertTrue(second.moves.isEmpty())
    }

    @Test
    fun choosesTheLeastDoubtfulPair() {
        val world = World(3, 3)
        val (w, g) = world.watchers.map { it.node } to world.gateways.map { it.node }
        fun pair(i: Int, k: Int) = obj("watcher" to w[i], "gateway" to g[k])
        fun next(servers: Servers, pair: Obj, vararg failed: Obj) =
            List(60) { servers.replace(pair, failed.map { it.servers() })?.servers() }.toSet()

        val all = Servers(w, g)
        fun set(vararg pairs: Obj) = pairs.map { it.servers() }.toSet()
        assertEquals(
            set(pair(1, 1), pair(1, 2), pair(2, 1), pair(2, 2)),
            next(all, pair(0, 0), pair(0, 0)),
        )
        assertEquals(set(pair(2, 2)), next(all, pair(1, 1), pair(0, 0), pair(1, 1)))
        // Then every server is under suspicion. The Gateway stays: no new registration with Google.
        assertEquals(
            set(pair(0, 2), pair(1, 2)),
            next(all, pair(2, 2), pair(0, 0), pair(1, 1), pair(2, 2)),
        )
        val small = Servers(w.take(1), g.take(2))
        assertEquals(set(pair(0, 1)), next(small, pair(0, 0), pair(0, 0)))
        assertEquals(setOf(null), next(small, pair(0, 1), pair(0, 0), pair(0, 1)))
        // A server that has left the list. Without failures the Gateway stays.
        assertEquals(
            set(pair(0, 2), pair(1, 2)),
            next(Servers(w.take(2), g), pair(2, 2)),
        )
        assertEquals(set(pair(1, 1)), next(Servers(w.take(2), g.take(2)), pair(2, 0), pair(0, 0)))
    }

    @Test
    fun anOlderProfileGetsACheckToo() {
        val world = World(3, 3)
        val device = world.device()
        val a = device.a
        a.data.remove("pushHealth")
        assertEquals(0 to 0, a.pushWaiting(start + HOUR))
        device.visit(start + DAY, 5 * MINUTE)
        assertEquals(1, world.asks().size)
        assertTrue(device.works(start + 2 * DAY))
        // Turned off, only what was noticed about other servers is left.
        device.a.syncPush(null, consent = false, time = start + 2 * DAY)
        assertFalse(device.a.pushSilent())
    }

    /** Who can overload all other servers attracts phones only slowly. The numbers are in README. */
    @Test
    fun overloadSteersPhonesSlowly() {
        val world = World(20, 10)
        val own = world.watchers.take(2).toSet() to world.gateways.take(2).toSet()
        val devices =
            List(40) {
                Device(world, 1, pair(world.watchers[2 + it % 18], world.gateways[2 + it % 8]))
                    .also { device -> device.live(0..0, hours()) }
            }
        world.down += world.watchers - own.first + (world.gateways - own.second)
        for (device in devices) device.live(1..7, hours())
        val caught = devices.count { it.works(start + 8 * DAY) }
        println("After a week $caught of ${devices.size} use the servers that still answer")
        assertTrue(caught <= devices.size / 3)
    }
}
