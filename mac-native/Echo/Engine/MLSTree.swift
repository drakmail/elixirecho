import Foundation

struct Parent: Codable {
    var key: B, hash: B, unmerged: [Int] = []
    var raw: B { cat(key.vec, hash.vec, unmerged.reduce(into: B()) { $0.append(u32($1)) }.vec) }
}
struct Tree: Codable {
    var leaves = [Int: Leaf]()
    var parents = [Int: Parent]()
    var width = 1
    var root: Int { width - 1 }
    func path(_ node: Int) -> [(node: Int, sibling: Int)] {
        var x = node
        var result = [(Int, Int)]()
        while x != root {
            let d = (x + 1) & -(x + 1)
            let p = (x & (d << 1)) == 0 ? x + d : x - d
            result.append((p, 2 * p - x))
            x = p
        }
        return result
    }
    func resolution(_ node: Int) -> [Int] {
        if node % 2 == 0 { return leaves[node / 2] == nil ? [] : [node] }
        if let p = parents[node] { return [node] + p.unmerged.map { $0 * 2 } }
        let d = ((node + 1) & -(node + 1)) / 2
        return resolution(node - d) + resolution(node + d)
    }
    func key(_ node: Int) throws -> B {
        guard let pub = node % 2 == 0 ? leaves[node / 2]?.hpke : parents[node]?.key else {
            throw EchoError("Missing MLS key")
        }
        return pub
    }
    func hash(_ node: Int) -> B {
        if node % 2 == 0 {
            return cat(u8(1), u32(node / 2), leaves[node / 2].map { u8(1) + $0.raw } ?? u8(0)).sha
        }
        let d = ((node + 1) & -(node + 1)) / 2
        return cat(u8(2), parents[node].map { u8(1) + $0.raw } ?? u8(0), hash(node - d).vec, hash(node + d).vec).sha
    }
    var raw: B {
        let last = (leaves.keys.max() ?? 0) * 2
        var out = B()
        for i in 0...last {
            if i % 2 == 0, let leaf = leaves[i / 2] {
                out.append(B([1, 1]) + leaf.raw)
            } else if let p = parents[i] {
                out.append(B([1, 2]) + p.raw)
            } else {
                out.append(0)
            }
        }
        return out.vec
    }
    init(_ leaf: Leaf) { leaves[0] = leaf }
    init(_ input: Wire, _ suite: Suite, _ gid: B) throws {
        let r = try input.list()
        var i = 0
        while !r.done {
            try require(i < 8191)
            if try r.optional() {
                try r.expect(u8(i % 2 + 1))
                if i % 2 == 0 {
                    leaves[i / 2] = try Leaf(r, suite, gid, i / 2)
                } else {
                    let key = try r.vec()
                    let hash = try r.vec()
                    let u = try r.list()
                    var list = [Int]()
                    while !u.done { list.append(try u.int(4)) }
                    try require(key.count == 1216 && list.count <= 4096)
                    parents[i] = Parent(key: key, hash: hash, unmerged: list)
                }
            }
            i += 1
        }
        while 2 * width - 1 < i { width *= 2 }
        try require(i > 0 && i % 2 == 1 && leaves[i / 2] != nil)
        try validate()
        for (node, p) in parents {
            try require(p.unmerged == Set(p.unmerged).sorted())
            for l in p.unmerged {
                try require(leaves[l] != nil && path(l * 2).contains { $0.node == node })
            }
        }
        try validateParents()
    }
    // RFC 9420 §7.9. Every nonblank parent in a received ratchet tree must
    // be covered by exactly one authenticated chain from a commit leaf.
    func validateParents() throws {
        guard !parents.isEmpty else { return }
        var covered = Set<Int>()
        for (i, leaf) in leaves where leaf.source == 3 {
            var expected = leaf.parentHash
            for p in path(i * 2) {
                guard let parent = parents[p.node] else { continue }
                var original = self
                if !parent.unmerged.isEmpty {
                    let removed = Set(parent.unmerged)
                    for index in removed { original.leaves[index] = nil }
                    for node in parents.keys { original.parents[node]?.unmerged.removeAll { removed.contains($0) } }
                }
                let calculated = cat(parent.key.vec, parent.hash.vec, original.hash(p.sibling).vec).sha
                if expected != calculated { break }
                try require(covered.insert(p.node).inserted)
                expected = parent.hash
            }
        }
        try require(covered.count == parents.count, "Invalid MLS parent hashes")
    }
    func validate() throws {
        let encryption = leaves.values.map(\.hpke) + parents.values.map(\.key)
        try require(
            Set(encryption).count == encryption.count && Set(leaves.values.map(\.key)).count == leaves.count)
    }
    mutating func remove(_ i: Int) throws {
        try require(leaves.removeValue(forKey: i) != nil)
        for p in path(i * 2) { parents[p.node] = nil }
        while width > 1 && (leaves.keys.max() ?? 0) < width / 2 {
            parents[root] = nil
            width /= 2
        }
    }
    mutating func add(_ leaf: Leaf) throws -> Int {
        let i = (0..<width).first { leaves[$0] == nil } ?? width
        try require(i < 4096)
        if i == width { width *= 2 }
        leaves[i] = leaf
        for p in path(i * 2) where parents[p.node] != nil {
            parents[p.node]?.unmerged.append(i)
            parents[p.node]?.unmerged.sort()
        }
        return i
    }
}

