import CryptoKit
import Foundation

struct MLS: Codable {
    var current: Epoch
    var index: Int, signing: B, path: [Int: B]
    var initial = B(), exporter = B(), confirmation = B()
    var history = [Epoch]()
    var suite: Suite { current.suite }
    var gid: B { current.id }
    var members: [Int: Leaf] { current.tree.leaves }
    var own: Leaf { members[index]! }
    func export(_ label: String, _ size: Int = 32) -> B {
        exporter.derive("oc/v1/" + label).derive("exported", B().sha, size)
    }
    init(_ kp: LocalPackage) {
        current = Epoch(
            id: randomBytes(16), number: 0, suite: kp.packet.suite, tree: Tree(kp.packet.leaf), transcript: B())
        signing = kp.sk
        index = 0
        path = [0: kp.hpke]
        schedule(randomBytes(32))
    }
    mutating func schedule(_ secret: B) {
        initial = secret.derive("init")
        exporter = secret.derive("exporter")
        confirmation = secret.derive("confirm").mac(current.transcript)
        current.sender = secret.derive("sender data")
        current.branches = [current.tree.root: secret.derive("encryption")]
        current.chains = [:]
    }
    private func sign(_ frame: B) throws -> B { try suite.sign(signing, current.signed(frame)) }
    mutating func application(_ data: B) throws -> B {
        let payload = data.vec
        let sig = try sign(current.framed(index, 1, B(), payload))
        return try current.protect(index, 1, B(), payload + sig.vec)
    }
    private mutating func advance(_ tree: Tree, _ frame: B, _ sig: B, _ secret: B) throws -> B {
        let interim = (current.transcript + confirmation.vec).sha
        let hash = cat(interim, u16(2), frame, sig.vec).sha
        try require(current.number < Int.max)
        history.insert(current, at: 0)
        if history.count > 4 { history.removeLast() }
        current.number += 1
        current.tree = tree
        current.transcript = hash
        let joiner = initial.mac(secret).derive("joiner", current.context)
        schedule(joiner.mac(zeros).derive("epoch", current.context))
        return joiner
    }
    private func welcome(_ joiner: B, _ added: [(Int, Package)], _ paths: [Int: B]) throws -> B {
        let w = joiner.mac(zeros).derive("welcome")
        let ext = (u16(2) + current.tree.raw.vec).vec
        let info = cat(current.context, ext, confirmation.vec, u32(index))
        let sig = try suite.sign(signing, labeled("GroupInfoTBS", info))
        let encrypted = try w.derive("key", B(), suite.length).seal(info + sig.vec, w.derive("nonce", B(), 12))
        var secrets = B()
        for (i, package) in added {
            let common = current.tree.path(i * 2).compactMap { paths[$0.node] }.first
            let plain = cat(joiner.vec, common.map { u8(1) + $0.vec } ?? u8(0), u8(0))
            secrets.append(package.ref.vec)
            secrets.append(try suite.wrap(package.initial, labeled("Welcome", encrypted), plain))
        }
        return cat(u32(0x10003), u16(suite.rawValue), secrets.vec, encrypted.vec)
    }

    init(welcome: B, local: LocalPackage, expected: B) throws {
        let s = local.packet.suite
        let r = Wire(welcome)
        try r.expect(u32(0x10003) + u16(s.rawValue))
        let list = try r.list()
        let encrypted = try r.vec()
        try r.end()
        let ref = local.packet.ref
        var gs = B()
        while !list.done {
            let id = try list.vec()
            let encapsulation = try list.vec()
            let cipher = try list.vec()
            if id == ref { gs = try s.unwrap(local.initial, labeled("Welcome", encrypted), encapsulation, cipher) }
        }
        let secret = Wire(gs)
        let joiner = try secret.vec()
        let shared = try secret.optional() ? try secret.vec() : nil
        try secret.expect(u8(0))
        try secret.end()
        try require(joiner.count == 32)
        let extracted = joiner.mac(zeros)
        let w = extracted.derive("welcome")
        let info = try Wire(w.derive("key", B(), s.length).open(encrypted, w.derive("nonce", B(), 12)))
        try info.expect(u16(1) + u16(s.rawValue))
        let gid = try info.vec()
        let epoch = try info.int(8)
        let root = try info.vec()
        let transcript = try info.vec()
        let ext = try info.vec()
        guard let raw = try info.extensions()[2] else { throw EchoError("Missing MLS tree") }
        let tr = Wire(raw)
        let tag = try info.vec()
        let signer = try info.int(4)
        let tbs = info.slice(0)
        try s.verify(expected, labeled("GroupInfoTBS", tbs), info.vec())
        try info.end()
        let tree = try Tree(tr, s, gid)
        try tr.end()
        try require(
            !gid.isEmpty && tree.hash(tree.root) == root && tree.leaves[signer]?.key == expected && ext.isEmpty)
        guard let i = tree.leaves.first(where: { $0.value.raw == local.packet.leaf.raw })?.key else {
            throw EchoError("Missing MLS leaf")
        }
        current = Epoch(id: gid, number: epoch, suite: s, tree: tree, transcript: transcript, extensions: ext)
        index = i
        signing = local.sk
        path = [2 * i: local.hpke]
        if var ps = shared {
            let direct = Set(tree.path(signer * 2).map(\.node))
            for p in tree.path(i * 2) where direct.contains(p.node) && tree.parents[p.node] != nil {
                let seed = ps.derive("node").shake(32)
                try require(Wing(seed).pk == tree.parents[p.node]?.key)
                path[p.node] = seed
                ps = ps.derive("path")
            }
        }
        let epochSecret = extracted.derive("epoch", current.context)
        try require(
            HMAC<SHA256>.isValidAuthenticationCode(
                tag, authenticating: transcript, using: SymmetricKey(data: epochSecret.derive("confirm"))),
            "Invalid confirmation")
        schedule(epochSecret)
    }

