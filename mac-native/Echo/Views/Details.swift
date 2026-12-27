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
                    IconButton("arrow-left", L("Back")) { model.details = false }
                    Text(chat.group ? L("Group details") : L("Chat details")).font(
                        .fig(26, 700))
                }
                Card {
                    VStack(spacing: 10) {
                        Avatar(name: chat.title, value: chat.avatar, size: 96, chat: chat)
                        Text(chat.title).font(.fig(26, 700))
                    }.frame(maxWidth: .infinity)
                    if chat.rename == true {
                        HStack {
                            Field(L("Name"), $name)
                            Button(L("Rename")) {
                                model.run("rename", ["id": chat.id, "text": String(name.trimmed.prefix(60))])
                            }
                            .buttonStyle(Pill(kind: .soft, fill: false)).disabled(
                                name.trimmed.isEmpty || name == chat.title)
                        }
                    }
                    if p.theme == "prairie" && p.accent == "auto" { hues }
                    toggle(L("Mute notifications"), "mute", chat.muted)
                    toggle(L("Archive", context: "toggle"), "archive", chat.archived)
                }
                if chat.group { members }
                Card {
                    Text(L("Safety code")).font(.fig(20, 600))
                    Hint(
                        L(
                            "Compare these ten emoji in person or over a trusted call. They should match in the same order."
                        ))
                    LazyVGrid(columns: Array(repeating: GridItem(.flexible()), count: 5)) {
                        ForEach(Array((chat.code ?? []).enumerated()), id: \.offset) { _, item in
                            Text(item).font(.system(size: 32))
                        }
                    }.padding(8)
                    if chat.verified == true {
                        Label(L("Verified"), systemImage: "checkmark.seal.fill").foregroundStyle(
                            p.primary)
                    } else {
                        Button(L("The codes match")) {
                            model.run("verify", ["id": chat.id, "code": chat.code ?? []])
                        }.buttonStyle(Pill(kind: .soft))
                    }
                }
                Card {
                    if !chat.group {
                        if chat.people?.contains(where: { $0.bot }) != true {
                            toggle(L("Strict privacy"), "strict", chat.strict?.me)
                            Hint(
                                L(
                                    "Both people must agree. Messages are delivered only while online and disappear after reading."
                                ))
                            if chat.strict?.peer == true {
                                Hint(L("Your contact enabled this setting."))
                            }
                        }
                        toggle(L("Block contact"), "block", chat.blocked)
                    } else if chat.admin != true && chat.closed != true {
                        Button(L("Leave group")) { leave = true }.buttonStyle(
                            Pill(kind: .danger)
                        )
                        .alert(L("Leave this group?"), isPresented: $leave) {
                            Button(L("Leave"), role: .destructive) { model.run("leave", ["id": chat.id]) }
                            Button(L("Cancel"), role: .cancel) {}
                        }
                    }
                    Button(L("Delete chat")) { model.deleting = chat.id }.buttonStyle(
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
            Text(L("Chat colour"))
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
            Text(L("Members")).font(.fig(20, 600))
            ForEach(chat.people ?? []) { person in
                HStack {
                    Avatar(name: person.name, value: person.avatar, size: 40)
                    Text(person.name + (person.me ? L(" (you)") : ""))
                    Spacer()
                    if person.admin { Hint(L("Admin")) }
                    if chat.admin == true && !person.me {
                        IconButton("user-minus", L("Remove")) { removing = person }
                    }
                }
            }
            if chat.admin == true {
                Button(L("Add members")) { model.panel = .members(chat.id) }.buttonStyle(
                    Pill(kind: .soft))
                if let link = chat.link {
                    ActionRow("link", L("Invitation link")) { model.panel = .share(link) }
                    toggle(L("Approve each newcomer"), "approval", chat.approval)
                    ForEach(chat.requests ?? []) { r in
                        HStack {
                            Text(r.name)
                            Spacer()
                            Button(L("Accept")) { review(r, true) }.buttonStyle(
                                Pill(kind: .soft, fill: false, height: 36))
                            Button(L("Decline")) { review(r, false) }.buttonStyle(
                                Pill(kind: .danger, fill: false, height: 36))
                        }
                    }
                    Button(L("Revoke link")) { confirming = true }.buttonStyle(
                        Pill(kind: .danger)
                    )
                    .alert(L("Revoke this invitation link?"), isPresented: $confirming) {
                        Button(L("Revoke"), role: .destructive) {
                            model.run("deleteLink", ["id": chat.id])
                        }
                        Button(L("Cancel"), role: .cancel) {}
                    }
                }
            }
        }.alert(
            L("Remove member?"),
            isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }), presenting: removing
        ) { person in
            Button(L("Remove"), role: .destructive) {
                model.run("remove", ["id": chat.id, "key": person.id])
            }
            Button(L("Cancel"), role: .cancel) {}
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
                    Text(L("Posts")).font(.fig(26, 700))
                    Spacer()
                    Button(hasGroup ? L("New post") : L("New group")) {
                        model.panel = hasGroup ? .post : .group
                    }.buttonStyle(Pill(kind: .soft, fill: false, height: 42))
                }
                if model.data.posts.isEmpty {
                    VStack(spacing: 14) {
                        Logo(size: 56)
                        Text(L("Posts from your groups")).font(.fig(20, 600))
                        Hint(
                            hasGroup
                                ? L("Share something with your group.")
                                : L("Create or join a group to see posts here."))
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
                            Button(L(word.capitalized)) {
                                model.run("take", ["id": group.id, "key": post.id, "text": word])
                            }
                        }
                    }
                    Button(L("Hide")) { model.run("hidePost", args) }
                    if post.mine || group.admin == true {
                        Button(L("Delete"), role: .destructive) { model.run("deletePost", args) }
                    }
                } label: {
                    Icon("ellipsis")
                }.menuStyle(.borderlessButton).frame(width: 42)
            }
            if let file = post.file { FileView(file: file, id: group.id, key: post.id, post: true) }
            if !post.text.isEmpty { Text(post.text).textSelection(.enabled) }
            if post.status == "failed" || post.status == "retrying" {
                Button(L("Retry")) { model.run("retryPost", args) }.buttonStyle(.link)
            }
            ForEach(post.takes.indices, id: \.self) { i in Hint(post.takes[i]) }
            ForEach(post.replies) { comment in
                HStack(alignment: .top) {
                    Text(comment.name).font(.fig(15, 600))
                    Text(comment.text).font(.fig(15)).textSelection(.enabled)
                }
            }
            HStack {
                Field(L("Reply"), $reply).onSubmit(send)
                IconButton("send-horizontal", L("Send"), action: send).disabled(reply.trimmed.isEmpty)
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
            Picker(L("Group"), selection: $id) { ForEach(groups) { g in Text(g.title).tag(g.id) } }
                .onAppear { id = groups.first?.id ?? "" }
            Picker(L("Category"), selection: $type) {
                ForEach(["news", "opinion", "humour", "question", "good", "help"], id: \.self) { item in
                    Text(L(item.capitalized)).tag(item)
                }
            }
            Field(L("Write a post"), $text, lines: 5)
            Toggle(L("Allow sharing"), isOn: $sharing).toggleStyle(.switch)
            Button(L("Publish")) {
                model.run("post", ["id": id, "text": text.trimmed, "type": type, "on": sharing]) { _ in
                    model.panel = nil
                }
            }.buttonStyle(Pill()).disabled(text.trimmed.isEmpty || id.isEmpty || model.busy > 0)
        }
    }
}
