import SwiftUI
import UserNotifications

enum SectionID { case chats, contacts, posts }
enum Panel {
    case compose(Contact? = nil)
    case group, open
    case share(String)
    case pairing(String = "")
    case settings, appearance, password
    case poll(String, Binding<String?>)
    case schedule(String, String, Binding<String?>)
    case forward(String, String)
    case members(String)
    case post
}

@MainActor @Observable final class Messenger {
    let notifications = NotificationPreferences()
    var data = EchoState()
    var section = SectionID.chats
    var selected: String?
    var details = false
    var panel: Panel?
    var targetMessage: String? { didSet { targetRevision &+= 1 } }
    private(set) var targetRevision = 0
    var search = false
    var locked = false
    var outdated = false
    var loading = true
    var error: String?
    var deleting: String?
    var busy = 0
    private(set) var changingNetwork = false
    var transfers = [String: Int]()
    var drafts: [String: String] = [:]
    private var started = false
    private var engine: Engine?
    var current: Chat? { selected.flatMap { data.chat($0) } }

    func begin() {
        guard !started else { return }
        started = true
        engine = Engine(root: Assets.root) { [weak self] kind, value in
            if kind == "progress", let cut = value.lastIndex(of: ":"),
                let percent = Int(value[value.index(after: cut)...])
            {
                DispatchQueue.main.async { self?.transfers[String(value[..<cut])] = percent < 0 ? nil : percent }
            } else if kind == "state" {
                let result = Result { try JSONDecoder().decode(EchoState.self, from: Data(value.utf8)) }
                DispatchQueue.main.async {
                    switch result {
                    case .success(let data): self?.update(data)
                    case .failure(let error): self?.error = error.localizedDescription
                    }
                }
            } else {
                DispatchQueue.main.async {
                    if kind == "incoming" { self?.notify(value) } else { self?.error = value }
                }
            }
        }
        Task {
            defer { loading = false }
            if let result = await perform("start", ["ru": AppLanguage.isRussian]) {
                locked = result == "locked"
                outdated = result == "outdated"
            }
        }
    }
    func setTor(_ on: Bool) {
        guard !changingNetwork else { return }
        changingNetwork = true
        Task {
            defer { changingNetwork = false }
            _ = await perform("tor", ["on": on])
        }
    }
    func retry() {
        engine?.stop()
        started = false
        loading = true
        begin()
    }
    private func update(_ new: EchoState) {
        var new = new
        new.merge(data)
        if new.tor != data.tor { details = false }
        data = new
        if let selected, let id = new.mapped[selected] {
            self.selected = id
            run("history", ["id": id])
            if let draft = drafts.removeValue(forKey: selected) { drafts[id] = draft }
            if case .share = panel { panel = nil }
        }
        let count = new.chats.reduce(0) { $0 + $1.unread }
        NSApp.dockTile.badgeLabel = count > 0 ? String(count) : nil
    }
    @discardableResult func perform(_ command: String, _ args: [String: Any] = [:]) async -> String? {
        do { return try await engine?.command(command, args) } catch is CancellationError { return nil } catch {
            self.error = error.localizedDescription
            return nil
        }
    }
    func run(_ command: String, _ args: [String: Any] = [:], then: ((String) -> Void)? = nil) {
        Task {
            if then != nil { busy += 1 }
            defer { if then != nil { busy -= 1 } }
            if let value = await perform(command, args) { then?(value) }
        }
    }
    func open(_ id: String? = nil, message: String? = nil) {
        details = false
        targetMessage = message
        selected = id
        run("history", ["id": id ?? "", "key": message ?? ""])
        section = .chats
        panel = nil
    }
    func jump(to message: String, in chat: Chat) {
        targetMessage = message
        if !chat.messages.contains(where: { $0.id == message }) {
            run("history", ["id": chat.id, "key": message])
        }
    }
    func showLatest(in id: String) {
        guard let chat = current, chat.id == id else { return }
        targetMessage = nil
        if chat.newer == true { run("history", ["id": id]) }
    }
    func remove(_ id: String) {
        run("delete", ["id": id]) { _ in if self.selected == id { self.open() } }
    }
    private func notify(_ id: String) {
        guard !NSApp.isActive else { return }
        Task {
            await notifications.refresh()
            guard notifications.enabled, !NSApp.isActive else { return }
            let content = UNMutableNotificationContent()
            content.title = "Echo"
            content.body = L("New message")
            content.sound = .default
            try? await UNUserNotificationCenter.current().add(
                UNNotificationRequest(identifier: id, content: content, trigger: nil))
        }
    }
}

