import CryptoKit
import Foundation
import SQLite3

/// One connection on the protocol queue. Only opaque local IDs and record
/// kinds are visible to SQLite. A row cannot be moved to another key or chat.
final class Store {
    private var db: OpaquePointer?
    private let key: SymmetricKey
    private var statements = [String: OpaquePointer]()
    #if TESTING
        var failCommit = false
        var changes: Int { Int(sqlite3_total_changes(db)) }
        private(set) var messageReads = 0
    #endif

    init(_ vault: Vault) throws {
        key = try vault.storageKey()
        let path = vault.directory.appendingPathComponent("history.sqlite").path
        let migrated = try !vault.get("sqlite-v1").isEmpty
        let flags = SQLITE_OPEN_READWRITE | (migrated ? 0 : SQLITE_OPEN_CREATE)
        guard sqlite3_open_v2(path, &db, flags, nil) == SQLITE_OK else {
            throw EchoError("Cannot open Echo database. Restore the complete profile before continuing.")
        }
        try run("PRAGMA journal_mode=WAL")
        try run("PRAGMA synchronous=FULL")
        try run("PRAGMA fullfsync=ON")
        try run("PRAGMA temp_store=MEMORY")
        var version = -1
        try run("PRAGMA user_version") { version = Int(sqlite3_column_int($0, 0)) }
        if version == 0 && !migrated {
            try run(
                "CREATE TABLE IF NOT EXISTS records (bucket TEXT, id TEXT, data BLOB NOT NULL, PRIMARY KEY(bucket,id))"
            )
        } else {
            try require(version == 1, "Unsupported or missing Echo database")
            try require(try get("state", "root") != nil, "Missing Echo profile")
        }
    }

    deinit {
        for statement in statements.values { sqlite3_finalize(statement) }
        sqlite3_close_v2(db)
    }

    private func check(_ code: Int32) throws {
        guard code == SQLITE_OK else {
            throw EchoError("Echo database error (\(code)): " + String(cString: sqlite3_errmsg(db)))
        }
    }

    private func run(
        _ sql: String, _ params: [String] = [], data: Data? = nil,
        row: (OpaquePointer) throws -> Void = { _ in }
    ) throws {
        if statements[sql] == nil {
            var stmt: OpaquePointer?
            try check(sqlite3_prepare_v2(db, sql, -1, &stmt, nil))
            statements[sql] = stmt
        }
        guard let stmt = statements[sql] else { throw EchoError("Invalid database statement") }
        defer {
            sqlite3_reset(stmt)
            sqlite3_clear_bindings(stmt)
        }
        let copy = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
        for (i, s) in params.enumerated() {
            try check(sqlite3_bind_text(stmt, Int32(i + 1), s, -1, copy))
        }
        if let data {
            try data.withUnsafeBytes {
                try check(
                    sqlite3_bind_blob64(stmt, Int32(params.count + 1), $0.baseAddress, UInt64($0.count), copy))
            }
        }
        while true {
            let result = sqlite3_step(stmt)
            if result == SQLITE_DONE { break }
            guard result == SQLITE_ROW else {
                try check(result)
                throw EchoError("Database unavailable")
            }
            try row(stmt)
        }
    }

    func transaction(_ body: () throws -> Void) throws {
        try run("BEGIN IMMEDIATE")
        do {
            try body()
            #if TESTING
                if failCommit { throw EchoError("Simulated disk full") }
            #endif
            try run("COMMIT")
        } catch {
            if sqlite3_get_autocommit(db) == 0 { try run("ROLLBACK") }
            throw error
        }
    }
    func finishMigration() throws { try run("PRAGMA user_version=1") }

    func count(_ bucket: String) throws -> Int {
        var count = 0
        try run("SELECT count(*) FROM records WHERE bucket=?", [bucket]) {
            count = Int(sqlite3_column_int64($0, 0))
        }
        return count
    }

    func put(_ bucket: String, _ id: String, _ value: J) throws {
        try putData(bucket, id, json(value))
    }
    func putData(_ bucket: String, _ id: String, _ data: Data) throws {
        let box = try AES.GCM.seal(data, using: key, authenticating: bytes("sqlite-v1/\(bucket)/\(id)"))
        guard let blob = box.combined else { throw EchoError("Encryption failed") }
        try run(
            "INSERT INTO records VALUES (?,?,?) ON CONFLICT(bucket,id) DO UPDATE SET data=excluded.data",
            [bucket, id], data: blob)
    }
    func delete(_ bucket: String, _ id: String? = nil) throws {
        if let id {
            try run("DELETE FROM records WHERE bucket=? AND id=?", [bucket, id])
        } else {
            try run("DELETE FROM records WHERE bucket=?", [bucket])
        }
    }
    func scan(_ bucket: String, _ id: String? = nil, _ visit: (String, J) throws -> Void) throws {
        try scanData(bucket, id) { token, data in try visit(token, object(data)) }
    }
    func scanData(_ bucket: String, _ id: String? = nil, _ visit: (String, Data) throws -> Void) throws {
        let query = "SELECT id,data FROM records WHERE bucket=?" + (id == nil ? " ORDER BY rowid" : " AND id=?")
        try run(query, [bucket] + (id.map { [$0] } ?? [])) { stmt in
            guard let name = sqlite3_column_text(stmt, 0), let ptr = sqlite3_column_blob(stmt, 1)
            else { throw EchoError("Damaged database row") }
            let token = String(cString: name)
            let blob = Data(bytes: ptr, count: Int(sqlite3_column_bytes(stmt, 1)))
            let clear = try AES.GCM.open(
                AES.GCM.SealedBox(combined: blob), using: key,
                authenticating: bytes("sqlite-v1/\(bucket)/\(token)"))
            #if TESTING
                if bucket.hasPrefix("messages/") { messageReads += 1 }
            #endif
            try visit(token, clear)
        }
    }
    func get(_ bucket: String, _ id: String) throws -> J? {
        var value: J?
        try scan(bucket, id) { _, row in value = row }
        return value
    }
    func required(_ bucket: String, _ id: String) throws -> J {
        guard let value = try get(bucket, id) else { throw EchoError("Missing encrypted record") }
        return value
    }
}
