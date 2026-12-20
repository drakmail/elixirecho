import CoreImage
import SwiftUI
import UniformTypeIdentifiers

struct PanelView: View {
    @Environment(Messenger.self) var model
    @Environment(\.palette) var p
    var title: String {
        switch model.panel {
        case .compose: return L("New message", "Новое сообщение")
        case .open: return L("Open Echo link", "Открыть ссылку Echo")
        case .group: return L("New group", "Новая группа")
        case .share: return L("Invitation link", "Приглашение")
        case .pairing: return L("Link a device", "Связать устройства")
        case .settings: return L("Profile and settings", "Профиль и настройки")
        case .appearance: return L("Appearance", "Оформление")
        case .password: return L("Passphrase", "Пароль")
        case .schedule: return L("Send later", "Отправить позже")
        case .poll: return L("New poll", "Новый опрос")
        case .forward: return L("Forward to", "Переслать")
        case .members: return L("Add members", "Добавить участников")
        case .post: return L("New post", "Новая публикация")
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
                IconButton("arrow-left", L("Back", "Назад"), action: close).keyboardShortcut(.cancelAction)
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
                    L(
                        "Send this link to the intended recipient. Anyone with the link can open the invitation.",
                        "Отправьте ссылку только адресату. Открыть приглашение сможет каждый, у кого есть ссылка."))
                ShareView(link: url)
            }
        case .pairing(let id): PairingView(id: id)
        case .settings: SettingsView()
        case .appearance: AppearanceView()
        case .password: PasswordView()
        case .schedule(let id, let draft): ScheduleView(id: id, text: draft)
        case .poll(let id): PollForm(id: id)
        case .members(let id): GroupForm(group: id)
        case .forward(let from, let key):
            ForEach(model.data.active.filter { $0.id != from }) { chat in
                ActionRow(chat.group ? "users" : "message-square", chat.title) {
                    model.run("forward", ["id": from, "key": key, "to": chat.id]) { _ in model.open(chat.id) }
                }
            }
            if model.data.active.count < 2 { Hint(L("There are no other chats.", "Пока нет других чатов.")) }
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
            Text(L("To whom?", "Кому?")).font(.fig(17, 600))
            Field(L("First name or nickname", "Имя или псевдоним"), $name)
            Text(L("Message", "Сообщение")).font(.fig(17, 600))
            Field(L("Your message", "Ваше сообщение"), $text, lines: 4)
            DisclosureGroup(L("I know their number or address", "Я знаю номер или почту"), isExpanded: $known) {
                Field(L("Phone number", "Телефон"), $phone)
                Field(L("Email address", "Электронная почта"), $email)
            }
            Button(L("Continue", "Продолжить"), action: create).buttonStyle(Pill()).disabled(
                name.trimmed.isEmpty || model.busy > 0)
            Hint(
                L(
                    "Your message is encrypted. You can share a link by text or email on the next screen.",
                    "Сообщение будет зашифровано. На следующем экране вы сможете отправить ссылку по СМС или почте."
                ))
        }
        HStack {
            Button(L("New group", "Новая группа")) { model.panel = .group }.buttonStyle(Pill(kind: .soft))
            Button(L("Open invitation", "Открыть приглашение")) { model.panel = .open }.buttonStyle(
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
                Text(L("Group name", "Название группы")).font(.fig(17, 600))
                Field(L("Group name", "Название группы"), $name)
                DisclosureGroup(L("Add a picture", "Выбрать значок")) {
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
                    Button(L("Invite", "Пригласить")) {
                        model.run("add", ["id": group, "members": Array(selected)]) { _ in model.panel = nil }
                    }.buttonStyle(Pill()).disabled(selected.isEmpty || model.busy > 0)
                }
                Button(L("Invite with a link", "Пригласить по ссылке")) {
                    model.run("groupLink", ["id": group]) { model.panel = .share($0) }
                }.buttonStyle(Pill(kind: .soft)).disabled(model.busy > 0)
            } else {
                Button(L("Create group", "Создать группу")) { create(false) }.buttonStyle(Pill()).disabled(
                    name.trimmed.isEmpty || model.busy > 0)
                Button(L("Create and invite by text or email", "Создать и пригласить по ссылке")) { create(true) }
                    .buttonStyle(Pill(kind: .soft)).disabled(name.trimmed.isEmpty || model.busy > 0)
            }
            Hint(
                L(
                    "Your contacts receive the invitation in Echo. For others, share a group link.",
                    "Контакты получат приглашение в Echo. Остальным можно отправить ссылку на группу."))
        }
    }
    func create(_ share: Bool) {
        model.run("group", ["text": String(name.trimmed.prefix(60)), "avatar": avatar, "members": Array(selected)])
        { id in
            if share {
                model.selected = id
                model.section = .chats
                model.details = false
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
                    .accessibilityLabel(L("QR code", "QR-код"))
            }
            Text(link).font(.system(size: 12, design: .monospaced)).lineLimit(2).truncationMode(.middle)
                .textSelection(.enabled)
            HStack {
                Button(copied ? L("Copied", "Скопировано") : L("Copy link", "Копировать ссылку")) {
                    copyText(link)
                    copied = true
                }
                .buttonStyle(Pill(kind: .soft))
                ShareLink(item: link) { Text(L("Share", "Поделиться")) }.buttonStyle(Pill())
            }
            if let contact = model.data.chats.first(where: { $0.link == link })?.contact {
                HStack {
                    if let phone = contact.tel, !phone.isEmpty {
                        Button(L("Messages", "Сообщения")) { compose(.composeMessage, to: phone) }.buttonStyle(
                            Pill(kind: .link))
                    }
                    if let email = contact.email, !email.isEmpty {
                        Button(L("Mail", "Почта")) { compose(.composeEmail, to: email) }.buttonStyle(
                            Pill(kind: .link))
                    }
                }
            }
        }.frame(maxWidth: .infinity)
    }
    func compose(_ service: NSSharingService.Name, to recipient: String) {
        guard let sharing = NSSharingService(named: service), sharing.canPerform(withItems: [link]) else {
            model.error = L(
                "This sharing service is unavailable. Copy the link instead.",
                "Сервис недоступен. Скопируйте ссылку для отправки.")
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
            Text(L("Paste an invitation or device link", "Вставьте приглашение или ссылку для привязки устройства"))
                .font(.fig(17, 600))
            Field("https://elixirecho.org/app/#…", $link, lines: 2).onChange(of: link) { _, _ in preview = nil }
            if let preview {
                if let device = preview.device {
                    Text(L("Link this device?", "Связать устройство?") + " " + device).font(.fig(20, 600))
                    Hint(
                        L(
                            "Only continue if this is your device. It will receive your conversation history.",
                            "Продолжайте, только если это ваше устройство. На него будет передана история переписки."
                        ))
                } else {
                    Text(preview.group ?? preview.name ?? "Echo").font(.fig(20, 600))
                    if preview.bot == true { Hint(L("This contact is a bot.", "Этот контакт — бот.")) }
                    if let msg = preview.message { Text(msg).textSelection(.enabled) }
                    if preview.group == nil { Field(L("Reply (optional)", "Ответ (по желанию)"), $reply) }
                }
                Button(
                    preview.device == nil
                        ? L("Accept invitation", "Принять приглашение") : L("Link my device", "Связать устройство")
                ) {
                    model.run("accept", ["text": link, "reply": reply.trimmed]) { id in
                        if preview.device != nil { model.panel = .pairing(id) } else { model.open(id) }
                    }
                }.buttonStyle(Pill()).disabled(model.busy > 0)
            } else {
                Button(L("Continue", "Продолжить")) {
                    model.run("peek", ["text": link]) { value in
                        preview = try? JSONDecoder().decode(Invitation.self, from: Data(value.utf8))
                    }
                }.buttonStyle(Pill()).disabled(link.trimmed.isEmpty || model.busy > 0)
                Button(L("Read QR code from image…", "Прочитать QR-код с картинки…"), action: openFile).buttonStyle(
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
                model.error = L("No QR code found.", "QR-код не найден.")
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
                        L(
                            "Check that both devices show the same code.",
                            "Убедитесь, что на обоих устройствах показан один и тот же код."))
                    Text(code).font(.system(size: 38, weight: .semibold, design: .monospaced)).frame(
                        maxWidth: .infinity
                    ).padding()
                    if device.confirmed {
                        Button(L("Done", "Готово")) { model.open() }.buttonStyle(Pill())
                    } else {
                        Button(L("The codes match", "Коды совпадают")) {
                            model.run("confirmLink", ["id": id]) { _ in model.open() }
                        }.buttonStyle(Pill())
                    }
                } else if let link = device.link {
                    Hint(
                        L(
                            "Scan this QR code with Echo on your other device. Keep the code private.",
                            "Отсканируйте этот QR-код в Echo на другом устройстве. Никому не показывайте код."))
                    ShareView(link: link)
                }
                Button(L("Cancel pairing", "Отменить привязку")) {
                    model.run("unlink", ["id": id]) { _ in model.panel = nil }
                }.buttonStyle(Pill(kind: .danger))
            } else {
                Text(
                    L(
                        "Get your conversations on this Mac from a device that already has Echo.",
                        "Загрузите на Mac переписку с устройства, где уже есть Echo."))
                Field(L("Device name", "Имя устройства"), $name)
                Button(L("Show QR code", "Показать QR-код")) {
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
    @State var question = ""
    @State var options = ["", ""]
    @State var multi = false
    var choices: [String] { options.map(\.trimmed).filter { !$0.isEmpty } }
    var body: some View {
        Card {
            Field(L("Question", "Вопрос"), $question)
            ForEach(options.indices, id: \.self) { i in Field(L("Option ", "Вариант ") + String(i + 1), $options[i])
            }
            if options.count < 10 {
                Button(L("Add option", "Добавить вариант")) { options.append("") }.buttonStyle(Pill(kind: .soft))
            }
            Toggle(L("Allow multiple answers", "Несколько ответов"), isOn: $multi).toggleStyle(.switch)
            Button(L("Send poll", "Отправить опрос")) {
                model.run("poll", ["id": id, "text": question.trimmed, "options": choices, "on": multi]) { _ in
                    model.panel = nil
                }
            }.buttonStyle(Pill()).disabled(question.trimmed.isEmpty || choices.count < 2 || model.busy > 0)
        }
    }
}
struct ScheduleView: View {
    @Environment(Messenger.self) var model
    let id: String
    @State var text: String
    @State var date = Date().addingTimeInterval(3600)
    var body: some View {
        Card {
            Field(L("Message", "Сообщение"), $text, lines: 3)
            DatePicker(L("Send at", "Отправить"), selection: $date, in: Date()...).datePickerStyle(.field)
            Hint(
                L(
                    "Echo must be running. Otherwise the message will go out when you reopen it.",
                    "Echo должен быть запущен. Если приложение закрыто, сообщение отправится при следующем запуске."
                ))
            Button(L("Schedule", "Запланировать")) {
                model.run("schedule", ["id": id, "text": text.trimmed, "at": date.timeIntervalSince1970 * 1000]) {
                    _ in
                    model.drafts[id] = ""
                    model.panel = nil
                }
            }.buttonStyle(Pill()).disabled(text.trimmed.isEmpty || date <= Date() || model.busy > 0)
        }
    }
}
