package io.hiki.app.comments

import androidx.compose.ui.text.TextRange
import io.hiki.core.access.UserId

/**
 * @mentions as Markdown (hiki/docs/comments.md §6): `[@Anna Novak](hiki:user/<uuid>)`, the same in page text and in
 * comment bodies. Reads and writes them through core ([io.hiki.core.comments.Mentions], [io.hiki.core.markdown.InlineParser]),
 * so the app, the server's notifications and MCP agree on what a mention is.
 */
object MentionSyntax {
    /** One mention in a text: its whole Markdown [raw], the stored [label] (without the @) and the person. */
    data class Mention(val raw: TextRange, val label: String, val userId: UserId)

    fun markdown(displayName: String, userId: UserId): String = io.hiki.core.markdown.InlineParser.mention(displayName, userId)

    fun mentionsIn(text: String): List<Mention> = io.hiki.core.comments.Mentions.spansIn(text).map { span ->
        Mention(TextRange(span.start, span.endExclusive), unescape(span.label.removePrefix("@")), span.userId)
    }

    /** [text] with every mention as plain "@Name" (snippets, collapsed rows). */
    fun plain(text: String): String = io.hiki.core.comments.Mentions.plain(text)

    private fun unescape(label: String): String = buildString {
        var index = 0
        while (index < label.length) {
            val character = label[index]
            if (character == '\\' && index + 1 < label.length) {
                append(label[index + 1])
                index += 2
            } else {
                append(character)
                index++
            }
        }
    }

    /**
     * The @ query being typed at [caret] in [text]: an `@` at the start or after whitespace, then up to 40 characters
     * without a line break, and no second `@`. Returns the `@`'s offset and the query, or null.
     */
    fun queryAt(text: String, caret: Int): Pair<Int, String>? {
        if (caret <= 0 || caret > text.length) return null
        var index = caret - 1
        while (index >= 0) {
            val character = text[index]
            if (character == '@') {
                if (index > 0 && !text[index - 1].isWhitespace() && text[index - 1] != '(') return null
                val query = text.substring(index + 1, caret)
                if (query.length > 40 || query.startsWith(' ')) return null
                return index to query
            }
            if (character == '\n' || character == ']' || character == ')') return null
            index--
        }
        return null
    }

    /** Sorts the @ menu (§6): people with access first, then those without, each by name. */
    fun sorted(candidates: List<MentionCandidate>): List<MentionCandidate> =
        candidates.sortedWith(compareBy<MentionCandidate> { !it.hasAccess }.thenBy { it.displayName.lowercase() })
}
