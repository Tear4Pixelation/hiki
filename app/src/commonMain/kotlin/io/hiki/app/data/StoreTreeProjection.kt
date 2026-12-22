package io.hiki.app.data

import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.sidebar.TrashEntry
import io.hiki.app.sidebar.TreePosition
import io.hiki.core.model.Page
import io.hiki.core.model.pageOrder
import io.hiki.core.operations.OperationLimits
import io.hiki.core.operations.Trash
import io.hiki.app.sidebar.PageId as SidebarPageId
import io.hiki.core.model.PageId as CorePageId

/** The sidebar's id for a core page id and back (both are the page's UUID text). */
internal fun CorePageId.toSidebar(): SidebarPageId = SidebarPageId(value)
internal fun SidebarPageId.toCore(): CorePageId = CorePageId(value)

/**
 * Derives the sidebar's tree and trash from every page of the store (including deleted ones), following
 * the trash visibility of docs/operations.md §6.6: a page is in the tree if neither it nor an ancestor is
 * deleted; the trash lists the tops of deleted subtrees.
 */
internal class StoreTreeProjection(pages: Map<CorePageId, Page>) {
    /** Non-deleted subpages per parent (`null` = top level), in sibling order. */
    private val liveChildren: Map<CorePageId?, List<Page>> = pages.values
        .filter { !it.deleted }
        .groupBy { it.parentId }
        .mapValues { (_, siblings) -> siblings.sortedWith(pageOrder) }

    private val visiblePageIds: Set<CorePageId> = Trash.visiblePageIds(pages)

    val tree: List<SidebarNode> = liveChildren[null].orEmpty()
        .filter { it.id in visiblePageIds }
        .map { buildNode(it, depth = 0) }

    val trash: List<TrashEntry> = Trash.trashRoots(pages)
        .map { page ->
            val siblings = liveChildren[page.parentId].orEmpty()
            TrashEntry(
                node = buildNode(page, depth = 0),
                // Where it lands when restored: its position among the live siblings.
                originalPosition = TreePosition(
                    parentId = page.parentId?.toSidebar(),
                    index = siblings.count { pageOrder.compare(it, page) < 0 },
                ),
                deletedAtEpochMillis = page.deletedAt?.toEpochMilliseconds() ?: 0L,
            )
        }
        .sortedByDescending { it.deletedAtEpochMillis }

    /** The page with its non-deleted subpages (a deleted subpage stays hidden under its parent). */
    private fun buildNode(page: Page, depth: Int): SidebarNode {
        val children = if (depth >= OperationLimits.MAX_TREE_DEPTH) {
            emptyList()
        } else {
            liveChildren[page.id].orEmpty().map { buildNode(it, depth + 1) }
        }
        // A canvas keeps its place among the pages with its own icon (docs/canvas.md §1, decided 13).
        val iconKey = if (page.isCanvas) io.hiki.app.icons.PageIcons.CANVAS_KEY else null
        return SidebarNode(id = page.id.toSidebar(), title = page.title, iconKey = iconKey, children = children)
    }
}
