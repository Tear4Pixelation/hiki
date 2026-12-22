package io.hiki.core.operations

import io.hiki.core.databases.canonical
import io.hiki.core.model.DeviceId
import io.hiki.core.model.EntityKind
import io.hiki.core.model.OperationId
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeMembership
import kotlin.time.Instant

/** What running a list of [UndoChange]s against the current state would do (docs/operations.md §4). */
sealed interface UndoPlan {
    /**
     * Emit [changes] as one normal operation (or several, see [OperationLimits.MAX_CHANGES_PER_OPERATION]).
     * [droppedChanges] counts changes a forced run left out because apply would reject them now; always 0 unforced.
     * [alreadyInPlace] are the indexes (into the planned undo changes) of changes left out because their effect is
     * already there (another device made the same change, or deleted what undo would delete): nothing to write, but
     * the redo must still be able to put our value back ([alreadyInPlaceMirror]). [changes] may then be empty.
     */
    data class Ready(val changes: List<Change>, val droppedChanges: Int, val alreadyInPlace: List<Int> = emptyList()) : UndoPlan

    /** Some preconditions failed (or a change can no longer be applied); nothing may run without asking. */
    data class Conflicted(val conflicts: List<ConflictedEntity>) : UndoPlan

    /** A forced run where no change can be applied any more. */
    data object NothingApplicable : UndoPlan
}

/**
 * Plans running [undoChanges] (in order) against [view]. Each change is checked against the state the earlier ones
 * leave behind, in a preview that never writes to [view].
 *
 * Unforced: every precondition must hold and apply must accept every change, otherwise the result lists all
 * [UndoPlan.Conflicted] entities. Forced ("Undo anyway"): preconditions are ignored and changes apply would reject
 * (a move back that would now create a cycle, a row that no longer exists) are dropped.
 * Changes whose effect is already in place (they would write nothing) are left out and listed in
 * [UndoPlan.Ready.alreadyInPlace], forced or not.
 * Text edits always use the block's current text version as base, so they never produce a conflict copy.
 */
suspend fun planUndo(undoChanges: List<UndoChange>, view: TreeReader, force: Boolean): UndoPlan {
    val preview = UndoPreview(view)
    val accepted = ArrayList<Change>(undoChanges.size)
    val alreadyInPlace = ArrayList<Int>()
    val conflicts = LinkedHashSet<ConflictedEntity>()
    var dropped = 0
    for ((index, undoChange) in undoChanges.withIndex()) {
        // docs/canvas.md §2.8: a soft precondition drops the change silently, forced or not (someone else's newer
        // geometry is newer intent).
        if (undoChange.softPrecondition && !undoChange.precondition.holds(preview)) continue
        if (!force && !undoChange.precondition.holds(preview)) {
            undoChange.precondition.conflict?.let(conflicts::add)
            continue
        }
        val resolved = resolveForUndo(undoChange, preview)
        // A22: the device checked only the marked rows it holds; the server checks them all (refusing with undoConflict).
        val change = if (!force && resolved is Change.ValueRevertBulk && undoChange.precondition is UndoPrecondition.BulkIntact) {
            resolved.copy(intact = true)
        } else {
            resolved
        }
        when (preview.tryApply(change)) {
            PreviewOutcome.Applied -> accepted.add(change)
            PreviewOutcome.NoEffect -> alreadyInPlace.add(index)
            PreviewOutcome.Rejected -> if (force) dropped++ else conflicts.add(notApplicableConflict(change))
        }
    }
    return when {
        conflicts.isNotEmpty() -> UndoPlan.Conflicted(conflicts.toList())
        accepted.isEmpty() && alreadyInPlace.isEmpty() -> UndoPlan.NothingApplicable
        else -> UndoPlan.Ready(accepted, dropped, alreadyInPlace)
    }
}

/**
 * The redo of an undo change whose effect was already in place ([UndoPlan.Ready.alreadyInPlace]): it puts back the
 * value our own edit had produced, which the change's precondition records (or, for undoing a creation, restores the
 * row). Without it, "Undo anyway" after another device made the same change would leave nothing to redo
 * (docs/operations.md §4: the forced undo is itself reversible). Null for a combination [invert] never produces.
 */
