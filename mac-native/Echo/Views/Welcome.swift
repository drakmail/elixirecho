import SwiftUI

struct WelcomeView: View {
    @Environment(Messenger.self) var model
    @Environment(\.palette) var p
    @State var name = ""
    @State var avatar = ""
    @State var invalid = false

    func submit() {
        guard !name.trimmed.isEmpty else {
            invalid = true
            return
        }
        model.run("profile", ["text": String(name.trimmed.prefix(40)), "avatar": avatar]) { _ in }
    }
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                Logo().padding(.bottom, 16)
                Text(L("Sealed messages, no account", "Личные сообщения без регистрации"))
                    .font(.fig(32, 700)).padding(.bottom, 8)
                Text(
                    L(
                        "Write to anyone by text message or email: your message is encrypted, they read it in their browser and reply to you.",
                        "Отправьте ссылку по СМС или почте. Получатель откроет зашифрованное сообщение в браузере и сможет сразу ответить."
                    )
                )
                .lineSpacing(4).foregroundStyle(p.muted).fixedSize(horizontal: false, vertical: true).padding(
                    .bottom, 18)
                HStack(spacing: 16) {
                    perk("lock", L("End-to-end encrypted", "Сквозное шифрование"))
                    perk("user-x", L("No account, no phone number", "Без номера телефона"))
                    perk("package-x", L("Nothing to install", "Ответ из браузера"))
                }.padding(.bottom, 20)
                Card {
                    Text(L("What do your contacts call you?", "Как вас зовут?")).font(.fig(17, 600))
                    Field(L("Your first name", "Ваше имя"), $name).onSubmit(submit).onChange(of: name) { _, _ in
                        invalid = false
                    }
                    if invalid {
                        Text(L("Enter your name", "Введите имя")).foregroundStyle(p["danger"]).font(.fig(14))
                    }
                    Text(L("An avatar? (optional)", "Аватар (по желанию)")).font(.fig(17, 600))
                    AvatarPicker(selection: $avatar)
                    Button(L("Let's go", "Начать"), action: submit).buttonStyle(Pill(height: 52)).disabled(
                        model.busy > 0)
                    Hint(
                        L(
                            "Your name stays on this device: only the people you chat with see it.",
                            "Ваше имя хранится на этом Mac. Его видят только ваши собеседники."))
                }
                Text(L("Already using Echo on another device?", "Уже пользуетесь Echo на другом устройстве?"))
                    .padding(.top, 22).padding(.bottom, 14)
                Button(L("Get my chats on this device", "Перенести мои чаты на этот Mac")) {
                    model.panel = .pairing()
                }
                .buttonStyle(Pill(kind: .soft))
            }.frame(width: 592, alignment: .leading).padding(.top, 28).padding(.bottom, 32).frame(
                maxWidth: .infinity)
        }
    }
    func perk(_ icon: String, _ title: String) -> some View {
        HStack(spacing: 4) {
            Icon(icon, 16)
            Text(title)
        }.font(.fig(15)).foregroundStyle(p.muted)
    }
}

struct UnlockView: View {
    @Environment(Messenger.self) var model
    @State var pass = ""
    func unlock() { model.run("unlock", ["text": pass]) { _ in model.locked = false } }
    var body: some View {
        VStack(spacing: 22) {
            Logo()
            Text(L("Unlock Echo", "Разблокировать Echo")).font(.fig(26, 700))
            Card {
                Field(L("Passphrase", "Пароль"), $pass, secure: true).onSubmit(unlock)
                Button(L("Unlock", "Открыть"), action: unlock).buttonStyle(Pill()).disabled(
                    pass.isEmpty || model.busy > 0)
            }
        }.frame(width: 440).frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}
