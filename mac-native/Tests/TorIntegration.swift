import CryptoKit
import Foundation

/// Only run explicitly. Uses public relays and file storage with disposable identities.
@main struct TorIntegration {
    static func main() async {
        do { try await check() } catch {
            print("FAIL", error)
            exit(1)
        }
    }
    static func check() async throws {
        let fm = FileManager.default
        let root = fm.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? fm.removeItem(at: root) }
        let a = Peer(directory: root.appendingPathComponent("a"), key: SymmetricKey(size: .bits256))
        let b = Peer(directory: root.appendingPathComponent("b"), key: SymmetricKey(size: .bits256))
        defer {
            a.engine.stop()
            b.engine.stop()
        }
        for peer in [a, b] {
            _ = try await peer.engine.command("start")
            _ = try await peer.engine.command("tor", ["on": true])
            try require(peer.state.tor && !peer.state.online)
            _ = try await peer.engine.command("profile", ["text": "Test " + newID()])
        }
        for peer in [a, b] {
            try await peer.wait("Tor ready", seconds: 240) { $0.tor && $0.torStatus == .ready && $0.online }
            print("PASS Tor bootstrap and relay")
        }
        let send = a.engine.command
        let receive = b.engine.command
        let pending = try await send("invite", ["name": "Test"])
        let link = a.state.chat(pending)!.link!
        _ = try await receive("peek", ["text": link])
        let other = try await receive("accept", ["text": link, "reply": "Hello"])
        try await a.wait("join", seconds: 120) { $0.chat(pending)?.last?.text == "Hello" }
        let chat = a.state.chat(pending)!
        try require(chat.net == "tor")
        let text = newID()
        _ = try await send("send", ["id": chat.id, "text": text])
        try await b.wait("message", seconds: 120) { $0.chat(other)?.last?.text == text }
        print("PASS Tor invitation, join and two-way messages")
        for peer in [a, b] {
            print("Connected relays", peer.state.relays.filter { $0.state == "open" }.map(\.url))
        }
        let data = randomBytes(256)
        _ = try await receive(
            "sendFile", ["id": b.state.chat(other)!.id, "bytes": data.b64, "file": ["name": "test.bin"]])
        try await a.wait("file", seconds: 120) { $0.chat(pending)?.last?.file?.name == "test.bin" }
        let read = try await send("download", ["id": chat.id, "key": a.state.chat(pending)!.last!.key])
        try require(read == data.b64)
        print("PASS Tor encrypted file round trip")
    }
}
