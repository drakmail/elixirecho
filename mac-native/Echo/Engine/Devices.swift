import CryptoKit
import Foundation

extension Engine {
    private func linkEntry(_ role: String, _ s: B, _ label: String) -> Entry {
        let other = role == "old" ? "new" : "old"
        return Entry([
            "id": newID(), "net": network, "s": s.b64, "role": role, "myLabel": label, "created": now,
            "status": "waiting",
            "tagIn": s.tag("link/to-" + role), "tagOut": s.tag("link/to-" + other),
            "wtIn": s.tag("link/welcome-" + role), "wtOut": s.tag("link/welcome-" + other),
        ])
    }
    func startLink(_ label: String) throws -> String {
        let sk = P256.KeyAgreement.PrivateKey()
        let s = randomBytes(16)
        let l = linkEntry("new", s, label.isEmpty ? "Mac" : label)
        l.d["priv"] = sk.rawRepresentation.b64
        l.d["offer"] = try json(
            [
                "v": 1, "net": network, "s": s.url64, "k": sk.publicKey.x963Representation.url64,
                "d": l.d.s("myLabel"),
            ] as J
        ).url64
        links.append(l)
        return l.id
    }
    private func channel(_ sk: P256.KeyAgreement.PrivateKey, _ pk: B, _ s: B) throws -> B {
        let dh = try sk.sharedSecretFromKeyAgreement(with: P256.KeyAgreement.PublicKey(x963Representation: pk))
        return (dh.withUnsafeBytes { B($0) } + s).echo("link/key")
    }
    private func installChannel(_ l: Entry, _ key: B) {
        let old = l.d.s("role") == "old"
        let digits = key.echo("link/code", 4)
        let code = [0, 2].map { String(format: "%04d", (Int(digits[$0]) * 256 + Int(digits[$0 + 1])) % 10000) }
            .joined(separator: " ")
        l.d = l.d.plus([
            "key": key.b64, "confirmed": old, "status": "active", "code": code,
            "wkIn": key.echo("link/wk-" + l.d.s("role")).b64,
            "wkOut": key.echo("link/wk-" + (old ? "new" : "old")).b64,
        ])
        l.d["priv"] = nil
    }
    func acceptLink(_ offer: J) throws -> String {
        let s = offer.bin("s")
        let sk = P256.KeyAgreement.PrivateKey()
        try require(!links.contains { $0.d.bin("s") == s }, "Device already linked")
        let l = linkEntry("old", s, "Mac")
        l.d["label"] = offer.s("d", "Device").cleanName
        installChannel(l, try channel(sk, offer.bin("k"), s))
        links.append(l)
        try linkSend(l, ["t": "hello", "n": me.s("name"), "d": "Mac"], sk.publicKey.x963Representation.url64)
        try share(l)
        return l.id
    }
    func linkSend(_ l: Entry, _ body: J, _ ephemeral: String? = nil) throws {
        try checkNetwork(l)
        var envelope: J = ["b": try l.d.bin("key").envelope("link", body)]
        envelope["e"] = ephemeral
        try publish(l.d.s("tagOut"), json(envelope).string)
    }
    func share(_ l: Entry) throws {
        guard onNetwork(l), let route = routeForNetwork, l.d.b("confirmed"), !uploads.contains(l.id) else { return }
        var entries = [J]()
        var requests = [(Entry, J)]()
        for c in chats where onNetwork(c) && !c.closed && !c.d.b("blocked") && !l.d.strings("shared").contains(c.id)
        {
            guard let st = c.group, st.own.identityFields.s("o").isEmpty, let admin = st.members[c.d.i("admin")]
            else { continue }
            let keys = try st.suite.keys()
            let cert = try st.suite.sign(st.signing, bytes("oc/v1/device|" + st.gid.hex + "|" + keys.0.hex))
            let owner = st.suite == .pq ? st.own.key.sha.hex : st.own.key.hex
            let local = try LocalPackage(
                st.suite, credential(["o": owner, "c": cert.b64, "dv": l.d.s("label")]), keys)
            var e = c.d.only(
                "tag", "name", "nameV", "kind", "pic", "peerName", "label", "role", "verified", "code", "relays",
                "posts")
            e["net"] = c.d.echoNetwork
            e["messages"] = try c.history.order.compactMap { try c.history.get($0) }.filter { $0.j("eph").isEmpty }
                .map { $0.filter { $0.key != "evt" } }
            entries.append(
                e.plus([
                    "groupId": st.gid.hex, "creator": admin.key.hex, "kp": local.packet.raw.b64,
                    "priv": local.secrets.b64,
                ]))
            requests.append(
                (
                    c,
                    [
                        "type": "device-add", "kp": local.message.b64, "key": keys.0.hex, "wt": l.d.s("wtOut"),
                        "wk": l.d.s("wkOut"),
                    ]
                ))
        }
        guard !entries.isEmpty else { return }
        let data = try json(["v": 1, "convs": entries] as J)
        let jobs = requests
        afterCommit.append { [self] in
            guard uploads.insert(l.id).inserted else { return }
            transferTask({ try await Media.upload(data, ["name": "archive"], via: route) }) { [self] result in
                uploads.remove(l.id)
                guard !stopped, onNetwork(l), links.contains(where: { $0 === l }) else { return }
                do {
                    let meta = try result.get()
                    try transaction {
                        try linkSend(l, ["t": "share", "a": meta, "n": jobs.count])
                        for (c, body) in jobs where chats.contains(where: { $0 === c }) && !c.closed {
                            try request(c, body)
                            l.d["devices"] = l.d.j("devices").plus([c.id: body.s("key")])
                            l.d["shared"] = l.d.strings("shared") + [c.id]
                        }
                    }
                } catch is CancellationError { return } catch {
                    l.d["retryAfter"] = now + 60000
                    report(error)
                }
            }
        }
    }
    func linked(_ l: Entry, _ tag: String, _ content: String) throws {
        if tag == l.d.s("wtIn") {
            l.d["welcomes"] = Array((l.d.strings("welcomes") + [content]).suffix(100))
            try deviceWelcomes(l)
            return
        }
        let env = try object(bytes(content))
        if l.d.bin("key").isEmpty {
            guard !env.s("e").isEmpty else {
                l.d["buffer"] = Array((l.d.strings("buffer") + [content]).suffix(50))
                return
            }
            let priv = l.d.bin("priv").isEmpty ? l.d.j("priv").bin("d") : l.d.bin("priv")
            let key = try channel(P256.KeyAgreement.PrivateKey(rawRepresentation: priv), env.bin("e"), l.d.bin("s"))
            let h = try key.decode("link", env.s("b"))
            try require(h.s("t") == "hello")
            installChannel(l, key)
            l.d["label"] = h.s("d", "Mac").cleanName
            l.d["peerName"] = h.s("n", "?").cleanName
            for text in l.d.strings("buffer") { try? linked(l, tag, text) }
            l.d["buffer"] = nil
            return
        }
        let body = try l.d.bin("key").decode("link", env.s("b"))
        if !l.d.b("confirmed") {
            l.d["held"] = Array((l.d.rows("held") + [body]).suffix(200))
        } else {
            try linkBody(l, body)
        }
    }
    func confirm(_ l: Entry) throws {
        try require(l.d.bin("key").count == 32)
        l.d["confirmed"] = true
        if me.s("name").isEmpty { me["name"] = l.d.s("peerName", "Mac") }
        for body in l.d.rows("held") { try linkBody(l, body) }
        l.d["held"] = nil
        try deviceWelcomes(l)
        try share(l)
    }
    func linkBody(_ l: Entry, _ body: J) throws {
        let type = body.s("t")
        if type == "unlinked" && prefs.s("bookFrom") == l.id {
            book = []
            prefs["bookFrom"] = nil
        }
        guard ["share", "book"].contains(type) else { return }
        try Media.validate(body.j("a"))
        inbox.append(["token": newID(), "net": network, "archive": body.j("a"), "type": type, "link": l.id])
    }
    func installArchive(_ l: Entry, _ type: String, _ archive: J) throws {
        if type == "book" {
            book = archive.rows("book").map {
                [
                    "name": $0.s("name").cleanName, "tel": $0.strings("tels").first ?? $0.s("tel"),
                    "email": $0.strings("emails").first ?? $0.s("email"),
                ]
            }
            prefs["bookFrom"] = l.id
            return
        }
        var pending = l.d.rows("pending")
        for data in archive.rows("convs").prefix(500) {
            guard data.s("tag").unhex.count == 16, data.s("groupId").unhex.count == 16,
                ["group", "direct"].contains(data.s("kind")), !chats.contains(where: { $0.tag == data.s("tag") }),
                !pending.contains(where: { $0.s("groupId") == data.s("groupId") })
            else { continue }
            guard ["tor", "clear"].contains(data.echoNetwork) else { continue }
            pending.append(data.plus(["net": data.echoNetwork]))
        }
        l.d["pending"] = pending
        try deviceWelcomes(l)
    }
    func deviceWelcomes(_ l: Entry) throws {
        guard l.d.b("confirmed") else { return }
        var rest = [String]()
        var pending = l.d.rows("pending")
        for content in l.d.strings("welcomes") {
            guard let body = try? l.d.bin("wkIn").decode("device-welcome", content) else { continue }
            var matched = false
            for (i, e) in pending.enumerated() {
                let pub = e.s("creator").unhex
                guard let kp = try? LocalPackage(raw: e.bin("kp"), secrets: e.bin("priv")),
                    let state = try? validatedWelcome(kp, body, e.s("groupId"), pub)
                else { continue }
                let fields = e.only(
                    "kind", "name", "tag", "pic", "nameV", "label", "peerName", "relays", "role", "posts",
                    "messages"
                ).plus(["admin": body.i("a"), "viaLink": l.id, "net": e.echoNetwork])
                let c = conversation(state, fields)
                c.system("system.historyRestored", ["device": l.d.s("label")])
                pending.remove(at: i)
                matched = true
                break
            }
            if !matched { rest.append(content) }
        }
        l.d["welcomes"] = rest
        l.d["pending"] = pending
    }
    func unlink(_ l: Entry) throws {
        for (id, target) in l.d.j("devices") {
            guard let c = try? find(id), onNetwork(c), !c.closed, let pub = target as? String else { continue }
            c.d["outbound"] = c.d.rows("outbound").filter { $0.s("key") != pub }
            if c.group?.members.values.contains(where: { $0.key.hex == pub }) == true {
                try request(c, ["type": "device-remove", "target": pub])
            }
        }
        if !l.d.bin("key").isEmpty { try linkSend(l, ["t": "unlinked"]) }
        inbox.removeAll { $0.s("link") == l.id }
        links.removeAll { $0 === l }
    }
}
