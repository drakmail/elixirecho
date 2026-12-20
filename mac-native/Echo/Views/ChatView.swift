import SwiftUI

struct ChatView: View {
    @Environment(Messenger.self) var model
    @Environment(\.palette) var p
    @Environment(\.scenePhase) var phase
    let chat: Chat
    @State private var reply: String?
    @State private var editing: String?
    @State private var atEnd = true
    @State private var highlight: String?

    private var scrollTarget: String? {
        guard let id = model.targetMessage, chat.messages.contains(where: { $0.id == id }) else { return nil }
        return id + "/" + (chat.messages.first?.id ?? "")
    }
    var subtitle: String {
        if chat.pending {
            return chat.kind == "invite"
                ? L("Not opened yet", "Ещё не открыто") : L("Waiting for confirmation", "Ждём подтверждения")
        }
        var label = L("End-to-end encrypted", "Сквозное шифрование")
        if chat.group {
            let n = chat.people?.count ?? 1
            label = L(n == 1 ? "1 member" : "\(n) members", "Участников · \(n)") + " · " + label.lowercased()
        }
        if chat.strict?.active == true { label = L("Disappearing messages", "Исчезающие сообщения") }
        return label
    }
    var header: some View {
        HStack(spacing: 14) {
            Button {
                if let link = chat.link, chat.pending {
                    model.panel = .share(link)
                } else if !chat.pending {
                    model.details = true
                }
            } label: {
                HStack(spacing: 16) {
                    Avatar(name: chat.title, value: chat.avatar, size: 40, chat: chat)
                    VStack(alignment: .leading, spacing: 4) {
                        Text(chat.title).font(.fig(20, 600)).lineLimit(1)
                        HStack(spacing: 4) {
                            Icon(chat.pending ? "clock" : "lock", 16)
                            Text(subtitle).font(.fig(13)).lineLimit(1)
                        }.foregroundStyle(p.muted)
                    }
                }.contentShape(Rectangle())
            }.buttonStyle(.plain)
            Spacer()
            if let link = chat.link, chat.pending {
                IconButton("share-2", L("Share", "Поделиться")) { model.panel = .share(link) }
            } else if !chat.pending {
                IconButton("info", L("Chat information", "О чате")) { model.details = true }
            }
        }.frame(maxWidth: 760, minHeight: 70).padding(.horizontal, 24)
    }
    var body: some View {
        VStack(spacing: 0) {
            header
            if let link = chat.link, chat.pending {
                Button(L("Share the invitation link", "Поделиться приглашением")) { model.panel = .share(link) }
                    .buttonStyle(Pill(kind: .soft, fill: false, height: 38)).padding(.bottom, 10)
            }
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(spacing: 2) {
                        if chat.older == true, let first = chat.messages.first {
                            Button(L("Earlier messages", "Предыдущие сообщения")) { page("older", first) }
                                .buttonStyle(.link).padding(8)
                        }
                        ForEach(Array(chat.messages.enumerated()), id: \.element.id) { index, m in
                            let prev = index > 0 ? chat.messages[index - 1] : nil
                            let next = index + 1 < chat.messages.count ? chat.messages[index + 1] : nil
                            if prev?.date.dayLabel != m.date.dayLabel {
                                Text(m.date.dayLabel).font(.fig(13, 500)).foregroundStyle(p.muted).padding(
                                    .vertical, 5
                                ).padding(.horizontal, 12)
                                    .background(p.bg.opacity(0.9), in: Capsule()).padding(.vertical, 12)
                            }
                            if m.system {
                                Text(m.text).font(.fig(15)).foregroundStyle(p.muted).multilineTextAlignment(.center)
                                    .padding(.horizontal, 9).padding(.vertical, 5).background(
                                        p.bg.opacity(0.86), in: RoundedRectangle(cornerRadius: 12)
                                    ).padding(.vertical, 4)
                            } else {
                                Bubble(
                                    chat: chat, m: m, first: !together(prev, m), last: !together(m, next),
                                    reply: {
                                        editing = nil
                                        reply = m.key
                                    },
                                    edit: {
                                        reply = nil
                                        editing = m.key
                                        model.drafts[chat.id] = m.text
                                    }
                                ).id(m.id).background(
                                    highlight == m.id ? p.soft.opacity(0.55) : .clear,
                                    in: RoundedRectangle(cornerRadius: 16))
                            }
                        }
                        if chat.newer == true, let last = chat.messages.last {
                            HStack {
                                Button(L("Newer messages", "Следующие сообщения")) { page("newer", last) }
                                Button(L("Latest", "К последним")) { model.open(chat.id) }
                            }.buttonStyle(.link).padding(8)
                        }
                        ForEach(chat.scheduled ?? []) { item in
                            HStack {
                                Spacer()
                                VStack(alignment: .trailing, spacing: 6) {
                                    Text(item.text)
                                    HStack {
                                        Icon("calendar-clock", 16)
                                        Text(
                                            Date(milliseconds: item.at).formatted(
                                                date: .abbreviated, time: .shortened))
                                        Button(L("Send now", "Отправить")) {
                                            model.run("sendNow", ["id": chat.id, "key": item.id])
                                        }
                                        Button(L("Cancel", "Отменить")) {
                                            model.run("cancelSchedule", ["id": chat.id, "key": item.id])
                                        }
                                    }.font(.fig(13)).buttonStyle(.link)
                                }.padding(14).background(
                                    p.mine.opacity(0.9), in: RoundedRectangle(cornerRadius: 20))
                            }
                        }
                        Color.clear.frame(height: 4).id("end")
                    }.padding(.vertical, 10).frame(maxWidth: 760).padding(.horizontal, 24).frame(
                        maxWidth: .infinity)
                }.background(Wallpaper())
                    .onScrollGeometryChange(for: Bool.self) {
                        $0.visibleRect.maxY >= $0.contentSize.height - 70
                    } action: { _, end in
                        atEnd = end
                    }
                    .overlay(alignment: .bottomTrailing) {
                        if !atEnd {
                            Button {
                                withAnimation { proxy.scrollTo("end", anchor: .bottom) }
                            } label: {
                                Image(systemName: "arrow.down").frame(width: 40, height: 40).background(
                                    p.surface, in: Circle())
                            }.buttonStyle(.plain).padding()
                        }
                    }
                    .task(id: scrollTarget) {
                        await Task.yield()
                        if let id = model.targetMessage, chat.messages.contains(where: { $0.id == id }) {
                            proxy.scrollTo(id, anchor: .center)
                            highlight = id
                            try? await Task.sleep(for: .seconds(2))
                            if !Task.isCancelled { highlight = nil }
                        } else {
                            highlight = nil
                            proxy.scrollTo("end", anchor: .bottom)
                        }
                    }
                    .onChange(of: chat.messages.last?.id) { _, _ in
                        if chat.newer != true && highlight == nil && (atEnd || chat.messages.last?.mine == true) {
                            proxy.scrollTo("end", anchor: .bottom)
                        }
                    }
                    .onChange(of: chat.scheduled?.count) { _, _ in proxy.scrollTo("end", anchor: .bottom) }
            }
            if let percent = model.transfers[chat.id] {
                HStack {
                    ProgressView(value: Double(percent), total: 100)
                    Button(L("Cancel", "Отменить")) { model.run("cancelTransfer", ["id": chat.id]) }
                }.padding(.horizontal, 24)
            }
            if chat.blocked == true {
                Button(L("Unblock", "Разблокировать")) { model.run("block", ["id": chat.id, "on": false]) }
                    .buttonStyle(Pill(kind: .link))
            } else if chat.closed == true || ["declined", "rejected", "refused"].contains(chat.status) {
                Hint(L("This chat is closed.", "Чат закрыт.")).padding()
            } else {
                Composer(chat: chat, reply: $reply, editing: $editing)
                    .frame(maxWidth: 760).padding(.horizontal, 24).padding(.top, 8).padding(.bottom, 14)
            }
        }
        .onChange(of: chat.unread, initial: true) { _, _ in markRead() }
        .onChange(of: chat.newer) { _, _ in markRead() }
        .onChange(of: phase) { _, _ in markRead() }
        .onChange(of: model.panel == nil) { _, _ in markRead() }
    }
    func page(_ direction: String, _ message: Message) {
        model.targetMessage = message.id
        model.run("history", ["id": chat.id, "direction": direction, "key": message.key])
    }
    func markRead() {
        if phase == .active && model.panel == nil && !chat.pending && chat.newer != true {
            model.run("read", ["id": chat.id])
        }
    }
    func together(_ a: Message?, _ b: Message?) -> Bool {
        guard let a, let b, !a.system, !b.system else { return false }
        return a.mine == b.mine && a.sender == b.sender && b.ts - a.ts < 300000
            && Calendar.current.isDate(a.date, inSameDayAs: b.date)
    }
}

