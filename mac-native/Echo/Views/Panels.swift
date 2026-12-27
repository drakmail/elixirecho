import CoreImage
import SwiftUI
import UniformTypeIdentifiers

struct PanelView: View {
    @Environment(Messenger.self) var model
    @Environment(\.palette) var p
    var title: String {
        switch model.panel {
        case .compose: return L("New message")
        case .open: return L("Open Echo link")
        case .group: return L("New group")
        case .share: return L("Invitation link", context: "title")
        case .pairing: return L("Link a device")
        case .settings: return L("Profile and settings")
        case .appearance: return L("Appearance")
        case .password: return L("Passphrase")
        case .schedule: return L("Send later")
        case .poll: return L("New poll")
        case .forward: return L("Forward to")
        case .members: return L("Add members")
        case .post: return L("New post", context: "title")
        case nil: return ""
        }
    }
    func close() {
        switch model.panel {
        case .appearance, .password: model.panel = .settings
        default: model.panel = nil
        }
    }
    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 6) {
                IconButton("arrow-left", L("Back"), action: close).keyboardShortcut(.cancelAction)
                Text(title).font(.fig(26, 700))
                Spacer()
                if model.busy > 0 { ProgressView().controlSize(.small) }
            }.padding(.horizontal, 16).padding(.vertical, 10)
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    contents
                }.padding(.horizontal, 24).padding(.bottom, 24).frame(maxWidth: .infinity)
            }.id(title)
        }.frame(width: 640, height: 560).background(p.bg)
            .alert("Echo", isPresented: Binding(get: { model.error != nil }, set: { if !$0 { model.error = nil } }))
        {
            Button("OK", role: .cancel) {}
        } message: {
            Text(model.error ?? "")
        }
    }
    @ViewBuilder var contents: some View {
        switch model.panel {
        case .compose(let c): ComposeView(contact: c)
        case .open: OpenLink()
        case .group: GroupForm()
        case .share(let url):
            Card {
                Hint(
                    L("Send this link to the intended recipient. Anyone with the link can open the invitation."))
                ShareView(link: url)
            }
        case .pairing(let id): PairingView(id: id)
        case .settings: SettingsView()
        case .appearance: AppearanceView()
        case .password: PasswordView()
        case .schedule(let id, let draft, let reply): ScheduleView(id: id, reply: reply, text: draft)
        case .poll(let id, let reply): PollForm(id: id, reply: reply)
        case .members(let id): GroupForm(group: id)
        case .forward(let from, let key):
            ForEach(model.data.active.filter { $0.id != from }) { chat in
                ActionRow(chat.group ? "users" : "message-square", chat.title) {
                    model.run("forward", ["id": from, "key": key, "to": chat.id]) { _ in model.open(chat.id) }
                }
            }
            if model.data.active.count < 2 { Hint(L("There are no other chats.")) }
        case .post: PostForm()
        case nil: EmptyView()
        }
    }
}

struct ComposeView: View {
    @Environment(Messenger.self) var model
    @State var name = ""
    @State var text = ""
    @State var phone = ""
    @State var email = ""
    @State var known = false
    init(contact: Contact?) {
        _name = State(initialValue: contact?.name ?? "")
        _phone = State(initialValue: contact?.tel ?? "")
        _email = State(initialValue: contact?.email ?? "")
        _known = State(initialValue: contact != nil)
    }
    func create() {
        let label = String(name.trimmed.prefix(60))
        let contact = ["name": label, "tel": phone.trimmed, "email": email.trimmed]
        model.run("invite", ["name": label, "text": text.trimmed, "contact": contact]) { id in
            model.open(id)
            if let link = model.data.chat(id)?.link { model.panel = .share(link) }
        }
    }
    var body: some View {
        Card {
            Text(L("To whom?")).font(.fig(17, 600))
            Field(L("First name or nickname"), $name)
            Text(L("Message")).font(.fig(17, 600))
            Field(L("Your message"), $text, lines: 4)
            DisclosureGroup(L("I know their number or address"), isExpanded: $known) {
                Field(L("Phone number"), $phone)
                Field(L("Email address"), $email)
            }
            Button(L("Continue"), action: create).buttonStyle(Pill()).disabled(
                name.trimmed.isEmpty || model.busy > 0)
            Hint(
                L("Your message is encrypted. You can share a link by text or email on the next screen."))
        }
        HStack {
            Button(L("New group")) { model.panel = .group }.buttonStyle(Pill(kind: .soft))
            Button(L("Open invitation")) { model.panel = .open }.buttonStyle(
                Pill(kind: .soft))
        }
    }
}

