import Foundation

enum TorStatus: String, Decodable { case idle, starting, ready, failed }
enum TorReason: String, Decodable { case storage, network, filtered, clock, directory, unreachable }

struct EchoState: Decodable {
    var name: String?
    var avatar: String?
    var chats: [Chat] = []
    var revision: Int?
    var chatOrder: [String]?
    mutating func merge(_ previous: EchoState) {
        guard let chatOrder else { return }
        var rows = Dictionary(previous.chats.map { ($0.id, $0) }, uniquingKeysWith: { _, last in last })
        for c in chats { rows[c.id] = c }
        chats = chatOrder.compactMap { rows[$0] } + chats.filter { $0.pending }
    }
    var mapped: [String: String] = [:]
    var links: [Device] = []
    var posts: [Post] = []
    var book: [Contact] = []
    var pass = false
    var receipts = true
    var tor = false
    var torStatus = TorStatus.idle
    var torPercent = 0
    var torReason: TorReason?
    func onNetwork(_ chat: Chat) -> Bool { chat.net == (tor ? "tor" : "clear") }
    var relays: [Relay] = []

    func chat(_ id: String) -> Chat? { chats.first { $0.id == (mapped[id] ?? id) } }
    var online: Bool { relays.contains { $0.state == "open" } }
    var active: [Chat] { chats.filter { onNetwork($0) && !$0.pending && $0.closed != true && $0.blocked != true } }
}
struct Relay: Decodable { let url, state: String }
struct Device: Decodable, Identifiable {
    let id, label, role: String
    let link, code: String?
    let confirmed: Bool
}
struct Contact: Decodable {
    let name: String
    let tel, email: String?
}
struct Invitation: Decodable {
    let name, message, group, device: String?
    let bot: Bool?
}
struct Chat: Decodable, Identifiable {
    let id, title, kind, net: String
    let created: Double
    let avatar, tag, hue, link, status: String?
    let unread: Int
    let muted, verified, archived, blocked, closed, admin, rename, approval: Bool?
    let people: [Person]?
    let messages: [Message]
    let previewOnly, older, newer: Bool?
    let summary: Message?
    let contact: Contact?
    let code: [String]?
    let strict: Privacy?
    let scheduled: [Scheduled]?
    let requests: [JoinRequest]?
    var group: Bool { kind == "group" }
    var pending: Bool { kind == "join" || kind == "invite" }
    var last: Message? { summary ?? messages.last(where: { !$0.system }) ?? messages.last }
    var date: Date { last?.date ?? Date(milliseconds: created) }
}
struct Person: Decodable, Identifiable {
    let id, name: String
    let me, admin, bot: Bool
    let avatar: String?
}
struct JoinRequest: Decodable, Identifiable { let id, name: String }
struct Privacy: Decodable {
    let me, peer, active: Bool
    let ttl: Int
}
struct Scheduled: Decodable, Identifiable {
    let id, text: String
    let at: Double
    let quote: MessageQuote?
}
struct MessageQuote: Decodable {
    let id, sender, senderID: String?
    let mine, deleted: Bool
    let text: String
    let file: Attachment?
}
struct ChatInvitation: Decodable {
    let title: String
    let own: Bool
    let chatID: String?
}
struct Message: Decodable, Identifiable {
    let id, key, text: String
    let ts: Double
    let mine, edited, deleted, forwarded, forwardable, accepted: Bool
    let status, delivery, kind, sender, senderID: String?
    let quote: MessageQuote?
    let invitation: ChatInvitation?
    let file: Attachment?
    let buttons: [[String]]?
    let reactions: [Reaction]
    let poll: Poll?
    var date: Date { Date(milliseconds: ts) }
    var system: Bool { kind == "system" }
    var preview: String { poll?.question ?? file?.name ?? text }
    var failed: Bool { status == "failed" || status == "undelivered" }
    var canAcceptInvitation: Bool {
        guard let invitation else { return false }
        return !mine && !accepted && !deleted && !invitation.own && invitation.chatID == nil
    }
    var asQuote: MessageQuote {
        MessageQuote(
            id: id, sender: sender, senderID: senderID, mine: mine, deleted: deleted,
            text: poll?.question ?? text, file: file)
    }
}
struct Attachment: Decodable {
    let name: String
    let size: Int
    let mime, thumb: String?
    let voice: Bool
}
struct Reaction: Decodable {
    let emoji: String
    let count: Int
    let mine: Bool
    let people: [String]
}
struct Poll: Decodable {
    let question: String
    let options: [String]
    let counts, mine: [Int]
    let multi, closed: Bool
}
struct Post: Decodable, Identifiable {
    let id, chat, name, text: String
    let type, status: String?
    let ts: Double
    let mine: Bool
    let file: Attachment?
    let replies: [Comment]
    let takes: [String]
}
struct Comment: Decodable, Identifiable { let id, name, text: String }
extension Date {
    init(milliseconds: Double) { self.init(timeIntervalSince1970: milliseconds / 1000) }
    var time: String { formatted(date: .omitted, time: .shortened) }
}
extension String {
    var trimmed: String { trimmingCharacters(in: .whitespacesAndNewlines) }
}
