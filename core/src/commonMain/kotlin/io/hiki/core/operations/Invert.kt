package io.hiki.core.operations

import io.hiki.core.databases.BlockFormulaTarget
import io.hiki.core.databases.DatabaseField
import io.hiki.core.databases.FieldState
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.ViewField
import io.hiki.core.databases.FormulaTarget
import io.hiki.core.databases.blockHoldsFormula
import io.hiki.core.databases.rewriteFormulaInBlock
import io.hiki.core.databases.canonical
import io.hiki.core.databases.fieldState
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.model.BlockId
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.EntityKind
import io.hiki.core.model.SelectChoice
import io.hiki.core.properties.choiceBefore
import io.hiki.core.properties.declaredSelect
import io.hiki.core.properties.keepChoiceStyles
import io.hiki.core.properties.movedChoices
import io.hiki.core.model.PageId
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.model.copiedBlockIdOf
import io.hiki.core.canvas.isGeometry
import io.hiki.core.ordering.FractionalIndex
import kotlinx.serialization.json.JsonElement

/**
 * One change of an undo (or redo), and the condition under which it may run without asking (docs/operations.md §4).
 * A failed precondition means someone else changed the entity since our edit: the undo stops with an [UndoConflict]
 * and the user decides ("Undo anyway" or "Cancel").
 */
data class UndoChange(
    val change: Change,
    val precondition: UndoPrecondition,
    /**
     * A soft precondition (docs/canvas.md §2.8, decided 8): when it fails, the change is dropped from the undo group
     * silently (someone else's newer geometry stays) instead of raising an [UndoConflict]; a group whose changes are all
     * dropped is consumed as a no-op.
     */
    val softPrecondition: Boolean = false,
)

/** What a failed precondition (or an undo that can no longer be applied) reports about an entity. */
enum class ConflictAspect {
    Text,
    Title,

    /** Parent page (or page of a block) and position. */
    Position,

    /** In the trash or not. */
    DeletedState,

    /** The undo would be rejected now, e.g. moving a page back would create a cycle or the row is gone. */
    NotApplicable,

    /** A property value (or rows of a bulk change) changed (docs/properties.md §2). */
    Value,

    /** A type's or property's definition changed: name, value type, flags, default or order. */
    Definition,

    /** Whether a page implements a type changed. */
    Membership,

    /** A field of a database block's view configuration (docs/databases.md D1.3, D10). */
    View,
}

/** One entity an undo would overwrite, and what changed on it. */
data class ConflictedEntity(val entityKind: EntityKind, val entityId: String, val aspect: ConflictAspect)

/** What must still hold for an [UndoChange] to run without asking. A missing row never satisfies a precondition. */
sealed interface UndoPrecondition {
    suspend fun holds(reader: RowReader): Boolean

    /** The conflict to report when this precondition fails; null for [Always]. */
    val conflict: ConflictedEntity?

