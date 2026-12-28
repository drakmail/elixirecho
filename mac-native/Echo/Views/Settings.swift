import SwiftUI
import UserNotifications

struct SettingsView: View {
    @Environment(Messenger.self) var model
    @Environment(\.palette) var p
    @AppStorage("language") var language = "system"
    @State var name = ""
    @State var avatar = ""
    @State var removing: Device?
    @State private var showNotificationSettings = false
    private let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? ""
    var body: some View {
        Card {
            HStack {
                Avatar(name: name, value: avatar.isEmpty ? nil : avatar, size: 64)
                Field(L("Your name"), $name)
            }
            AvatarPicker(selection: $avatar)
            Button(L("Save profile")) {
                model.run("profile", ["text": String(name.trimmed.prefix(40)), "avatar": avatar]) { _ in
                    model.panel = nil
                }
            }.buttonStyle(Pill()).disabled(name.trimmed.isEmpty || model.busy > 0)
        }.onAppear {
            name = model.data.name ?? ""
            avatar = model.data.avatar ?? ""
        }
        Card {
            ActionRow("palette", L("Appearance")) { model.panel = .appearance }
            Picker(L("Language"), selection: $language) {
                Text(L("System", context: "language")).tag("system")
                ForEach(["en", "ru"], id: \.self) { code in
                    Text(Locale(identifier: code).localizedString(forLanguageCode: code)?.capitalized ?? code)
                }
            }.pickerStyle(.menu)
            Toggle(
                L("Read receipts"),
                isOn: Binding(get: { model.data.receipts }, set: { model.run("receipts", ["on": $0]) })
            ).toggleStyle(.switch)
            Toggle(
                L("Notifications"),
                isOn: Binding(get: { model.notifications.enabled }, set: setNotifications)
            ).toggleStyle(.switch)
                .disabled(model.notifications.requesting)
                .task { await model.notifications.refresh() }
                .alert(
                    L("Notifications are off for Echo"),
                    isPresented: $showNotificationSettings
                ) {
                    Button(L("Open System Settings…")) {
                        model.notifications.openSettings(using: NSWorkspace.shared.open)
                    }
                    Button(L("Cancel"), role: .cancel) {}
                } message: {
                    Text(
                        L("In System Settings, go to Notifications → Echo and turn on Allow Notifications.")
                    )
                }
            if model.notifications.status == .denied {
                Hint(L("Notifications are disabled in macOS."))
            } else {
                Hint(
                    L("Show a private notification while Echo is running in the background."))
            }
            ActionRow(
                "key-round",
                model.data.pass
                    ? L("Change passphrase") : L("Set a passphrase")
            ) { model.panel = .password }
        }
        Card { TorControl() }
        Card {
            Text(L("Linked devices")).font(.fig(20, 600))
            Hint(
                L("Link devices separately on each network. Use the same mode on both devices."))
            ForEach(model.data.links) { device in
                HStack {
                    Icon("laptop")
                    Button(device.label) { model.panel = .pairing(device.id) }.buttonStyle(.plain)
                    Spacer()
                    Button(L("Remove", context: "device")) { removing = device }.buttonStyle(
                        Pill(kind: .danger, fill: false, height: 36))
                }
            }
            Button(L("Link a device")) { model.panel = .pairing() }.buttonStyle(
                Pill(kind: .soft))
            Button(L("Enter a link from another device")) {
                model.panel = .open
            }.buttonStyle(Pill(kind: .link))
        }
        .alert(
            L("Remove this device?"),
            isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }), presenting: removing
        ) { device in
            Button(L("Remove", context: "device"), role: .destructive) { model.run("unlink", ["id": device.id]) }
            Button(L("Cancel", context: "action"), role: .cancel) {}
        }
        Card {
            Text(L("Network")).font(.fig(20, 600))
            if model.data.tor { Hint(model.data.torDescription) }
            ForEach(model.data.relays, id: \.url) { relay in
                HStack {
                    Circle().fill(relay.state == "open" ? Color.green : p.muted).frame(width: 9, height: 9)
                    Text(URL(string: relay.url)?.host ?? relay.url)
                        .lineLimit(1).truncationMode(.middle).help(relay.url)
                    Spacer()
                    Text(L(relay.state)).foregroundStyle(p.muted)
                }.font(.fig(15))
            }
            Button(L("Reconnect")) { model.run("wake") }.buttonStyle(Pill(kind: .soft))
        }
        Card {
            Text(verbatim: "Echo · macOS \(version)").font(.fig(20, 600))
            Hint(
                L("Beta. This client has not been independently audited."))
            if model.data.tor {
                Text("https://github.com/leag1234/elixirecho").textSelection(.enabled)
            } else {
                Link("Echo · GPL-3.0", destination: URL(string: "https://github.com/leag1234/elixirecho")!)
            }
            Button(L("Licenses")) {
                NSWorkspace.shared.open(Assets.root.appendingPathComponent("Licenses"))
            }.buttonStyle(.link)
        }
    }
    private func setNotifications(_ enabled: Bool) {
        guard enabled else {
            model.notifications.disable()
            return
        }
        Task {
            do {
                try await model.notifications.enable { showNotificationSettings = true }
            } catch { model.error = error.localizedDescription }
        }
    }
}

