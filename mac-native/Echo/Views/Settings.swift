import SwiftUI
import UserNotifications

struct SettingsView: View {
    @Environment(Messenger.self) var model
    @Environment(\.palette) var p
    @AppStorage("language") var language = "system"
    @AppStorage("notify") var notify = false
    @State var name = ""
    @State var avatar = ""
    @State var removing: Device?
    var body: some View {
        Card {
            HStack {
                Avatar(name: name, value: avatar.isEmpty ? nil : avatar, size: 64)
                Field(L("Your name", "Ваше имя"), $name)
            }
            AvatarPicker(selection: $avatar)
            Button(L("Save profile", "Сохранить профиль")) {
                model.run("profile", ["text": String(name.trimmed.prefix(40)), "avatar": avatar]) { _ in
                    model.panel = nil
                }
            }.buttonStyle(Pill()).disabled(name.trimmed.isEmpty || model.busy > 0)
        }.onAppear {
            name = model.data.name ?? ""
            avatar = model.data.avatar ?? ""
        }
        Card {
            ActionRow("palette", L("Appearance", "Оформление")) { model.panel = .appearance }
            Picker(L("Language", "Язык"), selection: $language) {
                Text(L("System", "Системный")).tag("system")
                Text("English").tag("en")
                Text("Русский").tag("ru")
            }.pickerStyle(.menu)
            Toggle(
                L("Read receipts", "Отчёты о прочтении"),
                isOn: Binding(get: { model.data.receipts }, set: { model.run("receipts", ["on": $0]) })
            ).toggleStyle(.switch)
            Toggle(L("Notifications", "Уведомления"), isOn: Binding(get: { notify }, set: request)).toggleStyle(
                .switch)
            Hint(
                L(
                    "Show a private notification while Echo is running in the background.",
                    "Уведомления без текста сообщений, пока Echo работает в фоне."))
            ActionRow(
                "key-round",
                model.data.pass
                    ? L("Change passphrase", "Изменить пароль") : L("Set a passphrase", "Установить пароль")
            ) { model.panel = .password }
        }
        Card {
            Text(L("Linked devices", "Связанные устройства")).font(.fig(20, 600))
            ForEach(model.data.links) { device in
                HStack {
                    Icon("laptop")
                    Button(device.label) { model.panel = .pairing(device.id) }.buttonStyle(.plain)
                    Spacer()
                    Button(L("Remove", "Отвязать")) { removing = device }.buttonStyle(
                        Pill(kind: .danger, fill: false, height: 36))
                }
            }
            Button(L("Link a device", "Связать устройства")) { model.panel = .pairing() }.buttonStyle(
                Pill(kind: .soft))
            Button(L("Enter a link from another device", "Ввести ссылку с другого устройства")) {
                model.panel = .open
            }.buttonStyle(Pill(kind: .link))
        }
        .alert(
            L("Remove this device?", "Отвязать устройство?"),
            isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }), presenting: removing
        ) { device in
            Button(L("Remove", "Отвязать"), role: .destructive) { model.run("unlink", ["id": device.id]) }
            Button(L("Cancel", "Отменить"), role: .cancel) {}
        }
        Card {
            Text(L("Network", "Сеть")).font(.fig(20, 600))
            ForEach(model.data.relays, id: \.url) { relay in
                HStack {
                    Circle().fill(relay.state == "open" ? Color.green : p.muted).frame(width: 9, height: 9)
                    Text(relay.url.replacingOccurrences(of: "wss://", with: ""))
                    Spacer()
                    Text(
                        L(
                            relay.state,
                            relay.state == "open"
                                ? "подключено" : relay.state == "connecting" ? "подключение" : "отключено")
                    ).foregroundStyle(p.muted)
                }.font(.fig(15))
            }
            Button(L("Reconnect", "Переподключиться")) { model.run("wake") }.buttonStyle(Pill(kind: .soft))
        }
        Card {
            Text("Echo · macOS 0.2").font(.fig(20, 600))
            Hint(
                L(
                    "Beta. This client has not been independently audited.",
                    "Бета-версия. Клиент не проходил независимый аудит безопасности."))
            Link("Echo · GPL-3.0", destination: URL(string: "https://github.com/leag1234/elixirecho")!)
            Button(L("Licenses", "Лицензии")) {
                NSWorkspace.shared.open(Assets.root.appendingPathComponent("Licenses"))
            }.buttonStyle(.link)
        }
    }
    func request(_ enabled: Bool) {
        if !enabled {
            notify = false
            return
        }
        Task {
            do {
                notify = try await UNUserNotificationCenter.current().requestAuthorization(options: [
                    .sound, .alert, .badge,
                ])
                if !notify {
                    model.error = L(
                        "Enable notifications for Echo in System Settings.",
                        "Разрешите уведомления Echo в системных настройках.")
                }
            } catch { model.error = error.localizedDescription }
        }
    }
}

