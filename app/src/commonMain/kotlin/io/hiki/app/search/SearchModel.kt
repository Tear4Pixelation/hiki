package io.hiki.app.search

import io.hiki.app.data.toSidebar
import io.hiki.app.editor.PageTitleText
import io.hiki.app.properties.WorkspaceTag
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.types.MAX_STRONG_TYPE_MATCHES
import io.hiki.app.types.isStrongTypeMatch
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.SavedViewSummary
import io.hiki.core.databases.ViewKind
import io.hiki.core.model.TypeId
import io.hiki.core.markdown.TextRange
import io.hiki.core.search.ActiveToken
import io.hiki.core.search.FilterKind
import io.hiki.core.search.QueryGrammar
import io.hiki.core.search.SearchQueries
import io.hiki.core.search.SearchQuery
import io.hiki.core.search.TextSearch
import io.hiki.core.search.WordMatcher

// The pure logic of global page search (hiki/docs/ui-search.md): scope chips, snippets, highlights, the
// headline's ellipsis priority, ranking, the list of rows and the no-hits wording.

/**
 * The scope chips. [All] means titles and content (and types on a strong match); [Types] lists types only
 * (hiki/docs/ui-types.md "Search").
 */
enum class SearchScope(val label: String, val includesTitles: Boolean, val includesContent: Boolean) {
    All("All", includesTitles = true, includesContent = true),
    Title("Title", includesTitles = true, includesContent = false),
    Content("Content", includesTitles = false, includesContent = true),
    Types("Types", includesTitles = false, includesContent = false),
    ;

    /** Whether page rows can appear in this scope. */
    val includesPages: Boolean get() = includesTitles || includesContent

    companion object {
        /**
         * The scope after a click on [clicked] (spec "Scope", All = Title + Content): from All, Title or Content
         * narrows to that one; clicking the selected Title or Content again, or the other one, goes back to All (both
         * together are All); All always selects All. Types (proposed): selects Types, and again goes back to All;
         * from Types, Title or Content selects that one.
         */
        fun toggled(current: SearchScope, clicked: SearchScope): SearchScope = when {
            clicked == All -> All
            clicked == Types -> if (current == Types) All else Types
            current == Types -> clicked
            current != All -> All
            else -> clicked
        }

        /** `Tab` cycles All → Title → Content → Types → All, `Shift+Tab` ([forward] false) the other way. */
        fun cycled(current: SearchScope, forward: Boolean): SearchScope {
            val count = entries.size
            return entries[(current.ordinal + (if (forward) 1 else -1) + count) % count]
        }

        /** A persisted name back to a scope; anything unknown is [All]. */
        fun fromName(name: String?): SearchScope = entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: All
    }
}

/** One line of page text around a match, with the ranges to highlight. */
data class SearchSnippet(val text: String, val highlights: List<TextRange>)

object SearchText {
    /** Characters of context kept before the match in a snippet (spec "Rows", second line). */
    const val SNIPPET_CONTEXT_BEFORE: Int = 40

    /** The ellipsis in front of a snippet that does not start at the beginning of the text. */
    const val ELLIPSIS: String = "…"

    /** The separator between the parent pages of a row's path. */
    const val PATH_SEPARATOR: String = " / "

    /** How many recently opened pages an empty query lists (besides those under "Most visited"). */
    const val RECENT_COUNT: Int = 5

    /** How many pages "Most visited" lists at most (proposed — for user review). */
    const val MOST_VISITED_COUNT: Int = 3

    /** Visits a page needs before it can be listed under "Most visited" (proposed — for user review). */
    const val MOST_VISITED_MIN_VISITS: Int = 2

    /**
     * The second line of a content match: [text] from [SNIPPET_CONTEXT_BEFORE] characters before the first match,
     * with [ELLIPSIS] in front when that is not the start of the text. Line breaks (code blocks) become spaces, so it
     * stays one line; the end is ellipsized by the layout. Null if [query] does not occur in [text].
     */
    fun snippet(text: String, query: String): SearchSnippet? {
        val match = TextSearch.firstMatch(text, query)
        if (match < 0) return null
        var start = (match - SNIPPET_CONTEXT_BEFORE).coerceAtLeast(0)
        // Never start in the middle of a surrogate pair.
        if (start > 0 && text[start].isLowSurrogate()) start--
        val prefix = if (start > 0) ELLIPSIS else ""
        val body = text.substring(start).replace('\n', ' ').replace('\r', ' ')
        val shown = prefix + body
        return SearchSnippet(shown, TextSearch.matchRanges(body, query).map { TextRange(it.start + prefix.length, it.end + prefix.length) })
    }

