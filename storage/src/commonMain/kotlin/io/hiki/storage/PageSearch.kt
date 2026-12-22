package io.hiki.storage

import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.operations.OperationLimits
import io.hiki.core.properties.ReservedProperties
import io.hiki.core.properties.normalizeTag
import io.hiki.core.search.TextSearch
import io.hiki.core.search.WordMatcher
import io.hiki.core.sql.SqlExecutor
import io.hiki.core.sql.SqlValue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** A page whose text contains the query: [text] is the searchable text of its first matching block, in block order. */
data class ContentMatch(val pageId: PageId, val text: String, val blockId: io.hiki.core.model.BlockId? = null)

/**
 * The pages matching a search (hiki/docs/ui-search.md, "Engine"): only pages in the tree (not trashed, no trashed
 * ancestor), in no particular order (the app ranks them). A page in [titleMatches] is never repeated in
 * [contentMatches].
 */
data class PageSearchHits(val titleMatches: List<PageId>, val contentMatches: List<ContentMatch>) {
    companion object {
        val None: PageSearchHits = PageSearchHits(emptyList(), emptyList())
    }
}

/**
 * A page search with words and filters (hiki/docs/ui-search-filters.md, "Store"). Titles are matched by the app over
 * its page tree ([io.hiki.core.search.WordMatcher.matchTitle]); the store answers content and filters.
 *
 * @property contentTerms the terms to find in the pages' text (`SearchQuery.contentTerms`); empty: no content search.
 *   A page matches when every term occurs in its title or its text and at least one in its text, ignoring case.
 * @property tags the tags a page must all have, ignoring case (a leading `#` and surrounding spaces are ignored).
 * @property typeIds the types a page must all have.
 * @property listFiltered also return [PageSearchResult.filteredPages]: every page passing the filters (every visible
 *   page without filters), for title matching in the app and the "chips only" listing.
 */
data class PageSearchRequest(
    val contentTerms: List<String>,
    val tags: List<String> = emptyList(),
    val typeIds: List<TypeId> = emptyList(),
    val listFiltered: Boolean = false,
)

/**
 * The answer to a [PageSearchRequest], in no particular order (the app ranks; title hits are not left out of
 * [contentMatches], the app drops them). [filteredPages] is null unless [PageSearchRequest.listFiltered]. Only pages in
 * the tree (not trashed, no trashed ancestor) and passing every filter.
 */
data class PageSearchResult(val filteredPages: List<PageId>?, val contentMatches: List<ContentMatch>) {
    companion object {
        val None: PageSearchResult = PageSearchResult(null, emptyList())
    }
}

/**
 * Local-first page search on the client database: case-insensitive substring matching ([TextSearch]) of titles and of
 * the blocks' searchable text. SQL narrows the candidates with `LIKE` (a full scan of `pages` and `blocks`; measured
 * in `PageSearchTest` for 10k pages / 200k blocks), Kotlin confirms each one, so non-ASCII case folding and Markdown
 * markup behave the same on every platform.
 */
internal object PageSearch {
    /**
     * Pages whose first SQL candidate block turns out not to match (the query was only in markup or a link target, or
     * SQLite's ASCII-only case folding let it through) get one more query each for their other candidates; beyond this
     * many such pages the rest are left out, so a pathological query stays bounded. Only the one-query search
     * ([search] with a query string); a [PageSearchRequest] rechecks every candidate in one query.
     */
    const val MAX_RECHECKED_PAGES: Int = 50

    /**
     * `visible(id, depth)`: the pages in the tree, i.e. not in the trash, no trashed ancestor, and not a type's hidden
     * description page (ui-types.md T1; those are top-level and have no subpages, so excluding them at the roots
     * excludes them everywhere). Also used by the type editor's queries ([TypeEditorQueries]).
     */
    internal val VISIBLE_PAGES = """
        WITH RECURSIVE visible(id, depth) AS (
            SELECT id, 0 FROM pages WHERE parent_id IS NULL AND deleted = 0 AND description_of IS NULL
            UNION ALL
            SELECT pages.id, visible.depth + 1 FROM pages JOIN visible ON pages.parent_id = visible.id
            WHERE pages.deleted = 0 AND visible.depth < ${OperationLimits.MAX_TREE_DEPTH}
        )
    """.trimIndent()

