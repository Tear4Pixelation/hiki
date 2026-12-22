package io.hiki.core.operations

import io.hiki.core.databases.BlockFormulaTarget
import io.hiki.core.databases.DatabaseLimits
import io.hiki.core.databases.InvalidDatabaseValue
import io.hiki.core.databases.acceptsNull
import io.hiki.core.databases.isWritableInlineCode
import io.hiki.core.databases.rewriteFormulaInBlock
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.databases.validateFieldValue
import io.hiki.core.databases.withField
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.EntityKind
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.Row
import io.hiki.core.model.SavedView
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath
import io.hiki.core.databases.SavedViewId
import io.hiki.core.model.blockOrder
import io.hiki.core.model.copiedBlockIdOf
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.model.isValidUuid
import io.hiki.core.ordering.FractionalIndex
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Limits checked by [applyOperation] (docs/operations.md §2), identical on client and server. */
object OperationLimits {
    const val MAX_CHANGES_PER_OPERATION: Int = 500
    const val MAX_TREE_DEPTH: Int = 256
    const val MAX_POSITION_LENGTH: Int = 1024

    /** Clients re-space sibling keys longer than this by emitting moves (not enforced by apply). */
    const val RESPACE_POSITION_LENGTH: Int = 128
    const val MAX_TITLE_LENGTH: Int = 1000
    const val MAX_TEXT_LENGTH: Int = 100_000
}

/** Why an operation was rejected. Serial names are part of the wire format (push responses, M3). */
@Serializable
enum class RejectionReason {
    /** Bad id, field too long, control characters, empty operation, inconsistent fields. */
    @SerialName("malformed")
    Malformed,

    @SerialName("tooManyChanges")
    TooManyChanges,

    @SerialName("unsupportedFormatVersion")
    UnsupportedFormatVersion,

    /** A change of a kind this build does not know ([Change.Unknown]). */
    @SerialName("unsupportedKind")
    UnsupportedKind,

    /** A referenced page or block does not exist. */
    @SerialName("notFound")
    NotFound,

    /** A `*.create` with an id that already exists. */
    @SerialName("alreadyExists")
    AlreadyExists,

    /** The page would become its own ancestor, or a type would embed itself (docs/properties.md §3). */
    @SerialName("cycle")
    Cycle,

    /** The page tree would get deeper than [OperationLimits.MAX_TREE_DEPTH]. */
    @SerialName("treeTooDeep")
    TreeTooDeep,

    /**
     * The author can see what the change needs but may not change it (docs/accounts.md A19, proposed (35)): a view-only
     * page, a type definition they may only view, a missing workspace right. Never carries a detail. Since M8.3.
     */
    @SerialName("readOnly")
    ReadOnly,

    /**
     * The change can't apply, and saying why could reveal something the author can't see (A19 (35)): what apply's own
     * validation answers (a cycle, an id that exists, a tree too deep) for an author who isn't complete. Never carries a
     * detail. Since M8.3.
     */
    @SerialName("notPossible")
    NotPossible,

    /**
     * `value.revertBulk` with an expected count: rows the bulk change marked were changed since (docs/accounts.md A22,
     * proposed (38), `BulkIntact` checked on the server). "Undo anyway" sends it again without the count. Since M8.3.
     */
    @SerialName("undoConflict")
    UndoConflict,

    /**
     * **Retryable** (move-across-workspaces.md §2.6): the page is being moved to another workspace right now. The server
     * neither stores this rejection nor advances the device's sequence: the client keeps the operation in its outbox
     * and sends it again after a back-off. Since OPS_VERSION 19.
     */
    @SerialName("moving")
    Moving,

    /**
     * The page was moved to another workspace (§2.6). The detail is the target workspace id **only** when the pushing
     * principal can view the page there; otherwise this reason is never sent (plain [NotFound]), so nothing about the
     * target leaks. Since OPS_VERSION 19.
     */
    @SerialName("moved")
    Moved,
}

/** [serverSequence] and [receivedAt] are null for a local optimistic apply. */
data class ApplyContext(
    val serverSequence: Long?,
    val receivedAt: Instant?,
    /**
     * docs/rtc-r5.md §3.2 "Hard, inline": a text write whose state would exceed the size limit
     * ([BlockTexts.maxStateBytes]) is applied anyway instead of rejected. Only for a writer that resets such a block
     * right after (the server, in the same commit) or whose result the server's rows replace (a device's local
     * optimistic apply). The replica limit holds either way.
     */
    val allowsOverLimitText: Boolean = serverSequence == null,
    /**
     * Hears every move of characters between blocks (`block.split`, `block.merge`, docs/rtc-r5.md §5.2): the server
     * records them in `text_moves` to route late deltas. Apply stays pure; null everywhere else.
     */
    val textMoves: TextMoveRecorder? = null,
) {
    init {
        require((serverSequence == null) == (receivedAt == null)) { "serverSequence and receivedAt go together" }
    }

    val isConfirmed: Boolean get() = serverSequence != null

    companion object {
        /** Local optimistic apply: text versions stay unchanged (§2); text past the state limit is kept (the server resets it). */
        val Local: ApplyContext = ApplyContext(serverSequence = null, receivedAt = null)

        fun confirmed(serverSequence: Long, receivedAt: Instant, allowsOverLimitText: Boolean = false, textMoves: TextMoveRecorder? = null): ApplyContext =
            ApplyContext(serverSequence, receivedAt, allowsOverLimitText, textMoves)
    }
}

/** Receives the moves of an apply ([ApplyContext.textMoves]). */
fun interface TextMoveRecorder {
    fun moved(move: TextMoveRecord)
}

/**
 * One `block.split` or `block.merge` as applied: the source ids that moved from [fromBlock] to [toBlock] and the name
 * each has there ([io.hiki.core.text.TextMoves.MovedRange]); [toSeed] is [toBlock]'s seed version after the move (what a
 * delta routed there carries).
 */
data class TextMoveRecord(
    val fromBlock: BlockId,
    val toBlock: BlockId,
    val ranges: List<io.hiki.core.text.TextMoves.MovedRange>,
    val toSeed: Long,
)

sealed interface ApplyResult {
    /**
     * [rowWrites]: at most one per row, in first-touched order, each with the row before the operation and after it.
     * [inverse]: the undo changes of the whole operation, in the order they must be applied (last change first).
     */
    data class Applied(val rowWrites: List<RowWrite>, val inverse: List<UndoChange>) : ApplyResult

    /** Nothing was written. [changeIndex] is the failing change, or null if the envelope itself is invalid. */
    data class Rejected(val reason: RejectionReason, val detail: String, val changeIndex: Int?) : ApplyResult
}

/**
 * The pure apply (docs/operations.md §2): validates [operation] against [view] and returns the row writes, without
 * writing anything. Changes apply in sequence against an overlay, so each change sees the ones before it; if any change
 * is invalid, the whole operation is rejected.
 *
 * The trash never causes a rejection: editing, creating under or moving into a deleted page is accepted, and the
 * result simply sits in the trash. Only malformed input, unknown ids, cycles and limits are rejected.
 */
