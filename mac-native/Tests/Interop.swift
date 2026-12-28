import CryptoKit
import Foundation

/// The Mac against the web client and the Linux code without relays. The test carries the signed
/// events itself, so it can lose, repeat and delay them.
protocol Participant: AnyObject {
    func take() throws -> [J]
    func receive(_ event: J) throws
    var texts: [String] { get throws }
}

final class Offline: Participant {
    private let directory: URL
    private(set) var engine: Engine
    init(_ directory: URL, _ name: String = "") throws {
        self.directory = directory
        engine = try Reliability.engine(directory)
        if !name.isEmpty { try run("profile", ["text": name]) }
    }
    var chat: Entry { engine.chats.last! }
    var texts: [String] {
        get throws {
            try chat.history.order.compactMap { try chat.history.get($0) }.filter { $0.s("kind").isEmpty }
                .map { $0.s("text") }
        }
    }
    func on<T>(_ body: (Engine) throws -> T) throws -> T {
        try engine.transport.queue.sync { try engine.transaction { try body(engine) } }
    }
    @discardableResult func run(_ action: String, _ params: J = [:]) throws -> String {
        try on { try $0.execute(action, params) }
    }
    func say(_ text: String) throws { try run("send", ["id": chat.id, "text": text]) }
    /// Moves the chat into the past, then does what the timer of the app does.
    func pass(_ time: Int) throws {
        _ = try on { engine in
            for c in engine.chats {
                c.d["rotated"] = c.d.i("rotated", c.d.i("created")) - time
                c.d["future"] = c.d.rows("future").map { $0.plus(["at": $0.i("at") - time]) }
            }
            return try engine.tick()
        }
    }
    func restart() throws {
        engine.stop()
        engine = try Reliability.engine(directory)
    }
    func peek(_ link: String) throws {
        let inv = try InvitationURL.parse(link)
        try on {
            $0.peeks[inv.bin("s").tag("hello")] = Entry([
                "net": $0.network, "secret": inv.s("s").un64.b64, "invite": inv, "fpr": inv.s("f"), "created": now,
            ])
        }
    }
    func take() -> [J] {
        engine.transport.queue.sync {
            let events = engine.pending.map { $0.j("event") }
            for e in events { engine.acknowledge(e.s("id"), true, 0) }
            return events
        }
    }
    func receive(_ event: J) throws {
        let frame = try json(["EVENT", "test", event] as [Any]).string
        engine.transport.queue.sync {
            engine.relay("message", 0, frame)
            engine.drain()
        }
    }
}

/// Another client in its own process. It answers each line of JSON with one line.
class OtherClient: Participant {
    private let process = Process(), input = Pipe(), output = Pipe()
    private var buffer = Data(), events = [J]()
    fileprivate(set) var last = J()
    init(_ command: [String]) throws {
        process.executableURL = URL(filePath: "/usr/bin/env")
        process.arguments = command
        process.standardInput = input
        process.standardOutput = output
        try process.run()
    }
    func close() {
        try? input.fileHandleForWriting.close()
        process.waitUntilExit()
        precondition(process.terminationStatus == 0)
    }
    @discardableResult func ask(_ request: J) throws -> J {
        try input.fileHandleForWriting.write(contentsOf: json(request) + bytes("\n"))
        while buffer.firstIndex(of: 10) == nil {
            let part = output.fileHandleForReading.availableData
            try require(!part.isEmpty, "The other client has stopped")
            buffer += part
        }
        let end = buffer.firstIndex(of: 10)!
        last = try object(B(buffer[..<end]))
        buffer = Data(buffer[(end + 1)...])
        if last["error"] != nil { throw EchoError("The other client refuses \(request.keys)") }
        events += last.rows("events")
        return last
    }
    func take() throws -> [J] {
        defer { events = [] }
        return events
    }
    func receive(_ event: J) throws {}
    var texts: [String] { get throws { [] } }
    func invite(_ suite: Suite) throws -> String { "" }
    func accept(_ link: String, _ mac: Offline) throws {}
    func group(_ suite: Suite) throws -> String { "" }
    func say(_ text: String) throws {}
    /// New keys, by a commit of the one who leads the chat or by a request to that one. The commit of
    /// the web client also answers the requests that it has collected.
    func rotate(leads: Bool) throws {}
    /// Hands all chats to a new device. Returns the code to compare and the files for it.
    func share(_ offer: String) throws -> (String, [String]) { ("", []) }
}

