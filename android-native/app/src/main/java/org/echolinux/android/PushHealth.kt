package org.echolinux.android

// An answered request proves that the Watcher, the Gateway and Google work. So about once a day Echo
// renews one subscription early. A missing answer does not tell which server is silent. If several
// requests in a row get none, Echo takes another pair from the signed list. The servers see ordinary
// renewals. Old versions of Echo can't learn any of this later.
//
// data.pushHealth:
//   pair     the servers that check, misses, silent and last are about
//   check    the time of the next check
//   misses   requests in a row without an answer
//   silent   for how long there has been no answer
//   last     when Echo noticed the last miss
//   moves    changes of a silent pair since the last answer
//   moved    the time of the last one
//   failed   silent pairs: "watcher", "gateway" and the time "at"

private const val MINUTE = 60000L
private const val HOUR = 60 * MINUTE
private const val DAY = 24 * HOUR

/** A code usually comes in seconds, and Google keeps it for 90. A later one still counts. */
internal const val ANSWER = 90000L

/** The Watcher does not answer older requests from the history of a relay. */
private const val FRESH = 10 * MINUTE

/**
 * Who opens Echo every day at the same time makes a check nearly each time. A check that is planned
 * later than the maximum comes from a wrong clock, so the pauses in [RETRIES] have to be shorter.
 */
private const val CHECK_MIN = 16 * HOUR
private const val CHECK_MAX = 24 * HOUR

/** Pauses without an answer. The Watcher allows three renewals of a chat, then one an hour. */
internal val RETRIES = listOf(20 * MINUTE, 2 * HOUR, 9 * HOUR)

/** Soon repeated requests are for the same chat, or the Watcher would see which chats go together. */
private const val SAME_CHAT = 6 * HOUR

/** Longer than a night, a repair or a restart of a server. */
private const val SILENCE = 20 * HOUR

/** A pause counts for no more. So it takes three requests, and a jump of the clock is not enough. */
private const val PAUSE = 12 * HOUR

/** The change follows a miss at once. Later the servers may work again. */
private const val NOTICE = HOUR

/** Pauses after each change. If Google or Tor is down, no pair answers, and moving is useless. */
private val HOLDS = listOf(DAY, 2 * DAY, 4 * DAY, 7 * DAY)

/** For how long to avoid a silent pair. After that its servers may be repaired. */
private const val AVOID = 7 * DAY

/** Automatic changes bring at most four in that time, but the user can press the button more often. */
private const val MAX_FAILED = 16

/** From the pause to a quarter more, so that phones do not act together. */
internal fun later(time: Long, pause: Long) = time + spread(pause, pause + pause / 4)

/** Whether [at] is still ahead. After a jump of the clock it could be further than any [pause]. */
internal fun ahead(at: Long, time: Long, pause: Long) = at - time in 1..pause + pause / 4

/** What a request without an answer says at this moment. */
internal enum class Phone {
    READY, // the user is in Echo, and the phone can receive an answer
    UNSURE, // in the background, or Google is still registering the phone
    OFFLINE,
    FAULTY, // no registration with Google, or Android forbids notifications
}

/** The numbers of the two servers, the Watcher first. */
internal fun Obj.servers() =
    optJSONObject("watcher")?.s("id").orEmpty() to optJSONObject("gateway")?.s("id").orEmpty()

private fun Account.servers() =
    data.optJSONObject("push")?.servers()?.let { it.first + it.second }.orEmpty()

/** What was noticed about other servers does not count for the present ones. */
private fun Account.health(): Obj {
    val saved = data.optJSONObject("pushHealth") ?: return obj()
    return if (saved.s("pair") == servers()) saved.without()
    else saved.without("check", "misses", "silent", "last")
}

private fun Account.updateHealth(change: Obj.() -> Unit) {
    data.put("pushHealth", health().put("pair", servers()).apply(change))
}

internal fun Account.checkDue(time: Long) =
    health().optLong("check") - time !in 1..CHECK_MAX

/** Which of the working subscriptions to renew early. */
internal fun Account.checks(working: List<String>, time: Long): List<String> {
    if (working.isEmpty() || !checkDue(time)) return emptyList()
    val leases = data.o("leases")
    val asked = working.filter { leases.o(it).has("ask") }
    val recent = asked.filter { time - leases.o(it).optLong("asked") in 0 until SAME_CHAT }
    return recent.ifEmpty { working - asked.toSet() }.ifEmpty { working }
}

/**
 * After each request. It can only put off the next check, or a new chat that the Watcher refuses
 * would cause many checks of the others.
 */