suspend fun applyOperation(
    view: TreeReader,
    operation: Operation,
    context: ApplyContext,
    authorizer: ChangeAuthorizer? = null,
): ApplyResult {
    validateEnvelope(operation)?.let { return it }
    val overlay = OverlayView(view)
    val inverse = ArrayList<List<UndoChange>>(operation.changes.size)
    for ((changeIndex, change) in operation.changes.withIndex()) {
        if (authorizer != null) {
            authorizer.beforeChange(changeIndex, change, overlay)?.let { return it.copy(changeIndex = changeIndex) }
            overlay.beginChange()
        }
        try {
            val mark = bulkMarkOf(operation.operationId, changeIndex)
            if (change.isBulk) {
                // A bulk change's inverse depends on the rows it marks, known only after applying it (properties.md §2.3).
                val before = BulkBefore.of(change, overlay)
                ChangeApplier(overlay, operation, context, mark).apply(change)
                inverse.add(bulkInverse(change, mark, overlay, before))
            } else {
                val ownInverse = if (writesRowMarkedBySameOperation(change, operation, overlay)) emptyList() else invert(withoutOwnDeletes(change, operation, changeIndex), overlay)
                inverse.add(ownInverse)
                ChangeApplier(overlay, operation, context, mark).apply(change)
            }
        } catch (rejection: ChangeRejection) {
            return ApplyResult.Rejected(rejection.reason, rejection.detail, changeIndex)
        }
        if (authorizer != null) {
            authorizer.afterChange(changeIndex, change, overlay.changeWrites(), overlay.beforeChangeReader())
                ?.let { return it.copy(changeIndex = changeIndex) }
        }
    }
    canvasLimitRejection(operation.changes, view, overlay)?.let { return it }
    return ApplyResult.Applied(overlay.rowWrites(), inverse.asReversed().flatten())
}

/**
 * docs/canvas.md §2.7: an operation that grows a canvas page past a limit (items, blocks, connectors) is `malformed`
 * (at the last change touching that page). Counted once per operation and page, only for changes that can add blocks or
 * items (creates, splits, moves, restores, copies, placements), so typing never counts.
 */
private suspend fun canvasLimitRejection(changes: List<Change>, base: TreeReader, overlay: OverlayView): ApplyResult.Rejected? {
    val lastChangeOfPage = LinkedHashMap<PageId, Int>()
    for ((changeIndex, change) in changes.withIndex()) {
        val pageId = when (change) {
            is Change.BlockCreate -> change.pageId
            is Change.BlockMove -> change.pageId
            is Change.PageCopyBlocks -> change.toPageId
            is Change.BlockSplit -> overlay.block(change.blockId)?.pageId
            is Change.BlockRestore -> overlay.block(change.blockId)?.pageId
            is Change.CanvasSet -> if (change.field == io.hiki.core.canvas.CanvasField.Placement) overlay.block(change.blockId)?.pageId else null
            else -> null
        } ?: continue
        lastChangeOfPage[pageId] = changeIndex
    }
    for ((pageId, changeIndex) in lastChangeOfPage) {
        if (overlay.page(pageId)?.isCanvas != true) continue
        val after = io.hiki.core.canvas.CanvasCounts.of(overlay.blocksOfPage(pageId))
        if (after.exceededSince(null) == null) continue
        val before = io.hiki.core.canvas.CanvasCounts.of(base.blocksOfPage(pageId))
        after.exceededSince(before)?.let { return ApplyResult.Rejected(RejectionReason.Malformed, it, changeIndex) }
    }
    return null
}

/**
 * Authorizes an operation change by change, at each change's place in the order (docs/accounts.md A19): the server's
 * writer passes one to [applyOperation] for every operation a principal pushed. A non-null answer rejects the whole
 * operation and nothing is written.
 */
interface ChangeAuthorizer {
    /**
     * Before change [index] applies: [view] is the state just before it (earlier changes of the operation included, so
     * a `block.create` on a page the same operation created sees that page). Evaluates the change's footprint.
     */
    suspend fun beforeChange(index: Int, change: Change, view: TreeReader): ApplyResult.Rejected?

    /**
     * After change [index] applied: [writes] are the rows it wrote (each with the row as this change saw it), [before]
     * reads rows as they were just before it. The row audit runs here.
     */
    suspend fun afterChange(index: Int, change: Change, writes: List<RowWrite>, before: RowReader): ApplyResult.Rejected?
}

/**
 * [change] for its inverse: a `block.textDelta` without the deletes of characters an earlier delta of the same operation
 * inserted into the same block. The undo of that insert removes them already; undoing their delete too would type them
 * again under new ids, which the insert's undo can't name (insert then delete of one character in one operation left it
 * there after undo; found by OperationPropertyTest).
 */
private fun withoutOwnDeletes(change: Change, operation: Operation, changeIndex: Int): Change {
    if (change !is Change.BlockTextDelta || change.delta.deletes.isEmpty() || changeIndex == 0) return change
    val earlier = operation.changes.subList(0, changeIndex).filterIsInstance<Change.BlockTextDelta>().filter { it.blockId == change.blockId }
        .flatMap { it.delta.inserts }
    if (earlier.isEmpty()) return change
    fun insertedEarlier(replica: DeviceId, clock: Long) = earlier.any { it.id.replica == replica && clock >= it.id.clock && clock - it.id.clock < it.text.length }
    val kept = ArrayList<io.hiki.core.text.TextDeleteRange>()
    var changed = false
    for (range in change.delta.deletes) {
        var start = range.clock
        for (clock in range.clock until range.clock + range.length) {
            if (!insertedEarlier(range.replica, clock)) continue
            changed = true
            if (clock > start) kept += io.hiki.core.text.TextDeleteRange(range.replica, start, (clock - start).toInt())
            start = clock + 1
        }
        if (start < range.clock + range.length) kept += io.hiki.core.text.TextDeleteRange(range.replica, start, (range.clock + range.length - start).toInt())
    }
    return if (changed) change.copy(delta = change.delta.copy(deletes = kept)) else change
}

private fun validateEnvelope(operation: Operation): ApplyResult.Rejected? {
    fun rejected(reason: RejectionReason, detail: String) = ApplyResult.Rejected(reason, detail, changeIndex = null)
    return when {
        operation.formatVersion != CoreProtocol.FORMAT_VERSION ->
            rejected(RejectionReason.UnsupportedFormatVersion, "formatVersion ${operation.formatVersion}")
        !isValidUuid(operation.operationId.value) -> rejected(RejectionReason.Malformed, "operationId is not a UUID")
        !isValidUuid(operation.deviceId.value) -> rejected(RejectionReason.Malformed, "deviceId is not a UUID")
        operation.deviceSequence < 1 -> rejected(RejectionReason.Malformed, "deviceSequence must be positive")
        operation.changes.isEmpty() -> rejected(RejectionReason.Malformed, "operation has no changes")
        operation.changes.size > OperationLimits.MAX_CHANGES_PER_OPERATION ->
            rejected(RejectionReason.TooManyChanges, "${operation.changes.size} changes")
        else -> null
    }
}

internal class ChangeRejection(val reason: RejectionReason, val detail: String) : Exception(detail)

internal fun reject(reason: RejectionReason, detail: String): Nothing = throw ChangeRejection(reason, detail)

/** Longest replica name in a `block.delete`'s seen vector: a device id (36) plus `~diff`, with room to spare. */
internal const val MAX_SEEN_REPLICA_LENGTH: Int = 64

