import SwiftUI

struct Sidebar: View {
    @Environment(Messenger.self) var model
    @Environment(\.palette) var p
    @State var matches = [String: [Message]]()
    @State var query = ""
    @State var archived = false
    @FocusState var focused: Bool
    var chats: [Chat] {
        model.data.chats.filter {
            ($0.archived == true) == archived
                && (query.trimmed.isEmpty || $0.title.localizedCaseInsensitiveContains(query.trimmed))
        }.sorted { $0.date > $1.date }
    }
    var archiveCount: Int { model.data.chats.filter { $0.archived == true }.count }

    private func headerButton(_ symbol: String, _ label: String, action: @escaping () -> Void) -> some View {
        IconButton(glyph: Image(systemName: symbol), label: label, size: 36, action: action)
            .font(.system(size: 18, weight: .medium))
    }

    private var title: some View {
        let action = archived ? L("Back") : L("Profile and settings")
        return HStack(spacing: 6) {
            Button {
                if archived { archived = false } else { model.panel = .settings }
            } label: {
                HStack(spacing: 6) {
                    if archived {
                        Image(systemName: "chevron.left").frame(width: 16, height: 32)
                    } else {
                        Avatar(name: model.data.name ?? "", value: model.data.avatar, size: 32)
                    }
                    Text(archived ? L("Archived") : L("Chats")).lineLimit(1).minimumScaleFactor(0.85)
                }.font(.fig(18, 700)).contentShape(Rectangle())
            }.buttonStyle(.plain).help(action).accessibilityLabel(action)
            if model.data.tor {
                Button {
                    model.panel = .settings
                } label: {
                    Text("Tor").font(.fig(12, 700)).foregroundStyle(p.primary)
                        .padding(.horizontal, 7).padding(.vertical, 4).background(p.soft, in: Capsule())
                }.buttonStyle(.plain).fixedSize().help(model.data.torDescription)
            }
        }
        // Leave room for the three trailing actions even in the archive with Tor enabled.
        .frame(maxWidth: 140, alignment: .leading).foregroundStyle(p.text)
    }

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 0) {
                Spacer()
                if !model.data.chats.isEmpty {
                    headerButton("magnifyingglass", L("Search")) { model.search.toggle() }
                }
                headerButton("qrcode", L("Open an Echo link or QR code")) {
                    model.panel = .open
                }
                headerButton("square.and.pencil", L("New message")) {
                    model.panel = .compose()
                }.foregroundStyle(p.primary)
            }.padding(.trailing, 10).windowHeader()
            if model.search {
                HStack {
                    Icon("search", 18)
                    TextField(L("Search chats and messages"), text: $query)
                        .textFieldStyle(.plain).focused($focused).onExitCommand { model.search = false }
                    IconButton("x", L("Close")) { model.search = false }
                }.padding(.leading, 14).background(p.input, in: Capsule()).padding(.horizontal, 16).padding(
                    .bottom, 8
                )
                .task(id: String(model.data.revision ?? 0) + "/" + query) {
                    matches = [:]
                    let text = query.trimmed
                    guard !text.isEmpty else { return }
                    try? await Task.sleep(for: .milliseconds(200))
                    guard !Task.isCancelled, let raw = await model.perform("search", ["text": text]),
                        !Task.isCancelled
                    else { return }
                    matches = (try? JSONDecoder().decode([String: [Message]].self, from: Data(raw.utf8))) ?? [:]
                }
                .onAppear { focused = true }.onDisappear {
                    query = ""
                    matches = [:]
                }
            }
            ScrollView {
                LazyVStack(spacing: 2) {
                    if model.data.chats.isEmpty {
                        VStack(spacing: 12) {
                            Logo(size: 56)
                            Text(L("Your first sealed message")).font(.fig(20, 600))
                            Hint(
                                L(
                                    "Pick someone and write: they get a link by text or email, read your message in their browser and reply."
                                ))
                            Button(L("Write to someone")) { model.panel = .compose() }
                                .buttonStyle(Pill(fill: false, height: 52))
                        }.multilineTextAlignment(.center).padding(.horizontal, 24).padding(.top, 42)
                    }
                    ForEach(chats) { chat in ChatRow(chat: chat) }
                    if !archived && archiveCount > 0 && query.isEmpty {
                        ActionRow("archive", L("Archived") + " (\(archiveCount))") { archived = true }
                    }
                    if !query.trimmed.isEmpty {
                        ForEach(model.data.chats) { chat in
                            ForEach(
                                chat.pending
                                    ? Array(
                                        chat.messages.reversed().filter {
                                            !$0.system && !$0.deleted
                                                && $0.preview.localizedCaseInsensitiveContains(query.trimmed)
                                        }.prefix(50)) : (matches[chat.id] ?? [])
                            ) { msg in
                                ChatRow(chat: chat, match: msg)
                            }
                        }
                    }
                }.padding(.horizontal, 8).padding(.bottom, 8)
            }
            HStack(spacing: 0) {
                tab(.chats, "message-square", L("Chats"))
                tab(.contacts, "users", L("Contacts"))
                tab(.posts, "file-text", L("Posts"))
            }.frame(height: ChatLayout.bottomBarHeight)
                .overlay(alignment: .top) { p["line"].frame(height: 1) }
        }
        .toolbar {
            let item = ToolbarItem(placement: .navigation) { title }
            #if compiler(>=6.2)
                if #available(macOS 26, *) {
                    item.sharedBackgroundVisibility(.hidden)
                } else {
                    item
                }
            #else
                item
            #endif
        }
        .onChange(of: archiveCount) { _, n in if n == 0 { archived = false } }
    }
    func tab(_ id: SectionID, _ icon: String, _ title: String) -> some View {
        let active = model.section == id
        return Button {
            model.details = false
            model.section = id
            if id == .chats { archived = false }
        } label: {
            VStack(spacing: 4) {
                Icon(icon)
                Text(title).font(.fig(13, active ? 700 : 500))
            }.foregroundStyle(active ? p.primary : p.muted).frame(maxWidth: .infinity, maxHeight: .infinity)
                .contentShape(Rectangle())
        }.buttonStyle(.plain)
    }
}

