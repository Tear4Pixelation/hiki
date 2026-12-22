package io.hiki.app.data

import io.hiki.app.search.SearchScope
import io.hiki.app.sidebar.PageId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Search's local state per device, never synced (hiki/docs/ui-search.md, "State"): the scope chip, kept for the next
 * time search opens, the recently opened pages for an empty query (proposed — for user review: "recent" means
 * opened on this device, most recent first) and how often each page was visited on this device, for "Most visited"
 * (proposed — for user review: an open counts once the page has stayed open for [VISIT_MIN_MILLIS]).
 */
class SearchLocalSettings(private val storage: KeyValueStorage) {
    private val mutableScope = MutableStateFlow(SearchScope.fromName(storage.read(SCOPE_KEY)))
    private val mutableRecentPageIds = MutableStateFlow(
        storage.read(RECENT_PAGES_KEY)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.map(::PageId)?.distinct().orEmpty(),
    )

    private val mutableVisitCounts = MutableStateFlow(parseVisitCounts(storage.read(VISIT_COUNTS_KEY)))

    val scope: StateFlow<SearchScope> = mutableScope.asStateFlow()

    /** Counted visits per page on this device, at most [MAX_COUNTED_PAGES] pages (ids of deleted pages included). */
    val visitCounts: StateFlow<Map<PageId, Int>> = mutableVisitCounts.asStateFlow()

    /** Pages opened on this device, most recent first, at most [MAX_RECENT_PAGES] (ids of deleted pages included). */
    val recentPageIds: StateFlow<List<PageId>> = mutableRecentPageIds.asStateFlow()

    fun setScope(scope: SearchScope) {
        if (mutableScope.value == scope) return
        mutableScope.value = scope
        storage.write(SCOPE_KEY, scope.name.lowercase())
    }

    /** Moves [pageId] to the front of the recent pages (it was just opened). */
    fun recordOpened(pageId: PageId) {
        val before = mutableRecentPageIds.value
        if (before.firstOrNull() == pageId) return
        val after = (listOf(pageId) + (before - pageId)).take(MAX_RECENT_PAGES)
        mutableRecentPageIds.value = after
        storage.write(RECENT_PAGES_KEY, after.joinToString(",") { it.value })
    }

    /** Counts one visit of [pageId] (it has stayed open for [VISIT_MIN_MILLIS]). */
    fun recordVisit(pageId: PageId) {
        val counts = LinkedHashMap(mutableVisitCounts.value)
        counts[pageId] = (counts[pageId] ?: 0) + 1
        if (counts.size > MAX_COUNTED_PAGES) {
            // Forget the least visited page (of equal ones the one counted first), never the page just visited.
            val forgotten = counts.entries.filter { it.key != pageId }.minByOrNull { it.value }!!.key
            counts.remove(forgotten)
        }
        mutableVisitCounts.value = counts
        storage.write(VISIT_COUNTS_KEY, counts.entries.joinToString(",") { (visitedId, count) -> "${visitedId.value}:$count" })
    }

    companion object {
        /** More than search shows (5), so pages that are deleted later leave room for older ones. */
        const val MAX_RECENT_PAGES: Int = 20

        /** Stable keys, persisted ("all", "title" or "content"; page ids separated by commas). */
        const val SCOPE_KEY: String = "search.scope"
        const val RECENT_PAGES_KEY: String = "search.recentPages"

        /** Visit counts as `pageId:count` pairs separated by commas. */
        const val VISIT_COUNTS_KEY: String = "search.visitCounts"

        /** How many pages keep a visit count; the least visited one is forgotten beyond that. */
        const val MAX_COUNTED_PAGES: Int = 200

        /** An open counts as a visit once the page has stayed open this long (proposed — for user review). */
        const val VISIT_MIN_MILLIS: Long = 1_000L

        private fun parseVisitCounts(stored: String?): Map<PageId, Int> {
            val counts = LinkedHashMap<PageId, Int>()
            stored?.split(',')?.forEach { pair ->
                val separator = pair.lastIndexOf(':')
                if (separator <= 0) return@forEach
                val pageId = pair.substring(0, separator).trim()
                val count = pair.substring(separator + 1).trim().toIntOrNull() ?: return@forEach
                if (pageId.isNotEmpty() && count > 0) counts[PageId(pageId)] = count
            }
            return counts
        }
    }
}