struct Chain: Codable {
    var secret: B
    var generation = 0
    var skipped = [Int: [B]]()
    mutating func consume(_ requested: Int, _ length: Int) throws -> [B] {
        if let pair = skipped.removeValue(forKey: requested) { return pair }
        try require(
            requested >= generation && requested - generation <= 200 && requested < 0xffff_ffff,
            "Invalid MLS generation")
        while true {
            let g = generation
            let n = u32(g)
            let pair = [secret.derive("key", n, length), secret.derive("nonce", n, 12)]
            secret = secret.derive("secret", n)
            generation += 1
            skipped[g - 10] = nil
            if g == requested { return pair }
            skipped[g] = pair
        }
    }
}
struct Epoch: Codable {
    var id: B, number: Int, suite: Suite, tree: Tree, transcript: B, extensions = B()
    var sender = B(), branches = [Int: B](), chains = [Int: Chain]()
    var header: B { id.vec + u64(number) }
    var context: B {
        cat(u16(1), u16(suite.rawValue), header, tree.hash(tree.root).vec, transcript.vec, extensions.vec)
    }
    func framed(_ index: Int, _ type: Int, _ aad: B, _ payload: B) -> B {
        cat(header, u8(1), u32(index), aad.vec, u8(type), payload)
    }
    func signed(_ frame: B) -> B { labeled("FramedContentTBS", cat(u32(0x10002), frame, context)) }
    mutating func consume(_ index: Int, _ type: Int, _ gen: Int?, _ reuse: B) throws -> (Int, B, B) {
        let x = index * 2
        let slot = x + (type == 1 ? 1 : 0)
        if chains[slot] == nil {
            var node = tree.root
            for (p, sibling) in tree.path(x).reversed() {
                node = 2 * p - sibling
                if let s = branches.removeValue(forKey: p) {
                    let d = abs(p - sibling)
                    branches[p - d] = s.derive("tree", bytes("left"))
                    branches[p + d] = s.derive("tree", bytes("right"))
                }
            }
            guard let s = branches.removeValue(forKey: node) else { throw EchoError("Missing MLS ratchet") }
            chains[x] = Chain(secret: s.derive("handshake"))
            chains[x + 1] = Chain(secret: s.derive("application"))
        }
        let generation = gen ?? chains[slot]!.generation
        let keys = try chains[slot]!.consume(generation, suite.length)
        var nonce = B(keys[1])
        try require(nonce.count == 12 && reuse.count == 4)
        for i in 0..<4 { nonce[i] ^= reuse[i] }
        return (generation, keys[0], nonce)
    }
    func senderKeys(_ cipher: B) -> (B, B) {
        let sample = cipher.prefix(32)
        return (sender.derive("key", sample, suite.length), sender.derive("nonce", sample, 12))
    }
    mutating func protect(_ index: Int, _ type: Int, _ aad: B, _ content: B) throws -> B {
        let reuse = randomBytes(4)
        let (generation, key, nonce) = try consume(index, type, nil, reuse)
        let meta = header + u8(type)
        let ciphertext = try key.seal(content + B(count: max(0, 256 - content.count)), nonce, meta + aad.vec)
        let (sk, sn) = senderKeys(ciphertext)
        let sd = try sk.seal(cat(u32(index), u32(generation), reuse), sn, meta)
        return cat(u32(0x10002), meta, aad.vec, sd.vec, ciphertext.vec)
    }
    mutating func unprotect(_ r: Wire) throws -> (Int, Int, B, Wire) {
        let type = try r.int()
        try require(type == 1 || type == 3)
        let aad = try r.vec()
        let sd = try r.vec()
        let cipher = try r.vec()
        try r.end()
        let (sk, sn) = senderKeys(cipher)
        let meta = header + u8(type)
        let sender = try Wire(sk.open(sd, sn, meta))
        let index = try sender.int(4)
        let g = try sender.int(4)
        let reuse = try sender.take(4)
        try sender.end()
        try require(tree.leaves[index] != nil)
        let (_, key, nonce) = try consume(index, type, g, reuse)
        return try (index, type, aad, Wire(key.open(cipher, nonce, meta + aad.vec)))
    }
}
