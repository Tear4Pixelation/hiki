package io.hiki.app.iterations

import io.hiki.app.editor.PageEditorState
import io.hiki.core.iterations.BlockDiff
import io.hiki.core.iterations.CellDiff
import io.hiki.core.iterations.ChangeCounts
import io.hiki.core.iterations.DatabaseDiff
import io.hiki.core.iterations.DiffSummary
import io.hiki.core.iterations.IterationId
import io.hiki.core.iterations.IterationKind
import io.hiki.core.iterations.IterationLimits
import io.hiki.core.iterations.PageDiff
import io.hiki.core.iterations.PropertyDiff
import io.hiki.core.iterations.RemovedReason
import io.hiki.core.iterations.RowDiff
import io.hiki.core.iterations.Snapshot
import io.hiki.core.iterations.SnapshotBlock
import io.hiki.core.iterations.SnapshotCell
import io.hiki.core.iterations.SnapshotColumn
import io.hiki.core.iterations.SnapshotDatabase
import io.hiki.core.iterations.SnapshotProperty
import io.hiki.core.iterations.SnapshotRow
import io.hiki.core.iterations.TextDiff
import io.hiki.core.iterations.WordSpan
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.SubmitResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Tests: an in-memory [IterationsBackend] with made-up history (the UI tests' and screenshots' fixture; the app uses
 * `StoreIterationsBackend`). Every page gets five iterations the first time it is
 * asked for, derived from its live blocks (a word changed, a block added since, an older outline), with made-up
 * properties (Status, Owner, Due) and, for each database block, a made-up "Checklist" table. Saves capture the live
 * blocks; block and title restores write through the open page's editor (one undo step); property and row restores
 * change only the made-up values. Nothing reaches a server and nothing survives a restart.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class FakeIterationsBackend(
    private val scope: CoroutineScope,
    /** The page's live blocks (the store's, after the editor's pending text is written). */
    private val liveBlocks: suspend (PageId) -> List<Block>,
    private val liveTitle: (PageId) -> String?,
    /** The open page's editor, for restores (null: block restores refuse). */
    private val liveEditor: (PageId) -> PageEditorState? = { null },
    /** Notices of the page having changed (the Now row follows them). */
    private val liveChanges: (PageId) -> Flow<Unit> = { emptyFlow() },
    private val nowMillis: () -> Long,
    private val author: IterationAuthor = IterationAuthor("me", "You"),
    /** False: pages start without iterations (tests that add their own). */
    private val seedHistory: Boolean = true,
) : IterationsBackend {
    private class Entry(val entry: IterationEntry, val snapshot: Snapshot?, val setup: List<String> = emptyList())

    private val pages = HashMap<PageId, MutableStateFlow<List<Entry>>>()
    private val nowProperties = HashMap<PageId, List<SnapshotProperty>>()
    private val nowTables = HashMap<PageId, MutableMap<BlockId, SnapshotDatabase>>()
    private val nowTicks = HashMap<PageId, MutableStateFlow<Int>>()
    private val undos = HashMap<String, suspend () -> Unit>()
    private val seeding = Mutex()
    private val seeded = HashSet<PageId>()
    private var nextId = 1

    /** Debug and tests: offline (saves wait, uncached rows dim). Going online sends the waiting ones. */
    val online = MutableStateFlow(true)

    /** Debug and tests: a server without iterations. */
    val availability = MutableStateFlow(IterationsAvailability.Available)

    /** Debug and tests: the caller's rights. */
    val rights = MutableStateFlow(IterationRights(canView = true, canEdit = true, fullAccess = true))

    private val mutableEvents = MutableSharedFlow<IterationEvent>(extraBufferCapacity = 16)
    override val events: SharedFlow<IterationEvent> get() = mutableEvents

    init {
        scope.launch {
            online.collect { isOnline -> if (isOnline) sendWaiting() }
        }
    }

    private fun sendWaiting() {
        for ((pageId, flowOfPage) in pages) {
            flowOfPage.value = flowOfPage.value.map { item ->
                if (item.entry.state == IterationState.Waiting) {
                    mutableEvents.tryEmit(IterationEvent.Saved(pageId, item.entry.id))
                    Entry(item.entry.copy(state = IterationState.Saved), item.snapshot, item.setup)
                } else {
                    item
                }
            }
        }
    }

    /** Tests: puts an entry with [snapshot] at the top of its page's list. */
    fun add(entry: IterationEntry, snapshot: Snapshot?, setup: List<String> = emptyList()) {
        val flowOfPage = entries(entry.pageId)
        flowOfPage.value = listOf(Entry(entry, snapshot, setup)) + flowOfPage.value
    }

    /** Tests: the made-up "now" values of [pageId]. */
    fun setNowExtras(pageId: PageId, properties: List<SnapshotProperty>, databases: List<SnapshotDatabase>) {
        nowProperties[pageId] = properties
        nowTables[pageId] = databases.associateBy { it.blockId }.toMutableMap()
        tick(pageId)
    }

    private fun entries(pageId: PageId): MutableStateFlow<List<Entry>> = pages.getOrPut(pageId) { MutableStateFlow(emptyList()) }

    private fun ticks(pageId: PageId): MutableStateFlow<Int> = nowTicks.getOrPut(pageId) { MutableStateFlow(0) }

    private fun tick(pageId: PageId) {
        ticks(pageId).value++
    }

    override fun iterations(pageId: PageId): Flow<IterationList> = flow {
        ensureSeeded(pageId)
        emitAll(
            combine(entries(pageId), online, availability, rights) { list, isOnline, available, caller ->
                IterationList(
                    pageId = pageId,
                    entries = list.map { item -> item.entry.copy(availableOffline = item.entry.availableOffline) },
                    totalBytes = list.sumOf { it.entry.byteSize },
                    rights = caller,
                    availability = available,
                    online = isOnline,
                )
            },
        )
    }

    override fun now(pageId: PageId): Flow<NowState> = flow {
        ensureSeeded(pageId)
        val changes = merge(liveChanges(pageId).onStart { emit(Unit) }, ticks(pageId).transformLatest { emit(Unit) })
        emitAll(
            combine(entries(pageId), changes) { list, _ -> list }.transformLatest { list ->
                val since = list.firstOrNull { it.entry.state == IterationState.Saved }
                when {
                    since == null -> emit(NowState.NoIterations)
                    since.snapshot == null -> emit(NowState.Loading)
                    !since.entry.availableOffline && !online.value -> emit(NowState.Unavailable(since.entry))
                    else -> emit(NowState.Changes(since.entry, FakeDiff.diff(since.snapshot, capture(pageId), since.setup, goneOf(pageId))))
                }
            },
        )
    }

    private suspend fun capture(pageId: PageId): Snapshot {
        val visible = liveBlocks(pageId).filter { !it.deleted }
        val tables = nowTables.getOrPut(pageId) { HashMap() }
        for (block in visible) {
            if (io.hiki.app.databases.DatabaseBlockText.matches(block.text) && block.id !in tables) tables[block.id] = DemoData.nowTable(block.id)
        }
        return Snapshot(
            pageId = pageId,
            title = liveTitle(pageId).orEmpty(),
            properties = nowProperties.getOrPut(pageId) { DemoData.nowProperties },
            blocks = visible.map { SnapshotBlock(it.id, it.text, it.canvas) },
            databases = visible.mapNotNull { block -> tables[block.id] },
            capturedAt = nowMillis(),
        )
    }

    private fun goneOf(pageId: PageId): Map<PageId, RemovedReason> =
        if (nowTables[pageId]?.values?.any { table -> table.rows.any { it.pageId == DemoData.trashedRow } } == true) emptyMap() else mapOf(DemoData.trashedRow to RemovedReason.InTrash)

    override suspend fun save(pageId: PageId, message: String): IterationCall<IterationId> {
        val normalized = IterationLimits.normalizeMessage(message) ?: return IterationCall.Refused("Type a message to save this iteration.", RefusalReason.InvalidMessage)
        if (availability.value == IterationsAvailability.NeedsNewerServer) return IterationCall.Refused("Iterations need a newer server.", RefusalReason.NeedsNewerServer)
        if (!rights.value.canEdit) return IterationCall.Refused("You can’t edit this page.", RefusalReason.NoAccess)
        return IterationCall.Ok(saveEntry(pageId, normalized, IterationKind.Manual))
    }

    private suspend fun saveEntry(pageId: PageId, message: String, kind: IterationKind): IterationId {
        ensureSeeded(pageId)
        val id = IterationId("fake-${nextId++}")
        val snapshot = capture(pageId)
        val flowOfPage = entries(pageId)
        val previous = flowOfPage.value.firstOrNull { it.snapshot != null }
        val counts = previous?.snapshot?.let { FakeDiff.diff(it, snapshot, previous.setup, emptyMap()).summary.counts } ?: ChangeCounts(added = snapshot.blocks.size)
        val waiting = !online.value
        val entry = IterationEntry(
            id = id, pageId = pageId, message = message, kind = kind, author = author, createdAt = nowMillis(),
            counts = if (waiting) ChangeCounts() else counts, byteSize = 1_400,
            state = if (waiting) IterationState.Waiting else IterationState.Saved,
            availableOffline = true, canEditMessage = true, canDelete = true,
        )
        flowOfPage.value = listOf(Entry(entry, snapshot)) + flowOfPage.value
        if (!waiting) mutableEvents.tryEmit(IterationEvent.Saved(pageId, id))
        return id
    }

    private fun find(id: IterationId): Pair<PageId, Entry>? {
        for ((pageId, flowOfPage) in pages) flowOfPage.value.firstOrNull { it.entry.id == id }?.let { return pageId to it }
        return null
    }

    override suspend fun read(pageId: PageId, id: IterationId): IterationCall<IterationView> {
        val (_, item) = find(id) ?: return IterationCall.Refused("This iteration was deleted.", RefusalReason.NotFound)
        if (!item.entry.availableOffline && !online.value) return IterationCall.Refused("Connect to view this iteration.", RefusalReason.Offline)
        val snapshot = item.snapshot ?: return IterationCall.Refused("This iteration is still being saved.", RefusalReason.Other)
        return IterationCall.Ok(IterationView(item.entry, snapshot))
    }

    private suspend fun snapshotOf(pageId: PageId, ref: IterationRef): Pair<Snapshot, Entry?>? = when (ref) {
        IterationRef.Now -> capture(pageId) to null
        is IterationRef.Of -> find(ref.id)?.second?.let { item -> item.snapshot?.let { it to item } }
    }

    override suspend fun diff(pageId: PageId, from: IterationRef, to: IterationRef): IterationCall<IterationComparison> {
        for (ref in listOf(from, to)) {
            if (ref is IterationRef.Of) {
                val item = find(ref.id)?.second ?: return IterationCall.Refused("This iteration was deleted.", RefusalReason.NotFound)
                if (!item.entry.availableOffline && !online.value) return IterationCall.Refused("Connect to compare with this iteration.", RefusalReason.Offline)
            }
        }
        val (old, oldEntry) = snapshotOf(pageId, from) ?: return IterationCall.Refused("This iteration is still being saved.")
        val (new, newEntry) = snapshotOf(pageId, to) ?: return IterationCall.Refused("This iteration is still being saved.")
        // The made-up setup change shows from older iterations to newer ones (it has no snapshot field to compare).
        val setup = if (newEntry == null) oldEntry?.setup.orEmpty() else oldEntry?.setup.orEmpty() - newEntry.setup.toSet()
        return IterationCall.Ok(IterationComparison(from, to, FakeDiff.diff(old, new, setup, if (to == IterationRef.Now) goneOf(pageId) else emptyMap())))
    }

    override suspend fun restore(pageId: PageId, id: IterationId, target: RestoreTarget): IterationCall<RestoreResult> {
        if (!rights.value.canEdit) return IterationCall.Refused("You can’t edit this page.", RefusalReason.NoAccess)
        if (availability.value == IterationsAvailability.NeedsNewerServer) return IterationCall.Refused("Iterations need a newer server.", RefusalReason.NeedsNewerServer)
        val (_, item) = find(id) ?: return IterationCall.Refused("This iteration was deleted.", RefusalReason.NotFound)
        val old = item.snapshot ?: return IterationCall.Refused("This iteration is still being saved.")
        if (!item.entry.availableOffline && !online.value) return IterationCall.Refused("Connect to restore this iteration.", RefusalReason.Offline)
        val editor = liveEditor(pageId)
        editor?.flush()
        val propertiesBefore = nowProperties[pageId] ?: DemoData.nowProperties
        val tablesBefore = nowTables[pageId]?.toMap().orEmpty()
        var beforeRestore: IterationId? = null
        var submitted: kotlinx.coroutines.Deferred<SubmitResult>? = null
        when (target) {
            is RestoreTarget.Page -> {
                beforeRestore = saveEntry(pageId, IterationLimits.beforeRestoringMessage(item.entry.message), IterationKind.BeforeRestore)
                nowProperties[pageId] = old.properties.filterNot { it.computed } + propertiesBefore.filter { it.computed }
                if (target.rowValues) old.databases.forEach { restoreRows(pageId, it, null) }
                if (editor != null) {
                    var previous: FractionalIndex? = null
                    val blocks = old.blocks.map { block ->
                        val position = FractionalIndex.between(previous, null)
                        previous = position
                        Block(block.id, pageId, position, block.text)
                    }
                    submitted = editor.restoreBlocks(blocks, old.title, emptyList(), "Restore iteration")
                }
            }
            is RestoreTarget.Block -> {
                editor ?: return IterationCall.Refused("Open the page to restore a block.")
                submitted = editor.restoreBlocks(blockRestored(pageId, editor, old, target.blockId) ?: return IterationCall.Refused("Nothing to restore."), null, emptyList(), "Restore block")
            }
            is RestoreTarget.Property -> {
                val property = old.properties.firstOrNull { it.path == target.path }
                if (property?.computed == true) return IterationCall.Refused("Computed values follow other values and aren’t restored.")
                nowProperties[pageId] = propertiesBefore.map { if (it.path == target.path) property ?: it.copy(raw = null, display = "") else it }
            }
            is RestoreTarget.Row -> {
                val table = old.databases.firstOrNull { it.blockId == target.databaseBlockId } ?: return IterationCall.Refused("Nothing to restore.")
                restoreRows(pageId, table, setOf(target.rowPageId))
            }
        }
        tick(pageId)
        val token = "fake-undo-${nextId++}"
        val committed = submitted?.await() as? SubmitResult.Committed
        undos[token] = {
            nowProperties[pageId] = propertiesBefore
            nowTables[pageId] = tablesBefore.toMutableMap()
            val operationId = committed?.operation?.operationId
            if (editor != null && operationId != null) editor.undoIfNewest(operationId)
            tick(pageId)
        }
        val result = RestoreResult(pageId, id, item.entry.message, beforeRestore, changed = true, undoToken = token)
        mutableEvents.tryEmit(IterationEvent.Restored(pageId, result))
        return IterationCall.Ok(result)
    }

    /** The page's blocks with [blockId] as [old] had it (back after its nearest earlier neighbour), or gone if it was added since. */
    private fun blockRestored(pageId: PageId, editor: PageEditorState, old: Snapshot, blockId: BlockId): List<Block>? {
        val current = editor.blocks.filter { !editor.isDraft(it.id) }
        val oldBlock = old.blocks.firstOrNull { it.id == blockId }
        val liveIndex = current.indexOfFirst { it.id == blockId }
        val target = current.toMutableList()
        when {
            oldBlock != null && liveIndex >= 0 -> target[liveIndex] = current[liveIndex].copy(text = oldBlock.text)
            oldBlock != null -> {
                val oldIndex = old.blocks.indexOf(oldBlock)
                var insertAt = 0
                for (back in oldIndex - 1 downTo 0) {
                    val at = target.indexOfFirst { it.id == old.blocks[back].id }
                    if (at >= 0) {
                        insertAt = at + 1
                        break
                    }
                }
                val position = FractionalIndex.between(target.getOrNull(insertAt - 1)?.position, target.getOrNull(insertAt)?.position)
                target.add(insertAt, Block(oldBlock.id, pageId, position, oldBlock.text))
            }
            liveIndex >= 0 -> target.removeAt(liveIndex)
            else -> return null
        }
        return target
    }

    private fun restoreRows(pageId: PageId, old: SnapshotDatabase, rowIds: Set<PageId>?) {
        val tables = nowTables.getOrPut(pageId) { HashMap() }
        val current = tables[old.blockId] ?: return
        val oldById = old.rows.associateBy { it.pageId }
        val kept = current.rows.map { row ->
            val before = oldById[row.pageId]
            if (before == null || (rowIds != null && row.pageId !in rowIds)) row else row.copy(cells = row.cells + before.cells.filterValues { !it.computed })
        }
        val revived = old.rows.filter { row -> current.rows.none { it.pageId == row.pageId } && (rowIds == null || row.pageId in rowIds) }
        tables[old.blockId] = current.copy(rows = kept + revived)
    }

    override suspend fun undoRestore(result: RestoreResult): IterationCall<Unit> {
        val undo = undos.remove(result.undoToken) ?: return IterationCall.Refused("Nothing to undo.")
        undo()
        return IterationCall.Ok(Unit)
    }

    // TEMPORARY: the fake can't create pages.
    override suspend fun copyToNewPage(pageId: PageId, id: IterationId): IterationCall<PageId> =
        IterationCall.Refused("Copy to new page needs the server’s iterations (not built yet).", RefusalReason.Other)

    private fun update(id: IterationId, change: (IterationEntry) -> IterationEntry) {
        for ((pageId, flowOfPage) in pages) {
            if (flowOfPage.value.none { it.entry.id == id }) continue
            flowOfPage.value = flowOfPage.value.map { item -> if (item.entry.id == id) Entry(change(item.entry), item.snapshot, item.setup) else item }
            mutableEvents.tryEmit(IterationEvent.Changed(pageId, id))
        }
    }

    override suspend fun editMessage(id: IterationId, message: String): IterationCall<Unit> {
        val normalized = IterationLimits.normalizeMessage(message) ?: return IterationCall.Refused("Type a message.", RefusalReason.InvalidMessage)
        update(id) { it.copy(message = normalized) }
        return IterationCall.Ok(Unit)
    }

    override suspend fun delete(id: IterationId): IterationCall<Unit> {
        val (pageId, item) = find(id) ?: return IterationCall.Refused("This iteration was deleted.", RefusalReason.NotFound)
        if (!item.entry.canDelete) return IterationCall.Refused("Delete the published version first.")
        entries(pageId).value = entries(pageId).value.filterNot { it.entry.id == id }
        mutableEvents.tryEmit(IterationEvent.Deleted(pageId, id))
        return IterationCall.Ok(Unit)
    }

    override suspend fun setKept(id: IterationId, kept: Boolean): IterationCall<Unit> {
        update(id) { it.copy(kept = kept) }
        return IterationCall.Ok(Unit)
    }

    override suspend fun cancelPending(id: IterationId): IterationCall<Unit> {
        val (pageId, item) = find(id) ?: return IterationCall.Refused("Already gone.", RefusalReason.NotFound)
        if (item.entry.state != IterationState.Waiting) return IterationCall.Refused("It was already sent.")
        entries(pageId).value = entries(pageId).value.filterNot { it.entry.id == id }
        return IterationCall.Ok(Unit)
    }

    override suspend fun dismissFailed(id: IterationId) {
        val (pageId, _) = find(id) ?: return
        entries(pageId).value = entries(pageId).value.filterNot { it.entry.id == id }
    }

    override fun link(pageId: PageId, id: IterationId): String = "?page=${pageId.value}&iteration=${id.value}"

    private suspend fun ensureSeeded(pageId: PageId) {
        seeding.withLock {
            if (!seeded.add(pageId)) return
            val flowOfPage = entries(pageId)
            if (!seedHistory || flowOfPage.value.isNotEmpty()) return
            val now = capture(pageId)
            flowOfPage.value = DemoData.history(pageId, now, nowMillis()).map { (entry, snapshot, setup) -> Entry(entry, snapshot, setup) }
        }
    }

    /** The made-up values and history (the mockup's sample data, fitted to the page's own blocks). */
    internal object DemoData {
        private const val HOUR = 3_600_000L
        private const val DAY = 24 * HOUR

        val trashedRow = PageId("demo-row-r2")

        val nowProperties = listOf(
            SnapshotProperty("status", "status", "Status", "select", "\"In review\"", "In review"),
            SnapshotProperty("owner", "owner", "Owner", "person", "\"Jan\"", "Jan"),
            SnapshotProperty("due", "due", "Due", "date", "\"2026-12-20\"", "20 Dec"),
        )

        private val columns = listOf(
            SnapshotColumn("task", "Task", "title"),
            SnapshotColumn("owner", "Owner", "person"),
            SnapshotColumn("done", "Done", "checkbox"),
            SnapshotColumn("due", "Due", "date"),
            SnapshotColumn("left", "Days left", "formula", computed = true),
        )

        private fun row(id: String, task: String, owner: String, done: Boolean, due: String, left: Int) = SnapshotRow(
            PageId("demo-row-$id"), task,
            mapOf(
                "task" to SnapshotCell(task, task),
                "owner" to SnapshotCell(owner, owner),
                "done" to SnapshotCell(done.toString(), if (done) "✓" else ""),
                "due" to SnapshotCell(due, due),
                "left" to SnapshotCell(left.toString(), left.toString(), computed = true),
            ),
        )

        fun nowTable(blockId: BlockId) = SnapshotDatabase(
            blockId, columns,
            listOf(
                row("r1", "Laptop setup", "IT", true, "15 Dec", 0),
                row("r3", "Accounts and 2FA", "Jan", true, "17 Dec", 2),
                row("r5", "Read the handbook", "Jan", false, "18 Dec", 3),
                row("r4", "Meet the team", "Mia", false, "18 Dec", 3),
            ),
        )

        private fun reviewTable(blockId: BlockId) = nowTable(blockId).copy(
            rows = listOf(
                row("r1", "Laptop setup", "IT", true, "15 Dec", 0),
                row("r3", "Accounts and 2FA", "Jan", false, "16 Dec", 1),
                row("r5", "Read the handbook", "Jan", false, "18 Dec", 3),
                row("r4", "Meet the team", "Mia", false, "18 Dec", 3),
            ),
        )

        private fun outlineTable(blockId: BlockId) = nowTable(blockId).copy(
            rows = listOf(
                row("r1", "Laptop setup", "IT", true, "15 Dec", 0),
                row("r2", "Badge photo", "Facilities", false, "16 Dec", 1),
                row("r3", "Accounts and 2FA", "Jan", false, "16 Dec", 1),
                row("r5", "Read the handbook", "Jan", false, "18 Dec", 3),
            ),
        )

        private const val OUTLINE_SETUP = "View Table: sorted by Due, ascending → by Done, then Due"

        /** The last word changed (or "draft" added to a short text): an older wording of [text]. */
        private fun olderWording(text: String): String {
            val words = text.trimEnd().split(' ')
            return if (words.size >= 4) words.dropLast(1).joinToString(" ") + " soon" else "$text draft"
        }

        private fun isPlain(block: SnapshotBlock): Boolean =
            !io.hiki.app.databases.DatabaseBlockText.matches(block.text) &&
                DiffText.kindOf(block.text).let { !it.isFenced && !it.isAtomic && it != io.hiki.core.markdown.BlockKind.Divider }

        private fun isHeading(block: SnapshotBlock): Boolean = DiffText.kindOf(block.text).let { kind ->
            kind == io.hiki.core.markdown.BlockKind.Heading1 || kind == io.hiki.core.markdown.BlockKind.Heading2 || kind == io.hiki.core.markdown.BlockKind.Heading3
        }

        fun history(pageId: PageId, now: Snapshot, nowMillis: Long): List<Triple<IterationEntry, Snapshot, List<String>>> {
            val plain = now.blocks.filter(::isPlain)
            // "Draft for review": one wording changed, the newest paragraph not there yet, Due empty.
            val changedId = plain.firstOrNull { !isHeading(it) && it.text.split(' ').size >= 4 }?.id ?: plain.firstOrNull()?.id
            val addedSinceId = plain.lastOrNull { it.id != changedId && !isHeading(it) }?.id
            val review = now.copy(
                properties = now.properties.map { if (it.path == "due") it.copy(raw = null, display = "") else it },
                blocks = now.blocks.filter { it.id != addedSinceId }.map { if (it.id == changedId) it.copy(text = olderWording(it.text)) else it },
                databases = now.databases.map { reviewTable(it.blockId) },
                capturedAt = nowMillis - HOUR / 2,
            )
            // "Outline": an older title, the first heading worded otherwise, a paragraph removed since, Status Draft.
            val heading = plain.firstOrNull(::isHeading)
            val outlineBlocks = review.blocks.take((review.blocks.size * 2 + 2) / 3).map { if (it.id == heading?.id) it.copy(text = olderWording(it.text)) else it }.toMutableList()
            outlineBlocks.add(outlineBlocks.size / 2, SnapshotBlock(BlockId("demo-removed-${pageId.value}"), "Notes from the kickoff meeting go here."))
            val outline = Snapshot(
                pageId = pageId,
                title = now.title.split(' ').let { words -> if (words.size > 1) words.dropLast(1).joinToString(" ") else "${now.title} outline" },
                properties = now.properties.map { property ->
                    when (property.path) {
                        "status" -> property.copy(raw = "\"Draft\"", display = "Draft")
                        "due" -> property.copy(raw = null, display = "")
                        else -> property
                    }
                },
                blocks = outlineBlocks,
                databases = now.databases.filter { table -> outlineBlocks.any { it.id == table.blockId } }.map { outlineTable(it.blockId) },
                capturedAt = nowMillis - 2 * DAY - 3 * HOUR,
            )
            val first = outline.copy(blocks = outline.blocks.take(2), databases = emptyList(), capturedAt = nowMillis - 3 * DAY)
            fun entry(id: String, message: String, kind: IterationKind, author: IterationAuthor, ago: Long, counts: ChangeCounts, cached: Boolean = true) = IterationEntry(
                id = IterationId("demo-$id-${pageId.value}"), pageId = pageId, message = message, kind = kind, author = author,
                createdAt = nowMillis - ago, counts = counts, byteSize = 16_800, availableOffline = cached,
                canEditMessage = true, canDelete = kind != IterationKind.Published,
            )
            val jan = IterationAuthor("jan", "Jan")
            val mia = IterationAuthor("mia", "Mia")
            val agent = IterationAuthor("agent", "Claude (agent)", isAgent = true, ownerName = "Jan")
            return listOf(
                Triple(entry("i5", "Draft for review", IterationKind.Manual, jan, HOUR / 2, ChangeCounts(2, 1, 0)), review, emptyList()),
                Triple(entry("i4", "v2.3", IterationKind.Published, jan, DAY - 2 * HOUR, ChangeCounts(4, 1, 1)), review, emptyList()),
                Triple(entry("i3", IterationLimits.beforeRestoringMessage("Outline"), IterationKind.BeforeRestore, mia, 2 * DAY - 2 * HOUR, ChangeCounts(1, 0, 1), cached = false), outline, listOf(OUTLINE_SETUP)),
                Triple(entry("i2", "Outline", IterationKind.Manual, mia, 2 * DAY - 3 * HOUR, ChangeCounts(5, 3, 0)), outline, listOf(OUTLINE_SETUP)),
                Triple(entry("i1", IterationLimits.agentMessage("Claude"), IterationKind.Agent, agent, 3 * DAY, ChangeCounts(0, 2, 0), cached = false), first, emptyList()),
            )
        }
    }
}