@main struct EchoApp: App {
    @State private var model = Messenger()
    @AppStorage("mode") private var mode = "system"
    init() { Assets.fonts() }
    var body: some Scene {
        Window("Echo", id: "echo") {
            RootView().environment(model)
                .preferredColorScheme(mode == "system" ? nil : mode == "light" ? .light : .dark)
                .frame(minWidth: 875, minHeight: 625)
        }.defaultSize(width: 1220, height: 845).windowStyle(.hiddenTitleBar)
            .commands {
                CommandGroup(replacing: .newItem) {
                    Button(L("New message")) { model.panel = .compose() }.keyboardShortcut("n")
                        .disabled(model.data.name == nil)
                    Button(L("New group")) { model.panel = .group }.keyboardShortcut(
                        "n", modifiers: [.command, .shift]
                    )
                    .disabled(model.data.name == nil)
                    Button(L("Open Echo link")) { model.panel = .open }.keyboardShortcut("o")
                        .disabled(model.data.name == nil)
                    Button(L("Search messages")) {
                        model.panel = nil
                        model.search = true
                    }
                    .keyboardShortcut("f").disabled(model.data.name == nil)
                }
                CommandGroup(replacing: .appSettings) {
                    Button(L("Profile and settings…")) { model.panel = .settings }
                        .keyboardShortcut(",").disabled(model.data.name == nil)
                }
            }
    }
}

struct RootView: View {
    @Environment(Messenger.self) var model
    @Environment(\.colorScheme) var scheme
    @Environment(\.scenePhase) var phase
    @AppStorage("theme") var theme = "prairie"
    @AppStorage("wall") var wall = "auto"
    @AppStorage("accent") var accent = "auto"
    @AppStorage("language") var language = "system"
    @AppStorage("colored") var colored = true
    @AppStorage("size") var size = 15.0
    @State private var showOffline = false
    var body: some View {
        @Bindable var m = model
        let p = Palette(theme, dark: scheme == .dark, accent: accent, wall: wall, colored: colored, size: size)
        VStack(spacing: 0) {
            if model.loading {
                ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if model.outdated {
                OutdatedView()
            } else if model.locked {
                UnlockView()
            } else if model.data.name == nil {
                WelcomeView()
            } else {
                HStack(spacing: 0) {
                    Sidebar().frame(width: 360)
                    p["line"].frame(width: 1)
                    Group {
                        if model.section == .contacts {
                            ContactsView()
                        } else if model.section == .posts {
                            PostsView()
                        } else if let chat = model.current {
                            Group {
                                if model.details { DetailsView(chat: chat) } else { ChatView(chat: chat) }
                            }.id(chat.id).environment(\.palette, p.chat(chat))
                        } else {
                            VStack(spacing: 12) {
                                Logo()
                                Text(
                                    L("Pick a chat, or write to someone.")
                                ).foregroundStyle(p.muted)
                            }
                        }
                    }.frame(maxWidth: .infinity, maxHeight: .infinity)
                }
                .ignoresSafeArea(.container, edges: .top)
                .toolbarBackgroundVisibility(.hidden, for: .windowToolbar)
                .windowToolbarFullScreenVisibility(.visible)
                if !model.data.online && (showOffline || model.data.tor) {
                    HStack {
                        if model.data.tor {
                            Image(systemName: "shield")
                            Text(model.data.torDescription)
                        } else {
                            Icon("wifi-off", 17)
                            Text(L("Offline. Check your connection."))
                        }
                    }
                    .font(.fig(15)).frame(maxWidth: .infinity, minHeight: 38).background(p["warning-bg"])
                    .foregroundStyle(p["on-warning"])
                }
            }
        }
        .id(language)
        .sheet(isPresented: Binding(get: { model.panel != nil }, set: { if !$0 { model.panel = nil } })) {
            PanelView().environment(\.palette, p).tint(p.primary).foregroundStyle(p.text).font(.fig()).environment(
                model)
        }
        .alert(
            "Echo",
            isPresented: Binding(
                get: { model.error != nil && model.panel == nil }, set: { if !$0 { model.error = nil } })
        ) {
            if model.data.name == nil { Button(L("Retry")) { model.retry() } }
            Button("OK", role: .cancel) {}
        } message: {
            Text(model.error ?? "")
        }
        .alert(
            L("Delete this chat?"),
            isPresented: Binding(get: { model.deleting != nil }, set: { if !$0 { model.deleting = nil } }),
            presenting: m.deleting
        ) { id in
            Button(L("Delete"), role: .destructive) { model.remove(id) }
            Button(L("Cancel"), role: .cancel) {}
        } message: { _ in
            Text(
                L("Messages and keys will be removed from this Mac."))
        }
        .font(.fig()).foregroundStyle(p.text).tint(p.primary)
        .background(p.bg.ignoresSafeArea()).environment(\.palette, p)
        .onAppear { model.begin() }
        .task { await model.notifications.start() }
        .onChange(of: language) { _, _ in model.run("language", ["on": AppLanguage.isRussian]) }
        .onChange(of: phase) { _, v in
            guard v == .active else { return }
            Task { await model.notifications.refresh() }
            if model.data.name != nil { model.run("wake") }
        }
        .task(id: model.data.online) {
            showOffline = false
            if !model.data.online {
                try? await Task.sleep(for: .seconds(15))
                if !Task.isCancelled { showOffline = true }
            }
        }
    }
}
