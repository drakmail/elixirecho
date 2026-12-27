import Foundation
import Observation
import UserNotifications

@MainActor @Observable final class NotificationPreferences {
    private let defaults: UserDefaults
    private let readStatus: () async -> UNAuthorizationStatus
    private let requestPermission: () async throws -> Bool
    private(set) var status: UNAuthorizationStatus?
    private(set) var requesting = false

    // Keep Echo's switch independent of the permission that macOS can revoke at any time.
    private var preference: Bool? {
        didSet { defaults.set(preference, forKey: "notify") }
    }
    var enabled: Bool {
        preference != false && (status == .authorized || status == .provisional)
    }

    init(
        defaults: UserDefaults = .standard,
        readStatus: @escaping () async -> UNAuthorizationStatus = {
            await UNUserNotificationCenter.current().notificationSettings().authorizationStatus
        },
        requestPermission: @escaping () async throws -> Bool = {
            try await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge])
        }
    ) {
        self.defaults = defaults
        self.readStatus = readStatus
        self.requestPermission = requestPermission
        preference = defaults.object(forKey: "notify") as? Bool
    }

    func refresh() async {
        guard !requesting else { return }
        let current = await readStatus()
        guard !requesting, !Task.isCancelled else { return }
        status = current
    }

    func start() async {
        await refresh()
        guard status == .notDetermined, preference == nil else { return }
        try? await request()
    }

    func disable() {
        preference = false
    }

    func enable(ifDenied: () -> Void) async throws {
        await refresh()
        switch status {
        case .authorized, .provisional: preference = true
        case .denied: ifDenied()
        case .notDetermined: try await request()
        default: break
        }
    }

    func openSettings(bundleID: String? = Bundle.main.bundleIdentifier, using open: (URL) -> Bool) {
        let pane = "x-apple.systempreferences:com.apple.Notifications-Settings.extension"
        if let bundleID, let url = URL(string: "\(pane)?id=\(bundleID)"), open(url) {
            preference = true
        } else if let url = URL(string: pane), open(url) {
            preference = true
        }
    }

    private func request() async throws {
        guard !requesting else { return }
        requesting = true
        defer { requesting = false }
        do {
            let granted = try await requestPermission()
            status = granted ? .authorized : await readStatus()
            if granted { preference = true }
        } catch let error as UNError where error.code == .notificationsNotAllowed {
            status = .denied
        } catch {
            status = await readStatus()
            if status != .denied { throw error }
        }
    }
}
