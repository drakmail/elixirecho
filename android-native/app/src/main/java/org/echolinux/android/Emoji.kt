package org.echolinux.android

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.util.Locale

internal data class EmojiItem(val name: String, val symbol: String)

internal data class EmojiMatch(
    val start: Int,
    val end: Int,
    val exact: Boolean,
    val items: List<EmojiItem>,
)

/** Colon-triggered emoji autocomplete matching linux-native/src/presentation/emoji.cpp. */
internal class EmojiIndex(private val entries: List<Entry>) {
    internal data class Entry(
        val symbol: String,
        val aliases: List<String>,
        val keywords: List<String>,
    )

    fun suggest(text: String, cursor: Int): EmojiMatch? {
        if (cursor < 2 || cursor > text.length) return null
        var start = cursor
        while (start > 0 && nameCharacter(text[start - 1])) {
            if (cursor - start >= 64) return null
            start--
        }
        if (start == cursor || start == 0 || text[start - 1] != ':') return null
        if (start > 1 && !boundary(text[start - 2])) return null

        var query = text.substring(start, cursor).lowercase(Locale.ROOT).replace('ё', 'е')
        if (query != "-1") query = query.replace('-', '_')

        val exact = ArrayList<EmojiItem>(LIMIT)
        val prefix = ArrayList<EmojiItem>(LIMIT)
        val keyword = ArrayList<EmojiItem>(LIMIT)

        for (entry in entries) {
            var rank = 2
            var label = entry.aliases.first()
            for (alias in entry.aliases) {
                if (alias == query) {
                    rank = 0
                    label = alias
                    break
                }
                if (rank == 2 && alias.startsWith(query)) {
                    rank = 1
                    label = alias
                }
            }
            val bucket =
                when (rank) {
                    0 -> exact
                    1 -> prefix
                    else -> keyword
                }
            if (bucket.size == LIMIT) continue
            if (rank == 2 && entry.keywords.none { it.startsWith(query) }) continue
            bucket.add(EmojiItem(label, entry.symbol))
        }

        val combined = ArrayList<EmojiItem>(LIMIT)
        for (bucket in listOf(exact, prefix, keyword)) {
            for (item in bucket) {
                if (combined.size == LIMIT) break
                combined.add(item)
            }
            if (combined.size == LIMIT) break
        }
        if (combined.isEmpty()) return null

        val closing =
            cursor < text.length &&
                text[cursor] == ':' &&
                (cursor + 1 == text.length || !nameCharacter(text[cursor + 1]))
        return EmojiMatch(
            start = start - 1,
            end = cursor + if (closing) 1 else 0,
            exact = exact.isNotEmpty(),
            items = combined,
        )
    }

    companion object {
        private const val LIMIT = 24

        fun load(stream: InputStream): EmojiIndex {
            val list = ArrayList<Entry>(2000)
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val parts = line.trim().split('\t')
                    if (parts.size == 3) {
                        val aliases = parts[1].split(' ').filter { it.isNotEmpty() }
                        val keywords = parts[2].split(' ').filter { it.isNotEmpty() }
                        if (parts[0].isNotEmpty() && aliases.isNotEmpty()) {
                            list.add(Entry(parts[0], aliases, keywords))
                        }
                    }
                }
            }
            return EmojiIndex(list)
        }

        internal fun nameCharacter(ch: Char): Boolean =
            ch.isLetterOrDigit() || ch == '_' || ch == '+' || ch == '-'

        internal fun boundary(ch: Char): Boolean =
            ch.isWhitespace() ||
                ch.category == CharCategory.START_PUNCTUATION ||
                ch.category == CharCategory.INITIAL_QUOTE_PUNCTUATION ||
                ch == '"' ||
                ch == '\'' ||
                ch.category == CharCategory.OTHER_SYMBOL ||
                ch.isLowSurrogate() ||
                ch == '\uFE0F' ||
                ch == '\u20E3'
    }
}
