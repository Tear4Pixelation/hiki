package io.hiki.core.operations

import io.hiki.core.databases.SavedViewId
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.ThreadId
import io.hiki.core.model.Block
import io.hiki.core.model.CommentRow
import io.hiki.core.model.CommentThreadRow
import io.hiki.core.model.BlockId
import io.hiki.core.model.SavedView
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.Row
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath
import io.hiki.core.ordering.FractionalIndex

/** Point lookups of rows, including deleted ones. Enough to compute inverses and evaluate undo preconditions. */
interface RowReader {
    /** The page with this id, including deleted ones; null if it does not exist. */
    suspend fun page(pageId: PageId): Page?

    /** The block with this id, including deleted ones; null if it does not exist. */
    suspend fun block(blockId: BlockId): Block?

    /** The type with this id, including deleted ones (docs/properties.md §1.1). */
    suspend fun type(typeId: TypeId): TypeDefinition?

    /** The property definition with this id, including deleted ones. */
    suspend fun property(propertyId: PropertyId): PropertyDefinition?

    /** The membership row of ([pageId], [typeId]), including deleted ones. */
    suspend fun membership(pageId: PageId, typeId: TypeId): TypeMembership?

    /** The value row at [path] on [pageId], including deleted ones. */
    suspend fun value(pageId: PageId, path: ValuePath): PropertyValueRow?

    /** Every value row (including deleted ones) carrying the bulk mark [mark] (docs/properties.md §2.3). */
    suspend fun valuesMarked(mark: String): List<PropertyValueRow>

    /** [pageId]'s preview override at [path], including removed ones (show = null). */
    suspend fun previewOverride(pageId: PageId, path: ValuePath): PagePreviewOverride?

    /** The saved view with this id, including deleted ones (docs/databases.md D11). */
    suspend fun savedView(savedViewId: SavedViewId): SavedView?

    /** The comment thread with this id, including deleted ones (docs/comments.md §7). */
    suspend fun commentThread(threadId: ThreadId): CommentThreadRow? = null

    /** The comment with this id, including deleted ones. */
    suspend fun comment(commentId: CommentId): CommentRow? = null

    /** Every comment of [threadId], including deleted ones, in no particular order. */
    suspend fun commentsOfThread(threadId: ThreadId): List<CommentRow> = emptyList()

    /** The iteration with this id, including deleted ones (docs/iterations.md §7.4). */
    suspend fun pageIteration(iterationId: io.hiki.core.iterations.IterationId): io.hiki.core.model.PageIterationRow? = null

    /** Every iteration of [pageId], including deleted ones, in no particular order. */
    suspend fun pageIterationsOfPage(pageId: PageId): List<io.hiki.core.model.PageIterationRow> = emptyList()
}

/** [RowReader] plus the tree and set queries [applyOperation] needs (cycle and depth checks, bulk changes). */
interface TreeReader : RowReader {
    /**
     * The ancestors of [pageId], parent first, top-level page last; [pageId] itself is not included. Empty for a
     * top-level or missing page. At most [OperationLimits.MAX_TREE_DEPTH] entries, so a corrupt cyclic chain ends.
     */
    suspend fun parentChain(pageId: PageId): List<PageId>

    /** The direct subpages of [parentId] (null = the top-level pages), including deleted ones, in no particular order. */
    suspend fun childPages(parentId: PageId?): List<Page>

    /** The blocks of [pageId], including deleted ones, in no particular order (`page.copyBlocks`, ui-types.md T5). */
    suspend fun blocksOfPage(pageId: PageId): List<Block>

    /** The properties of [typeId], including deleted ones, in no particular order. */
    suspend fun propertiesOfType(typeId: TypeId): List<PropertyDefinition>

    /** The membership rows of [pageId], including deleted ones. */
    suspend fun membershipsOfPage(pageId: PageId): List<TypeMembership>

    /** The non-deleted membership rows of [typeId] (the pages that declare it, whether or not the type is deleted). */
    suspend fun activeMembershipsOfType(typeId: TypeId): List<TypeMembership>

    /** The non-deleted value rows holding an instance of [typeId], on any page, at any depth. */
    suspend fun liveInstancesOf(typeId: TypeId): List<PropertyValueRow>

    /** Every value row of [pageId], including deleted ones, in no particular order. */
    suspend fun valuesOfPage(pageId: PageId): List<PropertyValueRow>

    /** Every preview override row of [pageId], including removed ones, in no particular order. */
    suspend fun previewOverridesOfPage(pageId: PageId): List<PagePreviewOverride>

    /** Every comment thread of [pageId], including deleted ones, in no particular order (docs/comments.md §7). */
    suspend fun commentThreadsOfPage(pageId: PageId): List<CommentThreadRow> = emptyList()
}

/**
 * Read access to the current state (docs/operations.md §2). Implemented in memory (tests, the convergence
 * simulation) and on SQLite (client and server), so apply never loads the whole dataset.
 *
 * All functions suspend because the web client reaches SQLite through a Web Worker.
 */
