import Foundation

typealias J = [String: Any]
var now: Int { Int(Date().timeIntervalSince1970 * 1000) }
func newID() -> String { randomBytes(8).hex }
func json(_ item: Any) throws -> B {
    try JSONSerialization.data(withJSONObject: item, options: [.withoutEscapingSlashes])
}
func object(_ data: B) throws -> J {
    guard let j = try JSONSerialization.jsonObject(with: data) as? J else { throw EchoError("Invalid JSON") }
    return j
}
extension Dictionary where Key == String, Value == Any {
    func s(_ k: String, _ fallback: String = "") -> String { self[k] as? String ?? fallback }
    func i(_ k: String, _ fallback: Int = 0) -> Int { self[k] as? Int ?? fallback }
    func b(_ k: String) -> Bool { self[k] as? Bool ?? false }
    func j(_ k: String) -> J { self[k] as? J ?? [:] }
    func rows(_ k: String) -> [J] { self[k] as? [J] ?? [] }
    func strings(_ k: String) -> [String] { self[k] as? [String] ?? [] }
    func bin(_ k: String) -> B { s(k, j(k).s("__u8")).un64 }
    func plus(_ fields: J) -> J { merging(fields) { _, new in new } }
    func only(_ keys: String...) -> J { filter { keys.contains($0.key) } }
    var uid: String { s("k") + ":" + s("i") }
}
extension String {
    var cleanName: String {
        let filtered = unicodeScalars.filter {
            !CharacterSet.controlCharacters.contains($0) && !CharacterSet.newlines.contains($0)
        }
        return String(String(filtered).trimmed.prefix(60))
    }
}
extension Data {
    var short: String { prefix(8).hex }
    var fingerprint: String { sha.prefix(16).url64 }
    func tag(_ label: String) -> String { echo("tag/" + label, 16).hex }
    func envelope(_ label: String, _ body: J) throws -> String {
        let iv = randomBytes(12)
        return try (iv + echo("key/" + label).seal(json(body), iv)).b64
    }
    func decode(_ label: String, _ content: String) throws -> J {
        let packet = content.un64
        try require(packet.count >= 28)
        return try object(echo("key/" + label).open(B(packet.dropFirst(12)), packet.prefix(12)))
    }
}
extension Leaf {
    var identityFields: J { (try? object(identity)) ?? [:] }
}
extension MLS {
    func owner(_ leaf: Leaf) -> B {
        let cred = leaf.identityFields
        let ref = cred.s("o")
        guard !ref.isEmpty,
            let parent = members.values.first(where: { (suite == .pq ? $0.key.sha : $0.key).hex == ref }),
            parent.identityFields.s("o").isEmpty
        else { return leaf.key }
        do {
            try suite.verify(parent.key, bytes("oc/v1/device|" + gid.hex + "|" + leaf.key.hex), cred.bin("c"))
            return parent.key
        } catch { return leaf.key }
    }
    var roster: [J] {
        members.keys.sorted().compactMap { i -> J? in
            guard let leaf = members[i] else { return nil }
            let pub = owner(leaf)
            let person = members.values.first { $0.key == pub }?.identityFields ?? [:]
            return [
                "key": leaf.key.short, "person": pub.short, "index": i, "name": person.s("n", "?").cleanName,
                "avatar": person.s("a"), "bot": !person.j("b").isEmpty,
            ]
        }
    }
    var code: [String] {
        let keys = Set(members.values.map { owner($0).hex }).sorted().joined(separator: "|")
        let digest = bytes("oc/v1/safety|" + gid.hex + "|" + keys).sha
        let bits = digest.prefix(8).reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }
        return (0..<10).map { Self.symbols[Int((bits >> (58 - 6 * $0)) & 63)] }
    }
    private static let symbols =
        "🐶 🐱 🦊 🐻 🐼 🐨 🦁 🐮 🐷 🐸 🐵 🐔 🐧 🐦 🦆 🦉 🐴 🦄 🐝 🦋 🐌 🐞 🐢 🐍 🐙 🦀 🐟 🐬 🐳 🦒 🐘 🦔 🌵 🌲 🌻 🍄 🌙 ⭐ ☀️ 🌈 ❄️ 🔥 💧 🍎 🍌 🍇 🍓 🥕 🌽 🍕 🎂 ☕ ⚽ 🎸 🎈 🎁 🔑 🔔 ✏️ 📚 🚲 🚗 ✈️ ⚓"
        .split(separator: " ").map(String.init)
}

// Local records preserve Echo's wire field names for archive and device transfers.
// MLS secrets never enter presentation data.
final class Entry {
    var dirty = true
    var d: J { didSet { dirty = true } }
    var group: MLS? { didSet { dirty = true } }
    let history = History()
    init(_ fields: J) { d = fields }
    var id: String { d.s("id") }
    var tag: String { d.s("tag") }
    var admin: Bool { group?.index == d.i("admin") }
    var closed: Bool { d.b("removed") || d.b("left") }
    var myPerson: String { d.s("myPerson") }
    var mine: String { group?.own.key.short ?? "" }
    var members: [J] { d.rows("roster") }
    var creator: String { members.first { $0.i("index") == d.i("admin") }?.s("person") ?? "" }
    var posts: [J] {
        get { d.rows("posts") }
        set { d["posts"] = newValue }
    }
    var inv: J { d.j("invite") }
    var secret: B { d.bin("secret") }
    var suite: Suite {
        group?.suite ?? (d.s("suite").contains("MLDSA") || inv.i("v") == 2 || d.b("pq") ? .pq : .classic)
    }
    var ctl: String { bytes("oc/v1/ctl|" + tag).sha.prefix(16).hex }
    func validateMembership(_ next: MLS) throws {
        guard d.s("kind") != "group", let old = group else { return }
        // Compare full owner keys so certified devices still belong to their original person.
        let people = Set(old.members.values.map { old.owner($0) })
        try require(people.count == 2 && Set(next.members.values.map { next.owner($0) }) == people,
                    "Invalid direct chat membership")
    }
    func install(_ state: MLS) {
        group = state
        let code = state.code
        if d.strings("codeEmoji") != code { d["verified"] = false }
        d["codeEmoji"] = code
        d["roster"] = state.roster
        d["myPerson"] = state.owner(state.own).short
        d["myIndex"] = state.index
        d["epoch"] = state.current.number
        d["pq"] = state.suite == .pq
    }
    func archive() throws -> J {
        var out = d
        if let group { out["mls"] = try JSONEncoder().encode(group).b64 }
        return out
    }
    func restore() throws {
        if !d.s("mls").isEmpty {
            install(try JSONDecoder().decode(MLS.self, from: d.bin("mls")))
            d["mls"] = nil
        } else if !closed && !d.bin("stateBytes").isEmpty {
            install(try MLS(legacy: d.bin("stateBytes")))
            d["stateBytes"] = nil
        }
    }
    func ref(_ m: J) -> J {
        let pair = m.s("uid").split(separator: ":")
        if pair.count == 2 { return ["k": String(pair[0]), "i": String(pair[1])] }
        return ["k": m.s("vk", mine), "i": m.s("id")]
    }
    func system(_ key: String, _ params: J = [:]) {
        put(["kind": "system", "key": key, "params": params, "id": newID(), "ts": now])
    }
}