    /** Creating rows is undone by a soft delete, which can always be restored again. */
    data object Always : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean = true
        override val conflict: ConflictedEntity? get() = null
    }

    data class PageDeletedIs(val pageId: PageId, val deleted: Boolean) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean = reader.page(pageId)?.deleted == deleted
        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Page, pageId.value, ConflictAspect.DeletedState)
    }

    data class BlockDeletedIs(val blockId: BlockId, val deleted: Boolean) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean = reader.block(blockId)?.deleted == deleted
        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Block, blockId.value, ConflictAspect.DeletedState)
    }

    data class PageTitleIs(val pageId: PageId, val title: String) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean = reader.page(pageId)?.title == title
        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Page, pageId.value, ConflictAspect.Title)
    }

    data class PageLocationIs(val pageId: PageId, val parentId: PageId?, val position: FractionalIndex) :
        UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean {
            val page = reader.page(pageId) ?: return false
            return page.parentId == parentId && page.position == position
        }

        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Page, pageId.value, ConflictAspect.Position)
    }

    data class BlockLocationIs(val blockId: BlockId, val pageId: PageId, val position: FractionalIndex) :
        UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean {
            val block = reader.block(blockId) ?: return false
            return block.pageId == pageId && block.position == position
        }

        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Block, blockId.value, ConflictAspect.Position)
    }

    data class BlockTextIs(val blockId: BlockId, val text: String) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean = reader.block(blockId)?.text == text
        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Block, blockId.value, ConflictAspect.Text)
    }

    /**
     * A selective text undo ([TextUndo]) names character ids of the block's epoch [seedVersion]; after an epoch reset
     * (docs/rtc-r5.md §3.5, "Undo templates") none of them exist any more. Holds while the block's state is still of that
     * epoch. When it fails, "Undo anyway" falls back to the full-text undo: the block's text goes back to [textBefore]
     * (its text right before the undone change; [resolveForUndo]).
     */
    data class TextEpochIs(val blockId: BlockId, val seedVersion: Long, val textBefore: String) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean =
            reader.block(blockId)?.let(BlockTexts::stateOf)?.seedVersion == seedVersion

        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Block, blockId.value, ConflictAspect.Text)
    }

    // ---- Properties and types (docs/properties.md §2) ----

    data class TypeNameIs(val typeId: TypeId, val name: String) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean = reader.type(typeId)?.name == name
        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Type, typeId.value, ConflictAspect.Definition)
    }

    data class TypeDeletedIs(val typeId: TypeId, val deleted: Boolean) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean = reader.type(typeId)?.deleted == deleted
        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Type, typeId.value, ConflictAspect.DeletedState)
    }

    /** The property's [field] still has the value it has in [expected] (our edit's result). */
    data class PropertyFieldIs(val expected: PropertyDefinition, val field: PropertyField) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean {
            val current = reader.property(expected.id) ?: return false
            return field.of(current) == field.of(expected)
        }

        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Property, expected.id.value, ConflictAspect.Definition)
    }

    data class PropertyDeletedIs(val propertyId: PropertyId, val deleted: Boolean) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean = reader.property(propertyId)?.deleted == deleted
        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Property, propertyId.value, ConflictAspect.DeletedState)
    }

    data class MembershipActiveIs(val pageId: PageId, val typeId: TypeId, val active: Boolean) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean {
            val membership = reader.membership(pageId, typeId) ?: return !active
            return membership.deleted != active
        }

        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Membership, TypeMembership.entityIdOf(pageId, typeId), ConflictAspect.Membership)
    }

    /** The row at [path] is live and holds [value]. */
    data class ValueIs(val pageId: PageId, val path: ValuePath, val value: PropertyValue) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean {
            val row = reader.value(pageId, path) ?: return false
            return !row.deleted && row.value == value
        }

        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Value, PropertyValueRow.entityIdOf(pageId, path), ConflictAspect.Value)
    }

    data class ValueDeletedIs(val pageId: PageId, val path: ValuePath, val deleted: Boolean) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean = reader.value(pageId, path)?.deleted == deleted
        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Value, PropertyValueRow.entityIdOf(pageId, path), ConflictAspect.DeletedState)
    }

    data class ValuePositionIs(val pageId: PageId, val path: ValuePath, val position: FractionalIndex) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean = reader.value(pageId, path)?.position == position
        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Value, PropertyValueRow.entityIdOf(pageId, path), ConflictAspect.Position)
    }

    data class TypeIconIs(val typeId: TypeId, val icon: String?) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean {
            val type = reader.type(typeId) ?: return false
            return type.icon == icon
        }
        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Type, typeId.value, ConflictAspect.Definition)
    }

    /**
     * One choice of the property's select still has [value] in [aspect] (its colour, its icon, or the id of the choice
     * right before it: null = first) (docs/properties.md §1.11). Fails if the choice or the select is gone.
     */
    data class ChoiceIs(val propertyId: PropertyId, val choiceId: ChoiceId, val aspect: ChoiceAspect, val value: String?) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean {
            val choices = reader.property(propertyId)?.valueType?.declaredSelect?.choices ?: return false
            val choice = choices.firstOrNull { it.id == choiceId } ?: return false
            return aspect.of(choices, choice) == value
        }

        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Property, propertyId.value, ConflictAspect.Definition)
    }

    data class MembershipPositionIs(val pageId: PageId, val typeId: TypeId, val position: FractionalIndex?) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean {
            val membership = reader.membership(pageId, typeId) ?: return false
            return membership.position == position
        }
        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Membership, TypeMembership.entityIdOf(pageId, typeId), ConflictAspect.Position)
    }

    /** The own property at [path] still declares [valueType]. */
    data class DeclaredTypeIs(val pageId: PageId, val path: ValuePath, val valueType: ValueType?) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean {
            val row = reader.value(pageId, path) ?: return false
            return row.declaredType == valueType
        }
        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Value, PropertyValueRow.entityIdOf(pageId, path), ConflictAspect.Value)
    }

    /** [pageId]'s preview override at [path] is still [show] (null: none). */
    data class PreviewIs(val pageId: PageId, val path: ValuePath, val show: Boolean?) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean = reader.previewOverride(pageId, path)?.show == show
        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Preview, PagePreviewOverride.entityIdOf(pageId, path), ConflictAspect.Value)
    }

    /**
     * The database block's [field] still holds [value] (our edit's result, canonical JSON; null = a map entry that
     * isn't there). A block that is gone, unreadable, or lost the field's slot never satisfies it.
     */
    data class DatabaseFieldIs(val blockId: BlockId, val field: DatabaseField, val value: JsonElement?) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean {
            val config = reader.block(blockId)?.let { parseDatabaseBlock(it.text) } ?: return false
            return fieldState(config, field) == FieldState.Present(value)
        }

        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Block, blockId.value, ConflictAspect.View)
    }

    /**
     * The block's canvas [field] still holds [value] (our edit's result, canonical JSON; null = not set). A missing
     * block, or a field the placement no longer has, never satisfies it (docs/canvas.md §2.8).
     */
    data class CanvasFieldIs(val blockId: BlockId, val field: io.hiki.core.canvas.CanvasField, val value: JsonElement?) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean {
            val block = reader.block(blockId) ?: return false
            return io.hiki.core.canvas.canvasFieldState(block.canvas, field) == io.hiki.core.canvas.CanvasFieldState.Present(value)
        }

        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Block, blockId.value, ConflictAspect.Position)
    }

    /**
     * The saved view's [field] still holds [value] (our edit's result, canonical JSON; null = a map entry that isn't
     * there). A missing or unreadable saved view never satisfies it (docs/databases.md D11.2).
     */
    data class SavedViewFieldIs(val savedViewId: SavedViewId, val field: ViewField, val value: JsonElement?) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean {
            val row = reader.savedView(savedViewId) ?: return false
            return savedViewFieldState(row, field) == FieldValue(value)
        }

        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.SavedView, savedViewId.value, ConflictAspect.View)
    }

    data class SavedViewDeletedIs(val savedViewId: SavedViewId, val deleted: Boolean) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean = reader.savedView(savedViewId)?.deleted == deleted
        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.SavedView, savedViewId.value, ConflictAspect.DeletedState)
    }

    /**
     * The formula at [target] still reads [text] (G23: our rewrite's result). An inline target holds if some inline
     * formula of the block has that code. A gone block, view or cell never satisfies it.
     */
    data class FormulaTextIs(val target: FormulaTarget, val text: String) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean = when (target) {
            is BlockFormulaTarget -> reader.block(target.blockId)?.let { blockHoldsFormula(target, it.text, text) } == true
            is FormulaTarget.Computed -> reader.property(target.propertyId)?.formula?.text == text
            is io.hiki.core.databases.SavedViewFormulaTarget ->
                reader.savedView(target.savedViewId)?.let { io.hiki.core.databases.savedViewFormulaTextAt(target, it.config) } == text
        }

        override val conflict: ConflictedEntity
            get() = when (target) {
                is BlockFormulaTarget.Inline -> ConflictedEntity(EntityKind.Block, target.blockId.value, ConflictAspect.Text)
                is BlockFormulaTarget -> ConflictedEntity(EntityKind.Block, target.blockId.value, ConflictAspect.View)
                is FormulaTarget.Computed -> ConflictedEntity(EntityKind.Property, target.propertyId.value, ConflictAspect.Definition)
                is io.hiki.core.databases.SavedViewFormulaTarget -> ConflictedEntity(EntityKind.SavedView, target.savedViewId.value, ConflictAspect.View)
            }
    }

    /** Exactly [count] rows still carry the bulk [mark]: none of them was edited since (docs/properties.md §2.3). */
    data class BulkIntact(val mark: String, val count: Int) : UndoPrecondition {
        override suspend fun holds(reader: RowReader): Boolean = reader.valuesMarked(mark).size == count
        override val conflict: ConflictedEntity
            get() = ConflictedEntity(EntityKind.Value, mark, ConflictAspect.Value)
    }
}

