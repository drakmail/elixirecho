import CryptoKit
import Foundation

struct EchoError: LocalizedError {
    let errorDescription: String?
    init(_ message: String) { errorDescription = message }
}
typealias B = Data
func require(_ condition: Bool, _ reason: String = "Invalid protocol data") throws {
    if !condition { throw EchoError(reason) }
}
func bytes(_ s: String) -> B { B(s.utf8) }
func u8(_ n: Int) -> B { B([UInt8(truncatingIfNeeded: n)]) }
func cat(_ items: B...) -> B { items.reduce(into: B()) { $0.append($1) } }
func randomBytes(_ size: Int) -> B {
    var data = B(count: size)
    data.withUnsafeMutableBytes { arc4random_buf($0.baseAddress!, size) }
    return data
}
extension Data {
    var sha: B { B(SHA256.hash(data: self)) }
    var b64: String { base64EncodedString() }
    var url64: String {
        b64.replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(
            of: "=", with: "")
    }
    var string: String { String(decoding: self, as: UTF8.self) }
    var hex: String { map { String(format: "%02x", $0) }.joined() }
    func mac(_ data: B) -> B { B(HMAC<SHA256>.authenticationCode(for: data, using: SymmetricKey(data: self))) }
    func expand(_ info: B, _ size: Int) -> B {
        HKDF<SHA256>.expand(pseudoRandomKey: SymmetricKey(data: self), info: info, outputByteCount: size)
            .withUnsafeBytes { B($0) }
    }
    func echo(_ label: String, _ size: Int = 32) -> B {
        B(count: 32).mac(self).expand(B(("oc/v1/" + label).utf8), size)
    }
    func seal(_ plaintext: B, _ nonce: B, _ aad: B = B()) throws -> B {
        let box = try AES.GCM.seal(
            plaintext, using: SymmetricKey(data: self), nonce: AES.GCM.Nonce(data: nonce), authenticating: aad)
        return box.ciphertext + box.tag
    }
    func open(_ ciphertext: B, _ nonce: B, _ aad: B = B()) throws -> B {
        try require(ciphertext.count >= 16 && nonce.count == 12)
        return try AES.GCM.open(
            AES.GCM.SealedBox(combined: nonce + ciphertext), using: SymmetricKey(data: self), authenticating: aad)
    }
}
extension String {
    var un64: B {
        let s = replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        return B(base64Encoded: s + String(repeating: "=", count: (4 - s.utf8.count % 4) % 4)) ?? B()
    }
    var unhex: B {
        let a = Array(utf8)
        guard a.count % 2 == 0 else { return B() }
        var result = B()
        for i in stride(from: 0, to: a.count, by: 2) {
            guard let n = UInt8(String(decoding: a[i...i + 1], as: UTF8.self), radix: 16) else { return B() }
            result.append(n)
        }
        return result
    }
}
