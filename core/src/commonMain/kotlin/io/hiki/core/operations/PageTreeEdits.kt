package io.hiki.core.operations

import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.pageOrder
import io.hiki.core.ordering.FractionalIndex

/** What deleting a page with subpages does; the UI asks (docs/operations.md §6.6). */
enum class PageDeleteMode {
    /** `[page.delete(pageId)]`: the page and its whole subtree go to the trash. */
    WithSubpages,

    /** Only the page goes to the trash; its subpages move up to its parent, in its place and in their order. */
    Flatten,
}

/**
 * Sidebar commands on the page tree, as changes (docs/operations.md §6.6). Each returns the changes of one undo
 * group, split into operations of at most [OperationLimits.MAX_CHANGES_PER_OPERATION] changes (more than one only
 * for a page with that many subpages; record the later ones with [UndoGrouping.ContinuePrevious]).
 */
object PageTreeEdits {
    /** True if [pageId] has subpages that are not in the trash: deleting it should ask how ([PageDeleteMode]). */
    suspend fun hasSubpagesToAskAbout(view: TreeReader, pageId: PageId): Boolean =
        view.childPages(pageId).any { !it.deleted }

    /** The changes that delete [pageId] in [mode]. Pages without subpages give `[page.delete]` in either mode. */
    suspend fun deletePage(view: TreeReader, pageId: PageId, mode: PageDeleteMode): List<List<Change>> = when (mode) {
        PageDeleteMode.WithSubpages -> listOf(listOf(Change.PageDelete(pageId)))
        PageDeleteMode.Flatten -> flatten(view, pageId)
    }

    /**
     * Flatten: `[page.move(child₁, parentOfDeleted, position₁), …, page.delete(pageId)]`. The subpages that are not in
     * the trash move to the deleted page's parent, keeping their order, at positions right after the deleted page and
     * before its next sibling (so they take its place). Subpages already in the trash stay where they are.
     */
    suspend fun flatten(view: TreeReader, pageId: PageId): List<List<Change>> {
        val page = view.page(pageId) ?: throw IllegalArgumentException("page $pageId does not exist")
        val children = view.childPages(pageId).filter { !it.deleted }.sortedWith(pageOrder)
        if (children.isEmpty()) return listOf(listOf(Change.PageDelete(pageId)))
        val upperBound = view.childPages(page.parentId)
            .filter { it.id != pageId && it.position > page.position }
            .minOfOrNull { it.position }
        val positions = FractionalIndex.nBetween(page.position, upperBound, children.size)
        val moves = children.mapIndexed { index, child -> Change.PageMove(child.id, page.parentId, positions[index]) }
        return (moves + Change.PageDelete(pageId)).chunked(OperationLimits.MAX_CHANGES_PER_OPERATION)
    }

    /**
     * Restoring [pageId] from the trash: in place, or, if an ancestor is still in the trash, "Restore to top level"
     * after the last top-level page.
     */
    suspend fun restorePage(view: TreeReader, pageId: PageId): Change.PageRestore {
        if (!Trash.hasDeletedAncestor(view, pageId)) return Change.PageRestore(pageId)
        val lastTopLevel = view.childPages(null).filter { it.id != pageId }.maxWithOrNull(pageOrder)
        return Change.PageRestore(pageId, parentId = null, position = FractionalIndex.between(lastTopLevel?.position, null))
    }

    /** A position for a new last subpage of [parentId] (null = top level). */
    suspend fun appendPosition(view: TreeReader, parentId: PageId?): FractionalIndex {
        val last: Page? = view.childPages(parentId).maxWithOrNull(pageOrder)
        return FractionalIndex.between(last?.position, null)
    }
}