/** What of a select choice an undo sets back (docs/properties.md §1.11). */
enum class ChoiceAspect {
    Color,
    Icon,

    /** Its label (never null). */
    Label,

    /** Its place: the id of the choice right before it (null: first). */
    Predecessor,
    ;

    fun of(choices: List<SelectChoice>, choice: SelectChoice): String? = when (this) {
        Color -> choice.color
        Icon -> choice.icon
        Label -> choice.label
        Predecessor -> choiceBefore(choices, choice.id)?.value
    }

    /** The change that sets this aspect of [choiceId] to [value]. */
    fun changeSetting(propertyId: PropertyId, choiceId: ChoiceId, value: String?): Change = when (this) {
        Color -> Change.PropertySetChoiceColor(propertyId, choiceId, value)
        Icon -> Change.PropertySetChoiceIcon(propertyId, choiceId, value)
        Label -> Change.PropertyRenameChoice(propertyId, choiceId, value.orEmpty())
        Predecessor -> Change.PropertyMoveChoice(propertyId, choiceId, value?.let(::ChoiceId))
    }

    /** The value [change] sets for this aspect; null pair if [change] is not this aspect's kind. */
    fun valueSetBy(change: Change): Pair<ChoiceId, String?>? = when {
        this == Color && change is Change.PropertySetChoiceColor -> change.choiceId to change.color
        this == Icon && change is Change.PropertySetChoiceIcon -> change.choiceId to change.icon
        this == Label && change is Change.PropertyRenameChoice -> change.choiceId to change.label
        this == Predecessor && change is Change.PropertyMoveChoice -> change.choiceId to change.afterChoiceId?.value
        else -> null
    }
}

/**
 * The undo of a choice change (§1.11): set [aspect] back to its value before, on the condition that it still is what
 * the change made it. Empty when the change had no effect (the choice is gone, nothing changed).
 */
private suspend fun invertChoiceChange(change: Change, aspect: ChoiceAspect, propertyId: PropertyId, viewBefore: RowReader): List<UndoChange> {
    val (choiceId, newValue) = aspect.valueSetBy(change) ?: return emptyList()
    val choices = viewBefore.property(propertyId)?.valueType?.declaredSelect?.choices ?: return emptyList()
    val choice = choices.firstOrNull { it.id == choiceId } ?: return emptyList()
    if (aspect == ChoiceAspect.Predecessor) {
        val move = change as Change.PropertyMoveChoice
        if (movedChoices(choices, move.choiceId, move.afterChoiceId) == null) return emptyList()
    }
    val oldValue = aspect.of(choices, choice)
    if (oldValue == newValue) return emptyList()
    return listOf(UndoChange(aspect.changeSetting(propertyId, choiceId, oldValue), UndoPrecondition.ChoiceIs(propertyId, choiceId, aspect, newValue)))
}

/** The fields of a [PropertyDefinition] an undo can set back. */
enum class PropertyField {
    Name,
    ValueType,
    MayBeEmpty,
    Shareable,
    Default,
    Position,
    Preview,
    PreviewName,
    NestedInto,
    Formula,
    ;

    fun of(property: PropertyDefinition): Any? = when (this) {
        Name -> property.name
        ValueType -> property.valueType
        MayBeEmpty -> property.mayBeEmpty
        Shareable -> property.shareable
        Default -> property.defaultValue
        Position -> property.position
        Preview -> property.preview
        PreviewName -> property.previewName
        NestedInto -> property.nestedInto
        Formula -> property.formula
    }

    /** The change that sets this field to its value in [source]. */
    fun changeSetting(source: PropertyDefinition): Change = when (this) {
        Name -> Change.PropertyRename(source.id, source.name)
        ValueType -> Change.PropertySetValueType(source.id, source.valueType)
        MayBeEmpty -> Change.PropertySetMayBeEmpty(source.id, source.mayBeEmpty)
        Shareable -> Change.PropertySetShareable(source.id, source.shareable)
        Default -> Change.PropertySetDefault(source.id, source.defaultValue)
        Position -> Change.PropertyMove(source.id, source.position)
        Preview -> Change.PropertySetPreview(source.id, source.preview)
        PreviewName -> Change.PropertySetPreviewName(source.id, source.previewName)
        NestedInto -> Change.PropertySetNestedInto(source.id, source.nestedInto)
        Formula -> Change.PropertySetFormula(source.id, source.formula)
    }

