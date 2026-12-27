import Foundation

@main enum EmojiCompletionTests {
    static func main() {
        let catalog = EmojiCompletion.Catalog(url: URL(fileURLWithPath: "Resources/Emoji.txt"))
        func complete(_ text: String) -> EmojiCompletion? {
            EmojiCompletion(text, selection: NSRange(location: text.utf16.count, length: 0))
        }
        precondition(complete(":")?.query == "")
        precondition(catalog.matches("").count == 5)
        precondition(complete("привет :SMI")?.query == "smi")
        precondition(catalog.matches("smile").first?.emoji == "😄")
        precondition(catalog.matches("heart").first?.emoji == "❤️")
        precondition(catalog.matches("+1").first?.emoji == "👍")
        precondition(catalog.matches("thumbsup").first?.emoji == "👍")
        precondition(catalog.matches("no_such_emoji").isEmpty)
        for text in ["12:30", "https://example.org", "слово:sm", ":sm ", ":smile:"] {
            precondition(complete(text) == nil)
        }
        let prefix = "👩‍💻 Привет\n:blue_he"
        let text = prefix + " мир"
        let range = NSRange(location: prefix.utf16.count, length: 0)
        let completion = EmojiCompletion(text, selection: range)!
        let emoji = catalog.matches(completion.query).first!.emoji
        precondition(text.replacingCharacters(in: completion.range, with: emoji) == "👩‍💻 Привет\n💙 мир")
        precondition(EmojiCompletion(text, selection: NSRange(location: 0, length: 3)) == nil)
        precondition(EmojiCompletion("😄", selection: range) == nil)
        print("Emoji completion tests passed")
    }
}