/**
 * TEMPORARY ([FakeIterationsBackend] only): the comparison with core's shapes. The backend's core `IterationDiff`
 * replaces it: blocks by id, words by LCS, properties by path, rows by page id.
 */
internal object FakeDiff {
    fun diff(old: Snapshot, new: Snapshot, setup: List<String>, gone: Map<PageId, RemovedReason>): PageDiff {
        val blocks = blockDiffs(old, new)
        val properties = propertyDiffs(old, new)
        val databases = new.databases.mapNotNull { table ->
            val before = old.databases.firstOrNull { it.blockId == table.blockId } ?: return@mapNotNull null
            val rows = rowDiffs(before, table, gone)
            if (rows.isEmpty() && setup.isEmpty()) null else DatabaseDiff(table.blockId, setup, rows)
        }
        val summary = DiffSummary(
            blocksChanged = blocks.count { it is BlockDiff.Changed },
            blocksAdded = blocks.count { it is BlockDiff.Added },
            blocksRemoved = blocks.count { it is BlockDiff.Removed },
            properties = properties.size,
            rows = databases.sumOf { it.rows.size },
            titleChanged = old.title != new.title,
        )
        return PageDiff(
            title = if (old.title != new.title) words(old.title, new.title) else null,
            blocks = blocks,
            properties = properties,
            databases = databases,
            summary = summary,
        )
    }