    /** [property] with this field as [change] (a change [changeSetting] produces) sets it; null for another change. */
    fun applyChange(property: PropertyDefinition, change: Change): PropertyDefinition? = when {
        this == Name && change is Change.PropertyRename -> property.copy(name = change.name)
        this == ValueType && change is Change.PropertySetValueType -> property.copy(valueType = change.valueType)
        this == MayBeEmpty && change is Change.PropertySetMayBeEmpty -> property.copy(mayBeEmpty = change.mayBeEmpty)
        this == Shareable && change is Change.PropertySetShareable -> property.copy(shareable = change.shareable)
        this == Default && change is Change.PropertySetDefault -> property.copy(defaultValue = change.defaultValue)
        this == Position && change is Change.PropertyMove -> property.copy(position = change.position)
        this == Preview && change is Change.PropertySetPreview -> property.copy(preview = change.preview)
        this == PreviewName && change is Change.PropertySetPreviewName -> property.copy(previewName = change.previewName)
        this == NestedInto && change is Change.PropertySetNestedInto -> property.copy(nestedInto = change.childId)
        this == Formula && change is Change.PropertySetFormula -> property.copy(formula = change.formula)
        else -> null
    }
}

/**
 * The undo changes of [change], computed from the state just before it ([viewBefore]), in the order they must run.
 * Empty if the change had no effect (for example deleting a page that was already deleted) or refers to rows that do
 * not exist (apply rejects those anyway).
 */