    // Authenticate before publishing a new epoch. The caller keeps the previous
    // value until the entire operation, including signature checks, succeeds.
    mutating func commit(_ additions: [Package], remove: [Int] = [], aad: B = B()) throws -> (B, B) {
        var tree = current.tree
        var proposals = B()
        var added = [(Int, Package)]()
        for i in remove {
            try require(i != index)
            try tree.remove(i)
            proposals.append(B([1, 0, 3]) + u32(i))
        }
        for kp in additions {
            try require(kp.suite == suite)
            added.append((try tree.add(kp.leaf), kp))
            proposals.append(B([1, 0, 1]) + kp.raw)
        }
        try tree.validate()
        var update = u8(0)
        var secret = zeros
        var paths = [Int: B]()
        if !remove.isEmpty || additions.isEmpty {
            (update, secret, paths) = try makePath(&tree, Set(added.map { $0.0 * 2 }))
        }
        let payload = proposals.vec + update
        let frame = current.framed(index, 3, aad, payload)
        let sig = try sign(frame)
        var old = current
        let joiner = try advance(tree, frame, sig, secret)
        let wire = try old.protect(index, 3, aad, cat(payload, sig.vec, confirmation.vec))
        history[0] = old
        let welcome = try added.isEmpty ? B() : welcome(joiner, added, paths)
        return (wire, welcome)
    }
    enum Received {
        case message(Int, Leaf, B)
        case changed(B)
        case removed
    }
    mutating func receive(_ packet: B, admin: Int) throws -> Received {
        var candidate = self
        let output = try candidate.process(packet, admin)
        self = candidate
        return output
    }
    private mutating func process(_ packet: B, _ admin: Int) throws -> Received {
        let r = Wire(packet)
        try r.expect(u32(0x10002) + gid.vec)
        let n = try r.int(8)
        let old = history.firstIndex { $0.number == n }
        try require(n == current.number || old != nil, "Unknown MLS epoch")
        var epoch = old.map { history[$0] } ?? current
        let (sender, type, aad, content) = try epoch.unprotect(r)
        guard let leaf = epoch.tree.leaves[sender] else { throw EchoError("Unknown member") }
        if type == 1 {
            let msg = try content.vec()
            let frame = epoch.framed(sender, 1, aad, msg.vec)
            try suite.verify(leaf.key, epoch.signed(frame), content.vec())
            try content.expect(B(count: content.data.count - content.index))
            if let old { history[old] = epoch } else { current = epoch }
            return .message(sender, leaf, msg)
        }
        try require(old == nil && sender == admin && sender != index)
        current = epoch
        let proposals = try content.list()
        var tree = current.tree
        var adds = [Package]()
        var removes = [Int]()
        while !proposals.done {
            try proposals.expect(u8(1))
            switch try proposals.int(2) {
            case 1: adds.append(try Package(proposals))
            case 3: removes.append(try proposals.int(4))
            default: throw EchoError("Unsupported MLS proposal")
            }
        }
        let hasPath = try content.optional()
        let updated = hasPath ? try Leaf(content, suite, gid, sender) : nil
        let nodes = hasPath ? try content.list() : Wire(B())
        let frame = epoch.framed(sender, 3, aad, content.slice(0))
        let sig = try content.vec()
        let tag = try content.vec()
        try suite.verify(leaf.key, epoch.signed(frame), sig)
        try content.expect(B(count: content.data.count - content.index))
        try require(hasPath || (!adds.isEmpty && removes.isEmpty))
        try require(!removes.contains(sender))
        for i in removes { try tree.remove(i) }
        if removes.contains(index) { return .removed }
        var excluded = Set<Int>()
        for kp in adds {
            try require(kp.suite == suite)
            excluded.insert(try tree.add(kp.leaf) * 2)
        }
        var secret = zeros
        if let updated { secret = try readPath(&tree, sender, updated, nodes, excluded) }
        try tree.validate()
        _ = try advance(tree, frame, sig, secret)
        try require(tag == confirmation, "Invalid commit confirmation")
        return .changed(aad)
    }
}