    private fun blockDiffs(old: Snapshot, new: Snapshot): List<BlockDiff> {
        val oldById = old.blocks.associateBy { it.id }
        val newIds = new.blocks.mapTo(HashSet()) { it.id }
        val rows = new.blocks.mapTo(ArrayList<BlockDiff>()) { block ->
            val before = oldById[block.id]
            when {
                before == null -> BlockDiff.Added(block)
                before.text != block.text -> {
                    val oldKind = DiffText.kindOf(before.text)
                    val newKind = DiffText.kindOf(block.text)
                    BlockDiff.Changed(before, block, words(before.text, block.text), oldKind.name.takeIf { oldKind != newKind }, newKind.name.takeIf { oldKind != newKind })
                }
                else -> BlockDiff.Unchanged(block)
            }
        }
        old.blocks.forEachIndexed { index, block ->
            if (block.id in newIds) return@forEachIndexed
            var anchor = -1
            for (back in index - 1 downTo 0) {
                val at = rows.indexOfFirst { it.blockId == old.blocks[back].id }
                if (at >= 0) {
                    anchor = at
                    break
                }
            }
            while (anchor + 1 < rows.size && rows[anchor + 1] is BlockDiff.Removed) anchor++
            rows.add(anchor + 1, BlockDiff.Removed(block, old.blocks.getOrNull(index - 1)?.id))
        }
        return rows
    }