struct PasswordView: View {
    @Environment(Messenger.self) var model
    @State var old = ""
    @State var new = ""
    @State var again = ""
    var body: some View {
        Card {
            Hint(
                L("You will need this passphrase each time Echo starts. There is no reset if you forget it."))
            if model.data.pass { Field(L("Current passphrase"), $old, secure: true) }
            Field(L("New passphrase"), $new, secure: true)
            Field(L("Repeat passphrase"), $again, secure: true)
            Button(L("Save")) { change(new) }.buttonStyle(Pill()).disabled(
                new.isEmpty || new != again || model.busy > 0)
            if model.data.pass {
                Button(L("Remove passphrase")) { change("") }.buttonStyle(Pill(kind: .danger))
                    .disabled(old.isEmpty || model.busy > 0)
            }
        }
    }
    func change(_ value: String) {
        model.run("password", ["old": old, "text": value]) { _ in model.panel = .settings }
    }
}

struct AppearanceView: View {
    @Environment(\.palette) var p
    @AppStorage("theme") var theme = "prairie"
    @AppStorage("mode") var mode = "system"
    @AppStorage("wall") var wall = "auto"
    @AppStorage("accent") var accent = "auto"
    @AppStorage("colored") var colored = true
    @AppStorage("size") var size = 15.0
    var body: some View {
        VStack(spacing: 0) {
            VStack(spacing: 10) {
                sample(L("Good morning! 👋"), "09:18", true)
                sample(L("Have you seen the time?"), "09:20", false)
                sample(L("Time for a coffee ☕"), "09:22", true)
            }.padding(14).frame(minHeight: 204).background(Wallpaper(tile: 260)).clipShape(
                RoundedRectangle(cornerRadius: 28))
            Card {
                Text(L("Theme")).font(.fig(17, 600))
                LazyVGrid(columns: Array(repeating: GridItem(.flexible()), count: 3), spacing: 8) {
                    ForEach(Palette.themes, id: \.self) { item in themeChoice(item) }
                }
                Text(L("Light or dark")).font(.fig(17, 600))
                HStack(spacing: 0) {
                    modeButton("system", "monitor", L("System"))
                    modeButton("light", "sun", L("Light"))
                    modeButton("dark", "moon", L("Dark"))
                }.padding(4).background(p.input, in: Capsule())
            }
        }
        Card {
            Text(L("Accent colour")).font(.fig(17, 600))
            HStack(spacing: 9) {
                ForEach(Palette.accents, id: \.self) { item in
                    let c = Palette(theme, dark: p.dark, accent: item)
                    Button {
                        accent = item
                    } label: {
                        Circle().fill(c.primary).frame(width: 40, height: 40).overlay {
                            if item == accent {
                                Icon("check", 20).foregroundStyle(c["on-primary"])
                            } else if item == "auto" {
                                Text("A").font(.fig(18, 600)).foregroundStyle(c["on-primary"])
                            }
                        }
                    }.buttonStyle(.plain).help(item.capitalized)
                }
            }
            Toggle(L("Coloured bubbles"), isOn: $colored).toggleStyle(.switch)
            Text(L("Chat wallpaper")).font(.fig(17, 600))
            LazyVGrid(columns: Array(repeating: GridItem(.flexible()), count: 5), spacing: 8) {
                ForEach(Palette.walls, id: \.self) { item in
                    Button {
                        wall = item
                    } label: {
                        Wallpaper(tile: 170).environment(\.palette, Palette(theme, dark: p.dark, wall: item))
                            .frame(height: 116).clipShape(RoundedRectangle(cornerRadius: 16))
                            .overlay(alignment: .bottomLeading) {
                                Text(wallName(item)).font(.fig(12, 600)).padding(.horizontal, 7).padding(
                                    .vertical, 3
                                )
                                .foregroundStyle(.white).background(.black.opacity(0.5), in: Capsule()).padding(6)
                            }.overlay(
                                RoundedRectangle(cornerRadius: 16).stroke(
                                    p.primary, lineWidth: item == wall ? 3 : 0)
                            ).contentShape(Rectangle())
                    }.buttonStyle(.plain)
                }
            }
            Text(L("Text size")).font(.fig(17, 600))
            HStack {
                Text("A").font(.system(size: 13))
                Slider(value: $size, in: 13...22, step: 1)
                Text("A").font(.system(size: 22))
            }
        }
    }
    func wallName(_ value: String) -> String {
        let labels = [
            "auto": L("Auto"), "prairie": L("Meadow"), "lagon": L("Lagoon"),
            "abricot": L("Apricot"), "lavande": L("Lavender"), "aube": L("Dawn"),
            "ocean": L("Ocean"), "sable": L("Sand"), "menthe": L("Mint"),
            "none": L("None"),
        ]
        return labels[value] ?? value
    }
    func modeButton(_ value: String, _ icon: String, _ label: String) -> some View {
        Button {
            mode = value
        } label: {
            HStack {
                Icon(icon, 20)
                Text(label).font(.fig(14, 600))
            }.frame(maxWidth: .infinity, minHeight: 44).background(
                mode == value ? p.surface : .clear, in: Capsule()
            ).contentShape(Capsule())
        }.buttonStyle(.plain)
    }
    func themeChoice(_ value: String) -> some View {
        let c = Palette(value, dark: p.dark)
        let sub = [
            "prairie": L("Each chat gets its own colour"),
            "pop": L("Bright and cheerful"), "jardin": L("Calm greens"),
            "terrasse": L("Warm terracotta"),
        ]
        return Button {
            theme = value
        } label: {
            VStack(alignment: .leading, spacing: 8) {
                VStack(spacing: 4) {
                    Capsule().fill(c["bubble-theirs"]).frame(width: 86, height: 10).frame(
                        maxWidth: .infinity, alignment: .leading)
                    Capsule().fill(c.mine).frame(width: 78, height: 10).frame(
                        maxWidth: .infinity, alignment: .trailing)
                }.padding(8).background(c.bg, in: RoundedRectangle(cornerRadius: 12))
                Text(value.capitalized).font(.fig(17, 600))
                Text(sub[value] ?? "").font(.fig(13, 500)).foregroundStyle(c.muted).lineLimit(
                    2, reservesSpace: true
                ).multilineTextAlignment(.leading)
            }.foregroundStyle(c.text).padding(12).background(c.second, in: RoundedRectangle(cornerRadius: 16))
                .overlay(RoundedRectangle(cornerRadius: 16).stroke(p.primary, lineWidth: theme == value ? 2 : 0))
        }.buttonStyle(.plain)
    }
    func sample(_ text: String, _ time: String, _ mine: Bool) -> some View {
        HStack(alignment: .bottom, spacing: 8) {
            Text(text).font(.system(size: p.size))
            HStack(spacing: 3) {
                Text(time).font(.system(size: 12))
                if mine { Icon("check-check", 16) }
            }.foregroundStyle(p.meta(mine))
        }.messageBubble(p, mine: mine)
            .frame(maxWidth: .infinity, alignment: mine ? .trailing : .leading)
    }
}

