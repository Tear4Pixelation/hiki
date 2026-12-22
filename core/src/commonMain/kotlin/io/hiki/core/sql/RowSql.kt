package io.hiki.core.sql

import io.hiki.core.databases.StoredCode
import io.hiki.core.model.Block
import io.hiki.core.model.CommentRow
import io.hiki.core.model.CommentThreadRow
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.EntityKind
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.BulkPrevious
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.Row
import io.hiki.core.model.SavedView
import io.hiki.core.databases.SavedViewId
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.OperationLimits
import io.hiki.core.ordering.FractionalIndex
import kotlin.time.Instant

/** Shared queries and row mapping for `pages` and `blocks` ([SharedSchema]). */
object RowSql {
    /**
     * The columns [readPage] reads; `description_of` since the type editor (ui-types.md T1); `title_version` and
     * `title_state` since live titles (docs/rtc-r5.md §6, [SharedSchema.liveTitlesR53]).
     */
    const val PAGE_COLUMNS: String = "id, parent_id, position, title, deleted, deleted_at, description_of, title_version, title_state, layout"
    /** `layout` (pages) and `canvas` (blocks) since canvases (docs/canvas.md §2, [SharedSchema.canvasC1]). */
    /** `reseeded_at` since the epoch reset (docs/rtc-r5.md §3.1, client migration 18, workspace schema 21). */
    const val BLOCK_COLUMNS: String = "id, page_id, position, text, text_version, text_device_id, deleted, text_state, reseeded_at, canvas"

    const val SELECT_PAGE: String = "SELECT $PAGE_COLUMNS FROM pages WHERE id = ?"
    const val SELECT_BLOCK: String = "SELECT $BLOCK_COLUMNS FROM blocks WHERE id = ?"

    /** Direct subpages of a parent; `IS ?` so that binding NULL selects the top-level pages. */
    const val SELECT_CHILD_PAGES: String = "SELECT $PAGE_COLUMNS FROM pages WHERE parent_id IS ?"

    /** Ancestors of a page, parent first, at most [OperationLimits.MAX_TREE_DEPTH] (bounded even for a corrupt cycle). */
    val SELECT_PARENT_CHAIN: String = """
        WITH RECURSIVE chain(id, parent_id, depth) AS (
            SELECT id, parent_id, 0 FROM pages WHERE id = ?
            UNION ALL
            SELECT pages.id, pages.parent_id, chain.depth + 1 FROM pages JOIN chain ON pages.id = chain.parent_id
            WHERE chain.depth < ${OperationLimits.MAX_TREE_DEPTH}
        )
        SELECT id FROM chain WHERE depth > 0 ORDER BY depth
    """.trimIndent()

    /** Position of the first non-deleted block after a block on its page. Argument: the block id. */
    val SELECT_NEXT_SIBLING_POSITION: String = """
        SELECT sibling.position FROM blocks AS sibling, blocks AS anchor
        WHERE anchor.id = ? AND sibling.page_id = anchor.page_id AND sibling.deleted = 0
            AND sibling.position > anchor.position
        ORDER BY sibling.position, sibling.id
        LIMIT 1
    """.trimIndent()

    const val SELECT_ALL_PAGES: String = "SELECT $PAGE_COLUMNS FROM pages ORDER BY id"

    /** Every page of the workspace except the types' hidden description pages (ui-types.md T1), deleted ones included. */
    const val SELECT_ALL_WORKSPACE_PAGES: String = "SELECT $PAGE_COLUMNS FROM pages WHERE description_of IS NULL ORDER BY id"
    const val SELECT_ALL_BLOCKS: String = "SELECT $BLOCK_COLUMNS FROM blocks ORDER BY id"

    /** Non-deleted blocks of a page in display order. */
    const val SELECT_VISIBLE_BLOCKS_OF_PAGE: String =
        "SELECT $BLOCK_COLUMNS FROM blocks WHERE page_id = ? AND deleted = 0 ORDER BY position, id"