final class Web: OtherClient {
    init() throws {
        try super.init([
            "deno", "run", "--no-prompt", "--config=../bots/deno.json", "../shared-native/web/peer.js", "clear",
        ])
    }
    override func take() throws -> [J] {
        // The web client takes some requests only after a moment.
        try ask(["waitPress": true])
        try ask([:])
        return try super.take()
    }
    override func receive(_ event: J) throws { try ask(["events": [event]]) }
    override var texts: [String] { last.strings("texts") }
    override func invite(_ suite: Suite) throws -> String {
        try link(ask(["create": true, "pq": suite == .pq]))
    }
    override func accept(_ link: String, _ mac: Offline) throws {
        let fragment = String(link.split(separator: "#")[1].dropFirst(2))
        try ask(["invite": fragment])
        for e in mac.take() { try receive(e) }
        try ask(["accept": fragment])
    }
    override func group(_ suite: Suite) throws -> String {
        try link(ask(["group": true, "pq": suite == .pq, "groupLink": true]))
    }
    override func say(_ text: String) throws { try ask(["say": text]) }
    override func rotate(leads: Bool) throws { try ask([leads ? "rotate" : "renew": true]) }
    override func share(_ offer: String) throws -> (String, [String]) {
        let reply = try ask(["oldLink": offer])
        return (reply.s("linkCode"), reply.j("blobs").values.compactMap { $0 as? String })
    }
    private func link(_ reply: J) -> String { InvitationURL.base + "i=" + reply.s("fragment") }
}

final class Linux: OtherClient {
    static let path = "../android-native/build/android-host/peer"
    private var days = 0
    init() throws { try super.init([Self.path]) }
    override func receive(_ event: J) throws { try ask(["op": "receive", "event": event]) }
    override var texts: [String] { last.rows("history").filter { $0.s("type").isEmpty }.map { $0.s("text") } }
    override func invite(_ suite: Suite) throws -> String {
        try ask(["op": "invite", "text": "Hola!", "pq": suite == .pq]).s("link")
    }
    override func accept(_ link: String, _ mac: Offline) throws {
        try ask(["op": "inspect", "link": link])
        for e in mac.take() { try receive(e) }
        try ask(["op": "accept"])
    }
    override func group(_ suite: Suite) throws -> String {
        let choice: J = ["key": "pqGroup", "value": suite == .pq]
        try ask(["op": "perform", "action": "pref", "input": choice])
        try ask(["op": "group"])
        return try ask(["op": "perform", "action": "groupLink"]).s("result")
    }
    override func say(_ text: String) throws { try ask(["op": "send", "text": text]) }
    override func rotate(leads: Bool) throws {
        days += 1
        try ask(["op": "maintain", "after": days * 25 * 3_600_000])
    }
    override func share(_ offer: String) throws -> (String, [String]) {
        let code = try ask(["op": "link", "link": InvitationURL.base + "l=" + offer]).s("code")
        return (code, [try ask(["op": "confirm"]).s("cipher")])
    }
}

