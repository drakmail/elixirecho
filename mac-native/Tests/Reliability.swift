import CryptoKit
import Foundation

/// No public relays, timers or real user profile. Drive the same serialized
/// state machine explicitly, including an injected failure just before COMMIT.
enum Reliability {
    static let key = SymmetricKey(size: .bits256)
    static func engine(_ directory: URL) throws -> Engine {
        let vault = Vault(directory: directory, deviceKey: { key })
        let e = Engine(root: URL(filePath: "Resources"), vault: vault) { _, _ in }
        try vault.acquire()
        try e.loadProfile()
        e.deferredIDs = Set(e.inbox.map { $0.s("id") })
        e.ready = true
        e.subscribe()
        return e
    }
    static func mustFail(_ body: () throws -> Void) {
        do {
            try body()
            fatalError("Expected failure")
        } catch {}
    }
    static func directMembership(_ dir: URL) throws {
        let e = try engine(dir)
        defer { e.stop() }
        for suite in [Suite.classic, .pq] {
            var admin = try MLS(LocalPackage(suite, bytes("{}")))
            let bob = try LocalPackage(suite, bytes("{}"))
            let welcome = try admin.commit([bob.packet]).1
            let peer = try MLS(welcome: welcome, local: bob, expected: admin.own.key)
            let chat = e.conversation(peer, [:])
            let local = e.conversation(admin, [:])
            let stranger = try LocalPackage(suite, bytes("{}"))
            var fork = admin
            let attack = try fork.commit([stranger.packet]).0
            try require((try? e.receive(chat, attack.b64)) == nil, "Accepted a third person in a direct chat")
            try require(chat.group?.current.number == peer.current.number && chat.members.count == 2)
            let pending = e.pending.count
            mustFail { _ = try e.commit(local, [stranger.packet]) }
            try require(e.pending.count == pending && local.group?.current.number == admin.current.number)

            let keys = try suite.keys()
            let cert = try suite.sign(admin.signing, bytes("oc/v1/device|" + admin.gid.hex + "|" + keys.0.hex))
            let owner = suite == .pq ? admin.own.key.sha.hex : admin.own.key.hex
            let device = try LocalPackage(suite, json(["o": owner, "c": cert.b64, "dv": "Tablet"]), keys)
            let valid = try admin.commit([device.packet]).0
            try e.receive(chat, valid.b64)
            try require(chat.members.count == 3 && Set(chat.members.map { $0.s("person") }).count == 2)

            let group = e.conversation(peer, ["kind": "group"])
            try e.receive(group, attack.b64)
            try require(group.members.count == 3)
        }
        print("PASS: direct chat membership, linked devices and group additions")
    }
    static func check() async throws {
        let fm = FileManager.default
        let dir = fm.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? fm.removeItem(at: dir) }
        try directMembership(dir.appendingPathComponent("membership"))
        try recovery(dir.appendingPathComponent("send"))
        try crash(dir.appendingPathComponent("interrupted"))
        try historyIndex(dir.appendingPathComponent("index"))
        try await history(dir.appendingPathComponent("history"))
        try await delayed(dir)
        try await networks(dir.appendingPathComponent("networks"))
    }
    static func interrupt(_ dir: URL) throws {
        // This process creates only a fresh temporary test profile.
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: false)
        let vault = Vault(directory: dir, deviceKey: { SymmetricKey(data: Data(repeating: 7, count: 32)) })
        try vault.acquire()
        let db = try Store(vault)
        try db.transaction {
            try db.put("state", "root", ["value": "before"])
            try db.finishMigration()
        }
        try db.transaction {
            try db.put("state", "root", ["value": "after"])
            for i in 0..<80 { try db.put("jobs", String(i), ["data": String(repeating: "x", count: 64000)]) }
            _exit(42)
        }
    }
    static func crash(_ dir: URL) throws {
        let worker = Process()
        worker.executableURL = URL(filePath: CommandLine.arguments[0])
        worker.arguments = ["--interrupt-save", dir.path]
        try worker.run()
        worker.waitUntilExit()
        precondition(worker.terminationStatus == 42)
        let unavailable = Vault(directory: dir, deviceKey: { throw EchoError("Keychain unavailable") })
        try unavailable.acquire()
        mustFail { _ = try Store(unavailable) }
        unavailable.release()
        let vault = Vault(directory: dir, deviceKey: { SymmetricKey(data: Data(repeating: 7, count: 32)) })
        try vault.acquire()
        let db = try Store(vault)
        try require(try db.required("state", "root").s("value") == "before")
        try require(try db.get("jobs", "0") == nil)
        try vault.cache("test", bytes("cache"), limit: 64)
        try require(try vault.cached("test") == bytes("cache"))
        try vault.cache("test", bytes("cache"), limit: 1)
        try require(try vault.cached("test") == nil)
        print("PASS: abrupt exit during SQLite write, unavailable Keychain, bounded attachment cache")
    }
    static func recovery(_ dir: URL) throws {
        let a = try engine(dir)
        mustFail { _ = try engine(dir) }
        let group = try a.transaction { try a.execute("group", ["text": "Test"]) }
        let c = try a.find(group)
        let before = c.history.count
        a.store!.failCommit = true
        mustFail { try a.transaction { try a.sendPayload(c, ["text": "must roll back"]) } }
        precondition(c.history.count == before && a.pending.isEmpty && a.seen.isEmpty && a.retry.isEmpty)
        a.store!.failCommit = false
        try a.transaction { try a.sendPayload(c, ["text": "survives restart"]) }
        let item = a.pending[0]
        let token = item.s("token")
        let event = item.j("event").s("id")
        let id = item.s("message")
        // Upgrade a real 0.2-shaped group, including a stale manual retry.
        let legacy = dir.appendingPathComponent("legacy")
        let source = Vault(directory: legacy, deviceKey: { key })
        let history = try c.history.order.compactMap { try c.history.get($0) }
        let fields = try c.archive().plus(["messages": history])
        let pending = item.filter { $0.key != "token" }
        try source.set(
            "swift-v1",
            value: json(
                [
                    "me": ["name": "Test"], "convs": [fields],
                    "pending": [pending, pending], "seen": a.ordered,
                ] as J
            ).string)
        let migrated = try engine(legacy)
        precondition(migrated.pending.count == 1 && migrated.pending[0].j("event").s("id") == event)
        let groupCopy = try migrated.find(group)
        try require(try groupCopy.history.get(id)?.s("text") == "survives restart")
        precondition(groupCopy.group?.current.number == c.group?.current.number)
        try migrated.transaction { for i in 0..<5003 { migrated.remember("seen-\(i)") } }
        migrated.stop()
        let resumed = try engine(legacy)
        precondition(
            resumed.seen.count == 5000 && resumed.ordered.first == "seen-3" && resumed.ordered.last == "seen-5002")
        resumed.stop()
        a.connected = [0]
        a.pump()
        precondition(a.retry[token]?.attempts == 1)
        a.retry[token]?.next = 0
        a.pump()
        precondition(a.retry[token]?.attempts == 2)
        a.acknowledge(event, false, 0)
        try require(try c.history.get(id)?.s("status") == "retrying")
        try a.transaction { try a.execute("retry", ["id": group, "key": id]) }
        precondition(a.pending.count == 1 && a.pending[0].j("event").s("id") == event)
        a.store!.failCommit = true
        a.acknowledge(event, true, 0)
        try require(try c.history.get(id)?.s("status") == "sending" && a.pending.count == 1)
        a.stop()
        let b = try engine(dir)
        precondition(b.pending.count == 1 && b.pending[0].j("event").s("id") == event)
        let restored = try b.find(group)
        try require(try restored.history.get(id)?.s("text") == "survives restart")
        b.acknowledge(event, true, 0)
        b.acknowledge(event, true, 1)
        try require(try restored.history.get(id)?.s("status") == "sent" && b.pending.isEmpty)
        try b.transaction { try b.sendPayload(restored, ["text": "expires"]) }
        let last = b.pending[0].s("message")
        try b.transaction { try b.expireJobs(now + 2_592_000_001) }
        try require(try restored.history.get(last)?.s("status") == "failed" && b.pending.isEmpty)
        b.stop()
        let again = try engine(dir)
        precondition(again.pending.isEmpty)
        again.stop()
        print("PASS: exclusive profile, rollback, negative ACK, retries, restart, late/duplicate ACK, expiry")
    }

    static func historyIndex(_ dir: URL) throws {
        let a = try engine(dir)
        let c = Entry(["id": "chat", "kind": "group", "left": true])
        try a.transaction {
            a.chats.append(c)
            for i in 0..<257 { c.put(["id": String(i), "ts": 10, "text": "entry \(i)"]) }
            c.put(["id": "late", "ts": 1, "from": "peer", "uid": "other:1", "text": "late"])
            c.put(["id": "system", "ts": 11, "kind": "system"])
        }
        a.store!.failCommit = true
        mustFail {
            try a.transaction {
                c.history.remove("late")
                c.put(["id": "rollback", "ts": 2])
            }
        }
        a.store!.failCommit = false
        try a.transaction {
            for i in 128..<256 { c.history.remove(String(i)) }
            c.put(["id": "new", "ts": 10, "text": "after rollback"])
        }
        let order = ["late"] + (0..<128).map(String.init) + ["256", "new", "system"]
        precondition(c.history.order == order)
        a.stop()

        let b = try engine(dir)
        let h = try b.find("chat").history
        precondition(b.store!.messageReads == 0 && h.order == order && h.latest == "new")
        precondition(h.unread == ["late"] && h.key("other:1") == "late")
        // Simulate a pre-index SQLite profile, including a stale page from a newer client.
        let db = b.store!
        var root = try db.required("state", "root")
        root["historyIndex"] = nil
        try db.transaction {
            try db.put("state", "root", root)
            try db.put("historyIndex/chat", "0", ["obsolete": true])
        }
        b.stop()
        let upgraded = try engine(dir)
        precondition(upgraded.store!.messageReads == order.count)
        try require(try upgraded.find("chat").history.order == order)
        upgraded.stop()

        let cached = try engine(dir)
        precondition(cached.store!.messageReads == 0)
        try cached.store!.delete("historyIndex/chat", "1")
        cached.stop()
        let rebuilt = try engine(dir)
        precondition(rebuilt.store!.messageReads == order.count)
        try require(try rebuilt.find("chat").history.order == order)
        rebuilt.stop()
        let intact = try engine(dir)
        precondition(intact.store!.messageReads == 0)
        try intact.store!.delete("messages/chat")
        intact.stop()
        mustFail { _ = try engine(dir) }
        print("PASS: persisted history index, rollback, deletion, upgrade, rebuild, missing messages")
    }

    static func history(_ dir: URL) async throws {
        let old = Vault(directory: dir, deviceKey: { key })
        let count = ProcessInfo.processInfo.environment["ECHO_LARGE_TEST"] == "1" ? 100_000 : 1000
        var rows: [J] = (0..<count).map { i in
            ["id": String(i), "text": i == 7 ? "Секретный маяк" : "hello \(i)", "ts": i, "from": "me"]
        }
        rows[7]["uid"] = "author:7"
        rows[count - 1]["re"] = ["k": "author", "i": "7"]
        let chat: J = ["id": "archive", "name": "History", "kind": "group", "messages": rows, "left": true]
        try old.set("swift-v1", value: json(["me": ["name": "Old"], "convs": [chat]] as J).string)
        let started = now
        let a = try engine(dir)
        let c = try a.find("archive")
        precondition(c.history.count == count)
        let result = try await object(bytes(a.command("search", ["text": "МАЯК"])))
        precondition(result.rows(c.id).first?.s("key") == "7")
        let reply = try c.history.get(String(count - 1))!
        let quote = a.messageView(reply, c).j("quote")
        precondition(quote.s("text") == "Секретный маяк" && quote.s("id") == "author:7")
        _ = try await a.command("history", ["id": c.id, "key": quote.s("id")])
        precondition(a.windowAnchor == "0")
        _ = try await a.command("history", ["id": c.id, "key": "79", "direction": "newer"])
        precondition(a.windowAnchor == "79")
        _ = try await a.command("history", ["id": c.id, "key": "79", "direction": "older"])
        precondition(a.windowAnchor == "0")
        let changes = a.store!.changes
        try a.transaction { c.put(["id": "7", "uid": "author:7", "text": "edited", "ts": 7, "from": "me"]) }
        precondition(a.messageView(reply, c).j("quote").s("text") == "edited")
        // One message, one index page, the chat and the profile root.
        precondition(a.store!.changes - changes == 4)
        a.stop()
        let migrated = now
        let b = try engine(dir)
        let loaded = now
        precondition(b.store!.messageReads == 0)
        let pageStart = now
        _ = try await b.command("history", ["id": c.id])
        let pageTime = now - pageStart
        // The last message quotes an original outside the page.
        precondition(b.store!.messageReads == b.windowSize + 1)
        try require(try b.find("archive").history.get("7")?.s("text") == "edited")
        let gone = try await object(bytes(b.command("search", ["text": "маяк"])))
        precondition(gone.isEmpty)
        b.stop()
        let path = dir.appendingPathComponent("history.sqlite")
        let data = try Data(contentsOf: path)
        precondition(data.range(of: bytes("edited")) == nil && data.range(of: bytes("hello 333")) == nil)
        // A damaged/missing DB must never silently reimport the old profile.
        try bytes("broken").write(to: path)
        mustFail { _ = try engine(dir) }
        try FileManager.default.removeItem(at: path)
        mustFail { _ = try engine(dir) }
        print(
            "PASS: \(count) legacy rows, search, paging, incremental write, corruption. Migration \(migrated-started) ms, reopen \(loaded-migrated) ms, latest page \(pageTime) ms"
        )
    }

    static func delayed(_ dir: URL) async throws {
        let path = dir.appendingPathComponent("incoming")
        let a = try engine(path)
        let b = try engine(dir.appendingPathComponent("other"))
        let invite = try a.transaction { try a.invite(["name": "Sender"]) }
        b.me = ["name": "Other"]
        try b.transaction { try b.accept(invite.inv) }
        let clear = bytes(b.pending[0].j("event").s("content"))
        let key = randomBytes(32)
        let iv = randomBytes(12)
        let cipher = try key.seal(clear, iv)
        let meta: J = [
            "x": cipher.sha.hex, "iv": iv.b64, "k": key.b64, "size": clear.count,
            "urls": ["https://nostr.download/slow"],
        ]
        let event = try Nostr.sign(445, [["h", invite.secret.tag("join")]], "~blob " + json(meta).string)
        let frame = try json(["EVENT", "test", event] as [Any]).string
        let id = event.s("id")
        a.transport.queue.sync {
            a.relay("message", 0, frame)
            a.relay("message", 1, frame)
            a.drain()
            precondition(a.inbox.count == 1 && !a.seen.contains(id))
        }
        _ = try await a.command("receipts", ["on": false])
        precondition(a.transport.queue.sync { !a.inFlight.isEmpty })
        for _ in 0..<100 {
            if a.transport.queue.sync(execute: { a.inFlight.isEmpty }) { break }
            try await Task.sleep(for: .milliseconds(50))
        }
        a.transport.queue.sync {
            precondition(a.inFlight.isEmpty && a.inbox.count == 1 && !a.seen.contains(id) && !a.retry.isEmpty)
        }
        let task = Task { try await Media.download(meta, via: .direct) }
        try await Task.sleep(for: .milliseconds(50))
        task.cancel()
        do {
            _ = try await task.value
            fatalError("Expected cancelled transfer")
        } catch is CancellationError {}
        a.stop()
        var request = URLRequest(url: URL(string: "http://127.0.0.1:17778/upload")!)
        request.httpMethod = "PUT"
        _ = try await URLSession.shared.upload(for: request, from: cipher)
        let restored = try engine(path)
        restored.transport.queue.sync { restored.drain() }
        for _ in 0..<100 {
            if restored.transport.queue.sync(execute: { restored.seen.contains(id) }) { break }
            try await Task.sleep(for: .milliseconds(50))
        }
        restored.transport.queue.sync {
            restored.relay("message", 0, frame)
            precondition(
                restored.inbox.isEmpty && restored.chats.count == 1 && restored.seen.contains(id)
                    && restored.received.isEmpty)
        }
        restored.stop()
        b.stop()
        print("PASS: delayed blob does not block commands, outage, durable inbox replay, deduplication")
    }
}