    /**
     * The second line for a parsed [query] (hiki/docs/ui-search-filters.md "Words and paths"): like [snippet], starting
     * at the first term found, with every term highlighted ([WordMatcher.highlightRanges]). Null if none occurs in
     * [text].
     */
    fun snippet(text: String, query: SearchQuery): SearchSnippet? {
        val match = query.terms.map { TextSearch.firstMatch(text, it.text) }.filter { it >= 0 }.minOrNull() ?: return null
        var start = (match - SNIPPET_CONTEXT_BEFORE).coerceAtLeast(0)
        if (start > 0 && text[start].isLowSurrogate()) start--
        val prefix = if (start > 0) ELLIPSIS else ""
        val body = text.substring(start).replace('\n', ' ').replace('\r', ' ')
        val ranges = WordMatcher.highlightRanges(body, query).map { TextRange(it.start + prefix.length, it.end + prefix.length) }
        return SearchSnippet(prefix + body, ranges)
    }

    /** The ranges of a title to highlight; none without a query. */
    fun titleHighlights(title: String, query: String): List<TextRange> = TextSearch.matchRanges(title, query)

    /** The line under the results when nothing matches: `No pages match “query”.`, narrowed scopes say where. */
    fun noHits(query: String, scope: SearchScope, filters: String? = null): String {
        val withFilters = filters?.let { " with $it" }.orEmpty()
        return when (scope) {
            SearchScope.All -> "No pages match “$query”$withFilters."
            SearchScope.Title -> "No pages match “$query” in titles$withFilters."
            SearchScope.Content -> "No pages match “$query” in contents$withFilters."
            SearchScope.Types -> "No types match “$query”."
        }
    }

    /** Chips and no text, and no page has them: `No pages have #hiki, Book.` */
    fun noPagesWith(filters: String): String = "No pages have $filters."

    /** No tag or type matches the typed token: `No tags match “phy”.` */
    fun noSuggestions(kind: FilterKind, query: String): String =
        if (kind == FilterKind.Tag) "No tags match “$query”." else "No types match “$query”."

    /** A suggestion's second slot: `Tag · 8 pages`, `Type · 1 page`. */
    fun suggestionDetail(kind: FilterKind, pageCount: Int): String =
        (if (kind == FilterKind.Tag) "Tag" else "Type") + " · $pageCount " + (if (pageCount == 1) "page" else "pages")

    /** The chips as words (`#hiki, Book`): tags with `#`, types by name. */
    fun describeFilters(filters: List<SearchFilter>, types: List<TypeSearchEntry>): String =
        filters.joinToString(", ") { filter -> filterLabel(filter, types).let { if (filter is SearchFilter.Tag) "#$it" else it } }

    /** A chip's label: the tag, or the type's current name (a renamed type keeps its chip). */
    fun filterLabel(filter: SearchFilter, types: List<TypeSearchEntry>): String = when (filter) {
        is SearchFilter.Tag -> filter.name
        is SearchFilter.Type -> types.firstOrNull { it.typeId == filter.typeId }?.name ?: "Type"
    }

    /** The Types scope with an empty query and no types at all (proposed — for user review). */
    const val NO_TYPES: String = "No types yet."

    /** Shown under "Recent" when no other page has been opened on this device yet (proposed — for user review). */
    const val NO_RECENT_PAGES: String = "Pages you open appear here."
}

/** The widths the headline gives its title and its path (with the dot in front), in pixels. */
data class HeadlineWidths(val title: Int, val path: Int)

/**
 * Splits [available] between the title and the path (spec "Rows", first line): both at their natural widths when they
 * fit; otherwise the path is shortened first, down to [minimumPath] (or its natural width if smaller), and only then
 * the title. Without a path the title takes everything.
 */
