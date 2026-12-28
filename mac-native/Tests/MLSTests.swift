import Foundation

/// The core has its own tests. These check the border with Swift and the exchange with the web client.
enum MLSTests {
    static func check() throws {
        for suite in [Suite.pq, .classic] {
            try web(suite)
            try border(suite)
        }
        try threads()
        try events()
    }

    private static func web(_ suite: Suite) throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        func get(_ name: String) throws -> B { try B(contentsOf: dir.appendingPathComponent(name)) }
        func put(_ name: String, _ data: B) throws { try data.write(to: dir.appendingPathComponent(name)) }
        func peer(_ step: String) throws {
            let p = Process()
            p.executableURL = URL(filePath: "/usr/bin/env")
            p.arguments = [
                "deno", "run", "--config=../bots/deno.json", "--allow-read=" + dir.path,
                "--allow-write=" + dir.path, "Tests/MLS.js", dir.path, suite == .pq ? "pq" : "classic", step,
            ]
            try p.run()
            p.waitUntilExit()
            try require(p.terminationStatus == 0, "Web MLS failed")
        }
        try peer("start")
        let b = try Package(suite, get("web"))
        let c = try LocalPackage(suite, bytes("{\"n\":\"C\"}"))
        var group = try MLS(LocalPackage(suite, bytes("{}")))
        try put("welcome", group.commit(b).welcome)
        try put("message", group.application(bytes("message")))
        let add = try group.commit(Package(suite, c.message))
        try put("add", add.packet)
        var third = try MLS(welcome: add.welcome, local: c)
        let rotate = try group.commit().packet
        try put("rotate", rotate)
        _ = try third.receive(rotate, admin: 0)
        let remove = try group.commit(remove: [2]).packet
        try put("remove", remove)
        guard case .removed(readmitted: false) = try third.receive(remove, admin: 0) else { fatalError() }
        try put("last", group.application(bytes("last")))
        try peer("finish")
        try reads(&group, get("back"), "back", from: 1)
        print("PASS MLS", suite)
    }

    private static func reads(_ group: inout MLS, _ packet: B, _ text: String, from: Int) throws {
        // Nothing damaged is accepted, and it does not spoil the genuine message.
        for i in stride(from: 0, to: packet.count, by: max(1, packet.count / 60)) {
            var bad = packet
            bad[i] ^= 1
            Reliability.mustFail { _ = try group.receive(bad, admin: 0) }
            Reliability.mustFail { _ = try group.receive(packet.prefix(i), admin: 0) }
        }
        guard case .message(sender: from, let data) = try group.receive(packet, admin: 0), data.string == text
        else {
            fatalError("Expected: " + text)
        }
        Reliability.mustFail { _ = try group.receive(packet, admin: 0) }
    }

    private static func border(_ suite: Suite) throws {
        let mustFail = Reliability.mustFail
        let local = try LocalPackage(suite, bytes("{\"n\":\"Bob\"}"))
        let again = try LocalPackage(raw: local.raw, secrets: local.secrets)
        try require(again.message == local.message && again.key == local.key && again.secrets == local.secrets)
        try suite.verify(local.key, bytes("text"), again.sign(bytes("text")))
        try suite.verify(local.key, B(), local.sign(B()))
        mustFail { try suite.verify(local.key, bytes("next"), local.sign(bytes("text"))) }
        mustFail { try suite.verify(B(), B(), B()) }
        for size in [0, 1, 3, 4, 100, local.raw.count - 1] {
            mustFail { _ = try LocalPackage(raw: local.raw.prefix(size), secrets: local.secrets) }
            mustFail { _ = try Package(suite, local.message.prefix(size)) }
        }
        for size in [0, 1, 40, local.secrets.count - 1] {
            mustFail { _ = try LocalPackage(raw: local.raw, secrets: local.secrets.prefix(size)) }
        }
        // Data does not always start with index 0.
        let slice = (B([1, 2, 3]) + local.message).dropFirst(3)
        try require(Package(suite, slice).leaf.key == local.key)
        mustFail { _ = try Package(suite == .pq ? .classic : .pq, local.message) }

        var alice = try MLS(LocalPackage(suite, bytes("{\"n\":\"Alice\"}")))
        let start = alice
        let add = try alice.commit(Package(suite, local.message))
        mustFail { _ = try MLS(welcome: add.welcome.dropLast(), local: local) }
        mustFail { _ = try MLS(welcome: B(), local: local) }
        mustFail { _ = try MLS(welcome: add.welcome, local: LocalPackage(suite, bytes("{}"))) }
        var bob = try MLS(welcome: add.welcome, local: local)
        try require(start.epoch == 0 && start.members.count == 1 && alice.members.count == 2)
        try require(bob.index == 1 && bob.epoch == 1 && bob.gid == alice.gid && bob.own.key == local.key)
        try require(bob.members[0]?.identity == bytes("{\"n\":\"Alice\"}"))
        for label in ["ctl", "nostr-tag"] { try require(bob.export(label) == alice.export(label)) }
        mustFail { _ = try bob.export("other") }
        for leaf in [-1, 7, Int.max] {
            mustFail { _ = try alice.commit(remove: [leaf]) }
            mustFail { _ = try bob.open("dm-invite", from: leaf, B(count: 1120), B(count: 40)) }
        }

        // Copies are independent, also after the original has moved on or is gone.
        let one = try alice.application(bytes("one"))
        let two = try alice.application(bytes("two"))
        var copy: MLS? = bob
        try reads(&bob, two, "two", from: 0)
        bob = try MLS(saved: object(json(bob.saved())))
        try reads(&bob, one, "one", from: 0)
        try reads(&copy!, one, "one", from: 0)
        copy = nil
        try reads(&bob, alice.application(B()), "", from: 0)

        // Late messages of the last four epochs, but no commits of anyone except the administrator.
        var fork = bob
        let foreign = try fork.commit().packet
        mustFail { _ = try alice.receive(foreign, admin: 0) }
        var late = [B]()
        for i in 0..<6 {
            late.append(try alice.application(bytes("late \(i)")))
            let own = try bob.application(bytes("own \(i)"))
            let commit = try alice.commit().packet
            if i == 0 {
                guard case .obsolete = try alice.receive(foreign, admin: 0) else { fatalError() }
            }
            let before = bob
            guard case .changed(authenticated: B()) = try bob.receive(commit, admin: 0) else { fatalError() }
            try require(bob.epoch == before.epoch + 1 && alice.epoch == bob.epoch)
            mustFail { _ = try bob.receive(commit, admin: 0) }
            try reads(&alice, own, "own \(i)", from: 1)
        }
        bob = try MLS(saved: object(json(bob.saved())))
        for i in 0..<6 {
            try require(bob.reads(bob.epoch(of: late[i])) == (i > 1))
            if i > 1 { try reads(&bob, late[i], "late \(i)", from: 0) }
        }

        // Keys of missing messages and ended epochs go away when the chat wants it.
        let missing = try alice.application(bytes("missing"))
        let other = try alice.application(bytes("other"))
        let next = try alice.application(bytes("next"))
        try reads(&bob, next, "next", from: 0)
        var names = [String]()
        try bob.forget {
            names.append($0)
            return false
        }
        try require(names.count == 6 && Set(names).count == 6 && bob.reads(bob.epoch - 1))
        try bob.forget { $0 == names[0] || $0.hasPrefix("e") }
        try require(!bob.reads(bob.epoch - 1) && bob.reads(bob.epoch))
        mustFail { _ = try bob.receive(missing, admin: 0) }
        try reads(&bob, other, "other", from: 0)

        // The administrator answers a request for new keys.
        let renewed = try bob.renew()
        try require(renewed.key == bob.own.key && renewed.message != local.message)
        let answer = try alice.commit(Package(suite, renewed.message), remove: [1])
        guard case .removed(readmitted: true) = try bob.receive(answer.packet, admin: 0) else { fatalError() }
        bob = try MLS(welcome: answer.welcome, local: renewed)
        try reads(&bob, alice.application(bytes("back")), "back", from: 0)
        let tablet = try bob.device("Tablet")
        try require(alice.commit(Package(suite, tablet.message)).welcome.count > 0)
        let owner = alice.members[2].map(alice.owner)
        try require(owner == bob.own.key && alice.members[2]?.identityFields.s("dv") == "Tablet")

        let saved = try json(bob.saved())
        for group in ["", "AAAA", try object(saved).s("group").dropLast(8).description] {
            mustFail { _ = try MLS(saved: ["group": group]) }
        }
        print("PASS border with the core", suite)
    }

    /// One group on many threads, with copies that are made and dropped all the time.
    private static func threads() throws {
        let local = try LocalPackage(.pq, bytes("{}"))
        var alice = try MLS(LocalPackage(.pq, bytes("{}")))
        let bob = try MLS(welcome: alice.commit(Package(.pq, local.message)).welcome, local: local)
        let packets = try (0..<8).map { try alice.application(bytes("message \($0)")) }
        let commit = try alice.commit().packet
        DispatchQueue.concurrentPerform(iterations: 64) { i in
            do {
                var copy = bob
                try reads(&copy, packets[i % 8], "message \(i % 8)", from: 0)
                _ = try copy.receive(commit, admin: 0)
                try require(MLS(saved: copy.saved()).epoch == bob.epoch + 1 && bob.epoch == 1)
                try Suite.pq.verify(bob.own.key, packets[0], bob.sign(packets[0]))
            } catch { fatalError(String(describing: error)) }
        }
        print("PASS one group on many threads")
    }

    private static func events() throws {
        let mustFail = Reliability.mustFail
        let tag = randomBytes(16).hex
        let text = "\u{1} \"кавычки\" / \\ 👋"
        let event = try Nostr.sign(445, [["h", tag]], text)
        try require(Nostr.verifiedTag(event) == tag && event.s("content") == text)
        try require(Nostr.sign(445, [["h", tag]], text).s("pubkey") != event.s("pubkey"))
        for (key, value) in [
            ("content", "other"), ("id", ""), ("sig", String(repeating: "0", count: 128)), ("pubkey", tag),
            ("tags", [["h", randomBytes(16).hex]]), ("tags", [[1]]), ("created_at", now / 1000 + 601), ("kind", 1),
            ("content", 5), ("tags", [["h", tag], ["h", tag]]),
        ] as [(String, Any)] {
            mustFail { _ = try Nostr.verifiedTag(event.plus([key: value])) }
            mustFail { _ = try Nostr.verifiedTag(event.filter { $0.key != key }) }
        }
        print("PASS signed events")
    }
}