/** Longest `block.split` `after` (`<replica>@<clock>`): a qualified replica (64) and a 64-bit clock fit. */
internal const val MAX_CHAR_ID_LENGTH: Int = 128


/** The state as seen by the next change: the base view plus the rows the earlier changes wrote. */
internal class OverlayView(base: TreeReader) : LayeredTreeReader(base) {
    /** Each touched row as it was before the whole operation (null = it did not exist), in first-touched order. */
    private val beforeImages = LinkedHashMap<RowKey, Row?>()
    private val latest = HashMap<RowKey, Row>()

    /** Records [row] as written; [before] is the row as this change saw it (null if it did not exist). */
    fun write(before: Row?, row: Row) {
        val key = RowKey(row.entityKind, row.entityId)
        if (!beforeImages.containsKey(key)) beforeImages[key] = before
        if (!changeBeforeImages.containsKey(key)) changeBeforeImages[key] = before
        latest[key] = row
        put(row)
    }

    /** One write per touched row; rows that ended up unchanged are left out. */
    fun rowWrites(): List<RowWrite> = beforeImages.mapNotNull { (key, before) ->
        val current = latest.getValue(key)
        if (before == current) null else RowWrite.of(before, current)
    }

    /** Each row the current change touched, as it was before that change (null = it did not exist). */
    private val changeBeforeImages = LinkedHashMap<RowKey, Row?>()

    /** Starts recording the writes of one change ([changeWrites]). */
    fun beginChange() {
        changeBeforeImages.clear()
    }

    /** The rows the current change wrote, each with its row before the change; unchanged rows are left out. */
    fun changeWrites(): List<RowWrite> = changeBeforeImages.mapNotNull { (key, before) ->
        val current = latest.getValue(key)
        if (before == current) null else RowWrite.of(before, current)
    }

    /** Reads rows as they were before the current change (the rows it wrote, with their before-images). */
    fun beforeChangeReader(): RowReader = BeforeChangeReader(this, changeBeforeImages.toMap())
}

/** [RowReader] over [current] with the rows in [beforeImages] read as they were before the current change. */
private class BeforeChangeReader(private val current: RowReader, private val beforeImages: Map<RowKey, Row?>) : RowReader {
    /** The before-image if the change wrote the row (null if it created it), else what [read] finds now. */
    @Suppress("UNCHECKED_CAST")
    private suspend fun <Kind : Row> lookup(kind: EntityKind, entityId: String, read: suspend () -> Kind?): Kind? {
        val key = RowKey(kind, entityId)
        return if (beforeImages.containsKey(key)) beforeImages[key] as Kind? else read()
    }

    override suspend fun page(pageId: PageId): Page? = lookup(EntityKind.Page, pageId.value) { current.page(pageId) }

    override suspend fun block(blockId: BlockId): Block? = lookup(EntityKind.Block, blockId.value) { current.block(blockId) }

    override suspend fun type(typeId: TypeId): TypeDefinition? = lookup(EntityKind.Type, typeId.value) { current.type(typeId) }

    override suspend fun property(propertyId: PropertyId): PropertyDefinition? =
        lookup(EntityKind.Property, propertyId.value) { current.property(propertyId) }

    override suspend fun membership(pageId: PageId, typeId: TypeId): TypeMembership? =
        lookup(EntityKind.Membership, TypeMembership.entityIdOf(pageId, typeId)) { current.membership(pageId, typeId) }

    override suspend fun value(pageId: PageId, path: ValuePath): PropertyValueRow? =
        lookup(EntityKind.Value, PropertyValueRow.entityIdOf(pageId, path)) { current.value(pageId, path) }

    /** Marked rows now, with the rows this change wrote taken as they were before it. */
    override suspend fun valuesMarked(mark: String): List<PropertyValueRow> {
        val written = beforeImages.keys.filter { it.entityKind == EntityKind.Value }.mapTo(HashSet()) { it.entityId }
        val untouched = current.valuesMarked(mark).filter { it.entityId !in written }
        val restored = beforeImages.values.filterIsInstance<PropertyValueRow>().filter { it.bulkMark == mark }
        return untouched + restored
    }

    override suspend fun previewOverride(pageId: PageId, path: ValuePath): PagePreviewOverride? =
        lookup(EntityKind.Preview, PagePreviewOverride.entityIdOf(pageId, path)) { current.previewOverride(pageId, path) }

    override suspend fun savedView(savedViewId: SavedViewId): SavedView? =
        lookup(EntityKind.SavedView, savedViewId.value) { current.savedView(savedViewId) }

    override suspend fun commentThread(threadId: io.hiki.core.comments.ThreadId): io.hiki.core.model.CommentThreadRow? =
        lookup(EntityKind.CommentThread, threadId.value) { current.commentThread(threadId) }

    override suspend fun comment(commentId: io.hiki.core.comments.CommentId): io.hiki.core.model.CommentRow? =
        lookup(EntityKind.Comment, commentId.value) { current.comment(commentId) }

    /** The thread's comments now, with the ones this change wrote taken as they were before it. */
    override suspend fun commentsOfThread(threadId: io.hiki.core.comments.ThreadId): List<io.hiki.core.model.CommentRow> {
        val written = beforeImages.keys.filter { it.entityKind == EntityKind.Comment }.mapTo(HashSet()) { it.entityId }
        val untouched = current.commentsOfThread(threadId).filter { it.entityId !in written }
        val restored = beforeImages.values.filterIsInstance<io.hiki.core.model.CommentRow>().filter { it.threadId == threadId }
        return untouched + restored
    }

    override suspend fun pageIteration(iterationId: io.hiki.core.iterations.IterationId): io.hiki.core.model.PageIterationRow? =
        lookup(EntityKind.PageIteration, iterationId.value) { current.pageIteration(iterationId) }

    override suspend fun pageIterationsOfPage(pageId: PageId): List<io.hiki.core.model.PageIterationRow> {
        val written = beforeImages.keys.filter { it.entityKind == EntityKind.PageIteration }.mapTo(HashSet()) { it.entityId }
        val untouched = current.pageIterationsOfPage(pageId).filter { it.entityId !in written }
        val restored = beforeImages.values.filterIsInstance<io.hiki.core.model.PageIterationRow>().filter { it.pageId == pageId }
        return untouched + restored
    }
}