interface StateView : TreeReader {
    /**
     * Position of the first non-deleted block on the same page whose position is strictly greater than this block's,
     * or null if there is none (or the block does not exist). Used to place conflict copies (§6.5).
     */
    suspend fun nextSiblingPosition(blockId: BlockId): FractionalIndex?
}

/** Walks parent links through [lookup]; shared by the views that have no faster way. */
internal suspend fun walkParentChain(pageId: PageId, lookup: suspend (PageId) -> Page?): List<PageId> {
    val chain = ArrayList<PageId>()
    var currentParent = lookup(pageId)?.parentId
    while (currentParent != null && chain.size < OperationLimits.MAX_TREE_DEPTH) {
        chain.add(currentParent)
        currentParent = lookup(currentParent)?.parentId
    }
    return chain
}

/**
 * [base] plus rows written on top of it, without touching [base]. Set queries merge both, so overlays see rows that
 * moved in or out of a query's result. Shared by [applyOperation] (its per-operation overlay) and undo planning (its
 * preview).
 */
internal open class LayeredTreeReader(private val base: TreeReader) : TreeReader {
    protected val pagesWritten = LinkedHashMap<PageId, Page>()
    protected val blocksWritten = LinkedHashMap<BlockId, Block>()
    protected val typesWritten = LinkedHashMap<TypeId, TypeDefinition>()
    protected val propertiesWritten = LinkedHashMap<PropertyId, PropertyDefinition>()
    protected val membershipsWritten = LinkedHashMap<String, TypeMembership>()
    protected val valuesWritten = LinkedHashMap<String, PropertyValueRow>()
    protected val previewsWritten = LinkedHashMap<String, PagePreviewOverride>()
    protected val savedViewsWritten = LinkedHashMap<SavedViewId, SavedView>()
    protected val commentThreadsWritten = LinkedHashMap<ThreadId, CommentThreadRow>()
    protected val commentsWritten = LinkedHashMap<CommentId, CommentRow>()
    protected val pageIterationsWritten = LinkedHashMap<io.hiki.core.iterations.IterationId, io.hiki.core.model.PageIterationRow>()

    /** [valuesWritten] by page, so per-page queries stay linear when a bulk change writes many pages. */
    private val valuesWrittenByPage = HashMap<PageId, LinkedHashMap<String, PropertyValueRow>>()

    /** Records [row] as the current state of its entity. */
    protected fun put(row: Row) {
        when (row) {
            is Page -> pagesWritten[row.id] = row
            is Block -> blocksWritten[row.id] = row
            is TypeDefinition -> typesWritten[row.id] = row
            is PropertyDefinition -> propertiesWritten[row.id] = row
            is TypeMembership -> membershipsWritten[row.entityId] = row
            is PropertyValueRow -> {
                valuesWritten[row.entityId] = row
                valuesWrittenByPage.getOrPut(row.pageId) { LinkedHashMap() }[row.entityId] = row
            }
            is PagePreviewOverride -> previewsWritten[row.entityId] = row
            is SavedView -> savedViewsWritten[row.id] = row
            is CommentThreadRow -> commentThreadsWritten[row.id] = row
            is CommentRow -> commentsWritten[row.id] = row
            is io.hiki.core.model.PageIterationRow -> pageIterationsWritten[row.id] = row
        }
    }

    /** The row written for ([entityKind], [entityId]), or null if this layer has not written it. */
    protected fun written(row: Row): Row? = when (row) {
        is Page -> pagesWritten[row.id]
        is Block -> blocksWritten[row.id]
        is TypeDefinition -> typesWritten[row.id]
        is PropertyDefinition -> propertiesWritten[row.id]
        is TypeMembership -> membershipsWritten[row.entityId]
        is PropertyValueRow -> valuesWritten[row.entityId]
        is PagePreviewOverride -> previewsWritten[row.entityId]
        is SavedView -> savedViewsWritten[row.id]
        is CommentThreadRow -> commentThreadsWritten[row.id]
        is CommentRow -> commentsWritten[row.id]
        is io.hiki.core.model.PageIterationRow -> pageIterationsWritten[row.id]
    }

    override suspend fun commentThread(threadId: ThreadId): CommentThreadRow? = commentThreadsWritten[threadId] ?: base.commentThread(threadId)

    override suspend fun comment(commentId: CommentId): CommentRow? = commentsWritten[commentId] ?: base.comment(commentId)

    override suspend fun commentThreadsOfPage(pageId: PageId): List<CommentThreadRow> {
        val written = commentThreadsWritten.values.filter { it.pageId == pageId }
        val writtenIds = commentThreadsWritten.keys
        return base.commentThreadsOfPage(pageId).filter { it.id !in writtenIds } + written
    }

    override suspend fun commentsOfThread(threadId: ThreadId): List<CommentRow> {
        val written = commentsWritten.values.filter { it.threadId == threadId }
        val writtenIds = commentsWritten.keys
        return base.commentsOfThread(threadId).filter { it.id !in writtenIds } + written
    }

