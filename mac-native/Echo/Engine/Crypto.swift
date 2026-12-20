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
    func derive(_ label: String, _ context: B = B(), _ size: Int = 32) -> B {
        expand(u16(size) + labeled(label, context), size)
    }
    func echo(_ label: String, _ size: Int = 32) -> B {
        zeros.mac(self).expand(B(("oc/v1/" + label).utf8), size)
    }
    func shake(_ count: Int) -> B {
        var result = [UInt8](repeating: 0, count: count)
        shake256(&result, count, [UInt8](self), self.count)
        return B(result)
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
let zeros = B(count: 32)
func labeled(_ label: String, _ data: B) -> B { bytes("MLS 1.0 " + label).vec + data.vec }

enum Suite: Int, Codable {
    case classic = 0xf013
    case pq = 0xf017
    var length: Int { self == .pq ? 32 : 16 }
    var publicSize: Int { self == .pq ? 1952 : 32 }
    func keys() throws -> (B, B) {
        if self == .classic {
            let sk = Curve25519.Signing.PrivateKey()
            return (sk.publicKey.rawRepresentation, sk.rawRepresentation)
        }
        var pk = [UInt8](repeating: 0, count: 1952)
        var sk = [UInt8](repeating: 0, count: 4032)
        try require(PQCLEAN_MLDSA65_CLEAN_crypto_sign_keypair(&pk, &sk) == 0)
        return (B(pk), B(sk))
    }
    func sign(_ key: B, _ data: B) throws -> B {
        if self == .classic {
            return try Curve25519.Signing.PrivateKey(rawRepresentation: key).signature(for: data)
        }
        try require(key.count == 4032)
        var sig = [UInt8](repeating: 0, count: 3309)
        var length = 0
        try require(
            PQCLEAN_MLDSA65_CLEAN_crypto_sign_signature(&sig, &length, [UInt8](data), data.count, [UInt8](key)) == 0
                && length == 3309)
        return B(sig)
    }
    func verify(_ key: B, _ data: B, _ sig: B) throws {
        try require(key.count == publicSize)
        if self == .classic {
            try require(Curve25519.Signing.PublicKey(rawRepresentation: key).isValidSignature(sig, for: data))
        } else {
            try require(
                sig.count == 3309
                    && PQCLEAN_MLDSA65_CLEAN_crypto_sign_verify(
                        [UInt8](sig), sig.count, [UInt8](data), data.count, [UInt8](key)) == 0,
                "Invalid ML-DSA signature")
        }
    }

    // RFC 9180, base mode, single-shot, with Echo's X-Wing KEM identifier.
    func hpke(_ shared: B, _ info: B) -> (B, B) {
        let prefix = cat(bytes("HPKE-v1HPKE"), u16(0x647a), u16(1), u16(self == .pq ? 2 : 1))
        let context = cat(
            B([0]), zeros.mac(prefix + bytes("psk_id_hash")), zeros.mac(cat(prefix, bytes("info_hash"), info)))
        let secret = shared.mac(prefix + bytes("secret"))
        func expand(_ label: String, _ count: Int) -> B {
            secret.expand(cat(u16(count), prefix, bytes(label), context), count)
        }
        return (expand("key", length), expand("base_nonce", 12))
    }
    func wrap(_ pub: B, _ info: B, _ plain: B) throws -> B {
        let (enc, ss) = try Wing.encapsulate(pub)
        let (key, nonce) = hpke(ss, info)
        return try enc.vec + key.seal(plain, nonce).vec
    }
    func unwrap(_ seed: B, _ info: B, _ enc: B, _ cipher: B) throws -> B {
        let ss = try Wing(seed).decapsulate(enc)
        let (key, nonce) = hpke(ss, info)
        return try key.open(cipher, nonce)
    }
}

// X-Wing: ML-KEM-768 (PQClean) and X25519 (CryptoKit).
struct Wing {
    typealias X = Curve25519.KeyAgreement
    let x: X.PrivateKey
    let pk: B
    private let sk: [UInt8]
    init(_ seed: B) throws {
        try require(seed.count == 32)
        let expanded = seed.shake(96)
        x = try X.PrivateKey(rawRepresentation: expanded.suffix(32))
        var p = [UInt8](repeating: 0, count: 1184)
        var s = [UInt8](repeating: 0, count: 2400)
        try require(PQCLEAN_MLKEM768_CLEAN_crypto_kem_keypair_derand(&p, &s, [UInt8](expanded.prefix(64))) == 0)
        pk = B(p) + x.publicKey.rawRepresentation
        sk = s
    }
    private static func combine(_ ml: [UInt8], _ x: X.PrivateKey, _ other: B, _ ct: B, _ pk: B) throws -> B {
        let dh = try x.sharedSecretFromKeyAgreement(with: X.PublicKey(rawRepresentation: other))
        let input = cat(B(ml), dh.withUnsafeBytes { B($0) }, ct, pk, B([92, 46, 47, 47, 94, 92]))
        var out = [UInt8](repeating: 0, count: 32)
        sha3_256(&out, [UInt8](input), input.count)
        return B(out)
    }
    static func encapsulate(_ key: B) throws -> (B, B) {
        try require(key.count == 1216)
        let p = [UInt8](key.prefix(1184))
        // ML-KEM encapsulation key modulus check (FIPS 203 §7.2).
        for i in stride(from: 0, to: 1152, by: 3) {
            try require(
                Int(p[i]) + 256 * Int(p[i + 1] & 15) < 3329 && Int(p[i + 1] >> 4) + 16 * Int(p[i + 2]) < 3329)
        }
        var ct = [UInt8](repeating: 0, count: 1088)
        var ss = [UInt8](repeating: 0, count: 32)
        try require(PQCLEAN_MLKEM768_CLEAN_crypto_kem_enc(&ct, &ss, p) == 0)
        let x = X.PrivateKey()
        let other = key.suffix(32)
        return try (
            B(ct) + x.publicKey.rawRepresentation, combine(ss, x, other, x.publicKey.rawRepresentation, other)
        )
    }
    func decapsulate(_ enc: B) throws -> B {
        try require(enc.count == 1120)
        var ss = [UInt8](repeating: 0, count: 32)
        try require(PQCLEAN_MLKEM768_CLEAN_crypto_kem_dec(&ss, [UInt8](enc.prefix(1088)), sk) == 0)
        return try Self.combine(ss, x, enc.suffix(32), enc.suffix(32), x.publicKey.rawRepresentation)
    }
}
