import CoreText
import SwiftUI

enum AppLanguage {
    static var isRussian: Bool {
        let language = UserDefaults.standard.string(forKey: "language") ?? "system"
        if language != "system" { return language == "ru" }
        guard let preferred = Locale.preferredLanguages.first else { return false }
        return Locale.Language(identifier: preferred).languageCode == "ru"
    }
    static let russian = Bundle(url: Assets.root.appendingPathComponent("ru.lproj"))
}

func L(_ english: String, context: String? = nil) -> String {
    guard AppLanguage.isRussian, let bundle = AppLanguage.russian else { return english }
    let key = context.map { "\(english) (\($0))" } ?? english
    return bundle.localizedString(forKey: key, value: english, table: nil)
}

enum Assets {
    static let root = Bundle.main.resourceURL!.appendingPathComponent("Resources")
    static let images = root.appendingPathComponent("Images")
    static let cache = NSCache<NSString, NSImage>()
    static func image(_ name: String) -> NSImage {
        if let saved = cache.object(forKey: name as NSString) { return saved }
        let image = NSImage(contentsOf: images.appendingPathComponent(name + ".png")) ?? NSImage()
        cache.setObject(image, forKey: name as NSString)
        return image
    }
    static func fonts() {
        for weight in [400, 500, 600, 700] {
            CTFontManagerRegisterFontsForURL(
                images.appendingPathComponent("Figtree\(weight).ttf") as CFURL, .process, nil)
        }
    }
}

extension Font {
    static func fig(_ size: CGFloat = 17, _ weight: Int = 400) -> Font {
        let name = [400: "Regular", 500: "Medium", 600: "SemiBold", 700: "Bold"][weight] ?? "Regular"
        return .custom("FigtreeLight-" + name, fixedSize: size)
    }
}

extension Color {
    fileprivate init(hex: String) {
        let n = Int(hex.dropFirst(), radix: 16) ?? 0
        self.init(
            .sRGB, red: Double((n >> 16) & 255) / 255, green: Double((n >> 8) & 255) / 255,
            blue: Double(n & 255) / 255)
    }
}

struct Palette {
    static let themes = ["prairie", "pop", "jardin", "terrasse"]
    static let hues = ["cornflower", "poppy", "buttercup", "sage", "lavender", "sea"]
    static let accents = [
        "auto", "bleuet", "ocean", "lagon", "prairie", "moutarde", "abricot", "coquelicot", "framboise", "lavande",
        "ardoise",
    ]
    static let walls = [
        "auto", "prairie", "lagon", "abricot", "lavande", "aube", "ocean", "sable", "menthe", "none",
    ]
    static let table: [String: [String: Color]] = {
        let data = try! Data(contentsOf: Assets.root.appendingPathComponent("Colors.json"))
        let parsed = try! JSONDecoder().decode([String: [String: String]].self, from: data)
        return parsed.mapValues { $0.mapValues { Color(hex: $0) } }
    }()
    let theme: String
    let dark: Bool
    let accent: String
    var wall: String
    let colored: Bool
    let size: CGFloat
    private var colors: [String: Color] = [:]
    private var mode: String { dark ? "dark" : "light" }

    init(
        _ theme: String = "prairie", dark: Bool = false, accent: String = "auto", wall: String = "auto",
        colored: Bool = true, size: CGFloat = 15
    ) {
        self.theme = theme
        self.dark = dark
        self.accent = accent
        self.wall =
            wall == "auto" ? ["jardin": "menthe", "pop": "aube", "terrasse": "abricot"][theme] ?? "prairie" : wall
        self.colored = colored
        self.size = size
        apply("common")
        apply("theme-" + theme)
        apply("accent-" + accent)
    }
    private mutating func apply(_ key: String) {
        if let values = Palette.table[key + "-" + mode] { colors.merge(values) { _, new in new } }
    }
    subscript(_ key: String) -> Color { colors[key] ?? .primary }
    var primary: Color { self["primary"] }
    var bg: Color { self["bg"] }
    var text: Color { self["text"] }
    var muted: Color { self["text-muted"] }
    var soft: Color { self["primary-soft"] }
    var onSoft: Color { self["on-primary-soft"] }
    var input: Color { self["surface-3"] }
    var surface: Color { self["surface"] }
    var second: Color { self["surface-2"] }
    var mine: Color { colored ? self["bubble-mine"] : input }
    var onMine: Color { colored ? self["on-bubble-mine"] : text }
    func meta(_ mine: Bool) -> Color {
        self[mine && colored ? "bubble-mine-meta" : "bubble-theirs-meta"]
    }
    func nameColor(_ name: String) -> Color { self["name-\(hashColor(name) % 8 + 1)"] }
    var reaction: Color {
        theme == "prairie" && accent == "auto" ? Color(hex: dark ? "#327EB5" : "#247FCA") : primary
    }
    func link(_ mine: Bool) -> Color {
        mine && theme == "terrasse" && accent == "auto" && colored
            ? onMine : Color(hex: dark ? "#7BC4FF" : "#1478CC")
    }
    var wallpaper: [String: Color] { Palette.table["wall-" + wall + "-" + mode] ?? [:] }
    func chat(_ chat: Chat) -> Palette {
        guard theme == "prairie", accent == "auto", !chat.pending else { return self }
        let hue =
            chat.hue.flatMap { Self.hues.contains($0) ? $0 : nil } ?? Self.hues[hashColor(chat.tag ?? chat.id) % 6]
        var copy = self
        copy.apply("hue-" + hue)
        if chat.hue == nil && !dark {
            for key in ["bubble-mine", "on-bubble-mine", "bubble-mine-meta", "tick-read"] {
                copy.colors[key] = colors[key]
            }
        }
        return copy
    }
}
func hashColor(_ value: String) -> Int {
    value.unicodeScalars.reduce(0) { ($0 * 31 + Int($1.value)) & 0xffff_ffff }
}
extension EnvironmentValues { @Entry var palette = Palette() }

