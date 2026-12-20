import Foundation

enum Nostr {
    static func sign(_ kind: Int, _ tags: [[String]], _ content: String) throws -> J {
        let secret = [UInt8](randomBytes(32))
        var pub = [UInt8](repeating: 0, count: 32)
        var sig = [UInt8](repeating: 0, count: 64)
        try require(echo_sign(secret, nil, &pub, nil) == 1)
        let pk = B(pub).hex
        let time = now / 1000
        let tags = kind == 445 ? tags + [["expiration", String(time + 2_592_000)]] : tags
        let id = try json([0, pk, time, kind, tags, content] as [Any]).sha
        try require(echo_sign(secret, [UInt8](id), &pub, &sig) == 1)
        return [
            "pubkey": pk, "created_at": time, "kind": kind, "tags": tags, "content": content, "id": id.hex,
            "sig": B(sig).hex,
        ]
    }
    static func verifiedTag(_ event: J) throws -> String {
        let kind = event.i("kind")
        let pk = event.s("pubkey")
        let time = event.i("created_at")
        guard [445, 21445].contains(kind), time > 0, time <= now / 1000 + 600, pk.utf8.count == 64,
            event.s("sig").utf8.count == 128,
            let tags = event["tags"] as? [[String]],
            let tag = tags.first(where: { $0.count == 2 && $0.first == "h" })?[1]
        else { throw EchoError("Invalid Nostr event") }
        let digest = try json([0, pk, time, kind, tags, event.s("content")] as [Any]).sha
        let p = pk.unhex
        let s = event.s("sig").unhex
        try require(
            digest.hex == event.s("id") && p.count == 32 && s.count == 64
                && echo_verify([UInt8](p), [UInt8](digest), [UInt8](s)) == 1)
        return tag
    }
}
extension Engine {
    static let hosts = [
        "nos.lol", "relay.primal.net", "nostr.mom", "relay.snort.social", "relay.nostr.net", "nostr.girino.org",
    ]
    static let relays = hosts.map { "wss://" + $0 }
    func wake() {
        for i in Self.hosts.indices where !connected.contains(i) && !connecting.contains(i) {
            connecting.insert(i)
            var url = Self.relays[i]
            #if TESTING
                url = "ws://127.0.0.1:17777/" + Self.hosts[i]
            #endif
            do { try transport.connect(i, to: url) } catch {
                connecting.remove(i)
                report(error)
            }
            transport.queue.asyncAfter(deadline: .now() + 12) { [weak self] in
                if let self, connecting.contains(i) { transport.close(i) }
            }
        }
    }
    func relay(_ type: String, _ i: Int, _ value: String) {
        switch type {
        case "open":
            connecting.remove(i)
            connected.insert(i)
            failures[i] = 0
            subscribe(i)
            for item in pending { send(i, ["EVENT", item.j("event")]) }
            snapshot()
        case "close":
            connected.remove(i)
            connecting.remove(i)
            let delay = min(30, 1 << (failures[i] ?? 0))
            failures[i] = min(5, (failures[i] ?? 0) + 1)
            transport.queue.asyncAfter(deadline: .now() + Double(delay)) { [weak self] in
                if let self, !stopped { wake() }
            }
            snapshot()
        default:
            guard let a = (try? JSONSerialization.jsonObject(with: bytes(value))) as? [Any], a.count >= 2 else {
                return
            }
            switch a[0] as? String {
            case "AUTH":
                guard let challenge = a[1] as? String, challenge.count < 1024,
                    let event = try? Nostr.sign(22242, [["relay", Self.relays[i]], ["challenge", challenge]], "")
                else { return }
                send(i, ["AUTH", event])
            case "OK":
                guard a.count >= 3, a[2] as? Bool == true, let id = a[1] as? String,
                    let j = pending.firstIndex(where: { $0.j("event").s("id") == id })
                else { return }
                let item = pending.remove(at: j)
                status(item, "sent")
                notifyPeers(item)
                do { try flush() } catch { report(error) }
            case "EVENT":
                guard a.count >= 3, let e = a[2] as? J, !seen.contains(e.s("id")), received.count < 2000,
                    let tag = try? Nostr.verifiedTag(e), subscriptions.contains(tag)
                else { return }
                remember(e.s("id"))
                received.append(e.plus(["tag": tag]))
                if !relaying {
                    relaying = true
                    transport.queue.asyncAfter(deadline: .now() + 0.08) { [weak self] in self?.drain() }
                }
            default: break
            }
        }
    }
    func drain() {
        relaying = false
        let batch = received.sorted { $0.i("created_at") < $1.i("created_at") }
        received = []
        for packet in batch {
            do {
                var content = packet.s("content")
                if content.hasPrefix("~blob ") {
                    blobTimes.removeAll { now - $0 > 600000 }
                    let meta = try object(bytes(String(content.dropFirst(6))))
                    try require(blobTimes.count < 30 && meta.i("size") <= 4 * 1_048_576)
                    blobTimes.append(now)
                    content = try Media.download(meta).string
                }
                try route(packet.s("tag"), content)
            } catch {
                #if TESTING
                    print("Rejected relay message", error)
                #endif
            }
        }
        do { try flush() } catch { report(error) }
    }
    func send(_ i: Int, _ array: [Any]) {
        if let text = try? json(array).string { transport.send(i, text) }
    }
    func subscribe(_ only: Int? = nil) {
        var tags = Array(peeks.keys)
        for x in invites where x.d.s("status") == "pending" || now - x.d.i("created") < 604_800_000 {
            tags.append(x.secret.tag("join"))
        }
        for x in joins where x.d.s("status") == "waiting" || (x.d.b("zw") && now - x.d.i("created") < 604_800_000) {
            tags.append(x.secret.tag("welcome"))
            if x.d.s("status") == "waiting" { tags.append(x.secret.tag("hello")) }
        }
        for c in chats where !c.closed && !c.d.b("blocked") { tags += [c.tag, c.ctl, c.d.j("rejoin").s("wt")] }
        for l in links { tags += [l.d.s("tagIn"), l.d.s("wtIn")] }
        tags = Set(tags.filter { !$0.isEmpty }).sorted()
        if only == nil && subscriptions == tags { return }
        for i in only.map({ [$0] }) ?? Array(connected) {
            if only == nil {
                for j in stride(from: 0, to: subscriptions.count, by: 20) { send(i, ["CLOSE", "echo\(j)"]) }
            }
            for j in stride(from: 0, to: tags.count, by: 20) {
                let filter: J = [
                    "kinds": [445, 21445], "#h": Array(tags.dropFirst(j).prefix(20)),
                    "since": now / 1000 - 2_592_000,
                ]
                send(i, ["REQ", "echo\(j)", filter])
            }
        }
        subscriptions = tags
    }
    func publish(_ tag: String, _ content: String, ephemeral: Bool = false, chat: String = "", message: String = "")
        throws
    {
        var payload = content
        if payload.utf8.count > 100000 && !ephemeral {
            let meta = try Media.upload(bytes(content), ["name": "event"])
            payload = try "~blob " + json(meta).string
        }
        let event = try Nostr.sign(ephemeral ? 21445 : 445, [["h", tag]], payload)
        remember(event.s("id"))
        let item: J = ["event": event, "chat": chat, "message": message, "at": now]
        pending.append(item)
        outgoing.append(item)
    }
    func broadcast(_ item: J) {
        for i in connected { send(i, ["EVENT", item.j("event")]) }
    }
    func status(_ item: J, _ status: String) {
        guard !item.s("message").isEmpty, let c = try? find(item.s("chat")) else { return }
        if let i = c.messages.firstIndex(where: { $0.s("id") == item.s("message") }) {
            c.messages[i]["status"] = status
        }
        if let i = c.posts.firstIndex(where: { $0.s("id") == item.s("message") }) { c.posts[i]["status"] = status }
    }
    func route(_ tag: String, _ content: String) throws {
        if let c = chats.first(where: { $0.tag == tag && !$0.closed && !$0.d.b("blocked") }) {
            try receive(c, content)
        } else if let c = chats.first(where: { $0.ctl == tag || $0.d.j("rejoin").s("wt") == tag }) {
            try control(c, tag, content)
        } else if let l = links.first(where: { $0.d.s("tagIn") == tag || $0.d.s("wtIn") == tag }) {
            try linked(l, tag, content)
        } else if let i = invites.first(where: { $0.secret.tag("join") == tag }) {
            try onJoin(i, i.secret.decode("join", content))
        } else if let j = joins.first(where: { $0.secret.tag("welcome") == tag }) {
            try onWelcome(j, j.secret.decode("welcome", content))
        } else if let p = peeks[tag] ?? joins.first(where: { $0.secret.tag("hello") == tag }) {
            try hello(p, content)
        }
    }
}
