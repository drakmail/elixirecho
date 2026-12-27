import Foundation

/// Relay callbacks and protocol state run on one serial dispatch queue.
final class Transport: NSObject, URLSessionWebSocketDelegate, URLSessionDataDelegate, @unchecked Sendable {
    let queue = DispatchQueue(label: "org.elixirecho.protocol", qos: .userInitiated)
    var emit: ((String, Int, String) -> Void)?
    var canRead: (() -> Bool)?
    private var paused = Set<Int>()
    private var opening = Set<Int>()
    private var sockets = [Int: URLSessionWebSocketTask]()

    private var torRelays = [Int: TorRelay]()
    private var directSession: URLSession?
    private var session: URLSession {
        if let directSession { return directSession }
        let queue = OperationQueue()
        queue.maxConcurrentOperationCount = 1
        queue.underlyingQueue = self.queue
        let config = URLSessionConfiguration.ephemeral
        config.urlCache = nil
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.timeoutIntervalForRequest = 50
        let created = URLSession(configuration: config, delegate: self, delegateQueue: queue)
        directSession = created
        return created
    }

    func reset() {
        for relay in torRelays.values { relay.close() }
        torRelays.removeAll()
        directSession?.invalidateAndCancel()
        directSession = nil
        opening.removeAll()
        paused.removeAll()
        sockets.removeAll()
    }

    func connect(_ id: Int, host: String, via route: NetworkRoute) throws {
        if case .tor(let client) = route {
            let relay = TorRelay(queue: queue) { [weak self] type, text in
                guard let self else { return }
                if type == "close" {
                    close(id)
                } else {
                    emit?(type, id, text)
                    receive(id)
                }
            }
            torRelays[id] = relay
            relay.connect(host, via: client)
            return
        }
        guard Engine.hosts.contains(host) else { throw EchoError("Unavailable relay") }
        #if TESTING
            let address = "ws://127.0.0.1:17777/" + host
        #else
            let address = "wss://" + host
        #endif
        guard let url = URL(string: address) else { throw EchoError("Invalid relay") }
        let task = session.webSocketTask(with: url)
        task.maximumMessageSize = 2 * 1024 * 1024
        opening.insert(id)
        sockets[id] = task
        task.resume()
        queue.asyncAfter(deadline: .now() + 12) { [weak self, weak task] in
            guard let self, let task, sockets[id] === task, opening.contains(id) else { return }
            close(id)
        }
    }

    func send(_ id: Int, _ text: String) {
        if let relay = torRelays[id] { return relay.send(text) }
        guard let task = sockets[id] else { return }
        task.send(.string(text)) { [weak self] error in
            if error != nil && self?.sockets[id] === task { self?.close(id) }
        }
    }
    func close(_ id: Int) {
        opening.remove(id)
        paused.remove(id)
        if let relay = torRelays.removeValue(forKey: id) {
            relay.close()
        } else if let task = sockets.removeValue(forKey: id) {
            task.cancel(with: .goingAway, reason: nil)
        } else {
            return
        }
        emit?("close", id, "")
    }
    // Keep at most one outstanding receive per relay. Let WebSocket flow
    // control handle bursts while the protocol queue commits its next batch.
    func resumeReading() {
        guard !paused.isEmpty && canRead?() != false else { return }
        let ids = paused
        opening.removeAll()
        paused.removeAll()
        for id in ids { receive(id) }
    }
    private func receive(_ id: Int) {
        if canRead?() == false {
            paused.insert(id)
            return
        }
        if let relay = torRelays[id] { return relay.receive() }
        guard let task = sockets[id] else { return }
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
        opening.remove(id)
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
