import Foundation

extension Engine {
    func validatedWelcome(_ kp: LocalPackage, _ body: J, _ gid: String, _ known: B) throws -> MLS {
        var key = known
        let suite = kp.packet.suite
        for cert in body.rows("c").prefix(32) {
            let k = cert.s("k")
            if (try? suite.verify(key, bytes("oc/v1/admin|\(gid)|\(k)"), cert.bin("s"))) != nil { key = k.unhex }
        }
        let w = body.bin("w")
        try suite.verify(key, bytes("oc/v1/request-welcome|\(gid)|" + w.sha.hex), body.bin("sig"))
        let st = try MLS(welcome: w, local: kp, expected: key)
        try require(st.gid.hex == gid && st.members[body.i("a")]?.key == key)
        return st
    }
    private func signedRequest(_ st: MLS, _ r: J) -> B {
        let type = r.s("type", "rekey")
        var prefix = "oc/v1/\(type)|\(st.gid.hex)|"
        if type != "rejoin" { prefix += "\(st.current.number)|\(r.i("leaf"))" }
        if type == "leave" { return bytes(prefix) }
        if type == "device-remove" { return bytes(prefix + "|" + r.s("target")) }
        if type != "rejoin" { prefix += "|" }
        if type != "rekey" { prefix += r.s("wt") + "|" + r.s("wk") + "|" }
        return bytes(prefix) + r.bin("kp")
    }
    func request(_ c: Entry, _ fields: J, resend: Bool = false) throws {
        try checkNetwork(c)
        guard let st = c.group else { return }
        var r = fields.plus(["leaf": st.index, "epoch": String(st.current.number)])
        if c.admin {
            try handleRequest(c, r)
            return
        }
        r["sig"] = try st.suite.sign(st.signing, signedRequest(st, r)).b64
        if !resend && fields.s("type").hasPrefix("device-") {
            c.d["outbound"] = c.d.rows("outbound") + [fields.plus(["at": now])]
        }
        try publish(c.ctl, st.export("ctl").envelope("rekey", r.filter { $0.key != "key" }))
    }
    func refresh(_ c: Entry, rejoin: Bool = false) throws {
        guard let st = c.group else { return }
        if c.admin {
            _ = try commit(c, [])
            return
        }
        let local = try LocalPackage(st.suite, st.own.identity, (st.own.key, st.signing))
        let stored: J = [
            "epoch": String(st.current.number), "requested": now, "kp": local.packet.raw.b64,
            "priv": local.secrets.b64,
        ]
        if rejoin {
            let wt = randomBytes(16).hex
            let wk = randomBytes(32).b64
            var r: J = ["t": "rejoin", "type": "rejoin", "wt": wt, "wk": wk, "kp": local.message.b64]
            r["sig"] = try st.suite.sign(st.signing, signedRequest(st, r)).b64
            c.d["rejoin"] = stored.plus(["wt": wt, "wk": wk])
            try sendPayload(c, r)
        } else {
            c.d["rekeys"] = Array((c.d.rows("rekeys") + [stored]).suffix(3))
            try request(c, ["type": "rekey", "kp": local.message.b64])
        }
    }
    func control(_ c: Entry, _ tag: String, _ content: String) throws {
        guard let st = c.group, let admin = st.members[c.d.i("admin")], !c.closed else { return }
        let key = st.export("ctl")
        if c.admin {
            let r = try key.decode("rekey", content)
            let i = r.i("leaf", -1)
            guard let leaf = st.members[i], i != st.index, r.s("epoch") == String(st.current.number),
                ["device-add", "device-remove", "leave", "rekey"].contains(r.s("type", "rekey"))
            else { return }
            try st.suite.verify(leaf.key, signedRequest(st, r), r.bin("sig"))
            try handleRequest(c, r)
        } else {
            let rejoin = tag != c.ctl
            let r = c.d.j("rejoin")
            let body =
                try rejoin ? r.bin("wk").decode("rejoin-welcome", content) : key.decode("rekey-welcome", content)
            for entry in rejoin ? [r] : c.d.rows("rekeys") {
                guard let local = try? Entry(entry).package(),
                    let next = try? validatedWelcome(local, body, st.gid.hex, admin.key),
                    next.current.number > st.current.number
                else { continue }
                try changed(c, next, B(), welcomeAdmin: body.i("a"))
                return
            }
        }
    }
    func rejoin(_ c: Entry, _ sender: J, _ m: J) throws {
        guard c.admin, let st = c.group, let from = st.members[sender.i("index")], m.i("ts") > now - 7_200_000,
            sender.s("key") != c.mine
        else { return }
        let r = m.plus(["type": "rejoin", "leaf": sender.i("index")])
        try st.suite.verify(from.key, signedRequest(st, r), r.bin("sig"))
        try handleRequest(c, r)
    }
    private func handleRequest(_ c: Entry, _ r: J) throws {
        let i = r.i("leaf")
        let type = r.s("type", "rekey")
        guard let st = c.group, let member = st.members[i] else { return }
        if type == "leave" {
            try remove(c, st.owner(member).short)
            return
        }
        if type == "device-remove" {
            guard let target = st.members.first(where: { $0.value.key.hex == r.s("target") }), target.key != i,
                st.owner(target.value) == member.key
            else { return }
            _ = try commit(c, [], [target.key])
            return
        }
        let kp = try Package(message: r.bin("kp"))
        if type == "device-add" {
            try require(
                kp.leaf.key != member.key && st.owner(kp.leaf) == member.key && member.identityFields.s("o").isEmpty
            )
            try require(st.members.values.filter { st.owner($0) == member.key }.count < 5)
        } else {
            try require(kp.leaf.key == member.key && kp.leaf.identity == member.identity)
        }
        let tag = type == "rekey" ? c.ctl : r.s("wt")
        let key = type == "rekey" ? st.export("ctl") : r.bin("wk")
        try require(tag.unhex.count == 16 && key.count == 32)
        let w = try commit(c, [kp], type == "device-add" ? [] : [i])
        let sig = try st.suite.sign(st.signing, bytes("oc/v1/request-welcome|" + st.gid.hex + "|" + w.sha.hex))
        let label = type == "device-add" ? "device-welcome" : type + "-welcome"
        try publish(
            tag, key.envelope(label, ["w": w.b64, "sig": sig.b64, "a": st.index, "c": c.d.rows("adminCerts")]))
    }
    func remove(_ c: Entry, _ person: String) throws {
        let indices = c.members.filter { $0.s("person") == person }.map { $0.i("index") }
        try require(c.admin && !indices.isEmpty && c.myPerson != person && c.d.s("kind") == "group")
        _ = try commit(c, [], indices)
    }
    func changed(_ c: Entry, _ next: MLS, _ aad: B, welcomeAdmin: Int? = nil) throws {
        guard let old = c.group else { return }
        try c.validateMembership(next)
        if let welcomeAdmin {
            c.d["admin"] = welcomeAdmin
            c.d["rekeys"] = nil
            c.d["rejoin"] = nil
            c.d["awaitingRekey"] = nil
        } else if !aad.isEmpty {
            let body = try old.export("ctl").decode("admin", aad.string)
            let pub = body.s("k")
            guard let admin = old.members[c.d.i("admin")], next.members[body.i("l")]?.key.hex == pub else {
                throw EchoError("Invalid administrator")
            }
            try old.suite.verify(admin.key, bytes("oc/v1/admin|" + old.gid.hex + "|" + pub), body.bin("s"))
            c.d["admin"] = body.i("l")
            c.d["adminCerts"] = c.d.rows("adminCerts") + [body.only("k", "s")]
        }
        let previous = c.members
        c.install(next)
        for (a, b, label) in [
            (c.members, previous, "system.membersJoined"), (previous, c.members, "system.membersLeft"),
        ] {
            let names = a.filter { item in !b.contains { $0.s("person") == item.s("person") } }.map { $0.s("name") }
            if !names.isEmpty { c.system(label, ["names": names.joined(separator: ", "), "n": names.count]) }
        }
        c.d["rotated"] = now
        let keys = Set(next.members.values.map { $0.key.hex })
        let queued = c.d.rows("outbound").filter { r in
            r.i("at") > now - 2_592_000_000
                && (r.s("type") == "device-add" ? !keys.contains(r.s("key")) : keys.contains(r.s("target")))
        }
        c.d["outbound"] = queued
        for r in queued { try request(c, r, resend: true) }
        let buffer = c.d.rows("future")
        c.d["future"] = buffer.filter { $0.i("epoch") > next.current.number }
        for e in buffer where e.i("epoch") == next.current.number {
            do { try receive(c, e.s("packet")) } catch let error as StorageFailure { throw error } catch {
                continue
            }
        }
    }
    func privateInvite(_ c: Entry, _ sender: J, _ body: J) throws {
        guard let g = c.group, body.s("to") == c.myPerson, let priv = g.path[2 * g.index],
            let box = body.rows("b").first(where: { $0.i("l") == g.index })
        else { return }
        let info = bytes("oc/v1/dm-invite|" + g.gid.hex + "|" + sender.s("key") + "|" + c.mine)
        let uid = sender.s("key") + ":dm" + body.s("i")
        guard !c.history.contains(uid) else { return }
        guard let inv = try? object(g.suite.unwrap(priv, info, box.bin("e"), box.bin("c"))).j("inv") else {
            try sendPayload(c, ["t": "dm-stale", "to": sender.s("person"), "i": body.s("i")])
            return
        }
        try InvitationURL.validate(inv)
        c.put([
            "from": "peer", "kind": "dm-invite", "id": uid, "uid": uid, "sender": sender.s("name"), "inv": inv,
            "ts": now,
        ])
    }
}