    /** Every block of a page, deleted ones included. */
    const val SELECT_BLOCKS_OF_PAGE: String = "SELECT $BLOCK_COLUMNS FROM blocks WHERE page_id = ?"

    const val UPSERT_PAGE: String = "INSERT OR REPLACE INTO pages($PAGE_COLUMNS) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
    const val UPSERT_BLOCK: String = "INSERT OR REPLACE INTO blocks($BLOCK_COLUMNS) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
    const val DELETE_PAGE: String = "DELETE FROM pages WHERE id = ?"
    const val DELETE_BLOCK: String = "DELETE FROM blocks WHERE id = ?"

    fun readPage(row: SqlRow): Page = Page(
        id = PageId(row.text(0)),
        parentId = row.textOrNull(1)?.let(::PageId),
        position = FractionalIndex(row.text(2)),
        title = row.text(3),
        deleted = row.boolean(4),
        deletedAt = row.textOrNull(5)?.let(Instant::parse),
        descriptionOf = row.textOrNull(6)?.let(::TypeId),
        titleVersion = row.long(7),
        titleState = row.textOrNull(8),
        layout = if (row.textOrNull(9) == "canvas") io.hiki.core.canvas.PageLayout.Canvas else io.hiki.core.canvas.PageLayout.Document,
    )

    fun readBlock(row: SqlRow): Block = Block(
        id = BlockId(row.text(0)),
        pageId = PageId(row.text(1)),
        position = FractionalIndex(row.text(2)),
        text = row.text(3),
        textVersion = row.long(4),
        textDeviceId = row.textOrNull(5)?.let(::DeviceId),
        deleted = row.boolean(6),
        textState = row.textOrNull(7),
        reseededAt = if (row.isNull(8)) null else row.long(8),
        canvas = row.textOrNull(9),
    )

    fun pageArguments(page: Page): List<SqlValue> = listOf(
        SqlValue.Text(page.id.value),
        SqlValue.textOrNull(page.parentId?.value),
        SqlValue.Text(page.position.key),
        SqlValue.Text(page.title),
        SqlValue.boolean(page.deleted),
        SqlValue.textOrNull(page.deletedAt?.toString()),
        SqlValue.textOrNull(page.descriptionOf?.value),
        SqlValue.Integer(page.titleVersion),
        SqlValue.textOrNull(page.titleState),
        SqlValue.textOrNull(if (page.layout == io.hiki.core.canvas.PageLayout.Canvas) "canvas" else null),
    )

    fun blockArguments(block: Block): List<SqlValue> = listOf(
        SqlValue.Text(block.id.value),
        SqlValue.Text(block.pageId.value),
        SqlValue.Text(block.position.key),
        SqlValue.Text(block.text),
        SqlValue.Integer(block.textVersion),
        SqlValue.textOrNull(block.textDeviceId?.value),
        SqlValue.boolean(block.deleted),
        SqlValue.textOrNull(block.textState),
        block.reseededAt?.let { SqlValue.Integer(it) } ?: SqlValue.Null,
        SqlValue.textOrNull(block.canvas),
    )

    // ---- Property tables (docs/properties.md §5.1) ----

    const val TYPE_COLUMNS: String = "id, name, deleted, icon"
    /**
     * `parent_id` and `preview_name` since subproperties and preview names (docs/properties.md §1.8); `nested_into`
     * since late writes after a conversion to Group (§1.9); `formula` since computed properties (docs/databases.md D5).
     */
    const val PROPERTY_COLUMNS: String =
        "id, type_id, name, value_type, may_be_empty, shareable, default_value, position, deleted, preview, parent_id, preview_name, nested_into, " +
            "formula"
    const val PREVIEW_COLUMNS: String = "id, page_id, path, show"
    const val MEMBERSHIP_COLUMNS: String = "id, page_id, type_id, deleted, position"

    /**
     * The columns [readValue] reads: 0–9, then the two derived index columns (10, 11: written, never read back), then
     * `declared_type` (12).
     */
    const val VALUE_COLUMNS: String =
        "id, page_id, path, value, position, version, device_id, deleted, bulk_mark, bulk_previous, property_id, instance_type_id, " +
            "declared_type"

