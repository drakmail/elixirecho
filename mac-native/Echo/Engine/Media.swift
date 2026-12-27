import Foundation

// One bounded request per session. The delegate runs independently from
// the protocol and file queues, and rejects cross-host redirects.
private final class Transfer: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    // Cancellation can arrive before a suspended task has a continuation.
    private let lock = NSLock()
    private var active: URLSessionDataTask?
    private var completion: CheckedContinuation<B, Error>?
    private var body = B()
    private var limit = 0
    private var progress: (@Sendable (Int) -> Void)?
    private var lastProgress = 0
    private func update(_ count: Int, _ total: Int) {
        guard total > 0 else { return }
        let percent = min(100, count * 100 / total)
        if percent >= lastProgress + 2 {
            lastProgress = percent
            progress?(percent)
        }
    }
    func urlSession(
        _ session: URLSession, task: URLSessionTask, didSendBodyData bytesSent: Int64,
        totalBytesSent: Int64, totalBytesExpectedToSend: Int64
    ) {
        update(Int(totalBytesSent), Int(totalBytesExpectedToSend))
    }
    func urlSession(
        _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void
    ) { completionHandler(nil) }
    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: B) {
        if dataTask.originalRequest?.httpMethod != "PUT" { update(body.count + data.count, limit) }
        if body.count + data.count > limit { dataTask.cancel() } else { body.append(data) }
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        lock.withLock { active = nil }
        if error == nil && (200..<300).contains((task.response as? HTTPURLResponse)?.statusCode ?? 0) {
            completion?.resume(returning: body)
        } else {
            completion?.resume(throwing: error ?? EchoError("File server unavailable"))
        }
        completion = nil
    }
    func run(
        _ route: NetworkRoute, _ address: String, _ upload: B? = nil, _ hash: String = "", expected: Int = 65536,
        progress: (@Sendable (Int) -> Void)? = nil
    ) async throws -> B {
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
        if case .tor(let session) = route {
            guard let host = url.host, let parts = URLComponents(url: url, resolvingAgainstBaseURL: false)
            else { throw EchoError("Invalid media server") }
            let path =
                (parts.percentEncodedPath.isEmpty ? "/" : parts.percentEncodedPath)
                + (parts.percentEncodedQuery.map { "?" + $0 } ?? "")
            let operation = TorOperation()
            let monitor = progress.map { report in
                Task {
                    var previous = 0
                    while !Task.isCancelled {
                        let value = Int(operation.progress())
                        if value > previous {
                            report(value)
                            previous = value
                        }
                        try? await Task.sleep(for: .milliseconds(200))
                    }
                }
            }
            defer { monitor?.cancel() }
            return try await withTaskCancellationHandler {
                try Task.checkCancellation()
                return try await session.request(
                    host: host, path: path, upload: upload,
                    authorization: request.value(forHTTPHeaderField: "Authorization") ?? "",
                    limit: UInt32(expected), operation: operation)
            } onCancel: {
                operation.cancel()
            }
        }
        let config = URLSessionConfiguration.ephemeral
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.urlCache = nil
        config.timeoutIntervalForRequest = 45
        config.timeoutIntervalForResource = 120
        limit = expected
        self.progress = progress
        let session = URLSession(configuration: config, delegate: self, delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        let task = session.dataTask(with: request)
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                lock.withLock {
                    if Task.isCancelled {
                        continuation.resume(throwing: CancellationError())
                        return
                    }
                    completion = continuation
                    active = task
                    task.resume()
                }
            }
        } onCancel: {
            self.lock.withLock { self.active?.cancel() }
        }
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
    static func upload(_ data: B, _ fields: J, via route: NetworkRoute, progress: (@Sendable (Int) -> Void)? = nil)
        async throws -> J
    {
        try require(data.count <= maxSize, "Maximum file size is 20 MB")
        let key = randomBytes(32)
        let iv = randomBytes(12)
        let cipher = try key.seal(data, iv)
        let hash = cipher.sha.hex
        var urls = [String]()
        for host in hosts {
            try Task.checkCancellation()
            if let response = try? await object(
                Transfer().run(route, host + "/upload", cipher, hash, progress: progress)),
                response.s("sha256", hash) == hash
            {
                urls.append(response.s("url", host + "/" + hash))
                if cipher.count > 1_048_576 { break }
            }
        }
        try Task.checkCancellation()
        try require(!urls.isEmpty, "Upload failed")
        return fields.only("w", "h", "thumb", "dur", "voice").plus([
            "x": hash, "k": key.b64, "iv": iv.b64, "size": data.count, "urls": urls,
            "name": fields.s("name", "file"), "mime": fields.s("mime", "application/octet-stream"),
        ])
    }
    static func download(_ meta: J, via route: NetworkRoute, progress: (@Sendable (Int) -> Void)? = nil)
        async throws -> B
    {
        try validate(meta)
        var tried = Set<String>()
        for url in Array(meta.strings("urls").prefix(4)) + hosts.map({ $0 + "/" + meta.s("x") })
        where tried.insert(url).inserted {
            try Task.checkCancellation()
            if let data = try? await Transfer().run(route, url, expected: meta.i("size") + 16, progress: progress),
                data.sha.hex == meta.s("x"), data.count == meta.i("size") + 16
            {
                return try meta.bin("k").open(data, meta.bin("iv"))
            }
        }
        try Task.checkCancellation()
        throw EchoError("Attachment unavailable or corrupted")
    }
}
extension Engine {
    @discardableResult
    func transferTask<T>(
        _ run: @escaping @Sendable () async throws -> T, _ finish: @escaping (Result<T, Error>) -> Void
    ) -> UUID {
        let id = UUID()
        transferTasks[id] = Task.detached(priority: .utility) { [self] in
            let result: Result<T, Error>
            do {
                let output = try await run()
                try Task.checkCancellation()
                result = .success(output)
            } catch { result = .failure(error) }
            transport.queue.async { [self] in
                let cancelled = transferTasks.removeValue(forKey: id)?.isCancelled == true
                finish(cancelled ? .failure(CancellationError()) : result)
            }
        }
        return id
    }
    func clearFile(_ item: J) throws {
        let hash = item.j("file").s("x")
        if !hash.isEmpty {
            afterCommit.append { [weak self] in
                do { try self?.vault.removeCache(hash) } catch { self?.report(error) }
            }
        }
    }
    func transfer(_ action: String, _ p: J, _ result: CheckedContinuation<String, Error>) throws {
        let c = try find(p.s("id"))
        let chat = c.id
        try require(fileTasks[chat] == nil && fileTasks.count < 6, "Another transfer is in progress")
        let upload = action == "sendFile"
        let forward = action == "forward"
        let meta: J
        if upload {
            meta = p.j("file")
        } else {
            let item = try p.b("post") ? c.posts.first { $0.s("id") == p.s("key") } : c.history.get(p.s("key"))
            guard let item else { throw EchoError("File unavailable") }
            if forward { try require(forwardable(item) && !c.d.j("strict").b("active")) }
            meta = item.j("file")
            try Media.validate(meta)
            if !forward, let cached = try? vault.cached(meta.s("x")), cached.count == meta.i("size") {
                result.resume(returning: cached.b64)
                return
            }
        }
        try checkNetwork(c)
        if forward { try checkNetwork(find(p.s("to"))) }
        guard let route = routeForNetwork else { throw EchoError(tr("network.starting")) }
        func progressEvent(_ value: Int) { event("progress", chat + ":" + String(value)) }
        progressEvent(0)
        let progress: @Sendable (Int) -> Void = { [weak self] percent in
            self?.transport.queue.async { [weak self] in
                guard let self, fileTasks[chat] != nil && !stopped else { return }
                event("progress", chat + ":" + String(percent))
            }
        }
        fileTasks[chat] = transferTask({
            let data = upload ? p.bin("bytes") : try await Media.download(meta, via: route, progress: progress)
            let info = upload || forward ? try await Media.upload(data, meta, via: route, progress: progress) : meta
            return (data, info)
        }) { [self] outcome in
            fileTasks[chat] = nil
            progressEvent(-1)
            do {
                let (data, info) = try outcome.get()
                try require(!stopped && onNetwork(c) && chats.contains { $0 === c })
                if !upload {
                    let current =
                        try p.b("post") ? c.posts.first { $0.s("id") == p.s("key") } : c.history.get(p.s("key"))
                    try require(current?.j("file").s("x") == meta.s("x"), "Attachment no longer available")
                }
                if upload {
                    try transaction {
                        let reply = try replyFields(c, p.s("key"))
                        try sendPayload(c, reply.plus(["t": "file", "file": info, "text": p.s("text")]))
                    }
                } else if forward {
                    try transaction { try execute(action, p, forwarded: info) }
                }
                // A failed cache write must not cause a second send.
                do { try vault.cache(info.s("x"), data) } catch { report(error) }
                result.resume(returning: upload || forward ? "" : data.b64)
            } catch { result.resume(throwing: error) }
        }
    }
}
