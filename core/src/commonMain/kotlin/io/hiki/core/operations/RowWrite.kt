package io.hiki.core.operations

import io.hiki.core.model.Block
import io.hiki.core.model.CommentRow
import io.hiki.core.model.CommentThreadRow
import io.hiki.core.model.EntityKind
import io.hiki.core.model.Page
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.Row
import io.hiki.core.model.SavedView
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeMembership

/**
 * One row written by an operation, with its image before and after (docs/operations.md §2). [applyOperation] emits at
 * most one write per row, with [before] as the row was before the whole operation; restoring every [before]
 * (deleting the row where it is null) exactly undoes the operation. Rebase (§6.4) relies on this.
 */
data class RowWrite(val entityKind: EntityKind, val entityId: String, val before: Row?, val after: Row) {
    init {
        require(after.entityKind == entityKind && after.entityId == entityId) { "after-image is a different row" }
        require(before == null || (before.entityKind == entityKind && before.entityId == entityId)) {
            "before-image is a different row"
        }
    }

    companion object {
        fun of(before: Row?, after: Row): RowWrite = RowWrite(after.entityKind, after.entityId, before, after)
    }
}

/** A stored row's identity: its kind and primary key. */
data class RowKey(val entityKind: EntityKind, val entityId: String)

val Row.rowKey: RowKey get() = RowKey(entityKind, entityId)

val RowWrite.rowKey: RowKey get() = RowKey(entityKind, entityId)

/**
 * JSON encoding of rows for persisted before-images (`pending_before_images.before_json`). Lenient decoding, so a
 * newer app's extra fields do not break an older one reading them back (it never does today; this is defensive).
 */
object RowCodec {
    fun encode(row: Row): String = when (row) {
        is Page -> HikiJson.client.encodeToString(Page.serializer(), row)
        is Block -> HikiJson.client.encodeToString(Block.serializer(), row)
        is TypeDefinition -> HikiJson.client.encodeToString(TypeDefinition.serializer(), row)
        is PropertyDefinition -> HikiJson.client.encodeToString(PropertyDefinition.serializer(), row)
        is TypeMembership -> HikiJson.client.encodeToString(TypeMembership.serializer(), row)
        is PropertyValueRow -> HikiJson.client.encodeToString(PropertyValueRow.serializer(), row)
        is PagePreviewOverride -> HikiJson.client.encodeToString(PagePreviewOverride.serializer(), row)
        is SavedView -> HikiJson.client.encodeToString(SavedView.serializer(), row)
        is CommentThreadRow -> HikiJson.client.encodeToString(CommentThreadRow.serializer(), row)
        is CommentRow -> HikiJson.client.encodeToString(CommentRow.serializer(), row)
        is io.hiki.core.model.PageIterationRow -> HikiJson.client.encodeToString(io.hiki.core.model.PageIterationRow.serializer(), row)
    }

    fun decode(entityKind: EntityKind, json: String): Row = when (entityKind) {
        EntityKind.Page -> HikiJson.client.decodeFromString(Page.serializer(), json)
        EntityKind.Block -> HikiJson.client.decodeFromString(Block.serializer(), json)
        EntityKind.Type -> HikiJson.client.decodeFromString(TypeDefinition.serializer(), json)
        EntityKind.Property -> HikiJson.client.decodeFromString(PropertyDefinition.serializer(), json)
        EntityKind.Membership -> HikiJson.client.decodeFromString(TypeMembership.serializer(), json)
        EntityKind.Value -> HikiJson.client.decodeFromString(PropertyValueRow.serializer(), json)
        EntityKind.Preview -> HikiJson.client.decodeFromString(PagePreviewOverride.serializer(), json)
        EntityKind.SavedView -> HikiJson.client.decodeFromString(SavedView.serializer(), json)
        EntityKind.CommentThread -> HikiJson.client.decodeFromString(CommentThreadRow.serializer(), json)
        EntityKind.Comment -> HikiJson.client.decodeFromString(CommentRow.serializer(), json)
        EntityKind.PageIteration -> HikiJson.client.decodeFromString(io.hiki.core.model.PageIterationRow.serializer(), json)
    }
}
