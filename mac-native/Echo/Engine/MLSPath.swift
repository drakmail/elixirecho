import Foundation

// TreeKEM direct paths. Empty siblings are omitted. Newly added leaves
// get their shared path secret in Welcome instead of an UpdatePathNode.
extension MLS {
    struct Step {
        let node: Int, sibling: Int, recipients: [Int]
    }
    private func steps(_ tree: inout Tree, _ sender: Int, _ excluded: Set<Int>) -> [Step] {
        var result = [Step]()
        for p in tree.path(2 * sender) {
            tree.parents[p.node] = nil
            let resolution = tree.resolution(p.sibling)
            if !resolution.isEmpty {
                result.append(
                    Step(node: p.node, sibling: p.sibling, recipients: resolution.filter { !excluded.contains($0) })
                )
            }
        }
        return result
    }
    private func parents(_ tree: inout Tree, _ route: [Step], _ pubs: [Int: B]) throws -> B {
        var hash = B()
        for p in route.reversed() {
            guard let key = pubs[p.node], key.count == 1216 else { throw EchoError("Invalid MLS path") }
            tree.parents[p.node] = Parent(key: key, hash: hash)
            hash = cat(key.vec, hash.vec, tree.hash(p.sibling).vec).sha
        }
        return hash
    }
    private func pathInfo(_ tree: Tree) throws -> B {
        var provisional = current
        try require(provisional.number < Int.max)
        provisional.number += 1
        provisional.tree = tree
        return labeled("UpdatePathNode", provisional.context)
    }
    mutating func makePath(_ tree: inout Tree, _ excluded: Set<Int>) throws -> (B, B, [Int: B]) {
        let route = steps(&tree, index, excluded)
        var secret = randomBytes(32)
        let seed = secret.derive("node").shake(32)
        path = [index * 2: seed]
        var pubs = [Int: B]()
        var secrets = [Int: B]()
        for p in route {
            secret = secret.derive("path")
            secrets[p.node] = secret
            let priv = secret.derive("node").shake(32)
            path[p.node] = priv
            pubs[p.node] = try Wing(priv).pk
        }
        let parent = try parents(&tree, route, pubs)
        let raw = try Leaf.make(suite, Wing(seed).pk, own.key, signing, own.identity, gid, index, parent)
        tree.leaves[index] = try Leaf(Wire(raw), suite, gid, index)
        let info = try pathInfo(tree)
        var nodes = B()
        for p in route {
            var boxes = B()
            for to in p.recipients { boxes.append(try suite.wrap(tree.key(to), info, secrets[p.node]!)) }
            nodes.append(pubs[p.node]!.vec + boxes.vec)
        }
        return (cat(u8(1), raw, nodes.vec), route.isEmpty ? zeros : secret.derive("path"), secrets)
    }
    mutating func readPath(_ tree: inout Tree, _ sender: Int, _ updated: Leaf, _ input: Wire, _ excluded: Set<Int>)
        throws -> B
    {
        try require(
            updated.source == 3 && updated.key == tree.leaves[sender]?.key
                && updated.hpke != tree.leaves[sender]?.hpke)
        let route = steps(&tree, sender, excluded)
        var pubs = [Int: B]()
        var boxes = [Int: Wire]()
        for p in route {
            pubs[p.node] = try input.vec()
            boxes[p.node] = try input.list()
        }
        try input.end()
        try require(parents(&tree, route, pubs) == updated.parentHash)
        tree.leaves[sender] = updated
        let info = try pathInfo(tree)
        path = path.filter { k, _ in
            k == index * 2 || (current.tree.parents[k]?.key == tree.parents[k]?.key && tree.parents[k] != nil)
        }
        var ps: B?
        for p in route {
            ps = ps?.derive("path")
            let box = boxes[p.node]!
            for dest in p.recipients {
                let enc = try box.vec()
                let cipher = try box.vec()
                if ps == nil, let key = path[dest] { ps = try suite.unwrap(key, info, enc, cipher) }
            }
            try box.end()
            if let ps {
                let seed = ps.derive("node").shake(32)
                try require(ps.count == 32 && Wing(seed).pk == pubs[p.node])
                path[p.node] = seed
            }
        }
        guard let ps else { throw EchoError("Missing MLS path") }
        return ps.derive("path")
    }
}
