import EchoCore
import Foundation

// Keys, groups and signed events of the shared core, see shared-native/core. This file only
// converts types. The rules of the protocol belong to the core.

extension Data {
    /// Wiped by the core when the last copy is gone.
    fileprivate init(_ bytes: EchoBytes) {
        guard let data = bytes.data else {
            self.init()
            return
        }
        self.init(bytesNoCopy: data, count: bytes.size, deallocator: .custom { echo_free($0, $1) })
    }
}

/// Lends the data to the core for one call.
private func lend<T>(_ items: [B], _ views: [EchoView] = [], call: ([EchoView]) throws -> T) rethrows -> T {
    guard let first = items.first else { return try call(views) }
    return try first.withUnsafeBytes {
        let view = EchoView(data: $0.bindMemory(to: UInt8.self).baseAddress, size: $0.count)
        return try lend(Array(items.dropFirst()), views + [view], call: call)
    }
}
private func result(_ items: B..., call: ([EchoView], UnsafeMutablePointer<EchoBytes>) -> Bool) throws -> B {
    var bytes = EchoBytes()
    try require(lend(items) { call($0, &bytes) })
    return B(bytes)
}

enum Suite: UInt16 {
    case classic = 0xf013
    case pq = 0xf017
    func verify(_ key: B, _ data: B, _ sig: B) throws {
        try require(lend([key, data, sig]) { echo_verify(rawValue, $0[0], $0[1], $0[2]) }, "Invalid signature")
    }
}

struct Leaf {
    let key: B, identity: B
}

/// A key package of someone else.
struct Package {
    let message: B, leaf: Leaf
    init(_ suite: Suite, _ message: B) throws {
        var key = EchoBytes()
        var identity = EchoBytes()
        try require(lend([message]) { echo_inspect(suite.rawValue, $0[0], &key, &identity) })
        self.message = message
        leaf = Leaf(key: B(key), identity: B(identity))
    }
}

/// A key package of this device with its private keys.
struct LocalPackage {
    let suite: Suite, message: B, secrets: B, key: B
    // Devices exchange the package without the header of an MLS message.
    private static let header = B([0, 1, 0, 5])
    var raw: B { B(message.dropFirst(4)) }

    init(_ suite: Suite, _ identity: B) throws {
        try self.init(suite) { out in lend([identity]) { echo_identity_new(suite.rawValue, $0[0], out) } }
    }
    init(raw: B, secrets: B) throws {
        guard let suite = Suite(rawValue: raw.prefix(4).suffix(2).reduce(0) { $0 << 8 | UInt16($1) }) else {
            throw EchoError("Unknown MLS suite")
        }
        try self.init(suite) { out in
            lend([Self.header + raw, secrets]) { echo_identity_load(suite.rawValue, $0[0], $0[1], out) }
        }
    }
    fileprivate init(_ suite: Suite, _ make: (UnsafeMutablePointer<EchoIdentity>) -> Bool) throws {
        var identity = EchoIdentity()
        try require(make(&identity))
        self.suite = suite
        message = B(identity.package)
        secrets = B(identity.secrets)
        key = B(identity.key)
    }
    func sign(_ data: B) throws -> B {
        try result(message, secrets, data) { echo_identity_sign(suite.rawValue, $0[0], $0[1], $0[2], $1) }
    }
}

struct MLS {
    /// A state of the group in the core. It never changes, so copies of MLS can share it.
    private final class State {
        let group: OpaquePointer
        init(_ group: OpaquePointer?) throws {
            guard let group else { throw EchoError("Invalid protocol data") }
            self.group = group
        }
        deinit { echo_group_free(group) }
    }
    private struct Past {
        let epoch: Int
        var reader: B
    }
    enum Received {
        case message(sender: Int, B)
        case changed(authenticated: B)
        case removed(readmitted: Bool)
        case obsolete
    }

    private var state: State
    /// Late messages of the last epochs can still be read.
    private var past = [Past]()
    let suite: Suite, gid: B, index: Int
    private(set) var epoch = 0
    private(set) var members = [Int: Leaf]()
    var own: Leaf { members[index]! }

    init(_ local: LocalPackage) throws {
        try self.init(lend([local.message, local.secrets]) { echo_group_new(local.suite.rawValue, $0[0], $0[1]) })
    }
    init(welcome: B, local: LocalPackage) throws {
        try self.init(
            lend([local.message, local.secrets, welcome]) {
                echo_group_join(local.suite.rawValue, $0[0], $0[1], $0[2])
            })
    }
    init(saved: J) throws {
        try self.init(lend([saved.bin("group")]) { echo_group_restore($0[0]) })
        past = saved.rows("past").map { Past(epoch: $0.i("epoch"), reader: $0.bin("reader")) }
    }
    private init(_ group: OpaquePointer?) throws {
        let state = try State(group)
        guard let suite = Suite(rawValue: echo_group_suite(state.group)) else {
            throw EchoError("Unknown MLS suite")
        }
        self.state = state
        self.suite = suite
        gid = try result { echo_group_id(state.group, $1) }
        index = Int(echo_group_index(state.group))
        try install(state)
    }
    func saved() throws -> J {
        [
            "group": try result { echo_group_snapshot(state.group, $1) }.b64,
            "past": past.map { ["epoch": $0.epoch, "reader": $0.reader.b64] as J },
        ]
    }

