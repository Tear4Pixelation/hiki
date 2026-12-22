package io.hiki.core.operations

import io.hiki.core.databases.SavedViewId
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.SavedView
import io.hiki.core.model.EntityKind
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
import io.hiki.core.model.blockOrder
import io.hiki.core.ordering.FractionalIndex

/** An immutable copy of a whole state, for comparisons in tests and simulations. */
data class StateSnapshot(
    val pages: Map<PageId, Page>,
    val blocks: Map<BlockId, Block>,
    val types: Map<TypeId, TypeDefinition> = emptyMap(),
    val properties: Map<PropertyId, PropertyDefinition> = emptyMap(),
    val memberships: Map<String, TypeMembership> = emptyMap(),
    val values: Map<String, PropertyValueRow> = emptyMap(),
    val previews: Map<String, PagePreviewOverride> = emptyMap(),
    val savedViews: Map<SavedViewId, SavedView> = emptyMap(),
    val commentThreads: Map<io.hiki.core.comments.ThreadId, io.hiki.core.model.CommentThreadRow> = emptyMap(),
    val comments: Map<io.hiki.core.comments.CommentId, io.hiki.core.model.CommentRow> = emptyMap(),
    val pageIterations: Map<io.hiki.core.iterations.IterationId, io.hiki.core.model.PageIterationRow> = emptyMap(),
)

/**
 * A [StateView] over maps in memory. Used by tests, the convergence simulation and anything small enough to hold the
 * whole state. Not thread-safe.
 */
