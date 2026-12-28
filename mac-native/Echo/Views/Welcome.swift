import SwiftUI

struct WelcomeView: View {
    @Environment(Messenger.self) var model
    @Environment(\.palette) var p
    @State var name = ""
    @State var avatar = ""
    @State var invalid = false

    func submit() {
        guard !model.changingNetwork else { return }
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
                Text(L("Sealed messages, no account"))
                    .font(.fig(32, 700)).padding(.bottom, 8)
                Text(
                    L(
                        "Write to anyone by text message or email: your message is encrypted, they read it in their browser and reply to you."
                    )
                )
                .lineSpacing(4).foregroundStyle(p.muted).fixedSize(horizontal: false, vertical: true).padding(
                    .bottom, 18)
                HStack(spacing: 16) {
                    perk("lock", L("End-to-end encrypted"))
                    perk("user-x", L("No account, no phone number"))
                    perk("package-x", L("Nothing to install"))
                }.padding(.bottom, 20)
                Card {
                    Text(L("What do your contacts call you?")).font(.fig(17, 600))
                    Field(L("Your first name"), $name).onSubmit(submit).onChange(of: name) { _, _ in
                        invalid = false
                    }
                    if invalid {
                        Text(L("Enter your name")).foregroundStyle(p["danger"]).font(.fig(14))
                    }
                    Text(L("An avatar? (optional)")).font(.fig(17, 600))
                    AvatarPicker(selection: $avatar)
                    Divider()
                    TorControl(onboarding: true)
                    Button(L("Let's go"), action: submit).buttonStyle(Pill(height: 52)).disabled(
                        model.busy > 0 || model.changingNetwork)
                    Hint(
                        L("Your name stays on this device: only the people you chat with see it."))
                }
                Text(L("Already using Echo on another device?"))
                    .padding(.top, 22).padding(.bottom, 14)
                Button(L("Get my chats on this device")) {
                    model.panel = .pairing()
                }
                .buttonStyle(Pill(kind: .soft)).disabled(model.changingNetwork)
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

struct OutdatedView: View {
    @Environment(Messenger.self) var model
    var body: some View {
        VStack(spacing: 22) {
            Logo()
            Text(L("Your old chats cannot be opened")).font(.fig(26, 700))
            Card {
                Text(L("This version of Echo cannot read the chats of the old version."))
                Text(
                    L(
                        "If you start over, your old chats, keys and settings will be deleted from this Mac. You will have to invite your contacts again."
                    ))
                Hint(L("Nothing has been deleted yet. The old version of Echo can still open these chats."))
                Button(L("Delete old chats and start over")) {
                    model.run("startOver", ["ru": AppLanguage.isRussian]) { _ in model.outdated = false }
                }.buttonStyle(Pill(kind: .danger)).disabled(model.busy > 0)
                Button(L("Quit Echo")) { NSApp.terminate(nil) }.buttonStyle(Pill(kind: .soft))
            }.fixedSize(horizontal: false, vertical: true)
        }.frame(width: 480).frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

struct UnlockView: View {
    @Environment(Messenger.self) var model
    @State var pass = ""
    func unlock() { model.run("unlock", ["text": pass]) { _ in model.locked = false } }
    var body: some View {
        VStack(spacing: 22) {
            Logo()
            Text(L("Unlock Echo")).font(.fig(26, 700))
            Card {
                Field(L("Passphrase"), $pass, secure: true).onSubmit(unlock)
                Button(L("Unlock"), action: unlock).buttonStyle(Pill()).disabled(
                    pass.isEmpty || model.busy > 0)
            }
        }.frame(width: 440).frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}