    const val SELECT_TYPE: String = "SELECT $TYPE_COLUMNS FROM types WHERE id = ?"
    const val SELECT_PROPERTY: String = "SELECT $PROPERTY_COLUMNS FROM type_properties WHERE id = ?"
    const val SELECT_MEMBERSHIP: String = "SELECT $MEMBERSHIP_COLUMNS FROM type_memberships WHERE id = ?"
    const val SELECT_VALUE: String = "SELECT $VALUE_COLUMNS FROM property_values WHERE id = ?"
    const val SELECT_VALUES_MARKED: String = "SELECT $VALUE_COLUMNS FROM property_values WHERE bulk_mark = ?"
    const val SELECT_PROPERTIES_OF_TYPE: String = "SELECT $PROPERTY_COLUMNS FROM type_properties WHERE type_id = ?"
    const val SELECT_MEMBERSHIPS_OF_PAGE: String = "SELECT $MEMBERSHIP_COLUMNS FROM type_memberships WHERE page_id = ?"
    const val SELECT_ACTIVE_MEMBERSHIPS_OF_TYPE: String =
        "SELECT $MEMBERSHIP_COLUMNS FROM type_memberships WHERE type_id = ? AND deleted = 0"
    const val SELECT_LIVE_INSTANCES_OF_TYPE: String =
        "SELECT $VALUE_COLUMNS FROM property_values WHERE instance_type_id = ? AND deleted = 0"
    const val SELECT_VALUES_OF_PAGE: String = "SELECT $VALUE_COLUMNS FROM property_values WHERE page_id = ?"
    const val SELECT_ALL_TYPES: String = "SELECT $TYPE_COLUMNS FROM types ORDER BY id"
    const val SELECT_ALL_PROPERTIES: String = "SELECT $PROPERTY_COLUMNS FROM type_properties ORDER BY id"
    const val SELECT_ALL_MEMBERSHIPS: String = "SELECT $MEMBERSHIP_COLUMNS FROM type_memberships ORDER BY id"
    const val SELECT_ALL_VALUES: String = "SELECT $VALUE_COLUMNS FROM property_values ORDER BY id"

    /**
     * A value's wire `kind`, read from its stored JSON in SQL: the encoder always writes the class discriminator first,
     * `{"kind":"<kind>",…` (a core test pins this), so the kind starts at character 10.
     */
    private const val VALUE_KIND: String = "substr(v.value, 10, instr(substr(v.value, 10), '\"') - 1)"

    /** Live values of live pages (not in the trash themselves) under an own (`n:`) name. */
    private const val LIVE_OWN_VALUES: String =
        "FROM property_values AS v JOIN pages AS p ON p.id = v.page_id " +
            "WHERE v.deleted = 0 AND p.deleted = 0 AND substr(v.path, 1, 2) = 'n:'"

    /**
     * Top-level own values per name, kind and instance type, counted: `name, kind, instance_type_id, count`
     * (ui-properties.md B5, [io.hiki.core.properties.OwnValueTally]). One scan, aggregated by SQLite.
     */
    const val SELECT_OWN_VALUE_TALLIES: String =
        "SELECT substr(v.path, 3), $VALUE_KIND, v.instance_type_id, COUNT(*) $LIVE_OWN_VALUES AND instr(v.path, char(31)) = 0 " +
            "GROUP BY v.path, 2, v.instance_type_id"