    private mutating func install(_ next: State) throws {
        guard let epoch = Int(exactly: echo_group_epoch(next.group)) else { throw EchoError("Invalid MLS epoch") }
        var members = [Int: Leaf]()
        try require(
            withUnsafeMutablePointer(to: &members) {
                echo_group_members(next.group, $0) { members, index, key, identity in
                    members.assumingMemoryBound(to: [Int: Leaf].self).pointee[Int(index)] = Leaf(
                        key: B(UnsafeBufferPointer(start: key.data, count: key.size)),
                        identity: B(UnsafeBufferPointer(start: identity.data, count: identity.size)))
                }
            })
        self.epoch = epoch
        self.members = members
        state = next
    }
    private mutating func advance(_ next: State, _ reader: B) throws {
        let ended = Past(epoch: epoch, reader: reader)
        try install(next)
        past = Array(([ended] + past).prefix(4))
    }

    func export(_ label: String) throws -> B {
        try result(bytes("oc/v1/" + label)) { echo_group_export(state.group, $0[0], $1) }
    }
    func sign(_ data: B) throws -> B { try result(data) { echo_group_sign(state.group, $0[0], $1) } }
    /// Opens a text that another member has sealed for this device only.
    func open(_ label: String, from sender: Int, _ key: B, _ ciphertext: B) throws -> B {
        guard let sender = UInt32(exactly: sender) else { throw EchoError("Unknown member") }
        return try result(bytes(label), key, ciphertext) {
            echo_group_open(state.group, sender, $0[0], $0[1], $0[2], $1)
        }
    }
    /// New keys for this member.
    func renew() throws -> LocalPackage { try LocalPackage(suite) { echo_group_renew(state.group, $0) } }
    /// Keys for another device of this person.
    func device(_ name: String) throws -> LocalPackage {
        try LocalPackage(suite) { out in lend([bytes(name)]) { echo_group_device(state.group, $0[0], out) } }
    }

    mutating func application(_ data: B) throws -> B {
        var next: State?
        let packet = try result(data) {
            next = try? State(echo_group_protect(state.group, $0[0], $1))
            return next != nil
        }
        state = next!
        return packet
    }
    mutating func commit(_ add: Package? = nil, remove: [Int] = []) throws -> (packet: B, welcome: B) {
        let leaves = try remove.map {
            guard let leaf = UInt32(exactly: $0) else { throw EchoError("Unknown member") }
            return leaf
        }
        let reader = try result { echo_group_reader(state.group, $1) }
        var welcome = EchoBytes()
        var next: State?
        let packet = try result(add?.message ?? B()) {
            next = try? State(echo_group_commit(state.group, $0[0], leaves, leaves.count, $1, &welcome))
            return next != nil
        }
        try advance(next!, reader)
        return (packet, B(welcome))
    }

    func epoch(of packet: B) throws -> Int {
        var epoch: UInt64 = 0
        try require(lend([packet]) { echo_group_message_epoch(state.group, $0[0], &epoch) })
        guard let epoch = Int(exactly: epoch) else { throw EchoError("Invalid MLS epoch") }
        return epoch
    }
    /// Late messages of these epochs can be read.
    func reads(_ epoch: Int) -> Bool { epoch == self.epoch || past.contains { $0.epoch == epoch } }

    mutating func receive(_ packet: B, admin: Int) throws -> Received {
        let epoch = try epoch(of: packet)
        guard let admin = UInt32(exactly: admin) else { throw EchoError("Unknown member") }
        var received = EchoReceived()
        let late = epoch == self.epoch ? nil : past.firstIndex { $0.epoch == epoch }
        if let late {
            try require(
                lend([past[late].reader, packet]) {
                    echo_group_receive_late(state.group, $0[0], $0[1], &received)
                })
        } else {
            try require(lend([packet]) { echo_group_receive(state.group, $0[0], admin, &received) })
        }
        let next = try received.group.map { try State($0) }
        let plaintext = B(received.plaintext)
        let authenticated = B(received.authenticated)
        let reader = B(received.reader)
        switch received.kind {
        case EchoMessage:
            if let late { past[late].reader = reader }
            if let next { state = next }
            return .message(sender: Int(received.sender), plaintext)
        case EchoCommit:
            try advance(next!, reader)
            return .changed(authenticated: authenticated)
        case EchoRemoved: return .removed(readmitted: received.readmitted)
        default: return .obsolete
        }
    }

    /// Drops the keys of missing messages and ended epochs. Each has a name that never changes.
    mutating func forget(where expired: (String) -> Bool) throws {
        var kept = [UInt64]()
        try require(
            withUnsafeMutablePointer(to: &kept) {
                echo_group_kept_keys(state.group, $0) { kept, key in
                    kept.assumingMemoryBound(to: [UInt64].self).pointee.append(key)
                }
            })
        let old = kept.filter { expired("g\(epoch):\($0)") }
        if !old.isEmpty { state = try State(echo_group_forget(state.group, old, old.count)) }
        past.removeAll { expired("e\($0.epoch)") }
    }
}

enum Nostr {
    /// Every event has a new key.
    static func sign(_ kind: Int, _ tags: [[String]], _ content: String) throws -> J {
        let time = now / 1000
        let tags = kind == 445 ? tags + [["expiration", String(time + 2_592_000)]] : tags
        let event = try json(["created_at": time, "kind": kind, "tags": tags, "content": content] as J)
        return try object(result(event) { echo_nostr_sign($0[0], $1) })
    }
    static func verifiedTag(_ event: J) throws -> String {
        let time = event.i("created_at")
        guard [445, 21445].contains(event.i("kind")), time > 0, time <= now / 1000 + 600,
            try lend([json(event)], call: { echo_nostr_verify($0[0]) }),
            let tag = (event["tags"] as? [[String]])?.first(where: { $0.first == "h" })
        else { throw EchoError("Invalid Nostr event") }
        return tag[1]
    }
}