    private val TITLE_CANDIDATES = """
        $VISIBLE_PAGES
        SELECT pages.id, pages.title FROM pages JOIN visible ON pages.id = visible.id
        WHERE pages.title LIKE ? ESCAPE '${TextSearch.LIKE_ESCAPE}'
    """.trimIndent()

    /** The first candidate block per visible page (SQLite takes the bare `text` from the row with the minimum). */
    private val FIRST_CONTENT_CANDIDATES = """
        $VISIBLE_PAGES
        SELECT blocks.page_id, blocks.text, MIN(blocks.position) FROM blocks JOIN visible ON blocks.page_id = visible.id
        WHERE blocks.deleted = 0 AND blocks.text LIKE ? ESCAPE '${TextSearch.LIKE_ESCAPE}'
        GROUP BY blocks.page_id
    """.trimIndent()

    private val CONTENT_CANDIDATES_OF_PAGE = """
        SELECT text FROM blocks WHERE page_id = ? AND deleted = 0 AND text LIKE ? ESCAPE '${TextSearch.LIKE_ESCAPE}'
        ORDER BY position, id
    """.trimIndent()

    suspend fun search(executor: SqlExecutor, rawQuery: String, inTitles: Boolean, inContent: Boolean): PageSearchHits {
        val query = TextSearch.normalizeQuery(rawQuery)
        if (query.isEmpty() || (!inTitles && !inContent)) return PageSearchHits.None
        val pattern = SqlValue.Text(TextSearch.likePattern(query))
        val titleMatches = if (inTitles) {
            executor.query(TITLE_CANDIDATES, listOf(pattern)) { row -> PageId(row.text(0)) to row.text(1) }
                .filter { (_, title) -> TextSearch.contains(title, query) }
                .map { (pageId, _) -> pageId }
        } else {
            emptyList()
        }
        if (!inContent) return PageSearchHits(titleMatches, emptyList())

        val excluded = titleMatches.toHashSet()
        val contentMatches = ArrayList<ContentMatch>()
        val recheck = ArrayList<PageId>()
        val firstCandidates = executor.query(FIRST_CONTENT_CANDIDATES, listOf(pattern)) { row -> PageId(row.text(0)) to row.text(1) }
        for ((pageId, rawText) in firstCandidates) {
            if (pageId in excluded) continue
            val searchable = TextSearch.searchableBlockText(rawText)
            if (TextSearch.contains(searchable, query)) contentMatches += ContentMatch(pageId, searchable) else recheck += pageId
        }
        for (pageId in recheck.take(MAX_RECHECKED_PAGES)) {
            val candidates = executor.query(CONTENT_CANDIDATES_OF_PAGE, listOf(SqlValue.Text(pageId.value), pattern)) { row -> row.text(0) }
            candidates.asSequence()
                .drop(1)
                .map(TextSearch::searchableBlockText)
                .firstOrNull { TextSearch.contains(it, query) }
                ?.let { contentMatches += ContentMatch(pageId, it) }
        }
        return PageSearchHits(titleMatches, contentMatches)
    }

    /** Tag elements' paths: `n:tags` + U+001F + `e:<element id>` ([io.hiki.core.model.ValuePath.storageKey]). */
    private val TAG_ELEMENT_PATTERN = SqlValue.Text(
        ReservedProperties.TAGS_PATH.storageKey + ValuePath.STORAGE_SEPARATOR + PathSegment.ELEMENT_PREFIX + "%",
    )

