package io.hiki.app.sidebar

import io.hiki.core.operations.OperationLimits
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** The page tree and the trash at one moment. */
internal data class WorkspaceState(val tree: List<SidebarNode>, val trash: List<TrashEntry>)

/**
 * One change to the page tree, the in-memory stand-in for core's change kinds (docs/operations.md §1.2).
 * Applying a change yields its inverse, computed from the state before (docs/operations.md §4).
 */
internal sealed interface TreeChange {
    val pageId: PageId

    data class Create(val node: SidebarNode, val parentId: PageId?, val index: Int?) : TreeChange {
        override val pageId: PageId get() = node.id
    }

    data class Rename(override val pageId: PageId, val title: String) : TreeChange

    data class Move(override val pageId: PageId, val parentId: PageId?, val index: Int?) : TreeChange

    /** Moves the page (with whatever subpages it still has) to the trash. */
    data class Trash(
        override val pageId: PageId,
        /** Set when undoing a restore: brings back the exact trash entry (original position, deletion time). */
        val restoredEntry: TrashEntry? = null,
    ) : TreeChange

    /** Takes a trash entry's page back into the tree under [parentId] (`null` = top level) at [index]. */
    data class Restore(override val pageId: PageId, val parentId: PageId?, val index: Int?) : TreeChange
}

/** What a page looked like right after a local change: the precondition for undoing that change. */
private data class PageSnapshot(val title: String, val position: TreePosition?, val isInTrash: Boolean)

/** One undo (or redo) stack entry: inverse changes in the order to apply them. */
private class HistoryGroup(
    val serial: Long,
    val changes: List<TreeChange>,
    val subjectPageId: PageId?,
    /** Touched pages as they were right after the group's original change. */
    val expectedPages: Map<PageId, PageSnapshot>,
)

/**
 * In-memory [PageTreeStore] for tests and previews; the app uses `StorePageTreeStore` (core operations,
 * LocalOperationWriter and core's UndoManager). Nothing here is persisted.
 *
 * Undo preconditions: a group can be undone directly only if every page it touched still has the title,
 * position and trash state it had right after the change. This is a superset of operations.md §4's
 * per-change preconditions (there, e.g., a rename does not block undoing a delete), so the TEMPORARY
 * [simulateRemoteEdit] (always a rename) makes any change to the renamed page conflict.
 */