    /** Elements of top-level own lists per name and kind, counted: `name, kind, count`. */
    const val SELECT_OWN_ELEMENT_TALLIES: String =
        "SELECT substr(v.path, 3, instr(v.path, char(31)) - 3), $VALUE_KIND, COUNT(*) $LIVE_OWN_VALUES " +
            "AND instr(v.path, char(31)) > 0 AND substr(v.path, instr(v.path, char(31)) + 1, 2) = 'e:' " +
            "AND instr(substr(v.path, instr(v.path, char(31)) + 1), char(31)) = 0 GROUP BY 1, 2"
    const val SELECT_PREVIEW: String = "SELECT $PREVIEW_COLUMNS FROM page_previews WHERE id = ?"
    const val SELECT_PREVIEWS_OF_PAGE: String = "SELECT $PREVIEW_COLUMNS FROM page_previews WHERE page_id = ?"
    const val SELECT_ALL_PREVIEWS: String = "SELECT $PREVIEW_COLUMNS FROM page_previews ORDER BY id"
    const val UPSERT_PREVIEW: String = "INSERT OR REPLACE INTO page_previews($PREVIEW_COLUMNS) VALUES (?, ?, ?, ?)"

    const val UPSERT_TYPE: String = "INSERT OR REPLACE INTO types($TYPE_COLUMNS) VALUES (?, ?, ?, ?)"
    const val UPSERT_PROPERTY: String = "INSERT OR REPLACE INTO type_properties($PROPERTY_COLUMNS) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
    const val UPSERT_MEMBERSHIP: String = "INSERT OR REPLACE INTO type_memberships($MEMBERSHIP_COLUMNS) VALUES (?, ?, ?, ?, ?)"
    const val UPSERT_VALUE: String =
        "INSERT OR REPLACE INTO property_values($VALUE_COLUMNS) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"

    private val json = HikiJson.client

    fun readType(row: SqlRow): TypeDefinition = TypeDefinition(TypeId(row.text(0)), row.text(1), row.boolean(2), row.textOrNull(3))

    fun readProperty(row: SqlRow): PropertyDefinition = PropertyDefinition(
        id = PropertyId(row.text(0)),
        typeId = TypeId(row.text(1)),
        name = row.text(2),
        valueType = json.decodeFromString(ValueType.serializer(), row.text(3)),
        mayBeEmpty = row.boolean(4),
        shareable = row.boolean(5),
        defaultValue = row.textOrNull(6)?.let { json.decodeFromString(PropertyValue.serializer(), it) },
        position = FractionalIndex(row.text(7)),
        deleted = row.boolean(8),
        preview = row.boolean(9),
        parentId = row.textOrNull(10)?.let(::PropertyId),
        previewName = row.textOrNull(11),
        nestedInto = row.textOrNull(12)?.let(::PropertyId),
        formula = row.textOrNull(13)?.let { json.decodeFromString(StoredCode.serializer(), it) },
    )

    fun readPreview(row: SqlRow): PagePreviewOverride = PagePreviewOverride(
        pageId = PageId(row.text(1)),
        path = ValuePath.fromStorageKey(row.text(2)),
        show = if (row.isNull(3)) null else row.boolean(3),
    )

    fun previewArguments(preview: PagePreviewOverride): List<SqlValue> = listOf(
        SqlValue.Text(preview.entityId),
        SqlValue.Text(preview.pageId.value),
        SqlValue.Text(preview.path.storageKey),
        preview.show?.let(SqlValue::boolean) ?: SqlValue.Null,
    )

    fun readMembership(row: SqlRow): TypeMembership =
        TypeMembership(PageId(row.text(1)), TypeId(row.text(2)), row.boolean(3), row.textOrNull(4)?.let(::FractionalIndex))

    fun readValue(row: SqlRow): PropertyValueRow = PropertyValueRow(
        pageId = PageId(row.text(1)),
        path = ValuePath.fromStorageKey(row.text(2)),
        value = json.decodeFromString(PropertyValue.serializer(), row.text(3)),
        position = row.textOrNull(4)?.let(::FractionalIndex),
        version = row.long(5),
        deviceId = row.textOrNull(6)?.let(::DeviceId),
        deleted = row.boolean(7),
        bulkMark = row.textOrNull(8),
        bulkPrevious = row.textOrNull(9)?.let { json.decodeFromString(BulkPrevious.serializer(), it) },
        declaredType = row.textOrNull(12)?.let { json.decodeFromString(ValueType.serializer(), it) },
    )

