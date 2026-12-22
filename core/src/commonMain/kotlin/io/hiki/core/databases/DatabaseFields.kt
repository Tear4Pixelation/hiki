package io.hiki.core.databases

import io.hiki.core.ordering.FractionalIndex
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** One field of a database block's config: what a `database.set` writes (D1.3, field-level last writer wins). */
@Serializable
sealed interface DatabaseField {
    @Serializable @SerialName("height")
    data object Height : DatabaseField

    /** A whole slot: adding a view, re-adding one. */
    @Serializable @SerialName("slot")
    data class Slot(val slotId: ViewSlotId) : DatabaseField

    @Serializable @SerialName("slotPosition")
    data class SlotPosition(val slotId: ViewSlotId) : DatabaseField

    @Serializable @SerialName("slotDeleted")
    data class SlotDeleted(val slotId: ViewSlotId) : DatabaseField

    /** A field of a local view. On a saved slot (or a missing one) it is an accepted no-op. */
    @Serializable @SerialName("view")
    data class View(val slotId: ViewSlotId, val field: ViewField) : DatabaseField
}

/** A field of a [ViewConfig]; shared with saved views (D11). */
@Serializable
sealed interface ViewField {
    @Serializable @SerialName("name") data object Name : ViewField
    @Serializable @SerialName("kind") data object Kind : ViewField
    @Serializable @SerialName("query") data object Query : ViewField
    @Serializable @SerialName("rowMode") data object RowMode : ViewField
    @Serializable @SerialName("showIncomplete") data object ShowIncomplete : ViewField
    @Serializable @SerialName("footer") data object Footer : ViewField
    @Serializable @SerialName("groupFooter") data object GroupFooter : ViewField
    @Serializable @SerialName("groupHeader") data object GroupHeader : ViewField

    /** A board's own column order (ui-select.md): a list of choice ids, `[]` = in sync (stored as null). OPS_VERSION 17. */
    @Serializable @SerialName("boardColumnOrder") data object BoardColumnOrder : ViewField

    /** A board's whole [BoardOptions] (last writer wins), or null: none (a table, a board from before 18). OPS_VERSION 18. */
    @Serializable @SerialName("board") data object Board : ViewField

    /** A [ColumnConfig], or null: hidden. */
    @Serializable @SerialName("column")
    data class Column(val key: FieldKey) : ViewField

    /** A [FooterCell], or null: none. */
    @Serializable @SerialName("footerCell")
    data class FooterCell(val key: FieldKey) : ViewField
}

/**
 * A map entry: its value may be null (removed). Every other field needs a value. A whole slot is one: undoing the
 * addition of a view removes the slot again (apply∘inverse is the identity, operations.md §9); removing a view in the
 * UI is a tombstone ([DatabaseField.SlotDeleted]).
 */
val DatabaseField.isMapEntry: Boolean
    get() = this is DatabaseField.Slot || (this is DatabaseField.View && field.isMapEntry)

/** A column or a footer cell: its value may be null (removed). */
val ViewField.isMapEntry: Boolean
    get() = this is ViewField.Column || this is ViewField.FooterCell

/** Whether a set of [this] may carry null: a map entry, or a board's options (null = none). */
val ViewField.acceptsNull: Boolean
    get() = isMapEntry || this == ViewField.Board

/** Whether a `database.set` of [this] may carry null: a whole slot, a view field that [ViewField.acceptsNull]. */
val DatabaseField.acceptsNull: Boolean
    get() = this is DatabaseField.Slot || (this is DatabaseField.View && field.acceptsNull)

/** What a field holds now: [Absent] when its slot is missing (or saved, for a view field). */
sealed interface FieldState {
    data object Absent : FieldState

    /** [value] null: a map entry that isn't there. */
    data class Present(val value: JsonElement?) : FieldState
}