    private val TAG_SPELLINGS = """
        SELECT DISTINCT json_extract(value, '$.text') FROM property_values
        WHERE deleted = 0 AND path LIKE ? ESCAPE '${TextSearch.LIKE_ESCAPE}' AND json_extract(value, '$.kind') = 'text'
    """.trimIndent()

    /** A page with a live tag list holding one of the spellings (a JSON array, `json_each`). */
    private val HAS_TAG = """
        EXISTS (SELECT 1 FROM property_values AS tag_list WHERE tag_list.page_id = visible.id
            AND tag_list.path = '${ReservedProperties.TAGS_PATH.storageKey}' AND tag_list.deleted = 0
            AND json_extract(tag_list.value, '$.kind') = 'list')
        AND EXISTS (SELECT 1 FROM property_values AS tag WHERE tag.page_id = visible.id AND tag.deleted = 0
            AND tag.path LIKE ? ESCAPE '${TextSearch.LIKE_ESCAPE}'
            AND json_extract(tag.value, '$.text') IN (SELECT value FROM json_each(?)))
    """.trimIndent()

    private val HAS_TYPE = """
        EXISTS (SELECT 1 FROM type_memberships AS membership JOIN types ON types.id = membership.type_id
            WHERE membership.page_id = visible.id AND membership.type_id = ? AND membership.deleted = 0 AND types.deleted = 0)
    """.trimIndent()

    /** SQL conditions on `visible.id` and their parameters, in order. */
    private class Filters(val conditions: List<String>, val parameters: List<SqlValue>) {
        fun where(): String = conditions.joinToString("") { " AND $it" }
    }

    /** The request's filters; null when one can match no page at all (a tag no page has). */
    private suspend fun filters(executor: SqlExecutor, request: PageSearchRequest): Filters? {
        val conditions = ArrayList<String>()
        val parameters = ArrayList<SqlValue>()
        val wantedTags = request.tags.map(::normalizeTag).filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
        if (wantedTags.isNotEmpty()) {
            // SQLite folds ASCII only: find the stored spellings in Kotlin (Unicode case folding), then match them exactly.
            val spellings = executor.query(TAG_SPELLINGS, listOf(TAG_ELEMENT_PATTERN)) { row -> row.textOrNull(0) }.filterNotNull()
            for (tag in wantedTags) {
                val matching = spellings.filter { normalizeTag(it).equals(tag, ignoreCase = true) }
                if (matching.isEmpty()) return null
                conditions += HAS_TAG
                parameters += TAG_ELEMENT_PATTERN
                parameters += SqlValue.Text(JsonArray(matching.map(::JsonPrimitive)).toString())
            }
        }
        for (typeId in request.typeIds.distinct()) {
            conditions += HAS_TYPE
            parameters += SqlValue.Text(typeId.value)
        }
        return Filters(conditions, parameters)
    }

    /** [PageSearchRequest] (ui-search-filters.md, "Store"): filters as `EXISTS`, every content term as a `LIKE`. */
    suspend fun search(executor: SqlExecutor, request: PageSearchRequest): PageSearchResult {
        val terms = request.contentTerms.map(TextSearch::normalizeQuery).filter { it.isNotEmpty() }.distinctBy { it.lowercase() }
        if (terms.isEmpty() && !request.listFiltered) return PageSearchResult.None
        val filters = filters(executor, request)
            ?: return PageSearchResult(if (request.listFiltered) emptyList() else null, emptyList())
        val filteredPages = if (request.listFiltered) {
            executor.query("$VISIBLE_PAGES\nSELECT visible.id FROM visible WHERE 1 = 1${filters.where()}", filters.parameters) { row ->
                PageId(row.text(0))
            }
        } else {
            null
        }
        if (terms.isEmpty()) return PageSearchResult(filteredPages, emptyList())
        return PageSearchResult(filteredPages, contentMatches(executor, terms, filters))
    }