fun alreadyInPlaceMirror(undoChange: UndoChange): UndoChange? {
    val change = undoChange.change
    return when (val precondition = undoChange.precondition) {
        is UndoPrecondition.PageTitleIs -> (change as? Change.PageRename)?.let { rename ->
            UndoChange(Change.PageRename(rename.pageId, precondition.title), UndoPrecondition.PageTitleIs(rename.pageId, rename.title))
        }
        is UndoPrecondition.PageLocationIs -> (change as? Change.PageMove)?.let { move ->
            UndoChange(
                Change.PageMove(move.pageId, precondition.parentId, precondition.position),
                UndoPrecondition.PageLocationIs(move.pageId, move.parentId, move.position),
            )
        }
        is UndoPrecondition.BlockTextIs -> (change as? Change.BlockEditText)?.let { edit ->
            UndoChange(
                Change.BlockEditText(edit.blockId, precondition.text, baseTextVersion = edit.baseTextVersion),
                UndoPrecondition.BlockTextIs(edit.blockId, edit.text),
            )
        }
        is UndoPrecondition.BlockLocationIs -> (change as? Change.BlockMove)?.let { move ->
            UndoChange(
                Change.BlockMove(move.blockId, precondition.pageId, precondition.position),
                UndoPrecondition.BlockLocationIs(move.blockId, move.pageId, move.position),
            )
        }
        is UndoPrecondition.PageDeletedIs, is UndoPrecondition.BlockDeletedIs, UndoPrecondition.Always, is UndoPrecondition.TextEpochIs,
        -> deletedStateMirror(change)
        is UndoPrecondition.TypeNameIs -> (change as? Change.TypeRename)?.let { rename ->
            UndoChange(Change.TypeRename(rename.typeId, precondition.name), UndoPrecondition.TypeNameIs(rename.typeId, rename.name))
        }
        is UndoPrecondition.TypeDeletedIs, is UndoPrecondition.PropertyDeletedIs, is UndoPrecondition.ValueDeletedIs ->
            deletedStateMirror(change)
        is UndoPrecondition.PropertyFieldIs -> {
            val undone = precondition.field.applyChange(precondition.expected, change) ?: return null
            UndoChange(precondition.field.changeSetting(precondition.expected), UndoPrecondition.PropertyFieldIs(undone, precondition.field))
        }
        is UndoPrecondition.MembershipActiveIs -> when (change) {
            is Change.PageAddType -> UndoChange(
                Change.PageRemoveType(change.pageId, change.typeId),
                UndoPrecondition.MembershipActiveIs(change.pageId, change.typeId, active = true),
            )
            is Change.PageRemoveType -> UndoChange(
                Change.PageAddType(change.pageId, change.typeId),
                UndoPrecondition.MembershipActiveIs(change.pageId, change.typeId, active = false),
            )
            else -> null
        }
        is UndoPrecondition.ValueIs -> when (change) {
            is Change.ValueSet -> UndoChange(
                change.copy(value = precondition.value, position = null),
                UndoPrecondition.ValueIs(change.pageId, change.path, change.value),
            )
            // Undoing a creation the other device already deleted: the redo brings the row back.
            is Change.ValueDelete -> UndoChange(
                Change.ValueRestore(change.pageId, change.path),
                UndoPrecondition.ValueDeletedIs(change.pageId, change.path, deleted = true),
            )
            else -> null
        }
        is UndoPrecondition.ValuePositionIs -> (change as? Change.ValueMove)?.let { move ->
            UndoChange(
                Change.ValueMove(move.pageId, move.path, precondition.position),
                UndoPrecondition.ValuePositionIs(move.pageId, move.path, move.position),
            )
        }
        is UndoPrecondition.ChoiceIs -> precondition.aspect.valueSetBy(change)?.let { (choiceId, value) ->
            UndoChange(
                precondition.aspect.changeSetting(precondition.propertyId, choiceId, precondition.value),
                UndoPrecondition.ChoiceIs(precondition.propertyId, choiceId, precondition.aspect, value),
            )
        }
        is UndoPrecondition.TypeIconIs -> (change as? Change.TypeSetIcon)?.let { set ->
            UndoChange(Change.TypeSetIcon(set.typeId, precondition.icon), UndoPrecondition.TypeIconIs(set.typeId, set.icon))
        }
        is UndoPrecondition.MembershipPositionIs -> (change as? Change.PageMoveType)?.let { move ->
            UndoChange(
                Change.PageMoveType(move.pageId, move.typeId, precondition.position),
                UndoPrecondition.MembershipPositionIs(move.pageId, move.typeId, move.position),
            )
        }
        is UndoPrecondition.DeclaredTypeIs -> (change as? Change.ValueDeclare)?.let { declare ->
            UndoChange(
                Change.ValueDeclare(declare.pageId, declare.path, precondition.valueType),
                UndoPrecondition.DeclaredTypeIs(declare.pageId, declare.path, declare.valueType),
            )
        }
        is UndoPrecondition.PreviewIs -> (change as? Change.PageSetPreview)?.let { set ->
            UndoChange(Change.PageSetPreview(set.pageId, set.path, precondition.show), UndoPrecondition.PreviewIs(set.pageId, set.path, set.show))
        }
        is UndoPrecondition.DatabaseFieldIs -> (change as? Change.DatabaseSet)?.let { set ->
            UndoChange(Change.DatabaseSet(set.blockId, set.field, precondition.value), UndoPrecondition.DatabaseFieldIs(set.blockId, set.field, set.value?.let(::canonical)))
        }
        is UndoPrecondition.CanvasFieldIs -> (change as? Change.CanvasSet)?.let { set ->
            UndoChange(
                Change.CanvasSet(set.blockId, set.field, precondition.value),
                UndoPrecondition.CanvasFieldIs(set.blockId, set.field, set.value?.let(::canonical)),
                softPrecondition = undoChange.softPrecondition,
            )
        }
        is UndoPrecondition.SavedViewFieldIs -> (change as? Change.SavedViewSet)?.let { set ->
            UndoChange(
                Change.SavedViewSet(set.savedViewId, set.field, precondition.value),
                UndoPrecondition.SavedViewFieldIs(set.savedViewId, set.field, set.value?.let(::canonical)),
            )
        }
        is UndoPrecondition.SavedViewDeletedIs -> deletedStateMirror(change)
        // G23: puts our rewrite's text back, from the text the undo would have written.
        is UndoPrecondition.FormulaTextIs -> (change as? Change.RewriteFormula)?.let { rewrite ->
            UndoChange(Change.RewriteFormula(rewrite.target, rewrite.to, precondition.text), UndoPrecondition.FormulaTextIs(rewrite.target, rewrite.to))
        }
        // A bulk revert that writes nothing has no rows left to redo.
        is UndoPrecondition.BulkIntact -> null
    }
}

