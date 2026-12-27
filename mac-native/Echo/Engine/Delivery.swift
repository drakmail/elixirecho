import Foundation

struct Retry {
    var attempts = 0
    var next = 0
    var refused = Set<Int>()
    var delayed = false
    mutating func schedule(_ time: Int) {
        next = time + min(300_000, 5_000 << min(attempts, 6))
        attempts += 1
        refused = []
    }
}

extension Engine {
    func publish(_ tag: String, _ content: String, ephemeral: Bool = false, chat: String = "", message: String = "")
        throws
    {
        var item: J = ["token": newID(), "net": network, "chat": chat, "message": message, "at": now, "tag": tag]
        if content.utf8.count > 100000 && !ephemeral {
            try require(content.utf8.count <= 4 * 1_048_576, "Event too large")
            item["upload"] = content
        } else {
            let event = try Nostr.sign(ephemeral ? 21445 : 445, [["h", tag]], content)
            remember(event.s("id"))
            item["event"] = event
        }
        pending.append(item)
    }

    func status(_ item: J, _ status: String) throws {
        let key = item.s("message")
        guard !key.isEmpty, let c = try? find(item.s("chat")) else { return }
        if var m = try c.history.get(key), !m.b("deleted"), m.s("delivery").isEmpty, m.s("status") != status {
            m["status"] = status
            c.put(m)
        }
        if let i = c.posts.firstIndex(where: { $0.s("id") == key }), c.posts[i].s("status") != status {
            c.posts[i]["status"] = status
        }
    }

    func retryPending(_ c: Entry, _ key: String) throws -> Bool {
        guard let job = pending.first(where: { $0.s("chat") == c.id && $0.s("message") == key }) else {
            return false
        }
        try status(job, "sending")
        afterCommit.append { [weak self] in self?.retry[job.s("token")] = nil }
        return true
    }

    private func expired(_ item: J, _ time: Int) -> Bool {
        time - item.i("at") >= (item.j("event").i("kind") == 21445 ? 10_000 : 2_592_000_000)
    }
    func expireJobs(_ time: Int) throws -> Bool {
        var changed = false
        for job in pending {
            let token = job.s("token")
            if expired(job, time) {
                try status(job, "failed")
                changed = true
            } else if time - job.i("at") >= 10_000 && !job.s("message").isEmpty && retry[token]?.delayed != true {
                try status(job, "retrying")
                afterCommit.append { [weak self] in self?.retry[token, default: Retry()].delayed = true }
                changed = true
            }
        }
        if changed { pending.removeAll { expired($0, time) } }
        return changed
    }

    func activeJob(_ job: J) -> Bool {
        guard job.echoNetwork == network && !inactiveTags.contains(job.s("tag")) else { return false }
        // Older persisted events may only carry the tag inside the signed event.
        let tags = job.j("event")["tags"] as? [[String]] ?? []
        return !tags.contains { $0.count >= 2 && $0[0] == "h" && inactiveTags.contains($0[1]) }
    }

    func acknowledge(_ id: String, _ accepted: Bool, _ relay: Int) {
        guard let item = pending.first(where: { activeJob($0) && $0.j("event").s("id") == id && !id.isEmpty })
        else { return }
        let token = item.s("token")
        do {
            if !accepted {
                retry[token, default: Retry()].refused.insert(relay)
                if connected.isSubset(of: retry[token]?.refused ?? []) && !item.s("message").isEmpty
                    && retry[token]?.delayed != true
                {
                    try transaction { try status(item, "retrying") }
                    retry[token, default: Retry()].delayed = true
                }
                return
            }
            try transaction {
                pending.removeAll { $0.s("token") == token }
                try status(item, "sent")
            }
            notifyPeers(item)
        } catch { report(error) }
    }

    /// Called only after a commit, on reconnect, or by the timer. Retries
    /// always reuse the original signed wire event, including after restart.
    func pump(opened: Int? = nil) {
        guard ready && !stopped, let route = routeForNetwork else { return }
        let time = now
        let tokens = Set((pending + inbox).map { $0.s("token") })
        retry = retry.filter { tokens.contains($0.key) }
        var waiting = Set<String>()
        var budget = 64
        for item in pending where activeJob(item) && !expired(item, time) {
            let token = item.s("token")
            let tag = item.s("tag")
            if waiting.contains(tag) { continue }
            if item["upload"] != nil {
                waiting.insert(tag)
                if (retry[token]?.next ?? 0) <= time { uploadEvent(item, via: route) }
                continue
            }
            guard !connected.isEmpty, budget > 0 else { continue }
            let due = (retry[token]?.next ?? 0) <= time
            let destinations = due ? connected : Set([opened].compactMap { $0 })
            guard !destinations.isEmpty else { continue }
            for i in destinations { send(i, ["EVENT", item.j("event")]) }
            if due { retry[token, default: Retry()].schedule(time) }
            budget -= 1
        }
    }