class InMemoryStateView(
    pages: Collection<Page> = emptyList(),
    blocks: Collection<Block> = emptyList(),
    propertyRows: Collection<Row> = emptyList(),
) : StateView {
    private val pagesById = LinkedHashMap<PageId, Page>()
    private val blocksById = LinkedHashMap<BlockId, Block>()
    private val typesById = LinkedHashMap<TypeId, TypeDefinition>()
    private val propertiesById = LinkedHashMap<PropertyId, PropertyDefinition>()
    private val membershipsById = LinkedHashMap<String, TypeMembership>()
    private val valuesById = LinkedHashMap<String, PropertyValueRow>()
    private val previewsById = LinkedHashMap<String, PagePreviewOverride>()
    private val savedViewsById = LinkedHashMap<SavedViewId, SavedView>()
    private val commentThreadsById = LinkedHashMap<io.hiki.core.comments.ThreadId, io.hiki.core.model.CommentThreadRow>()
    private val commentsById = LinkedHashMap<io.hiki.core.comments.CommentId, io.hiki.core.model.CommentRow>()
    private val pageIterationsById = LinkedHashMap<io.hiki.core.iterations.IterationId, io.hiki.core.model.PageIterationRow>()

    init {
        pages.forEach { pagesById[it.id] = it }
        blocks.forEach { blocksById[it.id] = it }
        propertyRows.forEach(::put)
    }

    val allPages: Collection<Page> get() = pagesById.values
    val allBlocks: Collection<Block> get() = blocksById.values
    val allTypes: Collection<TypeDefinition> get() = typesById.values
    val allProperties: Collection<PropertyDefinition> get() = propertiesById.values
    val allMemberships: Collection<TypeMembership> get() = membershipsById.values
    val allValues: Collection<PropertyValueRow> get() = valuesById.values
    val allPreviews: Collection<PagePreviewOverride> get() = previewsById.values
    val allSavedViews: Collection<SavedView> get() = savedViewsById.values

    override suspend fun savedView(savedViewId: SavedViewId): SavedView? = savedViewsById[savedViewId]

    val allCommentThreads: Collection<io.hiki.core.model.CommentThreadRow> get() = commentThreadsById.values

    val allComments: Collection<io.hiki.core.model.CommentRow> get() = commentsById.values

    override suspend fun commentThread(threadId: io.hiki.core.comments.ThreadId): io.hiki.core.model.CommentThreadRow? = commentThreadsById[threadId]

    override suspend fun comment(commentId: io.hiki.core.comments.CommentId): io.hiki.core.model.CommentRow? = commentsById[commentId]

    override suspend fun commentThreadsOfPage(pageId: PageId): List<io.hiki.core.model.CommentThreadRow> =
        commentThreadsById.values.filter { it.pageId == pageId }

    override suspend fun commentsOfThread(threadId: io.hiki.core.comments.ThreadId): List<io.hiki.core.model.CommentRow> =
        commentsById.values.filter { it.threadId == threadId }

    val allPageIterations: Collection<io.hiki.core.model.PageIterationRow> get() = pageIterationsById.values

    override suspend fun pageIteration(iterationId: io.hiki.core.iterations.IterationId): io.hiki.core.model.PageIterationRow? =
        pageIterationsById[iterationId]

    override suspend fun pageIterationsOfPage(pageId: PageId): List<io.hiki.core.model.PageIterationRow> =
        pageIterationsById.values.filter { it.pageId == pageId }

    override suspend fun page(pageId: PageId): Page? = pagesById[pageId]

    override suspend fun block(blockId: BlockId): Block? = blocksById[blockId]

    override suspend fun type(typeId: TypeId): TypeDefinition? = typesById[typeId]

    override suspend fun property(propertyId: PropertyId): PropertyDefinition? = propertiesById[propertyId]

    override suspend fun membership(pageId: PageId, typeId: TypeId): TypeMembership? =
        membershipsById[TypeMembership.entityIdOf(pageId, typeId)]

    override suspend fun value(pageId: PageId, path: ValuePath): PropertyValueRow? =
        valuesById[PropertyValueRow.entityIdOf(pageId, path)]

    override suspend fun valuesMarked(mark: String): List<PropertyValueRow> = valuesById.values.filter { it.bulkMark == mark }

    override suspend fun previewOverride(pageId: PageId, path: ValuePath): PagePreviewOverride? =
        previewsById[PagePreviewOverride.entityIdOf(pageId, path)]

    override suspend fun previewOverridesOfPage(pageId: PageId): List<PagePreviewOverride> =
        previewsById.values.filter { it.pageId == pageId }

    override suspend fun parentChain(pageId: PageId): List<PageId> = walkParentChain(pageId) { pagesById[it] }

    override suspend fun childPages(parentId: PageId?): List<Page> =
        pagesById.values.filter { it.parentId == parentId }

    override suspend fun blocksOfPage(pageId: PageId): List<Block> = blocksById.values.filter { it.pageId == pageId }

    override suspend fun propertiesOfType(typeId: TypeId): List<PropertyDefinition> =
        propertiesById.values.filter { it.typeId == typeId }

    override suspend fun membershipsOfPage(pageId: PageId): List<TypeMembership> =
        membershipsById.values.filter { it.pageId == pageId }

    override suspend fun activeMembershipsOfType(typeId: TypeId): List<TypeMembership> =
        membershipsById.values.filter { it.typeId == typeId && !it.deleted }

    override suspend fun liveInstancesOf(typeId: TypeId): List<PropertyValueRow> =
        valuesById.values.filter { !it.deleted && it.value == PropertyValue.Instance(typeId) }

    override suspend fun valuesOfPage(pageId: PageId): List<PropertyValueRow> = valuesById.values.filter { it.pageId == pageId }

    override suspend fun nextSiblingPosition(blockId: BlockId): FractionalIndex? {
        val block = blocksById[blockId] ?: return null
        return blocksById.values
            .filter { it.pageId == block.pageId && !it.deleted && it.position > block.position }
            .minWithOrNull(blockOrder)
            ?.position
    }

    /** Writes the after-images of [rowWrites]. */
    fun write(rowWrites: List<RowWrite>) {
        for (rowWrite in rowWrites) put(rowWrite.after)
    }

    /** Restores the before-images of [rowWrites] in reverse order; a null before-image removes the row. */
    fun restoreBeforeImages(rowWrites: List<RowWrite>) {
        for (rowWrite in rowWrites.asReversed()) {
            val before = rowWrite.before
            if (before != null) {
                put(before)
            } else {
                remove(rowWrite.entityKind, rowWrite.entityId)
            }
        }
    }

    private fun remove(entityKind: EntityKind, entityId: String) {
        when (entityKind) {
            EntityKind.Page -> pagesById.remove(PageId(entityId))
            EntityKind.Block -> blocksById.remove(BlockId(entityId))
            EntityKind.Type -> typesById.remove(TypeId(entityId))
            EntityKind.Property -> propertiesById.remove(PropertyId(entityId))
            EntityKind.Membership -> membershipsById.remove(entityId)
            EntityKind.Value -> valuesById.remove(entityId)
            EntityKind.Preview -> previewsById.remove(entityId)
            EntityKind.SavedView -> savedViewsById.remove(SavedViewId(entityId))
            EntityKind.CommentThread -> commentThreadsById.remove(io.hiki.core.comments.ThreadId(entityId))
            EntityKind.Comment -> commentsById.remove(io.hiki.core.comments.CommentId(entityId))
            EntityKind.PageIteration -> pageIterationsById.remove(io.hiki.core.iterations.IterationId(entityId))
        }
    }

    fun put(row: Row) {
        when (row) {
            is Page -> pagesById[row.id] = row
            is Block -> blocksById[row.id] = row
            is TypeDefinition -> typesById[row.id] = row
            is PropertyDefinition -> propertiesById[row.id] = row
            is TypeMembership -> membershipsById[row.entityId] = row
            is PropertyValueRow -> valuesById[row.entityId] = row
            is PagePreviewOverride -> previewsById[row.entityId] = row
            is SavedView -> savedViewsById[row.id] = row
            is io.hiki.core.model.CommentThreadRow -> commentThreadsById[row.id] = row
            is io.hiki.core.model.CommentRow -> commentsById[row.id] = row
            is io.hiki.core.model.PageIterationRow -> pageIterationsById[row.id] = row
        }
    }

    fun snapshot(): StateSnapshot = StateSnapshot(
        pagesById.toMap(),
        blocksById.toMap(),
        typesById.toMap(),
        propertiesById.toMap(),
        membershipsById.toMap(),
        valuesById.toMap(),
        previewsById.toMap(),
        savedViewsById.toMap(),
        commentThreadsById.toMap(),
        commentsById.toMap(),
        pageIterationsById.toMap(),
    )

    fun copy(): InMemoryStateView = InMemoryStateView(
        pagesById.values.toList(),
        blocksById.values.toList(),
        typesById.values + propertiesById.values + membershipsById.values + valuesById.values + previewsById.values + savedViewsById.values +
            commentThreadsById.values + commentsById.values + pageIterationsById.values,
    )
}