struct GroupForm: View {
    @Environment(Messenger.self) var model
    var group: String?
    @State var name = ""
    @State var avatar = ""
    @State var selected = Set<String>()
    var contacts: [Chat] { model.data.active.filter { !$0.group } }
    var body: some View {
        Card {
            if group == nil {
                Text(L("Group name")).font(.fig(17, 600))
                Field(L("Group name"), $name)
                DisclosureGroup(L("Add a picture")) {
                    AvatarPicker(selection: $avatar).padding(.vertical, 8)
                }
            }
            if !contacts.isEmpty {
                ForEach(contacts) { chat in
                    Toggle(
                        chat.title,
                        isOn: Binding(
                            get: { selected.contains(chat.id) },
                            set: { v in
                                if v { selected.insert(chat.id) } else { selected.remove(chat.id) }
                            })
                    ).toggleStyle(.checkbox)
                }
            }
            if let group {
                if !contacts.isEmpty {
                    Button(L("Invite")) {
                        model.run("add", ["id": group, "members": Array(selected)]) { _ in model.panel = nil }
                    }.buttonStyle(Pill()).disabled(selected.isEmpty || model.busy > 0)
                }
                Button(L("Invite with a link")) {
                    model.run("groupLink", ["id": group]) { model.panel = .share($0) }
                }.buttonStyle(Pill(kind: .soft)).disabled(model.busy > 0)
            } else {
                Button(L("Create group")) { create(false) }.buttonStyle(Pill()).disabled(
                    name.trimmed.isEmpty || model.busy > 0)
                Button(L("Create and invite by text or email")) { create(true) }
                    .buttonStyle(Pill(kind: .soft)).disabled(name.trimmed.isEmpty || model.busy > 0)
            }
            Hint(
                L("Your contacts receive the invitation in Echo. For others, share a group link."))
        }
    }
    func create(_ share: Bool) {
        model.run("group", ["text": String(name.trimmed.prefix(60)), "avatar": avatar, "members": Array(selected)])
        { id in
            if share {
                model.open(id)
                model.run("groupLink", ["id": id]) { model.panel = .share($0) }
            } else {
                model.open(id)
            }
        }
    }
}

