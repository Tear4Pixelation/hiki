package io.hiki.core.sql

import io.hiki.core.databases.SavedViewId
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.SavedView
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath
import io.hiki.core.operations.StateView
import io.hiki.core.ordering.FractionalIndex

/**
 * A [StateView] over the shared `pages`/`blocks` tables, through any [SqlExecutor] (client: androidx.sqlite;
 * server: SQLDelight's driver). Point queries only, so apply never loads the dataset. Does no locking: use it inside
 * the caller's transaction, or wrap it.
 */
class SqlStateView(private val executor: SqlExecutor) : StateView {
    override suspend fun page(pageId: PageId): Page? =
        executor.query(RowSql.SELECT_PAGE, listOf(SqlValue.Text(pageId.value)), RowSql::readPage).firstOrNull()

    override suspend fun block(blockId: BlockId): Block? =
        executor.query(RowSql.SELECT_BLOCK, listOf(SqlValue.Text(blockId.value)), RowSql::readBlock).firstOrNull()

    override suspend fun type(typeId: TypeId): TypeDefinition? =
        executor.query(RowSql.SELECT_TYPE, listOf(SqlValue.Text(typeId.value)), RowSql::readType).firstOrNull()

    override suspend fun property(propertyId: PropertyId): PropertyDefinition? =
        executor.query(RowSql.SELECT_PROPERTY, listOf(SqlValue.Text(propertyId.value)), RowSql::readProperty).firstOrNull()

    override suspend fun membership(pageId: PageId, typeId: TypeId): TypeMembership? = executor.query(
        RowSql.SELECT_MEMBERSHIP,
        listOf(SqlValue.Text(TypeMembership.entityIdOf(pageId, typeId))),
        RowSql::readMembership,
    ).firstOrNull()

    override suspend fun value(pageId: PageId, path: ValuePath): PropertyValueRow? = executor.query(
        RowSql.SELECT_VALUE,
        listOf(SqlValue.Text(PropertyValueRow.entityIdOf(pageId, path))),
        RowSql::readValue,
    ).firstOrNull()

    override suspend fun valuesMarked(mark: String): List<PropertyValueRow> =
        executor.query(RowSql.SELECT_VALUES_MARKED, listOf(SqlValue.Text(mark)), RowSql::readValue)

    override suspend fun propertiesOfType(typeId: TypeId): List<PropertyDefinition> =
        executor.query(RowSql.SELECT_PROPERTIES_OF_TYPE, listOf(SqlValue.Text(typeId.value)), RowSql::readProperty)

    override suspend fun membershipsOfPage(pageId: PageId): List<TypeMembership> =
        executor.query(RowSql.SELECT_MEMBERSHIPS_OF_PAGE, listOf(SqlValue.Text(pageId.value)), RowSql::readMembership)

    override suspend fun activeMembershipsOfType(typeId: TypeId): List<TypeMembership> =
        executor.query(RowSql.SELECT_ACTIVE_MEMBERSHIPS_OF_TYPE, listOf(SqlValue.Text(typeId.value)), RowSql::readMembership)

    override suspend fun liveInstancesOf(typeId: TypeId): List<PropertyValueRow> =
        executor.query(RowSql.SELECT_LIVE_INSTANCES_OF_TYPE, listOf(SqlValue.Text(typeId.value)), RowSql::readValue)

    override suspend fun valuesOfPage(pageId: PageId): List<PropertyValueRow> =
        executor.query(RowSql.SELECT_VALUES_OF_PAGE, listOf(SqlValue.Text(pageId.value)), RowSql::readValue)

    override suspend fun previewOverride(pageId: PageId, path: ValuePath): PagePreviewOverride? = executor.query(
        RowSql.SELECT_PREVIEW,
        listOf(SqlValue.Text(PagePreviewOverride.entityIdOf(pageId, path))),
        RowSql::readPreview,
    ).firstOrNull()

    override suspend fun previewOverridesOfPage(pageId: PageId): List<PagePreviewOverride> =
        executor.query(RowSql.SELECT_PREVIEWS_OF_PAGE, listOf(SqlValue.Text(pageId.value)), RowSql::readPreview)

    /** Every preview override, including removed ones. For tests and diagnostics. */
    suspend fun allPreviews(): List<PagePreviewOverride> = executor.query(RowSql.SELECT_ALL_PREVIEWS, readRow = RowSql::readPreview)

    override suspend fun savedView(savedViewId: SavedViewId): SavedView? =
        executor.query(RowSql.SELECT_SAVED_VIEW, listOf(SqlValue.Text(savedViewId.value)), RowSql::readSavedView).firstOrNull()

    /** Every saved view, including deleted ones (there are few; docs/databases.md D11.3). */
    suspend fun allSavedViews(): List<SavedView> = executor.query(RowSql.SELECT_ALL_SAVED_VIEWS, readRow = RowSql::readSavedView)

    override suspend fun commentThread(threadId: io.hiki.core.comments.ThreadId): io.hiki.core.model.CommentThreadRow? =
        executor.query(RowSql.SELECT_COMMENT_THREAD, listOf(SqlValue.Text(threadId.value)), RowSql::readCommentThread).firstOrNull()