struct ChatRow: View {
    @Environment(Messenger.self) var model
    @Environment(\.palette) var p
    let chat: Chat
    var match: Message?
    @State var hover = false
    var active: Bool { model.selected == chat.id && model.section == .chats }
    var subtitle: String {
        if let match { return match.preview }
        if chat.kind == "invite" { return L("Not opened yet") }
        if chat.kind == "join" {
            return chat.status == "waiting"
                ? L("Waiting for confirmation")
                : L("Invitation declined")
        }
        if let draft = model.drafts[chat.id], !draft.isEmpty { return L("Draft · ") + draft }
        return chat.last?.preview ?? L("Conversation opened")
    }
    var body: some View {
        Button {
            model.open(chat.id, message: match?.id)
        } label: {
            HStack(spacing: 12) {
                Avatar(name: chat.title, value: chat.avatar, chat: chat).environment(\.palette, p.chat(chat))
                VStack(spacing: 4) {
                    HStack(spacing: 4) {
                        Text(chat.title).font(.fig(17, chat.unread > 0 ? 700 : 600)).lineLimit(1)
                        if !model.data.onNetwork(chat) {
                            Image(systemName: "pause.circle").foregroundStyle(p.muted)
                                .help(L("Paused until you switch networks"))
                        }
                        if chat.muted == true { Icon("bell-off", 15) }
                        Spacer(minLength: 4)
                        Text((match?.date ?? chat.date).inList).font(.fig(13, 500)).foregroundStyle(
                            chat.unread > 0 ? p.primary : p.muted)
                    }
                    HStack(spacing: 4) {
                        if chat.pending {
                            Icon("clock", 15)
                        } else if let msg = match ?? chat.last, msg.mine {
                            Ticks(message: msg)
                        }
                        Text(subtitle).font(.fig(15)).lineLimit(1)
                        Spacer(minLength: 0)
                        if chat.unread > 0 {
                            Text("\(chat.unread)").font(.fig(13, 700)).foregroundStyle(p["on-primary"]).padding(
                                .horizontal, 6
                            )
                            .frame(minWidth: 21, minHeight: 21).background(p.primary, in: Capsule())
                        }
                    }.foregroundStyle(p.muted)
                }
            }.padding(.horizontal, 8).frame(height: 72)
                .background(
                    active ? p.second : hover ? p.second.opacity(0.55) : .clear,
                    in: RoundedRectangle(cornerRadius: 16)
                )
                .contentShape(Rectangle())
        }.buttonStyle(.plain).onHover { hover = $0 }
            .contextMenu {
                if !chat.pending {
                    Button(L("Details")) {
                        model.open(chat.id)
                        model.details = true
                    }.disabled(!model.data.onNetwork(chat))
                    Button(chat.muted == true ? L("Unmute") : L("Mute")) {
                        model.run("mute", ["id": chat.id, "on": chat.muted != true])
                    }
                    Button(chat.archived == true ? L("Unarchive") : L("Archive")) {
                        model.run("archive", ["id": chat.id, "on": chat.archived != true])
                    }
                }
                if model.data.onNetwork(chat), let url = chat.link {
                    Button(L("Show link")) { model.panel = .share(url) }
                }
                Button(L("Delete chat"), role: .destructive) { model.deleting = chat.id }
            }
    }
}
struct Ticks: View {
    let message: Message
    var inBubble = false
    var onPhoto = false
    @Environment(\.palette) var p
    private var color: Color {
        if message.failed { return p["danger"] }
        if onPhoto { return .white }
        if message.delivery == "r" { return p["tick-read"] }
        return inBubble ? p.meta(true) : p.muted
    }
    var body: some View {
        let waiting = ["sending", "retrying", "queued", "uploading"].contains(message.status)
        Icon(
            message.failed
                ? "triangle-alert" : waiting ? "clock" : message.delivery != nil ? "check-check" : "check", 16
        )
        .foregroundStyle(color)
    }
}
extension Date {
    var inList: String {
        if Calendar.current.isDateInToday(self) { return time }
        if Calendar.current.isDateInYesterday(self) { return L("Yesterday") }
        if timeIntervalSinceNow > -518400 { return formatted(.dateTime.weekday(.abbreviated)) }
        return formatted(.dateTime.day().month(.abbreviated))
    }
    var dayLabel: String {
        if Calendar.current.isDateInToday(self) { return L("Today") }
        if Calendar.current.isDateInYesterday(self) { return L("Yesterday") }
        return formatted(.dateTime.weekday(.wide).day().month(.wide))
    }
}

