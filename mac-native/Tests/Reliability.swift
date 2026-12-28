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
            let peer = try MLS(welcome: admin.commit(Package(suite, bob.message)).welcome, local: bob)
            let chat = try e.conversation(peer, [:])
            let local = try e.conversation(admin, [:])
            let stranger = try Package(suite, LocalPackage(suite, bytes("{}")).message)
            var fork = admin
            let attack = try fork.commit(stranger).packet
            try require((try? e.receive(chat, attack.b64)) == nil, "Accepted a third person in a direct chat")
            try require(chat.group?.epoch == peer.epoch && chat.members.count == 2)
            let pending = e.pending.count
            mustFail { _ = try e.commit(local, stranger) }
            try require(e.pending.count == pending && local.group?.epoch == admin.epoch)

            let valid = try admin.commit(Package(suite, admin.device("Tablet").message)).packet
            try e.receive(chat, valid.b64)
            try require(chat.members.count == 3 && Set(chat.members.map { $0.s("person") }).count == 2)

            let group = try e.conversation(peer, ["kind": "group"])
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
        try await outdated(dir.appendingPathComponent("outdated"))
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
            try db.finishCreation()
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
        try again.transaction { for i in 0..<5003 { again.remember("seen-\(i)") } }
        again.stop()
        let resumed = try engine(dir)
        precondition(
            resumed.seen.count == 5000 && resumed.ordered.first == "seen-3" && resumed.ordered.last == "seen-5002")
        try require(try resumed.find(group).group?.epoch == 0)
        resumed.stop()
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
        // Simulate an index for another language, including a stale page from a newer client.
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
        let count = ProcessInfo.processInfo.environment["ECHO_LARGE_TEST"] == "1" ? 100_000 : 1000
        var rows: [J] = (0..<count).map { i in
            ["id": String(i), "text": i == 7 ? "Секретный маяк" : "hello \(i)", "ts": i, "from": "me"]
        }
        rows[7]["uid"] = "author:7"
        rows[count - 1]["re"] = ["k": "author", "i": "7"]
        let started = now
        let a = try engine(dir)
        let c = Entry(["id": "archive", "name": "History", "kind": "group", "messages": rows, "left": true])
        try a.transaction {
            a.chats.append(c)
            c.importMessages()
        }
        let imported = now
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
        let closed = now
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
        // A damaged or missing database must never silently become a new profile.
        try bytes("broken").write(to: path)
        mustFail { _ = try engine(dir) }
        try FileManager.default.removeItem(at: path)
        mustFail { _ = try engine(dir) }
        print(
            "PASS: \(count) rows, search, paging, incremental write, corruption. Import \(imported-started) ms, reopen \(loaded-closed) ms, latest page \(pageTime) ms"
        )
    }

    /// The files of the old version stay as they are until the person agrees to lose them.
    static func outdated(_ dir: URL) async throws {
        let fm = FileManager.default
        let old = dir.appendingPathComponent("EchoMac")
        try fm.createDirectory(at: old, withIntermediateDirectories: true)
        for name in ["history.sqlite", "device.v1", "key.v1", ".profile.lock"] {
            try bytes("old " + name).write(to: old.appendingPathComponent(name))
        }
        func files() throws -> [String: Data] {
            try Dictionary(
                uniqueKeysWithValues: fm.contentsOfDirectory(atPath: old.path).map {
                    ($0, try Data(contentsOf: old.appendingPathComponent($0)))
                })
        }
        let before = try files()
        let profile = dir.appendingPathComponent("Echo")
        for _ in 0..<2 {
            let peer = Peer(directory: profile, key: key)
            for (action, params) in [("start", [:]), ("unlock", ["text": "test"])] as [(String, J)] {
                let result = try await peer.engine.command(action, params)
                try require(result == "outdated")
            }
            for action in ["profile", "tor", "password"] {
                do {
                    _ = try await peer.engine.command(action, ["text": "Test", "on": true])
                    fatalError("Unexpected command: " + action)
                } catch {}
            }
            peer.engine.stop()
        }
        // The old version is still running.
        let running = open(old.appendingPathComponent(".profile.lock").path, O_RDWR)
        try require(flock(running, LOCK_EX | LOCK_NB) == 0)
        let peer = Peer(directory: profile, key: key)
        do {
            _ = try await peer.engine.command("startOver")
            fatalError("Deleted a profile in use")
        } catch {}
        try require(try files() == before && !fm.fileExists(atPath: profile.path))
        close(running)
        var result = try await peer.engine.command("startOver")
        try require(result == "ready" && !fm.fileExists(atPath: old.path) && peer.state.name == nil)
        _ = try await peer.engine.command("profile", ["text": "New"])
        peer.engine.stop()
        // Now it cannot delete anything.
        let again = Peer(directory: profile, key: key)
        result = try await again.engine.command("startOver")
        try require(result == "ready" && again.state.name == "New")
        again.engine.stop()
        print("PASS: a profile of the old version is kept until the person agrees")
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
