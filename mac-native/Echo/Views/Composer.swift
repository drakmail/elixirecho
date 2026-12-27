import AVFoundation
import SwiftUI
import UniformTypeIdentifiers

struct Composer: View {
    @Environment(Messenger.self) var model
    @Environment(\.palette) var p
    let chat: Chat
    @Binding var reply: String?
    @Binding var editing: String?
    @State var emoji = false
    @State private var selection: NSRange?
    @State private var emojiDismissed = false
    @State private var highlighted = 0
    private static let catalog = EmojiCompletion.Catalog(url: Assets.root.appendingPathComponent("Emoji.txt"))
    @State var attach = false
    @State var recorder: AVAudioRecorder?
    @State var recordingStart = Date()
    @FocusState var focus: Bool
    var text: String { model.drafts[chat.id] ?? "" }
    var target: Message? {
        guard let key = editing ?? reply else { return nil }
        return chat.messages.first { $0.key == key }
    }
    let choices =
        "😀 😂 🥲 😊 😍 🥰 😘 😉 😎 🤔 😮 😢 😭 😡 🥳 😴 🤗 🙃 👍 👎 👏 🙏 💪 🤝 👋 ✌️ 👀 ❤️ 🧡 💛 💚 💙 💜 🔥 ✨ 🎉 🎂 🎁 ☀️ 🌙 ⭐ 🌈 🍕 ☕ 🍷 ⚽ 🚗 ✈️ 🏠 📷 🎵 ✅ ❌ ❓ 💯"
        .split(separator: " ").map(String.init)

    var body: some View {
        let matches = completion.map { Self.catalog.matches($0.query) } ?? []
        VStack(spacing: 6) {
            if let msg = target {
                HStack(spacing: 10) {
                    Icon(editing != nil ? "pencil" : "reply", 20).foregroundStyle(p.primary)
                    if editing != nil {
                        QuotePreview(quote: msg.asQuote, chat: chat, editing: true)
                    } else {
                        QuoteLink(quote: msg.asQuote, chat: chat)
                    }
                    IconButton("x", L("Cancel", context: "action"), action: cancel)
                }.padding(.leading, 12)
            }
            HStack(alignment: .bottom, spacing: 8) {
                if recorder != nil {
                    HStack {
                        IconButton("trash-2", L("Discard")) { finish(false) }
                        Circle().fill(p["danger"]).frame(width: 9, height: 9)
                        Text(recordingStart, style: .timer).monospacedDigit()
                        Spacer()
                    }.padding(.horizontal, 8).frame(height: 52).background(p.input, in: Capsule())
                } else {
                    input(matches)
                }
                if !text.trimmed.isEmpty || recorder != nil || chat.pending || editing != nil {
                    Button(action: submit) {
                        Icon(editing != nil ? "check" : "send-horizontal").frame(width: 52, height: 52)
                            .foregroundStyle(p["on-primary"]).background(p.primary, in: Circle())
                    }
                    .buttonStyle(.plain).help(L("Send"))
                    .disabled(text.trimmed.isEmpty && recorder == nil)
                } else {
                    Button {
                        record()
                    } label: {
                        Icon("mic").frame(width: 52, height: 52).foregroundStyle(p.onSoft).background(
                            p.soft, in: Circle())
                    }.buttonStyle(.plain).help(L("Record voice message"))
                }
            }
        }
        .overlay(alignment: .topLeading) {
            VStack {
                if let completion, !matches.isEmpty {
                    suggestions(completion, matches)
                }
            }
            .fixedSize(horizontal: false, vertical: true)
            .alignmentGuide(.top) { $0[.bottom] + 6 }
        }
        .onChange(of: completion?.query) { highlighted = 0 }
        .onChange(of: chat.id) { emojiDismissed = false }
        .onDisappear { finish(false) }
        .onChange(of: reply) { _, _ in focus = true }
        .onChange(of: editing) { _, _ in focus = true }
        .onChange(of: target?.deleted) { _, deleted in
            if deleted != false {
                reply = nil
                editing = nil
            }
        }
    }

