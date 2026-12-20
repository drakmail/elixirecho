import Foundation

extension Engine {
    private func legacy() throws -> J {
        let saved = try vault.get("swift-v1")
        if !saved.isEmpty {
            let state = try object(bytes(saved))
            try require(state["convs"] is [J] && state["me"] is J, "Invalid legacy profile")
            return state
        }
        var state = J()
        for key in ["me","prefs","convs","invites","joins","links","addressBook","seen"] {
            let value = try vault.get(key)
            if !value.isEmpty {
                state[key] = try JSONSerialization.jsonObject(with:bytes(value),options:.fragmentsAllowed)
            }
        }
        return state
    }

    func loadProfile() throws {
        let db = try Store(vault)
        store = db
        let root = try db.get("state","root")
        let state = try root ?? legacy()
        me = state.j("me")
        prefs = state.j("prefs")
        book = state.rows("addressBook")
        invites = state.rows("invites").map(Entry.init)
        joins = state.rows("joins").map(Entry.init)
        links = state.rows("links").map(Entry.init)
        savedChats = Set(state.strings("chats"))
        savedJobs = Set(state.strings("outbox") + state.strings("inbox"))
        if root == nil {
            chats = state.rows("convs").map(Entry.init)
            for c in chats {
                try c.restore()
                c.importMessages()
            }
            pending = state.rows("pending").map { $0.plus(["token":newID()]) }
            inbox = []
            ordered = Array(state.strings("seen").suffix(5000))
        } else {
            chats = try state.strings("chats").map { id in
                let c = try Entry(db.required("chats",id))
                try require(c.id == id, "Chat identity mismatch")
                try c.restore()
                try c.history.load(db,c,c.d.i("historyCount",-1))
                c.d["historyCount"] = nil
                c.dirty = false
                return c
            }
            pending = try state.strings("outbox").map { try db.required("jobs",$0) }
            inbox = try state.strings("inbox").map { try db.required("jobs",$0) }
            ordered = try db.required("state","seen").strings("ids")
        }
        seen = Set(ordered)
        for c in chats {
            for id in c.history.ephemeral {
                if var m = try c.history.get(id), m.s("status") == "sending" {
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
        try save(migrating:root == nil, seenChanged:root == nil)
        // A committed database always wins over 0.1/0.2, even after a crash
        // between COMMIT and this marker. Never fall back if the DB is lost.
        if try vault.get("sqlite-v1").isEmpty { try vault.set("sqlite-v1",value:"1") }
    }

    /// Protocol callbacks run serially. Entry dictionaries and MLS structs
    /// use copy-on-write. History keeps a per-row undo log instead of copying
    /// the entire message index for each operation.
    @discardableResult
    func transaction<T>(_ body: () throws -> T, saveIf: (T) -> Bool = { _ in true }) throws -> T {
        try require(ready && !stopped,"Closed")
        let previous = (me,prefs,book,chats,invites,joins,links,peeks,pending,inbox)
        let entries = (chats + invites + joins + links + Array(peeks.values)).map { ($0,$0.d,$0.group,$0.dirty) }
        let oldIDs = ordered
        let value: T
        do {
            value = try body()
            if saveIf(value) { try save(seenChanged:oldIDs != ordered) }
        } catch {
            (me,prefs,book,chats,invites,joins,links,peeks,pending,inbox) = previous
            for (entry,fields,group,dirty) in entries {
                entry.d = fields
                entry.group = group
                entry.dirty = dirty
                entry.history.finish(rollback:true)
            }
            ordered = oldIDs
            seen = Set(oldIDs)
            afterCommit = []
            throw error
        }
        if prefs.j("hues") as? [String:String] != previous.1.j("hues") as? [String:String] {
            changedViews = Set(chats.map(\.id))
        }
        for (entry,_,_,_) in entries where entry.d.b("shared") {
            changedViews.insert(entry.d.s("groupConvId"))
        }
        for entry in invites where entry.d.b("shared") { changedViews.insert(entry.d.s("groupConvId")) }
        let effects = afterCommit
        afterCommit = []
        for effect in effects { effect() }
        if saveIf(value) {
            subscribe()
            pump()
            snapshot()
        }
        return value
    }

    private func save(migrating:Bool = false, seenChanged:Bool) throws {
        guard let store else { throw EchoError("Profile not open") }
        let ids = chats.map(\.id)
        try require(Set(ids).count == ids.count && !ids.contains(""), "Duplicate chat IDs")
        let durable = pending.filter { $0.j("event").i("kind") != 21445 }
        let outIDs = durable.map { $0.s("token") }
        let inIDs = inbox.map { $0.s("token") }
        let jobs = Set(outIDs + inIDs)
        let current = Set(ids)
        let root:J = ["me":me,"prefs":prefs,"chats":ids,"invites":invites.map(\.d),
                      "joins":joins.map(\.d),"links":links.map(\.d),"addressBook":book,
                      "outbox":outIDs,"inbox":inIDs]
        try store.transaction {
            for id in savedChats.subtracting(current) {
                try store.delete("chats",id)
                try store.delete("messages/" + id)
            }
            for c in chats where c.dirty || c.history.dirty {
                c.history.attach(store,c.id)
                try c.history.save(store)
                try store.put("chats",c.id,c.archive().plus(["historyCount":c.history.count]))
            }
            for token in savedJobs.subtracting(jobs) { try store.delete("jobs",token) }
            // Job payloads are immutable. Replacing a blob with a signed
            // event gives it a fresh token in the same transaction.
            for item in durable + inbox where !savedJobs.contains(item.s("token")) {
                try store.put("jobs", item.s("token"),item)
            }
            if seenChanged { try store.put("state","seen",["ids":ordered]) }
            try store.put("state","root",root)
            if migrating { try store.finishMigration() }
        }
        savedChats = current
        savedJobs = jobs
        for c in chats where c.dirty || c.history.dirty {
            changedViews.insert(c.id)
            c.history.finish()
            c.dirty = false
        }
    }
}