    fun typeArguments(type: TypeDefinition): List<SqlValue> =
        listOf(SqlValue.Text(type.id.value), SqlValue.Text(type.name), SqlValue.boolean(type.deleted), SqlValue.textOrNull(type.icon))

    fun propertyArguments(property: PropertyDefinition): List<SqlValue> = listOf(
        SqlValue.Text(property.id.value),
        SqlValue.Text(property.typeId.value),
        SqlValue.Text(property.name),
        SqlValue.Text(json.encodeToString(ValueType.serializer(), property.valueType)),
        SqlValue.boolean(property.mayBeEmpty),
        SqlValue.boolean(property.shareable),
        SqlValue.textOrNull(property.defaultValue?.let { json.encodeToString(PropertyValue.serializer(), it) }),
        SqlValue.Text(property.position.key),
        SqlValue.boolean(property.deleted),
        SqlValue.boolean(property.preview),
        SqlValue.textOrNull(property.parentId?.value),
        SqlValue.textOrNull(property.previewName),
        SqlValue.textOrNull(property.nestedInto?.value),
        SqlValue.textOrNull(property.formula?.let { json.encodeToString(StoredCode.serializer(), it) }),
    )

    fun membershipArguments(membership: TypeMembership): List<SqlValue> = listOf(
        SqlValue.Text(membership.entityId),
        SqlValue.Text(membership.pageId.value),
        SqlValue.Text(membership.typeId.value),
        SqlValue.boolean(membership.deleted),
        SqlValue.textOrNull(membership.position?.key),
    )

    fun valueArguments(value: PropertyValueRow): List<SqlValue> = listOf(
        SqlValue.Text(value.entityId),
        SqlValue.Text(value.pageId.value),
        SqlValue.Text(value.path.storageKey),
        SqlValue.Text(json.encodeToString(PropertyValue.serializer(), value.value)),
        SqlValue.textOrNull(value.position?.key),
        SqlValue.Integer(value.version),
        SqlValue.textOrNull(value.deviceId?.value),
        SqlValue.boolean(value.deleted),
        SqlValue.textOrNull(value.bulkMark),
        SqlValue.textOrNull(value.bulkPrevious?.let { json.encodeToString(BulkPrevious.serializer(), it) }),
        SqlValue.textOrNull(value.propertyId?.value),
        SqlValue.textOrNull(value.instanceTypeId?.value),
        SqlValue.textOrNull(value.declaredType?.let { json.encodeToString(ValueType.serializer(), it) }),
    )

    /** Inserts or replaces [row]. */
    suspend fun writeRow(executor: SqlExecutor, row: Row) {
        when (row) {
            is Page -> executor.execute(UPSERT_PAGE, pageArguments(row))
            is Block -> executor.execute(UPSERT_BLOCK, blockArguments(row))
            is TypeDefinition -> executor.execute(UPSERT_TYPE, typeArguments(row))
            is PropertyDefinition -> executor.execute(UPSERT_PROPERTY, propertyArguments(row))
            is TypeMembership -> executor.execute(UPSERT_MEMBERSHIP, membershipArguments(row))
            is PropertyValueRow -> executor.execute(UPSERT_VALUE, valueArguments(row))
            is PagePreviewOverride -> executor.execute(UPSERT_PREVIEW, previewArguments(row))
            is SavedView -> executor.execute(UPSERT_SAVED_VIEW, savedViewArguments(row))
            is CommentThreadRow -> executor.execute(UPSERT_COMMENT_THREAD, commentThreadArguments(row))
            is CommentRow -> executor.execute(UPSERT_COMMENT, commentArguments(row))
            is io.hiki.core.model.PageIterationRow -> executor.execute(UPSERT_PAGE_ITERATION, pageIterationArguments(row))
        }
    }

    // ---- Iterations (docs/iterations.md §15): the row's JSON in `data`, with the columns queries need ----