fun headlineWidths(available: Int, titleWidth: Int, pathWidth: Int, minimumPath: Int): HeadlineWidths {
    val room = available.coerceAtLeast(0)
    if (pathWidth <= 0) return HeadlineWidths(titleWidth.coerceAtMost(room), 0)
    if (titleWidth + pathWidth <= room) return HeadlineWidths(titleWidth, pathWidth)
    val keptPath = maxOf(minOf(pathWidth, minimumPath), room - titleWidth).coerceAtMost(room)
    return HeadlineWidths((room - keptPath).coerceIn(0, titleWidth), keptPath)
}

/** The next selected row after moving by [delta] among [count] rows, wrapping around; 0 when there are none. */
fun wrappedSelection(current: Int, delta: Int, count: Int): Int =
    if (count <= 0) 0 else ((current + delta) % count + count) % count

/** What search needs to know about every page in the tree: order, titles, parents and icons. */
class SearchTreeIndex(tree: List<SidebarNode>) {
    class Entry(val node: SidebarNode, val treeOrder: Int, val path: List<String>)

    private val entries = HashMap<PageId, Entry>()

    init {
        var order = 0
        fun visit(node: SidebarNode, path: List<String>) {
            entries[node.id] = Entry(node, order++, path)
            val childPath = path + node.title
            node.children.forEach { visit(it, childPath) }
        }
        tree.forEach { visit(it, emptyList()) }
    }

    operator fun get(pageId: PageId): Entry? = entries[pageId]

    operator fun contains(pageId: PageId): Boolean = pageId in entries

    /** All pages in tree order (depth first, as the sidebar lists them). */
    val pagesInTreeOrder: List<Entry> get() = entries.values.sortedBy { it.treeOrder }
}

/** The rows of the results surface, top to bottom. */
sealed interface SearchListItem {
    /** A stable key for the lazy list (rows keep their state when the list changes around them). */
    val key: String

    /** "Recent", "Titles n", "In content n" ([count] null for Recent). */
    data class Header(val label: String, val count: Int?) : SearchListItem {
        override val key: String get() = "header:$label"
    }

    /** A page; [snippet] only for content matches. */
    data class Page(
        val pageId: PageId,
        val title: String,
        val titleHighlights: List<TextRange>,
        /** The parent pages, e.g. `Projects / Hiki`; empty for top-level pages. */
        val path: String,
        val iconKey: String?,
        val snippet: SearchSnippet?,
        /** "title", "content", "visited" or "recent": the same page may appear once per section. */
        val section: String,
        /** The query's words in [path] (a parent that matched shows why the page is listed). */
        val pathHighlights: List<TextRange> = emptyList(),
        /** A content hit's block (the snippet's): a canvas opens zoomed to its item (docs/canvas.md §4.4). */
        val blockId: io.hiki.core.model.BlockId? = null,
    ) : SearchListItem {
        override val key: String get() = "$section:${pageId.value}"
    }

    data class Message(val text: String) : SearchListItem {
        override val key: String get() = "message"
    }

    /** A type (hiki/docs/ui-types.md "Search"): its icon, its name and "Type · 6 properties · 6 pages". */
    data class Type(val entry: TypeSearchEntry, val nameHighlights: List<TextRange>) : SearchListItem {
        override val key: String get() = "type:${entry.typeId.value}"
    }

    /** A saved view (D11, proposed): its name and "Saved view · on N pages"; opens the first page using it. */
    data class SavedView(val entry: SavedViewSearchEntry, val nameHighlights: List<TextRange>) : SearchListItem {
        override val key: String get() = "saved-view:${entry.savedViewId.value}"
    }

    /** "Create page “query”" (VISION.md §3, 2026-11-15): the last row of the pages results; creates a top-level page. */
    data class CreatePage(val title: String, val filterLine: String? = null) : SearchListItem {
        override val key: String get() = "create-page"
    }

    /** A tag or type for the typed filter token (autocomplete A): icon, name, "Tag · 8 pages"; choosing it makes a chip. */
    data class Suggestion(val suggestion: FilterSuggestion, val nameHighlights: List<TextRange>) : SearchListItem {
        override val key: String get() = "suggestion:${suggestion.kind}:${suggestion.name}"
    }
}

