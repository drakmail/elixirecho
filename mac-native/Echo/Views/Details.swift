import SwiftUI

struct DetailsView: View {
    @Environment(Messenger.self) var model
    @Environment(\.palette) var p
    let chat: Chat
    @State private var name = ""
    @State private var confirming = false
    @State private var removing: Person?
    @State private var leave = false
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                HStack {
                    IconButton("arrow-left", L("Back", "Назад")) { model.details = false }
                    Text(chat.group ? L("Group details", "О группе") : L("Chat details", "О чате")).font(
                        .fig(26, 700))
                }
                Card {
                    VStack(spacing: 10) {
                        Avatar(name: chat.title, value: chat.avatar, size: 96, chat: chat)
                        Text(chat.title).font(.fig(26, 700))
                    }.frame(maxWidth: .infinity)
                    if chat.rename == true {
                        HStack {
                            Field(L("Name", "Имя"), $name)
                            Button(L("Rename", "Переименовать")) {
                                model.run("rename", ["id": chat.id, "text": String(name.trimmed.prefix(60))])
                            }
                            .buttonStyle(Pill(kind: .soft, fill: false)).disabled(
                                name.trimmed.isEmpty || name == chat.title)
                        }
                    }
                    if p.theme == "prairie" && p.accent == "auto" { hues }
                    toggle(L("Mute notifications", "Без уведомлений"), "mute", chat.muted)
                    toggle(L("Archive", "В архиве"), "archive", chat.archived)
                }
                if chat.group { members }
                Card {
                    Text(L("Safety code", "Код безопасности")).font(.fig(20, 600))
                    Hint(
                        L(
                            "Compare these ten emoji in person or over a trusted call. They should match in the same order.",
                            "Сверьте эти десять эмодзи при встрече или по доверенному каналу связи. Порядок должен совпадать."
                        ))
                    LazyVGrid(columns: Array(repeating: GridItem(.flexible()), count: 5)) {
                        ForEach(Array((chat.code ?? []).enumerated()), id: \.offset) { _, item in
                            Text(item).font(.system(size: 32))
                        }
                    }.padding(8)
                    if chat.verified == true {
                        Label(L("Verified", "Проверено"), systemImage: "checkmark.seal.fill").foregroundStyle(
                            p.primary)
                    } else {
                        Button(L("The codes match", "Коды совпадают")) {
                            model.run("verify", ["id": chat.id, "code": chat.code ?? []])
                        }.buttonStyle(Pill(kind: .soft))
                    }
                }
                Card {
                    if !chat.group {
                        if chat.people?.contains(where: { $0.bot }) != true {
                            toggle(L("Strict privacy", "Строгая приватность"), "strict", chat.strict?.me)
                            Hint(
                                L(
                                    "Both people must agree. Messages are delivered only while online and disappear after reading.",
                                    "Включается по согласию обоих. Сообщения доставляются только онлайн и исчезают после прочтения."
                                ))
                            if chat.strict?.peer == true {
                                Hint(L("Your contact enabled this setting.", "Собеседник включил этот режим."))
                            }
                        }
                        toggle(L("Block contact", "Заблокировать контакт"), "block", chat.blocked)
                    } else if chat.admin != true && chat.closed != true {
                        Button(L("Leave group", "Выйти из группы")) { leave = true }.buttonStyle(
                            Pill(kind: .danger)
                        )
                        .alert(L("Leave this group?", "Выйти из группы?"), isPresented: $leave) {
                            Button(L("Leave", "Выйти"), role: .destructive) { model.run("leave", ["id": chat.id]) }
                            Button(L("Cancel", "Отмена"), role: .cancel) {}
                        }
                    }
                    Button(L("Delete chat", "Удалить чат")) { model.deleting = chat.id }.buttonStyle(
                        Pill(kind: .danger))
                }
            }.frame(maxWidth: 650).padding(20).frame(maxWidth: .infinity)
        }.background(Wallpaper()).onAppear { name = chat.title }
    }
    func toggle(_ title: String, _ action: String, _ value: Bool?) -> some View {
        Toggle(title, isOn: Binding(get: { value == true }, set: { model.run(action, ["id": chat.id, "on": $0]) }))
            .toggleStyle(.switch)
    }
    var hues: some View {
        HStack {
            Text(L("Chat colour", "Цвет чата"))
            Spacer()
            ForEach(Palette.hues, id: \.self) { hue in
                let color = Palette.table["hue-" + hue + (p.dark ? "-dark" : "-light")]?["primary"] ?? p.primary
                Button {
                    model.run("hue", ["id": chat.id, "text": hue])
                } label: {
                    Circle().fill(color).frame(width: 30, height: 30)
                        .overlay { if chat.hue == hue { Icon("check", 16).foregroundStyle(p.bg) } }
                }.buttonStyle(.plain).help(hue)
            }
        }
    }
    var members: some View {
        Card {
            Text(L("Members", "Участники")).font(.fig(20, 600))
            ForEach(chat.people ?? []) { person in
                HStack {
                    Avatar(name: person.name, value: person.avatar, size: 40)
                    Text(person.name + (person.me ? L(" (you)", " (вы)") : ""))
                    Spacer()
                    if person.admin { Hint(L("Admin", "Администратор")) }
                    if chat.admin == true && !person.me {
                        IconButton("user-minus", L("Remove", "Удалить")) { removing = person }
                    }
                }
            }
            if chat.admin == true {
                Button(L("Add members", "Добавить участников")) { model.panel = .members(chat.id) }.buttonStyle(
                    Pill(kind: .soft))
                if let link = chat.link {
                    ActionRow("link", L("Invitation link", "Пригласительная ссылка")) { model.panel = .share(link) }
                    toggle(L("Approve each newcomer", "Подтверждать вступление"), "approval", chat.approval)
                    ForEach(chat.requests ?? []) { r in
                        HStack {
                            Text(r.name)
                            Spacer()
                            Button(L("Accept", "Принять")) { review(r, true) }.buttonStyle(
                                Pill(kind: .soft, fill: false, height: 36))
                            Button(L("Decline", "Отклонить")) { review(r, false) }.buttonStyle(
                                Pill(kind: .danger, fill: false, height: 36))
                        }
                    }
                    Button(L("Revoke link", "Отозвать ссылку")) { confirming = true }.buttonStyle(
                        Pill(kind: .danger)
                    )
                    .alert(L("Revoke this invitation link?", "Отозвать ссылку?"), isPresented: $confirming) {
                        Button(L("Revoke", "Отозвать"), role: .destructive) {
                            model.run("deleteLink", ["id": chat.id])
                        }
                        Button(L("Cancel", "Отмена"), role: .cancel) {}
                    }
                }
            }
        }.alert(
            L("Remove member?", "Удалить участника?"),
            isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }), presenting: removing
        ) { person in
            Button(L("Remove", "Удалить"), role: .destructive) {
                model.run("remove", ["id": chat.id, "key": person.id])
            }
            Button(L("Cancel", "Отмена"), role: .cancel) {}
        }
    }
    func review(_ r: JoinRequest, _ approve: Bool) {
        model.run("review", ["id": chat.id, "key": r.id, "on": approve])
    }
}

