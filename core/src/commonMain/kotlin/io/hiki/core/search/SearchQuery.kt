package io.hiki.core.search

import io.hiki.core.markdown.TextRange

/*
 * The query language of search, the command palette and (later) search/replace (hiki/docs/ui-search-filters.md,
 * "Backend"): words, "quoted phrases", `/` path segments, filter tokens (`#tag`, `type:Book`) and a leading mode
 * prefix. Pure text in, plain data out; matching is [WordMatcher]'s.
 */

/** What a filter token filters by. */
enum class FilterKind { Tag, Type }

/**
 * The prefixes a surface understands. A filter prefix starts a filter token at the start of a word (the text's start
 * or after whitespace), ignoring case; a mode prefix (command palette: `>`) only at the start of the query.
 * [modePrefixes] maps a prefix to the mode's name, reported as [SearchQuery.mode]. [wordSeparators] split words
 * besides whitespace (outside quotes); [pathSegments] false keeps `/` part of a word (no path queries).
 */
class QueryGrammar(
    val filterPrefixes: Map<String, FilterKind>,
    val modePrefixes: Map<String, String> = emptyMap(),
    val wordSeparators: Set<Char> = emptySet(),
    val pathSegments: Boolean = true,
) {
    // Longest first, so a longer prefix wins over one it starts with.
    private val filtersLongestFirst = filterPrefixes.entries.sortedByDescending { it.key.length }
    private val modesLongestFirst = modePrefixes.entries.sortedByDescending { it.key.length }

    /** The filter prefix [word] starts with (ignoring case), or null. */
    internal fun filterPrefixOf(word: String): Map.Entry<String, FilterKind>? =
        filtersLongestFirst.firstOrNull { word.startsWith(it.key, ignoreCase = true) }

    /** The mode prefix at [index] of [text] (ignoring case), or null. */
    internal fun modePrefixAt(text: String, index: Int): Map.Entry<String, String>? =
        modesLongestFirst.firstOrNull { text.startsWith(it.key, startIndex = index, ignoreCase = true) }

    companion object {
        /** Page search: `#` and `tag:` filter by tag, `type:` and `@` by type (ui-search-filters.md, question 3). */
        val Search: QueryGrammar = QueryGrammar(
            mapOf("#" to FilterKind.Tag, "tag:" to FilterKind.Tag, "type:" to FilterKind.Type, "@" to FilterKind.Type),
        )

        /**
         * The command palette (ui-command-palette.md): no filters, no paths; a colon separates words too, so
         * "page: sh" is "page" and "sh" like "page sh".
         */
        val Commands: QueryGrammar = QueryGrammar(emptyMap(), wordSeparators = setOf(':'), pathSegments = false)
    }
}

/** One thing to look for: a word, or a "quoted phrase" (spaces kept). Matched as a substring, ignoring case. */
sealed interface SearchTerm {
    /** The text as typed (trimmed for a phrase); never empty. */
    val text: String

    data class Word(override val text: String) : SearchTerm

    data class Phrase(override val text: String) : SearchTerm
}

/**
 * A typed filter in the text (not a chip yet), such as `#hiki ` pasted in. [name] is the text after [prefix] (as
 * typed, never empty); [range] covers the prefix and the name in the parsed text.
 */
data class FilterToken(val kind: FilterKind, val prefix: String, val name: String, val range: TextRange)

/**
 * A parsed query. [mode] is the name of a leading mode prefix ([QueryGrammar.modePrefixes]), null for none.
 * [pathSegments] are the terms split at `/` outside quotes, empty segments left out: one segment is a plain query,
 * several a path query (earlier segments pin parents, the last one is the title). Filter tokens are not terms.
 */
data class SearchQuery(
    val mode: String?,
    val pathSegments: List<List<SearchTerm>>,
    val filterTokens: List<FilterToken>,
) {
    /** Every term, in typed order. */
    val terms: List<SearchTerm> get() = pathSegments.flatten()

    /** True with a `/` between two non-empty segments: titles only, no content hits. */
    val isPath: Boolean get() = pathSegments.size > 1

    /** True without terms (there may still be filter tokens or a mode). */
    val hasNoTerms: Boolean get() = pathSegments.isEmpty()

    /**
     * The terms the content search looks for (the store's `PageSearchRequest.contentTerms`): every term's text;
     * empty for a path query, which has no content hits.
     */
    val contentTerms: List<String> get() = if (isPath) emptyList() else terms.map { it.text }

    companion object {
        val Empty: SearchQuery = SearchQuery(null, emptyList(), emptyList())
    }
}