/** A filter chip in the bar (hiki/docs/ui-search-filters.md): app state, not text, so renaming a type keeps it. */
sealed interface SearchFilter {
    data class Tag(val name: String) : SearchFilter

    data class Type(val typeId: TypeId) : SearchFilter
}

/** A tag or type offered for the typed token; [typeId] and [icon] for types only. */
data class FilterSuggestion(val kind: FilterKind, val name: String, val pageCount: Int, val typeId: TypeId? = null, val icon: String? = null) {
    val filter: SearchFilter get() = if (kind == FilterKind.Tag) SearchFilter.Tag(name) else SearchFilter.Type(typeId!!)
}

/** At most this many suggestions (spec "Autocomplete"). */
const val MAX_FILTER_SUGGESTIONS: Int = 8

/**
 * The suggestions for [token] (spec "Autocomplete"): names containing the token's query, those already chipped left
 * out; exact name first, then names starting with it, then the others; within each by page count, then by name; at
 * most [MAX_FILTER_SUGGESTIONS].
 */
fun filterSuggestions(token: ActiveToken, tags: List<WorkspaceTag>, types: List<TypeSearchEntry>, filters: List<SearchFilter>): List<FilterSuggestion> {
    val query = token.query.lowercase()
    val pool = if (token.kind == FilterKind.Tag) {
        val chipped = filters.filterIsInstance<SearchFilter.Tag>().mapTo(HashSet()) { it.name.lowercase() }
        tags.filter { it.name.lowercase() !in chipped }.map { FilterSuggestion(FilterKind.Tag, it.name, it.pageCount) }
    } else {
        val chipped = filters.filterIsInstance<SearchFilter.Type>().mapTo(HashSet()) { it.typeId }
        types.filter { it.typeId !in chipped }.map { FilterSuggestion(FilterKind.Type, it.name, it.pageCount, it.typeId, it.icon) }
    }
    fun rank(suggestion: FilterSuggestion): Int {
        val name = suggestion.name.lowercase()
        return if (name == query) 0 else if (name.startsWith(query)) 1 else 2
    }
    return pool.filter { it.name.lowercase().contains(query) }
        .sortedWith(compareBy<FilterSuggestion> { rank(it) }.thenByDescending { it.pageCount }.thenBy { it.name.lowercase() })
        .take(MAX_FILTER_SUGGESTIONS)
}

/** The results while a filter token is typed: a "Tags" / "Types" header and the suggestions, or the no-match line. */
fun buildSuggestionList(token: ActiveToken, suggestions: List<FilterSuggestion>): List<SearchListItem> {
    if (suggestions.isEmpty()) return listOf(SearchListItem.Message(SearchText.noSuggestions(token.kind, token.query)))
    val header = SearchListItem.Header(if (token.kind == FilterKind.Tag) "Tags" else "Types", suggestions.size)
    return listOf(header) + suggestions.map { SearchListItem.Suggestion(it, TextSearch.matchRanges(it.name, token.query)) }
}

/** A type as search lists it. */
data class TypeSearchEntry(val typeId: TypeId, val name: String, val icon: String?, val detail: String, val pageCount: Int = 0)

/**
 * A saved view as search lists it (D11.6 `searchSavedViews`): [pageId] is the first page using it (by title) that
 * opens as a page, which choosing the row opens.
 */
data class SavedViewSearchEntry(val savedViewId: SavedViewId, val name: String, val isBoard: Boolean, val detail: String, val pageId: PageId)

/** At most this many saved views in All (proposed, like the types' strong matches). */
const val MAX_SAVED_VIEW_MATCHES: Int = 3

/**
 * [summaries] (from `searchSavedViews`, best first) as search entries: those used on at least one page that opens
 * (proposed: a saved view on no page has nowhere to go), at most [MAX_SAVED_VIEW_MATCHES].
 */
