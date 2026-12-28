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
    var inactiveTags = Set<String>()
    var torSession: TorSession?
    var torStatus = TorStatus.idle
    var torProgress = TorProgress(percent: 0, failed: false, issue: nil)
    var wakeSession: URLSession?
    var seenCursor = 0
    var seen = Set<String>(), ordered = [String]()
    var pending = [J](), inbox = [J]()
    var store: Store?
    var savedChats = Set<String>(), savedJobs = Set<String>()
    var afterCommit = [() -> Void]()
    var retry = [String: Retry]()
    var inFlight = Set<String>()
    var fileTasks = [String: UUID]()
    var transferTasks = [UUID: Task<Void, Never>]()
    var changedViews = Set<String>()
    var historyRevision = 0
    var searchID = UUID()
    var windowChat = "", windowAnchor = ""
    let windowSize = 80
    var deferredIDs = Set<String>()
    var rejected = Set<String>()
    var receivedBytes = 0
    var received = [J](), blobTimes = [Int]()
    var relaying = false
    var timer: DispatchSourceTimer?
    var uploads = Set<String>()
    var lastWake = [String: Int]()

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
            resetNetwork()
            transport.emit = nil
            transport.canRead = nil
            store = nil
            vault.release()
        }
    }
    func command(_ action: String, _ params: J = [:]) async throws -> String {
        try await withCheckedThrowingContinuation { continuation in
            transport.queue.async { [self] in
                do {
                    try require(!stopped, "Closed")
                    if ["start", "startOver", "unlock"].contains(action) {
                        if action == "startOver" { try vault.discardOld() }
                        if vault.outdated {
                            continuation.resume(returning: "outdated")
                            return
                        }
                        try vault.acquire()
                        if action == "unlock" {
                            try vault.unlock(params.s("text"))
                        } else {
                            russian = params.b("ru")
                            if vault.protected {
                                continuation.resume(returning: "locked")
                                return
                            }
                        }
                        try start()
                        continuation.resume(returning: "ready")
                        return
                    }
                    if action == "language" {
                        russian = params.b("on")
                        changedViews = Set(chats.map(\.id))
                        snapshot()
                        continuation.resume(returning: "")
                        return
                    }
                    try require(ready, "Locked")
                    // Password wrapping is independent of the message DB.
                    if action == "password" {
                        try vault.changePassphrase(old: params.s("old"), new: params.s("text"))
                        snapshot()
                        continuation.resume(returning: "")
                        return
                    }
                    if action == "cancelTransfer" {
                        if let id = fileTasks[params.s("id")] { transferTasks[id]?.cancel() }
                        continuation.resume(returning: "")
                        return
                    }
                    if action == "tor" {
                        guard let enabled = params["on"] as? Bool else { throw EchoError("Missing network mode") }
                        try switchTor(enabled)
                        continuation.resume(returning: "")
                        return
                    }
                    if action == "peek" {
                        try peek(params.s("text"), continuation)
                        return
                    }
                    if action == "search" {
                        search(params.s("text").trimmed, continuation)
                        return
                    }
                    if action == "history" {
                        browse(params)
                        continuation.resume(returning: "")
                        return
                    }
                    var transferNeeded = ["sendFile", "download"].contains(action)
                    if action == "forward", let m = try find(params.s("id")).history.get(params.s("key")) {
                        transferNeeded = !m.j("file").isEmpty
                    }
                    if transferNeeded {
                        try transfer(action, params, continuation)
                        return
                    }
                    let result = try transaction { try execute(action, params) }
                    if action == "profile" || action == "startLink" { wake() }
                    continuation.resume(returning: result)
                } catch { continuation.resume(throwing: error) }
            }
        }
    }
    private func start() throws {
        guard !ready else { return }
        try loadProfile()
        deferredIDs = Set(inbox.map { $0.s("id") })
        transport.canRead = { [weak self] in
            guard let self else { return false }
            return received.count < 128 && receivedBytes < 8 * 1_048_576
        }
        transport.emit = { [weak self] type, i, value in self?.relay(type, i, value) }
        changedViews = Set(chats.map(\.id))
        ready = true
        subscribe()
        snapshot()
        pump()
        drain()
        wake()
        let timer = DispatchSource.makeTimerSource(queue: transport.queue)
        timer.schedule(deadline: .now() + 1, repeating: 1)
        timer.setEventHandler { [weak self] in
            guard let self else { return }
            do { try transaction({ try self.tick() }, saveIf: { $0 }) } catch { report(error) }
            pump()
            drain()
        }
        self.timer = timer
        timer.resume()
    }
    func report(_ e: Error) { event("error", e.localizedDescription) }
    func remember(_ id: String) {
        guard seen.insert(id).inserted else { return }
        ordered.append(id)
        seenCursor += 1
        if ordered.count > 5000 { seen.remove(ordered.removeFirst()) }
    }
    func credential() throws -> B {
        var identity: J = ["n": me.s("name"), "d": newID()]
        if !me.s("avatar").isEmpty { identity["a"] = me.s("avatar") }
        return try json(identity)
    }
    func conversation(_ state: MLS, _ fields: J) throws -> Entry {
        let c = Entry(
            [
                "id": newID(), "kind": "direct", "created": now, "tag": try state.export("nostr-tag").hex,
                "relays": relayURLs, "net": network,
            ].plus(fields))
        c.install(state)
        c.importMessages()
        chats.append(c)
        return c
    }
    func find(_ id: String) throws -> Entry {
        guard let c = chats.first(where: { $0.id == id }) else { throw EchoError("Chat not found") }
        return c
    }
    func commit(_ c: Entry, _ add: Package? = nil, _ remove: [Int] = []) throws -> B {
        try checkNetwork(c)
        guard c.admin, var state = c.group, !c.closed else { throw EchoError("Administrator required") }
        let (packet, welcome) = try state.commit(add, remove: remove)
        try c.validateMembership(state)
        try publish(c.tag, packet.b64)
        c.install(state)
        c.d["rotated"] = now
        return welcome
    }
}
