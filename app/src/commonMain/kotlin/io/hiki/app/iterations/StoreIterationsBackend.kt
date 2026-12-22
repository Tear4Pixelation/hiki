package io.hiki.app.iterations

import io.hiki.app.editor.PageEditing
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessPolicy
import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.iterations.ChangeCounts
import io.hiki.core.iterations.IterationApi
import io.hiki.core.iterations.IterationDiff
import io.hiki.core.iterations.IterationId
import io.hiki.core.iterations.IterationKind
import io.hiki.core.iterations.IterationLimits
import io.hiki.core.iterations.IterationRestore
import io.hiki.core.iterations.PageDiff
import io.hiki.core.iterations.Snapshot
import io.hiki.core.iterations.SnapshotCapture
import io.hiki.core.iterations.SnapshotObjects
import io.hiki.core.model.EntityKind
import io.hiki.core.model.PageId
import io.hiki.core.model.PageIterationRow
import io.hiki.core.model.newUuidV7
import io.hiki.core.model.pageOrder
import io.hiki.core.operations.Change
import io.hiki.core.operations.OperationLimits
import io.hiki.core.operations.RejectionReason
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.StoreEvent
import io.hiki.storage.SubmitResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The iterations of one open workspace over the device's local store (docs/iterations.md, iterations-api.md §2).
 *
 * - The list is the synced `page_iterations` rows; a row the server hasn't captured yet (in the outbox, or sent but
 *   not fed back) is [IterationState.Waiting].
 * - Snapshots are fetched on demand from the workspace's HTTP API ([fetch]) and cached in `iteration_cache` (LRU,
 *   [CACHE_BYTES]); a cached one works offline.
 * - Every write is an ordinary operation through the store's writer: saves queue offline like any edit.
 * - A page restore saves "Before restoring" first (its own operation, the writer requires it), then writes the plan as
 *   ONE undo group "Restore iteration" in the page's undo scope ([PageEditing.submitAsOneUndoStep]).
 *
 * [author] is the signed-in person; [authorOf] names any author for the list. [fetch] runs a GET of a workspace path
 * (null: not available, e.g. local only or 404); it throws when offline. [online] says whether the device is connected.
 */