fun savedViewSearchEntries(summaries: List<SavedViewSummary>): List<SavedViewSearchEntry> = summaries.mapNotNull { summary ->
    val page = summary.pages.firstOrNull { it.descriptionOf == null } ?: return@mapNotNull null
    val pages = if (summary.pageCount == 1) "1 page" else "${summary.pageCount} pages"
    SavedViewSearchEntry(summary.id, summary.name, summary.kind == ViewKind.Board, "Saved view · on $pages", page.pageId.toSidebar())
}.take(MAX_SAVED_VIEW_MATCHES)

/** The rows that can be selected and opened: pages, types, saved views and "Create page". */
val SearchListItem.isSelectable: Boolean
    get() = this is SearchListItem.Page || this is SearchListItem.Type || this is SearchListItem.SavedView || this is SearchListItem.CreatePage ||
        this is SearchListItem.Suggestion

/** A content match in app terms: the page and the searchable text of its first matching block. */
data class ContentHit(val pageId: PageId, val text: String, val blockId: io.hiki.core.model.BlockId? = null)

object SearchRanking {
    /**
     * Title hits for a raw [query]: parsed ([SearchQueries.parse]) and ranked like the [SearchQuery] overload. Pages
     * no longer in the tree are dropped.
     */
    fun rankTitleHits(pageIds: Collection<PageId>, index: SearchTreeIndex, query: String): List<PageId> =
        rankTitleHits(pageIds, index, SearchQueries.parse(query, QueryGrammar.Search))

    /**
     * hiki/docs/ui-search-filters.md "Ranking": titles holding every word first, then titles starting with the first
     * word, then the rest ([io.hiki.core.search.LabelMatch.score]); within each group in tree order.
     */
    fun rankTitleHits(pageIds: Collection<PageId>, index: SearchTreeIndex, query: SearchQuery): List<PageId> =
        pageIds.mapNotNull { pageId -> index[pageId]?.let { pageId to it } }
            .sortedWith(
                compareBy<Pair<PageId, SearchTreeIndex.Entry>> { (_, entry) ->
                    WordMatcher.matchTitle(entry.node.title, entry.path, query)?.score ?: TITLE_SCORE_UNMATCHED
                }.thenBy { (_, entry) -> entry.treeOrder },
            )
            .map { (pageId, _) -> pageId }

    /** A title hit the matcher doesn't confirm (a source's own) goes last. */
    private const val TITLE_SCORE_UNMATCHED: Int = 4

    /**
     * The title hits for [query] over the tree (titles are matched in the app, parents top first), among [candidates]
     * (the store's filtered pages) when filtered; in tree order.
     */
    fun titleHits(query: SearchQuery, index: SearchTreeIndex, candidates: Set<PageId>?): List<PageId> =
        index.pagesInTreeOrder
            .filter { entry -> candidates == null || entry.node.id in candidates }
            .filter { entry -> WordMatcher.matchTitle(entry.node.title, entry.path, query) != null }
            .map { it.node.id }

    /**
     * "Most visited" (proposed — for user review): pages with at least [SearchText.MOST_VISITED_MIN_VISITS] visits,
     * most visits first; equal counts by [recentPageIds] (more recent first), then tree order. At most
     * [SearchText.MOST_VISITED_COUNT]; pages no longer in the tree (trashed, deleted) are dropped.
     */
    fun mostVisited(visitCounts: Map<PageId, Int>, recentPageIds: List<PageId>, index: SearchTreeIndex): List<PageId> {
        val recency = recentPageIds.withIndex().associate { (position, pageId) -> pageId to position }
        return visitCounts.entries
            .filter { (pageId, count) -> count >= SearchText.MOST_VISITED_MIN_VISITS && pageId in index }
            .sortedWith(
                compareByDescending<Map.Entry<PageId, Int>> { it.value }
                    .thenBy { recency[it.key] ?: Int.MAX_VALUE }
                    .thenBy { index[it.key]!!.treeOrder },
            )
            .take(SearchText.MOST_VISITED_COUNT)
            .map { it.key }
    }

    /** Content hits in tree order (proposed — for user review). Pages no longer in the tree are dropped. */
    fun rankContentHits(hits: Collection<ContentHit>, index: SearchTreeIndex): List<ContentHit> =
        hits.filter { it.pageId in index }.sortedBy { index[it.pageId]!!.treeOrder }
}

