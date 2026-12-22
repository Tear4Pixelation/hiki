package io.hiki.core.operations

import io.hiki.core.model.Block
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.pageOrder

/**
 * Trash visibility (docs/operations.md §6.6). `page.delete` marks only the page itself; a page is visible only if
 * neither it nor any ancestor is deleted, so its subtree goes to the trash with it and comes back with it.
 */
object Trash {
    /** True if [pageId] exists and neither it nor an ancestor is deleted. */
    suspend fun isPageVisible(view: TreeReader, pageId: PageId): Boolean {
        val page = view.page(pageId) ?: return false
        if (page.deleted) return false
        return view.parentChain(pageId).none { ancestorId -> view.page(ancestorId)?.deleted != false }
    }

    /** True if some ancestor of [pageId] is in the trash: restoring needs a new parent ("Restore to top level"). */
    suspend fun hasDeletedAncestor(view: TreeReader, pageId: PageId): Boolean =
        view.parentChain(pageId).any { ancestorId -> view.page(ancestorId)?.deleted != false }

    /** True if [block] is not deleted and its page is visible. */
    suspend fun isBlockVisible(view: TreeReader, block: Block): Boolean =
        !block.deleted && isPageVisible(view, block.pageId)

    /**
     * Visibility over a full page set (the sidebar has all pages in memory): the ids of pages that are visible.
     * A page whose parent is missing counts as hidden, like one under a deleted page.
     */
    fun visiblePageIds(pages: Map<PageId, Page>): Set<PageId> {
        val visibility = HashMap<PageId, Boolean>()
        fun isVisible(pageId: PageId, depth: Int): Boolean {
            visibility[pageId]?.let { return it }
            val page = pages[pageId]
            val visible = when {
                page == null || page.deleted -> false
                page.parentId == null -> true
                depth >= OperationLimits.MAX_TREE_DEPTH -> false
                else -> isVisible(page.parentId, depth + 1)
            }
            visibility[pageId] = visible
            return visible
        }
        return pages.keys.filterTo(LinkedHashSet()) { isVisible(it, 0) }
    }

    /**
     * The trash list: deleted pages that have no deleted ancestor (the tops of deleted subtrees), in sibling order.
     * Each is shown with its subtree.
     */
    fun trashRoots(pages: Map<PageId, Page>): List<Page> = pages.values
        .filter { page -> page.deleted && !hasDeletedAncestor(pages, page) }
        .sortedWith(pageOrder)

    /** [hasDeletedAncestor] over a full page set. */
    fun hasDeletedAncestor(pages: Map<PageId, Page>, page: Page): Boolean {
        var parentId = page.parentId
        var steps = 0
        while (parentId != null && steps < OperationLimits.MAX_TREE_DEPTH) {
            val parent = pages[parentId] ?: return false
            if (parent.deleted) return true
            parentId = parent.parentId
            steps++
        }
        return false
    }
}