    private fun propertyDiffs(old: Snapshot, new: Snapshot): List<PropertyDiff> {
        val oldByPath = old.properties.associateBy { it.path }
        val newByPath = new.properties.associateBy { it.path }
        val paths = LinkedHashSet<String>().apply {
            new.properties.forEach { add(it.path) }
            old.properties.forEach { add(it.path) }
        }
        return paths.mapNotNull { path ->
            val before = oldByPath[path]?.takeIf { it.display.isNotEmpty() }
            val after = newByPath[path]?.takeIf { it.display.isNotEmpty() }
            if (before?.display == after?.display) return@mapNotNull null
            PropertyDiff(path, (after ?: before ?: return@mapNotNull null).name, before, after)
        }
    }

    private fun rowDiffs(old: SnapshotDatabase, new: SnapshotDatabase, gone: Map<PageId, RemovedReason>): List<RowDiff> {
        val oldById = old.rows.associateBy { it.pageId }
        val newIds = new.rows.mapTo(HashSet()) { it.pageId }
        val rows = ArrayList<RowDiff>()
        for (row in new.rows) {
            val before = oldById[row.pageId]
            if (before == null) {
                rows.add(RowDiff.Added(row))
                continue
            }
            val cells = new.columns.mapNotNull { column ->
                val oldCell = before.cells[column.key]
                val newCell = row.cells[column.key]
                if (oldCell?.display.orEmpty() == newCell?.display.orEmpty()) null else CellDiff(column, oldCell, newCell)
            }
            if (cells.isNotEmpty()) rows.add(RowDiff.Changed(before, row, cells))
        }
        for (row in old.rows) if (row.pageId !in newIds) rows.add(RowDiff.Removed(row, gone[row.pageId] ?: RemovedReason.NoLongerMatches))
        return rows
    }