enum Interop {
    /// Carries events until nobody has anything to say.
    static func settle(_ all: Participant...) throws { try settle(all) }
    static func settle(_ all: [Participant]) throws {
        while true {
            let sent = try all.map { try $0.take() }
            if sent.allSatisfy(\.isEmpty) { return }
            for (i, events) in sent.enumerated() {
                for (j, one) in all.enumerated() where i != j { for e in events { try one.receive(e) } }
            }
        }
    }
    private static func expect(_ ok: Bool, _ line: Int = #line) throws { try require(ok, "Interop, line \(line)") }
    private static func hears(_ one: Participant, _ text: String, _ line: Int = #line) throws {
        try expect(one.texts.last == text, line)
    }
    private static func talk(_ mac: Offline, _ other: OtherClient, _ rest: Offline..., line: Int = #line) throws {
        let all: [Participant] = [mac, other] + rest
        let (a, b) = ("From the Mac \(newID())", "Обратно 👋 \(newID())")
        try mac.say(a)
        try settle(all)
        try hears(other, a, line)
        for one in rest { try hears(one, a, line) }
        try other.say(b)
        try settle(all)
        try hears(mac, b, line)
        for one in rest { try hears(one, b, line) }
    }

    static func direct(_ dir: URL, _ other: OtherClient, _ link: (OtherClient, Offline) throws -> Void) throws {
        let mac = try Offline(dir, "Mac")
        defer { mac.engine.stop() }
        try link(other, mac)
        try settle(mac, other)
        try talk(mac, other)
        // Keys change on both sides, also when the one who asks does not lead the chat.
        for _ in 0..<2 {
            let epoch = mac.chat.group!.epoch
            try mac.pass(25 * 3_600_000)
            try settle(mac, other)
            try other.rotate(leads: !mac.chat.admin)
            try settle(mac, other)
            try expect(mac.chat.group!.epoch > epoch && mac.chat.d.rows("rekeys").isEmpty)
            try talk(mac, other)
        }
        // Lost, late and repeated messages, across a restart.
        for i in 0..<5 { try other.say("Late \(i)") }
        let late = try other.take()
        try mac.receive(late[4])
        try mac.restart()
        for i in [1, 0, 3, 1, 4] { try mac.receive(late[i]) }
        try expect(Set(mac.texts.suffix(4)) == ["Late 0", "Late 1", "Late 3", "Late 4"])
        try settle(mac, other)
        for i in 0..<4 { try mac.say("Later \(i)") }
        let mine = mac.take()
        for i in [3, 0, 2] { try other.receive(mine[i]) }
        try expect(Set(other.texts.suffix(3)) == ["Later 0", "Later 2", "Later 3"])
        try talk(mac, other)
    }

    /// The other client leads the group.
    static func member(_ dir: URL, _ other: OtherClient, _ suite: Suite) throws {
        let mac = try Offline(dir.appendingPathComponent("a"), "Mac")
        let second = try Offline(dir.appendingPathComponent("b"), "Second")
        defer {
            mac.engine.stop()
            second.engine.stop()
        }
        let link = try other.group(suite)
        for one in [mac, second] {
            try one.run("accept", ["text": link])
            try settle(mac, second, other)
        }
        try expect(mac.chat.group!.suite == suite && mac.chat.members.count == 3)
        try talk(mac, other, second)
        try other.rotate(leads: true)
        try settle(mac, second, other)
        try talk(mac, other, second)
        // Both miss a commit. The Mac asks to be let in again and gets the chat back.
        let epoch = mac.chat.group!.epoch
        try other.rotate(leads: true)
        _ = try other.take()
        try other.say("Too early")
        try settle(mac, second, other)
        try expect(mac.chat.group!.epoch == epoch && mac.chat.d.rows("future").count == 1)
        for one in [mac, second] {
            try one.pass(130_000)
            try settle(mac, second, other)
            try other.rotate(leads: true)
            try settle(mac, second, other)
            try expect(one.chat.group!.epoch > epoch && !one.chat.closed)
        }
        try talk(mac, other, second)
        try talk(second, other, mac)
        guard let linux = other as? Linux else { return }
        try linux.ask(["op": "remove"])
        try settle(mac, second, linux)
        let out = mac.chat.closed ? mac : second
        try expect(mac.chat.closed != second.chat.closed)
        try linux.say("Without you")
        try settle(mac, second, linux)
        try expect(!out.texts.contains("Without you"))
    }

    /// The Mac leads the group.
    static func admin(_ dir: URL, _ other: OtherClient) throws {
        let mac = try Offline(dir.appendingPathComponent("a"), "Mac")
        let second = try Offline(dir.appendingPathComponent("b"), "Second")
        defer {
            mac.engine.stop()
            second.engine.stop()
        }
        let id = try mac.run("group", ["text": "Friends"])
        // Removed people can come back. In the web client they have to delete the old chat first.
        for round in 0..<(other is Web ? 1 : 2) {
            let link = try mac.run("groupLink", ["id": id, "on": true])
            _ = mac.take()
            if round == 0 {
                try second.run("accept", ["text": link])
                try settle(mac, second)
            }
            try mac.on { try $0.publishHello($0.invites.last!) }
            try other.accept(link, mac)
            try settle(mac, second, other)
            try talk(mac, other, second)
            try mac.pass(25 * 3_600_000)
            try settle(mac, second, other)
            try talk(second, other, mac)
            let person = mac.chat.members.first { !["Mac", "Second"].contains($0.s("name")) }!.s("person")
            try mac.run("remove", ["id": id, "key": person])
            try settle(mac, second, other)
            try mac.say("Without you")
            try settle(mac, second, other)
            try hears(second, "Without you")
            try expect(!other.texts.contains("Without you") && mac.chat.members.count == 2)
        }
    }

    private static let files = URL(string: "http://127.0.0.1:17778/")!
    private static func wait(_ line: Int = #line, _ test: () throws -> Bool) throws {
        for _ in 0..<500 where try !test() { usleep(20000) }
        try expect(test(), line)
    }

    /// The other client gives its chats to a new Mac.
    static func newMac(_ dir: URL, _ other: OtherClient, _ suite: Suite) throws {
        let friend = try Offline(dir.appendingPathComponent("a"), "Friend")
        let mac = try Offline(dir.appendingPathComponent("b"))
        defer {
            friend.engine.stop()
            mac.engine.stop()
        }
        try friend.run("accept", ["text": other.invite(suite)])
        try settle(friend, other)
        try talk(friend, other)
        let id = try mac.run("startLink", ["text": "Laptop"])
        let (code, archives) = try other.share(mac.engine.links[0].d.s("offer"))
        for data in archives {
            var request = URLRequest(url: files.appendingPathComponent("upload"))
            request.httpMethod = "PUT"
            let done = DispatchSemaphore(value: 0)
            URLSession.shared.uploadTask(with: request, from: data.un64) { _, _, _ in done.signal() }.resume()
            done.wait()
        }
        try settle(friend, mac, other)
        try expect(!code.isEmpty && mac.engine.links[0].d.s("code") == code && mac.engine.chats.isEmpty)
        try mac.run("confirmLink", ["id": id])
        mac.engine.transport.queue.sync { mac.engine.drain() }
        try wait { mac.engine.transport.queue.sync { !mac.engine.chats.isEmpty } }
        try expect(mac.texts == other.texts)
        try talk(mac, other, friend)
        try talk(friend, other, mac)
    }

    /// The Mac gives its chats to a new web client.
    static func newWeb(_ dir: URL, _ web: Web) throws {
        let friend = try Offline(dir.appendingPathComponent("a"), "Friend")
        let mac = try Offline(dir.appendingPathComponent("b"), "Mac")
        defer {
            friend.engine.stop()
            mac.engine.stop()
        }
        try friend.run("accept", ["text": mac.run("groupLink", ["id": mac.run("group", ["text": "Friends"])])])
        try settle(friend, mac)
        try mac.say("Old message")
        try settle(friend, mac)
        try mac.run("accept", ["text": "#l=" + web.ask(["newLink": true]).s("offer")])
        let link = mac.engine.links[0]
        try wait { mac.engine.transport.queue.sync { !link.d.strings("shared").isEmpty } }
        // The file server of this client is its own memory.
        var blobs = J()
        let events = mac.take()
        for e in events {
            guard let body = try? link.d.bin("key").decode("link", object(bytes(e.s("content"))).s("b")),
                body.s("t") == "share"
            else { continue }
            let name = body.j("a").s("x")
            blobs[name] = try B(contentsOf: files.appendingPathComponent(name)).b64
        }
        for e in events {
            try friend.receive(e)
            try web.receive(e)
        }
        try expect(web.last.s("linkCode") == link.d.s("code") && !blobs.isEmpty)
        try web.ask(["blobs": blobs, "confirm": true])
        try settle(friend, mac, web)
        try expect(web.texts.last == "Old message")
        try talk(mac, web, friend)
        try talk(friend, web, mac)
    }

    static func check() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        func run(_ name: String, _ start: () throws -> OtherClient) throws {
            var number = 0
            func with(_ body: (URL, OtherClient) throws -> Void) throws {
                let other = try start()
                number += 1
                try body(root.appendingPathComponent("\(name)\(number)"), other)
                other.close()
            }
            for suite in [Suite.pq, .classic] {
                for preview in [true, false] {
                    try with {
                        try direct($0, $1) { other, mac in
                            let link = try other.invite(suite)
                            if preview {
                                try mac.peek(link)
                                for e in try other.take() { try mac.receive(e) }
                            }
                            try mac.run("accept", ["text": link])
                            try settle(mac, other)
                            try expect(mac.chat.group!.suite == suite && mac.chat.admin == preview)
                        }
                    }
                }
                try with { try member($0, $1, suite) }
                try with { try newMac($0, $1, suite) }
            }
            try with {
                try direct($0, $1) { other, mac in
                    try mac.run("invite", ["name": "Friend", "text": "Hi"])
                    try other.accept(InvitationURL.link(mac.engine.invites[0].inv), mac)
                }
            }
            try with { try admin($0, $1) }
            try with { if let web = $1 as? Web { try newWeb($0, web) } }
            print("PASS: chats, groups, new keys, lost and late messages, new devices with \(name)")
        }
        try run("the web client", Web.init)
        // Built by android-native/tools/host for the tests of Android.
        if FileManager.default.isExecutableFile(atPath: Linux.path) {
            try run("the Linux client", Linux.init)
        } else {
            print("SKIPPED: the Linux client is not built, see android-native/tools/host")
        }
    }
}
