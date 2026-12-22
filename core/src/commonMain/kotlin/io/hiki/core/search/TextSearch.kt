package io.hiki.core.search

import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.isDatabaseBlockText
import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.databases.liveSlots
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.embeds.InlineFormulas
import io.hiki.core.markdown.DisplayProjection
import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineStyle
import io.hiki.core.markdown.TextRange

/**
 * Text matching for page search (hiki/docs/ui-search.md, "Matching"): a case-insensitive substring of the title or of
 * the page text as shown (Markdown markers hidden, page links shown by their label). The same rules run on every
 * platform; the local store only uses SQL to narrow the candidates ([likePattern]).
 */
object TextSearch {
    /** The escape character of [likePattern] (`LIKE ? ESCAPE '\'`). */
    const val LIKE_ESCAPE: Char = '\\'

    /** The query as matched: surrounding whitespace is ignored. An empty result means "no query". */
    fun normalizeQuery(input: String): String = input.trim()

    /** True if [text] contains [query], ignoring case. An empty [query] matches nothing. */
    fun contains(text: String, query: String): Boolean = query.isNotEmpty() && text.indexOf(query, ignoreCase = true) >= 0

    /** Offset of the first case-insensitive occurrence of [query] in [text], or -1 (always -1 for an empty query). */
    fun firstMatch(text: String, query: String): Int = if (query.isEmpty()) -1 else text.indexOf(query, ignoreCase = true)

    /** Every non-overlapping case-insensitive occurrence of [query] in [text], left to right (the highlighted ranges). */
    fun matchRanges(text: String, query: String): List<TextRange> {
        if (query.isEmpty()) return emptyList()
        val ranges = ArrayList<TextRange>()
        var searchFrom = 0
        while (searchFrom <= text.length - query.length) {
            val found = text.indexOf(query, startIndex = searchFrom, ignoreCase = true)
            if (found < 0) break
            ranges += TextRange(found, found + query.length)
            searchFrom = found + query.length
        }
        return ranges
    }

    /**
     * A SQL `LIKE` pattern (`ESCAPE '\'`) that matches at least every text containing [query] ignoring case: SQLite's
     * `LIKE` folds ASCII letters only, so every non-ASCII character becomes `_` (any one character), and `%`, `_` and
     * the escape character are escaped. Candidates are then checked with [contains].
     */
    fun likePattern(query: String): String = buildString(query.length + 2) {
        append('%')
        for ((index, character) in query.withIndex()) {
            when {
                character == '%' || character == '_' || character == LIKE_ESCAPE -> append(LIKE_ESCAPE).append(character)
                // SQLite's `_` is one code point: the low half of a surrogate pair adds nothing.
                character.isLowSurrogate() && index > 0 && query[index - 1].isHighSurrogate() -> Unit
                character.code > 0x7F -> append('_')
                else -> append(character)
            }
        }
        append('%')
    }

    /**
     * A block's text as the search sees it: its display text (block prefix, inline markers and escapes hidden, page
     * links by their stored label, so a link's target id never matches).
     */
    fun searchableBlockText(rawText: String): String {
        // A database block's JSON is never searched, only its views' names (docs/databases.md D1.1, proposed 2).
        if (isDatabaseBlockText(rawText)) {
            val config = parseDatabaseBlock(rawText) ?: return ""
            return liveSlots(config).mapNotNull { (it.second as? ViewSlot.Local)?.view?.name }.joinToString(" · ")
        }
        // An embed block's config is searched as nothing: the embedded text is found on its source page (embeds.md §6.2).
        if (EmbedConfigCodec.isEmbedText(rawText)) return ""
        val parsed = InlineParser.parse(rawText)
        val display = DisplayProjection.project(parsed) { null }
        val formulas = parsed.spans.filter { it.style == InlineStyle.Formula }
        if (formulas.isEmpty()) return display.text
        // Inline formulas (D9, proposed 81): a linked property by its label, any other formula by its code.
        val ranges = display.spans.filter { it.style == InlineStyle.Formula }.map { it.range }
        val searchable = StringBuilder(display.text)
        for ((span, range) in formulas.zip(ranges).asReversed()) {
            searchable.setRange(range.start, range.end, InlineFormulas.searchText(rawText.substring(span.content.start, span.content.end)))
        }
        return searchable.toString()
    }
}