    private val WordPattern = Regex("""\s+|[^\s]+""")

    fun words(before: String, after: String): TextDiff {
        val left = WordPattern.findAll(before).map { it.value }.toList()
        val right = WordPattern.findAll(after).map { it.value }.toList()
        val table = Array(left.size + 1) { IntArray(right.size + 1) }
        for (i in left.indices.reversed()) {
            for (j in right.indices.reversed()) {
                table[i][j] = if (left[i] == right[j]) table[i + 1][j + 1] + 1 else maxOf(table[i + 1][j], table[i][j + 1])
            }
        }
        val spans = ArrayList<WordSpan>()
        fun add(text: String, kind: WordSpan.Kind) {
            val last = spans.lastOrNull()
            if (last != null && last.kind == kind) spans[spans.lastIndex] = WordSpan(last.text + text, kind) else spans.add(WordSpan(text, kind))
        }
        var leftIndex = 0
        var rightIndex = 0
        while (leftIndex < left.size || rightIndex < right.size) {
            when {
                leftIndex < left.size && rightIndex < right.size && left[leftIndex] == right[rightIndex] -> {
                    add(left[leftIndex], WordSpan.Kind.Same)
                    leftIndex++
                    rightIndex++
                }
                leftIndex < left.size && (rightIndex >= right.size || table[leftIndex + 1][rightIndex] >= table[leftIndex][rightIndex + 1]) -> {
                    add(left[leftIndex], WordSpan.Kind.Deleted)
                    leftIndex++
                }
                else -> {
                    add(right[rightIndex], WordSpan.Kind.Inserted)
                    rightIndex++
                }
            }
        }
        return TextDiff(spans)
    }
}

/** [io.hiki.app.HikiApp] with the fake's demo history instead of the store's iterations (wrap `HikiApp` in this). */
@androidx.compose.runtime.Composable
fun WithFakeIterations(onBackend: (FakeIterationsBackend) -> Unit = {}, content: @androidx.compose.runtime.Composable () -> Unit) {
    androidx.compose.runtime.CompositionLocalProvider(
        LocalIterationsBackendOverride provides { session, scope ->
            FakeIterationsBackend(
                scope = scope,
                liveBlocks = { pageId -> session.editing.editorStore.loadBlocks(pageId) },
                liveTitle = { pageId -> session.pageTree.titleOf(pageId) },
                liveEditor = { pageId -> session.editing.current?.takeIf { editor -> editor.pageId == pageId } },
                liveChanges = { pageId ->
                    androidx.compose.runtime.snapshotFlow { session.editing.current?.takeIf { editor -> editor.pageId == pageId }?.blocks }
                        .drop(1)
                        .map { }
                },
                nowMillis = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
            ).also(onBackend)
        },
        content = content,
    )
}