@OptIn(ExperimentalTime::class)
class InMemoryPageTreeStore(
    initialTree: List<SidebarNode>,
    initialPinnedPageIds: List<PageId> = emptyList(),
    initialTrash: List<TrashEntry> = emptyList(),
    private val nowEpochMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : PageTreeStore {
    private val state = MutableStateFlow(WorkspaceState(initialTree, initialTrash))
    private val mutableTree = MutableStateFlow(initialTree)
    private val mutableTrash = MutableStateFlow(initialTrash)
    private val mutablePinnedPageIds = MutableStateFlow(initialPinnedPageIds)
    private val mutableCanUndo = MutableStateFlow(false)
    private val mutableCanRedo = MutableStateFlow(false)
    private val undoStack = ArrayDeque<HistoryGroup>()
    private val redoStack = ArrayDeque<HistoryGroup>()
    private var nextGroupSerial = 1L
    private var createdPageCount = 0

    override val tree: StateFlow<List<SidebarNode>> = mutableTree.asStateFlow()
    override val trash: StateFlow<List<TrashEntry>> = mutableTrash.asStateFlow()
    override val pinnedPageIds: StateFlow<List<PageId>> = mutablePinnedPageIds.asStateFlow()
    override val canUndo: StateFlow<Boolean> = mutableCanUndo.asStateFlow()
    override val canRedo: StateFlow<Boolean> = mutableCanRedo.asStateFlow()

    override suspend fun createPage(parentId: PageId?, index: Int?, title: String, canvas: Boolean): PageId {
        val pageId = nextPageId()
        val node = SidebarNode(id = pageId, title = title, iconKey = if (canvas) io.hiki.app.icons.PageIcons.CANVAS_KEY else null)
        val effectiveParentId = parentId?.takeIf { PageTreeEdits.find(state.value.tree, it) != null }
        recordLocalChange(listOf(TreeChange.Create(node, effectiveParentId, index)))
        return pageId
    }

    override suspend fun rename(pageId: PageId, newTitle: String) {
        val node = PageTreeEdits.find(state.value.tree, pageId) ?: return
        if (node.title == newTitle) return
        recordLocalChange(listOf(TreeChange.Rename(pageId, newTitle)))
    }

    override suspend fun move(pageId: PageId, newParentId: PageId?) {
        val tree = state.value.tree
        if (PageTreeEdits.move(tree, pageId, newParentId) === tree) return
        recordLocalChange(listOf(TreeChange.Move(pageId, newParentId, index = null)))
    }

    override suspend fun moveAll(pageIds: List<PageId>, newParentId: PageId?, beforePageId: PageId?): Int {
        var simulated = state.value
        val changes = mutableListOf<TreeChange>()
        for (pageId in pageIds.distinct()) {
            val tree = simulated.tree
            if (PageTreeEdits.find(tree, pageId) == null) continue
            if (newParentId != null && (PageTreeEdits.find(tree, newParentId) == null || PageTreeEdits.isSelfOrDescendant(tree, pageId, newParentId))) continue
            // The index of [beforePageId] among the new parent's children as they are without the page.
            val siblings = (newParentId?.let { PageTreeEdits.find(tree, it)?.children } ?: tree).filter { it.id != pageId }
            val index = beforePageId?.let { before -> siblings.indexOfFirst { it.id == before }.takeIf { it >= 0 } }
            val change = TreeChange.Move(pageId, newParentId, index)
            simulated = applyAll(simulated, listOf(change)).first
            changes += change
        }
        if (changes.isEmpty()) return 0
        recordLocalChange(changes)
        return changes.size
    }

    override suspend fun moveAllToTrash(steps: List<Pair<PageId, DeleteMode>>): Int {
        var simulated = state.value
        val changes = mutableListOf<TreeChange>()
        var trashed = 0
        for ((pageId, mode) in steps) {
            val stepChanges = trashChanges(simulated.tree, pageId, mode) ?: continue
            simulated = applyAll(simulated, stepChanges).first
            changes += stepChanges
            trashed++
        }
        if (changes.isEmpty()) return 0
        recordLocalChange(changes, subjectPageId = steps.firstOrNull()?.first)
        return trashed
    }

    override fun setPinned(pageId: PageId, pinned: Boolean) {
        // Pinning is not an operation yet (spec "State"), so it is not part of the undo history.
        mutablePinnedPageIds.update { pinnedIds ->
            when {
                pinned && pageId !in pinnedIds -> pinnedIds + pageId
                !pinned -> pinnedIds - pageId
                else -> pinnedIds
            }
        }
    }

    override suspend fun moveToTrash(pageId: PageId, mode: DeleteMode): Boolean {
        val changes = trashChanges(state.value.tree, pageId, mode) ?: return false
        recordLocalChange(changes, subjectPageId = pageId)
        return true
    }

    private fun trashChanges(tree: List<SidebarNode>, pageId: PageId, mode: DeleteMode): List<TreeChange>? {
        val node = PageTreeEdits.find(tree, pageId) ?: return null
        val position = PageTreeEdits.positionOf(tree, pageId) ?: return null
        return when (mode) {
            DeleteMode.WithSubpages -> listOf(TreeChange.Trash(pageId))
            // docs/operations.md §6.6: [move(child₁, parent, position₁), …, delete(page)] as one group. Each
            // child is inserted right after the page, last child first, so they keep their order; once the
            // page is gone they sit exactly in its place. (Last-first also makes the inverse moves, applied
            // in reverse, put them back into the page at increasing indices.)
            DeleteMode.Flatten -> node.children.asReversed().map { child ->
                TreeChange.Move(child.id, position.parentId, position.index + 1)
            } + TreeChange.Trash(pageId)
        }
    }

    override suspend fun restoreFromTrash(pageId: PageId, toTopLevel: Boolean): Boolean {
        val current = state.value
        val entry = current.trash.firstOrNull { it.node.id == pageId } ?: return false
        val originalParentId = entry.originalPosition.parentId
        val change = when {
            toTopLevel -> TreeChange.Restore(pageId, parentId = null, index = null)
            originalParentId == null || PageTreeEdits.find(current.tree, originalParentId) != null ->
                TreeChange.Restore(pageId, originalParentId, entry.originalPosition.index)
            else -> return false
        }
        recordLocalChange(listOf(change))
        return true
    }

    override suspend fun undo(): HistoryOutcome = step(HistoryDirection.Undo, force = false, expectedSerial = null)

    override suspend fun redo(): HistoryOutcome = step(HistoryDirection.Redo, force = false, expectedSerial = null)

    override suspend fun applyAnyway(conflict: HistoryConflict): HistoryOutcome =
        step(conflict.direction, force = true, expectedSerial = conflict.groupSerial)

    /** TEMPORARY: see [PageTreeStore.simulateRemoteEdit]. Not recorded in the history (it is "remote"). */
    override suspend fun simulateRemoteEdit(pageId: PageId): Boolean {
        val current = state.value
        val title = findAnywhere(current, pageId)?.title ?: return false
        publish(applyTitle(current, pageId, simulatedRemoteTitle(title)))
        return true
    }

    private fun step(direction: HistoryDirection, force: Boolean, expectedSerial: Long?): HistoryOutcome {
        val source = if (direction == HistoryDirection.Undo) undoStack else redoStack
        val target = if (direction == HistoryDirection.Undo) redoStack else undoStack
        val group = source.lastOrNull() ?: return HistoryOutcome.Nothing
        if (expectedSerial != null && group.serial != expectedSerial) return HistoryOutcome.Nothing
        val current = state.value
        if (!force) {
            val remoteChanges = remoteChangesSince(current, group)
            if (remoteChanges.isNotEmpty()) {
                return HistoryOutcome.Conflict(HistoryConflict(direction, remoteChanges, group.serial))
            }
        }
        source.removeLast()
        val (newState, inverses) = applyAll(current, group.changes)
        target.addLast(
            HistoryGroup(
                serial = nextGroupSerial++,
                changes = inverses,
                subjectPageId = group.subjectPageId,
                expectedPages = snapshotsOf(newState, group.changes.map { it.pageId }),
            ),
        )
        publish(newState)
        return HistoryOutcome.Applied(direction, group.subjectPageId)
    }

    private fun recordLocalChange(changes: List<TreeChange>, subjectPageId: PageId? = changes.firstOrNull()?.pageId) {
        val (newState, inverses) = applyAll(state.value, changes)
        undoStack.addLast(
            HistoryGroup(
                serial = nextGroupSerial++,
                changes = inverses,
                subjectPageId = subjectPageId,
                expectedPages = snapshotsOf(newState, changes.map { it.pageId }),
            ),
        )
        if (undoStack.size > MAX_GROUPS) undoStack.removeFirst()
        // docs/operations.md §4: any new local change clears the redo stack.
        redoStack.clear()
        publish(newState)
    }

    private fun publish(newState: WorkspaceState) {
        state.value = newState
        mutableTree.value = newState.tree
        mutableTrash.value = newState.trash
        mutableCanUndo.value = undoStack.isNotEmpty()
        mutableCanRedo.value = redoStack.isNotEmpty()
    }

    /** Applies [changes] in order; returns the new state and the inverses in the order to apply them. */
    private fun applyAll(initial: WorkspaceState, changes: List<TreeChange>): Pair<WorkspaceState, List<TreeChange>> {
        var current = initial
        val inverses = ArrayList<TreeChange>()
        for (change in changes) {
            val (next, inverse) = apply(current, change)
            current = next
            if (inverse != null) inverses += inverse
        }
        return current to inverses.asReversed().toList()
    }

    /** Applies one change. Changes that no longer apply (e.g. forced past a conflict) are skipped. */
    private fun apply(current: WorkspaceState, change: TreeChange): Pair<WorkspaceState, TreeChange?> {
        val tree = current.tree
        return when (change) {
            is TreeChange.Create -> {
                if (findAnywhere(current, change.pageId) != null) return current to null
                val parentId = change.parentId?.takeIf { PageTreeEdits.find(tree, it) != null }
                current.copy(tree = PageTreeEdits.insert(tree, change.node, parentId, change.index)) to
                    TreeChange.Trash(change.pageId)
            }
            is TreeChange.Rename -> {
                val oldTitle = findAnywhere(current, change.pageId)?.title ?: return current to null
                applyTitle(current, change.pageId, change.title) to TreeChange.Rename(change.pageId, oldTitle)
            }
            is TreeChange.Move -> {
                val oldPosition = PageTreeEdits.positionOf(tree, change.pageId) ?: return current to null
                val moved = PageTreeEdits.moveTo(tree, change.pageId, change.parentId, change.index)
                if (moved === tree) return current to null
                current.copy(tree = moved) to TreeChange.Move(change.pageId, oldPosition.parentId, oldPosition.index)
            }
            is TreeChange.Trash -> {
                val node = PageTreeEdits.find(tree, change.pageId) ?: return current to null
                val position = PageTreeEdits.positionOf(tree, change.pageId) ?: return current to null
                val entry = change.restoredEntry?.copy(node = node)
                    ?: TrashEntry(node, position, nowEpochMillis())
                WorkspaceState(PageTreeEdits.remove(tree, change.pageId), listOf(entry) + current.trash) to
                    TreeChange.Restore(change.pageId, position.parentId, position.index)
            }
            is TreeChange.Restore -> {
                val entry = current.trash.firstOrNull { it.node.id == change.pageId } ?: return current to null
                val parentId = change.parentId?.takeIf { PageTreeEdits.find(tree, it) != null }
                val index = if (parentId == change.parentId) change.index else null
                WorkspaceState(
                    tree = PageTreeEdits.insert(tree, entry.node, parentId, index),
                    trash = current.trash - entry,
                ) to TreeChange.Trash(change.pageId, restoredEntry = entry)
            }
        }
    }

    private fun snapshotsOf(current: WorkspaceState, pageIds: List<PageId>): Map<PageId, PageSnapshot> =
        pageIds.distinct().mapNotNull { pageId -> snapshotOf(current, pageId)?.let { pageId to it } }.toMap()

    private fun snapshotOf(current: WorkspaceState, pageId: PageId): PageSnapshot? {
        PageTreeEdits.find(current.tree, pageId)?.let { node ->
            return PageSnapshot(node.title, PageTreeEdits.positionOf(current.tree, pageId), isInTrash = false)
        }
        val title = findAnywhere(current, pageId)?.title ?: return null
        return PageSnapshot(title, position = null, isInTrash = true)
    }

    private fun remoteChangesSince(current: WorkspaceState, group: HistoryGroup): List<RemoteChange> =
        group.expectedPages.flatMap { (pageId, expected) ->
            val actual = snapshotOf(current, pageId) ?: PageSnapshot(expected.title, null, isInTrash = true)
            buildList {
                if (actual.title != expected.title) {
                    add(RemoteChange(pageId, expected.title, ChangedAspect.Title, newTitle = actual.title))
                }
                when {
                    actual.isInTrash && !expected.isInTrash -> add(RemoteChange(pageId, expected.title, ChangedAspect.Trashed))
                    !actual.isInTrash && expected.isInTrash -> add(RemoteChange(pageId, expected.title, ChangedAspect.Restored))
                    actual.position != expected.position -> add(RemoteChange(pageId, expected.title, ChangedAspect.Position))
                }
            }
        }

    private fun applyTitle(current: WorkspaceState, pageId: PageId, title: String): WorkspaceState =
        WorkspaceState(
            tree = PageTreeEdits.rename(current.tree, pageId, title),
            trash = current.trash.map { entry ->
                val renamed = PageTreeEdits.rename(listOf(entry.node), pageId, title).single()
                if (renamed === entry.node) entry else entry.copy(node = renamed)
            },
        )

    /** Finds a page in the tree or anywhere in the trash. */
    private fun findAnywhere(current: WorkspaceState, pageId: PageId): SidebarNode? =
        PageTreeEdits.find(current.tree, pageId) ?: PageTreeEdits.find(current.trash.map { it.node }, pageId)

    private fun nextPageId(): PageId {
        while (true) {
            createdPageCount++
            val candidate = PageId("new-page-$createdPageCount")
            if (findAnywhere(state.value, candidate) == null) return candidate
        }
    }

    companion object {
        const val UNTITLED: String = "Untitled"

        /** docs/operations.md §4: each stack holds at most 500 groups. */
        private const val MAX_GROUPS = 500

        /** "Design" → "Design v2" → "Design v3". */
        /**
         * TEMPORARY: the title the debug "simulate remote edit" gives a page: "<title> (remote)", cut to the
         * longest title core accepts.
         */
        fun simulatedRemoteTitle(title: String): String =
            title.take(OperationLimits.MAX_TITLE_LENGTH - REMOTE_SUFFIX.length) + REMOTE_SUFFIX

        private const val REMOTE_SUFFIX = " (remote)"
    }
}

/** In-memory [SidebarLocalSettings] for tests and previews; the app uses `PersistedSidebarLocalSettings`. */
class InMemorySidebarLocalSettings(
    initialExpandedPageIds: Set<PageId> = emptySet(),
    initialRailExpanded: Boolean = true,
    initialRailWidthDp: Float = SidebarMetrics.DefaultRailWidthDp,
) : SidebarLocalSettings {
    private val mutableExpandedPageIds = MutableStateFlow(initialExpandedPageIds)
    private val mutableRailExpanded = MutableStateFlow(initialRailExpanded)
    private val mutableRailWidthDp = MutableStateFlow(SidebarMetrics.clampRailWidthDp(initialRailWidthDp))

    override val expandedPageIds: StateFlow<Set<PageId>> = mutableExpandedPageIds.asStateFlow()
    override val railExpanded: StateFlow<Boolean> = mutableRailExpanded.asStateFlow()
    override val railWidthDp: StateFlow<Float> = mutableRailWidthDp.asStateFlow()

    override fun setPageExpanded(pageId: PageId, expanded: Boolean) {
        mutableExpandedPageIds.update { if (expanded) it + pageId else it - pageId }
    }

    override fun setRailExpanded(expanded: Boolean) {
        mutableRailExpanded.value = expanded
    }

    override fun setRailWidthDp(widthDp: Float) {
        mutableRailWidthDp.value = SidebarMetrics.clampRailWidthDp(widthDp)
    }
}
