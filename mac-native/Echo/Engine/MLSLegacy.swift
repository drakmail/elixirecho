import Foundation

// One-time import of clientStateEncoder records from the previous macOS client.
// Do not restart an epoch or reset a sender generation on migration.
extension MLS {
    init(legacy data: B) throws {
        let r = Wire(data)
        try r.expect(u16(1))
        guard let s = Suite(rawValue: try r.int(2)) else { throw EchoError("Unsupported saved MLS suite") }
        let id = try r.vec()
        let number = try r.int(8)
        let root = try r.vec()
        let transcript = try r.vec()
        let ext = try r.vec()
        let tree = try Tree(r, s, id)
        try require(tree.hash(tree.root) == root)
        let sender = try r.vec()
        exporter = try r.vec()
        for _ in 0..<5 { _ = try r.vec() }
        initial = try r.vec()
        func ratchets(_ reader: Wire) throws -> (Int, [Int: B], [Int: Chain]) {
            let width = try reader.int(4)
            var branches = [Int: B]()
            var chains = [Int: Chain]()
            let nodes = try reader.list()
            while !nodes.done {
                let i = try nodes.int(4)
                branches[i] = try nodes.vec()
            }
            let leaves = try reader.list()
            while !leaves.done {
                let i = try leaves.int(4)
                for slot in i...i + 1 {
                    var chain = try Chain(secret: leaves.vec(), generation: leaves.int(4))
                    let skipped = try leaves.list()
                    while !skipped.done {
                        let g = try skipped.int(4)
                        chain.skipped[g] = try [skipped.vec(), skipped.vec()]
                    }
                    chains[slot] = chain
                }
            }
            return (width, branches, chains)
        }
        let (width, branches, chains) = try ratchets(r)
        try require(width == tree.width)
        current = Epoch(
            id: id, number: number, suite: s, tree: tree, transcript: transcript, extensions: ext, sender: sender,
            branches: branches, chains: chains)
        index = try r.int(4)
        let priv = try r.list()
        path = [:]
        while !priv.done {
            let i = try priv.int(4)
            path[i] = try priv.vec()
        }
        signing = try r.vec()
        if s == .classic && signing.count == 48 { signing = B(signing.suffix(32)) }
        try require(tree.leaves[index] != nil && path[index * 2] != nil)
        try r.expect(u8(0))
        confirmation = try r.vec()
        let previous = try r.list()
        while !previous.done {
            let num = try previous.int(8)
            _ = try previous.vec()
            let (_, bs, cs) = try ratchets(previous)
            let t = try Tree(previous, s, id)
            let sd = try previous.vec()
            try previous.expect(cat(u16(1), u16(s.rawValue), id.vec, u64(num), t.hash(t.root).vec))
            let th = try previous.vec()
            let ex = try previous.vec()
            history.append(
                Epoch(
                    id: id, number: num, suite: s, tree: t, transcript: th, extensions: ex, sender: sd,
                    branches: bs, chains: cs))
        }
        history.sort { $0.number > $1.number }
        try r.expect(bytes("active").vec)
        _ = try r.vec()
        try r.end()
    }
}