    private var completion: EmojiCompletion? {
        guard focus, !emojiDismissed, !emoji, !attach, recorder == nil,
            let selection
        else { return nil }
        return EmojiCompletion(text, selection: selection)
    }

    private func choose(_ match: EmojiCompletion.Match, for completion: EmojiCompletion) {
        guard let editor = NSApp.keyWindow?.firstResponder as? NSTextView, editor.string == text else { return }
        editor.insertText(match.emoji, replacementRange: NSRange(completion.range, in: text))
    }

    private func suggestions(_ completion: EmojiCompletion, _ matches: [EmojiCompletion.Match]) -> some View {
        VStack(spacing: 2) {
            ForEach(Array(matches.enumerated()), id: \.element.name) { index, match in
                Button {
                    choose(match, for: completion)
                } label: {
                    HStack(spacing: 10) {
                        Text(match.emoji).font(.system(size: 22)).frame(width: 30)
                        Text(":\(match.name):").font(.fig(15, 500)).lineLimit(1)
                        Spacer()
                    }
                    .padding(.horizontal, 8).frame(height: 36)
                    .foregroundStyle(index == highlighted ? p.onSoft : p.text)
                    .background(index == highlighted ? p.soft : .clear, in: RoundedRectangle(cornerRadius: 10))
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain).focusable(false)
                .onHover { if $0 { highlighted = index } }
            }
        }
        .padding(5).frame(maxWidth: 300)
        .background {
            RoundedRectangle(cornerRadius: 14).fill(p.surface)
                .shadow(color: .black.opacity(0.14), radius: 8, y: 3)
        }
    }

