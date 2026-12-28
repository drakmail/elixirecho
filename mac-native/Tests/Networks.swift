import CryptoKit
import Foundation

extension Reliability {
    /// The regular test build simulates Tor bootstrap failure. Direct mode
    /// still uses the loopback relay and Blossom, so any fallback is observable.
    static func networks(_ root: URL) async throws {
        let peer = Peer(directory: root, key: key)
        let engine = peer.engine!
        let command = engine.command
        _ = try await command("start", [:])
        engine.transport.queue.sync { engine.timer?.cancel() }
        precondition(engine.transport.queue.sync { engine.connecting.isEmpty && engine.connected.isEmpty })
        let inv: J = ["v": 2, "s": randomBytes(16).url64, "f": randomBytes(16).url64, "n": "Test"]
        func link(_ hosts: [String], _ mask: UInt8) throws -> String {
            let url = InvitationURL.link(inv.plus(["r": hosts]))
            let bytes = String(url.dropFirst(InvitationURL.base.count + 2)).un64
            try require(bytes[33] == mask)
            try require(Set(try InvitationURL.parse(url).strings("r")) == Set(hosts))
            return url
        }
        // One bit for each relay, in the order of the list for all clients.
        let list = try String(contentsOfFile: "../shared-native/relays.txt", encoding: .utf8)
        let relays = list.split(separator: "\n").filter { !$0.hasPrefix("#") }
        try require(InvitationURL.known == relays.map(String.init))
        let onion = try link(Engine.onions, 0x18)
        _ = try link(Engine.hosts, 0xe7)
        _ = try link(Engine.hosts + Engine.onions, 0xff)
        try require(J().echoNetwork == "clear")
        let old: J = ["relays": Engine.onions]
        try require(old.echoNetwork == "tor")
        func blocked(_ action: String, _ params: J) async {
            do {
                _ = try await command(action, params)
                fatalError("Unexpected cross-network operation: " + action)
            } catch {}
        }
        await blocked("peek", ["text": onion])
        _ = try await command("tor", ["on": true])
        _ = try await command("profile", ["text": "Test"])
        try require(peer.state.tor && peer.state.torStatus == .failed && !peer.state.online)
        // TorKit refuses this folder before it uses the network.
        engine.transport.queue.sync { engine.follow(folder: "relative") }
        try await peer.wait("reason of the failure") { $0.torStatus == .failed && $0.torReason == .storage }
        try require(engine.transport.queue.sync { engine.torSession == nil && engine.routeForNetwork == nil })
        let tor = try await command("group", ["text": "Private"])
        _ = try await command("send", ["id": tor, "text": "Queued"])
        _ = try await command("invite", ["name": "Pending"])
        _ = try await command("accept", ["text": onion])
        _ = try await command("startLink", ["text": "Test"])
        let torLink = peer.state.links.first!.link!
        await blocked("sendFile", ["id": tor, "file": ["name": "test"], "bytes": bytes("test").b64])
        let (tags, event, count) = try engine.transport.queue.sync {
            try require(engine.routeForNetwork == nil)
            let c = try engine.find(tor)
            let id = engine.pending.first!.j("event").s("id")
            try engine.transaction {
                c.d["rejoin"] = ["wt": newID()]
                c.d["scheduled"] = [["at": now - 1, "id": newID(), "text": "Later"] as J]
                try engine.publish(c.tag, String(repeating: "x", count: 100001))
                engine.inbox.append([
                    "token": newID(), "id": newID(), "net": "tor", "tag": c.tag, "content": "~blob {}",
                ])
            }
            try require(engine.inFlight.isEmpty && engine.pending.allSatisfy { $0.s("net") == "tor" })
            return (Set(engine.subscriptions), id, engine.pending.count)
        }
        try require(tags.count >= 8 && tags.contains(inv.bin("s").tag("hello")))
        _ = try await command("tor", ["on": false])
        try await peer.wait("direct relay") { $0.online }
        let direct = try await command("group", ["text": "Public"])
        _ = try await command("profile", ["text": "Changed"])
        try require(peer.state.active.map(\.id) == [direct] && peer.state.links.isEmpty)
        await blocked("send", ["id": tor, "text": "Wrong route"])
        await blocked("sendNow", ["id": tor, "key": ""])
        await blocked("accept", ["text": torLink])
        await blocked("accept", ["text": try link(Engine.hosts + Engine.onions, 0xff)])
        try engine.transport.queue.sync {
            engine.acknowledge(event, true, 0)
            engine.pump()
            engine.drain()
            _ = try engine.transaction { try engine.tick() }
            try require(tags.isDisjoint(with: engine.subscriptions))
            try require(try engine.find(tor).d.rows("scheduled").count == 1)
            try require(engine.pending.filter { $0.s("net") == "tor" }.count == count)
            try require(engine.inFlight.isEmpty && engine.inbox.count == 1)
            try require(!engine.activeJob(["net": "clear", "tag": tags.first!]))
            try require(!engine.activeJob(["event": ["tags": [["h", tags.first!]]]]))
            try require(!engine.activeJob(["net": "unknown"]))
            engine.store!.failCommit = true
        }
        await blocked("tor", ["on": true])
        engine.transport.queue.sync {
            precondition(!engine.tor && !engine.connected.isEmpty)
            engine.store!.failCommit = false
        }
        _ = try await command("tor", ["on": true])
        await blocked("send", ["id": direct, "text": "Wrong route"])
        engine.stop()
        let restored = Peer(directory: root, key: key)
        defer { restored.engine.stop() }
        _ = try await restored.engine.command("start")
        try require(restored.state.tor && !restored.state.online && restored.state.active.map(\.id) == [tor])
        try restored.engine.transport.queue.sync {
            let e = restored.engine!
            try require(e.routeForNetwork == nil && e.connecting.isEmpty && e.inFlight.isEmpty)
            try require(tags.isSubset(of: e.subscriptions))
            try require(e.pending.contains { $0.j("event").s("id") == event && e.activeJob($0) })
            try require(!e.subscriptions.contains(try e.find(direct).tag))
        }
        print("PASS: network separation, invite masks, paused deliveries, failed bootstrap, its reason and restart")
    }
}