    /**
     * Pages where every term is in some block or the title, at least one in a block (SQL, per term a `LIKE`), each
     * confirmed in Kotlin on the display text ([WordMatcher.matchesContent]); the snippet is the first block holding a
     * term. A page whose first candidate block does not confirm it (its words spread over several blocks, a word only
     * in markup, or SQLite's ASCII-only case folding) is rechecked over all its candidate blocks: one more query for
     * every such page together, ordered by page and position, so none is left out.
     */
    private suspend fun contentMatches(executor: SqlExecutor, terms: List<String>, filters: Filters): List<ContentMatch> {
        val patterns = terms.map { SqlValue.Text(TextSearch.likePattern(it)) }
        val anyTerm = terms.joinToString(" OR ", "(", ")") { "blocks.text LIKE ? ESCAPE '${TextSearch.LIKE_ESCAPE}'" }
        val everyTerm = terms.joinToString(" AND ") {
            "(MAX(blocks.text LIKE ? ESCAPE '${TextSearch.LIKE_ESCAPE}') = 1 OR pages.title LIKE ? ESCAPE '${TextSearch.LIKE_ESCAPE}')"
        }
        // SQLite takes the bare `text` from the row with the minimum position.
        val candidatesSql = """
            $VISIBLE_PAGES
            SELECT blocks.page_id, pages.title, blocks.text, MIN(blocks.position), blocks.id
            FROM blocks JOIN visible ON blocks.page_id = visible.id JOIN pages ON pages.id = blocks.page_id
            WHERE blocks.deleted = 0 AND $anyTerm${filters.where()}
            GROUP BY blocks.page_id
            HAVING $everyTerm
        """.trimIndent()
        val parameters = patterns + filters.parameters + patterns.flatMap { listOf(it, it) }
        // The block id: a hit on a canvas opens the canvas zoomed to that block's item (docs/canvas.md §4.4).
        val candidates = executor.query(candidatesSql, parameters) { row ->
            listOf(row.text(0), row.text(1), row.text(2), row.text(4))
        }

        val matches = ArrayList<ContentMatch>()
        val titlesToRecheck = LinkedHashMap<PageId, String>()
        for ((pageIdText, title, rawText, blockIdText) in candidates) {
            val pageId = PageId(pageIdText)
            val searchable = TextSearch.searchableBlockText(rawText)
            if (WordMatcher.matchesContent(title, listOf(searchable), terms)) {
                matches += ContentMatch(pageId, searchable, io.hiki.core.model.BlockId(blockIdText))
            } else {
                titlesToRecheck[pageId] = title
            }
        }
        if (titlesToRecheck.isEmpty()) return matches
        val candidateBlocks = "SELECT page_id, text, id FROM blocks WHERE page_id IN (SELECT value FROM json_each(?)) AND deleted = 0 AND " +
            terms.joinToString(" OR ", "(", ")") { "text LIKE ? ESCAPE '${TextSearch.LIKE_ESCAPE}'" } + " ORDER BY page_id, position, id"
        val pageIdList = SqlValue.Text(JsonArray(titlesToRecheck.keys.map { JsonPrimitive(it.value) }).toString())
        val textsByPage = LinkedHashMap<PageId, MutableList<Pair<String, String>>>()
        executor.query(candidateBlocks, listOf(pageIdList) + patterns) { row -> Triple(PageId(row.text(0)), row.text(1), row.text(2)) }
            .forEach { (pageId, rawText, blockIdText) -> textsByPage.getOrPut(pageId) { ArrayList() } += TextSearch.searchableBlockText(rawText) to blockIdText }
        for ((pageId, texts) in textsByPage) {
            if (!WordMatcher.matchesContent(titlesToRecheck.getValue(pageId), texts.map { it.first }, terms)) continue
            texts.firstOrNull { (text, _) -> terms.any { TextSearch.contains(text, it) } }
                ?.let { (text, blockIdText) -> matches += ContentMatch(pageId, text, io.hiki.core.model.BlockId(blockIdText)) }
        }
        return matches
    }
}