/** The filter token the caret is in, for autocomplete. [query] is the text between [prefix] and the caret. */
data class ActiveToken(val kind: FilterKind, val prefix: String, val query: String, val range: TextRange)

/** Parsing and editing of query text. */
object SearchQueries {
    /**
     * Parses [text]: an optional mode prefix at the start, then words (split at whitespace and `"`), "quoted
     * phrases" (an unclosed quote runs to the end) and filter tokens (a word starting with a filter prefix; a bare
     * prefix is ignored). Words are split at `/` into path segments; a `/` inside quotes is part of the phrase.
     */
    fun parse(text: String, grammar: QueryGrammar = QueryGrammar.Search): SearchQuery {
        var index = 0
        while (index < text.length && text[index].isWhitespace()) index++
        var mode: String? = null
        grammar.modePrefixAt(text, index)?.let { (prefix, name) ->
            mode = name
            index += prefix.length
        }
        val segments = ArrayList<List<SearchTerm>>()
        var current = ArrayList<SearchTerm>()
        val filterTokens = ArrayList<FilterToken>()
        while (index < text.length) {
            val character = text[index]
            when {
                character.isWhitespace() || character in grammar.wordSeparators -> index++
                character == '"' -> {
                    val close = text.indexOf('"', index + 1)
                    val phraseEnd = if (close < 0) text.length else close
                    val phrase = text.substring(index + 1, phraseEnd).trim()
                    if (phrase.isNotEmpty()) current += SearchTerm.Phrase(phrase)
                    index = if (close < 0) text.length else close + 1
                }
                else -> {
                    var wordEnd = index
                    while (wordEnd < text.length && !text[wordEnd].isWhitespace() && text[wordEnd] != '"' && text[wordEnd] !in grammar.wordSeparators) wordEnd++
                    val word = text.substring(index, wordEnd)
                    val atWordStart = index == 0 || text[index - 1].isWhitespace()
                    val filter = if (atWordStart) grammar.filterPrefixOf(word) else null
                    if (filter != null) {
                        val name = word.substring(filter.key.length)
                        if (name.isNotEmpty()) {
                            filterTokens += FilterToken(filter.value, word.substring(0, filter.key.length), name, TextRange(index, wordEnd))
                        }
                    } else if (!grammar.pathSegments) {
                        current += SearchTerm.Word(word)
                    } else {
                        for ((partIndex, part) in word.split('/').withIndex()) {
                            if (partIndex > 0 && current.isNotEmpty()) {
                                segments += current
                                current = ArrayList()
                            }
                            if (part.isNotEmpty()) current += SearchTerm.Word(part)
                        }
                    }
                    index = wordEnd
                }
            }
        }
        if (current.isNotEmpty()) segments += current
        return SearchQuery(mode, segments, filterTokens)
    }

    /**
     * The filter token the caret is in: the word around [caret] (from the text's start or whitespace to the next
     * whitespace) starts with a filter prefix that ends at or before [caret]. Null outside one, and inside a "quoted
     * phrase". [ActiveToken.range] covers the whole word, also the part after the caret.
     */
    fun activeToken(text: String, caret: Int, grammar: QueryGrammar = QueryGrammar.Search): ActiveToken? {
        if (caret !in 0..text.length) return null
        var start = caret
        while (start > 0 && !text[start - 1].isWhitespace()) start--
        var end = caret
        while (end < text.length && !text[end].isWhitespace()) end++
        val beforeCaret = text.substring(start, caret)
        val filter = grammar.filterPrefixOf(beforeCaret) ?: return null
        // An odd number of quotes before the word: it is inside a phrase.
        if (text.substring(0, start).count { it == '"' } % 2 == 1) return null
        return ActiveToken(
            kind = filter.value,
            prefix = beforeCaret.substring(0, filter.key.length),
            query = beforeCaret.substring(filter.key.length),
            range = TextRange(start, end),
        )
    }

    /**
     * The text after taking [token] out (committing it as a chip), and where the caret goes: where the token was. One
     * whitespace after the token goes too when the token started a word, so `foo #hik bar` becomes `foo bar` with the
     * caret before `bar`.
     */
    fun withoutToken(text: String, token: ActiveToken): Pair<String, Int> {
        val start = token.range.start.coerceIn(0, text.length)
        var end = token.range.end.coerceIn(start, text.length)
        val atWordStart = start == 0 || text[start - 1].isWhitespace()
        if (atWordStart && end < text.length && text[end].isWhitespace()) end++
        return (text.substring(0, start) + text.substring(end)) to start
    }
}
