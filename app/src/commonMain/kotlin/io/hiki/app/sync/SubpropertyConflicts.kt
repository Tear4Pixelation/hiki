package io.hiki.app.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.hiki.app.types.DialogActions
import io.hiki.app.types.GroupValuesChoice
import io.hiki.app.types.GroupValuesChoiceState
import io.hiki.app.types.GroupValuesContent
import io.hiki.app.types.GroupValuesOption
import io.hiki.app.types.GroupValuesRow
import io.hiki.app.types.TypeTexts
import io.hiki.app.types.groupValuesIntro
import io.hiki.app.types.toGroupValues
import io.hiki.app.types.valueText
import io.hiki.app.types.valueTypeName
import io.hiki.core.model.OperationId
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.properties.RejectionCause
import io.hiki.core.properties.ToGroupValues
import io.hiki.core.properties.classifyRejection
import io.hiki.core.properties.planRegroup
import io.hiki.core.properties.planRetype
import io.hiki.storage.RejectedOperation
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.SubmitResult

/*
 * The sync conflict "subproperty added under a property that another device changed away from Group" (VISION §3
 * "Groups are containers", 2026-11-15; ui-sync.md): a dialog instead of the "couldn't be saved" snackbar.
 */

/**
 * A refused subproperty add: “num” ([subpropertyName]) under “ka” ([propertyName]), now [newTypeLabel] (e.g. Text).
 * [cause] is the backend's classification (`classifyRejection`), which the answers plan from.
 */
data class SubpropertyConflict(
    val cause: RejectionCause.RejectedSubproperty,
    val newTypeLabel: String,
) {
    /** The refused operation (kept among the unsaved changes until resolved). */
    val operationId: OperationId get() = cause.operation.operationId
    val propertyName: String get() = cause.parentName
    val subpropertyName: String get() = cause.childCreate.name

    /**
     * Another device made “ka” a Group again meanwhile: adding “num” again is enough, without the values' step
     * (proposed — for user review: "“ka” was changed on another device and is a Group again.", **Add “num” again**).
     */
    val parentIsGroupAgain: Boolean get() = cause.parentIsGroupAgain
}

/**
 * "Make “ka” a Group again": the values pages got meanwhile, the proposed subproperty name and the plannable choices.
 * [takenNames] (lowercase): the group's subproperties' names, which the new subproperty can't take (nor the refused one's).
 */
data class RegroupPreview(
    val rows: List<GroupValuesRow>,
    val defaultSubpropertyName: String,
    val options: Set<GroupValuesOption>,
    val takenNames: Set<String> = emptySet(),
)

/** The backend of this conflict: recognising it among the rejections, and its two answers. */
interface SubpropertyConflictBackend {
    /** The conflict [rejected] is, or null for any other rejection (those keep the snackbar). */
    suspend fun classify(rejected: RejectedOperation): SubpropertyConflict?

    /** "Discard": the refused subproperty is given up. */
    suspend fun discard(conflict: SubpropertyConflict)

    /** The dry run of "Make “ka” a Group again". */
    suspend fun previewRegroup(conflict: SubpropertyConflict): RegroupPreview

    /** Makes it a Group again with the subproperty, handling the values with [choice]; false if refused. */
    suspend fun regroup(conflict: SubpropertyConflict, choice: GroupValuesChoice): Boolean
}

/**
 * [SubpropertyConflictBackend] over the local store: `classifyRejection` recognises the conflict, Discard is
 * `SyncStorage.discardRejected`, and "Make … a Group again" is `planRegroup` (its dry run `planRetype(…, Group).toGroup`),
 * submitted through [submit] (the workspace's undo history) and then discarded from the rejections. [onDiscarded] runs
 * after a rejection left (the sync status recounts the unsaved changes).
 */
