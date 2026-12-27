#include "backend.h"
#include <QFile>
#include <algorithm>
#include <array>

namespace {
struct Emoji {
    QString symbol;
    QStringList aliases;
    QStringList keywords;
};

QList<Emoji> loadEmoji() {
    QFile file(":/assets/emoji.tsv");
    if (!file.open(QIODevice::ReadOnly))
        return {};
    QList<Emoji> entries;
    while (!file.atEnd()) {
        const auto fields = QString::fromUtf8(file.readLine()).trimmed().split('\t');
        if (fields.size() == 3)
            entries.append({fields.at(0), fields.at(1).split(' '), fields.at(2).split(' ')});
    }
    return entries;
}

bool nameCharacter(QChar ch) {
    return ch.isLetterOrNumber() || ch == '_' || ch == '+' || ch == '-';
}

bool boundary(QChar ch) {
    // Allow adjacent emoji, but not a time, a scheme, a port or an escaped colon.
    return ch.isSpace() || ch.category() == QChar::Punctuation_Open ||
           ch.category() == QChar::Punctuation_InitialQuote || ch == '"' || ch == '\'' ||
           ch.category() == QChar::Symbol_Other || ch.isLowSurrogate() || ch == u'\ufe0f' || ch == u'\u20e3';
}
} // namespace

QTextDocument *Backend::textDocument(QQuickTextDocument *editor) {
    return editor ? editor->textDocument() : nullptr;
}

QVariantMap Backend::emojiSuggestions(const QString &text, int cursor) {
    if (cursor < 2 || cursor > text.size())
        return {};
    // Qt Quick and QString use UTF-16 offsets. Only inspect the token at the caret.
    int start = cursor;
    while (start > 0 && nameCharacter(text.at(start - 1))) {
        if (cursor - start >= 64)
            return {};
        --start;
    }
    if (start == cursor || start == 0 || text.at(start - 1) != ':' ||
        (start > 1 && !boundary(text.at(start - 2))))
        return {};
    auto query = text.mid(start, cursor - start).toCaseFolded().replace(u'ё', u'е');
    if (query != "-1")
        query.replace('-', '_');

    // The file orders common suggestions first. Only an unambiguous alias can
    // trigger substitution on a closing colon. Keywords are for discovery.
    static const auto entries = loadEmoji();
    constexpr int limit = 24;

    enum Rank { Exact, Prefix, Keyword };

    std::array<QVariantList, 3> buckets;
    for (const auto &entry : entries) {
        Rank rank = Keyword;
        auto label = entry.aliases.first();
        for (const auto &alias : entry.aliases) {
            if (alias == query) {
                rank = Exact;
                label = alias;
                break;
            }
            if (rank == Keyword && alias.startsWith(query)) {
                rank = Prefix;
                label = alias;
            }
        }
        if (buckets[rank].size() == limit)
            continue;
        if (rank == Keyword && std::none_of(entry.keywords.begin(), entry.keywords.end(),
                                            [&](const QString &word) { return word.startsWith(query); }))
            continue;
        buckets[rank].append(QVariantMap{{"name", label}, {"symbol", entry.symbol}});
    }
    QVariantList items;
    for (const auto &bucket : buckets)
        items.append(bucket);
    if (items.isEmpty())
        return {};
    // A colon starting the next token belongs to that token.
    const bool closing = cursor < text.size() && text.at(cursor) == ':' &&
                         (cursor + 1 == text.size() || !nameCharacter(text.at(cursor + 1)));
    return {{"start", start - 1},
            {"end", cursor + int(closing)},
            {"exact", !buckets[Exact].isEmpty()},
            {"items", items.mid(0, limit)}};
}