/** Deleting and restoring mirror each other. */
private fun deletedStateMirror(change: Change): UndoChange? = when (change) {
    is Change.PageDelete -> UndoChange(Change.PageRestore(change.pageId), UndoPrecondition.PageDeletedIs(change.pageId, deleted = true))
    is Change.PageRestore -> UndoChange(Change.PageDelete(change.pageId), UndoPrecondition.PageDeletedIs(change.pageId, deleted = false))
    is Change.BlockDelete -> UndoChange(Change.BlockRestore(change.blockId), UndoPrecondition.BlockDeletedIs(change.blockId, deleted = true))
    is Change.BlockRestore -> UndoChange(Change.BlockDelete(change.blockId), UndoPrecondition.BlockDeletedIs(change.blockId, deleted = false))
    is Change.TypeDelete -> UndoChange(Change.TypeRestore(change.typeId), UndoPrecondition.TypeDeletedIs(change.typeId, deleted = true))
    is Change.TypeRestore -> UndoChange(Change.TypeDelete(change.typeId), UndoPrecondition.TypeDeletedIs(change.typeId, deleted = false))
    is Change.ValueDelete -> UndoChange(
        Change.ValueRestore(change.pageId, change.path),
        UndoPrecondition.ValueDeletedIs(change.pageId, change.path, deleted = true),
    )
    is Change.ValueRestore -> UndoChange(
        Change.ValueDelete(change.pageId, change.path),
        UndoPrecondition.ValueDeletedIs(change.pageId, change.path, deleted = false),
    )
    is Change.PropertyDelete -> UndoChange(
        Change.PropertyRestore(change.propertyId),
        UndoPrecondition.PropertyDeletedIs(change.propertyId, deleted = true),
    )
    is Change.PropertyRestore -> UndoChange(
        Change.PropertyDelete(change.propertyId),
        UndoPrecondition.PropertyDeletedIs(change.propertyId, deleted = false),
    )
    is Change.SavedViewDelete -> UndoChange(
        Change.SavedViewRestore(change.savedViewId),
        UndoPrecondition.SavedViewDeletedIs(change.savedViewId, deleted = true),
    )
    is Change.SavedViewRestore -> UndoChange(
        Change.SavedViewDelete(change.savedViewId),
        UndoPrecondition.SavedViewDeletedIs(change.savedViewId, deleted = false),
    )
    else -> null
}

private enum class PreviewOutcome { Applied, NoEffect, Rejected }

private fun notApplicableConflict(change: Change): ConflictedEntity {
    val (entityKind, entityId) = change.primaryEntity()
    return ConflictedEntity(entityKind, entityId, ConflictAspect.NotApplicable)
}

