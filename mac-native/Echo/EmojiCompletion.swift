import Foundation

struct EmojiCompletion {
    struct Match {
        let emoji: String
        let name: String
    }

    let range: Range<String.Index>
    let query: String

    init?(_ text: String, selection: NSRange) {
        guard selection.length == 0, let end = Range(selection, in: text)?.lowerBound else { return nil }
        var start = end
        while start > text.startIndex {
            let previous = text.index(before: start)
            let c = text[previous]
            if c == ":" {
                if previous > text.startIndex {
                    let before = text[text.index(before: previous)]
                    guard !before.isLetter && !before.isNumber && before != "_" else { return nil }
                }
                range = previous..<end
                query = text[start..<end].lowercased()
                return
            }
            guard c.isASCII && (c.isLetter || c.isNumber || "_+-".contains(c)) else { return nil }
            start = previous
        }
        return nil
    }

    // Emoji and aliases from github/gemoji v4.1.0, db/emoji.json. See Licenses/gemoji.txt.
    struct Catalog {
        private let entries: [(emoji: String, aliases: [String])]

        init(url: URL) {
            let data = (try? String(contentsOf: url, encoding: .utf8)) ?? ""
            entries = data.split(separator: "\n").compactMap { line in
                let fields = line.split(separator: " ").map(String.init)
                guard fields.count >= 2 else { return nil }
                return (fields[0], Array(fields.dropFirst()))
            }
        }

        func matches(_ query: String) -> [Match] {
            var prefixes: [Match] = []
            var others: [Match] = []
            var exact: Match?
            for entry in entries {
                if entry.aliases.contains(query) {
                    exact = Match(emoji: entry.emoji, name: query)
                } else if prefixes.count < 5, let name = entry.aliases.first(where: { $0.hasPrefix(query) }) {
                    prefixes.append(Match(emoji: entry.emoji, name: name))
                } else if others.count < 5, let name = entry.aliases.first(where: { $0.contains(query) }) {
                    others.append(Match(emoji: entry.emoji, name: name))
                }
                if query.isEmpty && prefixes.count == 5 { break }
            }
            return Array(([exact].compactMap { $0 } + prefixes + others).prefix(5))
        }
    }
}