suspend fun invert(change: Change, viewBefore: TreeReader): List<UndoChange> = when (change) {
    is Change.PageCreate -> listOf(UndoChange(Change.PageDelete(change.pageId), UndoPrecondition.Always))
    is Change.BlockCreate -> listOf(UndoChange(Change.BlockDelete(change.blockId), UndoPrecondition.Always))
    // Undoing a copy deletes the copies, like undoing block.create (ui-types.md T5).
    is Change.PageCopyBlocks -> copiedBlockSources(viewBefore, change.fromPageId).map { source ->
        UndoChange(Change.BlockDelete(copiedBlockIdOf(change.toPageId, source.id)), UndoPrecondition.Always)
    }
    // Undoing the creation soft-deletes the hidden page; the type screen shows its blocks either way, so another
    // device's description text on the same page never disappears through this undo (ui-types.md T1).
    is Change.TypeCreateDescription -> {
        val page = viewBefore.page(change.pageId)
        when {
            page == null -> listOf(UndoChange(Change.PageDelete(change.pageId), UndoPrecondition.Always))
            page.deleted && page.descriptionOf == change.typeId ->
                listOf(UndoChange(Change.PageDelete(change.pageId), UndoPrecondition.PageDeletedIs(change.pageId, deleted = false)))
            else -> emptyList()
        }
    }

    is Change.PageRename -> {
        val page = viewBefore.page(change.pageId)
        if (page == null || page.title == change.title) {
            emptyList()
        } else {
            listOf(
                UndoChange(
                    Change.PageRename(change.pageId, page.title),
                    UndoPrecondition.PageTitleIs(change.pageId, change.title),
                ),
            )
        }
    }

    is Change.PageMove -> {
        val page = viewBefore.page(change.pageId)
        if (page == null || (page.parentId == change.parentId && page.position == change.position)) {
            emptyList()
        } else {
            listOf(
                UndoChange(
                    Change.PageMove(change.pageId, page.parentId, page.position),
                    UndoPrecondition.PageLocationIs(change.pageId, change.parentId, change.position),
                ),
            )
        }
    }

    is Change.PageDelete -> {
        val page = viewBefore.page(change.pageId)
        if (page == null || page.deleted) {
            emptyList()
        } else {
            listOf(
                UndoChange(
                    Change.PageRestore(change.pageId),
                    UndoPrecondition.PageDeletedIs(change.pageId, deleted = true),
                ),
            )
        }
    }

    is Change.PageRestore -> invertPageRestore(change, viewBefore)

    // Deleted forever: not undoable (the dialog says so).
    is Change.PagePurge -> emptyList()

    // Comment actions are not on the page's undo stack (docs/comments.md §8: each offers Undo in its snackbar).
    is Change.CommentCreate, is Change.CommentReply, is Change.CommentEdit, is Change.CommentDelete, is Change.CommentRestore,
    is Change.CommentDeleteThread, is Change.CommentResolve, is Change.CommentReact,
    -> emptyList()

    // Iterations are not on the page's undo stack (docs/iterations.md §7.2: saving isn't undone; Delete in the list is).
    is Change.PageSaveIteration, is Change.IterationEdit, is Change.IterationDelete, is Change.IterationKeep, is Change.IterationSetPublished -> emptyList()

    // A re-anchoring is part of the editor's step (Enter, merge, paste of a cut): undo puts the thread back as it was.
    is Change.CommentReanchor -> {
        val thread = viewBefore.commentThread(change.threadId)
        if (thread == null) {
            emptyList()
        } else {
            listOf(UndoChange(Change.CommentReanchor(thread.id, thread.level, thread.blockId, thread.anchor, note = thread.note), UndoPrecondition.Always))
        }
    }

    is Change.BlockEditText -> {
        val block = viewBefore.block(change.blockId)
        if (block == null || block.text == change.text) {
            emptyList()
        } else {
            // The base is a placeholder; resolveForUndo sets it to the text version current at undo time.
            listOf(
                UndoChange(
                    Change.BlockEditText(change.blockId, block.text, baseTextVersion = block.textVersion),
                    UndoPrecondition.BlockTextIs(change.blockId, change.text),
                ),
            )
        }
    }

    // Selective: only this delta's own effect (docs/rtc.md §4.4); a template resolved at undo time. Its precondition only
    // fails after an epoch reset (docs/rtc-r5.md §3.5).
    is Change.BlockTextDelta -> TextUndo.inverseOf(change, viewBefore)

    // A system housekeeping change: nothing to undo (docs/rtc-r5.md §3.1).
    is Change.BlockReseed -> emptyList()

    // docs/rtc-r5.md §5.5: the inverse of a split is a merge back (revive in place), of a merge a split into the
    // restored block; others' typing in between moves along and stays.
    is Change.BlockSplit -> if (viewBefore.block(change.blockId) == null) {
        emptyList()
    } else {
        listOf(UndoChange(Change.BlockMerge(change.newBlockId, into = change.blockId), UndoPrecondition.Always))
    }
    is Change.BlockMerge -> invertBlockMerge(change, viewBefore)

    // Selective title undo (docs/rtc-r5.md §6): only this delta's own effect, like block text.
    is Change.PageTitleDelta -> TextUndo.inverseOf(change, viewBefore)

    is Change.DatabaseSet -> invertDatabaseSet(change, viewBefore)
    is Change.CanvasSet -> invertCanvasSet(change, viewBefore)
    is Change.SavedViewCreate -> listOf(UndoChange(Change.SavedViewDelete(change.savedViewId), UndoPrecondition.Always))
    is Change.SavedViewSet -> invertSavedViewSet(change, viewBefore)
    is Change.SavedViewDelete -> {
        val row = viewBefore.savedView(change.savedViewId)
        if (row == null || row.deleted) emptyList()
        else listOf(UndoChange(Change.SavedViewRestore(change.savedViewId), UndoPrecondition.SavedViewDeletedIs(change.savedViewId, deleted = true)))
    }
    is Change.SavedViewRestore -> {
        val row = viewBefore.savedView(change.savedViewId)
        if (row == null || !row.deleted) emptyList()
        else listOf(UndoChange(Change.SavedViewDelete(change.savedViewId), UndoPrecondition.SavedViewDeletedIs(change.savedViewId, deleted = false)))
    }

    // G23: undo rewrites back, as a compare-and-set from our text; nothing to undo if the rewrite found other text.
    is Change.RewriteFormula -> when (val target = change.target) {
        is BlockFormulaTarget -> {
            val block = viewBefore.block(target.blockId)
            if (block == null || rewriteFormulaInBlock(target, block.text, change.from, change.to).let { it == null || it == block.text }) {
                emptyList()
            } else {
                listOf(UndoChange(Change.RewriteFormula(target, change.to, change.from), UndoPrecondition.FormulaTextIs(target, change.to)))
            }
        }
        is FormulaTarget.Computed -> {
            val formula = viewBefore.property(target.propertyId)?.formula
            if (formula == null || formula.text != change.from || change.from == change.to) {
                emptyList()
            } else {
                listOf(UndoChange(Change.RewriteFormula(target, change.to, change.from), UndoPrecondition.FormulaTextIs(target, change.to)))
            }
        }
        is io.hiki.core.databases.SavedViewFormulaTarget -> {
            val row = viewBefore.savedView(target.savedViewId)
            if (row == null || io.hiki.core.databases.rewriteFormulaInSavedView(target, row.config, change.from, change.to).let { it == null || it == row.config }) {
                emptyList()
            } else {
                listOf(UndoChange(Change.RewriteFormula(target, change.to, change.from), UndoPrecondition.FormulaTextIs(target, change.to)))
            }
        }
    }

    // G22: undo sets every view field the rename wrote back, as field-level sets from our values.
    is Change.RenameSharedField -> invertRenameSharedField(change, viewBefore)

    is Change.BlockMove -> {
        val block = viewBefore.block(change.blockId)
        if (block == null || (block.pageId == change.pageId && block.position == change.position)) {
            emptyList()
        } else {
            listOf(
                UndoChange(
                    Change.BlockMove(change.blockId, block.pageId, block.position),
                    UndoPrecondition.BlockLocationIs(change.blockId, change.pageId, change.position),
                ),
            )
        }
    }

    is Change.BlockDelete -> {
        val block = viewBefore.block(change.blockId)
        if (block == null || block.deleted) {
            emptyList()
        } else {
            listOf(
                UndoChange(
                    Change.BlockRestore(change.blockId),
                    UndoPrecondition.BlockDeletedIs(change.blockId, deleted = true),
                ),
            )
        }
    }

    is Change.BlockRestore -> {
        val block = viewBefore.block(change.blockId)
        if (block == null || !block.deleted) {
            emptyList()
        } else {
            listOf(
                UndoChange(
                    Change.BlockDelete(change.blockId),
                    UndoPrecondition.BlockDeletedIs(change.blockId, deleted = false),
                ),
            )
        }
    }

    is Change.TypeCreate -> listOf(UndoChange(Change.TypeDelete(change.typeId), UndoPrecondition.Always))
    is Change.TypeRename -> {
        val type = viewBefore.type(change.typeId)
        if (type == null || type.name == change.name) {
            emptyList()
        } else {
            listOf(UndoChange(Change.TypeRename(change.typeId, type.name), UndoPrecondition.TypeNameIs(change.typeId, change.name)))
        }
    }
    is Change.TypeDelete -> {
        val type = viewBefore.type(change.typeId)
        if (type == null || type.deleted) emptyList()
        else listOf(UndoChange(Change.TypeRestore(change.typeId), UndoPrecondition.TypeDeletedIs(change.typeId, deleted = true)))
    }
    is Change.TypeRestore -> {
        val type = viewBefore.type(change.typeId)
        if (type == null || !type.deleted) emptyList()
        else listOf(UndoChange(Change.TypeDelete(change.typeId), UndoPrecondition.TypeDeletedIs(change.typeId, deleted = false)))
    }
    is Change.PropertyCreate -> listOf(UndoChange(Change.PropertyDelete(change.propertyId), UndoPrecondition.Always))
    is Change.PropertyCreateChild -> listOf(UndoChange(Change.PropertyDelete(change.propertyId), UndoPrecondition.Always))
    is Change.PropertyRename -> invertPropertyField(change.propertyId, PropertyField.Name, viewBefore) { it.copy(name = change.name) }
    is Change.PropertySetValueType -> invertPropertyField(change.propertyId, PropertyField.ValueType, viewBefore) {
        it.copy(valueType = keepChoiceStyles(it.valueType, change.valueType))
    }
    is Change.PropertyMoveChoice -> invertChoiceChange(change, ChoiceAspect.Predecessor, change.propertyId, viewBefore)
    is Change.PropertySetChoiceColor -> invertChoiceChange(change, ChoiceAspect.Color, change.propertyId, viewBefore)
    is Change.PropertySetChoiceIcon -> invertChoiceChange(change, ChoiceAspect.Icon, change.propertyId, viewBefore)
    is Change.PropertyRenameChoice -> invertChoiceChange(change, ChoiceAspect.Label, change.propertyId, viewBefore)
    is Change.PropertySetMayBeEmpty ->
        invertPropertyField(change.propertyId, PropertyField.MayBeEmpty, viewBefore) { it.copy(mayBeEmpty = change.mayBeEmpty) }
    is Change.PropertySetShareable ->
        invertPropertyField(change.propertyId, PropertyField.Shareable, viewBefore) { it.copy(shareable = change.shareable) }
    is Change.PropertySetDefault ->
        invertPropertyField(change.propertyId, PropertyField.Default, viewBefore) { it.copy(defaultValue = change.defaultValue) }
    is Change.PropertyMove -> invertPropertyField(change.propertyId, PropertyField.Position, viewBefore) { it.copy(position = change.position) }
    is Change.PropertySetPreview ->
        invertPropertyField(change.propertyId, PropertyField.Preview, viewBefore) { it.copy(preview = change.preview) }
    is Change.PropertySetPreviewName ->
        invertPropertyField(change.propertyId, PropertyField.PreviewName, viewBefore) { it.copy(previewName = change.previewName) }
    is Change.PropertySetNestedInto ->
        invertPropertyField(change.propertyId, PropertyField.NestedInto, viewBefore) { it.copy(nestedInto = change.childId) }
    is Change.PropertySetFormula ->
        invertPropertyField(change.propertyId, PropertyField.Formula, viewBefore) { it.copy(formula = change.formula) }
    is Change.TypeSetIcon -> {
        val type = viewBefore.type(change.typeId)
        if (type == null || type.icon == change.icon) {
            emptyList()
        } else {
            listOf(UndoChange(Change.TypeSetIcon(change.typeId, type.icon), UndoPrecondition.TypeIconIs(change.typeId, change.icon)))
        }
    }
    is Change.PageMoveType -> {
        val membership = viewBefore.membership(change.pageId, change.typeId)
        if (membership == null || membership.position == change.position) {
            emptyList()
        } else {
            listOf(
                UndoChange(
                    Change.PageMoveType(change.pageId, change.typeId, membership.position),
                    UndoPrecondition.MembershipPositionIs(change.pageId, change.typeId, change.position),
                ),
            )
        }
    }
    is Change.ValueDeclare -> {
        val row = viewBefore.value(change.pageId, change.path)
        if (row == null || row.declaredType == change.valueType) {
            emptyList()
        } else {
            listOf(
                UndoChange(
                    Change.ValueDeclare(change.pageId, change.path, row.declaredType),
                    UndoPrecondition.DeclaredTypeIs(change.pageId, change.path, change.valueType),
                ),
            )
        }
    }
    is Change.PageSetPreview -> {
        val before = viewBefore.previewOverride(change.pageId, change.path)?.show
        if (before == change.show) {
            emptyList()
        } else {
            listOf(
                UndoChange(
                    Change.PageSetPreview(change.pageId, change.path, before),
                    UndoPrecondition.PreviewIs(change.pageId, change.path, change.show),
                ),
            )
        }
    }
    is Change.PropertyDelete -> {
        val property = viewBefore.property(change.propertyId)
        if (property == null || property.deleted) {
            emptyList()
        } else {
            listOf(UndoChange(Change.PropertyRestore(change.propertyId), UndoPrecondition.PropertyDeletedIs(change.propertyId, deleted = true)))
        }
    }
    is Change.PropertyRestore -> {
        val property = viewBefore.property(change.propertyId)
        if (property == null || !property.deleted) {
            emptyList()
        } else {
            listOf(UndoChange(Change.PropertyDelete(change.propertyId), UndoPrecondition.PropertyDeletedIs(change.propertyId, deleted = false)))
        }
    }

    // Bulk changes are inverted after they are applied, from the rows they marked (bulkInverse).
    is Change.PropertyFillMissing, is Change.PropertyDeleteValues, is Change.PropertyConvertValues,
    is Change.PropertyNestValues, is Change.PropertyRelocateValues, is Change.ValueRevertBulk, is Change.PropertyAdoptValues, is Change.TypeReleaseValues,
    is Change.PropertyRenameWithValues, is Change.PropertyReleaseValues,
    -> emptyList()

    is Change.PageAddType -> {
        val membership = viewBefore.membership(change.pageId, change.typeId)
        if (membership != null && !membership.deleted) {
            emptyList()
        } else {
            listOf(
                UndoChange(
                    Change.PageRemoveType(change.pageId, change.typeId),
                    UndoPrecondition.MembershipActiveIs(change.pageId, change.typeId, active = true),
                ),
            )
        }
    }
    is Change.PageRemoveType -> {
        val membership = viewBefore.membership(change.pageId, change.typeId)
        if (membership == null || membership.deleted) {
            emptyList()
        } else {
            listOf(
                UndoChange(
                    Change.PageAddType(change.pageId, change.typeId),
                    UndoPrecondition.MembershipActiveIs(change.pageId, change.typeId, active = false),
                ),
            )
        }
    }
    is Change.ValueSet -> invertValueSet(change, viewBefore)
    is Change.ValueMove -> {
        val row = viewBefore.value(change.pageId, change.path)
        val oldPosition = row?.position
        if (row == null || oldPosition == null || oldPosition == change.position) {
            emptyList()
        } else {
            listOf(
                UndoChange(
                    Change.ValueMove(change.pageId, change.path, oldPosition),
                    UndoPrecondition.ValuePositionIs(change.pageId, change.path, change.position),
                ),
            )
        }
    }
    is Change.ValueDelete -> {
        val row = viewBefore.value(change.pageId, change.path)
        if (row == null || row.deleted) {
            emptyList()
        } else {
            listOf(
                UndoChange(
                    Change.ValueRestore(change.pageId, change.path),
                    UndoPrecondition.ValueDeletedIs(change.pageId, change.path, deleted = true),
                ),
            )
        }
    }
    is Change.ValueRestore -> {
        val row = viewBefore.value(change.pageId, change.path)
        if (row == null || !row.deleted) {
            emptyList()
        } else {
            listOf(
                UndoChange(
                    Change.ValueDelete(change.pageId, change.path),
                    UndoPrecondition.ValueDeletedIs(change.pageId, change.path, deleted = false),
                ),
            )
        }
    }
    is Change.ValueRekey -> {
        val root = viewBefore.value(change.pageId, change.fromPath)
        if (root == null || root.deleted) {
            emptyList()
        } else {
            listOf(
                UndoChange(
                    Change.ValueRekey(change.pageId, change.toPath, change.fromPath),
                    UndoPrecondition.ValueIs(change.pageId, change.toPath, root.value),
                ),
            )
        }
    }

    is Change.Unknown -> emptyList()
}