class StoreSubpropertyConflicts(
    private val store: SqliteHikiStore,
    private val titleOf: (PageId) -> String?,
    private val submit: suspend (List<Change>) -> SubmitResult,
    private val onDiscarded: () -> Unit = {},
) : SubpropertyConflictBackend {
    override suspend fun classify(rejected: RejectedOperation): SubpropertyConflict? {
        val registry = store.loadTypeRegistry()
        val cause = classifyRejection(rejected.operation, rejected.reason, rejected.detail, registry) as? RejectionCause.RejectedSubproperty
            ?: return null
        return SubpropertyConflict(cause, valueTypeName(cause.parentValueType, registry))
    }

    override suspend fun discard(conflict: SubpropertyConflict) {
        if (store.syncStorage.discardRejected(conflict.operationId)) onDiscarded()
    }

    override suspend fun previewRegroup(conflict: SubpropertyConflict): RegroupPreview {
        val view = store.stateView
        val parent = view.property(conflict.cause.parentId)
        if (parent == null || parent.isGroup) return RegroupPreview(emptyList(), "", GroupValuesOption.entries.toSet())
        val toGroup = try {
            planRetype(view, parent.id, ValueType.Group).toGroup
        } catch (refused: IllegalArgumentException) {
            null
        }
        // Explicit empties are asked about too, as when converting in the type editor.
        val rows = toGroup?.values.orEmpty()
            .map { value ->
                val isEmpty = value.oldValue == PropertyValue.Empty
                val shown = if (isEmpty) TypeTexts.EMPTY_VALUE else valueText(value.oldValue, parent.valueType)
                GroupValuesRow(titleOf(value.pageId) ?: UNTITLED_PAGE, shown, value.canMove, value.shared, isEmpty)
            }
            .sortedBy { it.pageTitle.lowercase() }
        val registry = store.loadTypeRegistry()
        // The refused subproperty comes back too: the moved values' subproperty must not take its name.
        val children = registry.liveChildren(parent.id).mapTo(HashSet()) { it.name.lowercase() }
        val taken = children + conflict.subpropertyName.lowercase()
        val canMove = try {
            planRetype(view, parent.id, ValueType.Group, ToGroupValues.MoveIntoSubproperty(PropertyId.generate(), PROBE_NAME))
            true
        } catch (refused: IllegalArgumentException) {
            false
        }
        return RegroupPreview(
            rows = rows,
            defaultSubpropertyName = TypeTexts.movedValuesName(parent.name, valueTypeName(parent.valueType, registry), taken),
            options = if (canMove) GroupValuesOption.entries.toSet() else setOf(GroupValuesOption.KeepAside, GroupValuesOption.Delete),
            takenNames = children,
        )
    }

    override suspend fun regroup(conflict: SubpropertyConflict, choice: GroupValuesChoice): Boolean {
        if (choice is GroupValuesChoice.MoveIntoSubproperty && choice.name.trim().equals(conflict.subpropertyName, ignoreCase = true)) return false
        val changes = try {
            planRegroup(store.stateView, conflict.cause, choice.toGroupValues())
        } catch (refused: IllegalArgumentException) {
            return false
        }
        if (submit(changes) !is SubmitResult.Committed) return false
        discard(conflict)
        return true
    }

    private companion object {
        const val UNTITLED_PAGE = "Untitled"

        /** The subproperty name of the dry run deciding whether moving is possible at all (never written). */
        const val PROBE_NAME = "probe"
    }
}

object SubpropertyConflictTestTags {
    const val DIALOG = "sync-subproperty-conflict"
    const val DISCARD = "sync-subproperty-conflict-discard"
    const val REGROUP = "sync-subproperty-conflict-regroup"
    const val VALUES_DIALOG = "sync-subproperty-conflict-values"
    const val VALUES_CONFIRM = "sync-subproperty-conflict-values-confirm"
}

/** Where the conflict dialog is: explaining, or (after "Make … a Group again") choosing what happens to the values. */
@Stable
class SubpropertyConflictDialogState(val conflict: SubpropertyConflict) {
    /** Non-null once "Make … a Group again" found values pages got meanwhile. */
    var regroup: RegroupPreview? by mutableStateOf(null)
        internal set

    /** The values' choice while [regroup] is shown. */
    var choice: GroupValuesChoiceState? by mutableStateOf(null)
        internal set

