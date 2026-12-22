package io.hiki.storage

import io.hiki.core.model.Block
import io.hiki.core.model.DeviceId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.operations.StateView

/**
 * Local storage of one client: the optimistic state (confirmed + pending operations), the outbox and the operation log
 * (docs/operations.md §5). The same interface on desktop, Android and web. Nothing writes rows directly: every change
 * goes through [writer] as an operation.
 */
interface HikiStore {
    /** False if the data only lives in memory (e.g. the browser denied persistent storage). */
    val isPersistent: Boolean

    /** A problem the user should know about (shown as a non-blocking warning), or null. */
    val warning: String?

    /** Stable random id of this client install, created on first use. */
    val deviceId: DeviceId

    /** The single serialized writer: local operations and rebases. */
    val writer: LocalOperationWriter

    /**
     * The current optimistic state for apply-style reads (undo planning, sidebar helpers). Each call is its own
     * read; flush ([awaitIdle]) first when the result must include queued writes.
     */
    val stateView: StateView

    /**
     * Every page including deleted ones; the sidebar derives the visible tree and the trash (§6.6). Types' hidden
     * description pages are left out (ui-types.md T1): they are never in the tree, the trash, the link picker or search.
     */
    suspend fun loadAllPages(): List<Page>

    /** The non-deleted blocks of a page, in display order. */
    suspend fun loadBlocks(pageId: PageId): List<Block>

    /**
     * Page search (hiki/docs/ui-search.md): pages in the tree whose title ([inTitles]) or text ([inContent]) contains
     * [query], ignoring case. A page whose title matches is not repeated among the content matches.
     */
    suspend fun searchPages(query: String, inTitles: Boolean, inContent: Boolean): PageSearchHits

    /**
     * Page search with words and filters (hiki/docs/ui-search-filters.md, "Store"): content matches and, on request,
     * every page passing the tag and type filters. Titles are matched by the caller ([PageSearchRequest]).
     */
    suspend fun searchPages(request: PageSearchRequest): PageSearchResult

    /** Operations written locally and not yet confirmed by the server. */
    suspend fun pendingOperationCount(): Int

    /** Waits until every queued write is committed (the store side of flush, §5.3). */
    suspend fun awaitIdle()

    /** Finishes the queued writes, then closes the database. */
    suspend fun close()
}
