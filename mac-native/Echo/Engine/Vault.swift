import CommonCrypto
import CryptoKit
import Darwin
import Foundation
import Security

/// Called exclusively on the protocol queue. The record name is authenticated with its contents.
final class Vault {
    let directory: URL
    /// The profile of versions with their own MLS. Nothing here can read its chats.
    private let old: URL
    private let deviceKey: () throws -> SymmetricKey
    private var key: SymmetricKey?
    private var ring: URL { directory.appendingPathComponent("key.v1") }
    var protected: Bool { FileManager.default.fileExists(atPath: ring.path) }

    init(
        directory: URL = URL.applicationSupportDirectory.appendingPathComponent("Echo"),
        deviceKey: @escaping () throws -> SymmetricKey = Vault.keychainKey
    ) {
        self.directory = directory
        old = directory.deletingLastPathComponent().appendingPathComponent("EchoMac")
        self.deviceKey = deviceKey
    }

    private var lockFD: Int32 = -1

    var outdated: Bool {
        let fm = FileManager.default
        return fm.fileExists(atPath: old.path) && !fm.fileExists(atPath: directory.path)
    }
    /// Only after the person has agreed.
    func discardOld() throws {
        guard outdated else { return }
        // The old version may still be running.
        let fd = try lock(old)
        defer { close(fd) }
        try FileManager.default.removeItem(at: old)
    }

    func acquire() throws {
        guard lockFD < 0 else { return }
        try FileManager.default.createDirectory(
            at: directory, withIntermediateDirectories: true,
            attributes: [.posixPermissions: 0o700])
        lockFD = try lock(directory)
    }
    private func lock(_ directory: URL) throws -> Int32 {
        let fd = open(directory.appendingPathComponent(".profile.lock").path, O_CREAT | O_RDWR | O_CLOEXEC, 0o600)
        guard fd >= 0 else { throw EchoError("Cannot open profile lock") }
        guard flock(fd, LOCK_EX | LOCK_NB) == 0 else {
            close(fd)
            throw EchoError("Echo profile already in use")
        }
        return fd
    }
    func release() {
        key = nil
        if lockFD >= 0 {
            close(lockFD)
            lockFD = -1
        }
    }
    deinit { release() }
    func storageKey() throws -> SymmetricKey {
        try require(lockFD >= 0, "Profile not locked")
        return try currentKey()
    }

    private static func keychainKey() throws -> SymmetricKey {
        let bundleID = Bundle.main.bundleIdentifier ?? "org.elixirecho.mac"
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: bundleID + ".vault",
            kSecAttrAccount as String: "EchoMac-v1", kSecAttrSynchronizable as String: false,
        ]
        var read = query
        read[kSecReturnData as String] = true
        var item: CFTypeRef?
        let status = SecItemCopyMatching(read as CFDictionary, &item)
        if status == errSecSuccess, let bytes = item as? Data, bytes.count == 32 {
            return SymmetricKey(data: bytes)
        }
        guard status == errSecItemNotFound else { throw EchoError("Keychain unavailable (\(status))") }
        let key = SymmetricKey(size: .bits256)
        var add = query
        add[kSecValueData as String] = key.withUnsafeBytes { Data($0) }
        add[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        let result = SecItemAdd(add as CFDictionary, nil)
        guard result == errSecSuccess else { throw EchoError("Cannot save the key in Keychain (\(result))") }
        return key
    }

