package io.hiki.app.editor

import io.hiki.core.model.PageId
import io.hiki.core.search.QueryGrammar
import io.hiki.core.search.SearchQueries
import io.hiki.core.search.SearchQuery
import io.hiki.core.search.TextSearch
import io.hiki.core.search.WordMatcher

/**
 * The one page matcher of every page picker outside the main search (`[[`, `/embed` and the select toolbar's page
 * picker, Move to…, the canvas's embed picker, the link menus, the inline formula's page step). Matching is the main
 * search's ([WordMatcher.matchTitle], hiki/docs/ui-search-filters.md "Words and paths"): the query's words in any
 * order, each a case-insensitive substring of the title or of an ancestor's title, at least one in the title itself;
 * so `C A` finds `A / B / C`. A `/` makes a path query (`A/C`). Unlike the search, `#` and `type:` are plain text
 * here: the pickers have no tag or type index.
 *
 * Ranking, best first: every word in the title before words found only in ancestors; the title starting with a word
 * before a title word starting with one before any substring; fewer ancestors; recently opened; in the same tree as
 * the current page; a shorter path; then the order given (tree order).
 */
object PageMatcher {
    /** The pickers' grammar: words, "phrases" and `/` paths, no filter tokens. */
    val Grammar: QueryGrammar = QueryGrammar(filterPrefixes = emptyMap())

    /** [text] as the pickers read it. */
    fun parse(text: String): SearchQuery = SearchQueries.parse(text, Grammar)

    /** Whether [page] matches [query]; every page matches a query without words. */
    fun matches(page: LinkablePage, query: String): Boolean {
        val parsed = parse(query)
        return parsed.hasNoTerms || WordMatcher.matchTitle(page.title, page.path, parsed) != null
    }

    /**
     * The [pages] matching [query], best first (see [PageMatcher]). Without words every page, in the order given except
     * that [recentPageIds] (most recent first) come first, then the pages in [currentPageId]'s tree.
     */
    fun rank(
        pages: List<LinkablePage>,
        query: String,
        recentPageIds: List<PageId> = emptyList(),
        currentPageId: PageId? = null,
    ): List<LinkablePage> {
        val parsed = parse(query)
        val recency = HashMap<PageId, Int>().apply { recentPageIds.forEachIndexed { index, pageId -> if (pageId !in this) put(pageId, index) } }
        val currentRoot = pages.firstOrNull { it.id == currentPageId }?.let { it.ancestorIds.firstOrNull() ?: it.id }
        fun recent(page: LinkablePage) = recency[page.id] ?: Int.MAX_VALUE
        fun otherTree(page: LinkablePage) = if (currentRoot != null && (page.ancestorIds.firstOrNull() ?: page.id) == currentRoot) 0 else 1

        if (parsed.hasNoTerms) {
            return pages.withIndex()
                .sortedWith(compareBy({ recent(it.value) }, { otherTree(it.value) }, { it.index }))
                .map { it.value }
        }
        val titleTerms = if (parsed.isPath) parsed.pathSegments.last() else parsed.terms
        val termTexts = titleTerms.map { it.text }
        return pages.withIndex()
            .mapNotNull { (index, page) ->
                val match = WordMatcher.matchTitle(page.title, page.path, parsed) ?: return@mapNotNull null
                Ranked(page, index, inAncestors = match.score >= 2, prefix = prefixKind(page.title, termTexts))
            }
            .sortedWith(
                compareBy<Ranked>(
                    { it.inAncestors },
                    { it.prefix },
                    { it.page.path.size },
                    { recent(it.page) },
                    { otherTree(it.page) },
                    { it.page.path.sumOf { title -> title.length + 1 } + it.page.title.length },
                    { it.index },
                ),
            )
            .map { it.page }
    }

    private class Ranked(val page: LinkablePage, val index: Int, val inAncestors: Boolean, val prefix: Int)

    /**
     * 0 the title starts with the whole query or with the first word found in it, 1 a word of the title starts with one
     * of [terms], 2 the terms are only inside words.
     */
    private fun prefixKind(title: String, terms: List<String>): Int {
        val inTitle = terms.filter { TextSearch.contains(title, it) }
        if (inTitle.isEmpty()) return 2
        if (title.startsWith(terms.joinToString(" "), ignoreCase = true) || title.startsWith(inTitle.first(), ignoreCase = true)) return 0
        val atWordStart = title.indices.any { i ->
            (i == 0 || !title[i - 1].isLetterOrDigit()) && inTitle.any { term -> title.regionMatches(i, term, 0, term.length, ignoreCase = true) }
        }
        return if (atWordStart) 1 else 2
    }
}
