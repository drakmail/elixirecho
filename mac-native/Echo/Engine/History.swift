import Foundation

struct StorageFailure: LocalizedError {
    let cause: Error
    var errorDescription: String? { cause.localizedDescription }
}

/// The in-memory index contains no message bodies. The search signature only
/// prunes candidates; each match is verified against the decrypted preview.
final class History {
    // Changing the signature or its case folding requires rebuilding the saved index.
    private static let locale = Locale.current
    static let indexVersion = "1/" + locale.identifier
    private static let pageSize = 128
    private struct Header: Equatable {
        let page: Int
        let token: String
        let uid: String
        let ts: Int
        let signature: UInt64
        let system: Bool
        let unread: Bool
        let ephemeral: Bool
    }
    // Encode columns together so field names and the page number aren't repeated per message.
    private struct Page: Codable {
        let ids, tokens, uids: [String]
        let timestamps: [Int]
        let signatures: [UInt64]
        let flags: [UInt8]

        init(_ ids: [String], _ rows: [Header]) {
            self.ids = ids
            tokens = rows.map(\.token)
            uids = rows.map(\.uid)
            timestamps = rows.map(\.ts)
            signatures = rows.map(\.signature)
            flags = rows.map { ($0.system ? 1 : 0) | ($0.unread ? 2 : 0) | ($0.ephemeral ? 4 : 0) }
        }
        func rows(_ page: Int) throws -> [Header] {
            let sizes = [tokens.count, uids.count, timestamps.count, signatures.count, flags.count]
            try require(sizes.allSatisfy { $0 == ids.count }, "Invalid history index page")
            return ids.indices.map { i in
                Header(
                    page: page, token: tokens[i], uid: uids[i], ts: timestamps[i],
                    signature: signatures[i], system: flags[i] & 1 != 0, unread: flags[i] & 2 != 0,
                    ephemeral: flags[i] & 4 != 0)
            }
        }
    }
    private final class Cached {
        let item: J
        init(_ item: J) { self.item = item }
    }
    private let cache = NSCache<NSString, Cached>()
    private var headers = [String: Header]()
    private var references = [String: String]()
    // Pages follow insertion order. A late arrival or deletion doesn't shift subsequent pages.
    private var pages = [Int: [String]]()
    private var tail = 0
    private var changedPages = Set<Int>()
    private var rebuilding = false
    private var indexBucket = ""
    private(set) var order = [String]()
    private(set) var ephemeral = Set<String>()
    private(set) var unread = Set<String>()
    private var writes = [String: J]()
    private var writeOrder = [String]()
    private var removals = Set<String>()
    private var undo = [() -> Void]()
    private weak var store: Store?
    private var bucket = ""
    var dirty: Bool { rebuilding || !undo.isEmpty }
    var count: Int { order.count }
    var latest: String? { order.last(where: { headers[$0]?.system == false }) ?? order.last }
    func key(_ uid: String) -> String? { references[uid] }
    func contains(_ id: String) -> Bool { headers[id] != nil }

