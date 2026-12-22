package io.hiki.app.data

import io.hiki.app.sidebar.ChangedAspect
import io.hiki.app.sidebar.DeleteMode
import io.hiki.app.sidebar.HistoryConflict
import io.hiki.app.sidebar.HistoryDirection
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.app.sidebar.InMemoryPageTreeStore
import io.hiki.app.sidebar.PageTreeStore
import io.hiki.app.sidebar.RemoteChange
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.sidebar.TrashEntry
import io.hiki.core.model.EntityKind
import io.hiki.core.model.Page
import io.hiki.core.model.pageOrder
import io.hiki.core.operations.Change
import io.hiki.core.operations.ConflictAspect
import io.hiki.core.operations.PageDeleteMode
import io.hiki.core.operations.PageTreeEdits
import io.hiki.core.operations.Purge
import io.hiki.core.operations.Trash
import io.hiki.core.operations.UndoConflict
import io.hiki.core.operations.UndoDirection
import io.hiki.core.operations.UndoGrouping
import io.hiki.core.operations.UndoManager
import io.hiki.core.operations.UndoOutcome
import io.hiki.core.operations.UndoPrecondition
import io.hiki.core.operations.UndoScope
import io.hiki.core.operations.UndoSubmitter
import io.hiki.core.operations.UndoTransactionRunner
import io.hiki.core.operations.TreeReader
import io.hiki.core.model.OperationId
import io.hiki.storage.LocalOperationWriter
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.HikiStore
import io.hiki.storage.StoreEvent
import io.hiki.storage.SubmitResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import io.hiki.app.sidebar.PageId as SidebarPageId
import io.hiki.core.model.PageId as CorePageId

/**
 * The sidebar's [PageTreeStore] over the real local store (M2.5): every action becomes core changes
 * (docs/operations.md §1.2, §6.6), written through the store's [io.hiki.storage.LocalOperationWriter] and
 * recorded in core's [UndoManager] (workspace scope, §4).
 *
 * The adapter keeps every page (including deleted ones) in memory and derives [tree] and [trash] from
 * them; after each commit it applies the operation's row writes, and after a rebase (sync, M3) it reloads.
 * One mutex serializes the actions, so undo planning always sees every earlier local write.
 */