/** The current value of [field] in [config], canonical JSON. */
fun fieldState(config: DatabaseConfig, field: DatabaseField): FieldState {
    fun <T> present(serializer: KSerializer<T>, value: T?) = FieldState.Present(value?.let { canonicalElement(serializer, it) })
    return when (field) {
        DatabaseField.Height -> present(BlockHeight.serializer(), config.height)
        is DatabaseField.Slot -> config.views[field.slotId]?.let { present(ViewSlot.serializer(), it) } ?: FieldState.Present(null)
        is DatabaseField.SlotPosition -> config.views[field.slotId]?.let { present(FractionalIndex.serializer(), it.position) } ?: FieldState.Absent
        is DatabaseField.SlotDeleted -> config.views[field.slotId]?.let { present(booleanSerializer, it.deleted) } ?: FieldState.Absent
        is DatabaseField.View -> {
            val view = (config.views[field.slotId] as? ViewSlot.Local)?.view ?: return FieldState.Absent
            FieldState.Present(viewFieldValue(view, field.field))
        }
    }
}

/** The current value of [field] in [view], canonical JSON (null: a map entry that isn't there). Shared with saved views (D11). */
fun viewFieldValue(view: ViewConfig, field: ViewField): JsonElement? {
    fun <T> present(serializer: KSerializer<T>, value: T?) = value?.let { canonicalElement(serializer, it) }
    return when (field) {
        ViewField.Name -> present(stringSerializer, view.name)
        ViewField.Kind -> present(ViewKind.serializer(), view.kind)
        ViewField.Query -> present(StoredCode.serializer(), view.query)
        ViewField.RowMode -> present(RowMode.serializer(), view.rowMode)
        ViewField.ShowIncomplete -> present(booleanSerializer, view.showIncomplete)
        ViewField.Footer -> present(booleanSerializer, view.footer)
        ViewField.GroupFooter -> present(booleanSerializer, view.groupFooter)
        ViewField.GroupHeader -> present(GroupHeaderConfig.serializer(), view.groupHeader)
        ViewField.BoardColumnOrder -> present(boardColumnOrderSerializer, view.boardColumnOrder.orEmpty())
        ViewField.Board -> present(BoardOptions.serializer(), view.board)
        is ViewField.Column -> present(ColumnConfig.serializer(), view.columns[field.key])
        is ViewField.FooterCell -> present(FooterCell.serializer(), view.footerCells[field.key])
    }
}

/** Thrown for a value that doesn't fit its field (apply rejects the operation as `malformed`). */
class InvalidDatabaseValue(message: String) : IllegalArgumentException(message)

private fun <T> decode(serializer: KSerializer<T>, value: JsonElement?): T {
    if (value == null) throw InvalidDatabaseValue("this field needs a value")
    return try {
        DatabaseJson.decodeFromJsonElement(serializer, value)
    } catch (error: IllegalArgumentException) {
        throw InvalidDatabaseValue("bad value: ${error.message?.take(200)}")
    }
}

private fun check(problem: String?) {
    if (problem != null) throw InvalidDatabaseValue(problem)
}

/**
 * Checks that [field] and [value] are well-formed on their own, whatever the block holds (so every replica rejects the
 * same changes, D1.3). Throws [InvalidDatabaseValue].
 */
fun validateFieldValue(field: DatabaseField, value: JsonElement?) {
    when (field) {
        DatabaseField.Height -> check(validateHeight(decode(BlockHeight.serializer(), value)))
        is DatabaseField.Slot -> {
            check(validateSlotId(field.slotId))
            if (value != null) check(validateSlot(decode(ViewSlot.serializer(), value)))
        }
        is DatabaseField.SlotPosition -> {
            check(validateSlotId(field.slotId))
            check(validatePosition(decode(FractionalIndex.serializer(), value)))
        }
        is DatabaseField.SlotDeleted -> {
            check(validateSlotId(field.slotId))
            decode(booleanSerializer, value)
        }
        is DatabaseField.View -> {
            check(validateSlotId(field.slotId))
            validateViewFieldValue(field.field, value)
        }
    }
}

