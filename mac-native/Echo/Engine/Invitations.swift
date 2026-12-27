import Foundation

enum InvitationURL {
    static let base = "https://elixirecho.org/app/#"
    // Echo's invitation mask is append-only. Bits 3 and 4 are onion relays.
    static let known = Array(Engine.hosts.prefix(3)) + Engine.onions + Engine.hosts.dropFirst(3)
    static func link(_ inv: J) -> String {
        if inv.i("gl") == 1 { return base + "i=" + ((try? json(inv).url64) ?? "") }
        var name = inv.s("n")
        while name.utf8.count > 24 { name.removeLast() }
        let hosts = inv.strings("r").isEmpty ? Engine.hosts : inv.strings("r")
        var mask = 0
        for i in known.indices where hosts.contains(known[i]) { mask |= 1 << i }
        let encoded = cat(
            u8((inv.i("v") == 2 ? 4 : 2) + (inv.b("bot") ? 1 : 0)), inv.bin("s"), inv.bin("f"), u8(mask),
            bytes(name))
        return base + "i=" + encoded.url64
    }
    static func parse(_ text: String) throws -> J {
        let fragment = text.trimmed.split(separator: "#").last?.split(separator: "&").first ?? ""
        let raw = String(fragment.dropFirst(2))
        try require(raw.utf8.count <= 8192, "Invalid Echo link")
        let b = raw.un64
        if fragment.hasPrefix("l=") {
            let offer = try object(b)
            try require(offer.i("v") == 1 && offer.bin("s").count == 16 && offer.bin("k").count == 65)
            return offer.only("v", "k", "s", "d", "net")
        }
        try require(fragment.hasPrefix("i="), "Invalid Echo link")
        var inv = J()
        if b.first == 123 {
            inv = try object(b).only("s", "n", "v", "f", "r", "bot", "gl")
        } else {
            try require(b.count >= 34 && (2...5).contains(b[0]), "Invalid invitation")
            let hosts = known.indices.filter { b[33] & (1 << $0) != 0 }.map { known[$0] }
            inv = [
                "v": b[0] >= 4 ? 2 : 1, "bot": b[0] % 2 == 1, "s": b[1..<17].url64, "f": b[17..<33].url64,
                "n": B(b.dropFirst(34)).string.cleanName, "r": hosts.isEmpty ? Engine.hosts : hosts,
            ]
        }
        try validate(inv)
        return inv
    }
    static func validate(_ inv: J) throws {
        try require(
            [1, 2].contains(inv.i("v")) && inv.bin("s").count == 16 && inv.bin("f").count == 16,
            "Invalid invitation")
    }
}
extension Entry {
    func package() throws -> LocalPackage { try LocalPackage(raw: d.bin("kp"), secrets: d.bin("priv")) }
    func clearKeys() {
        d["kp"] = nil
        d["priv"] = nil
    }
}
extension Engine {
    private func checkInvitation(_ inv: J) throws {
        if inv["k"] != nil {
            if inv["net"] != nil { try require(inv.s("net") == network, tr("network.paused")) }
            return
        }
        let hosts = inv.strings("r")
        try require(tor || hosts.isEmpty || hosts.contains(where: Engine.hosts.contains), tr("network.required"))
        let secret = inv.bin("s")
        // Previewing an invitation already sends a rendezvous tag.
        if let previous = joins.first(where: { $0.secret == secret }) ?? peeks[secret.tag("hello")] {
            try checkNetwork(previous)
        }
    }
    func peek(_ text: String, _ result: CheckedContinuation<String, Error>) throws {
        let inv = try InvitationURL.parse(text)
        try checkInvitation(inv)
        if inv["k"] != nil {
            result.resume(returning: try json(["device": inv.s("d", "Mac").cleanName]).string)
            return
        }
        try require(!invites.contains { $0.secret == inv.bin("s") }, "This is your own invitation")
        let secret = inv.bin("s")
        let tag = secret.tag("hello")
        let p =
            peeks[tag]
            ?? Entry(["net": network, "secret": secret.b64, "invite": inv, "fpr": inv.s("f"), "created": now])
        try require(p.d.s("fpr") == inv.s("f"))
        peeks[tag] = p
        subscribe()
        finishPeek(p, result, 20)
    }
    private func finishPeek(_ p: Entry, _ result: CheckedContinuation<String, Error>, _ left: Int) {
        guard onNetwork(p) else {
            result.resume(throwing: CancellationError())
            return
        }
        let hello = p.d.j("hello")
        if !hello.isEmpty || left == 0 || stopped {
            var preview: J = ["name": hello.s("n", p.inv.s("n")).cleanName, "bot": p.inv.b("bot")]
            preview["group"] = hello.j("g")["name"] as? String
            preview["message"] = hello.j("m")["text"] as? String
            result.resume(with: Result { try json(preview).string })
        } else {
            transport.queue.asyncAfter(deadline: .now() + 0.1) { [self] in finishPeek(p, result, left - 1) }
        }
    }
    func hello(_ p: Entry, _ content: String) throws {
        let body = try p.secret.decode("hello", content)
        let pub = body.bin("spk")
        try require(pub.fingerprint == p.d.s("fpr"))
        try p.suite.verify(pub, bytes("oc/v1/hello|" + p.secret.tag("hello") + "|" + body.s("h")), body.bin("sig"))
        let h = try object(bytes(body.s("h")))
        if h.i("t") >= p.d.j("hello").i("t") { p.d["hello"] = h.plus(["spk": pub.b64]) }
    }
    func invite(_ params: J, group: Entry? = nil, shared: Bool = false) throws -> Entry {
        if let group { try checkNetwork(group) }
        let secret = randomBytes(16)
        let suite = group?.suite ?? Suite.pq
        let kp = try group == nil ? LocalPackage(suite, credential()) : nil
        guard let pub = kp?.packet.leaf.key ?? group?.group?.own.key, group?.admin != false else {
            throw EchoError("Administrator required")
        }
        var inv: J = [
            "v": suite == .pq ? 2 : 1, "n": me.s("name"), "s": secret.url64, "f": pub.fingerprint, "r": relayHosts,
        ]
        if shared { inv["gl"] = 1 }
        var record: J = [
            "id": newID(), "net": network, "created": now, "invite": inv, "secret": secret.b64,
            "label": params.s("name", params.j("contact").s("name", tr("default.invitation"))), "status": "pending",
            "kind": group == nil ? "direct" : "group", "shared": shared,
        ]
        record["groupConvId"] = group?.id
        record["contact"] = params["contact"]
        record["kp"] = kp?.packet.raw.b64
        record["priv"] = kp?.secrets.b64
        if !params.s("text").isEmpty { record["outbox"] = [queued(params.s("text"), "link")] }
        if shared, let group { record["approve"] = self.shared(group)?.d.b("approve") ?? false }
        let e = Entry(record)
        try publishHello(e)
        invites.append(e)
        return e
    }
    func queued(_ text: String, _ status: String = "queued") -> J {
        ["id": newID(), "text": text, "from": "me", "status": status, "ts": now]
    }
    func publishHello(_ e: Entry) throws {
        var h: J = ["n": me.s("name"), "t": now]
        h["a"] = me["avatar"]
        h["m"] = e.d.rows("outbox").first?.only("id", "text", "ts")
        let pub: B
        let sk: B
        if e.d.s("kind") == "group" {
            let c = try find(e.d.s("groupConvId"))
            guard let state = c.group, c.admin else { throw EchoError("Administrator required") }
            h["g"] = ["name": c.d.s("name"), "ap": e.d.b("approve") ? 1 : 0] as J
            pub = state.own.key
            sk = state.signing
        } else {
            let local = try e.package()
            pub = local.packet.leaf.key
            sk = local.sk
            h["k"] = local.message.b64
        }
        let raw = try json(h).string
        let tag = e.secret.tag("hello")
        let sig = try e.suite.sign(sk, bytes("oc/v1/hello|" + tag + "|" + raw))
        try publish(tag, e.secret.envelope("hello", ["h": raw, "spk": pub.b64, "sig": sig.b64]))
    }
    func accept(_ inv: J, _ reply: String = "") throws -> String {
        try require(!me.s("name").isEmpty, "Create your profile first")
        try checkInvitation(inv)
        if inv["k"] != nil { return try acceptLink(inv) }
        try InvitationURL.validate(inv)
        let secret = inv.bin("s")
        try require(!invites.contains { $0.secret == secret }, "This is your own invitation")
        if let previous = joins.first(where: { $0.secret == secret && !$0.d.b("bot") }) {
            return previous.d.s("convId", previous.id)
        }
        let helloTag = secret.tag("hello")
        let tag = secret.tag("join")
        let h = peeks[helloTag]?.d.j("hello") ?? [:]
        let suite: Suite = inv.i("v") == 2 ? .pq : .classic
        let local = try LocalPackage(suite, credential())
        let j = Entry([
            "id": newID(), "net": network, "created": now, "secret": secret.b64,
            "inviterName": inv.s("n").cleanName,
            "fpr": inv.s("f"), "pq": suite == .pq, "bot": inv.b("bot"), "hello": h, "status": "waiting",
            "shared": inv.i("gl") == 1,
        ])
        if !reply.isEmpty { j.d["outbox"] = [queued(reply)] }
        if !h.s("k").isEmpty && !inv.b("bot") && h.j("g").isEmpty {
            let kp = try Package(message: h.bin("k"))
            try require(kp.leaf.key == h.bin("spk") && kp.leaf.key.fingerprint == inv.s("f"))
            var state = MLS(local)
            let (_, w) = try state.commit([kp])
            let hash = w.sha.hex
            let n = me.s("name")
            let sig = try suite.sign(state.signing, bytes("oc/v1/welcome-back|\(tag)|\(hash)|\(n)"))
            try publish(
                tag,
                secret.envelope("join", ["z": 1, "n": n, "w": w.b64, "spk": state.own.key.b64, "sig": sig.b64]))
            let c = conversation(state, ["peerName": h.s("n").cleanName, "role": "invitee"])
            j.d["zw"] = true
            j.d["kpHash"] = hash
            try joined(j, c, kp.leaf.key)
        } else {
            j.d["kp"] = local.packet.raw.b64
            j.d["priv"] = local.secrets.b64
            j.d["kpHash"] = local.message.sha.hex
            try publish(tag, secret.envelope("join", ["n": me.s("name"), "kp": local.message.b64]))
        }
        if !tor && !h.j("w").isEmpty { afterCommit.append { [weak self] in self?.sendWake(h.j("w"), ttl: 604800) } }
        joins.append(j)
        peeks[helloTag] = nil
        return j.d.s("convId", j.id)
    }
    private func joined(_ j: Entry, _ c: Entry, _ pub: B) throws {
        j.d["status"] = "joined"
        j.d["convId"] = c.id
        j.clearKeys()
        let h = j.d.j("hello")
        let m = h.j("m")
        if !m.s("text").isEmpty && !m.s("id").isEmpty {
            c.put(
                m.only("id", "text", "ts").plus([
                    "from": "peer", "sender": h.s("n").cleanName, "via": "link", "vk": pub.short,
                ]))
        }
        try announce(c)
        try sendQueued(j, c)
    }
    private func sendQueued(_ e: Entry, _ c: Entry) throws {
        for m in e.d.rows("outbox") { try sendPayload(c, m.only("id", "text", "ts")) }
        e.d["outbox"] = []
    }
    func refuse(_ i: Entry, _ hash: String, _ reason: String) throws {
        let c = try find(i.d.s("convId", i.d.s("groupConvId")))
        guard let st = c.group else { return }
        let tag = i.secret.tag("welcome")
        let sig = try st.suite.sign(st.signing, bytes("oc/v1/refused|\(tag)|\(hash)"))
        try publish(
            tag,
            i.secret.envelope(
                "welcome", ["refused": reason, "kpHash": hash, "spk": st.own.key.b64, "sig": sig.b64]))
    }
    func onJoin(_ i: Entry, _ body: J, approved: Bool = false) throws {
        let zw = body.i("z") == 1
        let n = body.s("n", "?").cleanName
        let hash = body.bin(zw ? "w" : "kp").sha.hex
        if !approved {
            if i.d.strings("usedKpHashes").contains(hash) || hash == i.d.s("usedKpHash") { return }
            if i.d.s("status") != "pending" { return try refuse(i, hash, "already-used") }
        }
        let c: Entry
        if zw {
            try require(i.d.s("kind") == "direct")
            let pub = body.bin("spk")
            let tag = i.secret.tag("join")
            try i.suite.verify(pub, bytes("oc/v1/welcome-back|\(tag)|\(hash)|" + body.s("n")), body.bin("sig"))
            let state = try MLS(welcome: body.bin("w"), local: i.package(), expected: pub)
            try require(state.index == 1 && state.members.count == 2 && state.members[0]?.key == pub)
            c = conversation(state, i.d.only("label", "contact").plus(["peerName": n, "role": "inviter"]))
        } else {
            let kp = try Package(message: body.bin("kp"))
            try require(kp.suite == i.suite)
            if i.d.b("shared") && !approved {
                i.d["usedKpHashes"] = Array((i.d.strings("usedKpHashes") + [hash]).suffix(5000))
                if i.d.b("approve") {
                    i.d["requests"] = Array(
                        (i.d.rows("requests") + [["n": n, "kp": body.s("kp"), "kpHash": hash]]).suffix(50))
                    return
                }
            }
            var meta: J = ["n": me.s("name")]
            let w: B
            if i.d.s("kind") == "group" {
                c = try find(i.d.s("groupConvId"))
                w = try commit(c, [kp])
                meta["g"] = ["name": c.d.s("name"), "tag": c.tag]
                meta["a"] = c.d.i("admin")
            } else {
                var group = try MLS(i.package())
                w = try group.commit([kp]).1
                c = conversation(group, i.d.only("label", "contact").plus(["peerName": n, "role": "inviter"]))
            }
            let tag = i.secret.tag("welcome")
            let raw = try json(meta).string
            guard let st = c.group else { throw EchoError("Missing group") }
            let sig = try st.suite.sign(st.signing, bytes("oc/v1/welcome|\(tag)|\(w.sha.hex)|\(hash)|\(raw)"))
            try publish(
                tag,
                i.secret.envelope(
                    "welcome", ["w": w.b64, "m": raw, "spk": st.own.key.b64, "sig": sig.b64, "kpHash": hash]))
        }
        try announce(c)
        if !i.d.b("shared") {
            i.d["status"] = "used"
            i.d["convId"] = c.id
            i.d["usedKpHash"] = hash
            i.clearKeys()
        }
        if c.d.s("kind") == "direct" {
            c.system("system.contactJoined", ["name": n])
            try sendQueued(i, c)
        }
    }
    func onWelcome(_ j: Entry, _ body: J) throws {
        let tag = j.secret.tag("welcome")
        let pub = body.bin("spk")
        let hash = body.s("kpHash")
        try require(pub.fingerprint == j.d.s("fpr") && hash == j.d.s("kpHash"))
        if !body.s("refused").isEmpty {
            try j.suite.verify(pub, bytes("oc/v1/refused|\(tag)|\(hash)"), body.bin("sig"))
            j.d["status"] = body.s("refused") == "declined" ? "declined" : "refused"
            if let c = try? find(j.d.s("convId")) {
                c.d["removed"] = true
                c.group = nil
                j.d["convId"] = nil
            }
            return
        }
        guard j.d.s("status") == "waiting" else { return }
        let w = body.bin("w")
        let raw = body.s("m")
        try j.suite.verify(pub, bytes("oc/v1/welcome|\(tag)|\(w.sha.hex)|\(hash)|\(raw)"), body.bin("sig"))
        let meta = try object(bytes(raw))
        let g = meta.j("g")
        let state = try MLS(welcome: w, local: j.package(), expected: pub)
        let admin = meta.i("a")
        try require(state.members[admin]?.key == pub)
        var data: J = ["peerName": meta.s("n").cleanName, "role": "invitee", "admin": admin]
        if !g.isEmpty {
            try require(g.s("tag").unhex.count == 16 && !inactiveTags.contains(g.s("tag")))
            data = data.plus(["tag": g.s("tag"), "kind": "group", "name": g.s("name").cleanName, "role": "member"])
        } else {
            try require(state.members.count == 2 && admin == 0)
        }
        let c = conversation(state, data)
        try joined(j, c, pub)
    }
}