    /** Waiting for the backend (buttons do nothing meanwhile). */
    var busy: Boolean by mutableStateOf(false)
        internal set
}

/**
 * The dialog: `Couldn’t add “num” to “ka”`, "“ka” was changed to Text on another device.", **Discard** (text) and
 * **Make “ka” a Group again** (tonal). The latter, when pages got values for “ka” meanwhile, continues into the same
 * three-way choice as converting to Group in the type editor (`Make “ka” a Group again?`: Cancel, **Make it a Group**).
 * [onDone] closes it.
 */
@Composable
fun SubpropertyConflictDialog(
    state: SubpropertyConflictDialogState,
    onDiscard: () -> Unit,
    onMakeGroupAgain: () -> Unit,
    onConfirmValues: (GroupValuesChoice) -> Unit,
    onDismiss: () -> Unit,
) {
    val conflict = state.conflict
    val preview = state.regroup
    val choice = state.choice
    if (preview == null || choice == null) {
        AlertDialog(
            onDismissRequest = onDismiss,
            modifier = Modifier.testTag(SubpropertyConflictTestTags.DIALOG),
            title = { Text("Couldn’t add “${conflict.subpropertyName}” to “${conflict.propertyName}”") },
            text = {
                // Proposed (for user review): a Group again by now, so adding it again is all that's left.
                if (conflict.parentIsGroupAgain) {
                    Text("“${conflict.propertyName}” was changed on another device and is a Group again.")
                } else {
                    Text("“${conflict.propertyName}” was changed to ${conflict.newTypeLabel} on another device.")
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { if (!state.busy) onDiscard() }, modifier = Modifier.testTag(SubpropertyConflictTestTags.DISCARD)) { Text("Discard") }
                    FilledTonalButton(onClick = { if (!state.busy) onMakeGroupAgain() }, modifier = Modifier.testTag(SubpropertyConflictTestTags.REGROUP)) {
                        Text(if (conflict.parentIsGroupAgain) "Add “${conflict.subpropertyName}” again" else "Make “${conflict.propertyName}” a Group again")
                    }
                }
            },
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag(SubpropertyConflictTestTags.VALUES_DIALOG),
        title = { Text("Make “${conflict.propertyName}” a Group again?") },
        text = {
            Column {
                Text("“${conflict.subpropertyName}” is added to it.")
                Spacer(Modifier.height(12.dp))
                GroupValuesContent(choice, groupValuesIntro(conflict.propertyName, preview.rows.size, meanwhile = true), preview.rows)
            }
        },
        confirmButton = {
            DialogActions(
                onDismiss,
                "Make it a Group" to { if (!state.busy) choice.choice?.let(onConfirmValues) },
                confirmEnabled = choice.choice != null,
                confirmTag = SubpropertyConflictTestTags.VALUES_CONFIRM,
            )
        },
    )
}

/** The dialog's actions against [backend]; each returns once the dialog can close (true) or stays (false). */
class SubpropertyConflictActions(private val backend: SubpropertyConflictBackend) {
    suspend fun discard(state: SubpropertyConflictDialogState): Boolean {
        state.busy = true
        backend.discard(state.conflict)
        state.busy = false
        return true
    }

    /** "Make … a Group again": without values meanwhile it applies at once; otherwise the values' choice opens. */
    suspend fun makeGroupAgain(state: SubpropertyConflictDialogState): Boolean {
        state.busy = true
        val preview = backend.previewRegroup(state.conflict)
        if (preview.rows.isEmpty()) {
            val done = backend.regroup(state.conflict, GroupValuesChoice.KeepAside)
            state.busy = false
            return done
        }
        state.choice = GroupValuesChoiceState(preview.defaultSubpropertyName, preview.options, preview.takenNames, state.conflict.subpropertyName)
        state.regroup = preview
        state.busy = false
        return false
    }

    suspend fun confirmValues(state: SubpropertyConflictDialogState, choice: GroupValuesChoice): Boolean {
        state.busy = true
        val done = backend.regroup(state.conflict, choice)
        state.busy = false
        return done
    }
}