enum ChatLayout {
    static let headerHeight: CGFloat = 52
    static let bottomBarHeight: CGFloat = 68
    static let sideInset: CGFloat = 16
}

extension View {
    func windowHeader() -> some View {
        frame(maxWidth: .infinity, minHeight: ChatLayout.headerHeight)
            // Keep the scroll view below the native toolbar's scroll edge effect.
            .padding(.bottom, 4)
            .background { Color.clear.contentShape(Rectangle()).gesture(WindowDragGesture()) }
    }
}

struct Wallpaper: View {
    @Environment(\.palette) var palette
    var tile: CGFloat = 420
    var body: some View {
        let wall = palette.wallpaper
        Canvas { context, size in
            let rect = Path(CGRect(origin: .zero, size: size))
            context.fill(rect, with: .color(wall["4"] ?? palette.bg))
            guard !wall.isEmpty else { return }
            let corners = [
                CGPoint.zero, CGPoint(x: size.width, y: 0), CGPoint(x: size.width, y: size.height),
                CGPoint(x: 0, y: size.height),
            ]
            for i in (0...3).reversed() {
                let color = (wall[String(i)] ?? palette.bg).opacity(palette.dark ? 0.18 : 1)
                context.fill(
                    rect,
                    with: .radialGradient(
                        Gradient(colors: [color, color.opacity(0)]), center: corners[i], startRadius: 0,
                        endRadius: 0.7 * hypot(size.width, size.height)))
            }
        }.overlay {
            if !wall.isEmpty {
                (wall["wall-ink"] ?? wall["1"] ?? .white)
                    .opacity(palette.dark ? 0.6 : 0.3)
                    .mask {
                        Canvas { context, size in
                            let doodles = context.resolve(Image(nsImage: Assets.image("Doodles")))
                            for x in stride(from: 0, to: size.width, by: tile) {
                                for y in stride(from: 0, to: size.height, by: tile) {
                                    context.draw(doodles, in: CGRect(x: x, y: y, width: tile, height: tile))
                                }
                            }
                        }
                    }
            }
        }.allowsHitTesting(false)
    }
}

struct Logo: View {
    var size: CGFloat = 64
    var body: some View {
        Image(nsImage: Assets.image("Logo")).resizable().frame(width: size, height: size).accessibilityLabel("Echo")
    }
}

struct Icon: View {
    let name: String
    let size: CGFloat
    init(_ name: String, _ size: CGFloat = 24) {
        self.name = name
        self.size = size
    }
    var body: some View {
        Image(nsImage: Assets.image(name)).renderingMode(.template).resizable().interpolation(.high)
            .frame(width: size, height: size).accessibilityHidden(true)
    }
}
struct IconButton<Glyph: View>: View {
    let glyph: Glyph
    let label: String
    let size: CGFloat
    let action: () -> Void
    @State private var hover = false
    var body: some View {
        Button(action: action) {
            glyph.frame(width: size, height: size).background(.primary.opacity(hover ? 0.07 : 0), in: Circle())
                .contentShape(Circle())
        }.buttonStyle(.plain).onHover { hover = $0 }.help(label).accessibilityLabel(label)
    }
}

extension IconButton where Glyph == Icon {
    init(_ name: String, _ label: String, action: @escaping () -> Void) {
        self.init(glyph: Icon(name), label: label, size: 44, action: action)
    }
}

struct Avatar: View {
    @Environment(\.palette) var p
    var name: String
    var value: String?
    var size: CGFloat = 52
    var chat: Chat?
    var body: some View {
        let hued = chat != nil && p.theme == "prairie" && chat?.pending == false
        let photo = value?.hasPrefix("data:image/png;base64,") == true
        ZStack {
            if chat?.kind == "invite" {
                Circle().stroke(p.muted, style: StrokeStyle(lineWidth: 1.5, dash: [4, 4]))
            } else {
                hued ? p.soft : p["avatar-\(hashColor(name)%8+1)"]
            }
            if photo, let value, let data = Data(base64Encoded: String(value.dropFirst(22))),
                let image = NSImage(data: data)
            {
                Image(nsImage: image).resizable().scaledToFill()
            } else {
                Text(value?.isEmpty == false && !photo ? value! : String(name.prefix(1)).uppercased())
                    .font(.fig(size * (value == nil ? 0.4 : 0.49), 600)).foregroundStyle(
                        hued ? p.onSoft : p["on-avatar"])
            }
        }.frame(width: size, height: size)
            .mask {
                if chat?.group == true { Image(nsImage: Assets.image("Scallop")).resizable() } else { Circle() }
            }.overlay(alignment: .bottomTrailing) {
                if chat?.verified == true {
                    Icon("check", 12).foregroundStyle(p["on-accent"]).frame(width: 18, height: 18)
                        .background(p["accent"], in: Circle()).overlay(Circle().stroke(p.bg, lineWidth: 2))
                }
            }
    }
}

