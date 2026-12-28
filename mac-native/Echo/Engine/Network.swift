import Foundation

/// Chats from another device may come without an explicit network. Only all-onion
/// lists imply Tor. Unknown explicit values must never default to a direct route.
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
        torProgress = TorProgress(percent: 0, failed: false, issue: nil)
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
            follow(folder: vault.directory.appendingPathComponent("Arti").path)
        #endif
    }

    func follow(folder: String) {
        guard let client = try? TorSession(folder: folder) else { return torFailed() }
        torSession = client
        torStatus = .starting
        torProgress = TorProgress(percent: 0, failed: false, issue: nil)
        snapshot()
        Task { [weak self] in
            // Ends after the shutdown of the session.
            while let progress = await client.nextStatus() {
                self?.transport.queue.async { [weak self] in self?.torChanged(client, progress) }
            }
        }
        transport.queue.asyncAfter(deadline: .now() + 180) { [weak self] in
            if let self, torSession === client, torStatus == .starting { torFailed() }
        }
    }

    private func torChanged(_ client: TorSession, _ progress: TorProgress) {
        guard torSession === client, !stopped else { return }
        torProgress = progress
        if progress.failed { return torFailed() }
        if progress.percent == 100 && torStatus == .starting {
            torStatus = .ready
            wake()
            pump()
            drain()
        }
        snapshot()
    }

    /// Keeps the reason. Relays and transfers of the old session cannot recover.
    private func torFailed() {
        transport.reset()
        connecting = []
        connected = []
        torSession?.shutdown()
        torSession = nil
        torStatus = .failed
        snapshot()
        transport.queue.asyncAfter(deadline: .now() + 30) { [weak self] in
            if let self, torStatus == .failed { wake() }
        }
    }
}
