import Foundation

/// Legacy profiles did not have an explicit network. Only all-onion lists
/// implied Tor. Unknown explicit values must never default to a direct route.
extension Dictionary where Key == String, Value == Any {
    var echoNetwork: String {
        if self["net"] != nil { return s("net") }
        let hosts = self["relays"] == nil ? j("invite").strings("r") : strings("relays")
        return !hosts.isEmpty && hosts.allSatisfy { $0.hasSuffix(".onion") } ? "tor" : "clear"
    }
}

extension Engine {
    static let onions = [
        "bitcoinr6de5lkvx4tpwdmzrdfdpla5sya2afwpcabjup2xpi5dulbad.onion",
        "gnostr2jnapk72mnagq3cuykfon73temzp77hcbncn4silgt77boruid.onion",
    ]
    var tor: Bool { prefs.b("tor") }
    var network: String { tor ? "tor" : "clear" }
    var relayHosts: [String] { tor ? Self.onions + Self.hosts : Self.hosts }
    var relayURLs: [String] { relayHosts.map { ($0.hasSuffix(".onion") ? "ws://" : "wss://") + $0 } }
    var routeForNetwork: NetworkRoute? {
        if !tor { return .direct }
        guard torStatus == .ready, let torSession else { return nil }
        return .tor(torSession)
    }
    func onNetwork(_ entry: Entry) -> Bool { entry.d.echoNetwork == network }
    func checkNetwork(_ entry: Entry) throws {
        try require(onNetwork(entry), tr("network.paused"))
    }

    func switchTor(_ enabled: Bool) throws {
        guard tor != enabled else { return }
        // Commit accepted frames to their original network before leaving it.
        if !received.isEmpty { drain() }
        try require(received.isEmpty, "Cannot save incoming messages")
        try transaction {
            prefs["tor"] = enabled
            afterCommit.append { [self] in resetNetwork() }
        }
        wake()
        drain()
    }

    // Called on the protocol queue after the mode preference commits.
    func resetNetwork() {
        transport.reset()
        wakeSession?.invalidateAndCancel()
        wakeSession = nil
        torSession?.shutdown()
        torSession = nil
        torStatus = .idle
        for task in transferTasks.values { task.cancel() }
        connecting = []
        connected = []
        failures = [:]
        subscriptions = []
        retry = [:]
    }

    func bootstrapTor() {
        guard tor && !stopped && torStatus != .starting && torStatus != .ready else { return }
        #if TESTING
            // Never reach the public network in the offline suite.
            torStatus = .failed
            snapshot()
        #else
            do {
                let client = try TorSession()
                torSession = client
                torStatus = .starting
                snapshot()
                let directory = vault.directory.appendingPathComponent("Arti").path
                Task { [weak self] in
                    let ok = (try? await client.bootstrap(directory: directory)) != nil
                    self?.transport.queue.async { [weak self] in
                        guard let self, torSession === client, !stopped else { return }
                        if ok {
                            torStatus = .ready
                            wake()
                            pump()
                            drain()
                            snapshot()
                        } else {
                            torFailed()
                        }
                    }
                }
            } catch { torFailed() }
        #endif
    }

    private func torFailed() {
        torSession?.shutdown()
        torSession = nil
        torStatus = .failed
        snapshot()
        transport.queue.asyncAfter(deadline: .now() + 30) { [weak self] in
            if let self, torStatus == .failed { wake() }
        }
    }
}