struct AvatarPicker: View {
    @Environment(\.palette) var p
    @Binding var selection: String
    let choices = ["🦊", "🐻", "🐼", "🦁", "🐸", "🐙", "🦉", "🐝", "🌻", "🚀", "🎸", "☕"]
    var body: some View {
        LazyVGrid(
            columns: Array(repeating: GridItem(.fixed(48), spacing: 8), count: 6), alignment: .leading, spacing: 8
        ) {
            ForEach(choices, id: \.self) { emoji in
                Button {
                    selection = selection == emoji ? "" : emoji
                } label: {
                    Text(emoji).font(.system(size: 21)).frame(width: 48, height: 48)
                        .background(selection == emoji ? p.soft : p.second, in: Circle())
                        .overlay(Circle().stroke(p.primary, lineWidth: selection == emoji ? 2 : 0))
                }.buttonStyle(.plain)
            }
        }.frame(width: 328)
    }
}

enum Kind { case primary, soft, danger, link }
struct Pill: ButtonStyle {
    @Environment(\.palette) var p
    @Environment(\.isEnabled) var enabled
    var kind: Kind = .primary
    var fill = true
    var height: CGFloat = 48
    func makeBody(configuration c: Configuration) -> some View {
        let fg =
            kind == .primary
            ? p["on-primary"] : kind == .danger ? p["danger"] : kind == .soft ? p.onSoft : p.primary
        let bg = kind == .primary ? p.primary : kind == .soft ? p.soft : .clear
        c.label.font(.fig(height < 44 ? 15 : 17, 600)).foregroundStyle(fg).padding(
            .horizontal, height < 44 ? 14 : 20
        )
        .frame(maxWidth: fill ? .infinity : nil, minHeight: height).background(bg, in: Capsule()).contentShape(
            Capsule()
        )
        .opacity(enabled ? (c.isPressed ? 0.68 : 1) : 0.48)
    }
}
struct Card<Content: View>: View {
    @Environment(\.palette) var p
    @ViewBuilder var content: () -> Content
    var body: some View {
        VStack(alignment: .leading, spacing: 12) { content() }.frame(maxWidth: .infinity, alignment: .leading)
            .padding(20).background(p.surface, in: RoundedRectangle(cornerRadius: 28, style: .circular))
    }
}
struct Hint: View {
    @Environment(\.palette) var p
    let text: String
    init(_ text: String) { self.text = text }
    var body: some View {
        Text(text).foregroundStyle(p.muted).font(.fig(15)).lineSpacing(3).fixedSize(
            horizontal: false, vertical: true)
    }
}
struct Field: View {
    @Environment(\.palette) var p
    @FocusState private var focused: Bool
    let title: String
    @Binding var text: String
    var lines = 1
    var secure = false
    init(_ title: String, _ text: Binding<String>, lines: Int = 1, secure: Bool = false) {
        self.title = title
        _text = text
        self.lines = lines
        self.secure = secure
    }
    var body: some View {
        Group {
            if secure {
                SecureField(title, text: $text)
            } else if lines > 1 {
                TextField(title, text: $text, axis: .vertical).lineLimit(lines...max(lines, 8))
            } else {
                TextField(title, text: $text)
            }
        }.textFieldStyle(.plain).font(.fig()).focused($focused).padding(.horizontal, 16).padding(.vertical, 13)
            .frame(minHeight: 52).background(p.input)
            .overlay(alignment: .bottom) { (focused ? p.primary : p.muted).frame(height: 2) }
            .clipShape(
                UnevenRoundedRectangle(
                    topLeadingRadius: 16, bottomLeadingRadius: 4, bottomTrailingRadius: 4, topTrailingRadius: 16))
    }
}
struct ActionRow: View {
    @Environment(\.palette) var p
    let icon, title: String
    var action: () -> Void
    @State private var hover = false
    init(_ icon: String, _ title: String, action: @escaping () -> Void) {
        self.icon = icon
        self.title = title
        self.action = action
    }
    var body: some View {
        Button(action: action) {
            HStack(spacing: 12) {
                Icon(icon).foregroundStyle(p.onSoft).frame(width: 48, height: 48).background(p.soft, in: Circle())
                Text(title).font(.fig(17, 600))
                Spacer()
                Icon("chevron-right", 18).foregroundStyle(p.muted)
            }.padding(8).background(hover ? p.second : .clear, in: RoundedRectangle(cornerRadius: 16)).contentShape(
                Rectangle())
        }.buttonStyle(.plain).onHover { hover = $0 }
    }
}