struct Bubble: View {
    @Environment(Messenger.self) var model
    @Environment(\.palette) var p
    let chat: Chat
    let m: Message
    let first, last: Bool
    let reply, edit: () -> Void
    @State var hovered = false
    @State var reactions = false
    @State var deleting = false
    @State var external: URL?
    var args: [String: Any] { ["id": chat.id, "key": m.key] }
    var interactive: Bool { !chat.pending && !m.deleted && m.kind == nil && chat.closed != true }
    var shape: UnevenRoundedRectangle {
        UnevenRoundedRectangle(
            topLeadingRadius: 22, bottomLeadingRadius: !m.mine && last ? 6 : 22,
            bottomTrailingRadius: m.mine && last ? 6 : 22, topTrailingRadius: 22, style: .circular)
    }
    var body: some View {
        HStack(spacing: 6) {
            if m.mine { Spacer(minLength: 78) }
            VStack(alignment: m.mine ? .trailing : .leading, spacing: 4) {
                content.contextMenu { menu }
                    .overlay(alignment: m.mine ? .leading : .trailing) {
                        if (hovered || reactions) && interactive {
                            tools.offset(x: m.mine ? -79 : 79)
                        }
                    }
                if !m.reactions.isEmpty {
                    HStack(spacing: 4) {
                        ForEach(m.reactions, id: \.emoji) { item in
                            Button {
                                react(item.emoji)
                            } label: {
                                Text(item.emoji + (item.count > 1 ? " \(item.count)" : "")).font(.fig(14))
                                    .padding(.vertical, 4).padding(.horizontal, 8).background(
                                        item.mine ? p.soft : p.surface, in: Capsule())
                            }.buttonStyle(.plain)
                        }
                    }
                }
                if m.failed || m.status == "retrying" {
                    Button(
                        m.failed
                            ? L("Not sent, tap to retry", "Не отправлено. Повторить")
                            : L("Waiting for relay. Retry now", "Ждём подтверждения. Повторить сейчас")
                    ) {
                        model.run("retry", args)
                    }.buttonStyle(.plain).font(.fig(13, 500)).foregroundStyle(m.failed ? p["danger"] : p.muted)
                }
            }.frame(maxWidth: 555, alignment: m.mine ? .trailing : .leading)
            if !m.mine { Spacer(minLength: 78) }
        }.contentShape(Rectangle()).padding(.top, first ? 8 : 0).onHover { hovered = $0 }
            .alert(L("Delete message?", "Удалить сообщение?"), isPresented: $deleting) {
                Button(L("Delete for me", "Удалить у меня"), role: .destructive) { erase(false) }
                if m.mine && !m.deleted {
                    Button(L("Delete for everyone", "Удалить у всех"), role: .destructive) { erase(true) }
                }
                Button(L("Cancel", "Отмена"), role: .cancel) {}
            }
            .alert(
                L("Open link?", "Открыть ссылку?"),
                isPresented: Binding(get: { external != nil }, set: { if !$0 { external = nil } }),
                presenting: external
            ) { url in
                Button(L("Open", "Открыть")) { NSWorkspace.shared.open(url) }
                Button(L("Cancel", "Отмена"), role: .cancel) {}
            } message: { url in
                Text(url.absoluteString)
            }
    }
    var content: some View {
        VStack(alignment: .leading, spacing: 5) {
            if first && !m.mine && chat.group, let sender = m.sender {
                Text(sender).font(.fig(13, 600)).foregroundStyle(p.primary)
            }
            if m.forwarded { Hint(L("Forwarded", "Переслано")) }
            if let quote = m.quote {
                Text(quote).lineLimit(2).font(.fig(14)).padding(8).background(
                    .black.opacity(0.08), in: RoundedRectangle(cornerRadius: 10))
            }
            if let file = m.file { FileView(file: file, id: chat.id, key: m.key) }
            if let poll = m.poll { PollView(poll: poll, chat: chat.id, message: m) }
            if !m.text.isEmpty {
                ViewThatFits(in: .horizontal) {
                    HStack(alignment: .lastTextBaseline, spacing: 12) {
                        text.fixedSize()
                        meta
                    }.fixedSize()
                    VStack(alignment: .trailing, spacing: 4) {
                        text.fixedSize(horizontal: false, vertical: true)
                        meta
                    }
                }
            } else {
                meta
            }
            if m.kind == "group-invite" || m.kind == "dm-invite" {
                if !m.accepted {
                    Button(L("Accept invitation", "Принять приглашение")) {
                        model.run("acceptShared", args) { model.open($0) }
                    }.buttonStyle(Pill(fill: false, height: 36))
                }
            }
            if !m.mine, let buttons = m.buttons {
                ForEach(buttons.indices, id: \.self) { i in
                    if buttons[i].count == 2 {
                        Button(buttons[i][0]) {
                            model.run("press", ["id": chat.id, "key": m.key, "text": buttons[i][1]])
                        }.buttonStyle(Pill(kind: .soft, fill: false, height: 36))
                    }
                }
            }
        }.padding(.vertical, 10).padding(.horizontal, 14)
            .foregroundStyle(m.mine ? p.onMine : p["on-bubble-theirs"])
            .background(m.mine ? p.mine : p["bubble-theirs"], in: shape)
            .environment(
                \.openURL,
                OpenURLAction { url in
                    if ["https", "http"].contains(url.scheme) {
                        external = url
                        return .handled
                    }
                    return .discarded
                })
    }
    var text: some View {
        Text(Self.linked(m.text)).font(.fig(p.size)).italic(m.deleted).textSelection(.enabled)
    }
    static let detector = try? NSDataDetector(types: NSTextCheckingResult.CheckingType.link.rawValue)
    static func linked(_ text: String) -> AttributedString {
        var string = AttributedString(text)
        detector?.enumerateMatches(in: text, range: NSRange(text.startIndex..., in: text)) { result, _, _ in
            if let result, let url = result.url, ["https", "http"].contains(url.scheme),
                let r = Range(result.range, in: string)
            {
                string[r].link = url
            }
        }
        return string
    }
    var meta: some View {
        HStack(spacing: 4) {
            if m.edited { Text(L("edited", "изм.")) }
            Text(m.date.time)
            if m.mine { Ticks(message: m) }
        }.font(.fig(12)).foregroundStyle(m.mine && p.colored ? p["bubble-mine-meta"] : p["bubble-theirs-meta"])
    }
    var tools: some View {
        HStack(spacing: 10) {
            Button(action: reply) { Icon("reply", 17) }.help(L("Reply", "Ответить"))
            Button {
                reactions.toggle()
            } label: {
                Icon("smile", 17)
            }.help(L("React", "Реакция"))
                .popover(isPresented: $reactions) {
                    HStack {
                        ForEach(emojis, id: \.self) { e in
                            Button(e) {
                                react(e)
                                reactions = false
                            }.font(.system(size: 22)).buttonStyle(.plain)
                        }
                    }.padding(12)
                }
        }.buttonStyle(.plain).padding(8).background(p.bg, in: Capsule()).fixedSize()
    }
    let emojis = ["❤️", "👍", "😂", "😮", "😢", "🙏"]
    func react(_ emoji: String) { model.run("react", ["id": chat.id, "key": m.key, "text": emoji]) }
    func erase(_ everyone: Bool) { model.run("erase", ["id": chat.id, "key": m.key, "on": everyone]) }
    @ViewBuilder var menu: some View {
        if interactive {
            Button(L("Reply", "Ответить"), action: reply)
            Menu(L("React", "Реакция")) { ForEach(emojis, id: \.self) { e in Button(e) { react(e) } } }
            if m.mine && m.poll == nil { Button(L("Edit", "Изменить"), action: edit) }
            if m.forwardable { Button(L("Forward", "Переслать")) { model.panel = .forward(chat.id, m.key) } }
            if m.mine && m.poll?.closed == false {
                Button(L("Close poll", "Завершить опрос")) { model.run("endPoll", args) }
            }
        }
        if !m.deleted { Button(L("Copy", "Скопировать")) { copyText(m.preview) } }
        if !chat.pending { Button(L("Delete", "Удалить"), role: .destructive) { deleting = true } }
    }
}
func copyText(_ text: String) {
    NSPasteboard.general.clearContents()
    NSPasteboard.general.setString(text, forType: .string)
}

struct PollView: View {
    @Environment(Messenger.self) var model
    @Environment(\.palette) var p
    let poll: Poll
    let chat: String
    let message: Message
    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(poll.question).font(.fig(17, 600))
            if poll.closed { Hint(L("Poll closed", "Голосование завершено")) }
            ForEach(poll.options.indices, id: \.self) { i in
                Button {
                    var selection = poll.mine
                    if selection.contains(i) {
                        selection.removeAll { $0 == i }
                    } else if poll.multi {
                        selection.append(i)
                    } else {
                        selection = [i]
                    }
                    model.run("vote", ["id": chat, "key": message.key, "choices": selection])
                } label: {
                    HStack {
                        Image(systemName: poll.mine.contains(i) ? "checkmark.circle.fill" : "circle")
                        Text(poll.options[i])
                        Spacer()
                        Text("\(poll.counts[i])")
                    }.padding(9).background(p.surface.opacity(0.6), in: RoundedRectangle(cornerRadius: 12))
                }.buttonStyle(.plain).disabled(poll.closed)
            }
        }.frame(minWidth: 225, maxWidth: 330)
    }
}