    private func input(_ matches: [EmojiCompletion.Match]) -> some View {
        HStack(alignment: .bottom, spacing: 4) {
            IconButton("smile", L("Emoji")) { emoji.toggle() }.popover(isPresented: $emoji) {
                LazyVGrid(columns: Array(repeating: GridItem(.fixed(32)), count: 8)) {
                    ForEach(choices, id: \.self) { e in
                        Button(e) {
                            model.drafts[chat.id, default: ""] += e
                            emoji = false
                            focus = true
                        }
                        .font(.system(size: 23)).buttonStyle(.plain)
                    }
                }.padding(12).frame(width: 344)
            }
            TextField(
                L("Message"),
                text: Binding(
                    get: { text },
                    set: { value in
                        if emojiDismissed && value.count(where: { $0 == ":" }) > text.count(where: { $0 == ":" }) {
                            emojiDismissed = false
                        }
                        model.drafts[chat.id] = value
                    }),
                axis: .vertical
            )
            .lineLimit(1...6).font(.system(size: p.size)).textFieldStyle(.plain).focused($focus)
            .padding(.vertical, 8).frame(minHeight: 44)
            .onReceive(NotificationCenter.default.publisher(for: NSTextView.didChangeSelectionNotification)) {
                event in
                guard focus, let editor = event.object as? NSTextView, editor === NSApp.keyWindow?.firstResponder
                else { return }
                selection = editor.selectedRange()
            }
            .onKeyPress(keys: [.upArrow, .downArrow]) { key in
                let count = matches.count
                guard count > 0, key.modifiers.intersection([.command, .option, .shift, .control]).isEmpty
                else { return .ignored }
                highlighted = (highlighted + (key.key == .upArrow ? count - 1 : 1)) % count
                return .handled
            }
            .onKeyPress(.escape) {
                if !matches.isEmpty {
                    emojiDismissed = true
                    return .handled
                }
                guard editing != nil || reply != nil else { return .ignored }
                cancel()
                return .handled
            }
            .onKeyPress(.return, phases: .down) { key in
                if key.modifiers.contains(.shift) {
                    guard let editor = NSApp.keyWindow?.firstResponder as? NSTextView else { return .ignored }
                    editor.insertNewlineIgnoringFieldEditor(nil)
                    return .handled
                }
                if key.modifiers.contains(.option) { return .ignored }
                if let completion, !matches.isEmpty {
                    choose(matches[min(highlighted, matches.count - 1)], for: completion)
                    return .handled
                }
                submit()
                return .handled
            }
            if !chat.pending && editing == nil {
                IconButton("plus", L("Attach")) { attach.toggle() }.popover(isPresented: $attach) {
                    VStack(alignment: .leading, spacing: 4) {
                        option("paperclip", L("Photo or file")) { filePicker() }
                        option("chart-bar", L("Poll")) { model.panel = .poll(chat.id, $reply) }
                        option("calendar-clock", L("Send later")) {
                            model.panel = .schedule(chat.id, text, $reply)
                        }
                    }.padding(10)
                }
            }
        }.padding(4).frame(minHeight: 52).background(p.input, in: RoundedRectangle(cornerRadius: 26))
    }
    func option(_ icon: String, _ title: String, _ action: @escaping () -> Void) -> some View {
        Button {
            attach = false
            action()
        } label: {
            HStack(spacing: 10) {
                Icon(icon, 19)
                Text(title).font(.fig(15, 500))
                Spacer()
            }.padding(9).frame(width: 200).contentShape(Rectangle())
        }.buttonStyle(.plain)
    }
    func cancel() {
        if editing != nil { model.drafts[chat.id] = "" }
        editing = nil
        reply = nil
        focus = true
    }
    func submit() {
        if recorder != nil {
            finish(true)
            return
        }
        let draft = text.trimmed
        guard !draft.isEmpty else { return }
        sendDraft(editing != nil ? "edit" : "send", draft)
    }
    func sendDraft(_ command: String, _ draft: String, extra: J = [:]) {
        let original = reply
        let edit = editing
        var args: J = ["id": chat.id, "kind": chat.kind, "text": draft.trimmed]
        args["key"] = edit ?? original
        model.drafts[chat.id] = ""
        reply = nil
        editing = nil
        focus = true
        Task {
            if await model.perform(command, args.plus(extra)) != nil {
                if edit == nil { model.showLatest(in: chat.id) }
            } else if text.isEmpty && editing == nil && reply == nil {
                model.drafts[chat.id] = draft
                reply = original
                editing = edit
            }
        }
    }
    func filePicker() {
        let open = NSOpenPanel()
        open.allowsMultipleSelection = false
        open.canChooseDirectories = false
        open.begin { response in
            guard response == .OK, let file = open.url else { return }
            do {
                guard (try file.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? .max) <= 20 * 1_048_576 else {
                    throw EchoError(L("Maximum file size is 20 MB."))
                }
                let data = try Data(contentsOf: file)
                let type =
                    UTType(filenameExtension: file.pathExtension)?.preferredMIMEType ?? "application/octet-stream"
                var info: [String: Any] = ["name": String(file.lastPathComponent.prefix(120)), "mime": type]
                if ["image/jpeg", "image/png", "image/webp", "image/gif"].contains(type),
                    let thumb = thumbnail(data)
                {
                    info["thumb"] = "data:image/jpeg;base64," + thumb.base64EncodedString()
                }
                send(data, info)
            } catch { model.error = error.localizedDescription }
        }
    }
    func send(_ bytes: Data, _ info: [String: Any]) {
        sendDraft("sendFile", text, extra: ["file": info, "bytes": bytes.base64EncodedString()])
    }
    func record() {
        Task {
            guard await AVCaptureDevice.requestAccess(for: .audio) else {
                model.error = L("Allow microphone access in System Settings.")
                return
            }
            guard model.current?.id == chat.id else { return }
            do {
                let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".m4a")
                let r = try AVAudioRecorder(
                    url: url,
                    settings: [
                        AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: 44100, AVNumberOfChannelsKey: 1,
                        AVEncoderBitRateKey: 64000,
                    ])
                guard r.record(forDuration: 1800) else { throw EchoError("Recording failed") }
                recordingStart = Date()
                recorder = r
            } catch { model.error = error.localizedDescription }
        }
    }
    func finish(_ sending: Bool) {
        guard let r = recorder else { return }
        recorder = nil
        let duration = Date().timeIntervalSince(recordingStart)
        r.stop()
        defer { r.deleteRecording() }
        guard sending else { return }
        do {
            let data = try Data(contentsOf: r.url)
            send(
                data,
                ["name": "Echo.m4a", "mime": "audio/mp4", "voice": true, "dur": Int(min(1800, duration).rounded())])
        } catch { model.error = error.localizedDescription }
    }
}

