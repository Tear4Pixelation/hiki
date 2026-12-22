package io.hiki.core.properties

import io.hiki.core.model.PropertyId
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.Operation
import io.hiki.core.operations.OperationLimits
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.TreeReader

/**
 * Why the server rejected an operation, when the app can offer more than "couldn't be saved" (docs/properties.md §4.3,
 * VISION.md §3 "Sync conflict: subproperty added to a property that another device changed away from Group").
 */
sealed interface RejectionCause {
    /**
     * A subproperty was added ([childCreate]) to [parentId] while another device changed it away from Group: the server
     * rejected the creation (`malformed`), with the rest of its operation ([operation]). [parentValueType] is what the
     * parent declares now (Group again if someone converted it back meanwhile: then resubmitting is enough).
     * The dialog: "Couldn't add “num” to “ka”: “ka” was changed to Text on another device", with **Discard** (clear the
     * rejected operation) or **Make “ka” a Group again** ([planRegroup]).
     */
    data class RejectedSubproperty(
        val parentId: PropertyId,
        val parentName: String,
        val parentValueType: ValueType,
        val childCreate: Change.PropertyCreateChild,
        val operation: Operation,
    ) : RejectionCause {
        /** The parent is a Group again: [planRegroup] only resubmits the operation. */
        val parentIsGroupAgain: Boolean get() = parentValueType == ValueType.Group
    }
}

/** The rejection detail of a `property.createChild` whose parent does not declare `group` (apply's wording, stable). */
const val PARENT_NOT_GROUP_DETAIL: String = "the parent property is not a group"

/**
 * Classifies a rejected [operation] (pure, over the current [registry]), from what the client stores today
 * (`rejected_operations`: the operation, its [reason] and [detail]); no new wire field. A `malformed` rejection with
 * [PARENT_NOT_GROUP_DETAIL] is a [RejectionCause.RejectedSubproperty] for the operation's `property.createChild` whose
 * parent (not created or retyped in the same operation) does not declare `group` now; if every such parent is a Group
 * again by now, the first one ([RejectionCause.RejectedSubproperty.parentIsGroupAgain]). Null for every other
 * rejection (the generic "couldn't be saved"), and if the parent no longer exists.
 */
fun classifyRejection(operation: Operation, reason: RejectionReason?, detail: String, registry: TypeRegistry): RejectionCause? {
    if (reason != RejectionReason.Malformed || detail != PARENT_NOT_GROUP_DETAIL) return null
    val madeHere = operation.changes.mapNotNullTo(HashSet()) { change ->
        when (change) {
            is Change.PropertyCreate -> change.propertyId
            is Change.PropertyCreateChild -> change.propertyId
            is Change.PropertySetValueType -> change.propertyId
            else -> null
        }
    }
    val candidates = operation.changes.filterIsInstance<Change.PropertyCreateChild>()
        .filter { it.parentId !in madeHere && registry.property(it.parentId) != null }
    val create = candidates.firstOrNull { registry.property(it.parentId)!!.valueType != ValueType.Group }
        ?: candidates.firstOrNull()
        ?: return null
    val parent = registry.property(create.parentId)!!
    return RejectionCause.RejectedSubproperty(parent.id, parent.name, parent.valueType, create, operation)
}

/**
 * **Make “ka” a Group again** (the dialog's second answer): one operation that converts the parent back to Group with
 * the user's choice for the values its pages got meanwhile ([values], as in the retype dialog: [planRetype]'s
 * [RetypePlan.toGroup] is the dry run), then submits the rejected operation's changes again, unchanged. Its ids were
 * never applied anywhere (the server rejected them and this device unwound them), so they are reused and the
 * subproperty keeps its id. Throws if the parent no longer exists, the retype would close an embedding cycle, or the
 * result exceeds the operation limit.
 *
 * Discard is not a planner: clear the rejected operation (`SyncStorage.discardRejected(operationId)`), as after a
 * successful submit of this plan.
 */
suspend fun planRegroup(
    reader: TreeReader,
    rejected: RejectionCause.RejectedSubproperty,
    values: ToGroupValues = ToGroupValues.KeepAside,
): List<Change> {
    val parent = reader.property(rejected.parentId) ?: throw IllegalArgumentException("unknown property ${rejected.parentId}")
    val retype = if (parent.valueType == ValueType.Group) {
        emptyList()
    } else {
        val plan = planRetype(reader, parent.id, ValueType.Group, values)
        require(!plan.closesCycle) { "“${parent.name}” cannot become a Group" }
        plan.changes
    }
    val changes = retype + rejected.operation.changes
    require(changes.size <= OperationLimits.MAX_CHANGES_PER_OPERATION) { "too many changes for one operation" }
    return changes
}