/** Sets [field] back to its value before the change; [after] applies the change to the property. */
private suspend fun invertPropertyField(
    propertyId: PropertyId,
    field: PropertyField,
    viewBefore: RowReader,
    after: (PropertyDefinition) -> PropertyDefinition,
): List<UndoChange> {
    val before = viewBefore.property(propertyId) ?: return emptyList()
    val changed = after(before)
    if (field.of(before) == field.of(changed)) return emptyList()
    return listOf(UndoChange(field.changeSetting(before), UndoPrecondition.PropertyFieldIs(changed, field)))
}

/** Undoing a value write sets the old value back, or deletes a row the write created (or revived). */
private suspend fun invertValueSet(change: Change.ValueSet, viewBefore: RowReader): List<UndoChange> {
    // Where apply writes and what it stores: a late write of a converted property's old kind goes into its subproperty
    // (with the group header if it had none), an explicit empty written to a group is stored as the group (§1.9).
    val target = resolveValueSet(viewBefore, change)
    val path = target.path
    val stored = target.value
    // The header goes last: the value's undo still needs its parent row.
    val header = target.header?.let { header ->
        UndoChange(Change.ValueDelete(change.pageId, header), UndoPrecondition.ValueIs(change.pageId, header, PropertyValue.Group))
    }
    val row = viewBefore.value(change.pageId, path)
    val ours = UndoPrecondition.ValueIs(change.pageId, path, stored)
    if (row == null || row.deleted) return listOfNotNull(UndoChange(Change.ValueDelete(change.pageId, path), ours), header)
    val isElement = path.last is PathSegment.Element
    val positionChanged = isElement && change.position != null && change.position != row.position
    if (row.value == stored && !positionChanged) return listOfNotNull(header)
    // The base is a placeholder; resolveForUndo sets it to the version current at undo time.
    val setBack = Change.ValueSet(change.pageId, path, row.value, if (isElement) row.position else null, row.version)
    return listOfNotNull(UndoChange(setBack, ours), header)
}

