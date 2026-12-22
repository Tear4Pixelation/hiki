package io.hiki.app.editor.find

import androidx.compose.runtime.mutableStateMapOf
import io.hiki.core.find.FindUnitKey
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId

/**
 * Ctrl+K's "In content" hits open their page with the find bar seeded (docs/ui-find-replace.md §7, Q9): the search
 * leaves a request here, the page's editor takes it once it is shown (at once when the page is already open).
 */
object FindSeedRequests {
    class Request(val query: String, val blockId: BlockId?)

    private val pending = mutableStateMapOf<PageId, Request>()

    fun request(pageId: PageId, query: String, blockId: BlockId?) {
        if (query.isBlank()) return
        pending[pageId] = Request(query, blockId)
    }

    /** The request for [pageId], if any (observable), without taking it. */
    fun peek(pageId: PageId): Request? = pending[pageId]

    fun take(pageId: PageId): Request? = pending.remove(pageId)
}

/** Opens the bar with [request]'s query (literal, options off) and makes the first match in its block current. */
fun FindBarState.openFor(request: FindSeedRequests.Request) {
    openWithQuery(request.query)
    val blockId = request.blockId ?: return
    val match = find.matches.firstOrNull { it.key == FindUnitKey.Block(blockId) } ?: return
    find.select(match)
}
