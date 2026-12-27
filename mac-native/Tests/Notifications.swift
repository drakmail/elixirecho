import Foundation
import UserNotifications

@main enum NotificationTests {
    @MainActor static func main() async throws {
        let suite = "Echo.NotificationTests.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        var status = UNAuthorizationStatus.notDetermined
        var requests = 0
        var grant = false
        func launch() async -> NotificationPreferences {
            let settings = NotificationPreferences(
                defaults: defaults, readStatus: { status },
                requestPermission: {
                    requests += 1
                    status = grant ? .authorized : .denied
                    return grant
                })
            await settings.start()
            return settings
        }

        var settings = await launch()
        precondition(requests == 1 && !settings.enabled && settings.status == .denied)
        settings = await launch()
        var offers = 0
        try await settings.enable { offers += 1 }
        precondition(requests == 1 && offers == 1 && !settings.enabled)

        settings.openSettings(bundleID: "org.example.echo") { url in
            precondition(url.scheme == "x-apple.systempreferences")
            precondition(url.path == "com.apple.Notifications-Settings.extension")
            precondition(url.query == "id=org.example.echo")
            return true
        }
        await settings.refresh()
        precondition(!settings.enabled)
        status = .authorized
        await settings.refresh()
        precondition(settings.enabled)
        status = .denied
        await settings.refresh()
        precondition(!settings.enabled)

        defaults.removeObject(forKey: "notify")
        status = .notDetermined
        grant = true
        settings = await launch()
        precondition(requests == 2 && settings.enabled)
        settings.disable()
        settings = await launch()
        precondition(!settings.enabled)
        try await settings.enable { offers += 1 }
        precondition(settings.enabled && requests == 2 && offers == 1)
        status = .provisional
        await settings.refresh()
        precondition(settings.enabled)

        settings.disable()
        status = .notDetermined
        settings = await launch()
        precondition(!settings.enabled && requests == 2)
        grant = false
        try await settings.enable { offers += 1 }
        precondition(!settings.enabled && requests == 3 && offers == 1)

        settings = NotificationPreferences(
            defaults: defaults, readStatus: { .notDetermined },
            requestPermission: { throw UNError(.notificationsNotAllowed) })
        try await settings.enable { offers += 1 }
        precondition(settings.status == .denied && !settings.enabled && !settings.requesting && offers == 1)
        print("PASS: notification permission, System Settings, and local opt-out")
    }
}
