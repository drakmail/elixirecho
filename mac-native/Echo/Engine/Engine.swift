import Foundation

final class Engine: @unchecked Sendable {
    let vault: Vault
    let transport = Transport()
    let event: (String, String) -> Void
    let strings: J
    var russian = false, ready = false, stopped = false
    var me = J(), prefs = J(), book = [J]()
    var chats = [Entry](), invites = [Entry](), joins = [Entry](), links = [Entry]()
    var peeks = [String: Entry]()
    var connected = Set<Int>(), connecting = Set<Int>(), failures = [Int: Int]()
    var subscriptions = [String]()
    var seen = Set<String>(), ordered = [String]()
    var pending = [J](), outgoing = [J]()
    var received = [J](), blobTimes = [Int]()
    var relaying = false
    var timer: DispatchSourceTimer?
    var uploads = Set<String>()
    var lastWake = [String: Int]()
    let transfers = DispatchQueue(label: "org.elixirecho.transfers", qos: .utility)
    init(root: URL, vault: Vault = Vault(), event: @escaping (String, String) -> Void) {
        self.vault = vault
        self.event = event
        strings = (try? object(B(contentsOf: root.appendingPathComponent("Strings.json")))) ?? [:]
    }
    func tr(_ key: String, _ params: J = [:]) -> String {
        var text = strings.j(russian ? "ru" : "en").s(key, key)
        for (k, v) in params { text = text.replacingOccurrences(of: "{" + k + "}", with: String(describing: v)) }
        return text
    }
    func stop() {
        transport.queue.sync {
            stopped = true
            timer?.cancel()
            transport.stop()
        }
    }
    func command(_ action: String, _ params: J = [:]) async throws -> String {
        try await withCheckedThrowingContinuation { continuation in
            transport.queue.async { [self] in
                do {
                    try require(!stopped, "Closed")
                    if action == "start" || action == "unlock" {
                        if action == "start" {
                            russian = params.b("ru")
                            if vault.protected {
                                continuation.resume(returning: "locked")
                                return
                            }
                        } else {
                            try vault.unlock(params.s("text"))
                        }
                        try start()
                        continuation.resume(returning: "ready")
                        return
                    }
                    if action == "language" {
                        russian = params.b("on")
                        snapshot()
                        continuation.resume(returning: "")
                        return
                    }
                    try require(ready, "Locked")
                    if action == "peek" {
                        try peek(params.s("text"), continuation)
                        return
                    }
                    if ["sendFile", "download"].contains(action) {
                        try transfer(action, params, continuation)
                        return
                    }
                    let result = try execute(action, params)
                    try flush()
                    continuation.resume(returning: result)
                } catch { continuation.resume(throwing: error) }
            }
        }
    }
    private func start() throws {
        guard !ready else { return }
        let saved = try vault.get("swift-v1")
        let state: J
        if saved.isEmpty {
            var imported = J()
            for key in ["me", "prefs", "convs", "invites", "joins", "links", "addressBook", "seen"] {
                let value = try vault.get(key)
                if !value.isEmpty {
                    imported[key] = try JSONSerialization.jsonObject(with: bytes(value), options: .fragmentsAllowed)
                }
            }
            state = imported
        } else {
            state = try object(bytes(saved))
        }
        me = state.j("me")
        prefs = state.j("prefs")
        book = state.rows("addressBook")
        chats = state.rows("convs").map(Entry.init)
        for c in chats { try c.restore() }
        invites = state.rows("invites").map(Entry.init)
        joins = state.rows("joins").map(Entry.init)
        links = state.rows("links").map(Entry.init)
        ordered = state.strings("seen")
        seen = Set(ordered)
        for c in chats {
            for i in c.messages.indices
            where c.messages[i].s("status") == "sending" && !c.messages[i].j("eph").isEmpty {
                c.messages[i]["status"] = "undelivered"
            }
        }
        pending = state.rows("pending").filter {
            $0.j("event").i("kind") != 21445 && $0.i("at") > now - 2_592_000_000
        }
        transport.emit = { [weak self] type, i, value in self?.relay(type, i, value) }
        ready = true
        try flush()
        wake()
        let timer = DispatchSource.makeTimerSource(queue: transport.queue)
        timer.schedule(deadline: .now() + 1, repeating: 1)
        timer.setEventHandler { [weak self] in
            guard let self else { return }
            do { try tick() } catch { report(error) }
        }
        self.timer = timer
        timer.resume()
    }
    func report(_ e: Error) { event("error", e.localizedDescription) }
    func remember(_ id: String) {
        guard seen.insert(id).inserted else { return }
        ordered.append(id)
        if ordered.count > 5000 { seen.remove(ordered.removeFirst()) }
    }
    func flush() throws {
        guard ready && !stopped else { return }
        let state: J = [
            "me": me, "prefs": prefs, "convs": try chats.map { try $0.archive() }, "invites": invites.map(\.d),
            "joins": joins.map(\.d), "links": links.map(\.d), "addressBook": book, "seen": ordered,
            "pending": pending.filter { $0.j("event").i("kind") != 21445 },
        ]
        // A single atomic write includes the outbox and the advanced sender
        // ratchets. No frame can leave this process before the write succeeds.
        try vault.set("swift-v1", value: json(state).string)
        subscribe()
        let batch = outgoing
        outgoing = []
        for item in batch { broadcast(item) }
        snapshot()
    }
    func credential(_ extra: J = [:]) throws -> B {
        var identity: J = ["n": me.s("name"), "d": newID()]
        if !me.s("avatar").isEmpty { identity["a"] = me.s("avatar") }
        return try json(identity.plus(extra))
    }
    func conversation(_ state: MLS, _ fields: J) -> Entry {
        let c = Entry(
            [
                "id": newID(), "kind": "direct", "created": now, "tag": state.export("nostr-tag", 16).hex,
                "relays": Self.relays,
            ].plus(fields))
        c.install(state)
        chats.append(c)
        return c
    }
    func find(_ id: String) throws -> Entry {
        guard let c = chats.first(where: { $0.id == id }) else { throw EchoError("Chat not found") }
        return c
    }
    func commit(_ c: Entry, _ add: [Package], _ remove: [Int] = []) throws -> B {
        guard c.admin, var state = c.group, !c.closed else { throw EchoError("Administrator required") }
        let (packet, welcome) = try state.commit(add, remove: remove)
        try publish(c.tag, packet.b64)
        c.install(state)
        c.d["rotated"] = now
        return welcome
    }
}
