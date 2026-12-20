import Foundation

// One bounded request per session. The delegate runs independently from
// the protocol and file queues, and rejects cross-host redirects.
private final class Transfer: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private let done = DispatchSemaphore(value: 0)
    private var body = B()
    private var ok = false
    func urlSession(
        _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void
    ) { completionHandler(nil) }
    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: B) {
        let limit = dataTask.originalRequest?.httpMethod == "PUT" ? 65536 : Media.maxSize + 16
        if body.count + data.count > limit { dataTask.cancel() } else { body.append(data) }
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        ok = error == nil && (200..<300).contains((task.response as? HTTPURLResponse)?.statusCode ?? 0)
        done.signal()
    }
    func run(_ address: String, _ upload: B? = nil, _ hash: String = "") throws -> B {
        guard let url = URL(string: address), url.scheme == "https", url.port == nil, url.user == nil,
            url.password == nil,
            Media.hosts.contains("https://" + (url.host ?? ""))
        else { throw EchoError("Invalid media server") }
        var request = URLRequest(url: url)
        #if TESTING
            request.url = URL(string: "http://127.0.0.1:17778" + url.path)
        #endif
        if let upload {
            let auth = try Nostr.sign(
                24242, [["t", "upload"], ["x", hash], ["expiration", String(now / 1000 + 600)]], "Upload")
            request.httpMethod = "PUT"
            request.setValue(try "Nostr " + json(auth).b64, forHTTPHeaderField: "Authorization")
            request.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
            request.httpBody = upload
        }
        let config = URLSessionConfiguration.ephemeral
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.urlCache = nil
        config.timeoutIntervalForRequest = 45
        let session = URLSession(configuration: config, delegate: self, delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        session.dataTask(with: request).resume()
        try require(done.wait(timeout: .now() + 120) == .success && ok, "File server unavailable")
        return body
    }
}
enum Media {
    static let hosts = ["https://nostr.download", "https://blossom.yakihonne.com"]
    static let maxSize = 20 * 1_048_576
    static func validate(_ meta: J) throws {
        try require(
            meta.s("x").utf8.count == 64 && meta.s("x").unhex.count == 32 && meta.bin("k").count == 32
                && meta.bin("iv").count == 12 && (0...maxSize).contains(meta.i("size")), "Invalid attachment")
    }
    static func upload(_ data: B, _ fields: J) throws -> J {
        try require(data.count <= maxSize, "Maximum file size is 20 MB")
        let key = randomBytes(32)
        let iv = randomBytes(12)
        let cipher = try key.seal(data, iv)
        let hash = cipher.sha.hex
        var urls = [String]()
        for host in hosts {
            if let response = try? object(Transfer().run(host + "/upload", cipher, hash)),
                response.s("sha256", hash) == hash
            {
                urls.append(response.s("url", host + "/" + hash))
                if cipher.count > 1_048_576 { break }
            }
        }
        try require(!urls.isEmpty, "Upload failed")
        return fields.only("w", "h", "thumb", "dur", "voice").plus([
            "x": hash, "k": key.b64, "iv": iv.b64, "size": data.count, "urls": urls,
            "name": fields.s("name", "file"), "mime": fields.s("mime", "application/octet-stream"),
        ])
    }
    static func download(_ meta: J) throws -> B {
        try validate(meta)
        var tried = Set<String>()
        for url in Array(meta.strings("urls").prefix(4)) + hosts.map({ $0 + "/" + meta.s("x") })
        where tried.insert(url).inserted {
            if let data = try? Transfer().run(url), data.sha.hex == meta.s("x"), data.count == meta.i("size") + 16 {
                return try meta.bin("k").open(data, meta.bin("iv"))
            }
        }
        throw EchoError("Attachment unavailable or corrupted")
    }
}
extension Engine {
    func clearFile(_ item: J) throws {
        let hash = item.j("file").s("x")
        if !hash.isEmpty { try vault.remove("file-" + hash) }
    }
    func transfer(_ action: String, _ p: J, _ result: CheckedContinuation<String, Error>) throws {
        let c = try find(p.s("id"))
        let upload = action == "sendFile"
        var meta = p.j("file")
        if !upload {
            let list = p.b("post") ? c.posts : c.messages
            guard let item = list.first(where: { $0.s("id") == p.s("key") }) else {
                throw EchoError("File unavailable")
            }
            meta = item.j("file")
            try Media.validate(meta)
            let saved = try vault.get("file-" + meta.s("x"))
            if !saved.isEmpty {
                let cached = (try? object(bytes(saved)).s("__u8")) ?? saved
                if cached.un64.count == meta.i("size") {
                    result.resume(returning: cached)
                    return
                }
            }
        }
        let fields = meta
        transfers.async { [self] in
            do {
                let data = try upload ? p.bin("bytes") : Media.download(fields)
                let info = try upload ? Media.upload(data, fields) : fields
                transport.queue.async { [self] in
                    do {
                        try require(!stopped && chats.contains { $0 === c })
                        if upload {
                            try sendPayload(c, ["t": "file", "file": info, "text": p.s("text")])
                            try flush()
                        }
                        try vault.set("file-" + info.s("x"), value: data.b64)
                        result.resume(returning: upload ? "" : data.b64)
                    } catch { result.resume(throwing: error) }
                }
            } catch { result.resume(throwing: error) }
        }
    }
}
