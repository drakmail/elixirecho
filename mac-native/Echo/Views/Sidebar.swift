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

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 8) {
                if archived {
                    IconButton("arrow-left", L("Back", "Назад")) { archived = false }
                } else {
                    Button {
                        model.panel = .settings
                    } label: {
                        Avatar(name: model.data.name ?? "", value: model.data.avatar, size: 40)
                    }.buttonStyle(.plain).help(L("Profile and settings", "Профиль и настройки"))
                }
                Text(archived ? L("Archived", "Архив") : L("Chats", "Чаты")).font(.fig(26, 700))
                Spacer()
                if !model.data.chats.isEmpty {
                    IconButton("search", L("Search", "Поиск")) { model.search.toggle() }
                }
                IconButton("qr-code", L("Open an Echo link or QR code", "Открыть ссылку или QR-код Echo")) {
                    model.panel = .open
                }
            }.padding(.horizontal, 16).padding(.top, 10).padding(.bottom, 8)
            if model.search {
                HStack {
                    Icon("search", 18)
                    TextField(L("Search chats and messages", "Поиск чатов и сообщений"), text: $query)
                        .textFieldStyle(.plain).focused($focused).onExitCommand { model.search = false }
                    IconButton("x", L("Close", "Закрыть")) { model.search = false }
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
                            Text(L("Your first sealed message", "Первое личное сообщение")).font(.fig(20, 600))
                            Hint(
                                L(
                                    "Pick someone and write: they get a link by text or email, read your message in their browser and reply.",
                                    "Выберите собеседника и напишите сообщение. По ссылке из СМС или письма он сможет прочитать его и ответить в браузере."
                                ))
                            Button(L("Write to someone", "Написать сообщение")) { model.panel = .compose() }
                                .buttonStyle(Pill(fill: false, height: 52))
                        }.multilineTextAlignment(.center).padding(.horizontal, 24).padding(.top, 42)
                    }
                    ForEach(chats) { chat in ChatRow(chat: chat) }
                    if !archived && archiveCount > 0 && query.isEmpty {
                        ActionRow("archive", L("Archived", "Архив") + " (\(archiveCount))") { archived = true }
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
            if !model.data.chats.isEmpty {
                Button {
                    model.panel = .compose()
                } label: {
                    HStack(spacing: 8) {
                        Icon("pencil")
                        Text(L("Write", "Написать")).font(.fig(17, 600))
                    }
                    .foregroundStyle(p.onSoft).padding(.horizontal, 20).frame(height: 56)
                    .background(p.soft, in: RoundedRectangle(cornerRadius: 18)).shadow(
                        color: .black.opacity(0.14), radius: 6, y: 3)
                }.buttonStyle(.plain).padding(16).frame(maxWidth: .infinity, alignment: .trailing)
            }
            p["line"].frame(height: 1)
            HStack(spacing: 0) {
                tab(.chats, "message-square", L("Chats", "Чаты"))
                tab(.contacts, "users", L("Contacts", "Контакты"))
                tab(.posts, "file-text", L("Posts", "Посты"))
            }.frame(height: 66)
        }.onChange(of: archiveCount) { _, n in if n == 0 { archived = false } }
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
        if chat.kind == "invite" { return L("Not opened yet", "Ещё не открыто") }
        if chat.kind == "join" {
            return chat.status == "waiting"
                ? L("Waiting for confirmation", "Ждём подтверждения")
                : L("Invitation declined", "Приглашение отклонено")
        }
        if let draft = model.drafts[chat.id], !draft.isEmpty { return L("Draft · ", "Черновик · ") + draft }
        return chat.last?.preview ?? L("Conversation opened", "Чат открыт")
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
                    Button(L("Details", "Сведения")) {
                        model.open(chat.id)
                        model.details = true
                    }
                    Button(chat.muted == true ? L("Unmute", "Включить звук") : L("Mute", "Без звука")) {
                        model.run("mute", ["id": chat.id, "on": chat.muted != true])
                    }
                    Button(chat.archived == true ? L("Unarchive", "Вернуть из архива") : L("Archive", "В архив")) {
                        model.run("archive", ["id": chat.id, "on": chat.archived != true])
                    }
                }
                if let url = chat.link { Button(L("Show link", "Показать ссылку")) { model.panel = .share(url) } }
                Button(L("Delete chat", "Удалить чат"), role: .destructive) { model.deleting = chat.id }
            }
    }
}
struct Ticks: View {
    let message: Message
    @Environment(\.palette) var p
    var body: some View {
        let waiting = ["sending", "retrying", "queued", "uploading"].contains(message.status)
        Icon(
            message.failed
                ? "triangle-alert" : waiting ? "clock" : message.delivery != nil ? "check-check" : "check", 16
        )
        .foregroundStyle(message.failed ? p["danger"] : message.delivery == "r" ? p["tick-read"] : p.muted)
    }
}
extension Date {
    var inList: String {
        if Calendar.current.isDateInToday(self) { return time }
        if Calendar.current.isDateInYesterday(self) { return L("Yesterday", "Вчера") }
        if timeIntervalSinceNow > -518400 { return formatted(.dateTime.weekday(.abbreviated)) }
        return formatted(.dateTime.day().month(.abbreviated))
    }
    var dayLabel: String {
        if Calendar.current.isDateInToday(self) { return L("Today", "Сегодня") }
        if Calendar.current.isDateInYesterday(self) { return L("Yesterday", "Вчера") }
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
                    Text(L("Contacts", "Контакты")).font(.fig(26, 700))
                }.padding(.vertical, 10)
                Field(L("Search contacts", "Найти контакт"), $query)
                ActionRow("user-plus", L("New contact", "Новый контакт")) { model.panel = .compose() }
                ActionRow("users", L("New group", "Новая группа")) { model.panel = .group }
                ActionRow("qr-code", L("Open an Echo link or QR code", "Ссылка или QR-код Echo")) {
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
