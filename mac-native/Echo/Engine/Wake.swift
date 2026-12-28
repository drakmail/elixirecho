import CryptoKit
import Foundation

/// Content-free Web Push wakeups for a peer that opted in via Echo.
/// No credentials, cookies or redirects are shared with the rest of the app.
private final class WakeDelegate: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    func urlSession(
        _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void
    ) { completionHandler(nil) }
}
enum Wake {
    static func encrypted(_ target: J) throws -> B {
        let remote = target.bin("k")
        let auth = target.bin("a")
        try require(remote.count == 65 && auth.count == 16)
        let sk = P256.KeyAgreement.PrivateKey()
        let pub = sk.publicKey.x963Representation
        let dh = try sk.sharedSecretFromKeyAgreement(with: P256.KeyAgreement.PublicKey(x963Representation: remote))
        let ikm = auth.mac(dh.withUnsafeBytes { B($0) }).expand(cat(bytes("WebPush: info\0"), remote, pub), 32)
        let salt = randomBytes(16)
        let prk = salt.mac(ikm)
        let key = prk.expand(bytes("Content-Encoding: aes128gcm\0"), 16)
        let nonce = prk.expand(bytes("Content-Encoding: nonce\0"), 12)
        return try cat(salt, B([0, 0, 16, 0]), u8(65), pub, key.seal(bytes("{\"c\":0}") + u8(2), nonce))
    }
    static func request(_ target: J, _ ttl: Int) throws -> URLRequest {
        let address = target.s("e")
        guard address.utf8.count <= 1000, let url = URL(string: address), let host = url.host,
            url.scheme == "https",
            url.user == nil, url.password == nil, url.port == nil
        else { throw EchoError("Invalid push endpoint") }
        let sk = try P256.Signing.PrivateKey(rawRepresentation: target.j("vk").bin("d"))
        try require(sk.publicKey.x963Representation.url64 == target.s("vp"))
        let header = try json(["typ": "JWT", "alg": "ES256"]).url64
        let claims = try json(
            ["aud": "https://" + host, "exp": now / 1000 + 43200, "sub": "mailto:push@echo.invalid"] as J
        ).url64
        let token = header + "." + claims
        let signature = try sk.signature(for: bytes(token)).rawRepresentation.url64
        let auth = "vapid t=" + token + "." + signature + ", k=" + target.s("vp")
        var req = URLRequest(url: url, timeoutInterval: 15)
        req.httpMethod = "POST"
        if ["ntfy.sh", "push.murena.com", "updates.push.services.mozilla.com"].contains(host) {
            req.setValue(auth, forHTTPHeaderField: "Authorization")
            req.setValue(String(ttl), forHTTPHeaderField: "TTL")
            req.setValue("high", forHTTPHeaderField: "Urgency")
            if host != "updates.push.services.mozilla.com" {
                req.setValue("aes128gcm", forHTTPHeaderField: "Content-Encoding")
                req.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
                req.httpBody = try encrypted(target)
            }
        } else {
            let forward = "https://elixirecho.org/push"
            try require(
                target.s("via") == forward
                    && (host == "fcm.googleapis.com" || host.hasSuffix(".push.apple.com")
                        || host.hasSuffix(".notify.windows.com"))
            )
            req.url = URL(string: forward)
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.httpBody = try json(
                ["endpoint": address, "authorization": auth, "ttl": ttl, "urgency": "high"] as J)
        }
        return req
    }
}
extension Engine {
    func sendWake(_ target: J, ttl: Int = 86400) {
        #if !TESTING
            guard !tor, !stopped, let req = try? Wake.request(target, ttl) else { return }
            if wakeSession == nil {
                let config = URLSessionConfiguration.ephemeral
                config.httpCookieStorage = nil
                config.urlCredentialStorage = nil
                config.urlCache = nil
                wakeSession = URLSession(configuration: config, delegate: WakeDelegate(), delegateQueue: nil)
            }
            wakeSession?.dataTask(with: req).resume()
        #endif
    }
    func notifyPeers(_ item: J) {
        guard !tor, !item.s("message").isEmpty, let c = try? find(item.s("chat")), onNetwork(c),
            !c.d.j("strict").b("active"),
            !c.closed, !c.d.b("blocked")
        else { return }
        for row in c.members where row.s("key") != c.mine {
            let key = row.s("key")
            let slot = c.id + ":" + key
            let target = c.d.j("pushTargets").j(key)
            guard !target.isEmpty, (lastWake[slot] ?? 0) < now - 30000 else { continue }
            lastWake[slot] = now
            sendWake(target)
        }
    }
}