class StorePageTreeStore private constructor(
    private val store: HikiStore,
    private val undoManager: UndoManager,
    private val pinnedPages: LocalPinnedPages,
    initialPages: List<Page>,
) : PageTreeStore {
    private val actionMutex = Mutex()

    /** Operations this adapter submitted whose commit event it has not seen yet (it applied their rows already). */
    private val ownOperationIds = HashSet<OperationId>()
    private var pagesById: Map<CorePageId, Page> = initialPages.associateBy { it.id }
    private val initialProjection = StoreTreeProjection(pagesById)
    private val mutableTree = MutableStateFlow(initialProjection.tree)
    private val mutableTrash = MutableStateFlow(initialProjection.trash)
    private val mutableCanUndo = MutableStateFlow(false)
    private val mutableCanRedo = MutableStateFlow(false)

    /** Titles typed in a page's inline title and not written yet, shown in [tree] instead of the stored ones. */
    private val titlePreviews = HashMap<CorePageId, String>()

    override val tree: StateFlow<List<SidebarNode>> = mutableTree.asStateFlow()
    override val trash: StateFlow<List<TrashEntry>> = mutableTrash.asStateFlow()
    override val pinnedPageIds: StateFlow<List<SidebarPageId>> get() = pinnedPages.pinnedPageIds
    override val canUndo: StateFlow<Boolean> = mutableCanUndo.asStateFlow()
    override val canRedo: StateFlow<Boolean> = mutableCanRedo.asStateFlow()

    /** Every page the adapter currently knows, including deleted ones (for tests and the session). */
    val pages: Collection<Page> get() = pagesById.values

    /**
     * A never-opened workspace's pages as its first feed stages them (docs/web-load-perf.md P2), shown in [tree] while
     * no page is live yet. Display only: every action looks pages up in [pagesById] (empty then), so nothing can act
     * on them, and [createPage] waits. Pages only ever join it (never leave), so rows never flash; the live tree
     * replaces it in one step ([endFirstSyncPreview]).
     */
    private var firstSyncPreview: Map<CorePageId, Page>? = null

    /** Whether [tree] shows the first feed's staged pages rather than live ones (opening a page waits for them). */
    val showsFirstSyncPreview: Boolean get() = firstSyncPreview != null

    /** Adds staged [stagedPages] to the first sync's preview; ignored once any page is live. */
    suspend fun addFirstSyncPreview(stagedPages: List<Page>) = actionMutex.withLock {
        if (pagesById.isNotEmpty() || stagedPages.isEmpty()) return@withLock
        firstSyncPreview = (firstSyncPreview ?: emptyMap()) + stagedPages.associateBy { it.id }
        publish()
    }

    /** The first feed is integrated: the live pages replace the preview in one step (reloaded first, so no empty frame). */
    suspend fun endFirstSyncPreview() = actionMutex.withLock {
        if (firstSyncPreview == null) return@withLock
        reloadAllPages()
        firstSyncPreview = null
        publish()
    }

    override suspend fun createPage(parentId: SidebarPageId?, index: Int?, title: String, canvas: Boolean): SidebarPageId? = actionMutex.withLock {
        // A new page now would replace the first sync's preview with itself alone.
        if (firstSyncPreview != null && pagesById.isEmpty()) return@withLock null
        val parent = parentId?.toCore()?.takeIf { it in visibleIds() }
        val pageId = CorePageId.generate()
        val position = insertPosition(parent, index)
        val layout = if (canvas) io.hiki.core.canvas.PageLayout.Canvas else null
        val change = Change.PageCreate(pageId, parent, position, title.trim().ifEmpty { InMemoryPageTreeStore.UNTITLED }, layout = layout)
        if (submitLocal(listOf(change), UndoGrouping.Separate)) pageId.toSidebar() else null
    }

    override suspend fun rename(pageId: SidebarPageId, newTitle: String) {
        actionMutex.withLock {
            val page = pagesById[pageId.toCore()] ?: return
            if (page.title == newTitle) return
            submitLocal(listOf(Change.PageRename(page.id, newTitle)), UndoGrouping.Separate)
        }
    }

    override suspend fun move(pageId: SidebarPageId, newParentId: SidebarPageId?) {
        actionMutex.withLock {
            val page = pagesById[pageId.toCore()] ?: return
            val newParent = newParentId?.toCore()
            if (newParent != null && (newParent !in visibleIds() || isSelfOrAncestor(page.id, newParent))) return
            val position = PageTreeEdits.appendPosition(store.stateView, newParent)
            submitLocal(listOf(Change.PageMove(page.id, newParent, position)), UndoGrouping.Separate)
        }
    }

    override suspend fun moveAll(pageIds: List<SidebarPageId>, newParentId: SidebarPageId?, beforePageId: SidebarPageId?): Int = actionMutex.withLock {
        val newParent = newParentId?.toCore()
        if (newParent != null && newParent !in visibleIds()) return 0
        val visible = visibleIds()
        val moving = pageIds.map { it.toCore() }.distinct().filter { pageId ->
            pageId in visible && (newParent == null || !isSelfOrAncestor(pageId, newParent))
        }
        if (moving.isEmpty()) return 0
        val movingSet = moving.toSet()
        // The new parent's other children (trashed ones too: their positions interleave), in order.
        val siblings = pagesById.values.filter { it.parentId == newParent && it.id !in movingSet }.sortedWith(pageOrder)
        val before = beforePageId?.toCore()?.let { id -> siblings.firstOrNull { it.id == id } }
        val upper = before?.position
        val lower = if (before == null) siblings.lastOrNull()?.position else siblings.lastOrNull { pageOrder.compare(it, before) < 0 }?.position
        // Siblings can share a position (concurrent inserts); then append rather than fail.
        val positions = if (upper != null && lower != null && lower >= upper) {
            FractionalIndex.nBetween(siblings.last().position, null, moving.size)
        } else {
            FractionalIndex.nBetween(lower, upper, moving.size)
        }
        val changes = moving.mapIndexed { index, pageId -> Change.PageMove(pageId, newParent, positions[index]) }
        var moved = 0
        for ((index, chunk) in changes.chunked(io.hiki.core.operations.OperationLimits.MAX_CHANGES_PER_OPERATION).withIndex()) {
            // More pages than fit in one operation are still one undo group.
            if (!submitLocal(chunk, if (index == 0) UndoGrouping.Separate else UndoGrouping.ContinuePrevious)) break
            moved += chunk.size
        }
        moved
    }

    // TEMPORARY: pins are local per device until a synced operation kind exists (see LocalPinnedPages).
    override fun setPinned(pageId: SidebarPageId, pinned: Boolean) = pinnedPages.setPinned(pageId, pinned)

    override suspend fun moveToTrash(pageId: SidebarPageId, mode: DeleteMode): Boolean = actionMutex.withLock {
        val corePageId = pageId.toCore()
        if (corePageId !in visibleIds()) return false
        val coreMode = when (mode) {
            DeleteMode.WithSubpages -> PageDeleteMode.WithSubpages
            DeleteMode.Flatten -> PageDeleteMode.Flatten
        }
        val operations = PageTreeEdits.deletePage(store.stateView, corePageId, coreMode)
        var committedAny = false
        for ((index, changes) in operations.withIndex()) {
            // A flatten with more subpages than fit in one operation is still one undo group.
            val grouping = if (index == 0) UndoGrouping.Separate else UndoGrouping.ContinuePrevious
            if (!submitLocal(changes, grouping)) break
            committedAny = true
        }
        committedAny
    }

    override suspend fun moveAllToTrash(steps: List<Pair<SidebarPageId, DeleteMode>>): Int = actionMutex.withLock {
        var trashed = 0
        var firstOperation = true
        for ((pageId, mode) in steps) {
            val corePageId = pageId.toCore()
            // A page that went along with an earlier step (or left meanwhile) has nothing left to do.
            if (corePageId !in visibleIds()) continue
            val coreMode = when (mode) {
                DeleteMode.WithSubpages -> PageDeleteMode.WithSubpages
                DeleteMode.Flatten -> PageDeleteMode.Flatten
            }
            // Planned against the state after the earlier steps (a flatten's subpages have moved up already).
            val operations = PageTreeEdits.deletePage(store.stateView, corePageId, coreMode)
            var committed = true
            for (changes in operations) {
                // Every step's operations together are one undo group.
                if (!submitLocal(changes, if (firstOperation) UndoGrouping.Separate else UndoGrouping.ContinuePrevious)) {
                    committed = false
                    break
                }
                firstOperation = false
            }
            if (!committed) break
            trashed++
        }
        trashed
    }

    override suspend fun restoreFromTrash(pageId: SidebarPageId, toTopLevel: Boolean): Boolean = actionMutex.withLock {
        val page = pagesById[pageId.toCore()] ?: return false
        if (!page.deleted) return false
        val hasDeletedAncestor = Trash.hasDeletedAncestor(pagesById, page)
        val change = when {
            toTopLevel -> {
                val lastTopLevel = pagesById.values.filter { it.parentId == null && it.id != page.id }.maxWithOrNull(pageOrder)
                Change.PageRestore(page.id, parentId = null, position = FractionalIndex.between(lastTopLevel?.position, null))
            }
            hasDeletedAncestor -> return false
            else -> Change.PageRestore(page.id)
        }
        submitLocal(listOf(change), UndoGrouping.Separate)
    }

    override suspend fun deleteForever(pageId: SidebarPageId): Boolean = actionMutex.withLock {
        val page = pagesById[pageId.toCore()] ?: return false
        if (!page.deleted) return false
        purge(page.id)
    }

    override suspend fun emptyTrash(): Int = actionMutex.withLock {
        Trash.trashRoots(pagesById).count { root -> purge(root.id) }
    }

    /**
     * One `page.purge` of [pageId] (its own operation, so the server judges each trash entry alone). The device deletes
     * the rows at once (they come back if the server refuses); undo groups that name them are dropped, since there is
     * nothing left to restore.
     */
    private suspend fun purge(pageId: CorePageId): Boolean {
        val purgedIds = Purge.purgedRows(store.stateView, listOf(pageId)).mapTo(HashSet()) { it.entityId }
        return when (val result = store.writer.submit(listOf(Change.PagePurge(pageId)))) {
            is SubmitResult.Committed -> {
                ownOperationIds.add(result.operation.operationId)
                undoManager.dropGroupsMentioning(purgedIds)
                reloadFromStore()
                true
            }
            is SubmitResult.Rejected -> {
                println("Hiki: the store rejected page.purge of $pageId: ${result.rejection}")
                reloadFromStore()
                false
            }
        }
    }

    override suspend fun undo(): HistoryOutcome = runHistory(HistoryDirection.Undo, forcedConflict = null)

    override suspend fun redo(): HistoryOutcome = runHistory(HistoryDirection.Redo, forcedConflict = null)

    override suspend fun applyAnyway(conflict: HistoryConflict): HistoryOutcome =
        runHistory(conflict.direction, forcedConflict = conflict)

    /**
     * TEMPORARY: submits changes to the server as another device (set by the session when it syncs; see
     * [simulateRemoteEdit]). Null when local only.
     */
    var otherDeviceSubmitter: (suspend (List<Change>) -> Boolean)? = null

    /**
     * TEMPORARY: debug stand-in for another device, kept until two-device testing (desktop + browser against
     * the desktop's embedded server) has fully replaced it. Renames [pageId] to "<title> (remote)" and nothing else:
     * it never deletes, moves or restores (it used to pick its change from the newest undo group, which trashed pages).
     *
     * With sync, [otherDeviceSubmitter] pushes the rename to the server under a fresh device id, and it comes back
     * through the feed as rows that device wrote, exactly like a real remote edit (rebase, reload; the
     * undo history is untouched). Local only, there is no other device: the rename goes through the local writer but
     * is not recorded for undo, which looks the same for page titles (proposed — for user review).
     */
    override suspend fun simulateRemoteEdit(pageId: SidebarPageId): Boolean {
        val change = actionMutex.withLock {
            val page = pagesById[pageId.toCore()] ?: return false
            Change.PageRename(page.id, InMemoryPageTreeStore.simulatedRemoteTitle(page.title))
        }
        otherDeviceSubmitter?.let { submitAsOtherDevice -> return submitAsOtherDevice(listOf(change)) }
        return actionMutex.withLock {
            val result = store.writer.submit(listOf(change))
            if (result is SubmitResult.Committed) applyRowWrites(result) else reloadFromStore()
            result is SubmitResult.Committed
        }
    }

    /** Reloads every page, e.g. after a rebase (sync) changed rows under the pending ones. */
    suspend fun reloadFromStore() {
        reloadAllPages()
        publish()
    }

    /**
     * The server rejected these local operations (sync): their undo entries are removed (core prunes the groups) so
     * undo never tries to revert a change that does not exist. Must run on the UI thread, like every [UndoManager]
     * call. The rows themselves were already unwound by sync's rebase, which reloads the tree.
     */
    suspend fun onOperationsRejected(operationIds: List<OperationId>) {
        actionMutex.withLock {
            operationIds.forEach(undoManager::onOperationRejected)
            publish()
        }
    }

    /**
     * Shows [title] for [pageId] in [tree] (the sidebar row and the breadcrumbs) while the page's inline title is being
     * typed, before its debounced `page.rename` is written; null stops it. A preview ends by itself once the stored
     * title equals it (the rename was committed), so the row never flickers back to the old title in between.
     */
    fun previewTitle(pageId: CorePageId, title: String?) {
        if (title == null) titlePreviews.remove(pageId) else titlePreviews[pageId] = title
        publish()
    }

    /** The current title of a page (also deleted ones), for describing changes; null if unknown here. */
    fun titleOf(pageId: CorePageId): String? = pagesById[pageId]?.title

    /** A position for a new last subpage of [parentId] (the editor's `/page` and "Create page"). */
    fun appendPosition(parentId: CorePageId): FractionalIndex = insertPosition(parentId, index = null)

    /**
     * A local operation was committed by someone else than this adapter (the editor's `/page`, its undo, the welcome
     * pages): if it changed pages, read them again. Reading (rather than applying the event's rows) cannot put an
     * older row over a newer one written meanwhile.
     */
    private suspend fun onOperationCommitted(event: StoreEvent.OperationCommitted) {
        // A committed rename to the previewed title ends the preview, even if a later change (an undo) is read below.
        for (change in event.operation.changes) {
            if (change is Change.PageRename && titlePreviews[change.pageId] == change.title) titlePreviews.remove(change.pageId)
        }
        // Live titles (docs/rtc-r5.md §6): the title typing written as a delta reached the previewed title.
        for (write in event.rowWrites) {
            val page = write.after as? io.hiki.core.model.Page ?: continue
            if (event.operation.changes.any { it is Change.PageTitleDelta && it.pageId == page.id } && titlePreviews[page.id] == page.title.trim()) {
                titlePreviews.remove(page.id)
            }
        }
        if (ownOperationIds.remove(event.operation.operationId)) return
        if (event.operation.changes.none { it.touchesPages() }) return
        reloadFromStore()
    }

    private fun Change.touchesPages(): Boolean = when (this) {
        is Change.PageCreate, is Change.PageRename, is Change.PageTitleDelta, is Change.PageMove, is Change.PageDelete, is Change.PageRestore, is Change.PagePurge -> true
        else -> false
    }

    private suspend fun reloadAllPages() {
        pagesById = store.loadAllPages().associateBy { it.id }
    }

    private suspend fun runHistory(direction: HistoryDirection, forcedConflict: HistoryConflict?): HistoryOutcome =
        actionMutex.withLock {
            // Undo planning must see every queued local write (§4: flush before undo).
            store.awaitIdle()
            val coreDirection = when (direction) {
                HistoryDirection.Undo -> UndoDirection.Undo
                HistoryDirection.Redo -> UndoDirection.Redo
            }
            // Planning and submitting in one writer transaction: no sync rebase can land in between (§4).
            val writtenPageIds = ArrayList<CorePageId>()
            val runner = PageRecordingRunner(store.writer, writtenPageIds)
            val outcome = if (forcedConflict != null) {
                val conflict = UndoConflict(UndoScope.Workspace, coreDirection, forcedConflict.groupSerial, emptyList())
                undoManager.force(conflict, runner)
            } else {
                when (coreDirection) {
                    UndoDirection.Undo -> undoManager.undo(UndoScope.Workspace, runner)
                    UndoDirection.Redo -> undoManager.redo(UndoScope.Workspace, runner)
                }
            }
            // The transaction's row writes are not handed out: read the pages back (a restore or delete can also
            // change what is visible below the touched page).
            if (outcome is UndoOutcome.Done) reloadAllPages()
            val historyOutcome = when (outcome) {
                is UndoOutcome.Done -> HistoryOutcome.Applied(direction, writtenPageIds.firstOrNull()?.toSidebar())
                is UndoOutcome.Conflict ->
                    HistoryOutcome.Conflict(HistoryConflict(direction, describe(outcome.conflict), outcome.conflict.groupId))
                UndoOutcome.SubmitFailed -> {
                    // A bug (§5.2): the UI validated first. Show the store's state again.
                    reloadFromStore()
                    HistoryOutcome.Nothing
                }
                UndoOutcome.NothingToUndo, UndoOutcome.NothingApplicable, UndoOutcome.Stale -> HistoryOutcome.Nothing
            }
            publish()
            historyOutcome
        }

    /** core's conflict (entities and aspects) as the dialog's lines, with the titles the user knows. */
    private fun describe(conflict: UndoConflict): List<RemoteChange> {
        val group = when (conflict.direction) {
            UndoDirection.Undo -> undoManager.undoGroups(UndoScope.Workspace)
            UndoDirection.Redo -> undoManager.redoGroups(UndoScope.Workspace)
        }.lastOrNull { it.groupId == conflict.groupId }
        val titlesAtLocalChange = group?.entries.orEmpty()
            .mapNotNull { it.undoChange.precondition as? UndoPrecondition.PageTitleIs }
            .associate { it.pageId to it.title }
        return conflict.conflicts
            .filter { it.entityKind == EntityKind.Page }
            .mapNotNull { entity ->
                val pageId = CorePageId(entity.entityId)
                val page = pagesById[pageId]
                val currentTitle = page?.title ?: InMemoryPageTreeStore.UNTITLED
                val knownTitle = titlesAtLocalChange[pageId] ?: currentTitle
                val aspect = when (entity.aspect) {
                    ConflictAspect.Title -> ChangedAspect.Title
                    ConflictAspect.Position -> ChangedAspect.Position
                    ConflictAspect.DeletedState -> if (page?.deleted != false) ChangedAspect.Trashed else ChangedAspect.Restored
                    ConflictAspect.NotApplicable -> ChangedAspect.NoLongerApplicable
                    // Block text and property conflicts never come from the workspace scope (no property UI yet, M6).
                    ConflictAspect.Text, ConflictAspect.Value, ConflictAspect.Definition, ConflictAspect.Membership, ConflictAspect.View,
                    -> return@mapNotNull null
                }
                RemoteChange(
                    pageId = pageId.toSidebar(),
                    titleAtLocalChange = knownTitle,
                    aspect = aspect,
                    newTitle = if (aspect == ChangedAspect.Title) currentTitle else null,
                )
            }
            .distinct()
    }

    /**
     * Writes [changes] (the type editor's: types and their properties, hiki/docs/ui-types.md) as one local operation
     * in the workspace's undo scope, like the page tree's own actions: Ctrl+Z outside a page's editor undoes it.
     */
    suspend fun submitWorkspaceChanges(changes: List<Change>, grouping: UndoGrouping = UndoGrouping.Separate): SubmitResult = actionMutex.withLock {
        val result = store.writer.submit(changes)
        when (result) {
            is SubmitResult.Committed -> {
                ownOperationIds.add(result.operation.operationId)
                undoManager.recordLocal(UndoScope.Workspace, result.asSubmitted(), grouping)
                applyRowWrites(result)
            }
            is SubmitResult.Rejected -> println("Hiki: the store rejected $changes: ${result.rejection}")
        }
        result
    }

    /**
     * Ends the workspace's open editing group (D10.1: a computed formula's focus session is one undo step; the field
     * calls this when it loses focus).
     */
    suspend fun breakWorkspaceEditingGroup() = actionMutex.withLock {
        undoManager.breakTypingGroup(UndoScope.Workspace)
    }

    /** Whether the workspace's newest undo step is still [operationId] (a snackbar's Undo is stale otherwise). */
    suspend fun isNewestWorkspaceStep(operationId: OperationId): Boolean = actionMutex.withLock {
        undoManager.undoGroups(UndoScope.Workspace).lastOrNull()?.entries?.any { it.sourceOperationId == operationId } == true
    }

    /** Writes [changes] as one local operation and records it for undo; false if the store rejected it. */
    private suspend fun submitLocal(changes: List<Change>, grouping: UndoGrouping): Boolean {
        when (val result = store.writer.submit(changes)) {
            is SubmitResult.Committed -> {
                ownOperationIds.add(result.operation.operationId)
                undoManager.recordLocal(UndoScope.Workspace, result.asSubmitted(), grouping)
                applyRowWrites(result)
                return true
            }
            is SubmitResult.Rejected -> {
                // A bug (§5.2): the sidebar offers only valid actions. Show the store's state again.
                println("Hiki: the store rejected $changes: ${result.rejection}")
                reloadFromStore()
                return false
            }
        }
    }

    private fun applyRowWrites(committed: SubmitResult.Committed) {
        val updated = pagesById.toMutableMap()
        for (rowWrite in committed.rowWrites) {
            val page = rowWrite.after as? Page ?: continue
            updated[page.id] = page
        }
        pagesById = updated
        publish()
    }

    private fun publish() {
        if (pagesById.isNotEmpty()) firstSyncPreview = null
        firstSyncPreview?.let { preview ->
            val projection = StoreTreeProjection(preview)
            mutableTree.value = projection.tree
            return
        }
        titlePreviews.entries.removeAll { (pageId, title) -> pagesById[pageId]?.title == title }
        val shownPages = if (titlePreviews.isEmpty()) {
            pagesById
        } else {
            pagesById.mapValues { (pageId, page) -> titlePreviews[pageId]?.let { title -> page.copy(title = title) } ?: page }
        }
        val projection = StoreTreeProjection(shownPages)
        mutableTree.value = projection.tree
        mutableTrash.value = projection.trash
        mutableCanUndo.value = undoManager.canUndo(UndoScope.Workspace)
        mutableCanRedo.value = undoManager.canRedo(UndoScope.Workspace)
    }

    private fun visibleIds(): Set<CorePageId> = Trash.visiblePageIds(pagesById)

    private fun isSelfOrAncestor(candidateAncestor: CorePageId, pageId: CorePageId): Boolean {
        var current: CorePageId? = pageId
        var steps = 0
        while (current != null && steps <= io.hiki.core.operations.OperationLimits.MAX_TREE_DEPTH) {
            if (current == candidateAncestor) return true
            current = pagesById[current]?.parentId
            steps++
        }
        return false
    }

    /** A position under [parentId] before the live sibling at [index] (`null` or past the end: last). */
    private fun insertPosition(parentId: CorePageId?, index: Int?): FractionalIndex {
        val allSiblings = pagesById.values.filter { it.parentId == parentId }.sortedWith(pageOrder)
        val liveSiblings = allSiblings.filter { !it.deleted }
        if (index == null || index >= liveSiblings.size) {
            return FractionalIndex.between(allSiblings.lastOrNull()?.position, null)
        }
        val upper = liveSiblings[index.coerceAtLeast(0)].position
        val lower = liveSiblings.getOrNull(index - 1)?.position
        // Siblings can share a position (concurrent inserts); then append rather than fail.
        if (lower != null && lower >= upper) return FractionalIndex.between(allSiblings.last().position, null)
        return FractionalIndex.between(lower, upper)
    }

    /**
     * [LocalOperationWriter] as the undo runner, noting the pages each submitted change touches (the first one is
     * shown after the undo).
     */
    private class PageRecordingRunner(
        private val writer: LocalOperationWriter,
        private val writtenPageIds: MutableList<CorePageId>,
    ) : UndoTransactionRunner {
        override suspend fun <Result> inTransaction(body: suspend (view: TreeReader, submit: UndoSubmitter) -> Result): Result =
            writer.inTransaction { view, submit ->
                body(view) { changes ->
                    submit(changes)?.also { changes.mapNotNullTo(writtenPageIds, ::touchedPageId) }
                }
            }

        private fun touchedPageId(change: Change): CorePageId? = when (change) {
            is Change.PageCreate -> change.pageId
            is Change.PageRename -> change.pageId
            is Change.PageTitleDelta -> change.pageId
            is Change.PageMove -> change.pageId
            is Change.PageDelete -> change.pageId
            is Change.PageRestore -> change.pageId
            else -> null
        }
    }

    companion object {
        /**
         * Loads every page of [store] and starts following its rebases in [scope] (sync, M3). Pages are
         * written only through the returned adapter (or the sync loop).
         *
         * The subscription to the store's events is in place before the pages are loaded: a commit or rebase landing
         * while they are read is then handled (a reload) instead of being emitted to nobody, which left the tree stale
         * until the next change. Handling an event that the load already saw only reads the pages again.
         */
        suspend fun open(
            store: HikiStore,
            pinnedPages: LocalPinnedPages,
            scope: CoroutineScope,
            undoManager: UndoManager = UndoManager(),
        ): StorePageTreeStore {
            val loaded = CompletableDeferred<StorePageTreeStore>()
            val subscribed = CompletableDeferred<Unit>()
            val subscription = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                store.writer.events.onSubscription { subscribed.complete(Unit) }.collect { event ->
                    // Events from the first load's time wait here (the shared flow buffers them) until it is done.
                    val adapter = loaded.await()
                    when (event) {
                        is StoreEvent.Rebased -> adapter.actionMutex.withLock { adapter.reloadFromStore() }
                        is StoreEvent.OperationCommitted -> adapter.actionMutex.withLock { adapter.onOperationCommitted(event) }
                    }
                }
            }
            // Never waits for long: the subscription is made before launch returns (undispatched); a cancelled scope
            // ends the subscription without it.
            subscription.invokeOnCompletion { subscribed.complete(Unit) }
            subscribed.await()
            val adapter = try {
                StorePageTreeStore(store, undoManager, pinnedPages, store.loadAllPages())
            } catch (failure: Throwable) {
                subscription.cancel()
                throw failure
            }
            loaded.complete(adapter)
            return adapter
        }
    }
}
