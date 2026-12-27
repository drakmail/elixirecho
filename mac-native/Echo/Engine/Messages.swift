import Foundation

struct WaitingForEpoch: Error {}

extension Engine {
    func announce(_ c: Entry) throws {
        if c.creator == c.myPerson && !c.d.j("pic").isEmpty {
            try sendPayload(c, c.d.j("pic").plus(["t": "gpic"]))
        }
        if me.i("profV") > 0 {
            try sendPayload(c, ["t": "prof", "v": me.i("profV"), "a": me.s("avatar"), "d": me.s("photo")])
        }
    }
    func sendPayload(_ c: Entry, _ fields: J) throws {
        try checkNetwork(c)
        guard var st = c.group, !c.closed, !c.d.b("blocked"),
            let sender = c.members.first(where: { $0.s("key") == c.mine })
        else { throw EchoError("Conversation unavailable") }
        var m: J = ["id": newID(), "ts": now]
        m = m.plus(fields)
        let t = m.s("t")
        let visible = ["", "poll", "file", "group-invite", "card", "pay", "loc"].contains(t)
        let strict = c.d.j("strict").b("active") && visible
        if strict { m["x"] = c.d.j("strict").i("ttl", 300) }
        let packet = try st.application(json(m))
        let id = visible ? m.s("id") : t == "post" ? c.mine + ":" + m.s("id") : ""
        try publish(c.tag, packet.b64, ephemeral: strict, chat: c.id, message: id)
        c.group = st
        try apply(c, sender, m, local: true)
    }
    func receive(_ c: Entry, _ content: String) throws {
        guard var st = c.group else { return }
        let packet = content.un64
        let r = Wire(packet)
        try r.expect(u32(0x10002) + st.gid.vec)
        let epoch = try r.int(8)
        if epoch > st.current.number {
            var buffer = c.d.rows("future")
            if buffer.count < 200 && content.utf8.count < 500000 {
                buffer.append(["epoch": epoch, "packet": content, "at": now])
                c.d["future"] = buffer
            } else {
                throw WaitingForEpoch()
            }
            return
        }
        if epoch < st.current.number && !st.history.contains(where: { $0.number == epoch }) { return }
        switch try st.receive(packet, admin: c.d.i("admin")) {
        case .changed(let aad):
            try changed(c, st, aad)
        case .removed:
            if !c.d.rows("rekeys").isEmpty {
                c.d["awaitingRekey"] = true
                return
            }
            c.d["removed"] = true
            c.group = nil
        case .message(_, let leaf, let data):
            c.group = st
            guard let sender = c.members.first(where: { $0.s("key") == leaf.key.short }) else { return }
            try apply(c, sender, object(data))
        }
    }
    func apply(_ c: Entry, _ sender: J, _ m: J, local: Bool = false, replay: Bool = false) throws {
        let key = sender.s("key")
        let person = sender.s("person")
        let id = m.s("id")
        let type = m.s("t")
        let mine = person == c.myPerson
        let uid = key + ":" + id
        guard !id.isEmpty, id.utf8.count <= 32, id.allSatisfy({ $0.isHexDigit }) else { return }
        let at = now
        let ts = m.i("ts") > 1_700_000_000_000 && m.i("ts") < at + 300000 ? m.i("ts") : at
        let to = m.j("to")
        let text = String(m.s("text").prefix(4000))
        switch type {
        case "", "file", "poll", "card", "group-invite", "pay", "loc":
            if c.history.key(uid) != nil { return }
            var item: J = [
                "id": local ? id : uid, "uid": uid, "ts": ts, "from": mine ? "me" : "peer", "text": text,
                "fw": m.b("fw"), "sender": sender.s("name"),
            ]
            if !m.j("re").isEmpty { item["re"] = m.j("re").only("k", "i") }
            if mine { item["status"] = local ? "sending" : "other-device" }
            if [60, 300, 600].contains(m.i("x")) {
                guard at - ts < 140000 else { return }
                item["eph"] = ["ttl": m.i("x"), "at": at]
            }
            switch type {
            case "file":
                try Media.validate(m.j("file"))
                item["file"] = m.j("file")
            case "poll":
                let opts = m.strings("opts").prefix(10).map { String($0.prefix(80)) }
                guard opts.count >= 2, !m.s("q").isEmpty else { return }
                item["poll"] =
                    [
                        "q": String(m.s("q").prefix(300)), "opts": opts, "multi": m.b("multi"), "votes": J(),
                        "closed": false,
                    ] as J
            case "group-invite":
                try InvitationURL.validate(m.j("inv"))
                item["inv"] = m.j("inv")
                item["kind"] = type
                item["g"] = m.s("g").cleanName
            case "card": item["buttons"] = m["buttons"] as? [[String]]
            case "pay": item["pay"] = m.only("amt", "name", "iban", "why")
            case "loc": item["loc"] = m.only("lat", "lon")
            default: if text.isEmpty { return }
            }
            c.put(item)
            try replayEarly(c, uid)
            if !mine, let current = try c.history.get(item.s("id")), !current.b("deleted") {
                c.d["unread"] = c.d.i("unread") + 1
                if c.d.s("kind") == "direct" {
                    try sendPayload(c, ["t": "rcpt", "s": "d", "to": [["k": key, "i": id]]])
                }
                if !c.muted { afterCommit.append { [event] in event("incoming", c.id) } }
            }
        case "rcpt", "gone":
            let refs = Set(m.rows("to").prefix(200).map(\.uid))
            if type == "gone" {
                try expire(
                    c,
                    refs.compactMap { uid in
                        guard let id = c.history.key(uid), c.history.ephemeral.contains(id) else { return nil }
                        return try c.history.get(id)
                    }, tell: false)
            } else if !mine && ["r", "d"].contains(m.s("s")) && c.d.s("kind") == "direct" {
                for uid in refs {
                    guard let id = c.history.key(uid), var x = try c.history.get(id), x.s("from") == "me" else {
                        continue
                    }
                    pending.removeAll { $0.s("chat") == c.id && $0.s("message") == id }
                    if x.s("delivery") != "r" { x["delivery"] = m.s("s") }
                    x["status"] = "sent"
                    if !x.j("eph").isEmpty && m.s("s") == "r" && x.j("eph")["seen"] == nil {
                        x["eph"] = x.j("eph").plus(["seen": now])
                    }
                    c.put(x)
                }
            }
        case "push":
            if !local && key != c.mine {
                var targets = c.d.j("pushTargets")
                let p = m.j("p")
                targets[key] = p.b("off") ? nil : p.only("e", "vk", "vp", "via", "a", "k")
                c.d["pushTargets"] = targets
            }
        case "strict":
            guard c.d.s("kind") == "direct" else { return }
            var s = (["me": false, "peer": false, "active": false, "ttl": 300] as J).plus(c.d.j("strict"))
            s[mine ? "me" : "peer"] = m.b("on")
            if m.b("on") && [60, 300, 600].contains(m.i("ttl")) { s["ttl"] = m.i("ttl") }
            if s.b("me") == s.b("peer") { s["active"] = s.b("me") }
            c.d["strict"] = s
        case "prof", "gpic", "gname":
            let pic = m.only("v", "a", "d")
            if type == "prof" {
                let profiles = c.d.j("profiles")
                if profiles.j(person).i("v") < m.i("v") { c.d["profiles"] = profiles.plus([person: pic]) }
                if mine && m.i("v") > me.i("profV") {
                    me = me.plus(["avatar": m.s("a"), "photo": m.s("d"), "profV": m.i("v")])
                }
            } else if person == c.creator && c.d.s("kind") == "group" {
                if type == "gpic" && c.d.j("pic").i("v") < m.i("v") { c.d["pic"] = pic }
                if type == "gname" && c.d.i("nameV") < m.i("v") {
                    c.d["name"] = m.s("n").cleanName
                    c.d["nameV"] = m.i("v")
                }
            }
        case "post", "post-reply", "post-take", "post-del":
            try applyPost(c, sender, m, ts, local, replay)
        case "dm-invite": try privateInvite(c, sender, m)
        case "rejoin": try rejoin(c, sender, m)
        case "edit", "del", "react", "vote", "poll-close":
            guard let id = c.history.key(to.uid), var x = try c.history.get(id) else {
                if !replay { keepEarly(c, sender, m) }
                return
            }
            guard !x.b("deleted"), x.s("kind") != "system" else { return }
            let author =
                to.s("k") == key || c.members.contains { $0.s("key") == to.s("k") && $0.s("person") == person }
            switch type {
            case "edit" where author:
                x["text"] = text
                x["edited"] = true
                x["buttons"] = m["buttons"] as? [[String]]
            case "del" where author:
                try clearFile(x)
                x = x.only("id", "uid", "vk", "from", "sender", "ts").plus(["deleted": true])
            case "react":
                var reactions = x.j("reactions")
                for e in reactions.keys { reactions[e] = reactions.strings(e).filter { $0 != person } }
                let emoji = m.s("e")
                if !emoji.isEmpty && emoji.utf8.count <= 32 {
                    reactions[emoji] = reactions.strings(emoji) + [person]
                }
                x["reactions"] = reactions.filter { ($0.value as? [String])?.isEmpty == false }
            case "vote", "poll-close":
                var poll = x.j("poll")
                guard !poll.isEmpty, !poll.b("closed") else { return }
                if type == "poll-close" {
                    if key == to.s("k") { poll["closed"] = true }
                } else {
                    let choices = (m["c"] as? [Int] ?? []).filter { poll.strings("opts").indices.contains($0) }
                    poll["votes"] = poll.j("votes").plus([
                        person: Array(Set(choices.prefix(poll.b("multi") ? 10 : 1)))
                    ])
                }
                x["poll"] = poll
            default: return
            }
            c.put(x)
        default: break
        }
    }
    func keepEarly(_ c: Entry, _ sender: J, _ m: J) {
        guard !m.j("to").s("k").isEmpty else { return }
        c.d["early"] = Array((c.d.rows("early") + [["sender": sender, "m": m, "at": now]]).suffix(300))
    }
    func replayEarly(_ c: Entry, _ uid: String) throws {
        let entries = c.d.rows("early")
        c.d["early"] = entries.filter { $0.j("m").j("to").uid != uid && $0.i("at") > now - 2_592_000_000 }
        for e in entries where e.j("m").j("to").uid == uid { try apply(c, e.j("sender"), e.j("m"), replay: true) }
    }
    func applyPost(_ c: Entry, _ sender: J, _ m: J, _ ts: Int, _ local: Bool, _ replay: Bool) throws {
        guard c.d.s("kind") == "group" else { return }
        let person = sender.s("person")
        let ref: J = ["k": sender.s("key"), "i": m.s("id")]
        let author = sender.s("name")
        let text = String(m.s("text").prefix(4000))
        if m.s("t") == "post" {
            guard !c.posts.contains(where: { $0.s("id") == ref.uid }) else { return }
            var post: J = [
                "id": ref.uid, "ref": ref, "by": person, "name": author, "mine": person == c.myPerson, "ts": ts,
                "at": now, "type": m.s("p", "news"), "text": text, "shareable": m.b("os"),
            ]
            if !m.j("file").isEmpty {
                try Media.validate(m.j("file"))
                post["file"] = m.j("file")
            }
            if local { post["status"] = "sending" }
            c.posts.append(post)
            try replayEarly(c, ref.uid)
            return
        }
        guard let i = c.posts.firstIndex(where: { $0.s("id") == m.j("to").uid }) else {
            if !replay { keepEarly(c, sender, m) }
            return
        }
        var p = c.posts[i]
        switch m.s("t") {
        case "post-reply":
            p["replies"] =
                p.rows("replies") + [
                    ["id": ref.uid, "ref": ref, "by": person, "name": author, "ts": ts, "text": text]
                ]
        case "post-take":
            p["takes"] = p.j("takes").plus([person: ["n": author, "e": String(m.s("e").prefix(40))]])
        case "post-del" where person == p.s("by") || person == c.creator: p["deleted"] = "author"
        default: break
        }
        c.posts[i] = p
    }
    func read(_ c: Entry) throws {
        var refs = [J]()
        for id in c.history.unread {
            guard var m = try c.history.get(id) else { continue }
            if !m.j("eph").isEmpty { m["eph"] = m.j("eph").plus(["seen": now]) }
            m["acked"] = "r"
            c.put(m)
            refs.append(c.ref(m))
        }
        c.d["unread"] = 0
        if c.d.s("kind") == "direct" && !c.closed && !c.d.b("blocked") && prefs["readReceipts"] as? Bool != false {
            for i in stride(from: 0, to: refs.count, by: 200) {
                try sendPayload(c, ["t": "rcpt", "s": "r", "to": Array(refs.dropFirst(i).prefix(200))])
            }
        }
    }
}