/** The row a change is mainly about, for conflict reports. Bulk changes report their property (or their mark). */
fun Change.primaryEntity(): Pair<EntityKind, String> = when (this) {
    is Change.PageCreate -> EntityKind.Page to pageId.value
    is Change.PageRename -> EntityKind.Page to pageId.value
    is Change.PageTitleDelta -> EntityKind.Page to pageId.value
    is Change.PageMove -> EntityKind.Page to pageId.value
    is Change.PageDelete -> EntityKind.Page to pageId.value
    is Change.PageRestore -> EntityKind.Page to pageId.value
    is Change.PagePurge -> EntityKind.Page to pageId.value
    is Change.BlockCreate -> EntityKind.Block to blockId.value
    is Change.BlockEditText -> EntityKind.Block to blockId.value
    is Change.BlockTextDelta -> EntityKind.Block to blockId.value
    is Change.BlockReseed -> EntityKind.Block to blockId.value
    is Change.BlockSplit -> EntityKind.Block to blockId.value
    is Change.BlockMerge -> EntityKind.Block to blockId.value
    is Change.BlockMove -> EntityKind.Block to blockId.value
    is Change.BlockDelete -> EntityKind.Block to blockId.value
    is Change.BlockRestore -> EntityKind.Block to blockId.value
    is Change.PageCopyBlocks -> EntityKind.Page to toPageId.value
    is Change.DatabaseSet -> EntityKind.Block to blockId.value
    is Change.CanvasSet -> EntityKind.Block to blockId.value
    is Change.SavedViewCreate -> EntityKind.SavedView to savedViewId.value
    is Change.SavedViewSet -> EntityKind.SavedView to savedViewId.value
    is Change.SavedViewDelete -> EntityKind.SavedView to savedViewId.value
    is Change.SavedViewRestore -> EntityKind.SavedView to savedViewId.value
    is Change.CommentCreate -> EntityKind.CommentThread to threadId.value
    is Change.CommentReply -> EntityKind.Comment to commentId.value
    is Change.CommentEdit -> EntityKind.Comment to commentId.value
    is Change.CommentDelete -> EntityKind.Comment to commentId.value
    is Change.CommentRestore -> EntityKind.Comment to commentId.value
    is Change.CommentDeleteThread -> EntityKind.CommentThread to threadId.value
    is Change.CommentResolve -> EntityKind.CommentThread to threadId.value
    is Change.CommentReact -> EntityKind.Comment to commentId.value
    is Change.CommentReanchor -> EntityKind.CommentThread to threadId.value
    is Change.PageSaveIteration -> EntityKind.PageIteration to iterationId.value
    is Change.IterationEdit -> EntityKind.PageIteration to iterationId.value
    is Change.IterationDelete -> EntityKind.PageIteration to iterationId.value
    is Change.IterationKeep -> EntityKind.PageIteration to iterationId.value
    is Change.IterationSetPublished -> EntityKind.PageIteration to iterationId.value
    is Change.RewriteFormula -> when (val formulaTarget = target) {
        is io.hiki.core.databases.BlockFormulaTarget -> EntityKind.Block to formulaTarget.blockId.value
        is io.hiki.core.databases.FormulaTarget.Computed -> EntityKind.Property to formulaTarget.propertyId.value
        is io.hiki.core.databases.SavedViewFormulaTarget -> EntityKind.SavedView to formulaTarget.savedViewId.value
    }
    is Change.RenameSharedField -> when (val fieldTarget = target) {
        is io.hiki.core.databases.SharedFieldTarget.Block -> EntityKind.Block to fieldTarget.blockId.value
        is io.hiki.core.databases.SharedFieldTarget.SavedView -> EntityKind.SavedView to fieldTarget.savedViewId.value
    }
    is Change.TypeCreateDescription -> EntityKind.Page to pageId.value
    is Change.TypeCreate -> EntityKind.Type to typeId.value
    is Change.TypeRename -> EntityKind.Type to typeId.value
    is Change.TypeDelete -> EntityKind.Type to typeId.value
    is Change.TypeRestore -> EntityKind.Type to typeId.value
    is Change.TypeReleaseValues -> EntityKind.Type to typeId.value
    is Change.TypeSetIcon -> EntityKind.Type to typeId.value
    is Change.PageMoveType -> EntityKind.Membership to TypeMembership.entityIdOf(pageId, typeId)
    is Change.ValueDeclare -> EntityKind.Value to PropertyValueRow.entityIdOf(pageId, path)
    is Change.PropertyCreate -> EntityKind.Property to propertyId.value
    is Change.PropertyCreateChild -> EntityKind.Property to propertyId.value
    is Change.PropertySetPreviewName -> EntityKind.Property to propertyId.value
    is Change.PropertyRename -> EntityKind.Property to propertyId.value
    is Change.PropertyRenameWithValues -> EntityKind.Property to propertyId.value
    is Change.PropertySetValueType -> EntityKind.Property to propertyId.value
    is Change.PropertySetMayBeEmpty -> EntityKind.Property to propertyId.value
    is Change.PropertyMoveChoice -> EntityKind.Property to propertyId.value
    is Change.PropertySetChoiceColor -> EntityKind.Property to propertyId.value
    is Change.PropertySetChoiceIcon -> EntityKind.Property to propertyId.value
    is Change.PropertyRenameChoice -> EntityKind.Property to propertyId.value
    is Change.PropertySetShareable -> EntityKind.Property to propertyId.value
    is Change.PropertySetDefault -> EntityKind.Property to propertyId.value
    is Change.PropertyMove -> EntityKind.Property to propertyId.value
    is Change.PropertyDelete -> EntityKind.Property to propertyId.value
    is Change.PropertyRestore -> EntityKind.Property to propertyId.value
    is Change.PropertyFillMissing -> EntityKind.Property to propertyId.value
    is Change.PropertyDeleteValues -> EntityKind.Property to propertyId.value
    is Change.PropertyConvertValues -> EntityKind.Property to propertyId.value
    is Change.PropertyNestValues -> EntityKind.Property to propertyId.value
    is Change.PropertySetNestedInto -> EntityKind.Property to propertyId.value
    is Change.PropertySetFormula -> EntityKind.Property to propertyId.value
    is Change.PropertyReleaseValues -> EntityKind.Property to propertyId.value
    is Change.PropertyRelocateValues -> EntityKind.Property to propertyId.value
    is Change.PropertyAdoptValues -> EntityKind.Property to propertyId.value
    is Change.PropertySetPreview -> EntityKind.Property to propertyId.value
    is Change.PageSetPreview -> EntityKind.Preview to PagePreviewOverride.entityIdOf(pageId, path)
    is Change.ValueRevertBulk -> EntityKind.Value to mark
    is Change.PageAddType -> EntityKind.Membership to TypeMembership.entityIdOf(pageId, typeId)
    is Change.PageRemoveType -> EntityKind.Membership to TypeMembership.entityIdOf(pageId, typeId)
    is Change.ValueSet -> EntityKind.Value to PropertyValueRow.entityIdOf(pageId, path)
    is Change.ValueMove -> EntityKind.Value to PropertyValueRow.entityIdOf(pageId, path)
    is Change.ValueDelete -> EntityKind.Value to PropertyValueRow.entityIdOf(pageId, path)
    is Change.ValueRestore -> EntityKind.Value to PropertyValueRow.entityIdOf(pageId, path)
    is Change.ValueRekey -> EntityKind.Value to PropertyValueRow.entityIdOf(pageId, fromPath)
    // Inverses are only ever computed for known kinds.
    is Change.Unknown -> throw IllegalArgumentException("an undo never contains an unknown change kind")
}