func thumbnail(_ data: Data) -> Data? {
    guard let src = CGImageSourceCreateWithData(data as CFData, nil),
        let thumb = CGImageSourceCreateThumbnailAtIndex(
            src, 0,
            [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true, kCGImageSourceThumbnailMaxPixelSize: 280,
            ] as CFDictionary)
    else { return nil }
    guard
        let jpg = NSBitmapImageRep(cgImage: thumb).representation(
            using: .jpeg, properties: [.compressionFactor: 0.65]), jpg.count < 44000
    else { return nil }
    return jpg
}

struct FileView: View {
    @Environment(Messenger.self) var model
    let file: Attachment
    let id, key: String
    var post = false
    var photo: NSImage?
    @State var busy = false
    @State var player: AVAudioPlayer?
    @State var playing = false
    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if photo == nil, let image = file.thumbnailImage {
                Image(nsImage: image).resizable().scaledToFit().frame(maxWidth: 260, maxHeight: 220).clipShape(
                    RoundedRectangle(cornerRadius: 12))
            }
            Button(action: load) {
                if let photo {
                    let aspect = min(3.5, max(0.5, photo.size.width / max(1, photo.size.height)))
                    Image(nsImage: photo).resizable().scaledToFill()
                        .frame(width: min(260, 220 * aspect), height: min(220, 260 / aspect))
                        .clipShape(RoundedRectangle(cornerRadius: 14))
                        .overlay { if busy { ProgressView() } }
                        .accessibilityLabel(file.name)
                } else {
                    HStack {
                        if busy {
                            ProgressView().controlSize(.small)
                        } else {
                            Icon(file.voice ? (playing ? "pause" : "play") : "file", 20)
                        }
                        Text(file.voice ? L("Voice message") : file.name).lineLimit(2)
                        Text(ByteCountFormatter.string(fromByteCount: Int64(file.size), countStyle: .file)).font(
                            .fig(12))
                    }
                }
            }.buttonStyle(.plain).disabled(busy)
        }.onDisappear {
            player?.stop()
            playing = false
        }
    }
    func load() {
        if let player {
            if player.isPlaying {
                player.pause()
                playing = false
            } else {
                play(player)
            }
            return
        }
        Task {
            busy = true
            defer { busy = false }
            guard let result = await model.perform("download", ["id": id, "key": key, "post": post]),
                let bytes = Data(base64Encoded: result)
            else { return }
            if file.voice, let audio = try? AVAudioPlayer(data: bytes) {
                player = audio
                play(audio)
                return
            }
            let dialog = NSSavePanel()
            dialog.nameFieldStringValue = (file.name as NSString).lastPathComponent
            if dialog.runModal() == .OK, let url = dialog.url {
                do { try bytes.write(to: url, options: .atomic) } catch { model.error = error.localizedDescription }
            }
        }
    }
    func play(_ audio: AVAudioPlayer) {
        playing = audio.play()
        Task {
            try? await Task.sleep(for: .seconds(max(0, audio.duration - audio.currentTime) + 0.2))
            playing = audio.isPlaying
        }
    }
}
