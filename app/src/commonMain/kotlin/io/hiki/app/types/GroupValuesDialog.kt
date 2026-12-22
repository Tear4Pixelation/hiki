package io.hiki.app.types

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import io.hiki.app.icons.PropertySymbols
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValueType

/*
 * What happens to a property's values when it becomes a Group (VISION §3 "Groups are containers", 2026-11-15): the
 * type editor's `Change “ka” to Group?` and the sync conflict's "Make “ka” a Group again" share this content.
 */

/**
 * One value a conversion to Group has to place: the page and its old value (`GroupConversionValue`). [canMove] false:
 * moving leaves it where it is (the slot or the subproperty holds a value already), kept aside. [shared]: another
 * type's property reads it too, so deleting leaves it to that property. [isEmpty]: an explicit empty, shown as "Empty"
 * and handled like any other value.
 */
data class GroupValuesRow(
    val pageTitle: String,
    val oldValue: String,
    val canMove: Boolean = true,
    val shared: Boolean = false,
    val isEmpty: Boolean = false,
)

/**
 * The choice being made: [selected] among the [options] the backend can plan (preselected: moving the values into a
 * subproperty, the recommended one; else the first available) and the new subproperty's [name]. [takenNames] (lowercase)
 * are the group's subproperties' names; [refusedName] is the sync conflict's refused subproperty, which comes back too.
 */
@Stable
class GroupValuesChoiceState(
    defaultName: String,
    val options: Set<GroupValuesOption>,
    val takenNames: Set<String> = emptySet(),
    val refusedName: String? = null,
) {
    var selected: GroupValuesOption by mutableStateOf(GroupValuesOption.entries.firstOrNull { it in options } ?: GroupValuesOption.MoveIntoSubproperty)

    var name: String by mutableStateOf(defaultName)

    /** Why the name can't be used while moving is selected (shown under the name field); null if it can. */
    val nameError: String?
        get() = if (selected == GroupValuesOption.MoveIntoSubproperty) TypeTexts.subpropertyNameError(name, takenNames, refusedName) else null

    /**
     * The choice to confirm; null while it can't be (the confirm button is disabled): moving with a name that can't be
     * used ([nameError]), or an option the backend can't plan.
     */
    val choice: GroupValuesChoice?
        get() {
            if (selected !in options) return null
            return when (selected) {
                GroupValuesOption.MoveIntoSubproperty -> if (nameError != null) null else GroupValuesChoice.MoveIntoSubproperty(name.trim())
                GroupValuesOption.KeepAside -> GroupValuesChoice.KeepAside
                GroupValuesOption.Delete -> GroupValuesChoice.Delete
            }
        }
}

/**
 * The choice and the dry run: [intro], three options as the dialogs' segmented radio list (the first with the new
 * subproperty's name field), then each page and its value with what happens to it under the selected option: `✓ in
 * “ka text”` (`primary`), `⚠ kept aside` (`error`) or `deleted` (`onSurfaceVariant`).
 */
