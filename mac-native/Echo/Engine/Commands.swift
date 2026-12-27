import Foundation

extension Engine {
    func replyFields(_ c: Entry, _ key: String) throws -> J {
        guard !key.isEmpty else { return [:] }
        guard let original = try c.history.get(key), !original.b("deleted"), original.s("kind").isEmpty else {
            throw EchoError(tr("chat.deleted"))
        }
        return ["re": c.ref(original)]
    }
    func execute(_ action: String, _ params: J, forwarded: J? = nil) throws -> String {
        let id = params.s("id")
        let key = params.s("key")
        let text = params.s("text")
        let on = params.b("on")
        if !id.isEmpty, let entry = (chats + joins + invites + links).first(where: { $0.id == id }),
            !["mute", "archive", "delete", "hue", "block", "verify", "cancelSchedule"].contains(action)
        {
            try checkNetwork(entry)
        }
        switch action {
        case "wake": wake()
        case "profile":
            try require(!text.cleanName.isEmpty)
            me["name"] = text.cleanName
            me["avatar"] = params["avatar"] as? String
            me["photo"] = params["photo"] as? String
            me["profV"] = now
            for c in chats where onNetwork(c) && !c.closed && !c.d.b("blocked") { try announce(c) }
        case "receipts": prefs["readReceipts"] = on
        case "invite": return try invite(params, group: id.isEmpty ? nil : find(id)).id
        case "accept": return try accept(InvitationURL.parse(text), params.s("reply"))
        case "startLink": return try startLink(text)
        case "unlink", "confirmLink":
            guard let l = links.first(where: { $0.id == id }) else { throw EchoError("Device not found") }
            if action == "unlink" { try unlink(l) } else { try confirm(l) }
        case "group":
            let group = try MLS(LocalPackage(.pq, credential()))
            let c = conversation(
                group, ["kind": "group", "role": "creator", "name": text.cleanName, "tag": randomBytes(16).hex])
            if !params.s("avatar").isEmpty { c.d["pic"] = ["a": params.s("avatar"), "v": now] as J }
            c.system("system.groupCreated", ["name": text])
            try add(c, params.strings("members"))
            return c.id
        case "delete":
            if let c = try? find(id) {
                for id in c.history.order { if let m = try c.history.get(id) { try clearFile(m) } }
                chats.removeAll { $0 === c }
            }
            invites.removeAll { $0.id == id || $0.d.s("convId") == id || $0.d.s("groupConvId") == id }
            joins.removeAll { $0.id == id || $0.d.s("convId") == id }
            pending.removeAll { $0.s("chat") == id }
            afterCommit.append { [weak self] in
                if let task = self?.fileTasks[id] { self?.transferTasks[task]?.cancel() }
            }
        case "send" where !chats.contains(where: { $0.id == id }):
            guard let e = (invites + joins).first(where: { $0.id == id }) else {
                throw EchoError("Invitation not found")
            }
            e.d["outbox"] = e.d.rows("outbox") + [queued(text)]
        default:
            let c = try find(id)
            var m = try c.history.get(key) ?? J()
            let ref = c.ref(m)
            switch action {
            case "acceptShared":
                guard m.s("from") == "peer", !m.j("inv").isEmpty else { throw EchoError("Invitation not found") }
                let joined = try accept(m.j("inv"))
                m["accepted"] = true
                c.put(m)
                return joined
            case "groupLink":
                if !on, let e = shared(c) { return InvitationURL.link(e.inv) }
                let e = try invite([:], group: c, shared: true)
                invites.removeAll { $0 !== e && $0.d.b("shared") && $0.d.s("groupConvId") == id }
                return InvitationURL.link(e.inv)
            case "deleteLink": invites.removeAll { $0.d.b("shared") && $0.d.s("groupConvId") == id }
            case "approval", "review":
                guard c.admin, let e = shared(c) else { throw EchoError("Group link not found") }
                if action == "approval" {
                    e.d["approve"] = on
                    try publishHello(e)
                } else if let r = e.d.rows("requests").first(where: { $0.s("kpHash") == key }) {
                    if on { try onJoin(e, r, approved: true) } else { try refuse(e, key, "declined") }
                    e.d["requests"] = e.d.rows("requests").filter { $0.s("kpHash") != key }
                }
            case "add": try add(c, params.strings("members"))
            case "remove": try remove(c, key)
            case "leave":
                try require(!c.admin && c.d.s("kind") == "group")
                try request(c, ["type": "leave"])
                c.d["left"] = true
                c.group = nil
            case "rename":
                if c.d.s("kind") == "direct" {
                    c.d["label"] = text.cleanName
                } else {
                    try require(c.myPerson == c.creator)
                    try sendPayload(c, ["t": "gname", "v": now, "n": text.cleanName])
                }
            case "hue": prefs["hues"] = prefs.j("hues").plus([id: text])
            case "verify":
                try require(
                    c.d.strings("codeEmoji") == params.strings("code") && !params.strings("code").isEmpty,
                    "Safety code changed")
                c.d["verified"] = true
            case "mute": c.d["muted"] = on
            case "block": c.d["blocked"] = on
            case "archive": c.d["archived"] = on
            case "strict": try sendPayload(c, ["t": "strict", "on": on, "ttl": c.d.j("strict").i("ttl", 300)])
            case "read": try read(c)
            case "send":
                try sendPayload(c, replyFields(c, key).plus(["text": text]))
            case "edit":
                try require(m.s("from") == "me" && !m.b("deleted"))
                try sendPayload(c, ["t": "edit", "to": ref, "text": text, "buttons": [[String]]()])
            case "erase":
                if on {
                    try require(m.s("from") == "me")
                    try sendPayload(c, ["t": "del", "to": ref])
                } else if !m.isEmpty {
                    try clearFile(m)
                    c.history.remove(key)
                }
            case "react":
                let emoji: Any = m.j("reactions").strings(text).contains(c.myPerson) ? NSNull() as Any : text
                try sendPayload(c, ["t": "react", "to": ref, "e": emoji])
            case "press": try sendPayload(c, ["t": "press", "to": ref, "b": text])
            case "forward":
                try require(forwardable(m) && !c.d.j("strict").b("active"))
                let target = try find(params.s("to"))
                var payload: J = ["text": m.s("text"), "fw": true]
                if !m.j("file").isEmpty {
                    payload["t"] = "file"
                    guard let uploaded = forwarded else { throw EchoError("Attachment unavailable") }
                    payload["file"] = uploaded
                } else if !m.j("loc").isEmpty {
                    payload = payload.plus(m.j("loc"))
                    payload["t"] = "loc"
                }
                try sendPayload(target, payload)
            case "retry":
                guard m.s("from") == "me" else { throw EchoError("Message not found") }
                if try retryPending(c, key) { return "" }
                try require(["failed", "undelivered"].contains(m.s("status")), "Already sent")
                if !m.j("eph").isEmpty {
                    try require(c.d.j("strict").b("active"), "Disappearing messages are off")
                    m["ts"] = now
                }
                var fields = m.only("text", "re", "file", "fw", "id", "ts")
                if !m.j("file").isEmpty { fields["t"] = "file" }
                if !m.j("poll").isEmpty {
                    fields = fields.plus(m.j("poll").only("q", "opts", "multi"))
                    fields["t"] = "poll"
                }
                c.history.remove(key)
                try sendPayload(c, fields)
            case "schedule":
                let at = (params["at"] as? NSNumber)?.int64Value ?? 0
                try require(at > now)
                let item = try replyFields(c, key).plus(["id": newID(), "at": at, "text": text])
                c.d["scheduled"] = c.d.rows("scheduled") + [item]
            case "sendNow", "cancelSchedule":
                if action == "sendNow", let item = c.d.rows("scheduled").first(where: { $0.s("id") == key }) {
                    try sendPayload(c, item.only("text", "re"))
                }
                c.d["scheduled"] = c.d.rows("scheduled").filter { $0.s("id") != key }
            case "poll":
                try sendPayload(
                    c,
                    replyFields(c, key).plus([
                        "t": "poll", "q": text, "opts": params.strings("options"), "multi": on,
                    ]))
            case "vote": try sendPayload(c, ["t": "vote", "to": ref, "c": params["choices"] as? [Int] ?? []])
            case "endPoll": try sendPayload(c, ["t": "poll-close", "to": ref])
            case "post": try sendPayload(c, ["t": "post", "text": text, "p": params.s("type"), "os": on])
            case "replyPost", "take", "hidePost", "deletePost", "retryPost":
                guard let i = c.posts.firstIndex(where: { $0.s("id") == key }) else {
                    throw EchoError("Post not found")
                }
                let p = c.posts[i]
                let to = p.j("ref")
                if action == "hidePost" { c.posts[i]["hidden"] = true }
                if action == "replyPost" { try sendPayload(c, ["t": "post-reply", "text": text, "to": to]) }
                if action == "take" {
                    try sendPayload(
                        c, ["t": "post-take", "to": to, "e": p.j("takes").j(c.myPerson).s("e") == text ? "" : text])
                }
                if action == "deletePost" { try sendPayload(c, ["t": "post-del", "to": to]) }
                if action == "retryPost" {
                    if try retryPending(c, key) { return "" }
                    try require(p.b("mine") && p.s("status") == "failed", "Already sent")
                    c.posts[i]["status"] = "sending"
                    try sendPayload(
                        c,
                        p.only("text", "ts", "file").plus([
                            "id": to.s("i"), "p": p.s("type"), "t": "post", "os": p.b("shareable"),
                        ]))
                }
            default: throw EchoError("Unknown command")
            }
        }
        return ""
    }
    private func add(_ c: Entry, _ contacts: [String]) throws {
        for id in contacts {
            let direct = try find(id)
            try require(direct.d.s("kind") == "direct" && c.admin)
            try checkNetwork(direct)
            let i = try invite(["name": direct.title], group: c)
            try sendPayload(direct, ["t": "group-invite", "inv": i.inv, "g": c.title])
        }
    }
    func expire(_ c: Entry, _ items: [J], tell: Bool = true) throws {
        guard !items.isEmpty else { return }
        for x in items { try clearFile(x) }
        let ids = Set(items.map { $0.s("id") })
        for id in ids { c.history.remove(id) }
        pending.removeAll { $0.s("chat") == c.id && ids.contains($0.s("message")) }
        if tell && !c.closed { try sendPayload(c, ["t": "gone", "to": items.map(c.ref)]) }
        c.d["rotated"] = 1
    }
    // Strict chats only keep skipped message keys and previous epochs briefly,
    // including when a device switches back to stored messages.
    func purgeKeys(_ c: Entry, _ time: Int) -> Bool {
        guard var st = c.group, c.d.i("purged") < time - 30000 else { return false }
        if c.d.j("strict").b("active") { c.d["purgeThrough"] = time + 1_200_000 }
        guard c.d.i("purgeThrough") > time else { return false }
        c.d["purged"] = time
        let old = c.d.j("keyClock")
        var clock = J()
        func expired(_ key: String) -> Bool {
            let since = old.i(key, time)
            if since <= time - 600000 { return true }
            clock[key] = since
            return false
        }
        for (slot, chain) in st.current.chains {
            for g in chain.skipped.keys where expired("g\(st.current.number):\(slot):\(g)") {
                st.current.chains[slot]?.skipped[g] = nil
            }
        }
        st.history.removeAll { expired("e\($0.number)") }
        c.d["keyClock"] = clock
        c.group = st
        return true
    }
    func tick() throws -> Bool {
        let time = now
        var dirty = try expireJobs(time)
        let old = peeks.count
        peeks = peeks.filter { $0.value.d.i("created") > time - 600000 }
        if old != peeks.count { dirty = true }
        for c in chats where !c.closed && !c.d.b("blocked") {
            for x in c.d.rows("scheduled") where onNetwork(c) && x.i("at") <= time {
                _ = try execute("sendNow", ["id": c.id, "key": x.s("id")])
                dirty = true
            }
            if purgeKeys(c, time) { dirty = true }
            let ephemeral = try c.history.ephemeral.compactMap { try c.history.get($0) }
            for var m in ephemeral
            where m.s("from") == "me" && m.s("status") == "sent" && m.s("delivery").isEmpty && !m.j("eph").isEmpty
                && m.j("eph").i("at") < time - 20000
            {
                m["status"] = "undelivered"
                c.put(m)
                dirty = true
            }
            let due = ephemeral.filter { x in
                let e = x.j("eph")
                guard !e.isEmpty else { return false }
                return e.i("seen") > 0
                    ? e.i("seen") < time - min(600, max(0, e.i("ttl"))) * 1000 : e.i("at") < time - 86_400_000
            }
            if !due.isEmpty {
                try expire(c, due, tell: onNetwork(c))
                dirty = true
            }
            guard onNetwork(c) else { continue }
            let last = c.d.rows("rekeys").last
            let oldEpoch = last.map { $0.s("epoch") != String(c.d.i("epoch")) } ?? false
            if oldEpoch
                || (c.d.i("rotated", c.d.i("created")) < time - 86_400_000
                    && (last?.i("requested") ?? 0) < time - 86_400_000)
            {
                try refresh(c)
                dirty = true
            }
            if !c.admin, let first = c.d.rows("future").first, first.i("at") < time - 120000,
                c.d.j("rejoin").i("requested") < time - 600000
            {
                try refresh(c, rejoin: true)
                dirty = true
            }
        }
        for l in links where onNetwork(l) && l.d.b("confirmed") && l.d.i("retryAfter") < time { try share(l) }
        return dirty
    }
}