    override suspend fun comment(commentId: io.hiki.core.comments.CommentId): io.hiki.core.model.CommentRow? =
        executor.query(RowSql.SELECT_COMMENT, listOf(SqlValue.Text(commentId.value)), RowSql::readComment).firstOrNull()

    override suspend fun pageIteration(iterationId: io.hiki.core.iterations.IterationId): io.hiki.core.model.PageIterationRow? =
        executor.query(RowSql.SELECT_PAGE_ITERATION, listOf(SqlValue.Text(iterationId.value)), RowSql::readPageIteration).firstOrNull()

    override suspend fun pageIterationsOfPage(pageId: PageId): List<io.hiki.core.model.PageIterationRow> =
        executor.query(RowSql.SELECT_PAGE_ITERATIONS_OF_PAGE, listOf(SqlValue.Text(pageId.value)), RowSql::readPageIteration)

    override suspend fun commentThreadsOfPage(pageId: PageId): List<io.hiki.core.model.CommentThreadRow> =
        executor.query(RowSql.SELECT_COMMENT_THREADS_OF_PAGE, listOf(SqlValue.Text(pageId.value)), RowSql::readCommentThread)

    override suspend fun commentsOfThread(threadId: io.hiki.core.comments.ThreadId): List<io.hiki.core.model.CommentRow> =
        executor.query(RowSql.SELECT_COMMENTS_OF_THREAD, listOf(SqlValue.Text(threadId.value)), RowSql::readComment)

    /** Every comment of [pageId], including deleted ones (the comments panel reads a page's threads and comments at once). */
    suspend fun commentsOfPage(pageId: PageId): List<io.hiki.core.model.CommentRow> =
        executor.query(RowSql.SELECT_COMMENTS_OF_PAGE, listOf(SqlValue.Text(pageId.value)), RowSql::readComment)

    /** Every comment thread, including deleted ones. For tests and diagnostics. */
    suspend fun allCommentThreads(): List<io.hiki.core.model.CommentThreadRow> =
        executor.query(RowSql.SELECT_ALL_COMMENT_THREADS, readRow = RowSql::readCommentThread)

    /** Every comment, including deleted ones. For tests and diagnostics. */
    suspend fun allComments(): List<io.hiki.core.model.CommentRow> = executor.query(RowSql.SELECT_ALL_COMMENTS, readRow = RowSql::readComment)

    /** Every type, including deleted ones (the registry is small). */
    suspend fun allTypes(): List<TypeDefinition> = executor.query(RowSql.SELECT_ALL_TYPES, readRow = RowSql::readType)

    /** Every property definition, including deleted ones. */
    suspend fun allProperties(): List<PropertyDefinition> = executor.query(RowSql.SELECT_ALL_PROPERTIES, readRow = RowSql::readProperty)

    /** Every membership, including deleted ones. For tests and diagnostics. */
    suspend fun allMemberships(): List<TypeMembership> = executor.query(RowSql.SELECT_ALL_MEMBERSHIPS, readRow = RowSql::readMembership)

    /** Every value row, including deleted ones. For tests and diagnostics only. */
    suspend fun allValues(): List<PropertyValueRow> = executor.query(RowSql.SELECT_ALL_VALUES, readRow = RowSql::readValue)

    override suspend fun parentChain(pageId: PageId): List<PageId> =
        executor.query(RowSql.SELECT_PARENT_CHAIN, listOf(SqlValue.Text(pageId.value))) { PageId(it.text(0)) }

    override suspend fun childPages(parentId: PageId?): List<Page> =
        executor.query(RowSql.SELECT_CHILD_PAGES, listOf(SqlValue.textOrNull(parentId?.value)), RowSql::readPage)

    override suspend fun blocksOfPage(pageId: PageId): List<Block> =
        executor.query(RowSql.SELECT_BLOCKS_OF_PAGE, listOf(SqlValue.Text(pageId.value)), RowSql::readBlock)

    override suspend fun nextSiblingPosition(blockId: BlockId): FractionalIndex? =
        executor.query(RowSql.SELECT_NEXT_SIBLING_POSITION, listOf(SqlValue.Text(blockId.value))) {
            FractionalIndex(it.text(0))
        }.firstOrNull()

    /** Every page, including deleted ones (the sidebar keeps the tree in memory; also used by tests). */
    suspend fun allPages(): List<Page> = executor.query(RowSql.SELECT_ALL_PAGES, readRow = RowSql::readPage)

    /** Every block, including deleted ones. For tests and diagnostics only: never on a large workspace's hot path. */
    suspend fun allBlocks(): List<Block> = executor.query(RowSql.SELECT_ALL_BLOCKS, readRow = RowSql::readBlock)

    /** The non-deleted blocks of [pageId] in display order. */
    suspend fun visibleBlocks(pageId: PageId): List<Block> =
        executor.query(RowSql.SELECT_VISIBLE_BLOCKS_OF_PAGE, listOf(SqlValue.Text(pageId.value)), RowSql::readBlock)
}
