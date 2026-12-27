import CryptoKit
import Foundation

final class Peer {
    private let lock = NSLock()
    private var latest = EchoState()
    private(set) var engine: Engine!
    var state: EchoState { lock.withLock { latest } }
    init(directory: URL, key: SymmetricKey) {
        let root = URL(filePath: FileManager.default.currentDirectoryPath + "/Resources")
        engine = Engine(root: root, vault: Vault(directory: directory, deviceKey: { key })) {
            [weak self] type, value in
            if type == "state" {
                do {
                    var new = try JSONDecoder().decode(EchoState.self, from: Data(value.utf8))
                    self?.lock.withLock {
                        new.merge(self?.latest ?? EchoState())
                        self?.latest = new
                    }
                } catch { fatalError(String(describing: error)) }
            } else if type != "incoming" && type != "progress" {
                fatalError("Unexpected protocol event (\(type)): \(value)")
            }
        }
    }
    func wait(_ label: String, seconds: Int = 20, _ test: (EchoState) -> Bool) async throws {
        for _ in 0..<(20 * seconds) {
            if test(state) { return }
            try await Task.sleep(for: .milliseconds(50))
        }
        throw EchoError("Timeout: " + label)
    }
}