/** Validates and applies one change to the overlay; throws [ChangeRejection] if it is invalid. */
private class ChangeApplier(
    private val overlay: OverlayView,
    private val operation: Operation,
    private val context: ApplyContext,
    private val bulkMark: String,
) {
    suspend fun apply(change: Change) {
        when (change) {
            is Change.PageCreate -> pageCreate(change)
            is Change.PageRename -> pageRename(change)
            is Change.PageTitleDelta -> pageTitleDelta(change)
            is Change.PageMove -> pageMove(change)
            is Change.PageDelete -> pageDelete(change)
            is Change.PageRestore -> pageRestore(change)
            is Change.PagePurge -> pagePurge(change)
            is Change.BlockCreate -> blockCreate(change)
            is Change.BlockEditText -> blockEditText(change)
            is Change.BlockTextDelta -> blockTextDelta(change)
            is Change.BlockReseed -> blockReseed(change)
            is Change.BlockSplit -> blockSplit(change)
            is Change.BlockMerge -> blockMerge(change)
            is Change.BlockMove -> blockMove(change)
            is Change.BlockDelete -> blockDelete(change)
            is Change.BlockRestore -> blockRestore(change)
            is Change.PageCopyBlocks -> pageCopyBlocks(change)
            is Change.DatabaseSet -> databaseSet(change)
            is Change.CanvasSet -> canvasSet(change)
            is Change.SavedViewCreate,is Change.SavedViewSet, is Change.SavedViewDelete, is Change.SavedViewRestore,
            -> SavedViewChangeApplier(overlay).apply(change)
            is Change.RewriteFormula -> rewriteFormula(change)
            is Change.RenameSharedField -> renameSharedField(change)
            is Change.TypeCreateDescription -> typeCreateDescription(change)
            is Change.TypeCreate, is Change.TypeRename, is Change.TypeDelete, is Change.TypeRestore,
            is Change.PropertyCreate, is Change.PropertyRename, is Change.PropertyRenameWithValues, is Change.PropertySetValueType,
            is Change.PropertySetMayBeEmpty, is Change.PropertySetShareable, is Change.PropertySetDefault,
            is Change.PropertyMoveChoice, is Change.PropertySetChoiceColor, is Change.PropertySetChoiceIcon, is Change.PropertyRenameChoice,
            is Change.PropertyMove, is Change.PropertyDelete, is Change.PropertyRestore,
            is Change.PropertyFillMissing, is Change.PropertyDeleteValues, is Change.PropertyConvertValues,
            is Change.PropertyNestValues, is Change.PropertyRelocateValues, is Change.ValueRevertBulk, is Change.PropertyAdoptValues,
            is Change.PropertySetPreview, is Change.PageSetPreview, is Change.TypeReleaseValues,
            is Change.TypeSetIcon, is Change.PageMoveType, is Change.ValueDeclare,
            is Change.PropertyCreateChild, is Change.PropertySetPreviewName, is Change.PropertySetNestedInto,
            is Change.PropertySetFormula, is Change.PropertyReleaseValues,
            is Change.PageAddType, is Change.PageRemoveType,
            is Change.ValueSet, is Change.ValueMove, is Change.ValueDelete, is Change.ValueRestore, is Change.ValueRekey,
            -> PropertyChangeApplier(overlay, operation, context, bulkMark).apply(change)
            is Change.CommentCreate, is Change.CommentReply, is Change.CommentEdit, is Change.CommentDelete, is Change.CommentRestore,
            is Change.CommentDeleteThread, is Change.CommentResolve, is Change.CommentReact, is Change.CommentReanchor,
            -> CommentChangeApplier(overlay, operation, context).apply(change)
            is Change.PageSaveIteration, is Change.IterationEdit, is Change.IterationDelete, is Change.IterationKeep, is Change.IterationSetPublished,
            -> IterationChangeApplier(overlay, operation, context).apply(change)
            is Change.Unknown -> reject(RejectionReason.UnsupportedKind, "unknown kind ${change.kind}")
        }
    }

    private suspend fun pageCreate(change: Change.PageCreate) {
        requirePageId(change.pageId, "pageId")
        change.parentId?.let { requirePageId(it, "parentId") }
        requirePosition(change.position)
        requireText(change.title, OperationLimits.MAX_TITLE_LENGTH, "title", wholeText = true)
        if (overlay.page(change.pageId) != null) reject(RejectionReason.AlreadyExists, "page ${change.pageId}")
        change.parentId?.let { requireNotDescriptionParent(existingPage(it)) }
        requireDepthAllowed(change.pageId, change.parentId, subtreeHeight = 0)
        val layout = change.layout ?: io.hiki.core.canvas.PageLayout.Document
        overlay.write(null, withTitleVersion(Page(change.pageId, change.parentId, change.position, change.title, layout = layout)))
    }

    /** Applies as a diff of the author's `~diff` replica into the title's text CRDT (docs/rtc-r5.md §6, [PageTitles]). */
    private suspend fun pageRename(change: Change.PageRename) {
        requirePageId(change.pageId, "pageId")
        requireText(change.title, OperationLimits.MAX_TITLE_LENGTH, "title", wholeText = true)
        val page = existingPage(change.pageId)
        val renamed = PageTitles.diffOrPlain(page, change.title, operation.deviceId)
            ?: reject(RejectionReason.Malformed, "page ${page.id}: the title state would exceed its limits")
        // The same title: written as before OPS 24 (no version bump, no new row content).
        overlay.write(page, if (renamed === page) page else withTitleVersion(renamed))
    }

    /** docs/rtc-r5.md §6: integrate the delta into the title's text CRDT; ids must be the author's own. */
    private suspend fun pageTitleDelta(change: Change.PageTitleDelta) {
        requirePageId(change.pageId, "pageId")
        for (insert in change.delta.inserts) {
            if (insert.id.replica != operation.deviceId) {
                reject(RejectionReason.Malformed, "inserted characters must use the operation's device as replica")
            }
            requireText(insert.text, OperationLimits.MAX_TITLE_LENGTH, "inserted title text")
        }
        val page = existingPage(change.pageId)
        when (val write = PageTitles.integrate(page, change.delta)) {
            BlockTexts.TextWrite.Unchanged -> Unit
            is BlockTexts.TextWrite.Failed -> reject(RejectionReason.Malformed, write.reason)
            is BlockTexts.TextWrite.Written -> overlay.write(page, withTitleVersion(PageTitles.written(page, write)))
        }
    }

    /**
     * A confirmed title write counts the page's own title version up by one (docs/rtc-r5.md §6, like [withTextVersion]
     * for blocks); a local one leaves it unchanged.
     */
    private fun withTitleVersion(page: Page): Page {
        if (!context.isConfirmed) return page
        return page.copy(titleVersion = page.titleVersion + 1)
    }

    private suspend fun pageMove(change: Change.PageMove) {
        requirePageId(change.pageId, "pageId")
        change.parentId?.let { requirePageId(it, "parentId") }
        requirePosition(change.position)
        val page = existingPage(change.pageId)
        requireValidNewParent(page, change.parentId)
        overlay.write(page, page.copy(parentId = change.parentId, position = change.position))
    }

    private suspend fun pageDelete(change: Change.PageDelete) {
        requirePageId(change.pageId, "pageId")
        val page = existingPage(change.pageId)
        if (page.deleted) return
        val deletedAt = context.receivedAt ?: operation.createdAt
        overlay.write(page, page.copy(deleted = true, deletedAt = deletedAt))
    }

    /**
     * Validates a purge and writes nothing (see [Change.PagePurge]): the page exists, isn't a description page, is in
     * the trash, and the operation holds only purges (they aren't undoable and don't mix with edits).
     */
    private suspend fun pagePurge(change: Change.PagePurge) {
        requirePageId(change.pageId, "pageId")
        if (operation.changes.any { it !is Change.PagePurge }) {
            reject(RejectionReason.Malformed, "page.purge can't be combined with other kinds")
        }
        val page = existingPage(change.pageId)
        if (page.descriptionOf != null) reject(RejectionReason.NotPossible, "a description page can't be purged")
        val inTrash = page.deleted || overlay.parentChain(page.id).any { ancestorId -> overlay.page(ancestorId)?.deleted == true }
        if (!inTrash) reject(RejectionReason.NotPossible, "the page is not in the trash")
    }

    private suspend fun pageRestore(change: Change.PageRestore) {
        requirePageId(change.pageId, "pageId")
        change.parentId?.let { requirePageId(it, "parentId") }
        val position = change.position
        if (position == null && change.parentId != null) {
            reject(RejectionReason.Malformed, "page.restore with a parentId needs a position")
        }
        val page = existingPage(change.pageId)
        var restored = page.copy(deleted = false, deletedAt = null)
        if (position != null) {
            requirePosition(position)
            requireValidNewParent(page, change.parentId)
            restored = restored.copy(parentId = change.parentId, position = position)
        }
        overlay.write(page, restored)
    }

    private suspend fun blockCreate(change: Change.BlockCreate) {
        requireBlockId(change.blockId)
        requirePageId(change.pageId, "pageId")
        requirePosition(change.position)
        requireText(change.text, OperationLimits.MAX_TEXT_LENGTH, "text", wholeText = true)
        if (overlay.block(change.blockId) != null) reject(RejectionReason.AlreadyExists, "block ${change.blockId}")
        existingPage(change.pageId)
        val created = Block(change.blockId, change.pageId, change.position, change.text)
        overlay.write(null, withTextVersion(created))
    }

    /**
     * A full-text replace applies as a deterministic diff delta of the author's diff replica (docs/rtc.md §2.4,
     * [BlockTexts]), current base or stale alike: the text ends up as written, and concurrent deltas keep merging. A
     * stale base still gets the server's conflict copy (§6.5, [detectTextConflict]), unchanged.
     */
    private suspend fun blockEditText(change: Change.BlockEditText) {
        requireBlockId(change.blockId)
        requireText(change.text, OperationLimits.MAX_TEXT_LENGTH, "text")
        if (change.baseTextVersion < 0) reject(RejectionReason.Malformed, "baseTextVersion is negative")
        val block = existingBlock(change.blockId)
        if (BlockTexts.addsUnpairedSurrogates(block.text, change.text)) reject(RejectionReason.Malformed, "text would hold a lone surrogate")
        overlay.write(block, withTextVersion(textWritten(block, change.text)))
    }

    /** docs/rtc.md §2.3: integrate the delta into the block's text CRDT; ids must be the author's own. */
    private suspend fun blockTextDelta(change: Change.BlockTextDelta) {
        requireBlockId(change.blockId)
        for (insert in change.delta.inserts) {
            if (insert.id.replica != operation.deviceId) {
                reject(RejectionReason.Malformed, "inserted characters must use the operation's device as replica")
            }
            requireText(insert.text, OperationLimits.MAX_TEXT_LENGTH, "inserted text")
        }
        val block = existingBlock(change.blockId)
        when (val write = BlockTexts.integrate(block, change.delta, context.allowsOverLimitText)) {
            BlockTexts.TextWrite.Unchanged -> Unit
            is BlockTexts.TextWrite.Failed -> reject(RejectionReason.Malformed, write.reason)
            is BlockTexts.TextWrite.Written ->
                overlay.write(block, withTextVersion(block.copy(text = write.text, textState = write.textState)))
        }
    }

    /**
     * docs/rtc-r5.md §3.1: the epoch reset. Pure: applies only to a block at [Change.BlockReseed.atTextVersion] that has
     * a state; text and `textDeviceId` stay, the version moves on by one and is recorded as `reseededAt`.
     */
    private suspend fun blockReseed(change: Change.BlockReseed) {
        requireBlockId(change.blockId)
        if (change.atTextVersion < 0 || change.atTextVersion >= io.hiki.core.text.BlockText.MAX_SEED_VERSION) {
            reject(RejectionReason.Malformed, "block.reseed atTextVersion out of range")
        }
        val block = overlay.block(change.blockId) ?: return
        if (block.textVersion != change.atTextVersion || block.textState == null) return
        val reseededAt = change.atTextVersion + 1
        overlay.write(block, block.copy(textState = null, textVersion = reseededAt, reseededAt = reseededAt))
    }

    /**
     * docs/rtc-r5.md §5.1: the items after [Change.BlockSplit.after] move with their ids into the new block (or a deleted
     * block that is restored, reviving its tombstones of them); the source keeps them as tombstones.
     */
    private suspend fun blockSplit(change: Change.BlockSplit) {
        requireBlockId(change.blockId)
        requireBlockId(change.newBlockId)
        requirePosition(change.position)
        if (change.blockId == change.newBlockId) reject(RejectionReason.Malformed, "block.split into the block itself")
        val after = change.after?.let { text ->
            if (text.length > MAX_CHAR_ID_LENGTH) reject(RejectionReason.Malformed, "block.split after is too long")
            change.afterId ?: reject(RejectionReason.Malformed, "block.split after is not a character id")
        }
        val block = existingBlock(change.blockId)
        // An existing block takes the items back (the undo of a merge: in the trash, or restored by someone meanwhile).
        val restored = overlay.block(change.newBlockId)
        val sourceState = BlockTexts.stateOf(block) ?: reject(RejectionReason.Malformed, "block ${block.id} has an unreadable text state")
        val targetBefore = restored ?: Block(change.newBlockId, block.pageId, change.position, "")
        val targetState = BlockTexts.stateOf(targetBefore) ?: reject(RejectionReason.Malformed, "block ${change.newBlockId} has an unreadable text state")
        val moved = io.hiki.core.text.TextMoves.split(sourceState, block.id, after, targetState, change.newBlockId)
            ?: reject(RejectionReason.NotFound, "block.split: character $after is not in block ${block.id}")
        if (moved.collisions > 0) reject(RejectionReason.Malformed, "block.split: ${moved.collisions} characters of block ${block.id} have ids block ${change.newBlockId} shows already")
        val source = if (moved.sourceChanged) movedRow(block, moved.source) else block
        val targetRow = if (moved.targetChanged || restored == null) movedRow(targetBefore, moved.target) else targetBefore
        // A restored block comes back where it was (the undo of a merge, which never moved it).
        val target = if (restored == null) targetRow else targetRow.copy(deleted = false)
        if (source != block) overlay.write(block, withTextVersion(source))
        overlay.write(restored, if (targetRow != targetBefore || restored == null) withTextVersion(target) else target)
        carryCommentsOnMove(overlay, block, target, moved, merge = false)
        context.textMoves?.moved(TextMoveRecord(block.id, change.newBlockId, moved.ranges, moved.target.seedVersion))
    }

    /**
     * docs/rtc-r5.md §5.1: every item of the block moves with its id to the end of [Change.BlockMerge.into] (or back into
     * its tombstones there); the block goes to the trash, its items staying as tombstones.
     */
    private suspend fun blockMerge(change: Change.BlockMerge) {
        requireBlockId(change.blockId)
        requireBlockId(change.into)
        if (change.blockId == change.into) reject(RejectionReason.Malformed, "block.merge into the block itself")
        val block = existingBlock(change.blockId)
        val into = existingBlock(change.into)
        val sourceState = BlockTexts.stateOf(block) ?: reject(RejectionReason.Malformed, "block ${block.id} has an unreadable text state")
        if (sourceState.length == 0) {
            // No live item (a second merge of the same block, an empty block): nothing moves, the block goes to the trash.
            if (!block.deleted) overlay.write(block, block.copy(deleted = true))
            return
        }
        val targetState = BlockTexts.stateOf(into) ?: reject(RejectionReason.Malformed, "block ${into.id} has an unreadable text state")
        val moved = io.hiki.core.text.TextMoves.merge(sourceState, block.id, targetState, into.id)
        if (moved.collisions > 0) reject(RejectionReason.Malformed, "block.merge: ${moved.collisions} characters of block ${block.id} have ids block ${into.id} shows already")
        val target = if (moved.targetChanged) movedRow(into, moved.target) else into
        val source = if (moved.sourceChanged) movedRow(block, moved.source) else block
        if (target != into) overlay.write(into, withTextVersion(target))
        when {
            source != block -> overlay.write(block, withTextVersion(source).copy(deleted = true))
            !block.deleted -> overlay.write(block, block.copy(deleted = true))
        }
        carryCommentsOnMove(overlay, block, target, moved, merge = true)
        context.textMoves?.moved(TextMoveRecord(block.id, into.id, moved.ranges, moved.target.seedVersion))
    }

    /**
     * [block] holding [state] after a move: its text and encoded state, checked like every text write (no lone surrogate
     * added, the limits, a state that decodes back); [block] itself when nothing changed.
     */
    private fun movedRow(block: Block, state: io.hiki.core.text.BlockText): Block {
        val write = BlockTexts.checkedMove(state, block.text, context.allowsOverLimitText)
        return when (write) {
            BlockTexts.TextWrite.Unchanged -> block
            is BlockTexts.TextWrite.Written ->
                if (write.text == block.text && write.textState == block.textState) block else block.copy(text = write.text, textState = write.textState)
            is BlockTexts.TextWrite.Failed -> reject(RejectionReason.Malformed, "block ${block.id}: ${write.reason}")
        }
    }

    /** [block] with [newText] written through its text CRDT as a diff of the author ([BlockTexts.diffOrPlain]). */
    private fun textWritten(block: Block, newText: String): Block =
        BlockTexts.diffOrPlain(block, newText, operation.deviceId, context.allowsOverLimitText)
            ?: reject(RejectionReason.Malformed, "block ${block.id}: the text state would exceed its limits")

    private suspend fun blockMove(change: Change.BlockMove) {
        requireBlockId(change.blockId)
        requirePageId(change.pageId, "pageId")
        requirePosition(change.position)
        val block = existingBlock(change.blockId)
        existingPage(change.pageId)
        moveCommentsWithBlock(overlay, block, change.pageId)
        overlay.write(block, block.copy(pageId = change.pageId, position = change.position))
    }

    private suspend fun blockDelete(change: Change.BlockDelete) {
        requireBlockId(change.blockId)
        change.seen?.let { seen ->
            // A state holds at most MAX_REPLICAS replicas; a device sends at most MAX_RANGES ranges in all.
            if (seen.size > io.hiki.core.text.BlockText.MAX_REPLICAS) reject(RejectionReason.Malformed, "block.delete seen has too many replicas")
            if (seen.sumOf { it.ranges.size / 2 } > io.hiki.core.text.TextSeenRanges.MAX_RANGES) reject(RejectionReason.Malformed, "block.delete seen has too many ranges")
            val badEntry = seen.any { entry ->
                entry.replica.value.isEmpty() || entry.replica.value.length > MAX_SEEN_REPLICA_LENGTH || entry.ranges.size % 2 != 0 ||
                    (0 until entry.ranges.size / 2).any { i ->
                        val start = entry.ranges[2 * i]
                        val length = entry.ranges[2 * i + 1]
                        start < 0 || length < 1 || length > Int.MAX_VALUE || start > Long.MAX_VALUE - length
                    }
            }
            if (badEntry) reject(RejectionReason.Malformed, "block.delete seen has a bad entry")
        }
        val block = existingBlock(change.blockId)
        overlay.write(block, block.copy(deleted = true))
    }

    private suspend fun blockRestore(change: Change.BlockRestore) {
        requireBlockId(change.blockId)
        val block = existingBlock(change.blockId)
        overlay.write(block, block.copy(deleted = false))
    }

    /** docs/databases.md D1.3: validate the value on its own, then write the block's new canonical text (or nothing). */
    private suspend fun databaseSet(change: Change.DatabaseSet) {
        requireBlockId(change.blockId)
        if (change.value == null && !change.field.acceptsNull) reject(RejectionReason.Malformed, "database.set of this field needs a value")
        try {
            validateFieldValue(change.field, change.value)
        } catch (invalid: InvalidDatabaseValue) {
            reject(RejectionReason.Malformed, invalid.message ?: "bad database value")
        }
        val block = existingBlock(change.blockId)
        val config = parseDatabaseBlock(block.text) ?: return
        val changed = withField(config, change.field, change.value) ?: return
        if (changed.views.size > DatabaseLimits.MAX_SLOTS) reject(RejectionReason.Malformed, "more than ${DatabaseLimits.MAX_SLOTS} view slots")
        val text = renderDatabaseBlock(changed)
        if (text.length > DatabaseLimits.MAX_CONFIG_LENGTH) reject(RejectionReason.Malformed, "database config longer than ${DatabaseLimits.MAX_CONFIG_LENGTH}")
        if (text == block.text) return
        overlay.write(block, withTextVersion(textWritten(block, text)))
    }

    /**
     * docs/canvas.md §2.4: validate the value on its own, then its references (a frame or a member's head is a block of
     * the same page; a frame is a frame item and not inside another frame), then write the block's new placement. A
     * block that is not on a canvas page, or a field its placement doesn't have, is an accepted no-op.
     */
    private suspend fun canvasSet(change: Change.CanvasSet) {
        requireBlockId(change.blockId)
        try {
            io.hiki.core.canvas.validateCanvasValue(change.field, change.value)
        } catch (invalid: io.hiki.core.canvas.InvalidCanvasValue) {
            reject(RejectionReason.Malformed, invalid.message ?: "bad canvas value")
        }
        val block = existingBlock(change.blockId)
        val page = overlay.page(block.pageId)
        if (page == null || !page.isCanvas) return
        val stored = io.hiki.core.canvas.withCanvasField(block.canvas, change.field, change.value)
        if (stored == block.canvas) return
        when (val placement = io.hiki.core.canvas.CanvasJson.parse(stored)) {
            is io.hiki.core.canvas.CanvasPlacement.Member -> {
                if (placement.head == block.id) reject(RejectionReason.Malformed, "a block is not its own head")
                val head = existingBlock(placement.head)
                if (head.pageId != block.pageId) reject(RejectionReason.Malformed, "the head ${head.id} is on another page")
            }
            is io.hiki.core.canvas.CanvasPlacement.Item -> {
                // C2: an arrow's ends name items of the same page (a missing one is drawn loose, §2.5), never itself.
                for (end in listOfNotNull(placement.connector?.from, placement.connector?.to)) {
                    val target = (end as? io.hiki.core.canvas.ConnectorEnd.OnItem)?.item ?: continue
                    if (target == block.id) reject(RejectionReason.Malformed, "an arrow does not end on itself")
                    val targetBlock = overlay.block(target)
                    if (targetBlock != null && targetBlock.pageId != block.pageId) reject(RejectionReason.Malformed, "the arrow end $target is on another page")
                }
                placement.at.frame?.let { frameId ->
                    if (frameId == block.id) reject(RejectionReason.Malformed, "an item is not its own frame")
                    if (placement.kind == io.hiki.core.canvas.ItemKind.Frame) reject(RejectionReason.Malformed, "frames do not nest")
                    val frame = existingBlock(frameId)
                    if (frame.pageId != block.pageId) reject(RejectionReason.Malformed, "the frame $frameId is on another page")
                    val framePlacement = io.hiki.core.canvas.CanvasJson.parse(frame.canvas)
                    if (framePlacement != null && (framePlacement !is io.hiki.core.canvas.CanvasPlacement.Item || framePlacement.kind != io.hiki.core.canvas.ItemKind.Frame)) {
                        reject(RejectionReason.Malformed, "block $frameId is not a frame")
                    }
                }
            }
            null -> {}
        }
        if (stored != null && stored.length > io.hiki.core.canvas.CanvasLimits.MAX_PLACEMENT_LENGTH) {
            reject(RejectionReason.Malformed, "placement longer than ${io.hiki.core.canvas.CanvasLimits.MAX_PLACEMENT_LENGTH}")
        }
        overlay.write(block, block.copy(canvas = stored))
    }

    /**
     * G23: the compare-and-set of a rename's formula rewrite (see [Change.RewriteFormula]). Validated on its own; a
     * target that doesn't hold `from` now writes nothing.
     */
    private suspend fun rewriteFormula(change: Change.RewriteFormula) {
        requireText(change.from, OperationLimits.MAX_TEXT_LENGTH, "from")
        requireText(change.to, OperationLimits.MAX_TEXT_LENGTH, "to")
        when (val target = change.target) {
            is BlockFormulaTarget -> {
                requireBlockId(target.blockId)
                if (target is BlockFormulaTarget.Inline && (!isWritableInlineCode(change.from) || !isWritableInlineCode(change.to))) {
                    reject(RejectionReason.Malformed, "formula.rewrite of an inline formula needs code that is one formula")
                }
                val block = existingBlock(target.blockId)
                val text = rewriteFormulaInBlock(target, block.text, change.from, change.to) ?: return
                if (text == block.text) return
                if (target is BlockFormulaTarget.Inline) {
                    requireText(text, OperationLimits.MAX_TEXT_LENGTH, "text")
                    overlay.write(block, textWritten(block, text))
                } else {
                    if (text.length > DatabaseLimits.MAX_CONFIG_LENGTH) reject(RejectionReason.Malformed, "database config longer than ${DatabaseLimits.MAX_CONFIG_LENGTH}")
                    overlay.write(block, withTextVersion(textWritten(block, text)))
                }
            }
            // D5: a computed property's formula, compare-and-set like the blocks' (the same checks as property.setFormula).
            is io.hiki.core.databases.FormulaTarget.Computed -> {
                if (!io.hiki.core.model.isValidUuid(target.propertyId.value)) reject(RejectionReason.Malformed, "propertyId is not a UUID")
                io.hiki.core.databases.validateCode(io.hiki.core.databases.StoredCode(change.to))?.let { reject(RejectionReason.Malformed, "formula: $it") }
                val property = overlay.property(target.propertyId) ?: reject(RejectionReason.NotFound, "property ${target.propertyId}")
                val formula = property.formula ?: return
                if (formula.text != change.from || change.from == change.to) return
                overlay.write(property, property.copy(formula = formula.copy(text = change.to)))
            }
            // D11: a saved view's query or footer; lands on a deleted saved view too, like `savedView.set`.
            is io.hiki.core.databases.SavedViewFormulaTarget -> {
                if (!io.hiki.core.model.isValidUuid(target.savedViewId.value)) reject(RejectionReason.Malformed, "savedViewId is not a UUID")
                val row = overlay.savedView(target.savedViewId) ?: reject(RejectionReason.NotFound, "saved view ${target.savedViewId}")
                val config = io.hiki.core.databases.rewriteFormulaInSavedView(target, row.config, change.from, change.to) ?: return
                if (config == row.config) return
                if (config.length > DatabaseLimits.MAX_CONFIG_LENGTH) reject(RejectionReason.Malformed, "saved view longer than ${DatabaseLimits.MAX_CONFIG_LENGTH}")
                overlay.write(row, row.copy(config = config))
            }
        }
    }

    /**
     * G22: a shareable property's rename in the view configs at the target (see [Change.RenameSharedField]). Validated
     * on its own; a config that doesn't name the old key (or can't be read) writes nothing.
     */
    private suspend fun renameSharedField(change: Change.RenameSharedField) {
        io.hiki.core.databases.validateSharedFieldRename(change)?.let { reject(RejectionReason.Malformed, it) }
        fun renamed(view: io.hiki.core.databases.ViewConfig) =
            io.hiki.core.databases.renameSharedField(view, change.shareKey, change.from, change.to, change.keep)
        when (val target = change.target) {
            is io.hiki.core.databases.SharedFieldTarget.Block -> {
                requireBlockId(target.blockId)
                val block = existingBlock(target.blockId)
                val config = parseDatabaseBlock(block.text) ?: return
                val views = config.views.mapValues { (_, slot) -> if (slot is io.hiki.core.databases.ViewSlot.Local) slot.copy(view = renamed(slot.view)) else slot }
                if (views == config.views) return
                val text = renderDatabaseBlock(config.copy(views = views))
                if (text.length > DatabaseLimits.MAX_CONFIG_LENGTH) reject(RejectionReason.Malformed, "database config longer than ${DatabaseLimits.MAX_CONFIG_LENGTH}")
                if (text == block.text) return
                overlay.write(block, withTextVersion(textWritten(block, text)))
            }
            is io.hiki.core.databases.SharedFieldTarget.SavedView -> {
                if (!io.hiki.core.model.isValidUuid(target.savedViewId.value)) reject(RejectionReason.Malformed, "savedViewId is not a UUID")
                val row = overlay.savedView(target.savedViewId) ?: reject(RejectionReason.NotFound, "saved view ${target.savedViewId}")
                val view = io.hiki.core.databases.parseSavedViewConfig(row.config) ?: return
                val config = io.hiki.core.databases.renderSavedViewConfig(renamed(view))
                if (config == row.config) return
                if (config.length > DatabaseLimits.MAX_CONFIG_LENGTH) reject(RejectionReason.Malformed, "saved view longer than ${DatabaseLimits.MAX_CONFIG_LENGTH}")
                overlay.write(row, row.copy(config = config))
            }
        }
    }

    /**
     * Copies the live blocks of `fromPageId` onto `toPageId` (ui-types.md T5): set-based, ids derived from the target
     * page and the source block, positions and text kept. Sources are read before anything is written, so copying a
     * page onto itself copies each block once.
     */
    private suspend fun pageCopyBlocks(change: Change.PageCopyBlocks) {
        requirePageId(change.fromPageId, "fromPageId")
        requirePageId(change.toPageId, "toPageId")
        existingPage(change.fromPageId)
        existingPage(change.toPageId)
        val sources = copiedBlockSources(overlay, change.fromPageId)
        for (source in sources) {
            val copyId = copiedBlockIdOf(change.toPageId, source.id)
            if (overlay.block(copyId) != null) reject(RejectionReason.AlreadyExists, "block $copyId")
        }
        val copiedIds = sources.associate { it.id to copiedBlockIdOf(change.toPageId, it.id) }
        for (source in sources) {
            // docs/canvas.md §2.4: placements are copied with their references (heads, frames, connector ends) remapped.
            val placement = source.canvas?.let { io.hiki.core.canvas.remapPlacement(it, copiedIds) }
            val copy = Block(copiedBlockIdOf(change.toPageId, source.id), change.toPageId, source.position, source.text, canvas = placement)
            overlay.write(null, withTextVersion(copy))
        }
    }

    /**
     * Creates (or brings back) a type's hidden description page (ui-types.md T1). Idempotent, so two devices that
     * both start a description offline end up with one page holding both devices' blocks.
     */
    private suspend fun typeCreateDescription(change: Change.TypeCreateDescription) {
        requirePageId(change.pageId, "pageId")
        if (!isValidUuid(change.typeId.value)) reject(RejectionReason.Malformed, "typeId is not a UUID")
        if (change.pageId != descriptionPageIdOf(change.typeId)) {
            reject(RejectionReason.Malformed, "pageId is not the description page id of type ${change.typeId}")
        }
        overlay.type(change.typeId) ?: reject(RejectionReason.NotFound, "type ${change.typeId}")
        val existing = overlay.page(change.pageId)
        when {
            existing == null -> overlay.write(
                null,
                Page(change.pageId, parentId = null, DESCRIPTION_PAGE_POSITION, title = "", descriptionOf = change.typeId),
            )
            existing.descriptionOf != change.typeId -> reject(RejectionReason.AlreadyExists, "page ${change.pageId}")
            existing.deleted -> overlay.write(existing, existing.copy(deleted = false, deletedAt = null))
        }
    }

    /** A type's description page has no subpages (ui-types.md T1). */
    private fun requireNotDescriptionParent(parent: Page) {
        if (parent.isTypeDescription) reject(RejectionReason.Malformed, "page ${parent.id} is a type's description page")
    }

    /**
     * A confirmed text write counts the block's own text version up by one and records the device (OPS_VERSION 14,
     * accounts.md A18: row-local versions, no server sequence on the wire); a local one leaves both unchanged. [block]
     * is the new row built from the block as it is in the overlay now (a new block starts at 0), so the version only
     * ever grows per block and the conflict rule (§6.5, `textVersion > baseTextVersion`) means what it meant when it
     * was the server sequence.
     */
    private fun withTextVersion(block: Block): Block {
        if (!context.isConfirmed) return block
        return block.copy(textVersion = block.textVersion + 1, textDeviceId = operation.deviceId)
    }

    private suspend fun existingPage(pageId: PageId): Page =
        overlay.page(pageId) ?: reject(RejectionReason.NotFound, "page $pageId")

    private suspend fun existingBlock(blockId: BlockId): Block =
        overlay.block(blockId) ?: reject(RejectionReason.NotFound, "block $blockId")

    /** [page] may move under [newParentId]: the parent exists, no cycle, and the tree stays within the depth limit. */
    private suspend fun requireValidNewParent(page: Page, newParentId: PageId?) {
        if (page.isTypeDescription) reject(RejectionReason.Malformed, "a type's description page has no place in the tree")
        if (newParentId != null) {
            if (newParentId == page.id) reject(RejectionReason.Cycle, "page $newParentId would be its own parent")
            requireNotDescriptionParent(existingPage(newParentId))
            if (page.id in overlay.parentChain(newParentId)) {
                reject(RejectionReason.Cycle, "page ${page.id} would move under its own subpage $newParentId")
            }
        }
        val allowedHeight = OperationLimits.MAX_TREE_DEPTH - depthUnder(newParentId)
        requireDepthAllowed(page.id, newParentId, subtreeHeight(page.id, allowedHeight))
    }

    /** Rejects if a page with a subtree of [subtreeHeight] levels below it cannot sit under [parentId]. */
    private suspend fun requireDepthAllowed(pageId: PageId, parentId: PageId?, subtreeHeight: Int) {
        if (parentId != null) existingPage(parentId)
        val depth = depthUnder(parentId)
        if (depth + subtreeHeight > OperationLimits.MAX_TREE_DEPTH) {
            reject(RejectionReason.TreeTooDeep, "page $pageId would be deeper than ${OperationLimits.MAX_TREE_DEPTH}")
        }
    }

    /** Depth of a page placed under [parentId]; a top-level page has depth 1. */
    private suspend fun depthUnder(parentId: PageId?): Int =
        if (parentId == null) 1 else overlay.parentChain(parentId).size + 2

    /** Levels of subpages below [pageId] (0 for a leaf); stops counting once it exceeds [limit]. */
    private suspend fun subtreeHeight(pageId: PageId, limit: Int): Int {
        var height = 0
        var level = listOf(pageId)
        while (height <= limit) {
            val nextLevel = level.flatMap { parentId -> overlay.childPages(parentId).map { it.id } }
            if (nextLevel.isEmpty()) break
            height++
            level = nextLevel
        }
        return height
    }
}