struct ContactsView: View {
    @Environment(Messenger.self) var model
    @State var matches = [String: [Message]]()
    @State var query = ""
    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 6) {
                HStack {
                    Avatar(name: model.data.name ?? "", value: model.data.avatar, size: 40)
                    Text(L("Contacts")).font(.fig(26, 700))
                }.padding(.vertical, 10)
                Field(L("Search contacts"), $query)
                ActionRow("user-plus", L("New contact")) { model.panel = .compose() }
                ActionRow("users", L("New group")) { model.panel = .group }
                ActionRow("qr-code", L("Open an Echo link or QR code", context: "contacts")) {
                    model.panel = .open
                }
                ForEach(
                    model.data.chats.filter {
                        !$0.group && (query.isEmpty || $0.title.localizedCaseInsensitiveContains(query))
                    }.sorted { $0.title < $1.title }
                ) { chat in
                    ChatRow(chat: chat)
                }
                ForEach(model.data.book.indices, id: \.self) { index in
                    let contact = model.data.book[index]
                    if query.isEmpty || contact.name.localizedCaseInsensitiveContains(query) {
                        ActionRow("mail", contact.name) { model.panel = .compose(contact) }
                    }
                }
            }.frame(maxWidth: 760).padding(.horizontal, 24).padding(.bottom, 20)
        }
    }
}