internal fun Account.pushAsked(time: Long) {
    val next = later(time, RETRIES[health().optInt("misses").coerceAtMost(RETRIES.size - 1)])
    if (checkDue(time) || health().getLong("check") < next) updateHealth { put("check", next) }
}

/** Any answer to a request made at the time [asked] shows that the servers work. */
internal fun Account.pushAnswered(asked: Long) {
    // They have been silent, so there is no need to wait with the other chats.
    if (health().has("misses")) askAgain()
    updateHealth {
        for (k in listOf("misses", "silent", "last", "moves")) remove(k)
        put("check", asked + spread(CHECK_MIN, CHECK_MAX))
    }
}

private fun Account.askAgain() {
    val leases = data.optJSONObject("leases") ?: return
    for (cid in leases.namesList()) leases.o(cid).remove("next")
}

/** A relay has the request of this [lease]. Only now a missing answer means something. */
internal fun pushSent(lease: Obj, time: Long) {
    if (lease.has("ask") && time - lease.optLong("asked") in 0 until FRESH) lease.put("sent", time)
}

private fun Account.decided(phone: Phone, time: Long): List<Obj> {
    val leases = data.optJSONObject("leases") ?: return emptyList()
    return leases.namesList().map(leases::o).filter {
        val waiting = time - it.optLong("sent") in 0 until ANSWER
        it.has("sent") &&
            when (phone) {
                Phone.READY -> !waiting
                Phone.UNSURE -> false
                Phone.OFFLINE -> waiting // the answer could not come
                Phone.FAULTY -> true
            }
    }
}

internal fun Account.verdictDue(phone: Phone, time: Long) = decided(phone, time).isNotEmpty()

/** Counts the requests that have got no answer. Call it after looking for new codes. */
internal fun Account.countMisses(phone: Phone, time: Long): Boolean {
    val decided = decided(phone, time)
    if (decided.isEmpty()) return false
    fun accepted(lease: Obj) = (lease.optJSONObject("live")?.getLong("expires") ?: 0) > time / 1000
    val leases = data.o("leases")
    val pair = data.optJSONObject("push")
    val present = notified().keys.mapNotNull(leases::optJSONObject).filter { it.isFor(pair) }
    // The Watcher can refuse a new chat, for example if it is full. A subscription that it has
    // accepted keeps its place, so only such ones count if there are any.
    val fair = present.filter(::accepted).ifEmpty { present }
    val missed = phone == Phone.READY && decided.any { it in fair && time > it.getLong("sent") }
    decided.forEach { it.remove("sent") }
    if (missed)
        updateHealth {
            val pause = if (has("last")) (time - getLong("last")).coerceIn(0, PAUSE) else 0
            put("misses", optInt("misses") + 1)
            put("silent", optLong("silent") + pause)
            put("last", time)
        }
    return true
}

internal fun Obj.isFor(pair: Obj?) =
    pair != null && (o("watcher").s("id") to s("gateway")) == pair.servers()

/** The servers have not answered for so long that they look abandoned. */
internal fun Account.pushSilent() = health().optLong("silent") >= SILENCE

/** Whether Echo may change the servers by itself now. */
internal fun Account.mayMove(time: Long): Boolean {
    val health = health()
    val hold = HOLDS[(health.optInt("moves") - 1).coerceIn(HOLDS.indices)]
    return pushSilent() &&
        time - health.optLong("last") in 0 until NOTICE &&
        time - health.optLong("moved") !in 0 until hold
}

/** Pairs that did not answer in the last days. */
internal fun Account.failedPairs(time: Long): List<Pair<String, String>> =
    failed(time).map { it.s("watcher") to it.s("gateway") }

private fun Account.failed(time: Long) =
    health().optJSONArray("failed")?.objects().orEmpty().filter {
        time - it.getLong("at") in 0 until AVOID
    }

/**
 * All changes of the servers come here, null means none for now. A pair that did not answer is
 * remembered, and the next automatic change has to wait. With [again] ask at once.
 */
internal fun Account.changePush(pair: Obj?, again: Boolean = false, time: Long = now()) {
    val old = data.optJSONObject("push")
    if (old != null && pair != null && old.servers() != pair.servers() && pushWaiting(time).second > 0) {
        val (watcher, gateway) = old.servers()
        val failed = failed(time) + obj("watcher" to watcher, "gateway" to gateway, "at" to time)
        updateHealth {
            put("failed", Arr(failed.takeLast(MAX_FAILED)))
            put("moves", optInt("moves") + 1)
            put("moved", time)
        }
    }
    if (pair == null) data.remove("push") else data.put("push", pair)
    if (again) {
        askAgain()
        updateHealth { remove("check") }
    }
}
