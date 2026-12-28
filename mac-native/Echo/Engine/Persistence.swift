import Foundation

extension Engine {
    func loadProfile() throws {
        let db = try Store(vault)
        store = db
        let root = try db.get("state", "root")
        let state = root ?? [:]
        me = state.j("me")
        prefs = state.j("prefs")
        book = state.rows("addressBook")
        invites = state.rows("invites").map(Entry.init)
        joins = state.rows("joins").map(Entry.init)
        links = state.rows("links").map(Entry.init)
        savedChats = Set(state.strings("chats"))
        savedJobs = Set(state.strings("outbox") + state.strings("inbox"))
        let useIndex = state.s("historyIndex") == History.indexVersion
        chats = try state.strings("chats").map { id in
            let c = try Entry(db.required("chats", id))
            try require(c.id == id, "Chat identity mismatch")
            try c.restore()
            try c.history.load(db, c, c.d.i("historyCount", -1), useIndex: useIndex)
            c.d["historyCount"] = nil
            c.dirty = false
            return c
        }
        pending = try state.strings("outbox").map { try db.required("jobs", $0) }
        inbox = try state.strings("inbox").map { try db.required("jobs", $0) }
        seenCursor = state.i("seenCursor")
        ordered = try (max(0, seenCursor - 5000)..<seenCursor).map {
            try db.required("seen", String($0 % 5000)).s("id")
        }
        seen = Set(ordered)
        for c in chats {
            for id in c.history.ephemeral {
                if var m = try c.history.get(id), ["sending", "retrying"].contains(m.s("status")) {
                    m["status"] = "undelivered"
                    c.put(m)
                }
            }
        }
        pending.removeAll { $0.j("event").i("kind") == 21445 }
        for job in pending {
            try status(job, "sending")
        }
        _ = try expireJobs(now)
        try save(first: root == nil, previousCursor: seenCursor)
        for effect in afterCommit { effect() }
        afterCommit = []
        // From now on a lost database is an error and not a new profile.
        if try vault.get("sqlite-v1").isEmpty { try vault.set("sqlite-v1", value: "1") }
    }

    /// Protocol callbacks run serially. Entry dictionaries use copy-on-write
    /// and a state of MLS never changes. History keeps a per-row undo log
    /// instead of copying the entire message index for each operation.
    @discardableResult
    func transaction<T>(_ body: () throws -> T, saveIf: (T) -> Bool = { _ in true }) throws -> T {
        try require(ready && !stopped, "Closed")
        let previous = (me, prefs, book, chats, invites, joins, links, peeks, pending, inbox)
        let entries = (chats + invites + joins + links + Array(peeks.values)).map { ($0, $0.d, $0.group, $0.dirty) }
        let oldIDs = ordered
        let previousCursor = seenCursor
        let value: T
        let shouldSave: Bool
        do {
            value = try body()
            shouldSave = saveIf(value)
            if shouldSave { try save(previousCursor: previousCursor) }
        } catch {
            (me, prefs, book, chats, invites, joins, links, peeks, pending, inbox) = previous
            for (entry, fields, group, dirty) in entries {
                entry.d = fields
                entry.group = group
                entry.dirty = dirty
                entry.history.finish(rollback: true)
            }
            ordered = oldIDs
            seenCursor = previousCursor
            seen = Set(oldIDs)
            afterCommit = []
            throw error
        }
        if prefs.j("hues") as? [String: String] != previous.1.j("hues") as? [String: String] {
            changedViews = Set(chats.map(\.id))
        }
        for (entry, _, _, _) in entries where entry.d.b("shared") {
            changedViews.insert(entry.d.s("groupConvId"))
        }
        for entry in invites where entry.d.b("shared") { changedViews.insert(entry.d.s("groupConvId")) }
        let effects = afterCommit
        afterCommit = []
        for effect in effects { effect() }
        if shouldSave {
            subscribe()
            pump()
            snapshot()
        }
        return value
    }

    private func save(first: Bool = false, previousCursor: Int) throws {
        guard let store else { throw EchoError("Profile not open") }
        let ids = chats.map(\.id)
        try require(Set(ids).count == ids.count && !ids.contains(""), "Duplicate chat IDs")
        let durable = pending.filter { $0.j("event").i("kind") != 21445 }
        let outIDs = durable.map { $0.s("token") }
        let inIDs = inbox.map { $0.s("token") }
        let jobs = Set(outIDs + inIDs)
        let current = Set(ids)
        let root: J = [
            "me": me, "prefs": prefs, "chats": ids, "invites": invites.map(\.d),
            "joins": joins.map(\.d), "links": links.map(\.d), "addressBook": book,
            "outbox": outIDs, "inbox": inIDs, "seenCursor": seenCursor, "historyIndex": History.indexVersion,
        ]
        try store.transaction {
            for id in savedChats.subtracting(current) {
                try store.delete("chats", id)
                try store.delete("messages/" + id)
                try store.delete("historyIndex/" + id)
            }
            for c in chats where c.dirty || c.history.dirty {
                c.history.attach(store, c.id)
                try c.history.save(store)
                try store.put("chats", c.id, c.archive().plus(["historyCount": c.history.count]))
            }
            for token in savedJobs.subtracting(jobs) { try store.delete("jobs", token) }
            // Job payloads are immutable. Replacing a blob with a signed
            // event gives it a fresh token in the same transaction.
            for item in durable + inbox where !savedJobs.contains(item.s("token")) {
                try store.put("jobs", item.s("token"), item)
            }
            // Recycle 5,000 slots without rewriting the full replay window on every frame.
            for position in max(previousCursor, seenCursor - 5000)..<seenCursor {
                let index = ordered.count - (seenCursor - position)
                try store.put("seen", String(position % 5000), ["id": ordered[index]])
            }
            try store.put("state", "root", root)
            if first { try store.finishCreation() }
        }
        if current != savedChats || chats.contains(where: { $0.history.dirty }) { historyRevision += 1 }
        savedChats = current
        savedJobs = jobs
        for c in chats where c.dirty || c.history.dirty {
            changedViews.insert(c.id)
            c.history.finish()
            c.dirty = false
        }
    }
}