class StoreIterationsBackend(
    private val store: SqliteHikiStore,
    private val editing: PageEditing,
    private val author: CommentAuthorRef,
    private val authorOf: suspend (CommentAuthorRef) -> IterationAuthor,
    private val accessPolicy: suspend () -> AccessPolicy?,
    private val fetch: suspend (path: (workspaceId: String) -> String) -> String?,
    private val online: () -> Boolean,
    private val nowMillis: () -> Long,
    private val linkBase: String = "hiki:page/",
    /**
     * The device's own view engine as a frozen-row source ([localFrozenRows] over the session's database engine): the
     * Now row then shows row changes since the latest iteration from local data, offline too. Null: the latest
     * iteration's rows stand in (row changes only from the server's diff when online).
     */
    private val localRows: (() -> SnapshotCapture.FrozenRowSource?)? = null,
) : IterationsBackend {
    /** Saves the server refused, until dismissed (their rows are gone after the rebase). */
    private val failed = HashMap<IterationId, Pair<IterationEntry, String>>()
    private val failedLock = Mutex()

    /** Set once the server answered 404 for an iteration it should have: it has no iterations API. */
    private var serverWithoutIterations = false

    override fun iterations(pageId: PageId): Flow<IterationList> = channelFlow {
        val wake = Channel<Unit>(Channel.CONFLATED)
        launch { store.writer.events.collect { event -> if (concernsIterations(event)) wake.trySend(Unit) } }
        send(list(pageId))
        for (signal in wake) send(list(pageId))
    }.conflate()

    override fun now(pageId: PageId): Flow<NowState> = channelFlow {
        val wake = Channel<Unit>(Channel.CONFLATED)
        launch { store.writer.events.collect { wake.trySend(Unit) } }
        send(nowState(pageId))
        for (signal in wake) {
            kotlinx.coroutines.delay(NOW_DEBOUNCE_MILLIS)
            send(nowState(pageId))
        }
    }.conflate()

    override val events: Flow<IterationEvent> = channelFlow {
        val captured = HashMap<IterationId, Boolean>()
        store.writer.events.collect { event ->
            for (id in iterationIdsOf(event)) {
                val row = store.stateView.pageIteration(id)
                val wasCaptured = captured[id]
                when {
                    row == null -> Unit
                    row.deleted -> send(IterationEvent.Deleted(row.pageId, id))
                    row.captured && wasCaptured == false -> send(IterationEvent.Saved(row.pageId, id))
                    else -> send(IterationEvent.Changed(row.pageId, id))
                }
                if (row != null) captured[id] = row.captured
            }
        }
    }

    override suspend fun save(pageId: PageId, message: String): IterationCall<IterationId> {
        val normalized = IterationLimits.normalizeMessage(message)
            ?: return IterationCall.Refused("Write a message of at most ${IterationLimits.MAX_MESSAGE_LENGTH} characters.", RefusalReason.InvalidMessage)
        if (!rightsOf(pageId).canEdit) return IterationCall.Refused(NO_EDIT, RefusalReason.NoAccess)
        if (liveRows(pageId).size >= IterationLimits.MAX_ITERATIONS_PER_PAGE) {
            return IterationCall.Refused("This page has ${IterationLimits.MAX_ITERATIONS_PER_PAGE} iterations. Delete some to save more.", RefusalReason.TooMany)
        }
        // The page's pending typing goes first, so the iteration includes it.
        editing.flush()
        val id = IterationId(newUuidV7())
        return when (val result = store.writer.submit(listOf(Change.PageSaveIteration(pageId, id, normalized, author)))) {
            is SubmitResult.Committed -> IterationCall.Ok(id)
            is SubmitResult.Rejected -> IterationCall.Refused(refusalText(result.rejection.reason))
            else -> IterationCall.Refused("Couldn't save the iteration.")
        }
    }

    override suspend fun read(pageId: PageId, id: IterationId): IterationCall<IterationView> {
        val row = store.stateView.pageIteration(id)?.takeIf { !it.deleted && it.pageId == pageId }
            ?: return IterationCall.Refused("This iteration was deleted.", RefusalReason.NotFound)
        val snapshot = when (val loaded = snapshotOf(row)) {
            is IterationCall.Ok -> loaded.value
            is IterationCall.Refused -> return loaded
        }
        val rows = liveRows(pageId)
        val entry = entryOf(row, rows, rightsOf(pageId), store.cachedIterationIds(pageId))
        return IterationCall.Ok(IterationView(entry, snapshot, hiddenCount = snapshot.databases.sumOf { it.rowsHidden }))
    }

    override suspend fun diff(pageId: PageId, from: IterationRef, to: IterationRef): IterationCall<IterationComparison> {
        val old = when (val loaded = sideOf(pageId, from)) {
            is IterationCall.Ok -> loaded.value
            is IterationCall.Refused -> return loaded
        }
        val new = when (val loaded = sideOf(pageId, to)) {
            is IterationCall.Ok -> loaded.value
            is IterationCall.Refused -> return loaded
        }
        return IterationCall.Ok(IterationComparison(from, to, IterationDiff.diff(old, new)))
    }

    override suspend fun restore(pageId: PageId, id: IterationId, target: RestoreTarget): IterationCall<RestoreResult> {
        if (!rightsOf(pageId).canEdit) return IterationCall.Refused(NO_EDIT, RefusalReason.NoAccess)
        val row = store.stateView.pageIteration(id)?.takeIf { !it.deleted && it.pageId == pageId }
            ?: return IterationCall.Refused("This iteration was deleted.", RefusalReason.NotFound)
        val snapshot = when (val loaded = snapshotOf(row)) {
            is IterationCall.Ok -> loaded.value
            is IterationCall.Refused -> return loaded
        }
        editing.flush()
        val policy = accessPolicy()
        val reader = store.stateView
        var rowsSkipped = 0
        val plan = when (target) {
            is RestoreTarget.Page -> {
                val pagePlan = IterationRestore.plan(snapshot, reader)
                if (!target.rowValues) {
                    pagePlan
                } else {
                    val rowChanges = ArrayList<Change>()
                    for (database in snapshot.databases) {
                        for (frozen in database.rows) {
                            if (policy != null && !policy.canEditPropertyValues(frozen.pageId)) {
                                rowsSkipped++
                                continue
                            }
                            rowChanges += IterationRestore.planRowValues(frozen, database.columns, reader) { column -> SnapshotCapture.columnPath(column.key, reader) }.changes
                        }
                    }
                    IterationRestore.Plan(pagePlan.changes + rowChanges)
                }
            }
            is RestoreTarget.Block -> IterationRestore.planBlock(snapshot, target.blockId, reader)
            is RestoreTarget.Property -> IterationRestore.planProperty(snapshot, target.path, reader)
            is RestoreTarget.Row -> {
                val database = snapshot.databases.firstOrNull { it.blockId == target.databaseBlockId }
                val frozen = database?.rows?.firstOrNull { it.pageId == target.rowPageId }
                    ?: return IterationCall.Refused("That row isn't in this iteration.", RefusalReason.NotFound)
                if (policy != null && !policy.canEditPropertyValues(frozen.pageId)) return IterationCall.Refused(NO_EDIT, RefusalReason.NoAccess)
                restoreRow(frozen, database.columns)
            }
        }
        // Values the caller can't edit (or see) are never written: a redacted snapshot must not clear them.
        val changes = if (policy == null || policy.canEditPropertyValues(pageId)) {
            plan.changes
        } else {
            plan.changes.filter { it !is Change.ValueSet && it !is Change.ValueDelete && it !is Change.PageAddType && it !is Change.PageRemoveType }
        }
        if (changes.isEmpty()) {
            return IterationCall.Ok(RestoreResult(pageId, id, row.message, beforeRestore = null, changed = false, rowsSkipped = rowsSkipped, undoToken = pageId.value))
        }
        var beforeId: IterationId? = null
        if (target is RestoreTarget.Page) {
            val before = IterationId(newUuidV7())
            val save = Change.PageSaveIteration(
                pageId, before, IterationLimits.beforeRestoringMessage(row.message), author, IterationKind.BeforeRestore, restoredFrom = id,
            )
            when (val saved = store.writer.submit(listOf(save))) {
                is SubmitResult.Committed -> beforeId = before
                is SubmitResult.Rejected -> return IterationCall.Refused(refusalText(saved.rejection.reason))
                else -> return IterationCall.Refused("Couldn't restore.")
            }
        }
        val results = editing.submitAsOneUndoStep(pageId, changes.chunked(OperationLimits.MAX_CHANGES_PER_OPERATION), RESTORE_LABEL)
        val refused = results.lastOrNull() as? SubmitResult.Rejected
        if (refused != null) return IterationCall.Refused(refusalText(refused.rejection.reason))
        val result = RestoreResult(pageId, id, row.message, beforeRestore = beforeId, changed = true, rowsSkipped = rowsSkipped, undoToken = pageId.value)
        return IterationCall.Ok(result)
    }

    /** A changed row: its stored values; a removed row: out of the trash, else a new page with its title and values. */
    private suspend fun restoreRow(frozen: io.hiki.core.iterations.SnapshotRow, columns: List<io.hiki.core.iterations.SnapshotColumn>): IterationRestore.Plan {
        val reader = store.stateView
        val page = reader.page(frozen.pageId)
        val valuePlan = IterationRestore.planRowValues(frozen, columns, reader) { column -> SnapshotCapture.columnPath(column.key, reader) }
        return when {
            page == null -> IterationRestore.Plan(emptyList(), rowsSkipped = 1)
            page.deleted -> IterationRestore.Plan(listOf(Change.PageRestore(frozen.pageId)) + valuePlan.changes)
            else -> valuePlan
        }
    }

    override suspend fun undoRestore(result: RestoreResult): IterationCall<Unit> =
        if (editing.undoNewest(PageId(result.undoToken))) IterationCall.Ok(Unit) else IterationCall.Refused("Couldn't undo the restore: the page changed since.")

    override suspend fun copyToNewPage(pageId: PageId, id: IterationId): IterationCall<PageId> {
        val row = store.stateView.pageIteration(id)?.takeIf { !it.deleted && it.pageId == pageId }
            ?: return IterationCall.Refused("This iteration was deleted.", RefusalReason.NotFound)
        val snapshot = when (val loaded = snapshotOf(row)) {
            is IterationCall.Ok -> loaded.value
            is IterationCall.Refused -> return loaded
        }
        val reader = store.stateView
        val page = reader.page(pageId) ?: return IterationCall.Refused("This page was deleted.", RefusalReason.NotFound)
        val policy = accessPolicy()
        val parentId = page.parentId
        if (policy != null && parentId != null && !policy.canEdit(parentId)) return IterationCall.Refused("You can't add pages here.", RefusalReason.NoAccess)
        val siblings = store.loadAllPages().filter { it.parentId == parentId && !it.deleted }.sortedWith(pageOrder)
        val next = siblings.getOrNull(siblings.indexOfFirst { it.id == pageId } + 1)
        val position = FractionalIndex.between(page.position, next?.position)
        val newPageId = PageId.generate()
        val title = "${snapshot.title.ifBlank { "Untitled" }} (${row.message})"
        val plan = IterationRestore.planCopy(snapshot, reader, newPageId, parentId, position, title)
        // The new page in one operation where it fits; the rest follow.
        for (chunk in plan.changes.chunked(OperationLimits.MAX_CHANGES_PER_OPERATION)) {
            when (val result = store.writer.submit(chunk)) {
                is SubmitResult.Committed -> Unit
                is SubmitResult.Rejected -> return IterationCall.Refused(refusalText(result.rejection.reason))
                else -> return IterationCall.Refused("Couldn't copy the iteration.")
            }
        }
        return IterationCall.Ok(newPageId)
    }

    override suspend fun editMessage(id: IterationId, message: String): IterationCall<Unit> {
        val normalized = IterationLimits.normalizeMessage(message)
            ?: return IterationCall.Refused("Write a message of at most ${IterationLimits.MAX_MESSAGE_LENGTH} characters.", RefusalReason.InvalidMessage)
        return submit(Change.IterationEdit(id, normalized, author))
    }

    override suspend fun delete(id: IterationId): IterationCall<Unit> {
        val row = store.stateView.pageIteration(id) ?: return IterationCall.Refused("This iteration was deleted.", RefusalReason.NotFound)
        if (row.published) return IterationCall.Refused("Delete the published version first.")
        return submit(Change.IterationDelete(id, author))
    }

    override suspend fun setKept(id: IterationId, kept: Boolean): IterationCall<Unit> = submit(Change.IterationKeep(id, kept))

    /**
     * A Waiting row's "Don't save". The outbox keeps every operation in order (no removal of one), so the save is
     * followed by its delete: the row disappears now and the server never shows it in the list.
     */
    override suspend fun cancelPending(id: IterationId): IterationCall<Unit> {
        val row = store.stateView.pageIteration(id) ?: return IterationCall.Refused("This iteration was deleted.", RefusalReason.NotFound)
        if (row.captured) return IterationCall.Refused("It is already saved; delete it instead.")
        return submit(Change.IterationDelete(id, author))
    }

    override suspend fun dismissFailed(id: IterationId) {
        failedLock.withLock { failed.remove(id) }
    }

    override fun link(pageId: PageId, id: IterationId): String = "$linkBase${pageId.value}?iteration=${id.value}"

    // ------------------------------------------------------------------------------------------------ internals

    private suspend fun submit(change: Change): IterationCall<Unit> = when (val result = store.writer.submit(listOf(change))) {
        is SubmitResult.Committed -> IterationCall.Ok(Unit)
        is SubmitResult.Rejected -> IterationCall.Refused(refusalText(result.rejection.reason))
        else -> IterationCall.Refused("Couldn't save the change.")
    }

    private suspend fun liveRows(pageId: PageId): List<PageIterationRow> = store.stateView.pageIterationsOfPage(pageId).filter { !it.deleted }

    private suspend fun list(pageId: PageId): IterationList {
        val rows = liveRows(pageId)
        val rights = rightsOf(pageId)
        val cached = store.cachedIterationIds(pageId)
        val entries = rows.map { entryOf(it, rows, rights, cached) } + failedLock.withLock { failed.values.filter { it.first.pageId == pageId }.map { it.first } }
        val sorted = entries.sortedWith(
            compareByDescending<IterationEntry> { it.state !is IterationState.Saved }.thenByDescending { it.createdAt },
        )
        return IterationList(
            pageId = pageId,
            entries = sorted,
            totalBytes = rows.sumOf { it.uniqueBytes },
            rights = rights,
            availability = if (serverWithoutIterations) IterationsAvailability.NeedsNewerServer else IterationsAvailability.Available,
            online = online(),
        )
    }

    private suspend fun entryOf(row: PageIterationRow, rows: List<PageIterationRow>, rights: IterationRights, cached: Set<String>): IterationEntry {
        val mine = row.author == author
        return IterationEntry(
            id = row.id,
            pageId = row.pageId,
            message = row.message,
            body = row.body,
            kind = row.kind,
            author = authorOf(row.author),
            createdAt = row.createdAt,
            counts = ChangeCounts(row.changed, row.added, row.removed),
            byteSize = row.byteSize,
            kept = row.keep,
            expiresAt = if (row.automatic && !row.keep) row.retentionFrom + RETENTION_MILLIS else null,
            unpublished = row.unpublishedAt != null,
            restoredFrom = row.restoredFrom,
            restoredFromMessage = row.restoredFrom?.let { from -> rows.firstOrNull { it.id == from }?.message },
            movedFrom = row.movedFrom,
            state = if (row.captured) IterationState.Saved else IterationState.Waiting,
            availableOffline = row.id.value in cached,
            canEditMessage = rights.canView && (mine || rights.fullAccess),
            canDelete = !row.published && rights.canView && (mine || rights.fullAccess),
        )
    }

    private suspend fun rightsOf(pageId: PageId): IterationRights {
        val level = accessPolicy()?.level(pageId) ?: AccessLevel.Full
        return IterationRights(canView = level >= AccessLevel.View, canEdit = level >= AccessLevel.Edit, fullAccess = level >= AccessLevel.Full)
    }

    private suspend fun nowState(pageId: PageId): NowState {
        val rows = liveRows(pageId)
        if (rows.isEmpty()) return NowState.NoIterations
        val latest = rows.filter { it.captured }.maxByOrNull { it.atSequence } ?: return NowState.Loading
        val entry = entryOf(latest, rows, rightsOf(pageId), store.cachedIterationIds(pageId))
        val old = (snapshotOf(latest) as? IterationCall.Ok)?.value ?: return NowState.Unavailable(entry)
        val now = currentOf(pageId, old) ?: return NowState.Loading
        return NowState.Changes(entry, IterationDiff.diff(old, now))
    }

    /**
     * This device's current state of the page. Frozen rows are the server's to evaluate: the device's capture keeps
     * [reference]'s rows, so the Now row counts the page's own changes (an online comparison with an iteration fetches
     * the server's rows, [sideOf]).
     */
    private suspend fun currentOf(pageId: PageId, reference: Snapshot?): Snapshot? {
        localRows?.invoke()?.let { rows ->
            return SnapshotCapture.capture(store.stateView, pageId, capturedAt = nowMillis(), rows = rows)
        }
        val captured = SnapshotCapture.capture(store.stateView, pageId, capturedAt = nowMillis()) ?: return null
        val frozen = reference?.databases.orEmpty().associateBy { it.blockId }
        return captured.copy(databases = captured.databases.map { frozen[it.blockId] ?: it })
    }

    private suspend fun sideOf(pageId: PageId, ref: IterationRef): IterationCall<Snapshot> = when (ref) {
        is IterationRef.Of -> {
            val row = store.stateView.pageIteration(ref.id)?.takeIf { !it.deleted && it.pageId == pageId }
            if (row == null) IterationCall.Refused("This iteration was deleted.", RefusalReason.NotFound) else snapshotOf(row)
        }
        IterationRef.Now -> {
            val online = if (localRows?.invoke() != null) null else onlineNow(pageId)
            val current = currentOf(pageId, null)
            when {
                current == null -> IterationCall.Refused("This page was deleted.", RefusalReason.NotFound)
                online != null -> IterationCall.Ok(current.copy(databases = online.databases))
                else -> {
                    // Offline: keep the newest cached iteration's rows (row changes since are not known here).
                    val latest = liveRows(pageId).filter { it.captured }.maxByOrNull { it.atSequence }
                    val reference = latest?.let { (snapshotOf(it) as? IterationCall.Ok)?.value }
                    IterationCall.Ok(currentOf(pageId, reference) ?: current)
                }
            }
        }
    }

    /** The server's "now" of the page as this reader (its frozen rows), when online; null otherwise. */
    private suspend fun onlineNow(pageId: PageId): Snapshot? {
        if (!online()) return null
        val latest = liveRows(pageId).filter { it.captured }.maxByOrNull { it.atSequence } ?: return null
        val text = try {
            fetch { workspaceId -> IterationApi.diffPath(workspaceId, pageId, latest.id, null) }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            null
        } ?: return null
        val diff = runCatching { SnapshotObjects.json.decodeFromString(PageDiff.serializer(), text) }.getOrNull() ?: return null
        val old = (snapshotOf(latest) as? IterationCall.Ok)?.value ?: return null
        // Rebuild the server's rows from latest → now: the rows of [old] with the diff's row changes applied.
        val databases = old.databases.map { database ->
            val changes = diff.databases.firstOrNull { it.blockId == database.blockId } ?: return@map database
            val removed = changes.rows.filterIsInstance<io.hiki.core.iterations.RowDiff.Removed>().map { it.pageId }.toSet()
            val changed = changes.rows.filterIsInstance<io.hiki.core.iterations.RowDiff.Changed>().associate { it.pageId to it.new }
            val added = changes.rows.filterIsInstance<io.hiki.core.iterations.RowDiff.Added>().map { it.row }
            database.copy(rows = database.rows.filter { it.pageId !in removed }.map { changed[it.pageId] ?: it } + added)
        }
        return old.copy(databases = databases)
    }

    /** [row]'s snapshot: from the cache, else fetched and cached. */
    private suspend fun snapshotOf(row: PageIterationRow): IterationCall<Snapshot> {
        val hash = row.manifestHash ?: return IterationCall.Refused("Waiting to sync: the iteration isn't saved on the server yet.", RefusalReason.Offline)
        store.cachedIteration(row.id.value, hash, nowMillis())?.let { text ->
            SnapshotObjects.decodeSnapshot(text)?.let { return IterationCall.Ok(it) }
        }
        if (!online()) return IterationCall.Refused("Connect to view this iteration.", RefusalReason.Offline)
        val text = try {
            fetch { workspaceId -> IterationApi.snapshotPath(workspaceId, row.pageId, row.id) }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            return IterationCall.Refused("Connect to view this iteration.", RefusalReason.Offline)
        }
        if (text == null) {
            serverWithoutIterations = !serverHasIterations(row.pageId)
            return if (serverWithoutIterations) {
                IterationCall.Refused("The server needs an update for iterations.", RefusalReason.NeedsNewerServer)
            } else {
                IterationCall.Refused("This iteration isn't available.", RefusalReason.NotFound)
            }
        }
        val snapshot = SnapshotObjects.decodeSnapshot(text) ?: return IterationCall.Refused("This iteration couldn't be read.")
        store.cacheIteration(row.id.value, row.pageId, hash, text, nowMillis(), CACHE_BYTES)
        return IterationCall.Ok(snapshot)
    }

    /** A 404 on a snapshot: does the server have the list route at all (an older one answers 404 there too)? */
    private suspend fun serverHasIterations(pageId: PageId): Boolean = try {
        fetch { workspaceId -> IterationApi.listPath(workspaceId, pageId) } != null
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Exception) {
        true
    }

    private fun concernsIterations(event: StoreEvent): Boolean = when (event) {
        is StoreEvent.OperationCommitted -> event.rowWrites.any { it.entityKind == EntityKind.PageIteration }
        is StoreEvent.Rebased -> event.touched?.keys?.any { it.entityKind == EntityKind.PageIteration } ?: true
        else -> true
    }

    private fun iterationIdsOf(event: StoreEvent): List<IterationId> = when (event) {
        is StoreEvent.OperationCommitted -> event.rowWrites.filter { it.entityKind == EntityKind.PageIteration }.map { IterationId(it.entityId) }
        is StoreEvent.Rebased -> event.touched?.keys?.filter { it.entityKind == EntityKind.PageIteration }?.map { IterationId(it.entityId) }.orEmpty()
        else -> emptyList()
    }

    private fun refusalText(reason: RejectionReason): String = when (reason) {
        RejectionReason.ReadOnly -> NO_EDIT
        RejectionReason.NotFound -> "This iteration or page no longer exists."
        else -> "The change was refused."
    }

    companion object {
        /** The device's view engine as a frozen-row source (§4 "Now"): every live view of a database block, merged. */
        fun localFrozenRows(store: SqliteHikiStore, engine: io.hiki.storage.databases.DatabaseEngine): SnapshotCapture.FrozenRowSource =
            io.hiki.core.iterations.ViewFrozenRows(
                reader = store.stateView,
                evaluate = { request -> engine.evaluate(request) },
                titleOf = { pageId -> store.stateView.page(pageId)?.title?.ifBlank { "Untitled" } ?: "(unavailable page)" },
            )

        /** The undo group's label (docs/iterations.md §9). */
        const val RESTORE_LABEL = "Restore iteration"

        /** The snapshot cache's size on a device (§7.4). */
        const val CACHE_BYTES: Long = 50L * 1024 * 1024

        private const val NOW_DEBOUNCE_MILLIS = 400L
        private const val RETENTION_MILLIS: Long = IterationLimits.AUTOMATIC_RETENTION_DAYS * 24L * 60 * 60 * 1000
        private const val NO_EDIT = "You can't edit this page."
    }
}