/** Checks that a view [field] and its [value] are well-formed on their own (D1.3; saved views, D11). Throws [InvalidDatabaseValue]. */
fun validateViewFieldValue(field: ViewField, value: JsonElement?) {
    if (value == null && !field.acceptsNull) throw InvalidDatabaseValue("this field needs a value")
    when (field) {
        ViewField.Name -> check(validateName(decode(stringSerializer, value)))
        ViewField.Kind -> decode(ViewKind.serializer(), value)
        ViewField.Query -> check(validateCode(decode(StoredCode.serializer(), value)))
        ViewField.RowMode -> decode(RowMode.serializer(), value)
        ViewField.ShowIncomplete, ViewField.Footer, ViewField.GroupFooter -> decode(booleanSerializer, value)
        ViewField.GroupHeader -> check(validateGroupHeader(decode(GroupHeaderConfig.serializer(), value)))
        ViewField.BoardColumnOrder -> check(validateBoardColumnOrder(decode(boardColumnOrderSerializer, value)))
        ViewField.Board -> if (value != null) check(validateBoardOptions(decode(BoardOptions.serializer(), value)))
        is ViewField.Column -> {
            check(validateKey(field.key))
            if (value != null) check(validateColumn(decode(ColumnConfig.serializer(), value)))
        }
        is ViewField.FooterCell -> {
            check(validateKey(field.key))
            if (value != null) check(validateFooterCell(decode(FooterCell.serializer(), value)))
        }
    }
}

private fun validateSlotId(slotId: ViewSlotId): String? = if (io.hiki.core.model.isValidUuid(slotId.value)) null else "slot id is not a UUID"

/**
 * [config] with [field] set to [value] (already validated). Null when the field's target is absent: a field of a
 * missing slot, or a view field of a saved slot (an accepted no-op, like a change to a block that is no longer a
 * database block, proposed 5).
 */
fun withField(config: DatabaseConfig, field: DatabaseField, value: JsonElement?): DatabaseConfig? = when (field) {
    DatabaseField.Height -> config.copy(height = decode(BlockHeight.serializer(), value))
    is DatabaseField.Slot -> config.copy(
        views = if (value == null) config.views - field.slotId else config.views + (field.slotId to decode(ViewSlot.serializer(), value)),
    )
    is DatabaseField.SlotPosition -> config.views[field.slotId]?.let { slot ->
        val position = decode(FractionalIndex.serializer(), value)
        val moved = when (slot) {
            is ViewSlot.Local -> slot.copy(position = position)
            is ViewSlot.Saved -> slot.copy(position = position)
        }
        config.copy(views = config.views + (field.slotId to moved))
    }
    is DatabaseField.SlotDeleted -> config.views[field.slotId]?.let { slot ->
        val deleted = decode(booleanSerializer, value)
        val changed = when (slot) {
            is ViewSlot.Local -> slot.copy(deleted = deleted)
            is ViewSlot.Saved -> slot.copy(deleted = deleted)
        }
        config.copy(views = config.views + (field.slotId to changed))
    }
    is DatabaseField.View -> (config.views[field.slotId] as? ViewSlot.Local)?.let { slot ->
        config.copy(views = config.views + (field.slotId to slot.copy(view = viewWithField(slot.view, field.field, value))))
    }
}

/** [view] with [field] set to [value] (already validated). Shared with saved views (D11). */
fun viewWithField(view: ViewConfig, field: ViewField, value: JsonElement?): ViewConfig = when (field) {
    ViewField.Name -> view.copy(name = decode(stringSerializer, value))
    ViewField.Kind -> view.copy(kind = decode(ViewKind.serializer(), value))
    ViewField.Query -> view.copy(query = decode(StoredCode.serializer(), value))
    ViewField.RowMode -> view.copy(rowMode = decode(RowMode.serializer(), value))
    ViewField.ShowIncomplete -> view.copy(showIncomplete = decode(booleanSerializer, value))
    ViewField.Footer -> view.copy(footer = decode(booleanSerializer, value))
    ViewField.GroupFooter -> view.copy(groupFooter = decode(booleanSerializer, value))
    ViewField.GroupHeader -> view.copy(groupHeader = decode(GroupHeaderConfig.serializer(), value))
    ViewField.BoardColumnOrder -> view.copy(boardColumnOrder = decode(boardColumnOrderSerializer, value).ifEmpty { null })
    ViewField.Board -> view.copy(board = value?.let { decode(BoardOptions.serializer(), it) })
    is ViewField.Column -> view.copy(
        columns = if (value == null) view.columns - field.key else view.columns + (field.key to decode(ColumnConfig.serializer(), value)),
    )
    is ViewField.FooterCell -> view.copy(
        footerCells = if (value == null) view.footerCells - field.key else view.footerCells + (field.key to decode(FooterCell.serializer(), value)),
    )
}

/** The JSON of a value for a `database.set`, canonical. */
fun <T> fieldValue(serializer: KSerializer<T>, value: T): JsonElement = canonicalElement(serializer, value)
