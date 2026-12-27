import Foundation

// TLS presentation language with MLS variable-size vectors (RFC 9420 §2).
func u8(_ n: Int) -> B { B([UInt8(truncatingIfNeeded: n)]) }
func u16(_ n: Int) -> B { u8(n >> 8) + u8(n) }
func u32(_ n: Int) -> B { u16(n >> 16) + u16(n) }
func u64(_ n: Int) -> B { u32(n >> 32) + u32(n) }
extension Data {
    var vec: B { (count < 64 ? u8(count) : count < 16384 ? u16(count | 0x4000) : u32(count | 0x8000_0000)) + self }
}
final class Wire {
    let data: B
    var index = 0
    init(_ data: B) { self.data = B(data) }
    var done: Bool { index == data.count }
    func end() throws { try require(done, "Trailing data") }
    func take(_ n: Int) throws -> B {
        try require(n >= 0 && n <= data.count - index, "Truncated message")
        defer { index += n }
        return data.subdata(in: index..<index + n)
    }
    func int(_ n: Int = 1) throws -> Int {
        let b = try take(n)
        if n == 8 { try require(b.first! < 128) }
        return b.reduce(0) { ($0 << 8) | Int($1) }
    }
    func vec() throws -> B {
        var n = try int()
        switch n >> 6 {
        case 0: break
        case 1:
            n = try ((n & 63) << 8) | int()
            try require(n >= 64)
        case 2:
            n = try ((n & 63) << 24) | int(3)
            try require(n >= 16384)
        default: throw EchoError("Invalid length")
        }
        return try take(n)
    }
    func list() throws -> Wire { try Wire(vec()) }
    func expect(_ expected: B) throws { try require(take(expected.count) == expected) }
    func slice(_ start: Int) -> B { data.subdata(in: start..<index) }
    func optional() throws -> Bool {
        let v = try int()
        try require(v < 2)
        return v == 1
    }
    func extensions() throws -> [Int: B] {
        let r = try list()
        var out = [Int: B]()
        while !r.done {
            let t = try r.int(2)
            try require(out[t] == nil)
            out[t] = try r.vec()
        }
        return out
    }
}
struct Leaf: Codable {
    let raw: B, hpke: B, key: B, identity: B, parentHash: B, source: Int
    init(_ r: Wire, _ suite: Suite, _ gid: B = B(), _ index: Int = 0) throws {
        let start = r.index
        hpke = try r.vec()
        key = try r.vec()
        try require(hpke.count == 1216 && key.count == suite.publicSize)
        try r.expect(u16(1))
        identity = try r.vec()
        for expected in [1, suite.rawValue, 0, 0, 1] {
            let fields = try r.list()
            var found = expected == 0
            while !fields.done { if try fields.int(2) == expected { found = true } }
            try require(found, "Unsupported MLS capabilities")
        }
        source = try r.int()
        if source == 1 {
            let a = try r.int(8)
            let b = try r.int(8)
            try require(b >= a && b - a <= 10_368_000)
            parentHash = B()
        } else {
            try require(!gid.isEmpty && (source == 2 || source == 3))
            parentHash = source == 3 ? try r.vec() : B()
        }
        _ = try r.extensions()
        let tbs = r.slice(start) + (source == 1 ? B() : gid.vec + u32(index))
        try suite.verify(key, labeled("LeafNodeTBS", tbs), r.vec())
        raw = r.slice(start)
    }
    static func make(
        _ suite: Suite, _ hpke: B, _ pub: B, _ sk: B, _ identity: B, _ gid: B = B(), _ index: Int = 0,
        _ parent: B = B()
    ) throws -> B {
        let caps = cat(u16(1).vec, u16(suite.rawValue).vec, B([0, 0]), u16(1).vec)
        let now = Int(Date().timeIntervalSince1970)
        let info = gid.isEmpty ? cat(u8(1), u64(now - 86400), u64(now + 1_314_000)) : u8(3) + parent.vec
        let body = cat(hpke.vec, pub.vec, u16(1), identity.vec, caps, info, u8(0))
        let tbs = body + (gid.isEmpty ? B() : gid.vec + u32(index))
        return try body + suite.sign(sk, labeled("LeafNodeTBS", tbs)).vec
    }
}
struct Package {
    let suite: Suite, initial: B, leaf: Leaf, raw: B
    var ref: B { labeled("KeyPackage Reference", raw).sha }
    init(_ r: Wire) throws {
        let start = r.index
        try r.expect(u16(1))
        guard let suite = Suite(rawValue: try r.int(2)) else { throw EchoError("Unknown MLS suite") }
        self.suite = suite
        initial = try r.vec()
        leaf = try Leaf(r, suite)
        try require(initial.count == 1216 && initial != leaf.hpke)
        _ = try r.extensions()
        let tbs = r.slice(start)
        try suite.verify(leaf.key, labeled("KeyPackageTBS", tbs), r.vec())
        raw = r.slice(start)
    }
    init(message: B) throws {
        let r = Wire(message)
        try r.expect(u32(0x10005))
        try self.init(r)
        try r.end()
    }
}
struct LocalPackage {
    let packet: Package, initial: B, hpke: B, sk: B
    var message: B { u32(0x10005) + packet.raw }
    var secrets: B { cat(initial.vec, hpke.vec, sk.vec) }
    init(_ suite: Suite, _ identity: B, _ keys: (B, B)? = nil) throws {
        let (pub, signing) = try keys ?? suite.keys()
        initial = randomBytes(32)
        hpke = randomBytes(32)
        sk = signing
        let leaf = try Leaf.make(suite, Wing(hpke).pk, pub, sk, identity)
        let body = try cat(u16(1), u16(suite.rawValue), Wing(initial).pk.vec, leaf, u8(0))
        packet = try Package(Wire(body + suite.sign(sk, labeled("KeyPackageTBS", body)).vec))
    }
    init(raw: B, secrets: B) throws {
        packet = try Package(Wire(raw))
        let r = Wire(secrets)
        initial = try r.vec()
        hpke = try r.vec()
        sk = try r.vec()
        try r.end()
        try require(Wing(initial).pk == packet.initial)
        try require(Wing(hpke).pk == packet.leaf.hpke)
    }
}
