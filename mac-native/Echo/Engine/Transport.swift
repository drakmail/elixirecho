import Foundation

/// Relay callbacks and protocol state run on one serial dispatch queue.
final class Transport: NSObject, URLSessionWebSocketDelegate, URLSessionDataDelegate, @unchecked Sendable {
    let queue = DispatchQueue(label: "org.elixirecho.protocol", qos: .userInitiated)
    var emit: ((String, Int, String) -> Void)?
    var canRead: (() -> Bool)?
    private var paused = Set<Int>()
    private var sockets = [Int: URLSessionWebSocketTask]()

    private lazy var session: URLSession = {
        let queue = OperationQueue()
        queue.maxConcurrentOperationCount = 1
        queue.underlyingQueue = self.queue
        let config = URLSessionConfiguration.ephemeral
        config.urlCache = nil
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.timeoutIntervalForRequest = 50
        return URLSession(configuration: config, delegate: self, delegateQueue: queue)
    }()

    func stop() {
        session.invalidateAndCancel()
        emit = nil
        canRead = nil
        paused.removeAll()
        sockets.removeAll()
    }

    func connect(_ id: Int, to address: String) throws {
        guard let url = URL(string: address) else { throw EchoError("Invalid relay") }
        var allowed = url.scheme == "wss"
        #if TESTING
            allowed = url.host == "127.0.0.1" && url.scheme == "ws"
        #endif
        guard allowed else { throw EchoError("Unavailable relay") }
        let task = session.webSocketTask(with: url)
        task.maximumMessageSize = 2 * 1024 * 1024
        sockets[id] = task
        task.resume()
    }

    func send(_ id: Int, _ text: String) {
        guard let task = sockets[id] else { return }
        task.send(.string(text)) { [weak self] error in
            if error != nil && self?.sockets[id] === task { self?.close(id) }
        }
    }
    func close(_ id: Int) {
        guard let task = sockets.removeValue(forKey: id) else { return }
        paused.remove(id)
        task.cancel(with: .goingAway, reason: nil)
        emit?("close", id, "")
    }
    // Keep at most one outstanding receive per relay. Let WebSocket flow
    // control handle bursts while the protocol queue commits its next batch.
    func resumeReading() {
        guard !paused.isEmpty && canRead?() != false else { return }
        let ids = paused
        paused.removeAll()
        for id in ids { receive(id) }
    }
    private func receive(_ id: Int) {
        guard let task = sockets[id] else { return }
        if canRead?() == false {
            paused.insert(id)
            return
        }
        task.receive { [weak self] result in
            guard let self, sockets[id] === task else { return }
            if case .success(.string(let text)) = result {
                emit?("message", id, text)
                receive(id)
            } else {
                close(id)
            }
        }
    }
    func urlSession(
        _ session: URLSession, webSocketTask task: URLSessionWebSocketTask,
        didOpenWithProtocol protocolName: String?
    ) {
        guard let id = sockets.first(where: { $0.value === task })?.key else { return }
        emit?("open", id, "")
        receive(id)
    }
    func urlSession(
        _ session: URLSession, webSocketTask task: URLSessionWebSocketTask,
        didCloseWith closeCode: URLSessionWebSocketTask.CloseCode, reason: Data?
    ) {
        if let id = sockets.first(where: { $0.value === task })?.key { close(id) }
    }
    func urlSession(
        _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void
    ) {
        completionHandler(nil)
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if let id = sockets.first(where: { $0.value === task })?.key { close(id) }
    }
}