struct TorControl: View {
    @Environment(Messenger.self) var model
    @State private var confirm = false
    var onboarding = false
    private var enabled: Bool { model.data.tor }

    var body: some View {
        Toggle(
            isOn: Binding(
                get: { enabled },
                set: { on in
                    if onboarding { model.setTor(on) } else { confirm = true }
                })
        ) {
            Label(L("Use Tor"), systemImage: "shield")
                .font(.fig(17, 600))
        }
        .toggleStyle(.switch)
        .disabled(model.changingNetwork)
        .alert(
            enabled ? L("Turn off Tor?") : L("Turn on Tor?"),
            isPresented: $confirm
        ) {
            Button(
                enabled ? L("Turn off") : L("Turn on"),
                role: enabled ? .destructive : nil
            ) {
                model.setTor(!enabled)
            }
            Button(L("Cancel"), role: .cancel) {}
        } message: {
            Text(
                enabled
                    ? L(
                        "Echo will connect directly. Relays can see your IP address. Tor chats will pause and active transfers will stop."
                    )
                    : L(
                        "Direct chats will pause and active transfers will stop. Your network provider may see that you use Tor."
                    ))
        }
        if onboarding {
            Hint(
                L("This applies to new chats and device linking. You can switch networks later in Settings."))
        } else {
            Hint(
                L(
                    "Chats stay on the network where you started them. You can read both histories. Only chats on the current network can send or receive messages."
                ))
            if enabled {
                Hint(
                    L(
                        "Relay and file connections use Tor. If Tor is unavailable, messages wait. External apps use their own connections."
                    ))
            }
        }
    }
}

extension EchoState {
    var torDescription: String {
        // Tor may still recover on its own while it names a reason.
        if torStatus == .failed || torReason != nil {
            return [L("Tor unavailable · Retrying"), torReasonText].compactMap { $0 }.joined(separator: " · ")
        }
        if torStatus == .ready {
            return online
                ? L("Connected via Tor")
                : L("Tor connected. Waiting for relays…")
        }
        return String(format: L("Connecting to Tor · %ld%%"), torPercent)
    }

    // The same words as in the other clients.
    private var torReasonText: String? {
        switch torReason {
        case .storage: L("Cannot access Tor state or cache")
        case .network: L("Network error")
        case .filtered: L("Tor traffic may be filtered")
        case .clock: L("Check the system clock")
        case .directory: L("Tor directory unavailable")
        case .unreachable: L("Cannot reach the Tor network")
        case nil: nil
        }
    }
}
