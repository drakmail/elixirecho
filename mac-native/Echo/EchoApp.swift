import SwiftUI
import UserNotifications

enum SectionID { case chats, contacts, posts }
enum Panel {
    case compose(Contact? = nil)
    case group, open
    case share(String)
    case pairing(String = "")
    case settings, appearance, password
    case poll(String)
    case schedule(String, String)
    case forward(String, String)
    case members(String)
    case post
}

@MainActor @Observable final class Messenger {
    var data = EchoState()
    var section = SectionID.chats
    var selected: String?
    var details = false
    var panel: Panel?
    var targetMessage: String?
    var search = false
    var locked = false
    var loading = true
    var error: String?
    var deleting: String?
    var busy = 0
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
            if let result = await perform("start", ["ru": L("en", "ru") == "ru"]) { locked = result == "locked" }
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
        if let id { run("read", ["id": id]) }
    }
    func remove(_ id: String) {
        run("delete", ["id": id]) { _ in if self.selected == id { self.open() } }
    }
    private func notify(_ id: String) {
        guard UserDefaults.standard.bool(forKey: "notify"), !NSApp.isActive else { return }
        let content = UNMutableNotificationContent()
        content.title = "Echo"
        content.body = L("New message", "Новое сообщение")
        content.sound = .default
        UNUserNotificationCenter.current().add(
            UNNotificationRequest(identifier: id, content: content, trigger: nil))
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
                    Button(L("New message", "Новое сообщение")) { model.panel = .compose() }.keyboardShortcut("n")
                        .disabled(model.data.name == nil)
                    Button(L("New group", "Новая группа")) { model.panel = .group }.keyboardShortcut(
                        "n", modifiers: [.command, .shift]
                    )
                    .disabled(model.data.name == nil)
                    Button(L("Open Echo link", "Открыть ссылку Echo")) { model.panel = .open }.keyboardShortcut("o")
                        .disabled(model.data.name == nil)
                    Button(L("Search messages", "Поиск сообщений")) {
                        model.panel = nil
                        model.search = true
                    }
                    .keyboardShortcut("f").disabled(model.data.name == nil)
                }
                CommandGroup(replacing: .appSettings) {
                    Button(L("Profile and settings…", "Профиль и настройки…")) { model.panel = .settings }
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
    @AppStorage("size") var size = 17.0
    @State private var showOffline = false
    var body: some View {
        @Bindable var m = model
        let p = Palette(theme, dark: scheme == .dark, accent: accent, wall: wall, colored: colored, size: size)
        VStack(spacing: 0) {
            if model.loading {
                ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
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
                                    L("Pick a chat, or write to someone.", "Выберите чат или напишите кому-нибудь.")
                                ).foregroundStyle(p.muted)
                            }
                        }
                    }.frame(maxWidth: .infinity, maxHeight: .infinity)
                }
                if showOffline {
                    HStack {
                        Icon("wifi-off", 17)
                        Text(L("Offline. Check your connection.", "Нет подключения к сети."))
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
            if model.data.name == nil { Button(L("Retry", "Повторить")) { model.retry() } }
            Button("OK", role: .cancel) {}
        } message: {
            Text(model.error ?? "")
        }
        .alert(
            L("Delete this chat?", "Удалить чат?"),
            isPresented: Binding(get: { model.deleting != nil }, set: { if !$0 { model.deleting = nil } }),
            presenting: m.deleting
        ) { id in
            Button(L("Delete", "Удалить"), role: .destructive) { model.remove(id) }
            Button(L("Cancel", "Отмена"), role: .cancel) {}
        } message: { _ in
            Text(
                L(
                    "Messages and keys will be removed from this Mac.",
                    "Сообщения и ключи будут удалены с этого Mac."))
        }
        .font(.fig()).foregroundStyle(p.text).tint(p.primary)
        .background(p.bg.ignoresSafeArea()).environment(\.palette, p)
        .onAppear { model.begin() }
        .onChange(of: language) { _, _ in model.run("language", ["on": L("en", "ru") == "ru"]) }
        .onChange(of: phase) { _, v in if v == .active && model.data.name != nil { model.run("wake") } }
        .task(id: model.data.online) {
            showOffline = false
            if !model.data.online {
                try? await Task.sleep(for: .seconds(15))
                if !Task.isCancelled { showOffline = true }
            }
        }
    }
}