    init() {
        cache.countLimit = 160
        cache.totalCostLimit = 4 * 1024 * 1024
    }
    private static func signature(_ text: String) -> UInt64 {
        var bits: UInt64 = 0
        var window: UInt32 = 0
        for (i, b) in text.folding(options: .caseInsensitive, locale: locale)
            .precomposedStringWithCanonicalMapping.utf8.enumerated()
        {
            window = ((window << 8) | UInt32(b)) & 0xffffff
            if i >= 2 { bits |= 1 << ((window &* 2_654_435_761) >> 26) }
            if bits == .max { break }
        }
        return bits
    }
    private static func header(_ m: J, _ token: String, _ uid: String, _ page: Int) -> Header {
        let text = m.j("poll")["q"] as? String ?? m.j("file")["name"] as? String ?? m.s("text")
        return Header(
            page: page, token: token, uid: uid, ts: m.i("ts"),
            signature: m.j("pay").isEmpty && m.j("loc").isEmpty && m.j("inv").isEmpty ? signature(text) : .max,
            system: m.s("kind") == "system", unread: m.s("from") == "peer" && m.s("acked") != "r",
            ephemeral: !m.j("eph").isEmpty)
    }
    func search(_ query: String, range: Range<Int>, preview: (J) -> String) throws -> [J] {
        let mask = Self.signature(query)
        var result = [J]()
        for id in order[range].reversed() {
            guard let h = headers[id], !h.system, h.signature & mask == mask,
                let item = try get(id), !item.b("deleted"),
                preview(item).localizedCaseInsensitiveContains(query)
            else { continue }
            result.append(item)
            if result.count == 50 { break }
        }
        return result
    }
    private func index(_ id: String, _ h: Header?) {
        if let old = headers[id] { references.removeValue(forKey: old.uid) }
        headers[id] = h
        if let h { references[h.uid] = id }
        if h?.ephemeral == true { ephemeral.insert(id) } else { ephemeral.remove(id) }
        if h?.unread == true { unread.insert(id) } else { unread.remove(id) }
    }
    func attach(_ db: Store, _ chat: String) {
        store = db
        bucket = "messages/" + chat
        indexBucket = "historyIndex/" + chat
    }
    private func appendToPage(_ id: String) -> Int {
        if pages[tail]?.count == Self.pageSize { tail += 1 }
        pages[tail, default: []].append(id)
        return tail
    }
    private func loadIndex(_ db: Store, _ expected: Int) throws {
        let decoder = JSONDecoder()
        try db.scanData(indexBucket) { key, data in
            let block = try decoder.decode(Page.self, from: data)
            guard let page = Int(key), page >= 0, pages.isEmpty || page > tail,
                (1...Self.pageSize).contains(block.ids.count)
            else { throw EchoError("Invalid history index page") }
            tail = page
            for (id, header) in zip(block.ids, try block.rows(page)) {
                try require(!id.isEmpty && !contains(id), "Invalid history index")
                index(id, header)
                order.append(id)
            }
            pages[page] = block.ids
        }
        try require(count == expected, "Incomplete history index")
    }
    func load(_ db: Store, _ chat: Entry, _ expected: Int, useIndex: Bool) throws {
        attach(db, chat.id)
        // The index is disposable. Missing message records are always an error.
        try require(try db.count(bucket) == expected, "Incomplete message history")
        headers.reserveCapacity(expected)
        references.reserveCapacity(expected)
        order.reserveCapacity(expected)
        if !useIndex || (try? loadIndex(db, expected)) == nil {
            headers.removeAll(keepingCapacity: true)
            references.removeAll(keepingCapacity: true)
            order.removeAll(keepingCapacity: true)
            unread = []
            ephemeral = []
            pages = [:]
            tail = 0
            rebuilding = true
            try db.scan(bucket) { token, m in
                let id = m.s("id")
                try require(!id.isEmpty && !contains(id), "Invalid history index")
                index(id, Self.header(m, token, chat.ref(m).uid, appendToPage(id)))
                order.append(id)
            }
            changedPages = Set(pages.keys)
        }
        let lookup = headers
        order.sort { lookup[$0]!.ts < lookup[$1]!.ts }
    }
    func get(_ id: String) throws -> J? {
        guard let h = headers[id] else { return nil }
        if let m = writes[id] { return m }
        if let cached = cache.object(forKey: id as NSString) { return cached.item }
        guard let store else { throw EchoError("History unavailable") }
        let m: J
        do {
            m = try store.required(bucket, h.token)
            try require(m.s("id") == id, "Invalid message record")
        } catch { throw StorageFailure(cause: error) }
        cache.setObject(
            Cached(m), forKey: id as NSString, cost: m.j("file").s("thumb").utf8.count + m.s("text").utf8.count)
        return m
    }
    func put(_ m: J, _ uid: String) {
        let id = m.s("id")
        let old = headers[id]
        let h = Self.header(m, old?.token ?? randomBytes(16).hex, uid, old?.page ?? appendToPage(id))
        if old != h { changedPages.insert(h.page) }
        if old == nil {
            var low = 0
            var high = count
            if let last = order.last, headers[last]!.ts <= h.ts { low = high }
            while low < high {
                let mid = (low + high) / 2
                if headers[order[mid]]!.ts <= h.ts { low = mid + 1 } else { high = mid }
            }
            order.insert(id, at: low)
            let position = low
            undo.append { [unowned self] in
                order.remove(at: position)
                pages[h.page]!.removeLast()
            }
        }
        undo.append { [unowned self] in index(id, old) }
        index(id, h)
        if writes[id] == nil { writeOrder.append(id) }
        writes[id] = m
        cache.removeObject(forKey: id as NSString)
    }
    func remove(_ id: String) {
        guard let old = headers[id], let position = order.firstIndex(of: id) else { return }
        let offset = pages[old.page]!.firstIndex(of: id)!
        pages[old.page]!.remove(at: offset)
        changedPages.insert(old.page)
        order.remove(at: position)
        undo.append { [unowned self] in
            order.insert(id, at: position)
            pages[old.page]!.insert(id, at: offset)
            index(id, old)
        }
        index(id, nil)
        cache.removeObject(forKey: id as NSString)
        writes[id] = nil
        removals.insert(old.token)
    }
    func save(_ db: Store) throws {
        for token in removals { try db.delete(bucket, token) }
        // Preserve insertion order for messages with identical timestamps.
        for id in writeOrder {
            if let m = writes[id], let h = headers[id] { try db.put(bucket, h.token, m) }
        }
        if rebuilding { try db.delete(indexBucket) }
        let encoder = JSONEncoder()
        for page in changedPages.sorted() {
            let ids = pages[page]!
            if ids.isEmpty {
                try db.delete(indexBucket, String(page))
            } else {
                let block = Page(ids, ids.map { headers[$0]! })
                try db.putData(indexBucket, String(page), encoder.encode(block))
            }
        }
    }
    func finish(rollback: Bool = false) {
        if rollback { for revert in undo.reversed() { revert() } }
        for page in changedPages where pages[page]?.isEmpty == true { pages[page] = nil }
        if pages[tail] == nil { tail = pages.keys.max() ?? 0 }
        rebuilding = false
        changedPages = []
        undo = []
        writes = [:]
        writeOrder = []
        removals = []
    }
}

extension Entry {
    func put(_ message: J) { history.put(message, ref(message).uid) }
    func importMessages() {
        let rows = d.rows("messages")
        d["messages"] = nil
        for m in rows where !m.s("id").isEmpty && !history.contains(m.s("id")) { put(m) }
    }
}