    override suspend fun pageIteration(iterationId: io.hiki.core.iterations.IterationId): io.hiki.core.model.PageIterationRow? =
        pageIterationsWritten[iterationId] ?: base.pageIteration(iterationId)

    override suspend fun pageIterationsOfPage(pageId: PageId): List<io.hiki.core.model.PageIterationRow> {
        val written = pageIterationsWritten.values.filter { it.pageId == pageId }
        val writtenIds = pageIterationsWritten.keys
        return base.pageIterationsOfPage(pageId).filter { it.id !in writtenIds } + written
    }

    override suspend fun savedView(savedViewId: SavedViewId): SavedView? = savedViewsWritten[savedViewId] ?: base.savedView(savedViewId)

    override suspend fun page(pageId: PageId): Page? = pagesWritten[pageId] ?: base.page(pageId)

    override suspend fun block(blockId: BlockId): Block? = blocksWritten[blockId] ?: base.block(blockId)

    override suspend fun type(typeId: TypeId): TypeDefinition? = typesWritten[typeId] ?: base.type(typeId)

    override suspend fun property(propertyId: PropertyId): PropertyDefinition? =
        propertiesWritten[propertyId] ?: base.property(propertyId)

    override suspend fun membership(pageId: PageId, typeId: TypeId): TypeMembership? =
        membershipsWritten[TypeMembership.entityIdOf(pageId, typeId)] ?: base.membership(pageId, typeId)

    override suspend fun value(pageId: PageId, path: ValuePath): PropertyValueRow? =
        valuesWritten[PropertyValueRow.entityIdOf(pageId, path)] ?: base.value(pageId, path)

    override suspend fun valuesMarked(mark: String): List<PropertyValueRow> =
        merged(base.valuesMarked(mark), valuesWritten) { it.bulkMark == mark }

    override suspend fun previewOverride(pageId: PageId, path: ValuePath): PagePreviewOverride? =
        previewsWritten[PagePreviewOverride.entityIdOf(pageId, path)] ?: base.previewOverride(pageId, path)

    override suspend fun previewOverridesOfPage(pageId: PageId): List<PagePreviewOverride> =
        merged(base.previewOverridesOfPage(pageId), previewsWritten) { it.pageId == pageId }

    override suspend fun parentChain(pageId: PageId): List<PageId> =
        if (pagesWritten.isEmpty()) base.parentChain(pageId) else walkParentChain(pageId) { page(it) }

    override suspend fun childPages(parentId: PageId?): List<Page> {
        if (pagesWritten.isEmpty()) return base.childPages(parentId)
        val children = LinkedHashMap<PageId, Page>()
        for (basePage in base.childPages(parentId)) {
            val current = pagesWritten[basePage.id] ?: basePage
            if (current.parentId == parentId) children[current.id] = current
        }
        for (written in pagesWritten.values) {
            if (written.parentId == parentId) children[written.id] = written
        }
        return children.values.toList()
    }

    override suspend fun blocksOfPage(pageId: PageId): List<Block> =
        merged(base.blocksOfPage(pageId), blocksWritten) { it.pageId == pageId }

    override suspend fun propertiesOfType(typeId: TypeId): List<PropertyDefinition> =
        merged(base.propertiesOfType(typeId), propertiesWritten) { it.typeId == typeId }

    override suspend fun membershipsOfPage(pageId: PageId): List<TypeMembership> =
        merged(base.membershipsOfPage(pageId), membershipsWritten) { it.pageId == pageId }

    override suspend fun activeMembershipsOfType(typeId: TypeId): List<TypeMembership> =
        merged(base.activeMembershipsOfType(typeId), membershipsWritten) { it.typeId == typeId && !it.deleted }

    override suspend fun liveInstancesOf(typeId: TypeId): List<PropertyValueRow> =
        merged(base.liveInstancesOf(typeId), valuesWritten) { !it.deleted && it.value == PropertyValue.Instance(typeId) }

    override suspend fun valuesOfPage(pageId: PageId): List<PropertyValueRow> =
        merged(base.valuesOfPage(pageId), valuesWrittenByPage[pageId].orEmpty()) { it.pageId == pageId }

    /**
     * A set query's result on this layer: the base rows replaced by their written versions, kept if they still match
     * [matches], plus written rows that newly match.
     */
    private fun <Key, RowType : Row> merged(
        baseRows: List<RowType>,
        writtenRows: Map<Key, RowType>,
        matches: (RowType) -> Boolean,
    ): List<RowType> {
        if (writtenRows.isEmpty()) return baseRows
        val result = LinkedHashMap<String, RowType>()
        for (baseRow in baseRows) {
            @Suppress("UNCHECKED_CAST")
            val current = (written(baseRow) as RowType?) ?: baseRow
            if (matches(current)) result[current.entityId] = current
        }
        for (writtenRow in writtenRows.values) {
            if (matches(writtenRow)) result[writtenRow.entityId] = writtenRow
        }
        return result.values.toList()
    }
}
