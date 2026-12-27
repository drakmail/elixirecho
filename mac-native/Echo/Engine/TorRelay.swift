import Foundation

/// A route is captured once per transfer, including retries at other file servers.
enum NetworkRoute: Sendable {
    case direct
    case tor(TorSession)
}

/// One outstanding read and one ordered writer per relay. All mutable Swift
/// state lives on the protocol queue, just like URLSession delegate callbacks.
final class TorRelay: @unchecked Sendable {
    private let queue: DispatchQueue
    private let operation = TorOperation()
    private var socket: TorSocket?
    private var output = [String]()
    private var bytes = 0
    private var callback: ((String, String) -> Void)?

    init(queue: DispatchQueue, callback: @escaping (String, String) -> Void) {
        self.queue = queue
        self.callback = callback
    }

    func connect(_ host: String, via client: TorSession) {
        Task { [self] in
            let opened = try? await client.openSocket(host: host, operation: operation)
            queue.async { [self] in
                socket = opened
                callback?(opened == nil ? "close" : "open", "")
            }
        }
    }

    func receive() {
        guard let socket else { return }
        Task { [self] in
            let text = try? await socket.receive()
            queue.async { [self] in callback?(text == nil ? "close" : "message", text ?? "") }
        }
    }

    func send(_ text: String) {
        bytes += text.utf8.count
        guard bytes <= 8 * 1_048_576 && output.count < 256 else {
            callback?("close", "")
            return
        }
        output.append(text)
        if output.count == 1 { writeNext() }
    }

    private func writeNext() {
        guard let text = output.first, let socket else { return }
        Task { [self] in
            do {
                try await socket.send(text: text)
                queue.async { [self] in
                    bytes -= output.removeFirst().utf8.count
                    writeNext()
                }
            } catch {
                queue.async { [self] in callback?("close", "") }
            }
        }
    }

    func close() {
        callback = nil
        operation.cancel()
        socket = nil
    }
}