/** The base view plus the changes an undo plan has accepted so far. */
private class UndoPreview(base: TreeReader) : LayeredTreeReader(base) {
    /** What the text undo changes accepted so far typed again ([TextUndo.resolve]): later ones name those characters. */
    private val replacements = ArrayList<TextReplacement>()

    /** Applies [change] if apply accepts it; [PreviewOutcome.NoEffect] if it would write nothing. */
    suspend fun tryApply(change: Change): PreviewOutcome {
        val typedAgain = ArrayList(replacements)
        val operation = Operation(
            operationId = previewOperationId,
            deviceId = previewDeviceId,
            deviceSequence = 1,
            createdAt = Instant.fromEpochMilliseconds(0),
            // A text undo template is resolved for the dry run only; the writer resolves it again with the device's ids.
            changes = TextUndo.resolve(listOf(change), this, previewDeviceId, replacements = typedAgain),
        )
        val result = applyOperation(this, operation, ApplyContext.Local)
        if (result !is ApplyResult.Applied) return PreviewOutcome.Rejected
        if (result.rowWrites.isEmpty()) return PreviewOutcome.NoEffect
        for (rowWrite in result.rowWrites) put(rowWrite.after)
        replacements.clear()
        replacements += typedAgain
        return PreviewOutcome.Applied
    }

    private companion object {
        /** Placeholder envelope ids for dry runs; never stored or sent. */
        val previewOperationId = OperationId("00000000-0000-7000-8000-000000000000")
        val previewDeviceId = DeviceId("00000000-0000-7000-8000-000000000000")
    }
}