/**
 * The rows for [rawQuery] in [scope] (spec "Content"): an empty query lists "Most visited" n
 * ([SearchRanking.mostVisited] of [visitCounts], left out when empty) and then "Recent" ([recentPageIds], most recent
 * first, the first [SearchText.RECENT_COUNT] still in the tree and not under Most visited); All with a query has "Titles n" and "In content n"
 * sections (an empty section is left out); the narrowed scopes have no headers; nothing found gives the no-hits line.
 */
fun buildSearchList(
    rawQuery: String,
    scope: SearchScope,
    titleHits: Collection<PageId>,
    contentHits: Collection<ContentHit>,
    index: SearchTreeIndex,
    recentPageIds: List<PageId>,
    visitCounts: Map<PageId, Int> = emptyMap(),
    /** Every live type (hiki/docs/ui-types.md "Search"): the Types scope lists those whose name contains the query, All only strong matches. */
    types: List<TypeSearchEntry> = emptyList(),
    /**
     * Whether a query in a pages scope ends the pages results with "Create page “query”" ([createPageTitle]), also
     * after the no-hits line. Never in Types (proposed: Types lists types, a page there would surprise).
     */
    offerCreatePage: Boolean = false,
    /** All with a query: the saved views whose name matches ([savedViewSearchEntries]), listed under the types. */
    savedViews: List<SavedViewSearchEntry> = emptyList(),
    /**
     * The chips (hiki/docs/ui-search-filters.md "Results with filters"): with them and no text, "Pages n" lists every
     * page in [filteredPageIds] in tree order; with text, only those pages can be hits. The Types scope ignores them.
     */
    filters: List<SearchFilter> = emptyList(),
    /** The pages having every chip; null without chips. */
    filteredPageIds: Set<PageId>? = null,
): List<SearchListItem> {
    val query = TextSearch.normalizeQuery(rawQuery)
    val parsedQuery = SearchQueries.parse(query, QueryGrammar.Search)
    if (scope == SearchScope.Types) {
        // A narrowed scope: no header. An empty query lists every type.
        val matches = types.filter { query.isEmpty() || it.name.contains(query, ignoreCase = true) }.sortedBy { it.name.lowercase() }
        if (matches.isEmpty()) return listOf(SearchListItem.Message(if (query.isEmpty()) SearchText.NO_TYPES else SearchText.noHits(query, scope)))
        return matches.map { SearchListItem.Type(it, TextSearch.matchRanges(it.name, query)) }
    }
    val candidates = filteredPageIds.takeIf { filters.isNotEmpty() }
    val filterText = if (filters.isEmpty()) null else SearchText.describeFilters(filters, types)
    if (query.isEmpty() && filterText != null) {
        // Chips and no text: every matching page, in tree order (spec open question 8).
        val pages = index.pagesInTreeOrder.filter { candidates.orEmpty().contains(it.node.id) }
        if (pages.isEmpty()) return listOf(SearchListItem.Message(SearchText.noPagesWith(filterText)))
        return listOf(SearchListItem.Header("Pages", pages.size)) +
            pages.map { pageRow(it.node.id, index, parsedQuery, snippet = null, section = "filtered") }
    }
    if (query.isEmpty()) {
        val mostVisited = SearchRanking.mostVisited(visitCounts, recentPageIds, index)
        val mostVisitedSet = mostVisited.toHashSet()
        val recent = recentPageIds.distinct().filter { it in index && it !in mostVisitedSet }.take(SearchText.RECENT_COUNT)
        val recentHeader = SearchListItem.Header("Recent", count = null)
        if (mostVisited.isEmpty() && recent.isEmpty()) return listOf(recentHeader, SearchListItem.Message(SearchText.NO_RECENT_PAGES))
        return buildList {
            if (mostVisited.isNotEmpty()) {
                add(SearchListItem.Header("Most visited", mostVisited.size))
                mostVisited.forEach { add(pageRow(it, index, parsedQuery, snippet = null, section = "visited")) }
            }
            if (recent.isNotEmpty()) {
                add(recentHeader)
                recent.forEach { add(pageRow(it, index, parsedQuery, snippet = null, section = "recent")) }
            }
        }
    }
    val titleRows = if (scope.includesTitles) {
        SearchRanking.rankTitleHits(titleHits.filter { candidates == null || it in candidates }, index, parsedQuery)
            .map { pageRow(it, index, parsedQuery, snippet = null, section = "title") }
    } else {
        emptyList()
    }
    val titlePageIds = titleRows.map { it.pageId }.toHashSet()
    val contentRows = if (scope.includesContent) {
        SearchRanking.rankContentHits(contentHits.filter { candidates == null || it.pageId in candidates }, index)
            .filter { scope != SearchScope.All || it.pageId !in titlePageIds }
            .map { hit -> pageRow(hit.pageId, index, parsedQuery, SearchText.snippet(hit.text, parsedQuery), section = "content").copy(blockId = hit.blockId) }
    } else {
        emptyList()
    }
    // All: types below the pages, only on a strong match (types are rarely searched and must not get in the way).
    val typeRows = if (scope == SearchScope.All) {
        strongTypeMatches(types, query).map { SearchListItem.Type(it, TextSearch.matchRanges(it.name, query)) }
    } else {
        emptyList()
    }
    val savedViewRows = if (scope == SearchScope.All) {
        savedViews.map { SearchListItem.SavedView(it, TextSearch.matchRanges(it.name, query)) }
    } else {
        emptyList()
    }
    val createRow = createPageTitle(rawQuery)?.takeIf { offerCreatePage }?.let { SearchListItem.CreatePage(it, filterText?.let { filtered -> "with $filtered" }) }
    val noPageHits = titleRows.isEmpty() && contentRows.isEmpty()
    if (noPageHits && typeRows.isEmpty() && savedViewRows.isEmpty()) return listOfNotNull(SearchListItem.Message(SearchText.noHits(query, scope, filterText)), createRow)
    if (scope != SearchScope.All) return titleRows + contentRows + listOfNotNull(createRow)
    return buildList {
        if (titleRows.isNotEmpty()) {
            add(SearchListItem.Header("Titles", titleRows.size))
            addAll(titleRows)
        }
        if (contentRows.isNotEmpty()) {
            add(SearchListItem.Header("In content", contentRows.size))
            addAll(contentRows)
        }
        // The pages results end with "Create page"; types (All's strong matches) stay below them.
        if (noPageHits && createRow != null) add(SearchListItem.Message(SearchText.noHits(query, scope, filterText)))
        if (createRow != null) add(createRow)
        if (typeRows.isNotEmpty()) {
            add(SearchListItem.Header("Types", typeRows.size))
            addAll(typeRows)
        }
        if (savedViewRows.isNotEmpty()) {
            add(SearchListItem.Header("Saved views", savedViewRows.size))
            addAll(savedViewRows)
        }
    }
}