struct ShareView: View {
    let link: String
    @State var copied = false
    @Environment(Messenger.self) var model
    var body: some View {
        VStack(spacing: 12) {
            if let qr = qrImage(link) {
                Image(nsImage: qr).resizable().interpolation(.none).frame(width: 208, height: 208)
                    .padding(18).background(.white, in: RoundedRectangle(cornerRadius: 16))
                    .accessibilityLabel(L("QR code"))
            }
            Text(link).font(.system(size: 12, design: .monospaced)).lineLimit(2).truncationMode(.middle)
                .textSelection(.enabled)
            HStack {
                Button(copied ? L("Copied") : L("Copy link")) {
                    copyText(link)
                    copied = true
                }
                .buttonStyle(Pill(kind: .soft))
                ShareLink(item: link) { Text(L("Share")) }.buttonStyle(Pill())
            }
            if model.data.tor {
                Hint(
                    L("Other apps may share this link outside Tor."))
            }
            if let contact = model.data.chats.first(where: { $0.link == link })?.contact {
                HStack {
                    if let phone = contact.tel, !phone.isEmpty {
                        Button(L("Messages")) { compose(.composeMessage, to: phone) }.buttonStyle(
                            Pill(kind: .link))
                    }
                    if let email = contact.email, !email.isEmpty {
                        Button(L("Mail")) { compose(.composeEmail, to: email) }.buttonStyle(
                            Pill(kind: .link))
                    }
                }
            }
        }.frame(maxWidth: .infinity)
    }
    func compose(_ service: NSSharingService.Name, to recipient: String) {
        guard let sharing = NSSharingService(named: service), sharing.canPerform(withItems: [link]) else {
            model.error = L("This sharing service is unavailable. Copy the link instead.")
            return
        }
        sharing.recipients = [recipient]
        sharing.perform(withItems: [link])
    }
    func qrImage(_ string: String) -> NSImage? {
        guard let filter = CIFilter(name: "CIQRCodeGenerator") else { return nil }
        filter.setValue(Data(string.utf8), forKey: "inputMessage")
        filter.setValue("M", forKey: "inputCorrectionLevel")
        guard let ci = filter.outputImage?.transformed(by: CGAffineTransform(scaleX: 8, y: 8)),
            let cg = CIContext().createCGImage(ci, from: ci.extent)
        else { return nil }
        return NSImage(cgImage: cg, size: .zero)
    }
}

struct OpenLink: View {
    @Environment(Messenger.self) var model
    @State var link = ""
    @State var preview: Invitation?
    @State var reply = ""
    var body: some View {
        Card {
            Text(L("Paste an invitation or device link"))
                .font(.fig(17, 600))
            Field("https://elixirecho.org/app/#…", $link, lines: 2).onChange(of: link) { _, _ in preview = nil }
            if let preview {
                if let device = preview.device {
                    Text(L("Link this device?") + " " + device).font(.fig(20, 600))
                    Hint(
                        L("Only continue if this is your device. It will receive your conversation history."))
                } else {
                    Text(preview.group ?? preview.name ?? "Echo").font(.fig(20, 600))
                    if preview.bot == true { Hint(L("This contact is a bot.")) }
                    if let msg = preview.message { Text(msg).textSelection(.enabled) }
                    if preview.group == nil { Field(L("Reply (optional)"), $reply) }
                }
                Button(
                    preview.device == nil
                        ? L("Accept invitation") : L("Link my device")
                ) {
                    model.run("accept", ["text": link, "reply": reply.trimmed]) { id in
                        if preview.device != nil { model.panel = .pairing(id) } else { model.open(id) }
                    }
                }.buttonStyle(Pill()).disabled(model.busy > 0)
            } else {
                Button(L("Continue")) {
                    model.run("peek", ["text": link]) { value in
                        preview = try? JSONDecoder().decode(Invitation.self, from: Data(value.utf8))
                    }
                }.buttonStyle(Pill()).disabled(link.trimmed.isEmpty || model.busy > 0)
                Button(L("Read QR code from image…"), action: openFile).buttonStyle(
                    Pill(kind: .soft))
            }
        }
    }
    func openFile() {
        let panel = NSOpenPanel()
        panel.allowedContentTypes = [.image]
        if panel.runModal() == .OK, let url = panel.url, let ci = CIImage(contentsOf: url) {
            let detector = CIDetector(
                ofType: CIDetectorTypeQRCode, context: nil, options: [CIDetectorAccuracy: CIDetectorAccuracyHigh])
            if let qr = detector?.features(in: ci).first as? CIQRCodeFeature, let s = qr.messageString {
                link = s
            } else {
                model.error = L("No QR code found.")
            }
        }
    }
}

