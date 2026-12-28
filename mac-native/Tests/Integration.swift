import CryptoKit
import Foundation

@main struct Integration {
    static func checkInvitations() async throws {
        let fm = FileManager.default
        let dir = fm.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? fm.removeItem(at: dir) }
        let first = Peer(directory: dir.appendingPathComponent("a"), key: SymmetricKey(size: .bits256))
        let second = Peer(directory: dir.appendingPathComponent("b"), key: SymmetricKey(size: .bits256))
        defer {
            first.engine.stop()
            second.engine.stop()
        }
        let a = first.engine.command
        let b = second.engine.command
        _ = try await a("start", [:])
        _ = try await b("start", ["ru": true])
        _ = try await a("profile", ["text": "Алиса"])
        _ = try await b("profile", ["text": "Маша", "avatar": "☕"])
        try await first.wait("sender relay") { $0.online }
        try await second.wait("receiver relay") { $0.online }
        let pending = try await a("invite", ["name": "Маша", "text": "Как дела?"])
        let url = first.state.chat(pending)!.link!
        let raw = try await b("peek", ["text": url])
        let preview = try JSONDecoder().decode(Invitation.self, from: Data(raw.utf8))
        precondition(preview.message == "Как дела?")
        _ = try await a("profile", ["text": "Алиса", "avatar": "🦊"])
        let receiver = try await b("accept", ["text": url, "reply": "Отлично"])
        try await first.wait("native join") { $0.chat(pending)?.last?.text == "Отлично" }
        let chat = first.state.chat(pending)!
        precondition(chat.avatar == "☕")
        try await second.wait("avatar changed after invite") { $0.chat(receiver)?.avatar == "🦊" }
        let original = second.state.chat(receiver)!.last!
        let multiline = "Прекрасно!\n\nДо встречи 👋"
        _ = try await a("send", ["id": chat.id, "key": chat.last!.key, "text": multiline])
        try await second.wait("quote") { $0.chat(receiver)?.last?.quote?.text == "Отлично" }
        precondition(second.state.chat(receiver)?.last?.text == multiline)
        let quote = second.state.chat(receiver)!.last!.quote!
        precondition(quote.mine && quote.sender == "Маша" && quote.id == chat.last!.id)
        precondition(first.state.chat(chat.id)?.last?.quote?.mine == false)
        let key = first.state.chat(pending)!.last!.key
        let edited = "Здорово!\nДо завтра!"
        _ = try await a("edit", ["id": chat.id, "key": key, "text": edited])
        try await second.wait("edit") { $0.chat(receiver)?.last?.text == edited }
        _ = try await a("erase", ["id": chat.id, "key": key, "on": true])
        try await second.wait("delete") { $0.chat(receiver)?.last?.deleted == true }
        _ = try await b(
            "schedule",
            [
                "id": receiver, "text": "Пока!", "key": original.key,
                "at": Date().addingTimeInterval(3600).timeIntervalSince1970 * 1000,
            ])
        precondition(second.state.chat(receiver)?.scheduled?.first?.quote?.id == quote.id)
        let sid = second.state.chat(receiver)!.scheduled!.first!.id
        _ = try await b("sendNow", ["id": receiver, "key": sid])
        try await first.wait("schedule") { $0.chat(pending)?.last?.text == "Пока!" }
        precondition(first.state.chat(pending)?.last?.quote?.text == "Отлично")
        let scheduled = first.state.chat(pending)!.last!
        _ = try await a("poll", ["id": chat.id, "key": scheduled.key, "text": "Когда?", "options": ["А", "Б"]])
        try await second.wait("poll reply") { $0.chat(receiver)?.last?.quote?.id == scheduled.id }
        let poll = second.state.chat(receiver)!.last!
        _ = try await b(
            "sendFile",
            [
                "id": receiver, "key": poll.key, "text": "Вот", "bytes": Data("test".utf8).base64EncodedString(),
                "file": ["name": "test.txt", "mime": "text/plain"],
            ])
        try await first.wait("file reply") { $0.chat(chat.id)?.last?.quote?.text == "Когда?" }
        let file = first.state.chat(chat.id)!.last!
        _ = try await a("send", ["id": chat.id, "key": file.key, "text": "Спасибо!"])
        try await second.wait("quoted attachment") { $0.chat(receiver)?.last?.quote?.file?.name == "test.txt" }
        let receivedQuote = second.state.chat(receiver)!.last!.quote!
        precondition(receivedQuote.text == "Вот" && receivedQuote.id == file.id)
        _ = try await a("erase", ["id": chat.id, "key": file.key, "on": false])
        let missing = first.state.chat(chat.id)!.last!.quote!
        precondition(missing.id == nil && missing.file == nil && missing.text.isEmpty)
        let invited = try await a("group", ["text": "Поход", "members": [chat.id]])
        let sent = first.state.chat(chat.id)!.last!
        precondition(!sent.canAcceptInvitation && sent.invitation?.chatID == invited)
        try await second.wait("recipient can accept") { $0.chat(receiver)?.last?.canAcceptInvitation == true }
        let incoming = second.state.chat(receiver)!.last!
        precondition(incoming.invitation?.title == "Поход")
        let accepted = try await b("acceptShared", ["id": receiver, "key": incoming.key])
        try await second.wait("joined from message") { $0.chat(accepted)?.group == true }
        precondition(second.state.chat(receiver)?.last?.canAcceptInvitation == false)
        print(
            "PASS: reply metadata, scheduled replies, polls, attachments, missing originals and invitation actions")
        _ = try await a("strict", ["id": chat.id, "on": true])
        try await second.wait("strict request") { $0.chat(receiver)?.strict?.peer == true }
        _ = try await b("strict", ["id": receiver, "on": true])
        try await first.wait("strict acceptance") { $0.chat(chat.id)?.strict?.active == true }
        _ = try await a("send", ["id": chat.id, "text": "Online only"])
        try await second.wait("ephemeral") { $0.chat(receiver)?.last?.text == "Online only" }
        _ = try await b("read", ["id": receiver])
        try await first.wait("read receipt") { $0.chat(chat.id)?.last?.delivery == "r" }
        let group = try await a("group", ["text": "Test"])
        let groupLink = try await a("groupLink", ["id": group])
        _ = try await a("approval", ["id": group, "on": true])
        _ = try await b("accept", ["text": groupLink])
        try await first.wait("request") { $0.chat(group)?.requests?.count == 1 }
        let req = first.state.chat(group)!.requests!.first!
        _ = try await a("review", ["id": group, "key": req.id, "on": false])
        try await second.wait("declined") { $0.chats.contains { $0.status == "declined" } }
        let newLink = try await a("groupLink", ["id": group, "on": true])
        precondition(newLink != groupLink && first.state.chat(group)!.approval == true)
        let join = try await b("accept", ["text": newLink, "reply": "Thank you"])
        try await first.wait("new request") { $0.chat(group)?.requests?.count == 1 }
        _ = try await b("profile", ["text": "Маша", "avatar": "🐻"])
        let secondReq = first.state.chat(group)!.requests!.first!
        _ = try await a("review", ["id": group, "key": secondReq.id, "on": true])
        try await first.wait("approved") { $0.chat(group)?.last?.text == "Thank you" }
        try await first.wait("avatar changed while awaiting approval") {
            $0.chat(group)?.people?.first(where: { !$0.me })?.avatar == "🐻"
        }
        let groupID = second.state.chat(join)!.id
        let person = first.state.chat(group)!.people!.first { !$0.me }!
        let greeting = first.state.chat(group)!.last!
        precondition(greeting.senderID == person.id)
        _ = try await a("send", ["id": group, "key": greeting.key, "text": "Welcome!"])
        try await second.wait("group quote") { $0.chat(groupID)?.last?.quote?.senderID == person.id }
        let myGreeting = second.state.chat(groupID)!.last!.quote!
        precondition(myGreeting.mine && myGreeting.text == "Thank you")
        _ = try await a("post", ["id": group, "type": "news", "text": "Greetings"])
        try await second.wait("received post") { $0.posts.first?.text == "Greetings" }
        _ = try await b("replyPost", ["id": groupID, "key": second.state.posts.first!.id, "text": "Reply"])
        try await first.wait("post reply") { $0.posts.first?.replies.first?.text == "Reply" }
        _ = try await a("remove", ["id": group, "key": person.id])
        try await second.wait("removal") { $0.chat(groupID)?.closed == true }
        print("PASS: ephemeral messaging, read receipt, group approval, denial, reset, post reply, removal")
        print("PASS: invitation preview, quoted replies, editing, deletion, scheduled send")
    }

    static func checkReverse() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let native = Peer(directory: dir.appendingPathComponent("native"), key: SymmetricKey(size: .bits256))
        defer { native.engine.stop() }
        let run = native.engine.command
        _ = try await run("start", [:])
        _ = try await run("profile", ["text": "Mac", "avatar": "☕"])
        let web = Process()
        web.executableURL = URL(filePath: "/usr/bin/env")
        web.arguments = [
            "deno", "run", "--allow-net=127.0.0.1:17777", "--allow-env=OC_TEST_RELAY", "--allow-write=" + dir.path,
            "--config=../bots/deno.json", "Tests/Reverse.js", dir.path,
        ]
        web.environment = ProcessInfo.processInfo.environment.merging(["OC_TEST_RELAY": "ws://127.0.0.1:17777"]) {
            _, new in new
        }
        try web.run()
        defer { if web.isRunning { web.terminate() } }
        func accept(_ file: String, _ reply: String) async throws -> String {
            let url = dir.appendingPathComponent(file)
            try await native.wait("web offer " + file) { _ in FileManager.default.fileExists(atPath: url.path) }
            let link = "https://elixirecho.org/app/#i=" + (try String(contentsOf: url, encoding: .utf8))
            let preview = try await run("peek", ["text": link])
            let info = try JSONDecoder().decode(Invitation.self, from: Data(preview.utf8))
            precondition(file == "group" ? info.group == "From web" : info.message == "Invitation from web")
            return try await run("accept", ["text": link, "reply": reply])
        }
        let direct = try await accept("invite", "From Swift")
        try await native.wait("reverse direct") { $0.chat(direct)?.last?.text == "Web accepted" }
        let group = try await accept("group", "Joined group")
        try await native.wait("web rotation") { $0.chat(group)?.last?.text == "After rotation" }
        _ = try await run("send", ["id": native.state.chat(group)!.id, "text": "Still here"])
        try await native.wait("reverse group") { $0.chat(group)?.last?.text == "Verified" }
        print("PASS: web-initiated Ed25519 direct chat and ML-DSA group, web key rotation")
    }

    static func main() async throws {
        if CommandLine.arguments.count == 3 && CommandLine.arguments[1] == "--interrupt-save" {
            try Reliability.interrupt(URL(filePath: CommandLine.arguments[2]))
            return
        }
        setvbuf(stdout, nil, _IOLBF, 0)
        try MLSTests.check()
        if CommandLine.arguments.last == "mls" { return }
        try Interop.check()
        if CommandLine.arguments.last == "interop" { return }
        let fm = FileManager.default
        let dir = fm.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? fm.removeItem(at: dir) }
        let key = SymmetricKey(size: .bits256)
        try await Reliability.check()
        try await checkInvitations()
        try await checkReverse()
        let a = Peer(directory: dir, key: key)
        let run = a.engine.command
        _ = try await run("start", [:])
        _ = try await run("profile", ["text": "Алиса", "avatar": "🦊"])
        try await a.wait("relay") { $0.online }
        let invite = try await run("invite", ["name": "Béa", "text": "Привет 👋"])
        let peer = Process()
        peer.executableURL = URL(filePath: "/usr/bin/env")
        peer.arguments = [
            "deno", "run", "--allow-net=127.0.0.1:17777", "--allow-env=OC_TEST_RELAY",
            "--config=../bots/deno.json", "Tests/Peer.js", a.state.chat(invite)!.link!,
        ]
        peer.environment = ProcessInfo.processInfo.environment.merging(["OC_TEST_RELAY": "ws://127.0.0.1:17777"]) {
            _, new in new
        }
        try peer.run()
        defer { if peer.isRunning { peer.terminate() } }
        try await a.wait("peer") { $0.chat(invite)?.last?.text == "Hello from upstream" }
        let chat = a.state.chat(invite)!
        precondition(chat.previewOnly == true && chat.messages.count == 1)
        _ = try await run("history", ["id": chat.id])
        let opened = a.state.chat(chat.id)!
        precondition(opened.previewOnly == false && opened.messages.last?.id == chat.messages.last?.id)
        _ = try await run("send", ["id": chat.id, "text": "Reply from macOS"])
        try await a.wait("safety code") { $0.chat(invite)?.last?.text == chat.code!.joined() }
        try await a.wait("reaction") {
            $0.chat(invite)?.messages.contains(where: { $0.reactions.first?.emoji == "❤️" }) == true
        }
        _ = try await run("poll", ["id": chat.id, "text": "Tea?", "options": ["Yes", "No"], "on": false])
        try await a.wait("vote") {
            $0.chat(invite)?.messages.contains(where: { $0.poll?.counts == [0, 1] }) == true
        }
        try await a.wait("reply") { $0.chat(invite)?.last?.text == "Voted" }
        let group = try await run("group", ["text": "Friends", "avatar": "🦁"])
        _ = try await run("post", ["id": group, "text": "First post", "type": "news", "on": false])
        try await a.wait("post") { $0.posts.first?.text == "First post" }
        let b = Peer(directory: dir.appendingPathComponent("linked"), key: key)
        _ = try await b.engine.command("start")
        let offer = try await b.engine.command("startLink", ["text": "Laptop"])
        try await b.wait("linking relay") { $0.online }
        let link = b.state.links.first!.link!
        _ = try await run("accept", ["text": link])
        try await b.wait("linked") { $0.links.first?.code != nil }
        precondition(a.state.links.first?.code == b.state.links.first?.code)
        precondition(b.state.chats.isEmpty)
        _ = try await b.engine.command("confirmLink", ["id": offer])
        try await b.wait("history") { $0.chats.contains { $0.kind == "group" && $0.title == "Friends" } }
        let bytes = Data("Test attachment".utf8).base64EncodedString()
        _ = try await run(
            "sendFile",
            ["id": group, "text": "Caption", "file": ["name": "test.txt", "mime": "text/plain"], "bytes": bytes])
        try await b.wait("attachment") { $0.chats.contains { $0.kind == "group" && $0.last?.file != nil } }
        let copied = b.state.chats.first { $0.kind == "group" }!
        let downloaded = try await b.engine.command("download", ["id": copied.id, "key": copied.last!.key])
        precondition(downloaded == bytes)
        print("PASS: device confirmation, history transfer, encrypted file round trip")
        _ = try await run("unlink", ["id": a.state.links.first!.id])
        try await b.wait("unlink") { $0.chat(copied.id)?.closed == true }
        print("PASS: device removal")
        b.engine.stop()
        _ = try await run("password", ["text": "A тестовый пароль!", "old": ""])
        a.engine.stop()
        for name in try fm.contentsOfDirectory(atPath: dir.path) where name != "linked" {
            let bytes = try Data(contentsOf: dir.appendingPathComponent(name))
            precondition(bytes.range(of: Data("Reply from macOS".utf8)) == nil)
        }
        let restored = Peer(directory: dir, key: key)
        let start = try await restored.engine.command("start")
        precondition(start == "locked")
        _ = try await restored.engine.command("unlock", ["text": "A тестовый пароль!"])
        _ = try await restored.engine.command("history", ["id": chat.id])
        precondition(
            restored.state.chat(chat.id)?.messages.contains(where: { $0.text == "Voted" }) == true
                && restored.state.posts.count == 1)
        restored.engine.stop()
        print("PASS: WebCrypto interoperability, messages, emoji, reactions, poll, group post, encrypted restore")
    }
}
