import Foundation

extension Entry {
    var muted: Bool { d.b("muted") || (d["muted"] is J && d.j("muted").i("until", Int.max) > now) }
    var title: String {
        d.s("kind") == "group" ? d.s("name", "Echo") : d.s("label").isEmpty ? d.s("peerName", "Echo") : d.s("label")
    }
}
extension Engine {
    func picture(_ fields: J) -> String? {
        if !fields.s("d").isEmpty { return "data:image/png;base64," + fields.s("d") }
        let a = fields.s("a")
        return a.isEmpty ? nil : String(a.prefix(8))
    }
    func preview(_ m: J) -> String {
        if m.b("deleted") { return tr("chat.deleted") }
        if !m.j("poll").isEmpty { return m.j("poll").s("q") }
        if !m.j("file").isEmpty { return m.j("file").s("name") }
        if !m.j("inv").isEmpty { return tr("default.invitation") + " · " + m.s("g", m.j("inv").s("n")) }
        let pay = m.j("pay")
        let loc = m.j("loc")
        if !pay.isEmpty {
            return String(format: "€%.2f", Double(pay.i("amt")) / 100) + " · " + pay.s("name") + " · "
                + pay.s("iban")
        }
        if let lat = loc["lat"] as? Double, let lon = loc["lon"] as? Double { return "\(lat), \(lon)" }
        return m.s("text")
    }
    func forwardable(_ m: J) -> Bool {
        if m.b("deleted") || !m.s("kind").isEmpty || !m.j("eph").isEmpty || !m.j("poll").isEmpty
            || !m.j("pay").isEmpty
        {
            return false
        }
        return !["uploading", "failed", "sending", "retrying", "queued"].contains(m.s("status"))
            && (!m.s("text").isEmpty || !m.j("file").isEmpty || !m.j("loc").isEmpty)
    }
    func fileView(_ f: J) -> J? {
        guard !f.isEmpty else { return nil }
        var file: J = [
            "name": f.s("name", "file").cleanName, "mime": f.s("mime", "application/octet-stream"),
            "size": f.i("size"), "voice": f.b("voice"),
        ]
        file["thumb"] = f["thumb"] as? String
        return file
    }
    private func senderID(_ m: J, _ c: Entry) -> String {
        let key = c.ref(m).s("k")
        return c.members.first { $0.s("key") == key }?.s("person") ?? key
    }
    // Resolve only the original message, even when it is itself a reply or outside the current page.
    private func quoteView(_ ref: J, _ c: Entry) -> J? {
        guard !ref.isEmpty else { return nil }
        guard let key = c.history.key(ref.uid), let original = try? c.history.get(key) else {
            return ["text": "", "mine": false, "deleted": true]
        }
        var quote: J = [
            "id": original.s("uid", key), "senderID": senderID(original, c), "mine": original.s("from") == "me",
            "deleted": original.b("deleted"),
            "text": original.j("file").isEmpty ? preview(original) : original.s("text"),
        ]
        quote["sender"] = original["sender"] as? String
        quote["file"] = fileView(original.j("file"))
        return quote
    }
    func messageView(_ m: J, _ c: Entry?) -> J {
        var text = m.j("file").isEmpty && m.j("poll").isEmpty ? preview(m) : m.s("text")
        if m.s("kind") == "system" && !m.s("key").isEmpty { text = tr(m.s("key"), m.j("params")) }
        var view: J = [
            "id": m.s("uid", m.s("id")), "key": m.s("id"), "ts": m.i("ts"), "mine": m.s("from") == "me",
            "text": text,
            "edited": m.b("edited"), "deleted": m.b("deleted"), "forwarded": m.b("fw"),
            "forwardable": c != nil && forwardable(m),
            "accepted": m.b("accepted"),
        ]
        for key in ["status", "delivery", "kind", "sender"] { view[key] = m[key] as? String }
        view["file"] = fileView(m.j("file"))
        if let buttons = m["buttons"] as? [[String]], !buttons.isEmpty {
            view["buttons"] = buttons.filter { $0.count == 2 }
        }
        if let c {
            if !m.b("deleted") { view["quote"] = quoteView(m.j("re"), c) }
            if c.d.s("kind") == "group" { view["senderID"] = senderID(m, c) }
        }
        if ["group-invite", "dm-invite"].contains(m.s("kind")), !m.j("inv").isEmpty {
            let inv = m.j("inv")
            let secret = inv.bin("s")
            let sent = invites.first { $0.secret == secret }
            let joined = joins.first { $0.secret == secret }
            var invitation: J = [
                "title": m.s("g", inv.s("n")).cleanName, "own": m.s("from") == "me" || sent != nil,
            ]
            invitation["chatID"] = sent?.d["groupConvId"] ?? sent?.d["convId"] ?? joined?.d["convId"]
            view["invitation"] = invitation
        }
        let reactions = m.j("reactions")
        let person = c?.myPerson ?? ""
        view["reactions"] = reactions.keys.sorted().compactMap { e -> J? in
            let people = reactions.strings(e)
            return people.isEmpty
                ? nil
                : [
                    "emoji": e, "count": people.count, "mine": people.contains(person),
                    "people": Array(people.prefix(3)),
                ]
        }
        let p = m.j("poll")
        if !p.isEmpty {
            let options = p.strings("opts")
            let votes = p.j("votes")
            let counts = options.indices.map { i in
                votes.values.filter { ($0 as? [Int])?.contains(i) == true }.count
            }
            view["poll"] =
                [
                    "question": p.s("q"), "options": options, "multi": p.b("multi"), "closed": p.b("closed"),
                    "counts": counts, "mine": votes[person] as? [Int] ?? [],
                ] as J
        }
        return view
    }
    func shared(_ c: Entry) -> Entry? { invites.first { $0.d.b("shared") && $0.d.s("groupConvId") == c.id } }
    // A one-character query can match every index signature. Yield between
    // batches so the socket and command callbacks are never queued behind a full scan.
    func search(_ text: String, _ continuation: CheckedContinuation<String, Error>) {
        let request = UUID()
        searchID = request
        let targets = chats.map(\.id)
        var index = 0
        var end = Int.max
        var results = [String: [J]]()
        func step() {
            guard !stopped && searchID == request else {
                continuation.resume(throwing: CancellationError())
                return
            }
            do {
                if index >= targets.count || text.isEmpty {
                    continuation.resume(returning: try json(results).string)
                    return
                }
                let id = targets[index]
                if let c = chats.first(where: { $0.id == id }) {
                    end = min(end, c.history.count)
                    let start = max(0, end - 128)
                    let rows = try c.history.search(text, range: start..<end) { m in
                        m.j("poll")["q"] as? String ?? m.j("file")["name"] as? String ?? self.preview(m)
                    }
                    let room = 50 - (results[id]?.count ?? 0)
                    if !rows.isEmpty {
                        results[id, default: []] += rows.prefix(room).map { messageView($0, c) }
                    }
                    end = rows.count >= room ? 0 : start
                } else {
                    end = 0
                    results[id] = nil
                }
                if end == 0 {
                    index += 1
                    end = Int.max
                }
                transport.queue.async { step() }
            } catch { continuation.resume(throwing: error) }
        }
        step()
    }
    func browse(_ params: J) {
        changedViews.insert(windowChat)
        windowChat = params.s("id")
        windowAnchor = ""
        if let c = chats.first(where: { $0.id == windowChat }) {
            let order = c.history.order
            let key = params.s("key")
            let target = c.history.key(key) ?? key
            if !key.isEmpty, let at = order.firstIndex(of: target) {
                let offset =
                    params.s("direction") == "older"
                    ? 1 - windowSize : params.s("direction") == "newer" ? 0 : -windowSize / 2
                let start = max(0, at + offset)
                if start + windowSize < order.count { windowAnchor = order[start] }
            }
        }
        changedViews.insert(windowChat)
        snapshot()
    }
    private func chatView(_ c: Entry) throws -> J {
        let group = c.d.s("kind") == "group"
        var people = [J]()
        var ids = Set<String>()
        for row in c.members {
            let id = row.s("person")
            guard ids.insert(id).inserted else { continue }
            let base = row.s("name")
            let duplicate = c.members.contains { $0.s("person") != id && $0.s("name") == base }
            var p: J = [
                "name": duplicate ? base + " (" + id.prefix(4) + ")" : base, "me": id == c.myPerson,
                "admin": id == c.creator, "id": id, "bot": row.b("bot"),
            ]
            let profile = c.d.j("profiles").j(id)
            p["avatar"] = picture(profile.isEmpty ? ["a": row.s("avatar")] : profile)
            people.append(p)
        }
        let order = c.history.order
        let active = windowChat == c.id
        let size = active ? windowSize : 1
        let offset = active && !windowAnchor.isEmpty ? order.firstIndex(of: windowAnchor) : nil
        let start = offset ?? max(0, order.count - size)
        let page = order.dropFirst(start).prefix(size)
        let latest = try c.history.latest.flatMap { try c.history.get($0) }
        var view: J = [
            "id": c.id, "kind": c.d.s("kind"), "title": c.title, "created": c.d.i("created"), "tag": c.tag,
            "unread": c.d.i("unread"), "net": c.d.echoNetwork,
            "muted": c.muted, "verified": c.d.b("verified"), "archived": c.d.b("archived"),
            "blocked": c.d.b("blocked"), "closed": c.closed,
            "admin": c.admin, "rename": !group || c.myPerson == c.creator, "people": people,
            "code": c.d.strings("codeEmoji"),
            "scheduled": c.d.rows("scheduled").map { item -> J in
                var scheduled = item.only("id", "text", "at")
                scheduled["quote"] = quoteView(item.j("re"), c)
                return scheduled
            },
            "messages": try page.compactMap { try c.history.get($0) }.map { messageView($0, c) },
            "previewOnly": !active, "older": start > 0, "newer": start + size < order.count,
        ]
        if let latest, latest.s("id") != page.last { view["summary"] = messageView(latest, c) }
        view["avatar"] = group ? picture(c.d.j("pic")) : people.first { !$0.b("me") }?["avatar"] as? String
        view["strict"] = c.d["strict"]
        view["hue"] = prefs.j("hues")[c.id]
        if let i = shared(c) {
            view["approval"] = i.d.b("approve")
            view["requests"] = i.d.rows("requests").map { ["id": $0.s("kpHash"), "name": $0.s("n")] }
            view["link"] = InvitationURL.link(i.inv)
        }
        return view
    }
    private func pendingView(_ x: Entry, _ kind: String) -> J {
        let d = x.d
        var v: J = [
            "id": x.id, "kind": kind, "net": x.d.echoNetwork,
            "title": d.s("label", d.j("hello").j("g").s("name", d.s("inviterName", "Invitation"))), "unread": 0,
            "created": d.i("created"), "messages": d.rows("outbox").map { messageView($0, nil) },
            "status": d.s("status"),
        ]
        if kind == "invite" { v["link"] = InvitationURL.link(x.inv) }
        v["contact"] = d["contact"]
        v["avatar"] = d.j("hello")["a"] as? String
        return v
    }
    func snapshot() {
        guard ready && !stopped else { return }
        var views: [J]
        do { views = try chats.filter { changedViews.contains($0.id) }.map(chatView) } catch {
            report(error)
            return
        }
        var mapped = [String: String]()
        for x in invites + joins {
            if !x.d.s("convId").isEmpty {
                mapped[x.id] = x.d.s("convId")
                continue
            }
            if x.d.s("status") == "pending" && x.d.s("kind") != "group" { views.append(pendingView(x, "invite")) }
            if ["waiting", "declined", "rejected", "refused"].contains(x.d.s("status")) {
                views.append(pendingView(x, "join"))
            }
        }
        let devices = links.filter(onNetwork).map { l -> J in
            var x: J = [
                "id": l.id, "role": l.d.s("role"), "label": l.d.s("label", l.d.s("myLabel", "Mac")),
                "confirmed": l.d.b("confirmed"),
            ]
            x["code"] = l.d["code"]
            if l.d.s("status") == "waiting" { x["link"] = InvitationURL.base + "l=" + l.d.s("offer") }
            return x
        }
        var posts = [J]()
        for c in chats where onNetwork(c) && !c.d.b("blocked") {
            for p in c.posts where !p.b("hidden") && p.s("deleted").isEmpty && p.i("ts") > now - 2_592_000_000 {
                var v: J = [
                    "id": p.s("id"), "chat": c.id, "name": p.s("name"), "mine": p.b("mine"), "ts": p.i("ts"),
                    "text": p.s("text"), "type": p.s("type"),
                ]
                v["status"] = p["status"] as? String
                v["file"] = fileView(p.j("file"))
                v["replies"] = p.rows("replies").map {
                    ["id": $0.s("id"), "name": $0.s("name"), "text": $0.s("text")]
                }
                v["takes"] = p.j("takes").values.compactMap { value -> String? in
                    guard let t = value as? J, !t.s("e").isEmpty else { return nil }
                    return t.s("n") + " · " + t.s("e")
                }
                posts.append(v)
            }
        }
        let relays = relayURLs.enumerated().map {
            ["url": $1, "state": connected.contains($0) ? "open" : connecting.contains($0) ? "connecting" : "idle"]
        }
        var ui: J = [
            "tor": tor, "torStatus": torStatus.rawValue, "torPercent": Int(torProgress.percent),
            "revision": historyRevision, "chats": views, "chatOrder": chats.map(\.id),
            "posts": posts.sorted { $0.i("ts") > $1.i("ts") }, "links": devices, "mapped": mapped,
            "pass": vault.protected, "book": book,
            "receipts": prefs["readReceipts"] as? Bool != false, "relays": relays,
        ]
        ui["torReason"] = torProgress.issue.flatMap { TorReason(rawValue: "\($0)")?.rawValue }
        ui["name"] = me["name"]
        ui["avatar"] = picture(["d": me.s("photo"), "a": me.s("avatar")])
        do {
            event("state", try json(ui).string)
            changedViews.removeAll()
        } catch { report(error) }
    }
}