/**
 * Undoing a `database.set` sets the field back to what it held (D1.3); a map entry or a slot that wasn't there is
 * removed again. Nothing to undo when the block wasn't a readable database block or the field's slot was missing.
 */
private suspend fun invertDatabaseSet(change: Change.DatabaseSet, viewBefore: RowReader): List<UndoChange> {
    val config = viewBefore.block(change.blockId)?.let { parseDatabaseBlock(it.text) } ?: return emptyList()
    val ours = change.value?.let(::canonical)
    val before = fieldState(config, change.field) as? FieldState.Present ?: return emptyList()
    if (before.value == ours) return emptyList()
    return listOf(UndoChange(Change.DatabaseSet(change.blockId, change.field, before.value), UndoPrecondition.DatabaseFieldIs(change.blockId, change.field, ours)))
}

/**
 * Undoing a `canvas.set` sets the field back to what it held (docs/canvas.md §2.8), with our value as the precondition;
 * soft for geometry (`at`, `size`, `z`): someone else's newer move is kept silently. Nothing to undo when the block
 * wasn't on a canvas page, the field was absent, or the value didn't change.
 */
private suspend fun invertCanvasSet(change: Change.CanvasSet, viewBefore: RowReader): List<UndoChange> {
    // Inverting runs before apply validates; an invalid value is rejected there, so there is nothing to undo.
    try {
        io.hiki.core.canvas.validateCanvasValue(change.field, change.value)
    } catch (invalid: io.hiki.core.canvas.InvalidCanvasValue) {
        return emptyList()
    }
    val block = viewBefore.block(change.blockId) ?: return emptyList()
    val page = viewBefore.page(block.pageId) ?: return emptyList()
    if (!page.isCanvas) return emptyList()
    val before = io.hiki.core.canvas.canvasFieldState(block.canvas, change.field) as? io.hiki.core.canvas.CanvasFieldState.Present ?: return emptyList()
    val afterStored = io.hiki.core.canvas.withCanvasField(block.canvas, change.field, change.value)
    val ours = (io.hiki.core.canvas.canvasFieldState(afterStored, change.field) as? io.hiki.core.canvas.CanvasFieldState.Present)?.value
    if (before.value == ours) return emptyList()
    return listOf(
        UndoChange(
            Change.CanvasSet(change.blockId, change.field, before.value),
            UndoPrecondition.CanvasFieldIs(change.blockId, change.field, ours),
            softPrecondition = change.field.isGeometry,
        ),
    )
}

/**
 * Undoing a `view.renameSharedField` (G22): each field it wrote is set back (`database.set` / `savedView.set`, with our
 * value as the precondition), so a field edited since is left alone. Nothing to undo where nothing was renamed.
 */
