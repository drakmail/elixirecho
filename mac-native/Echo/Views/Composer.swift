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
    @State var attach = false
    @State var recorder: AVAudioRecorder?
    @State var recordingStart = Date()
    @FocusState var focus: Bool
    var text: String { model.drafts[chat.id] ?? "" }
    let choices =
        "😀 😂 🥲 😊 😍 🥰 😘 😉 😎 🤔 😮 😢 😭 😡 🥳 😴 🤗 🙃 👍 👎 👏 🙏 💪 🤝 👋 ✌️ 👀 ❤️ 🧡 💛 💚 💙 💜 🔥 ✨ 🎉 🎂 🎁 ☀️ 🌙 ⭐ 🌈 🍕 ☕ 🍷 ⚽ 🚗 ✈️ 🏠 📷 🎵 ✅ ❌ ❓ 💯"
        .split(separator: " ").map(String.init)

    var body: some View {
        VStack(spacing: 6) {
            if let key = editing ?? reply, let msg = chat.messages.first(where: { $0.key == key }) {
                HStack {
                    Icon(editing != nil ? "pencil" : "reply", 18)
                    Text(msg.preview).lineLimit(1).font(.fig(15))
                    Spacer()
                    IconButton("x", L("Cancel", "Отменить")) {
                        if editing != nil { model.drafts[chat.id] = "" }
                        editing = nil
                        reply = nil
                    }
                }.padding(.leading, 12).background(p.second, in: RoundedRectangle(cornerRadius: 16))
            }
            HStack(alignment: .bottom, spacing: 8) {
                if recorder != nil {
                    HStack {
                        IconButton("trash-2", L("Discard", "Отменить")) { finish(false) }
                        Circle().fill(p["danger"]).frame(width: 9, height: 9)
                        Text(recordingStart, style: .timer).monospacedDigit()
                        Spacer()
                    }.padding(.horizontal, 8).frame(height: 52).background(p.input, in: Capsule())
                } else {
                    input
                }
                if !text.trimmed.isEmpty || recorder != nil || chat.pending {
                    Button(action: submit) {
                        Icon(editing != nil ? "check" : "send-horizontal").frame(width: 52, height: 52)
                            .foregroundStyle(p["on-primary"]).background(p.primary, in: Circle())
                    }
                    .buttonStyle(.plain).help(L("Send", "Отправить"))
                    .disabled(text.trimmed.isEmpty && recorder == nil)
                } else {
                    Button {
                        record()
                    } label: {
                        Icon("mic").frame(width: 52, height: 52).foregroundStyle(p.onSoft).background(
                            p.soft, in: Circle())
                    }.buttonStyle(.plain).help(L("Record voice message", "Записать голосовое сообщение"))
                }
            }
        }.onDisappear { finish(false) }
            .onChange(of: reply) { _, _ in focus = true }
            .onChange(of: editing) { _, _ in focus = true }
    }
    var input: some View {
        HStack(alignment: .bottom, spacing: 4) {
            IconButton("smile", L("Emoji", "Эмодзи")) { emoji.toggle() }.popover(isPresented: $emoji) {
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
                L("Message", "Сообщение"), text: Binding(get: { text }, set: { model.drafts[chat.id] = $0 }),
                axis: .vertical
            )
            .lineLimit(1...6).font(.fig(p.size)).textFieldStyle(.plain).focused($focus).padding(.vertical, 11)
            .onKeyPress(.return, phases: .down) { key in
                if key.modifiers.contains(.shift) || key.modifiers.contains(.option) { return .ignored }
                submit()
                return .handled
            }
            if !chat.pending && editing == nil {
                IconButton("plus", L("Attach", "Вложение")) { attach.toggle() }.popover(isPresented: $attach) {
                    VStack(alignment: .leading, spacing: 4) {
                        option("paperclip", L("Photo or file", "Фото или файл")) { filePicker() }
                        option("chart-bar", L("Poll", "Опрос")) { model.panel = .poll(chat.id) }
                        option("calendar-clock", L("Send later", "Отправить позже")) {
                            model.panel = .schedule(chat.id, text)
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
    func submit() {
        if recorder != nil {
            finish(true)
            return
        }
        let draft = text.trimmed
        guard !draft.isEmpty else { return }
        var args: [String: Any] = ["id": chat.id, "kind": chat.kind, "text": draft]
        if let key = editing ?? reply { args["key"] = key }
        let command = editing != nil ? "edit" : "send"
        model.drafts[chat.id] = ""
        reply = nil
        editing = nil
        focus = true
        Task {
            if await model.perform(command, args) == nil && text.isEmpty { model.drafts[chat.id] = draft }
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
                    throw EchoError(L("Maximum file size is 20 MB.", "Максимальный размер файла — 20 МБ."))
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
        let draft = text
        let args: J = ["id": chat.id, "text": draft.trimmed, "file": info, "bytes": bytes.base64EncodedString()]
        Task {
            if await model.perform("sendFile", args) == nil && text.isEmpty { model.drafts[chat.id] = draft }
        }
        model.drafts[chat.id] = ""
        reply = nil
    }
    func record() {
        Task {
            guard await AVCaptureDevice.requestAccess(for: .audio) else {
                model.error = L(
                    "Allow microphone access in System Settings.",
                    "Разрешите доступ к микрофону в системных настройках.")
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
    @State var busy = false
    @State var player: AVAudioPlayer?
    @State var playing = false
    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if let thumb = file.thumb?.split(separator: ",").last, let data = Data(base64Encoded: String(thumb)),
                let image = NSImage(data: data)
            {
                Image(nsImage: image).resizable().scaledToFit().frame(maxWidth: 260, maxHeight: 220).clipShape(
                    RoundedRectangle(cornerRadius: 12))
            }
            Button(action: load) {
                HStack {
                    if busy {
                        ProgressView().controlSize(.small)
                    } else {
                        Icon(file.voice ? (playing ? "pause" : "play") : "file", 20)
                    }
                    Text(file.voice ? L("Voice message", "Голосовое сообщение") : file.name).lineLimit(2)
                    Text(ByteCountFormatter.string(fromByteCount: Int64(file.size), countStyle: .file)).font(
                        .fig(12))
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
