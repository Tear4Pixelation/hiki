package io.hiki.core.operations

import io.hiki.core.model.PropertyValue

/** Applies [operation] and writes the result; fails the test if it is rejected. */
suspend fun InMemoryStateView.applyOrFail(
    operation: Operation,
    context: ApplyContext = ApplyContext.Local,
): ApplyResult.Applied {
    val result = applyOperation(this, operation, context)
    check(result is ApplyResult.Applied) { "expected Applied, got $result" }
    write(result.rowWrites)
    return result
}

/** Plans the inverse of [applied] and, if it is ready, applies it as one operation. Returns the plan. */
suspend fun InMemoryStateView.undo(
    applied: ApplyResult.Applied,
    fixtures: OperationFixtures,
    force: Boolean = false,
): UndoPlan {
    val plan = planUndo(applied.inverse, this, force)
    if (plan is UndoPlan.Ready && plan.changes.isNotEmpty()) applyOrFail(fixtures.operation(TextUndo.resolve(plan.changes, this, fixtures.deviceId)))
    return plan
}

/**
 * [state] as compared with [reference] by the "undo restores the state" checks: rows that did not exist in [reference]
 * and are now deleted count as absent (undoing a create leaves a tombstone), `deletedAt` and the text version fields
 * are ignored (docs/operations.md §9: apply∘inverse is the identity ignoring textVersion/textDeviceId).
 *
 * Property rows likewise (docs/properties.md): new rows that are deleted count as absent; a deleted value's content
 * and position are not compared (it is invisible), nor its version, device and bulk bookkeeping.
 */
fun logicalState(state: StateSnapshot, reference: StateSnapshot): StateSnapshot = StateSnapshot(
    pages = state.pages
        .filter { (pageId, page) -> pageId in reference.pages || !page.deleted }
        // A title CRDT state keeps tombstones and ids after an undo too (docs/rtc-r5.md §6): only the title counts.
        .mapValues { it.value.copy(deletedAt = null, titleVersion = 0, titleState = null) },
    blocks = state.blocks
        .filter { (blockId, block) -> blockId in reference.blocks || !block.deleted }
        // The text CRDT state keeps tombstones and ids after an undo (docs/rtc.md §2.2): only the text counts.
        .mapValues { it.value.copy(textVersion = 0, textDeviceId = null, textState = null) },
    types = state.types.filter { (typeId, type) -> typeId in reference.types || !type.deleted },
    properties = state.properties.filter { (propertyId, property) -> propertyId in reference.properties || !property.deleted },
    memberships = state.memberships.filter { (id, membership) -> id in reference.memberships || !membership.deleted },
    values = state.values
        .filter { (id, row) -> id in reference.values || !row.deleted }
        .mapValues { (_, row) ->
            // A legacy explicit empty at a Group property's slot reads as the group (docs/properties.md §1.9); an undo
            // writing it back stores the group itself, the same state.
            val legacyGroup = !row.deleted && row.value == PropertyValue.Empty &&
                row.propertyId?.let { state.properties[it]?.valueType } == io.hiki.core.model.ValueType.Group
            val visible = when {
                row.deleted -> row.copy(value = PropertyValue.Empty, position = null)
                legacyGroup -> row.copy(value = PropertyValue.Group)
                else -> row
            }
            visible.copy(version = 0, deviceId = null, bulkMark = null, bulkPrevious = null)
        },
    // Saved views (docs/databases.md D11): a created one that is deleted again counts as absent.
    savedViews = state.savedViews.filter { (id, savedView) -> id in reference.savedViews || !savedView.deleted },
)