struct PasswordView: View {
    @Environment(Messenger.self) var model
    @State var old = ""
    @State var new = ""
    @State var again = ""
    var body: some View {
        Card {
            Hint(
                L(
                    "You will need this passphrase each time Echo starts. There is no reset if you forget it.",
                    "При каждом запуске Echo понадобится пароль. Если вы забудете его, восстановить доступ не получится."
                ))
            if model.data.pass { Field(L("Current passphrase", "Текущий пароль"), $old, secure: true) }
            Field(L("New passphrase", "Новый пароль"), $new, secure: true)
            Field(L("Repeat passphrase", "Повторите пароль"), $again, secure: true)
            Button(L("Save", "Сохранить")) { change(new) }.buttonStyle(Pill()).disabled(
                new.isEmpty || new != again || model.busy > 0)
            if model.data.pass {
                Button(L("Remove passphrase", "Убрать пароль")) { change("") }.buttonStyle(Pill(kind: .danger))
                    .disabled(old.isEmpty || model.busy > 0)
            }
        }
    }
    func change(_ value: String) {
        model.run("password", ["old": old, "text": value]) { _ in model.panel = .settings }
    }
}

struct AppearanceView: View {
    @Environment(\.palette) var p
    @AppStorage("theme") var theme = "prairie"
    @AppStorage("mode") var mode = "system"
    @AppStorage("wall") var wall = "auto"
    @AppStorage("accent") var accent = "auto"
    @AppStorage("colored") var colored = true
    @AppStorage("size") var size = 17.0
    var body: some View {
        VStack(spacing: 0) {
            VStack(spacing: 10) {
                sample(L("Good morning! 👋", "Доброе утро! 👋"), "09:18", true)
                sample(L("Have you seen the time?", "Уже так поздно?"), "09:20", false)
                sample(L("Time for a coffee ☕", "Пора выпить кофе ☕"), "09:22", true)
            }.padding(14).frame(minHeight: 204).background(Wallpaper(tile: 260)).clipShape(
                RoundedRectangle(cornerRadius: 28))
            Card {
                Text(L("Theme", "Тема")).font(.fig(17, 600))
                LazyVGrid(columns: Array(repeating: GridItem(.flexible()), count: 3), spacing: 8) {
                    ForEach(Palette.themes, id: \.self) { item in themeChoice(item) }
                }
                Text(L("Light or dark", "Светлая или тёмная")).font(.fig(17, 600))
                HStack(spacing: 0) {
                    modeButton("system", "monitor", L("System", "Система"))
                    modeButton("light", "sun", L("Light", "Светлая"))
                    modeButton("dark", "moon", L("Dark", "Тёмная"))
                }.padding(4).background(p.input, in: Capsule())
            }
        }
        Card {
            Text(L("Accent colour", "Цвет акцента")).font(.fig(17, 600))
            HStack(spacing: 9) {
                ForEach(Palette.accents, id: \.self) { item in
                    let c = Palette(theme, dark: p.dark, accent: item)
                    Button {
                        accent = item
                    } label: {
                        Circle().fill(c.primary).frame(width: 40, height: 40).overlay {
                            if item == accent {
                                Icon("check", 20).foregroundStyle(c["on-primary"])
                            } else if item == "auto" {
                                Text("A").font(.fig(18, 600)).foregroundStyle(c["on-primary"])
                            }
                        }
                    }.buttonStyle(.plain).help(item.capitalized)
                }
            }
            Toggle(L("Coloured bubbles", "Цветные сообщения"), isOn: $colored).toggleStyle(.switch)
            Text(L("Chat wallpaper", "Фон чата")).font(.fig(17, 600))
            LazyVGrid(columns: Array(repeating: GridItem(.flexible()), count: 5), spacing: 8) {
                ForEach(Palette.walls, id: \.self) { item in
                    Button {
                        wall = item
                    } label: {
                        Wallpaper(tile: 170).environment(\.palette, Palette(theme, dark: p.dark, wall: item))
                            .frame(height: 116).clipShape(RoundedRectangle(cornerRadius: 16))
                            .overlay(alignment: .bottomLeading) {
                                Text(wallName(item)).font(.fig(12, 600)).padding(.horizontal, 7).padding(
                                    .vertical, 3
                                )
                                .foregroundStyle(.white).background(.black.opacity(0.5), in: Capsule()).padding(6)
                            }.overlay(
                                RoundedRectangle(cornerRadius: 16).stroke(
                                    p.primary, lineWidth: item == wall ? 3 : 0)
                            ).contentShape(Rectangle())
                    }.buttonStyle(.plain)
                }
            }
            Text(L("Text size", "Размер текста")).font(.fig(17, 600))
            HStack {
                Text("A").font(.fig(14))
                Slider(value: $size, in: 15...22, step: 1)
                Text("A").font(.fig(22))
            }
        }
    }
    func wallName(_ value: String) -> String {
        let labels = [
            "auto": L("Auto", "Авто"), "prairie": L("Meadow", "Луг"), "lagon": L("Lagoon", "Лагуна"),
            "abricot": L("Apricot", "Абрикос"), "lavande": L("Lavender", "Лаванда"), "aube": L("Dawn", "Рассвет"),
            "ocean": L("Ocean", "Океан"), "sable": L("Sand", "Песок"), "menthe": L("Mint", "Мята"),
            "none": L("None", "Нет"),
        ]
        return labels[value] ?? value
    }
    func modeButton(_ value: String, _ icon: String, _ label: String) -> some View {
        Button {
            mode = value
        } label: {
            HStack {
                Icon(icon, 20)
                Text(label).font(.fig(14, 600))
            }.frame(maxWidth: .infinity, minHeight: 44).background(
                mode == value ? p.surface : .clear, in: Capsule()
            ).contentShape(Capsule())
        }.buttonStyle(.plain)
    }
    func themeChoice(_ value: String) -> some View {
        let c = Palette(value, dark: p.dark)
        let sub = [
            "prairie": L("Each chat gets its own colour", "Свой цвет для каждого чата"),
            "pop": L("Bright and cheerful", "Яркие краски"), "jardin": L("Calm greens", "Спокойный зелёный"),
            "terrasse": L("Warm terracotta", "Тёплый терракотовый"),
        ]
        return Button {
            theme = value
        } label: {
            VStack(alignment: .leading, spacing: 8) {
                VStack(spacing: 4) {
                    Capsule().fill(c["bubble-theirs"]).frame(width: 86, height: 10).frame(
                        maxWidth: .infinity, alignment: .leading)
                    Capsule().fill(c.mine).frame(width: 78, height: 10).frame(
                        maxWidth: .infinity, alignment: .trailing)
                }.padding(8).background(c.bg, in: RoundedRectangle(cornerRadius: 12))
                Text(value.capitalized).font(.fig(17, 600))
                Text(sub[value] ?? "").font(.fig(13, 500)).foregroundStyle(c.muted).lineLimit(
                    2, reservesSpace: true
                ).multilineTextAlignment(.leading)
            }.foregroundStyle(c.text).padding(12).background(c.second, in: RoundedRectangle(cornerRadius: 16))
                .overlay(RoundedRectangle(cornerRadius: 16).stroke(p.primary, lineWidth: theme == value ? 2 : 0))
        }.buttonStyle(.plain)
    }
    func sample(_ text: String, _ time: String, _ mine: Bool) -> some View {
        HStack(alignment: .lastTextBaseline, spacing: 10) {
            Text(text).font(.fig(p.size))
            Text(time).font(.fig(12))
            if mine { Icon("check-check", 16) }
        }.padding(.vertical, 10).padding(.horizontal, 14).foregroundStyle(mine ? p.onMine : p["on-bubble-theirs"])
            .background(
                mine ? p.mine : p["bubble-theirs"],
                in: UnevenRoundedRectangle(
                    topLeadingRadius: 22, bottomLeadingRadius: mine ? 22 : 6, bottomTrailingRadius: mine ? 6 : 22,
                    topTrailingRadius: 22)
            )
            .frame(maxWidth: .infinity, alignment: mine ? .trailing : .leading)
    }
}