    const val PAGE_ITERATION_COLUMNS: String = "id, page_id, created_at, data, deleted"
    const val SELECT_PAGE_ITERATION: String = "SELECT $PAGE_ITERATION_COLUMNS FROM page_iterations WHERE id = ?"
    const val SELECT_PAGE_ITERATIONS_OF_PAGE: String = "SELECT $PAGE_ITERATION_COLUMNS FROM page_iterations WHERE page_id = ?"
    const val SELECT_ALL_PAGE_ITERATIONS: String = "SELECT $PAGE_ITERATION_COLUMNS FROM page_iterations ORDER BY id"
    const val UPSERT_PAGE_ITERATION: String = "INSERT OR REPLACE INTO page_iterations($PAGE_ITERATION_COLUMNS) VALUES (?, ?, ?, ?, ?)"

    fun readPageIteration(row: SqlRow): io.hiki.core.model.PageIterationRow =
        json.decodeFromString(io.hiki.core.model.PageIterationRow.serializer(), row.text(3))

    fun pageIterationArguments(iteration: io.hiki.core.model.PageIterationRow): List<SqlValue> = listOf(
        SqlValue.Text(iteration.id.value),
        SqlValue.Text(iteration.pageId.value),
        SqlValue.Integer(iteration.createdAt),
        SqlValue.Text(json.encodeToString(io.hiki.core.model.PageIterationRow.serializer(), iteration)),
        SqlValue.boolean(iteration.deleted),
    )

    // ---- Saved views (docs/databases.md D11.1) ----

    const val SAVED_VIEW_COLUMNS: String = "id, config, deleted"
    const val SELECT_SAVED_VIEW: String = "SELECT $SAVED_VIEW_COLUMNS FROM saved_views WHERE id = ?"
    const val SELECT_ALL_SAVED_VIEWS: String = "SELECT $SAVED_VIEW_COLUMNS FROM saved_views ORDER BY id"
    const val UPSERT_SAVED_VIEW: String = "INSERT OR REPLACE INTO saved_views($SAVED_VIEW_COLUMNS) VALUES (?, ?, ?)"

    fun readSavedView(row: SqlRow): SavedView = SavedView(SavedViewId(row.text(0)), row.text(1), row.boolean(2))

    fun savedViewArguments(savedView: SavedView): List<SqlValue> =
        listOf(SqlValue.Text(savedView.id.value), SqlValue.Text(savedView.config), SqlValue.boolean(savedView.deleted))

    // ---- Comments (docs/comments.md §7): the row's JSON in `data`, with the columns queries need ----

    const val COMMENT_THREAD_COLUMNS: String = "id, page_id, block_id, data, deleted"
    const val SELECT_COMMENT_THREAD: String = "SELECT $COMMENT_THREAD_COLUMNS FROM comment_threads WHERE id = ?"
    const val SELECT_COMMENT_THREADS_OF_PAGE: String = "SELECT $COMMENT_THREAD_COLUMNS FROM comment_threads WHERE page_id = ?"
    const val SELECT_COMMENT_THREADS_OF_BLOCK: String = "SELECT $COMMENT_THREAD_COLUMNS FROM comment_threads WHERE block_id = ?"
    const val SELECT_ALL_COMMENT_THREADS: String = "SELECT $COMMENT_THREAD_COLUMNS FROM comment_threads ORDER BY id"
    const val UPSERT_COMMENT_THREAD: String = "INSERT OR REPLACE INTO comment_threads($COMMENT_THREAD_COLUMNS) VALUES (?, ?, ?, ?, ?)"

    const val COMMENT_COLUMNS: String = "id, thread_id, page_id, data, deleted"
    const val SELECT_ALL_COMMENTS: String = "SELECT $COMMENT_COLUMNS FROM comments ORDER BY id"
    const val SELECT_COMMENT: String = "SELECT $COMMENT_COLUMNS FROM comments WHERE id = ?"
    const val SELECT_COMMENTS_OF_THREAD: String = "SELECT $COMMENT_COLUMNS FROM comments WHERE thread_id = ?"
    const val SELECT_COMMENTS_OF_PAGE: String = "SELECT $COMMENT_COLUMNS FROM comments WHERE page_id = ?"
    const val UPSERT_COMMENT: String = "INSERT OR REPLACE INTO comments($COMMENT_COLUMNS) VALUES (?, ?, ?, ?, ?)"

