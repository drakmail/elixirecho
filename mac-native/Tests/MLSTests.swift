import Foundation

@main struct Check {
    static func main() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        func get(_ name: String) throws -> B { try B(contentsOf: dir.appendingPathComponent(name)) }
        func put(_ name: String, _ data: B) throws { try data.write(to: dir.appendingPathComponent(name)) }
        for suite in [Suite.pq, .classic] {
            func peer(_ step: String) throws {
                let p = Process()
                p.executableURL = URL(filePath: "/usr/bin/env")
                p.arguments = [
                    "deno", "run", "--config=.reference/elixirecho/bots/deno.json", "--allow-read=" + dir.path,
                    "--allow-write=" + dir.path, "Tests/MLS.js", dir.path, suite == .pq ? "pq" : "classic", step,
                ]
                try p.run()
                p.waitUntilExit()
                try require(p.terminationStatus == 0, "Web MLS failed")
            }
            try peer("start")
            let a = try LocalPackage(suite, bytes("{}"))
            let b = try Package(Wire(get("web")))
            let c = try LocalPackage(suite, bytes("{\"n\":\"C\"}"))
            var group = MLS(a)
            let (_, welcome) = try group.commit([b])
            try put("welcome", welcome)
            try put("message", group.application(bytes("message")))
            let (add, w) = try group.commit([c.packet])
            try put("add", add)
            var third = try MLS(welcome: w, local: c, expected: group.own.key)
            let (rotate, _) = try group.commit([])
            try put("rotate", rotate)
            _ = try third.receive(rotate, admin: 0)
            let (remove, _) = try group.commit([], remove: [2])
            try put("remove", remove)
            guard case .removed = try third.receive(remove, admin: 0) else { fatalError() }
            try put("last", group.application(bytes("last")))
            try peer("finish")
            let back = try get("back")
            var migrated = try MLS(legacy: get("legacy"))
            let forward = try group.application(bytes("after migration"))
            guard case .message(_, _, let restored) = try migrated.receive(forward, admin: 0),
                restored.string == "after migration"
            else { fatalError() }
            var bad = back
            bad[bad.count - 1] ^= 1
            precondition((try? group.receive(bad, admin: 0)) == nil)
            guard case .message(_, _, let data) = try group.receive(back, admin: 0), data.string == "back" else {
                fatalError()
            }
            precondition((try? group.receive(back, admin: 0)) == nil)
            print("PASS MLS", suite)
        }
    }
}