/**
 * The title "Create page" gives a page for [rawQuery]: the query trimmed, cut to the title limit; null for a blank
 * query.
 */
fun createPageTitle(rawQuery: String): String? = rawQuery.trim().take(PageTitleText.MAX_LENGTH).trim().ifEmpty { null }

/** The All scope's types (hiki/docs/ui-types.md): the name equals the query, or starts with it and the query has 3+ characters; at most 3. */
fun strongTypeMatches(types: List<TypeSearchEntry>, query: String): List<TypeSearchEntry> =
    types.filter { isStrongTypeMatch(it.name, query) }.sortedBy { it.name.lowercase() }.take(MAX_STRONG_TYPE_MATCHES)

/** A page's row; every term of [parsedQuery] is highlighted in the title and the path (spec "Highlights"). */
private fun pageRow(pageId: PageId, index: SearchTreeIndex, parsedQuery: SearchQuery, snippet: SearchSnippet?, section: String): SearchListItem.Page {
    val entry = index[pageId]!!
    val title = entry.node.title.ifBlank { "Untitled" }
    val path = entry.path.joinToString(SearchText.PATH_SEPARATOR)
    return SearchListItem.Page(
        pageId = pageId,
        title = title,
        titleHighlights = WordMatcher.highlightRanges(title, parsedQuery),
        path = path,
        iconKey = entry.node.iconKey,
        snippet = snippet,
        section = section,
        pathHighlights = WordMatcher.highlightRanges(path, parsedQuery),
    )
}