    fun readCommentThread(row: SqlRow): CommentThreadRow = json.decodeFromString(CommentThreadRow.serializer(), row.text(3))

    fun commentThreadArguments(thread: CommentThreadRow): List<SqlValue> = listOf(
        SqlValue.Text(thread.id.value),
        SqlValue.Text(thread.pageId.value),
        SqlValue.textOrNull(thread.blockId?.value),
        SqlValue.Text(json.encodeToString(CommentThreadRow.serializer(), thread)),
        SqlValue.boolean(thread.deleted),
    )

    fun readComment(row: SqlRow): CommentRow = json.decodeFromString(CommentRow.serializer(), row.text(3))

    fun commentArguments(comment: CommentRow): List<SqlValue> = listOf(
        SqlValue.Text(comment.id.value),
        SqlValue.Text(comment.threadId.value),
        SqlValue.Text(comment.pageId.value),
        SqlValue.Text(json.encodeToString(CommentRow.serializer(), comment)),
        SqlValue.boolean(comment.deleted),
    )

    /** The stored row [entityId] of [entityKind], or null (the before-image of a row the row feed writes, A18). */
    suspend fun readRow(executor: SqlExecutor, entityKind: EntityKind, entityId: String): Row? {
        val arguments = listOf(SqlValue.Text(entityId))
        return when (entityKind) {
            EntityKind.Page -> executor.query(SELECT_PAGE, arguments, ::readPage)
            EntityKind.Block -> executor.query(SELECT_BLOCK, arguments, ::readBlock)
            EntityKind.Type -> executor.query(SELECT_TYPE, arguments, ::readType)
            EntityKind.Property -> executor.query(SELECT_PROPERTY, arguments, ::readProperty)
            EntityKind.Membership -> executor.query(SELECT_MEMBERSHIP, arguments, ::readMembership)
            EntityKind.Value -> executor.query(SELECT_VALUE, arguments, ::readValue)
            EntityKind.Preview -> executor.query(SELECT_PREVIEW, arguments, ::readPreview)
            EntityKind.SavedView -> executor.query(SELECT_SAVED_VIEW, arguments, ::readSavedView)
            EntityKind.CommentThread -> executor.query(SELECT_COMMENT_THREAD, arguments, ::readCommentThread)
            EntityKind.Comment -> executor.query(SELECT_COMMENT, arguments, ::readComment)
            EntityKind.PageIteration -> executor.query(SELECT_PAGE_ITERATION, arguments, ::readPageIteration)
        }.firstOrNull()
    }

    /** Removes a row entirely (restoring the before-image of a row that did not exist). */
    suspend fun deleteRow(executor: SqlExecutor, entityKind: EntityKind, entityId: String) {
        val sql = when (entityKind) {
            EntityKind.Page -> DELETE_PAGE
            EntityKind.Block -> DELETE_BLOCK
            EntityKind.Type -> "DELETE FROM types WHERE id = ?"
            EntityKind.Property -> "DELETE FROM type_properties WHERE id = ?"
            EntityKind.Membership -> "DELETE FROM type_memberships WHERE id = ?"
            EntityKind.Value -> "DELETE FROM property_values WHERE id = ?"
            EntityKind.Preview -> "DELETE FROM page_previews WHERE id = ?"
            EntityKind.SavedView -> "DELETE FROM saved_views WHERE id = ?"
            EntityKind.CommentThread -> "DELETE FROM comment_threads WHERE id = ?"
            EntityKind.Comment -> "DELETE FROM comments WHERE id = ?"
            EntityKind.PageIteration -> "DELETE FROM page_iterations WHERE id = ?"
        }
        executor.execute(sql, listOf(SqlValue.Text(entityId)))
    }
}
