package io.hiki.core.operations

import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.Row

/**
 * Trash purging (`page.purge`, "Delete forever" and "Empty trash"; docs/operations.md §6.6, docs/accounts.md "Trash
 * purging"): what a purge removes. Apply only validates a purge and writes no rows; the server's writer and the
 * device's local writer delete [purgedRows] after it applied, so the same rows leave both.
 */
object Purge {
    /** The pages [operation] purges, in change order, each once. */
    fun purgedPageIds(operation: Operation): List<PageId> =
        operation.changes.filterIsInstance<Change.PagePurge>().map { it.pageId }.distinct()

    /** True if [operation] purges anything (it then holds only purges, apply checks that). */
    fun purges(operation: Operation): Boolean = operation.changes.any { it is Change.PagePurge }

    /**
     * [pageId] and every page below it, trashed ones included, the page first; empty if it doesn't exist. A corrupt
     * cyclic tree ends: each page is visited once.
     */
    suspend fun subtreeOf(view: TreeReader, pageId: PageId): List<Page> {
        val top = view.page(pageId) ?: return emptyList()
        val subtree = arrayListOf(top)
        val seen = hashSetOf(pageId)
        var i = 0
        while (i < subtree.size) {
            for (child in view.childPages(subtree[i].id)) if (seen.add(child.id)) subtree += child
            i++
        }
        return subtree
    }

    /**
     * Every row a purge of [pageIds] deletes: for each page of their subtrees its blocks, type memberships, values,
     * preview overrides, comments and comment threads (docs/comments.md §4.4), then the pages themselves (subpages before their parents). Each row once.
     */
    suspend fun purgedRows(view: TreeReader, pageIds: Collection<PageId>): List<Row> {
        val pages = LinkedHashMap<PageId, Page>()
        for (pageId in pageIds) for (page in subtreeOf(view, pageId)) if (page.id !in pages) pages[page.id] = page
        val rows = ArrayList<Row>()
        for (pageId in pages.keys) {
            rows += view.blocksOfPage(pageId)
            rows += view.membershipsOfPage(pageId)
            rows += view.valuesOfPage(pageId)
            rows += view.previewOverridesOfPage(pageId)
            for (thread in view.commentThreadsOfPage(pageId)) {
                rows += view.commentsOfThread(thread.id)
                rows += thread
            }
            // docs/iterations.md §14: purging a page deletes its iterations (the server releases their objects).
            rows += view.pageIterationsOfPage(pageId)
        }
        rows += pages.values.reversed()
        return rows
    }
}