struct PairingView: View {
    @Environment(Messenger.self) var model
    let id: String
    @State var name = "Mac"
    var body: some View {
        Card {
            if let device = model.data.links.first(where: { $0.id == id }) {
                if let code = device.code {
                    Text(device.label).font(.fig(20, 600))
                    Text(
                        L("Check that both devices show the same code."))
                    Text(code).font(.system(size: 38, weight: .semibold, design: .monospaced)).frame(
                        maxWidth: .infinity
                    ).padding()
                    if device.confirmed {
                        Button(L("Done")) { model.open() }.buttonStyle(Pill())
                    } else {
                        Button(L("The codes match")) {
                            model.run("confirmLink", ["id": id]) { _ in model.open() }
                        }.buttonStyle(Pill())
                    }
                } else if let link = device.link {
                    Hint(
                        L("Scan this QR code with Echo on your other device. Keep the code private."))
                    ShareView(link: link)
                }
                Button(L("Cancel pairing")) {
                    model.run("unlink", ["id": id]) { _ in model.panel = nil }
                }.buttonStyle(Pill(kind: .danger))
            } else {
                Text(
                    L("Get your conversations on this Mac from a device that already has Echo."))
                Field(L("Device name"), $name)
                Button(L("Show QR code")) {
                    model.run("startLink", ["text": name]) { model.panel = .pairing($0) }
                }
                .buttonStyle(Pill()).disabled(model.busy > 0)
                ForEach(model.data.links.filter { !$0.confirmed && $0.code != nil }) { old in
                    ActionRow("laptop", old.label) { model.panel = .pairing(old.id) }
                }
            }
        }
    }
}

struct PollForm: View {
    @Environment(Messenger.self) var model
    let id: String
    @Binding var reply: String?
    @State var question = ""
    @State var options = ["", ""]
    @State var multi = false
    var choices: [String] { options.map(\.trimmed).filter { !$0.isEmpty } }
    var body: some View {
        Card {
            if let chat = model.data.chat(id), let message = chat.messages.first(where: { $0.key == reply }) {
                QuotePreview(quote: message.asQuote, chat: chat)
            }
            Field(L("Question"), $question)
            ForEach(options.indices, id: \.self) { i in Field(L("Option ") + String(i + 1), $options[i])
            }
            if options.count < 10 {
                Button(L("Add option")) { options.append("") }.buttonStyle(Pill(kind: .soft))
            }
            Toggle(L("Allow multiple answers"), isOn: $multi).toggleStyle(.switch)
            Button(L("Send poll")) {
                let args: J = [
                    "id": id, "key": reply ?? "", "text": question.trimmed, "options": choices, "on": multi,
                ]
                model.run("poll", args) { _ in
                    reply = nil
                    model.showLatest(in: id)
                    model.panel = nil
                }
            }.buttonStyle(Pill()).disabled(question.trimmed.isEmpty || choices.count < 2 || model.busy > 0)
        }
    }
}
struct ScheduleView: View {
    @Environment(Messenger.self) var model
    let id: String
    @Binding var reply: String?
    @State var text: String
    @State var date = Date().addingTimeInterval(3600)
    var body: some View {
        Card {
            if let chat = model.data.chat(id), let message = chat.messages.first(where: { $0.key == reply }) {
                QuotePreview(quote: message.asQuote, chat: chat)
            }
            Field(L("Message"), $text, lines: 3)
            DatePicker(L("Send at"), selection: $date, in: Date()...).datePickerStyle(.field)
            Hint(
                L("Echo must be running. Otherwise the message will go out when you reopen it."))
            Button(L("Schedule")) {
                let args: J = [
                    "id": id, "key": reply ?? "", "text": text.trimmed, "at": date.timeIntervalSince1970 * 1000,
                ]
                model.run("schedule", args) { _ in
                    reply = nil
                    model.drafts[id] = ""
                    model.panel = nil
                }
            }.buttonStyle(Pill()).disabled(text.trimmed.isEmpty || date <= Date() || model.busy > 0)
        }
    }
}
