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
    /// The tests compare both lists with shared-native/relays.txt.
    static let hosts = [
        "nos.lol", "relay.primal.net", "nostr.mom", "relay.snort.social", "relay.nostr.net", "nostr.girino.org",
    ]
    func wake() {
        guard ready, !stopped,
            !me.s("name").isEmpty || links.contains(where: onNetwork) || chats.contains(where: onNetwork)
        else { return }
        guard let route = routeForNetwork else { return bootstrapTor() }
        for (i, host) in relayHosts.enumerated() where !connected.contains(i) && !connecting.contains(i) {
            connecting.insert(i)
            do { try transport.connect(i, host: host, via: route) } catch {
                connecting.remove(i)
                report(error)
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
            pump(opened: i)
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
                    let event = try? Nostr.sign(22242, [["relay", relayURLs[i]], ["challenge", challenge]], "")
                else { return }
                send(i, ["AUTH", event])
            case "OK":
                guard a.count >= 3, let accepted = a[2] as? Bool, let id = a[1] as? String else { return }
                acknowledge(id, accepted, i)
            case "EVENT":
                guard a.count >= 3, let e = a[2] as? J, !seen.contains(e.s("id")),
                    !deferredIDs.contains(e.s("id")), !rejected.contains(e.s("id")),
                    let tag = try? Nostr.verifiedTag(e), subscriptions.contains(tag)
                else { return }
                deferredIDs.insert(e.s("id"))
                receivedBytes += value.utf8.count
                received.append(e.plus(["tag": tag]))
                if !relaying {
                    relaying = true
                    transport.queue.asyncAfter(deadline: .now() + 0.08) { [weak self] in self?.drain() }
                }
            default: break
            }
        }
    }
    func send(_ i: Int, _ array: [Any]) {
        if let text = try? json(array).string { transport.send(i, text) }
    }
    func subscribe(_ only: Int? = nil) {
        // Also forbid an inactive tag if it appears in a second, active
        // record (for example a re-imported group or a reused invitation).
        inactiveTags = []
        for x in invites + joins + Array(peeks.values) where !onNetwork(x) {
            inactiveTags.formUnion(["join", "welcome", "hello"].map { x.secret.tag($0) })
        }
        for c in chats where !onNetwork(c) {
            inactiveTags.formUnion([c.tag, c.ctl, c.d.j("rejoin").s("wt")])
        }
        for l in links where !onNetwork(l) {
            inactiveTags.formUnion(["tagIn", "tagOut", "wtIn", "wtOut"].map { l.d.s($0) })
        }
        inactiveTags.remove("")
        var tags = Array(peeks.filter { onNetwork($0.value) }.keys)
        for x in invites
        where onNetwork(x) && (x.d.s("status") == "pending" || now - x.d.i("created") < 604_800_000) {
            tags.append(x.secret.tag("join"))
        }
        for x in joins
        where onNetwork(x)
            && (x.d.s("status") == "waiting" || (x.d.b("zw") && now - x.d.i("created") < 604_800_000))
        {
            tags.append(x.secret.tag("welcome"))
            if x.d.s("status") == "waiting" { tags.append(x.secret.tag("hello")) }
        }
        for c in chats where onNetwork(c) && !c.closed && !c.d.b("blocked") {
            tags += [c.tag, c.ctl, c.d.j("rejoin").s("wt")]
        }
        for l in links where onNetwork(l) { tags += [l.d.s("tagIn"), l.d.s("wtIn")] }
        tags = Set(tags.filter { !$0.isEmpty }).subtracting(inactiveTags).sorted()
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
    func route(_ tag: String, _ content: String) throws {
        guard subscriptions.contains(tag) else { return }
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