struct PostsView: View {
    @Environment(Messenger.self) var model
    var hasGroup: Bool { model.data.active.contains(where: { $0.group }) }
    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 16) {
                HStack {
                    Text(L("Posts", "Посты")).font(.fig(26, 700))
                    Spacer()
                    Button(hasGroup ? L("New post", "Новый пост") : L("New group", "Новая группа")) {
                        model.panel = hasGroup ? .post : .group
                    }.buttonStyle(Pill(kind: .soft, fill: false, height: 42))
                }
                if model.data.posts.isEmpty {
                    VStack(spacing: 14) {
                        Logo(size: 56)
                        Text(L("Posts from your groups", "Публикации из ваших групп")).font(.fig(20, 600))
                        Hint(
                            hasGroup
                                ? L("Share something with your group.", "Поделитесь новостями с группой.")
                                : L(
                                    "Create or join a group to see posts here.",
                                    "Создайте группу или вступите в неё, чтобы видеть здесь публикации."))
                    }.frame(maxWidth: .infinity).padding(.top, 50)
                }
                ForEach(model.data.posts) { post in
                    if let group = model.data.chat(post.chat) { PostCard(post: post, group: group) }
                }
            }.frame(maxWidth: 640).padding(22).frame(maxWidth: .infinity)
        }
    }
}
struct PostCard: View {
    @Environment(Messenger.self) var model
    let post: Post
    let group: Chat
    @State var reply = ""
    var args: [String: Any] { ["id": group.id, "key": post.id] }
    var body: some View {
        Card {
            HStack {
                Button {
                    model.open(group.id)
                } label: {
                    HStack {
                        Avatar(name: group.title, value: group.avatar, size: 40, chat: group)
                        VStack(alignment: .leading) {
                            Text(group.title).font(.fig(17, 600))
                            Hint(post.name + " · " + Date(milliseconds: post.ts).inList)
                        }
                    }
                }.buttonStyle(.plain)
                Spacer()
                Menu {
                    if !post.mine {
                        ForEach(["insightful", "funny", "touching", "useful", "aggressive", "dubious"], id: \.self)
                        { word in
                            Button(postLabel(word)) {
                                model.run("take", ["id": group.id, "key": post.id, "text": word])
                            }
                        }
                    }
                    Button(L("Hide", "Скрыть")) { model.run("hidePost", args) }
                    if post.mine || group.admin == true {
                        Button(L("Delete", "Удалить"), role: .destructive) { model.run("deletePost", args) }
                    }
                } label: {
                    Icon("ellipsis")
                }.menuStyle(.borderlessButton).frame(width: 42)
            }
            if let file = post.file { FileView(file: file, id: group.id, key: post.id, post: true) }
            if !post.text.isEmpty { Text(post.text).textSelection(.enabled) }
            if post.status == "failed" || post.status == "retrying" {
                Button(L("Retry", "Повторить")) { model.run("retryPost", args) }.buttonStyle(.link)
            }
            ForEach(post.takes.indices, id: \.self) { i in Hint(post.takes[i]) }
            ForEach(post.replies) { comment in
                HStack(alignment: .top) {
                    Text(comment.name).font(.fig(15, 600))
                    Text(comment.text).font(.fig(15)).textSelection(.enabled)
                }
            }
            HStack {
                Field(L("Reply", "Ответить"), $reply).onSubmit(send)
                IconButton("send-horizontal", L("Send", "Отправить"), action: send).disabled(reply.trimmed.isEmpty)
            }
        }
    }
    func send() {
        guard !reply.trimmed.isEmpty else { return }
        model.run("replyPost", ["id": group.id, "key": post.id, "text": reply.trimmed]) { _ in reply = "" }
    }
}
struct PostForm: View {
    @Environment(Messenger.self) var model
    @State var id = ""
    @State var text = ""
    @State var type = "news"
    @State var sharing = false
    var groups: [Chat] { model.data.active.filter { $0.group } }
    var body: some View {
        Card {
            Picker(L("Group", "Группа"), selection: $id) { ForEach(groups) { g in Text(g.title).tag(g.id) } }
                .onAppear { id = groups.first?.id ?? "" }
            Picker(L("Category", "Категория"), selection: $type) {
                ForEach(["news", "opinion", "humour", "question", "good", "help"], id: \.self) { item in
                    Text(postLabel(item)).tag(item)
                }
            }
            Field(L("Write a post", "Текст публикации"), $text, lines: 5)
            Toggle(L("Allow sharing", "Разрешить делиться"), isOn: $sharing).toggleStyle(.switch)
            Button(L("Publish", "Опубликовать")) {
                model.run("post", ["id": id, "text": text.trimmed, "type": type, "on": sharing]) { _ in
                    model.panel = nil
                }
            }.buttonStyle(Pill()).disabled(text.trimmed.isEmpty || id.isEmpty || model.busy > 0)
        }
    }
}

private func postLabel(_ item: String) -> String {
    let labels = [
        "news": "Новости", "opinion": "Мнение", "humour": "Юмор", "question": "Вопрос", "good": "Хорошие новости",
        "help": "Помощь", "insightful": "Содержательно", "funny": "Забавно", "touching": "Трогательно",
        "useful": "Полезно", "aggressive": "Агрессивно", "dubious": "Сомнительно",
    ]
    return L(item.capitalized, labels[item] ?? item)
}
