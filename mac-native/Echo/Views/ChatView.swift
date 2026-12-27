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

    private var scrollTarget: String {
        let request = String(model.targetRevision)
        guard model.targetMessage != nil else { return request + (chat.newer == true ? "/older" : "/latest") }
        return request + "/" + (chat.messages.first?.id ?? "")
    }
    var paused: Bool { !model.data.onNetwork(chat) }
    var subtitle: String {
        if paused {
            return chat.net == "tor"
                ? L("Tor · Paused") : L("Direct · Paused")
        }
        if chat.pending {
            return chat.kind == "invite"
                ? L("Not opened yet") : L("Waiting for confirmation")
        }
        var label = L("End-to-end encrypted")
        if chat.group {
            let n = chat.people?.count ?? 1
            let members = n == 1 ? L("1 member") : String(format: L("%ld members"), n)
            label = members + " · " + label.lowercased()
        }
        if chat.strict?.active == true { label = L("Disappearing messages") }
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
                HStack(spacing: 10) {
                    Avatar(name: chat.title, value: chat.avatar, size: 36, chat: chat)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(chat.title).font(.fig(18, 600)).lineLimit(1)
                        HStack(spacing: 4) {
                            Icon(chat.pending ? "clock" : "lock", 16)
                            Text(subtitle).font(.fig(13)).lineLimit(1)
                        }.foregroundStyle(p.muted)
                    }
                }.contentShape(Rectangle())
            }.buttonStyle(.plain)
            Spacer()
            if let link = chat.link, chat.pending {
                IconButton("share-2", L("Share")) { model.panel = .share(link) }
            } else if !chat.pending {
                IconButton("info", L("Chat information")) { model.details = true }
            }
        }.padding(.horizontal, ChatLayout.sideInset).windowHeader()
    }
    var body: some View {
        VStack(spacing: 0) {
            header.disabled(paused)
            if !paused, let link = chat.link, chat.pending {
                Button(L("Share the invitation link")) { model.panel = .share(link) }
                    .buttonStyle(Pill(kind: .soft, fill: false, height: 38)).padding(.bottom, 10)
            }
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(spacing: 3) {
                        if chat.older == true, let first = chat.messages.first {
                            Button(L("Earlier messages")) { page("older", first) }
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
                                        if editing != nil { model.drafts[chat.id] = "" }
                                        editing = nil
                                        reply = m.key
                                    },
                                    edit: {
                                        reply = nil
                                        editing = m.key
                                        model.drafts[chat.id] = m.text
                                    }
                                ).disabled(paused).id(m.id).background(
                                    highlight == m.id ? p.soft.opacity(0.55) : .clear,
                                    in: RoundedRectangle(cornerRadius: 16))
                            }
                        }
                        if chat.newer == true, let last = chat.messages.last {
                            HStack {
                                Button(L("Newer messages")) { page("newer", last) }
                                Button(L("Latest")) { model.open(chat.id) }
                            }.buttonStyle(.link).padding(8)
                        }
                        ForEach(chat.scheduled ?? []) { item in
                            HStack {
                                Spacer()
                                BubbleStack {
                                    if let quote = item.quote { QuoteLink(quote: quote, chat: chat, mine: true) }
                                    Text(item.text).font(.system(size: p.size))
                                    HStack {
                                        Icon("calendar-clock", 16)
                                        Text(
                                            Date(milliseconds: item.at).formatted(
                                                date: .abbreviated, time: .shortened))
                                        Button(L("Send now")) {
                                            model.run("sendNow", ["id": chat.id, "key": item.id])
                                        }
                                        Button(L("Cancel", context: "action")) {
                                            model.run("cancelSchedule", ["id": chat.id, "key": item.id])
                                        }
                                    }.font(.fig(13)).buttonStyle(.link).disabled(paused)
                                }.messageBubble(p, mine: true)
                            }
                        }
                        Color.clear.frame(height: 4).id("end")
                    }.padding(.vertical, 10).padding(.horizontal, ChatLayout.sideInset + 5)
                        .frame(maxWidth: .infinity)
                }.background(Wallpaper())
                    .defaultScrollAnchor(.bottom, for: .initialOffset)
                    .defaultScrollAnchor(atEnd && model.targetMessage == nil ? .bottom : nil, for: .sizeChanges)
                    .onScrollGeometryChange(for: Bool.self) {
                        $0.visibleRect.maxY >= $0.contentSize.height - 70
                    } action: { _, end in
                        atEnd = end
                    }
                    .overlay(alignment: .bottomTrailing) {
                        if !atEnd || chat.newer == true {
                            Button {
                                model.showLatest(in: chat.id)
                            } label: {
                                Image(systemName: "arrow.down").frame(width: 40, height: 40).background(
                                    p.surface, in: Circle())
                            }.buttonStyle(.plain).padding()
                        }
                    }
                    .task(id: scrollTarget) {
                        await Task.yield()
                        guard !Task.isCancelled else { return }
                        highlight = nil
                        if let id = model.targetMessage {
                            guard chat.messages.contains(where: { $0.id == id }) else { return }
                            proxy.scrollTo(id, anchor: .center)
                            highlight = id
                            try? await Task.sleep(for: .seconds(2))
                            if !Task.isCancelled { highlight = nil }
                        } else {
                            proxy.scrollTo("end", anchor: .bottom)
                        }
                    }
                    .onChange(of: chat.messages.last?.id) { _, _ in
                        if chat.newer != true && highlight == nil && (atEnd || chat.messages.last?.mine == true) {
                            proxy.scrollTo("end", anchor: .bottom)
                        }
                    }
                    .onChange(of: chat.scheduled?.count) { _, _ in proxy.scrollTo("end", anchor: .bottom) }
                    // The sidebar preview and the full page share the same last message.
                    .id(chat.previewOnly == true)
            }
            VStack(spacing: 0) {
                if let percent = model.transfers[chat.id] {
                    HStack {
                        ProgressView(value: Double(percent), total: 100)
                        Button(L("Cancel", context: "action")) { model.run("cancelTransfer", ["id": chat.id]) }
                    }.padding(.top, 8)
                }
                footer
            }
            .padding(.horizontal, ChatLayout.sideInset)
            .frame(maxWidth: .infinity, minHeight: ChatLayout.bottomBarHeight)
            .overlay(alignment: .top) { p["line"].frame(height: 1) }
        }
        .onChange(of: paused) { _, _ in markRead() }
        .onChange(of: chat.unread, initial: true) { _, _ in markRead() }
        .onChange(of: chat.newer) { _, _ in markRead() }
        .onChange(of: phase) { _, _ in markRead() }
        .onChange(of: model.panel == nil) { _, _ in markRead() }
    }
    @ViewBuilder private var footer: some View {
        if paused {
            HStack {
                Image(systemName: "pause.circle")
                Hint(
                    chat.net == "tor"
                        ? L("Turn on Tor to resume this chat.")
                        : L("Turn off Tor to resume this chat."))
                Button(L("Settings")) { model.panel = .settings }.buttonStyle(.link)
            }.padding(.vertical)
        } else if chat.blocked == true {
            Button(L("Unblock")) { model.run("block", ["id": chat.id, "on": false]) }
                .buttonStyle(Pill(kind: .link))
        } else if chat.closed == true || ["declined", "rejected", "refused"].contains(chat.status) {
            Hint(L("This chat is closed.")).padding(.vertical)
        } else {
            Composer(chat: chat, reply: $reply, editing: $editing)
                .padding(.vertical, 8)
        }
    }
    func page(_ direction: String, _ message: Message) {
        model.targetMessage = message.id
        model.run("history", ["id": chat.id, "direction": direction, "key": message.key])
    }
    func markRead() {
        if !paused && phase == .active && model.panel == nil && !chat.pending && chat.newer != true {
            model.run("read", ["id": chat.id])
        }
    }
    func together(_ a: Message?, _ b: Message?) -> Bool {
        guard let a, let b, !a.system, !b.system else { return false }
        return a.mine == b.mine && (a.senderID ?? a.sender) == (b.senderID ?? b.sender) && b.ts - a.ts < 300000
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
    @State private var lastLineEnd: CGFloat?
    @State var hovered = false
    @State var reactions = false
    @State var deleting = false
    @State var external: URL?
    var args: [String: Any] { ["id": chat.id, "key": m.key] }
    var interactive: Bool { !chat.pending && !m.deleted && m.kind == nil && chat.closed != true }
    var sender: String { chat.author(m.sender, m.senderID) }
    var body: some View {
        HStack(alignment: .bottom, spacing: 7) {
            if m.mine {
                Spacer(minLength: 72)
            } else if chat.group {
                if last {
                    Avatar(name: sender, value: chat.people?.first { $0.id == m.senderID }?.avatar, size: 36)
                } else {
                    Color.clear.frame(width: 36, height: 1)
                }
            }
            VStack(alignment: m.mine ? .trailing : .leading, spacing: 4) {
                content.contextMenu { menu }
                    .overlay(alignment: m.mine ? .leading : .trailing) {
                        if (hovered || reactions) && interactive {
                            tools.offset(x: m.mine ? -69 : 69)
                        }
                    }
                if m.failed || m.status == "retrying" {
                    Button(
                        m.failed
                            ? L("Not sent, tap to retry")
                            : L("Waiting for relay. Retry now")
                    ) {
                        model.run("retry", args)
                    }.buttonStyle(.plain).font(.fig(13, 500)).foregroundStyle(m.failed ? p["danger"] : p.muted)
                }
            }.frame(maxWidth: 555, alignment: m.mine ? .trailing : .leading)
            if !m.mine { Spacer(minLength: 72) }
        }.contentShape(Rectangle()).padding(.top, first ? 2 : 0).onHover { hovered = $0 }
            .alert(L("Delete message?"), isPresented: $deleting) {
                Button(L("Delete for me"), role: .destructive) { erase(false) }
                if m.mine && !m.deleted {
                    Button(L("Delete for everyone"), role: .destructive) { erase(true) }
                }
                Button(L("Cancel"), role: .cancel) {}
            }
            .alert(
                L("Open link?"),
                isPresented: Binding(get: { external != nil }, set: { if !$0 { external = nil } }),
                presenting: external
            ) { url in
                Button(L("Open")) { NSWorkspace.shared.open(url) }
                Button(L("Cancel"), role: .cancel) {}
            } message: { url in
                Text(
                    (model.data.tor
                        ? L("Your browser may open this link outside Tor.\n\n") : "") + url.absoluteString)
            }
    }
    @ViewBuilder var content: some View {
        if m.text.isEmpty, m.quote == nil, !m.forwarded, !m.deleted, let file = m.file,
            file.mime?.hasPrefix("image/") == true, let image = file.thumbnailImage
        {
            VStack(alignment: m.mine ? .trailing : .leading, spacing: 4) {
                FileView(file: file, id: chat.id, key: m.key, photo: image)
                    .help(L("Save") + " · " + file.name)
                    .overlay(alignment: .bottomTrailing) {
                        timestamp(onPhoto: true).padding(.vertical, 2).padding(.horizontal, 6)
                            .background(.black.opacity(0.48), in: Capsule()).padding(6).allowsHitTesting(false)
                    }
                if !m.reactions.isEmpty { MessageFooter(withTime: false) { chips } }
            }
        } else {
            bubble
        }
    }
    var bubble: some View {
        BubbleStack {
            if first && !m.mine && chat.group {
                Text(sender).font(.system(size: max(13, p.size - 1), weight: .medium))
                    .foregroundStyle(p.nameColor(sender)).lineLimit(1)
            }
            if m.forwarded {
                Text(L("Forwarded")).font(.system(size: 13)).foregroundStyle(p.meta(m.mine))
            }
            if let quote = m.quote { QuoteLink(quote: quote, chat: chat, mine: m.mine) }
            if let file = m.file { FileView(file: file, id: chat.id, key: m.key) }
            if let poll = m.poll { PollView(poll: poll, chat: chat.id, message: m) }
            if let invitation = m.invitation {
                invite(invitation)
            } else if !m.reactions.isEmpty {
                if !m.text.isEmpty { text }
                MessageFooter {
                    chips
                    meta
                }
            } else if !m.text.isEmpty {
                MessageFooter(lastLineEnd: lastLineEnd) {
                    text.onPreferenceChange(Text.LayoutKey.self) { layouts in
                        guard let line = layouts.first?.layout.last else { return }
                        lastLineEnd = line.origin.x + line.typographicBounds.width
                    }
                    meta
                }
            } else {
                meta.frame(maxWidth: .infinity, alignment: .trailing)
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
        }.messageBubble(p, mine: m.mine, first: first, last: last)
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
    func invite(_ invitation: ChatInvitation) -> some View {
        let group = m.kind == "group-invite"
        let target = invitation.chatID.flatMap { model.data.chat($0) }
        let title =
            group ? L("Group invitation") : L("Chat invitation")
        let label = HStack(spacing: 8) {
            Icon(group ? "users" : "user-plus", 19)
                .frame(width: 35, height: 35).background(p.meta(m.mine).opacity(0.12), in: Circle())
            VStack(alignment: .leading, spacing: 1) {
                Text(title).font(.system(size: 12)).foregroundStyle(p.meta(m.mine))
                Text(invitation.title).font(.system(size: p.size, weight: .medium))
                    .fixedSize(horizontal: false, vertical: true)
            }
            if target != nil { Icon("chevron-right", 15) }
        }.contentShape(Rectangle())
        return VStack(alignment: .leading, spacing: 7) {
            HStack(alignment: .bottom, spacing: 12) {
                if let target {
                    Button {
                        model.open(target.id)
                    } label: {
                        label
                    }
                    .buttonStyle(.plain).help(
                        group ? L("Open group") : L("Open chat"))
                } else {
                    label
                }
                meta
            }
            if m.canAcceptInvitation {
                Button(L("Accept invitation")) {
                    model.run("acceptShared", args) { model.open($0) }
                }.buttonStyle(Pill(fill: false, height: 34))
            }
        }
    }
    var chips: some View {
        ForEach(m.reactions, id: \.emoji) { item in
            let people = item.people.compactMap { id in chat.people?.first { $0.id == id } }
            Button {
                react(item.emoji)
            } label: {
                HStack(spacing: 4) {
                    Text(item.emoji).font(.system(size: 15))
                    if item.count == people.count {
                        HStack(spacing: -4) {
                            ForEach(people) { person in
                                Avatar(name: person.name, value: person.avatar, size: 20)
                            }
                        }
                    } else if item.count > 1 {
                        Text(String(item.count)).font(.system(size: 13, weight: .medium))
                    }
                }
                .padding(.vertical, 3).padding(.horizontal, 6)
                .foregroundStyle(item.mine ? p["on-primary"] : p.meta(m.mine))
                .background(item.mine ? p.reaction : p.meta(m.mine).opacity(0.12), in: Capsule())
            }.buttonStyle(.plain).disabled(!interactive)
        }
    }
    var text: some View {
        Text(Self.linked(m.text)).font(.system(size: p.size)).italic(m.deleted)
            .tint(p.link(m.mine)).textSelection(.enabled).fixedSize(horizontal: false, vertical: true)
    }
    static let detector = try? NSDataDetector(types: NSTextCheckingResult.CheckingType.link.rawValue)
    static func linked(_ text: String) -> AttributedString {
        var string = AttributedString(text)
        detector?.enumerateMatches(in: text, range: NSRange(text.startIndex..., in: text)) { result, _, _ in
            if let result, let url = result.url, ["https", "http"].contains(url.scheme),
                let r = Range(result.range, in: string)
            {
                string[r].link = url
                string[r].underlineStyle = .single
            }
        }
        return string
    }
    var meta: some View { timestamp(onPhoto: false) }
    func timestamp(onPhoto: Bool) -> some View {
        HStack(spacing: 4) {
            if m.edited { Text(L("edited")) }
            Text(m.date.time)
            if m.mine { Ticks(message: m, inBubble: true, onPhoto: onPhoto) }
        }.font(.system(size: 12)).foregroundStyle(onPhoto ? .white : p.meta(m.mine)).fixedSize()
    }
    var tools: some View {
        HStack(spacing: 10) {
            Button(action: reply) { Icon("reply", 17) }.help(L("Reply"))
            Button {
                reactions.toggle()
            } label: {
                Icon("smile", 17)
            }.help(L("React"))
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
            Button(L("Reply"), action: reply)
            Menu(L("React")) { ForEach(emojis, id: \.self) { e in Button(e) { react(e) } } }
            if m.mine && m.poll == nil { Button(L("Edit"), action: edit) }
            if m.forwardable { Button(L("Forward")) { model.panel = .forward(chat.id, m.key) } }
            if m.mine && m.poll?.closed == false {
                Button(L("Close poll")) { model.run("endPoll", args) }
            }
        }
        if !m.deleted { Button(L("Copy")) { copyText(m.preview) } }
        if !chat.pending { Button(L("Delete"), role: .destructive) { deleting = true } }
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
            if poll.closed { Hint(L("Poll closed")) }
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
