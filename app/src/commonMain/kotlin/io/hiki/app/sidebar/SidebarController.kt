package io.hiki.app.sidebar

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Implements [SidebarActions] on top of a [PageTreeStore] and the local [SidebarLocalSettings]. The
 * fire-and-forget actions (create, rename, move) run in [scope]; the store serializes all writes, so they
 * apply in the order the user triggered them.
 */
class SidebarController(
    private val store: PageTreeStore,
    private val settings: SidebarLocalSettings,
    initialPageId: PageId?,
    private val scope: CoroutineScope,
    /** A page was created to be opened now; its editor puts the caret where [NewPageFocus] says (editor.md §11). */
    private val onPageCreated: (PageId, NewPageFocus) -> Unit = { _, _ -> },
) : SidebarActions {
    private val mutableCurrentPageId = MutableStateFlow(initialPageId)
    override val currentPageId: StateFlow<PageId?> = mutableCurrentPageId.asStateFlow()

    override val canUndo: StateFlow<Boolean> get() = store.canUndo
    override val canRedo: StateFlow<Boolean> get() = store.canRedo

    /** False while a page can't be opened yet (a first sync's preview rows, docs/web-load-perf.md P2). */
    var canOpenPages: () -> Boolean = { true }

    override fun open(pageId: PageId) {
        if (!canOpenPages()) return
        mutableCurrentPageId.value = pageId
    }

    override fun toggleExpanded(pageId: PageId) {
        val isExpanded = pageId in settings.expandedPageIds.value
        settings.setPageExpanded(pageId, !isExpanded)
    }

    override fun addSubpage(parentId: PageId) {
        scope.launch {
            val pageId = store.createPage(parentId) ?: return@launch
            // The parent is not expanded: a collapsed parent shows just the new page (the revealed path, flattenSidebar).
            onPageCreated(pageId, NewPageFocus.Title)
            open(pageId)
        }
    }

    override fun newCanvas(parentId: PageId?) {
        scope.launch {
            val pageId = store.createPage(parentId, canvas = true) ?: return@launch
            if (parentId != null) settings.setPageExpanded(parentId, true)
            open(pageId)
        }
    }

    override fun newTopLevelPage() {
        scope.launch {
            val pageId = store.createPage(parentId = null) ?: return@launch
            onPageCreated(pageId, NewPageFocus.Title)
            open(pageId)
        }
    }

    override fun newTopLevelPage(title: String) {
        scope.launch {
            val pageId = store.createPage(parentId = null, title = title) ?: return@launch
            onPageCreated(pageId, NewPageFocus.Body)
            open(pageId)
        }
    }

    /** Decision (docs/ui-sidebar.md, Implementation notes): a sibling directly after the current page. */
    override fun newPageNextToCurrent() {
        val position = currentPageId.value?.let { PageTreeEdits.positionOf(store.tree.value, it) }
        if (position == null) {
            newTopLevelPage()
            return
        }
        scope.launch {
            val pageId = store.createPage(position.parentId, position.index + 1) ?: return@launch
            onPageCreated(pageId, NewPageFocus.Title)
            open(pageId)
        }
    }

    override fun rename(pageId: PageId, newTitle: String) {
        val trimmedTitle = newTitle.trim()
        scope.launch { store.rename(pageId, trimmedTitle.ifEmpty { InMemoryPageTreeStore.UNTITLED }) }
    }

    override fun moveTo(pageId: PageId, newParentId: PageId?) {
        scope.launch {
            store.move(pageId, newParentId)
            // Keep the moved page visible.
            if (newParentId != null) settings.setPageExpanded(newParentId, true)
        }
    }

    override suspend fun moveAll(pageIds: List<PageId>, newParentId: PageId?, beforePageId: PageId?): Int {
        val moved = store.moveAll(pageIds, newParentId, beforePageId)
        // Keep the moved pages visible.
        if (moved > 0 && newParentId != null) {
            settings.setPageExpanded(newParentId, true)
            revealPage(newParentId)
        }
        return moved
    }

    override suspend fun deleteAll(steps: List<Pair<PageId, DeleteMode>>): Int {
        val treeBefore = store.tree.value
        val currentPage = currentPageId.value
        val trashed = store.moveAllToTrash(steps)
        if (trashed == 0) return 0
        // The open page (or an ancestor of it) went: show its nearest remaining ancestor instead.
        val treeAfter = store.tree.value
        if (currentPage != null && currentPageId.value == currentPage && PageTreeEdits.find(treeAfter, currentPage) == null) {
            mutableCurrentPageId.value = PageTreeEdits.pathTo(treeBefore, currentPage).dropLast(1)
                .lastOrNull { PageTreeEdits.find(treeAfter, it.id) != null }?.id
        }
        return trashed
    }

    override fun pin(pageId: PageId) = store.setPinned(pageId, pinned = true)

    override fun unpin(pageId: PageId) = store.setPinned(pageId, pinned = false)

    override suspend fun delete(pageId: PageId, mode: DeleteMode): Boolean {
        val tree = store.tree.value
        val currentPage = currentPageId.value
        val currentPageIsDeleted = when {
            currentPage == null -> false
            mode == DeleteMode.Flatten -> currentPage == pageId
            else -> PageTreeEdits.isSelfOrDescendant(tree, pageId, currentPage)
        }
        val parentId = PageTreeEdits.positionOf(tree, pageId)?.parentId
        if (!store.moveToTrash(pageId, mode)) return false
        // The deleted page (or an ancestor of the open page) is gone: show its parent instead.
        if (currentPageIsDeleted && currentPageId.value == currentPage) mutableCurrentPageId.value = parentId
        return true
    }

    override suspend fun restoreFromTrash(pageId: PageId, toTopLevel: Boolean): Boolean {
        if (!store.restoreFromTrash(pageId, toTopLevel)) return false
        revealPage(pageId)
        return true
    }

    override suspend fun deleteForever(pageId: PageId): Boolean = store.deleteForever(pageId)

    override suspend fun emptyTrash(): Int = store.emptyTrash()

    override suspend fun undo(): HistoryOutcome = afterHistoryStep { store.undo() }

    override suspend fun redo(): HistoryOutcome = afterHistoryStep { store.redo() }

    override suspend fun applyAnyway(conflict: HistoryConflict): HistoryOutcome =
        afterHistoryStep { store.applyAnyway(conflict) }

    override suspend fun simulateRemoteEdit(pageId: PageId?): Boolean {
        val targetId = pageId ?: currentPageId.value ?: return false
        return store.simulateRemoteEdit(targetId)
    }

    /**
     * After an undo or redo: if the open page left the tree (e.g. undoing its creation), show its nearest
     * remaining ancestor; if the change brought a page back, make it visible.
     */
    private suspend fun afterHistoryStep(step: suspend () -> HistoryOutcome): HistoryOutcome {
        val treeBefore = store.tree.value
        val currentPage = currentPageId.value
        val outcome = step()
        if (outcome !is HistoryOutcome.Applied) return outcome
        val treeAfter = store.tree.value
        if (currentPage != null && PageTreeEdits.find(treeAfter, currentPage) == null) {
            mutableCurrentPageId.value = PageTreeEdits.pathTo(treeBefore, currentPage).dropLast(1)
                .lastOrNull { PageTreeEdits.find(treeAfter, it.id) != null }?.id
        }
        outcome.subjectPageId?.let { subjectId ->
            if (PageTreeEdits.find(treeAfter, subjectId) != null) revealPage(subjectId)
        }
        return outcome
    }

    /** Expands the ancestors of [pageId] so its row is visible. */
    private fun revealPage(pageId: PageId) {
        PageTreeEdits.pathTo(store.tree.value, pageId).dropLast(1).forEach { settings.setPageExpanded(it.id, true) }
    }
}
