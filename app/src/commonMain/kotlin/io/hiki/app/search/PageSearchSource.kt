package io.hiki.app.search

import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.data.toSidebar
import io.hiki.app.properties.WorkspaceTag
import io.hiki.app.properties.collectWorkspaceTags
import io.hiki.storage.HikiStore
import io.hiki.storage.PageSearchRequest
import io.hiki.storage.SqliteHikiStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The store's answer to a [PageSearchRequest] in app ids: [filteredPages] are the pages passing the filters (null
 * unless [PageSearchRequest.listFiltered]); [contentHits] the content matches, title hits included (the results drop
 * them under All).
 */
data class SearchHits(val filteredPages: Set<PageId>?, val contentHits: List<ContentHit>) {
    companion object {
        val None: SearchHits = SearchHits(null, emptyList())
    }
}

/**
 * Where search gets its matches from. Titles are matched in the app over the page tree
 * ([io.hiki.core.search.WordMatcher.matchTitle]); the source answers content and filters (hiki/docs/ui-search-filters.md,
 * "Store").
 */
fun interface PageSearchSource {
    suspend fun search(request: PageSearchRequest): SearchHits

    /** The saved views (D11) whose name matches [query], best first; none where the store has no saved views. */
    suspend fun searchSavedViews(query: String): List<SavedViewSearchEntry> = emptyList()

    /** The tags used on live pages, with their page counts: the `#` suggestions (hiki/docs/ui-search-filters.md). */
    suspend fun workspaceTags(): List<WorkspaceTag> = emptyList()
}

/**
 * The request for [contentTerms] (`SearchQuery.contentTerms`; empty: no content search) and the chips [filters]: tags by
 * name (the store ignores case), types by id. With chips it also lists the pages passing them.
 */
fun pageSearchRequest(contentTerms: List<String>, filters: List<SearchFilter>): PageSearchRequest = PageSearchRequest(
    contentTerms = contentTerms,
    tags = filters.filterIsInstance<SearchFilter.Tag>().map { it.name },
    typeIds = filters.filterIsInstance<SearchFilter.Type>().map { it.typeId },
    listFiltered = filters.isNotEmpty(),
)

/**
 * Searches the local store (local-first: no server round trip, works offline; docs/ui-search.md "Engine"). The work
 * runs off the UI thread where the platform has one.
 */
class StorePageSearchSource(private val store: HikiStore) : PageSearchSource {
    override suspend fun search(request: PageSearchRequest): SearchHits = withContext(Dispatchers.Default) {
        val result = store.searchPages(request)
        SearchHits(
            filteredPages = result.filteredPages?.mapTo(HashSet()) { it.toSidebar() },
            contentHits = result.contentMatches.map { ContentHit(it.pageId.toSidebar(), it.text, it.blockId) },
        )
    }

    // D11.6: `searchSavedViews` is in memory over the store's list (proposed 71), not part of the page search.
    override suspend fun searchSavedViews(query: String): List<SavedViewSearchEntry> = withContext(Dispatchers.Default) {
        val sqlite = store as? SqliteHikiStore ?: return@withContext emptyList()
        savedViewSearchEntries(sqlite.searchSavedViews(query, limit = MAX_SAVED_VIEW_MATCHES * 2))
    }

    override suspend fun workspaceTags(): List<WorkspaceTag> = withContext(Dispatchers.Default) {
        val sqlite = store as? SqliteHikiStore ?: return@withContext emptyList()
        collectWorkspaceTags(sqlite.loadAllPages(), sqlite.loadAllValues())
    }
}

/**
 * Titles only, from the page tree in memory: previews and sessions without a store. It knows no content, tags or
 * types, so it has no content hits and no page passes a chip (without chips every page in the tree is listed).
 */
class TreeTitleSearchSource(private val tree: () -> List<SidebarNode>) : PageSearchSource {
    override suspend fun search(request: PageSearchRequest): SearchHits {
        if (!request.listFiltered) return SearchHits.None
        if (request.tags.isNotEmpty() || request.typeIds.isNotEmpty()) return SearchHits(emptySet(), emptyList())
        val pageIds = HashSet<PageId>()
        fun visit(node: SidebarNode) {
            pageIds += node.id
            node.children.forEach(::visit)
        }
        tree().forEach(::visit)
        return SearchHits(pageIds, emptyList())
    }
}