    private func derivedKey(_ pass: String, salt: Data) throws -> SymmetricKey {
        var output = [UInt8](repeating: 0, count: 32)
        let status = salt.withUnsafeBytes { buffer in
            CCKeyDerivationPBKDF(
                CCPBKDFAlgorithm(kCCPBKDF2), pass, pass.utf8.count,
                buffer.bindMemory(to: UInt8.self).baseAddress, salt.count,
                CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256), 600000, &output, 32)
        }
        guard status == kCCSuccess else { throw EchoError("Could not derive a key") }
        return SymmetricKey(data: output)
    }

    func unlock(_ pass: String) throws {
        let wrapped = try Data(contentsOf: ring)
        guard wrapped.count == 16 + 12 + 32 + 16 else { throw EchoError("Invalid key file") }
        let box = try AES.GCM.SealedBox(combined: wrapped.dropFirst(16))
        let kek = try derivedKey(pass, salt: wrapped.prefix(16))
        guard let raw = try? AES.GCM.open(box, using: kek) else { throw EchoError("Wrong passphrase") }
        key = SymmetricKey(data: raw)
    }

    private var wrappedKey: URL { directory.appendingPathComponent("device.v1") }
    private func currentKey() throws -> SymmetricKey {
        if let key { return key }
        guard !protected else { throw EchoError("Locked") }
        let device = try deviceKey()
        let raw: Data
        if FileManager.default.fileExists(atPath: wrappedKey.path) {
            let box = try AES.GCM.SealedBox(combined: Data(contentsOf: wrappedKey))
            raw = try AES.GCM.open(box, using: device)
        } else {
            try FileManager.default.createDirectory(
                at: directory, withIntermediateDirectories: true,
                attributes: [.posixPermissions: 0o700])
            guard
                try FileManager.default.contentsOfDirectory(atPath: directory.path).allSatisfy({
                    !$0.hasSuffix(".echo") && $0 != "history.sqlite"
                })
            else { throw EchoError("Missing vault key") }
            raw = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
            try wrap(raw, with: device, at: wrappedKey)
        }
        let loaded = SymmetricKey(data: raw)
        key = loaded
        return loaded
    }
    private func wrap(_ raw: Data, with key: SymmetricKey, at url: URL, salt: Data = Data()) throws {
        guard let box = try AES.GCM.seal(raw, using: key).combined else { throw EchoError("Encryption failed") }
        try (salt + box).write(to: url, options: .atomic)
    }

    func changePassphrase(old: String, new: String) throws {
        if protected { try unlock(old) }
        let raw = try currentKey().withUnsafeBytes { Data($0) }
        if new.isEmpty {
            try wrap(raw, with: deviceKey(), at: wrappedKey)
            if protected { try FileManager.default.removeItem(at: ring) }
        } else {
            let salt = SymmetricKey(size: .bits128).withUnsafeBytes { Data($0) }
            try wrap(raw, with: derivedKey(new, salt: salt), at: ring, salt: salt)
            if FileManager.default.fileExists(atPath: wrappedKey.path) {
                try FileManager.default.removeItem(at: wrappedKey)
            }
        }
    }

    private func path(for name: String) -> URL {
        let hash = SHA256.hash(data: Data(name.utf8)).map { String(format: "%02x", $0) }.joined()
        return directory.appendingPathComponent(hash + ".echo")
    }
    func get(_ name: String) throws -> String {
        let url = path(for: name)
        guard FileManager.default.fileExists(atPath: url.path) else { return "" }
        let box = try AES.GCM.SealedBox(combined: Data(contentsOf: url))
        let clear = try AES.GCM.open(box, using: currentKey(), authenticating: Data(name.utf8))
        return String(decoding: clear, as: UTF8.self)
    }
    func set(_ name: String, value: String) throws {
        let box = try AES.GCM.seal(Data(value.utf8), using: currentKey(), authenticating: Data(name.utf8))
        guard let combined = box.combined else { throw EchoError("Encryption failed") }
        try combined.write(to: path(for: name), options: .atomic)
    }
    // The disposable cache has its own extension. Never evict profile
    // records during size-based cleanup.
    private func cacheURL(_ hash: String) -> URL {
        path(for: "file-" + hash).deletingPathExtension().appendingPathExtension("blob")
    }
    func cached(_ hash: String) throws -> Data? {
        let url = cacheURL(hash)
        guard FileManager.default.fileExists(atPath: url.path) else { return nil }
        let box = try AES.GCM.SealedBox(combined: Data(contentsOf: url))
        let clear = try AES.GCM.open(box, using: currentKey(), authenticating: bytes("blob/" + hash))
        try? FileManager.default.setAttributes([.modificationDate: Date()], ofItemAtPath: url.path)
        return clear
    }
    func cache(_ hash: String, _ data: Data, limit: Int = 256 * 1_048_576) throws {
        let box = try AES.GCM.seal(data, using: currentKey(), authenticating: bytes("blob/" + hash))
        guard let sealed = box.combined else { throw EchoError("Encryption failed") }
        try sealed.write(to: cacheURL(hash), options: .atomic)
        let fm = FileManager.default
        let keys: Set<URLResourceKey> = [.fileSizeKey, .contentModificationDateKey, .isRegularFileKey]
        let files = try fm.contentsOfDirectory(at: directory, includingPropertiesForKeys: Array(keys))
        var entries = [(URL, Date, Int)]()
        for file in files where file.pathExtension == "blob" {
            let info = try file.resourceValues(forKeys: keys)
            if info.isRegularFile == true {
                entries.append((file, info.contentModificationDate ?? .distantPast, info.fileSize ?? 0))
            }
        }
        var size = entries.reduce(0) { $0 + $1.2 }
        if size > limit {
            for (url, _, bytes) in entries.sorted(by: { $0.1 < $1.1 }) {
                try fm.removeItem(at: url)
                size -= bytes
                if size <= limit { break }
            }
        }
    }
    func removeCache(_ hash: String) throws {
        let url = cacheURL(hash)
        if FileManager.default.fileExists(atPath: url.path) { try FileManager.default.removeItem(at: url) }
    }
}
