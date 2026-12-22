package io.hiki.core.search

import io.hiki.core.markdown.TextRange

/**
 * A label (a page title, a command's name) that matches a query, with what to highlight. [score] orders matches,
 * lower first: 0 every word in the label and the label starts with the first word, 1 every word in the label, 2 some
 * words only in parents but the label starts with the first word, 3 the rest. [labelRanges] are in the label,
 * [parentRanges] one list per parent (same order as the parents given, empty for a parent that shows nothing).
 */
data class LabelMatch(val score: Int, val labelRanges: List<TextRange>, val parentRanges: List<List<TextRange>>)

/**
 * Word matching (hiki/docs/ui-search-filters.md, "Words and paths"): every term is a case-insensitive substring
 * ([TextSearch], so the same Unicode case folding as before), in any order.
 *
 * - **Title:** every term is in the label or a parent's label, at least one in the label itself. A path query
 *   (`Superman/Life`): the last segment's terms are all in the label, each earlier segment's terms all in one parent,
 *   the segments' parents in order from the top (not necessarily adjacent).
 * - **Content:** every term is in the title or the text, at least one in the text; a path query has no content hits.
 */
object WordMatcher {
    /**
     * [title] (with [parents], from the top of the tree down to the direct parent) against [query]; null when it does
     * not match or the query has no terms.
     */
    fun matchTitle(title: String, parents: List<String>, query: SearchQuery): LabelMatch? {
        if (query.hasNoTerms) return null
        return if (query.isPath) matchPath(title, parents, query.pathSegments) else matchWords(title, parents, query.terms.texts())
    }

    /** Every occurrence of every term in [text] when every term occurs in it; null otherwise (or without terms). */
    fun matchText(text: String, query: SearchQuery): List<TextRange>? {
        val terms = query.terms.texts()
        if (terms.isEmpty() || !terms.all { TextSearch.contains(text, it) }) return null
        return rangesOf(text, terms)
    }

    /**
     * Whether every term of [query] occurs in at least one of [fields] (any field per term, ignoring case): the
     * command palette's rule over a command's scope, action and hidden keywords. False without terms.
     */
    fun matchesAll(fields: List<String>, query: SearchQuery): Boolean {
        val terms = query.terms.texts()
        return terms.isNotEmpty() && terms.all { term -> fields.any { TextSearch.contains(it, term) } }
    }

    /** Every occurrence of every term of [query] in [text] (a snippet's or a path's highlights); empty for none. */
    fun highlightRanges(text: String, query: SearchQuery): List<TextRange> = rangesOf(text, query.terms.texts())

    /**
     * The content rule over [terms] (term texts, as `SearchQuery.contentTerms`): every term is in [title] or one of
     * [texts], at least one in [texts]. False without terms. The local store confirms its SQL candidates with this.
     */
    fun matchesContent(title: String, texts: List<String>, terms: List<String>): Boolean {
        if (terms.isEmpty()) return false
        var anyInText = false
        for (term in terms) {
            val inText = texts.any { TextSearch.contains(it, term) }
            if (!inText && !TextSearch.contains(title, term)) return false
            anyInText = anyInText || inText
        }
        return anyInText
    }

    /** [matchesContent] over a [SearchQuery]: false for a path query. */
    fun matchesContent(title: String, texts: List<String>, query: SearchQuery): Boolean =
        !query.isPath && matchesContent(title, texts, query.contentTerms)

    /**
     * The [items] whose [label] (with [parents], top first) matches [query], best first ([LabelMatch.score]); equal
     * scores keep the order of [items] (for pages: tree order). Empty without terms.
     */
    fun <T> rank(
        items: List<T>,
        query: SearchQuery,
        label: (T) -> String,
        parents: (T) -> List<String> = { emptyList() },
    ): List<Pair<T, LabelMatch>> {
        if (query.hasNoTerms) return emptyList()
        return items.mapNotNull { item -> matchTitle(label(item), parents(item), query)?.let { item to it } }
            .sortedBy { it.second.score }
    }

    private fun matchWords(title: String, parents: List<String>, terms: List<String>): LabelMatch? {
        val inTitle = terms.filter { TextSearch.contains(title, it) }
        if (inTitle.isEmpty()) return null
        val allInTitle = inTitle.size == terms.size
        if (!allInTitle && !terms.all { term -> term in inTitle || parents.any { TextSearch.contains(it, term) } }) return null
        return LabelMatch(
            score = score(allInTitle, title, terms.first()),
            labelRanges = rangesOf(title, terms),
            parentRanges = parents.map { rangesOf(it, terms) },
        )
    }

    private fun matchPath(title: String, parents: List<String>, segments: List<List<SearchTerm>>): LabelMatch? {
        val titleTerms = segments.last().texts()
        if (!titleTerms.all { TextSearch.contains(title, it) }) return null
        val parentRanges = MutableList(parents.size) { emptyList<TextRange>() }
        var parentIndex = 0
        for (segment in segments.dropLast(1)) {
            val segmentTerms = segment.texts()
            while (parentIndex < parents.size && !segmentTerms.all { TextSearch.contains(parents[parentIndex], it) }) parentIndex++
            if (parentIndex >= parents.size) return null
            parentRanges[parentIndex] = rangesOf(parents[parentIndex], segmentTerms)
            parentIndex++
        }
        return LabelMatch(score(allInTitle = true, title, titleTerms.first()), rangesOf(title, titleTerms), parentRanges)
    }

    private fun score(allInTitle: Boolean, title: String, firstTerm: String): Int =
        (if (allInTitle) 0 else 2) + (if (title.startsWith(firstTerm, ignoreCase = true)) 0 else 1)

    /** Every occurrence of every term in [text], sorted, overlapping or touching ranges merged. */
    private fun rangesOf(text: String, terms: List<String>): List<TextRange> {
        val ranges = terms.flatMap { TextSearch.matchRanges(text, it) }.sortedBy { it.start }
        if (ranges.size < 2) return ranges
        val merged = ArrayList<TextRange>(ranges.size)
        var current = ranges.first()
        for (range in ranges.drop(1)) {
            current = if (range.start <= current.end) {
                TextRange(current.start, maxOf(current.end, range.end))
            } else {
                merged += current
                range
            }
        }
        merged += current
        return merged
    }

    private fun List<SearchTerm>.texts(): List<String> = map { it.text }
}