@Composable
internal fun GroupValuesContent(state: GroupValuesChoiceState, intro: String, rows: List<GroupValuesRow>, note: String? = null) {
    val colorScheme = MaterialTheme.colorScheme
    val options = state.options
    Column(Modifier.verticalScroll(rememberScrollState())) {
        note?.let {
            Text(it, modifier = Modifier.testTag(TypesTestTags.RETYPE_SUBPROPERTIES))
            Spacer(Modifier.height(TypeMetrics.DialogListTop))
        }
        Text(intro)
        Spacer(Modifier.height(TypeMetrics.DialogListTop))
        val order = GroupValuesOption.entries
        SegmentedRadios(
            options = order.map { option ->
                val enabled = option in options
                when (option) {
                    GroupValuesOption.MoveIntoSubproperty -> RadioOption(
                        "Move them into a subproperty",
                        "Recommended. Each page’s group gets its value in the new subproperty.",
                        enabled = enabled,
                        extra = {
                            val error = state.nameError
                            Column {
                                ValueField(
                                    valueType = ValueType.Text,
                                    value = PropertyValue.Text(state.name),
                                    onValue = { typed ->
                                        state.name = (typed as? PropertyValue.Text)?.text.orEmpty()
                                        if (enabled) state.selected = GroupValuesOption.MoveIntoSubproperty
                                    },
                                    onInvalid = {},
                                    placeholder = "Subproperty name",
                                    commitOnEveryChange = true,
                                    isError = error != null,
                                    modifier = Modifier.testTag(TypesTestTags.GROUP_VALUES_NAME),
                                )
                                // M3 supporting text in `error` below the field.
                                if (error != null) {
                                    Text(
                                        error,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colorScheme.error,
                                        modifier = Modifier
                                            .padding(start = TypeMetrics.FieldPadding, top = TypeMetrics.SupportingTextTop)
                                            .testTag(TypesTestTags.GROUP_VALUES_NAME_ERROR),
                                    )
                                }
                            }
                        },
                    )
                    GroupValuesOption.KeepAside -> RadioOption(
                        "Keep them aside",
                        "The values stay unconverted beside the group; those pages become incomplete.",
                        enabled = enabled,
                    )
                    GroupValuesOption.Delete -> RadioOption("Delete them", null, enabled = enabled)
                }
            },
            selected = order.indexOf(state.selected),
            onSelect = { index -> state.selected = order[index] },
            optionTag = { index -> TypesTestTags.groupValuesOption(order[index]) },
        )
        if (rows.isNotEmpty()) {
            Spacer(Modifier.height(TypeMetrics.DialogListTop))
            val name = state.name.trim()
            DryRunList(
                rows.map { row ->
                    // A value moving can't take stays aside; a shared one is left to the other property (proposed wording).
                    // An explicit empty follows the option like any other value.
                    when {
                        state.selected == GroupValuesOption.KeepAside || (state.selected == GroupValuesOption.MoveIntoSubproperty && !row.canMove) ->
                            DryRunEntry(row.pageTitle, row.oldValue, "kept aside", PropertySymbols.Warning, colorScheme.error, row.isEmpty)
                        state.selected == GroupValuesOption.MoveIntoSubproperty ->
                            DryRunEntry(row.pageTitle, row.oldValue, if (state.nameError != null) "moved" else "in “$name”", PropertySymbols.Check, colorScheme.primary, row.isEmpty)
                        row.shared -> DryRunEntry(row.pageTitle, row.oldValue, "kept (shared)", PropertySymbols.Check, colorScheme.onSurfaceVariant, row.isEmpty)
                        else -> DryRunEntry(row.pageTitle, row.oldValue, "deleted", PropertySymbols.Delete, colorScheme.onSurfaceVariant, row.isEmpty)
                    }
                },
                modifier = Modifier.testTag(TypesTestTags.GROUP_VALUES_ROWS),
            )
        }
    }
}

/** "3 pages have a value for “ka”. A group holds subproperties, not a value: what should happen to them?" */
fun groupValuesIntro(propertyName: String, valueCount: Int, meanwhile: Boolean = false): String {
    val pages = TypeTexts.count(valueCount, "page has", "pages have")
    val got = if (meanwhile) "${TypeTexts.count(valueCount, "page", "pages")} got a value for “$propertyName” meanwhile." else "$pages a value for “$propertyName”."
    return "$got A group holds subproperties, not a value: what should happen to ${if (valueCount == 1) "it" else "them"}?"
}

/**
 * `Change “ka” to Group?` (VISION §3): the property's values can't become a group, so the user chooses: move them into
 * a new subproperty (recommended, preselected, its name proposed), keep them aside (incomplete pages) or delete them.
 * Cancel, **Change type** (tonal).
 */
@Composable
internal fun ConvertToGroupDialog(dialog: TypeDialog.ConvertToGroup, onConfirm: (GroupValuesChoice) -> Unit, onDismiss: () -> Unit) {
    val state = remember(dialog) { GroupValuesChoiceState(dialog.defaultSubpropertyName, dialog.options, dialog.takenSubpropertyNames) }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag(TypesTestTags.CONVERT_GROUP_DIALOG),
        title = { Text("Change “${dialog.property.name}” to Group?") },
        text = { GroupValuesContent(state, groupValuesIntro(dialog.property.name, dialog.rows.size), dialog.rows, dialog.subpropertiesNote) },
        confirmButton = {
            DialogActions(
                onDismiss,
                "Change type" to { state.choice?.let(onConfirm) },
                confirmEnabled = state.choice != null,
                confirmTag = TypesTestTags.GROUP_VALUES_CONFIRM,
            )
        },
    )
}