    private func uploadEvent(_ job: J, via route: NetworkRoute) {
        let token = job.s("token")
        guard inFlight.count < 4, inFlight.insert(token).inserted else { return }
        transferTask({
            try await Media.upload(bytes(job.s("upload")), ["name": "event"], via: route)
        }) { [self] result in
            inFlight.remove(token)
            guard !stopped, activeJob(job), let i = pending.firstIndex(where: { $0.s("token") == token }) else {
                return
            }
            do {
                let meta = try result.get()
                let event = try Nostr.sign(445, [["h", job.s("tag")]], "~blob " + json(meta).string)
                try transaction {
                    var signed = job
                    signed["upload"] = nil
                    signed["event"] = event
                    signed["token"] = newID()
                    pending[i] = signed
                    remember(event.s("id"))
                }
            } catch { deferJob(token, error) }
        }
    }

    private func deferJob(_ token: String, _ error: Error) {
        if error is CancellationError { return }
        retry[token, default: Retry()].schedule(now)
        if retry[token]?.attempts == 1 { report(error) }
    }

    /// The inbox owns accepted frames until their effects and deduplication
    /// marker commit together. Ephemeral frames are never spooled to disk.
    func drain() {
        guard ready && !stopped else { return }
        defer { transport.resumeReading() }
        relaying = false
        if !received.isEmpty {
            let batch = received.sorted { $0.i("created_at") < $1.i("created_at") }
            do {
                try transaction {
                    for packet in batch where packet.i("kind") != 21445 {
                        inbox.append(
                            packet.only("id", "tag", "content", "created_at").plus([
                                "token": newID(), "net": network,
                            ]))
                    }
                }
                received = []
                receivedBytes = 0
            } catch {
                report(error)
                return
            }
            for packet in batch where packet.i("kind") == 21445 { process(packet, packet.s("content")) }
        }
        var budget = 12
        let time = now
        for job in inbox where activeJob(job) && (retry[job.s("token")]?.next ?? 0) <= time {
            let content = job.s("content")
            if job["archive"] == nil && !subscriptions.contains(job.s("tag")) {
                discard(job)
            } else if content.hasPrefix("~blob ") || job["archive"] != nil {
                if let route = routeForNetwork { downloadEvent(job, via: route) }
            } else if budget > 0 {
                budget -= 1
                process(job, content)
            } else {
                relaying = true
                transport.queue.asyncAfter(deadline: .now() + 0.01) { [weak self] in self?.drain() }
                break
            }
        }
    }

    private func process(_ job: J, _ content: String) {
        let id = job.s("id")
        var routed = false
        do {
            try transaction {
                if !seen.contains(id) && subscriptions.contains(job.s("tag")) {
                    try route(job.s("tag"), content)
                    if peeks[job.s("tag")] == nil { remember(id) }
                }
                routed = true
                inbox.removeAll { $0.s("token") == job.s("token") }
            }
            deferredIDs.remove(id)
        } catch {
            // A failed COMMIT is retryable. A malformed protocol frame is
            // quarantined for this session, never marked as delivered.
            if error is WaitingForEpoch {
                retry[job.s("token"), default: Retry()].schedule(now)
            } else if routed || error is StorageFailure {
                deferJob(job.s("token"), error)
            } else {
                discard(job)
            }
        }
    }
    private func discard(_ job: J) {
        do {
            if job["token"] != nil { try transaction { inbox.removeAll { $0.s("token") == job.s("token") } } }
            deferredIDs.remove(job.s("id"))
            if rejected.count >= 2000 { rejected.removeAll() }
            rejected.insert(job.s("id"))
        } catch { deferJob(job.s("token"), error) }
    }
    private func downloadEvent(_ job: J, via route: NetworkRoute) {
        let token = job.s("token")
        guard inFlight.count < 4, !inFlight.contains(token) else { return }
        let meta: J
        do {
            if job["archive"] != nil {
                meta = job.j("archive")
            } else {
                meta = try object(bytes(String(job.s("content").dropFirst(6))))
                try require(meta.i("size") <= 4 * 1_048_576)
            }
            try Media.validate(meta)
        } catch {
            discard(job)
            return
        }
        blobTimes.removeAll { now - $0 > 600000 }
        guard blobTimes.count < 30 else { return }
        blobTimes.append(now)
        inFlight.insert(token)
        transferTask({ try await Media.download(meta, via: route) }) { [self] result in
            inFlight.remove(token)
            guard !stopped, activeJob(job), inbox.contains(where: { $0.s("token") == token }) else { return }
            do {
                let data = try result.get()
                if job["archive"] != nil {
                    let archive = try object(data)
                    try transaction {
                        if let link = links.first(where: { $0.id == job.s("link") && $0.d.b("confirmed") }) {
                            try installArchive(link, job.s("type"), archive)
                        }
                        inbox.removeAll { $0.s("token") == token }
                    }
                } else {
                    process(job, data.string)
                }
            } catch { deferJob(token, error) }
        }
    }
}