/** The position every description page gets; they are never siblings of anything shown (ui-types.md T1). */
private val DESCRIPTION_PAGE_POSITION: FractionalIndex = FractionalIndex.between(null, null)

/** The blocks `page.copyBlocks` copies from [pageId]: the live ones, in display order. Shared by apply and its inverse. */
internal suspend fun copiedBlockSources(reader: TreeReader, pageId: PageId): List<Block> =
    reader.blocksOfPage(pageId).filter { !it.deleted }.sortedWith(blockOrder)

internal fun requirePageId(pageId: PageId, field: String) {
    if (!isValidUuid(pageId.value)) reject(RejectionReason.Malformed, "$field is not a UUID")
}

private fun requireBlockId(blockId: BlockId) {
    if (!isValidUuid(blockId.value)) reject(RejectionReason.Malformed, "blockId is not a UUID")
}

internal fun requirePosition(position: FractionalIndex) {
    if (position.key.length > OperationLimits.MAX_POSITION_LENGTH) {
        reject(RejectionReason.Malformed, "position longer than ${OperationLimits.MAX_POSITION_LENGTH}")
    }
}

/** At most [maxLength] chars and no control characters other than `\n` and `\t`. */
/**
 * [wholeText]: [text] is a whole new text (a title, a new block's text), which must not hold a lone surrogate (docs/rtc.md
 * §2.3, "Surrogates": the server's SQLite would store `?`). Not for an inserted piece (a delta's code-unit hunk may be
 * half a pair whose other half is already there) nor a rewrite of existing text (`BlockTexts` counts instead).
 */
internal fun requireText(text: String, maxLength: Int, field: String, wholeText: Boolean = false) {
    if (text.length > maxLength) reject(RejectionReason.Malformed, "$field longer than $maxLength")
    if (text.any { it.isISOControl() && it != '\n' && it != '\t' }) {
        reject(RejectionReason.Malformed, "$field contains control characters")
    }
    if (wholeText && io.hiki.core.text.Surrogates.unpairedCount(text) > 0) {
        reject(RejectionReason.Malformed, "$field holds a lone surrogate")
    }
}

/** Checks a title or text the same way [applyOperation] does; for UIs that validate before emitting (§5.2). */
fun isAcceptableTitle(title: String): Boolean =
    title.length <= OperationLimits.MAX_TITLE_LENGTH && title.none { it.isISOControl() && it != '\n' && it != '\t' }

fun isAcceptableText(text: String): Boolean =
    text.length <= OperationLimits.MAX_TEXT_LENGTH && text.none { it.isISOControl() && it != '\n' && it != '\t' }