private suspend fun invertRenameSharedField(change: Change.RenameSharedField, viewBefore: RowReader): List<UndoChange> {
    fun renamed(view: io.hiki.core.databases.ViewConfig) =
        io.hiki.core.databases.renameSharedField(view, change.shareKey, change.from, change.to, change.keep)
    return when (val target = change.target) {
        is io.hiki.core.databases.SharedFieldTarget.Block -> {
            val config = viewBefore.block(target.blockId)?.let { parseDatabaseBlock(it.text) } ?: return emptyList()
            config.views.entries.sortedBy { it.key.value }.flatMap { (slotId, slot) ->
                val view = (slot as? io.hiki.core.databases.ViewSlot.Local)?.view ?: return@flatMap emptyList()
                io.hiki.core.databases.sharedFieldRenameWrites(view, renamed(view)).map { (field, after) ->
                    val databaseField = DatabaseField.View(slotId, field)
                    UndoChange(
                        Change.DatabaseSet(target.blockId, databaseField, io.hiki.core.databases.viewFieldValue(view, field)),
                        UndoPrecondition.DatabaseFieldIs(target.blockId, databaseField, after),
                    )
                }
            }
        }
        is io.hiki.core.databases.SharedFieldTarget.SavedView -> {
            val row = viewBefore.savedView(target.savedViewId) ?: return emptyList()
            val view = io.hiki.core.databases.parseSavedViewConfig(row.config) ?: return emptyList()
            io.hiki.core.databases.sharedFieldRenameWrites(view, renamed(view)).map { (field, after) ->
                UndoChange(
                    Change.SavedViewSet(target.savedViewId, field, io.hiki.core.databases.viewFieldValue(view, field)),
                    UndoPrecondition.SavedViewFieldIs(target.savedViewId, field, after),
                )
            }
        }
    }
}

/**
 * Undoing a `savedView.set` sets the field back (D11.2); nothing to undo when the saved view is missing or unreadable,
 * or the field already held our value.
 */
private suspend fun invertSavedViewSet(change: Change.SavedViewSet, viewBefore: RowReader): List<UndoChange> {
    val row = viewBefore.savedView(change.savedViewId) ?: return emptyList()
    val before = savedViewFieldState(row, change.field) ?: return emptyList()
    val ours = change.value?.let(::canonical)
    if (before.value == ours) return emptyList()
    return listOf(
        UndoChange(
            Change.SavedViewSet(change.savedViewId, change.field, before.value),
            UndoPrecondition.SavedViewFieldIs(change.savedViewId, change.field, ours),
        ),
    )
}

/** A restore clears the flag and may relocate; undo deletes again first, then moves back (reverse order). */
/**
 * The undo of `block.merge` (docs/rtc-r5.md §5.5): a split of the target right before the first character the merge put
 * there (the merge computed on [viewBefore]), into the merged block, which it restores. Nothing when the merge moves
 * nothing into the target and the block is in the trash already (a second merge of the same block).
 */
private suspend fun invertBlockMerge(change: Change.BlockMerge, viewBefore: RowReader): List<UndoChange> {
    val block = viewBefore.block(change.blockId) ?: return emptyList()
    val into = viewBefore.block(change.into) ?: return emptyList()
    if (change.blockId == change.into) return emptyList()
    val sourceState = BlockTexts.stateOf(block) ?: return emptyList()
    val targetState = BlockTexts.stateOf(into) ?: return emptyList()
    if (sourceState.length == 0) {
        // Apply only trashes a block without live items.
        return if (block.deleted) emptyList() else listOf(UndoChange(Change.BlockRestore(block.id), UndoPrecondition.BlockDeletedIs(block.id, deleted = true)))
    }
    val moved = io.hiki.core.text.TextMoves.merge(sourceState, block.id, targetState, into.id)
    val names = moved.ranges.groupBy { it.toReplica.value }
    var previous: io.hiki.core.text.CharId? = null
    var after: io.hiki.core.text.CharId? = null
    var found = false
    for (id in moved.target.allIds()) {
        if (names[id.replica.value]?.any { id.clock >= it.clock && id.clock - it.clock < it.length } == true) {
            after = previous
            found = true
            break
        }
        previous = id
    }
    if (!found) after = previous
    val split = UndoChange(Change.BlockSplit(change.into, change.blockId, block.position, after?.toString(), seed = moved.target.seedVersion), UndoPrecondition.Always)
    // A block merged from the trash goes back there (the split restores it).
    return if (block.deleted) listOf(split, UndoChange(Change.BlockDelete(change.blockId), UndoPrecondition.Always)) else listOf(split)
}

private suspend fun invertPageRestore(change: Change.PageRestore, viewBefore: RowReader): List<UndoChange> {
    val page = viewBefore.page(change.pageId) ?: return emptyList()
    val undoChanges = ArrayList<UndoChange>(2)
    if (page.deleted) {
        undoChanges.add(
            UndoChange(Change.PageDelete(change.pageId), UndoPrecondition.PageDeletedIs(change.pageId, deleted = false)),
        )
    }
    val newPosition = change.position
    if (newPosition != null && (page.parentId != change.parentId || page.position != newPosition)) {
        undoChanges.add(
            UndoChange(
                Change.PageMove(change.pageId, page.parentId, page.position),
                UndoPrecondition.PageLocationIs(change.pageId, change.parentId, newPosition),
            ),
        )
    }
    return undoChanges
}

/**
 * The change to emit for [undoChange] at undo time: a text edit's base becomes the block's current text version,
 * so the undo is an ordinary last-write-wins edit on top of the latest confirmed text (never a conflict copy).
 */
suspend fun resolveForUndo(undoChange: UndoChange, reader: RowReader): Change = when (val change = undoChange.change) {
    is Change.BlockEditText -> change.copy(baseTextVersion = reader.block(change.blockId)?.textVersion ?: change.baseTextVersion)
    // docs/rtc-r5.md §3.5: the block was reset since; the ids are gone, so the forced undo writes the whole text back.
    is Change.BlockTextDelta -> when (val precondition = undoChange.precondition) {
        is UndoPrecondition.TextEpochIs -> if (precondition.holds(reader)) {
            change
        } else {
            val block = reader.block(change.blockId)
            Change.BlockEditText(change.blockId, precondition.textBefore, baseTextVersion = block?.textVersion ?: 0)
        }
        else -> change
    }
    is Change.ValueSet -> change.copy(baseVersion = reader.value(change.pageId, change.path)?.version ?: change.baseVersion)
    else -> change
}
