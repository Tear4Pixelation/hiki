package io.hiki.app.types

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.properties.focusRing
import io.hiki.app.properties.hoverLayer
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValueType
import io.hiki.core.properties.DependentPropertyChoice
import io.hiki.core.properties.OrphanedValues

/** The type screen's dialogs (spec): only shown when there is something to decide. */
@Composable
internal fun TypeDialogs(state: TypeScreenState) {
    when (val dialog = state.dialog) {
        is TypeDialog.AddProperty -> AddPropertyDialog(dialog, onConfirm = state::confirmAddDialog, onDismiss = state::dismissDialog)
        is TypeDialog.Retype -> RetypeDialog(dialog, onConfirm = state::confirmRetype, onDismiss = state::dismissDialog)
        is TypeDialog.ConvertToGroup -> ConvertToGroupDialog(dialog, onConfirm = state::confirmConvertToGroup, onDismiss = state::dismissDialog)
        is TypeDialog.RetypeToComputed -> RetypeToComputedDialog(dialog, onConfirm = state::confirmRetypeToComputed, onDismiss = state::dismissDialog)
        is TypeDialog.RemoveProperty -> RemovePropertyDialog(dialog, onConfirm = state::confirmRemove, onDismiss = state::dismissDialog)
        is TypeDialog.DeleteType -> DeleteTypeDialog(dialog, onConfirm = state::confirmDelete, onDismiss = state::dismissDialog)
        null -> Unit
    }
}

/** One option of a segmented radio list. */
internal class RadioOption(val title: String, val supporting: String?, val enabled: Boolean = true, val extra: (@Composable () -> Unit)? = null)

/**
 * A segmented radio list (`.radios`): `surfaceContainerHighest` items, 2 dp apart, 12 / 4 dp corners, a 20 dp radio,
 * the title (14 sp medium) and supporting text (12 sp); the whole item selects.
 */
@Composable
internal fun SegmentedRadios(
    options: List<RadioOption>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    optionTag: (Int) -> String? = { null },
) {
    val colorScheme = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(TypeMetrics.DialogListGap)) {
        options.forEachIndexed { index, option ->
            val shape = segmentShape(index, options.size, TypeMetrics.DialogOuterCorner, TypeMetrics.DialogInnerCorner)
            val interactionSource = remember { MutableInteractionSource() }
            val isSelected = index == selected
            Row(
                Modifier
                    .fillMaxWidth()
                    .alpha(if (option.enabled) 1f else TypeMetrics.DisabledAlpha)
                    .background(colorScheme.surfaceContainerHighest, shape)
                    .then(if (option.enabled) Modifier.hoverLayer(interactionSource, shape).focusRing(interactionSource, shape) else Modifier)
                    .clickable(interactionSource, indication = null, enabled = option.enabled, role = Role.RadioButton) { onSelect(index) }
                    .semantics { this.selected = isSelected }
                    .then(optionTag(index)?.let { Modifier.testTag(it) } ?: Modifier)
                    .padding(horizontal = TypeMetrics.RadioPaddingHorizontal, vertical = TypeMetrics.RadioPaddingVertical),
                horizontalArrangement = Arrangement.spacedBy(TypeMetrics.RadioGap),
            ) {
                RadioDot(isSelected)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TypeMetrics.RadioTextGap)) {
                    Text(option.title, style = MaterialTheme.typography.labelLarge, color = colorScheme.onSurface)
                    if (!option.supporting.isNullOrEmpty()) Text(option.supporting, style = MaterialTheme.typography.bodySmall, color = colorScheme.onSurfaceVariant)
                    option.extra?.let { extra ->
                        Box(Modifier.padding(top = TypeMetrics.RadioFieldTop)) { extra() }
                    }
                }
            }
        }
    }
}

/** 20 dp, a 2 dp ring (`onSurfaceVariant`; `primary` with a 10 dp dot when selected). */
@Composable
private fun RadioDot(selected: Boolean) {
    val colorScheme = MaterialTheme.colorScheme
    val color = if (selected) colorScheme.primary else colorScheme.onSurfaceVariant
    Box(Modifier.size(TypeMetrics.RadioSize).border(TypeMetrics.RadioBorder, color, CircleShape), contentAlignment = Alignment.Center) {
        if (selected) Box(Modifier.size(TypeMetrics.RadioDot).background(colorScheme.primary, CircleShape))
    }
}

/** Cancel (or [dismissLabel]), then the other actions; the last one tonal (the confirming action). */
@Composable
internal fun DialogActions(
    onDismiss: () -> Unit,
    vararg actions: Pair<String, () -> Unit>,
    dismissLabel: String = "Cancel",
    confirmEnabled: Boolean = true,
    confirmTag: String? = null,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = onDismiss) { Text(dismissLabel) }
        actions.forEachIndexed { index, (label, action) ->
            if (index == actions.lastIndex) {
                FilledTonalButton(
                    onClick = action,
                    enabled = confirmEnabled,
                    modifier = confirmTag?.let { Modifier.testTag(it) } ?: Modifier,
                ) { Text(label) }
            } else {
                TextButton(onClick = action) { Text(label) }
            }
        }
    }
}

/**
 * `Add “isbn” to Book?` (spec "Adding a property"): what the pages using the type get. "Set a value" (with a field;
 * only for kinds a field can hold), "Leave them incomplete" (selected), "Leave empty".
 */
@Composable
private fun AddPropertyDialog(dialog: TypeDialog.AddProperty, onConfirm: (FillChoice, PropertyValue?) -> Unit, onDismiss: () -> Unit) {
    val name = dialog.create.name
    val valueType = dialog.create.valueType
    val canSetValue = valueType !is ValueType.ListOf && valueType !is ValueType.TypeRef && valueType != ValueType.Group
    var selected by remember { mutableStateOf(FillChoice.LeaveIncomplete) }
    var value by remember { mutableStateOf<PropertyValue?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag(TypesTestTags.ADD_DIALOG),
        title = { Text("Add “$name” to ${dialog.typeName}?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("${TypeTexts.pagesUse(dialog.pageCount)} ${dialog.typeName}. What should they get for “$name”?")
                Spacer(Modifier.height(TypeMetrics.DialogListTop))
                SegmentedRadios(
                    options = listOf(
                        RadioOption(
                            "Set a value",
                            "Only pages missing it; separate from the default for new pages.",
                            enabled = canSetValue,
                            extra = if (canSetValue) {
                                {
                                    ValueField(
                                        valueType = valueType,
                                        value = value,
                                        onValue = { picked ->
                                            value = picked
                                            if (picked != null) selected = FillChoice.SetValue
                                        },
                                        onInvalid = {},
                                        placeholder = "Value for ${TypeTexts.count(dialog.pageCount, "page", "pages")}",
                                        commitOnEveryChange = true,
                                        modifier = Modifier.testTag(TypesTestTags.FILL_VALUE),
                                    )
                                }
                            } else {
                                null
                            },
                        ),
                        RadioOption("Leave them incomplete", "They show a warning and drop out of type views until filled."),
                        RadioOption("Leave empty", "Turns on “Can be empty” for “$name”.", enabled = valueType != ValueType.Group),
                    ),
                    selected = selected.ordinal,
                    onSelect = { selected = FillChoice.entries[it] },
                )
            }
        },
        confirmButton = {
            DialogActions(onDismiss, "Add" to {
                // "Set a value" without a value keeps the dialog open.
                if (selected != FillChoice.SetValue || value != null) onConfirm(selected, value)
            })
        },
    )
}

/**
 * `Change “edition” to Number?` with the dry run (spec "Retype"): how many convert, how many don't (`error`), and a
 * segmented list per value: the page, the old value in quotes, `✓ new` (`primary`) or `⚠ won’t convert` (`error`).
 */
@Composable
private fun RetypeDialog(dialog: TypeDialog.Retype, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag(TypesTestTags.RETYPE_DIALOG),
        title = { Text(dialog.headline) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                // A Group property's subproperties that stop (or start again) applying.
                dialog.subpropertiesNote?.let { note ->
                    Text(note, modifier = Modifier.testTag(TypesTestTags.RETYPE_SUBPROPERTIES))
                    if (dialog.rows.isNotEmpty()) Spacer(Modifier.height(TypeMetrics.DialogListTop))
                }
                if (dialog.rows.isNotEmpty()) {
                    Text(
                        buildAnnotatedString {
                            append(dialog.summary.lead)
                            dialog.summary.failingText?.let { failing ->
                                append(", ")
                                withStyle(SpanStyle(color = colorScheme.error, fontWeight = FontWeight.Bold)) { append(failing) }
                            }
                            append(dialog.summary.tail)
                        },
                    )
                    Spacer(Modifier.height(TypeMetrics.DialogListTop))
                }
                DryRunList(
                    dialog.rows.map { row ->
                        val converts = row.newValue != null
                        DryRunEntry(
                            pageTitle = row.pageTitle,
                            oldValue = row.oldValue,
                            outcome = row.newValue ?: "won’t convert",
                            icon = if (converts) PropertySymbols.Check else PropertySymbols.Warning,
                            color = if (converts) colorScheme.primary else colorScheme.error,
                        )
                    },
                )
            }
        },
        confirmButton = { DialogActions(onDismiss, "Change type" to onConfirm) },
    )
}

/** One line of a dry run: the page, its old value in quotes, and what happens to it ([icon] and [outcome] in [color]). */
internal class DryRunEntry(
    val pageTitle: String,
    val oldValue: String,
    val outcome: String,
    val icon: ImageVector,
    val color: Color,
    /** An explicitly empty old value: shown as "Empty" in `outline` (like the page's Empty placeholder), not quoted. */
    val oldValueEmpty: Boolean = false,
)

/** The dry run as a segmented list (`surfaceContainerHighest`, 2 dp apart, 12 / 4 dp corners), one item per value. */
@Composable
internal fun DryRunList(entries: List<DryRunEntry>, modifier: Modifier = Modifier) {
    val colorScheme = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(TypeMetrics.DialogListGap)) {
        entries.forEachIndexed { index, entry ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = TypeMetrics.SegRowMinHeight)
                    .background(colorScheme.surfaceContainerHighest, segmentShape(index, entries.size, TypeMetrics.DialogOuterCorner, TypeMetrics.DialogInnerCorner))
                    .padding(horizontal = TypeMetrics.SegRowPaddingHorizontal, vertical = TypeMetrics.SegRowPaddingVertical),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(TypeMetrics.SegRowGap),
            ) {
                Text(entry.pageTitle, color = colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (entry.oldValueEmpty) {
                    Text(
                        TypeTexts.EMPTY_VALUE,
                        style = LocalTextStyle.current.copy(fontStyle = FontStyle.Italic),
                        color = colorScheme.outline,
                        maxLines = 1,
                        modifier = Modifier.widthIn(min = TypeMetrics.SegOldMinWidth),
                    )
                } else {
                    Text("“${entry.oldValue}”", color = colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(min = TypeMetrics.SegOldMinWidth))
                }
                Row(
                    Modifier.widthIn(min = TypeMetrics.SegNewMinWidth),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(TypeMetrics.SegIconGap),
                ) {
                    Icon(entry.icon, null, tint = entry.color, modifier = Modifier.size(TypeMetrics.SegIcon))
                    Text(entry.outcome, color = entry.color, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/**
 * `Make “grade” computed?` (ui-types.md "Adding, retyping, removing"; like removing a property): Cancel, Delete
 * values, Keep values (tonal).
 */
@Composable
private fun RetypeToComputedDialog(dialog: TypeDialog.RetypeToComputed, onConfirm: (Boolean) -> Unit, onDismiss: () -> Unit) {
    val pages = dialog.pageCount
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag(TypesTestTags.RETYPE_TO_COMPUTED_DIALOG),
        title = { Text("Make “${dialog.property.name}” computed?") },
        text = {
            Text(
                (if (pages == 1) "1 page has values" else "$pages pages have values") +
                    " for it. A computed property is calculated, not stored. Keep those values on the pages as their own properties, or delete them?",
            )
        },
        confirmButton = {
            DialogActions(onDismiss, "Delete values" to { onConfirm(false) }, "Keep values" to { onConfirm(true) })
        },
    )
}

/** `Remove “series” from Book?` (values exist): Cancel, Delete values, Keep values (tonal). */
@Composable
private fun RemovePropertyDialog(dialog: TypeDialog.RemoveProperty, onConfirm: (OrphanedValues) -> Unit, onDismiss: () -> Unit) {
    val pages = dialog.preview.pageCount
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag(TypesTestTags.REMOVE_DIALOG),
        title = { Text("Remove “${dialog.property.name}” from ${dialog.typeName}?") },
        text = {
            val subproperties = dialog.preview.subproperties
            Text(
                (if (subproperties.isEmpty()) "" else TypeTexts.removedSubproperties(subproperties) + " ") +
                    (if (pages == 1) "1 page has values" else "$pages pages have values") +
                    " for it. Keep the values on those pages as their own properties, or delete them?",
            )
        },
        confirmButton = {
            DialogActions(onDismiss, "Delete values" to { onConfirm(OrphanedValues.Delete) }, "Keep values" to { onConfirm(OrphanedValues.Keep) })
        },
    )
}

/**
 * ⋮ → Delete type… (spec "Delete type"): unused, a confirmation; used by pages, keep or delete their values; embedded by
 * properties of other types, one dialog with a radio group for the pages' values and one per such property.
 */
@Composable
private fun DeleteTypeDialog(
    dialog: TypeDialog.DeleteType,
    onConfirm: (OrphanedValues, Map<PropertyId, DependentPropertyChoice>) -> Unit,
    onDismiss: () -> Unit,
) {
    val typeName = dialog.typeName
    val pageCount = dialog.preview.pages.size
    val title: @Composable () -> Unit = { Text("Delete “$typeName”?") }
    val modifier = Modifier.testTag(TypesTestTags.DELETE_DIALOG)
    if (dialog.dependents.isEmpty()) {
        if (pageCount == 0) {
            AlertDialog(
                onDismissRequest = onDismiss,
                modifier = modifier,
                title = title,
                text = { Text("No page uses it.") },
                confirmButton = { DialogActions(onDismiss, "Delete" to { onConfirm(OrphanedValues.Delete, emptyMap()) }) },
            )
        } else {
            AlertDialog(
                onDismissRequest = onDismiss,
                modifier = modifier,
                title = title,
                text = { Text("${TypeTexts.pagesUse(pageCount)} it. Keep their values for $typeName’s properties as their own properties, or delete them?") },
                confirmButton = {
                    DialogActions(onDismiss, "Delete values" to { onConfirm(OrphanedValues.Delete, emptyMap()) }, "Keep values" to { onConfirm(OrphanedValues.Keep, emptyMap()) })
                },
            )
        }
        return
    }
    var pageChoice by remember { mutableStateOf(0) }
    val dependentChoices = remember { mutableStateMapOf<PropertyId, Int>() }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = modifier,
        title = title,
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                var first = true
                if (pageCount > 0) {
                    Text("${TypeTexts.pagesUse(pageCount)} it. Their values for $typeName’s properties:")
                    Spacer(Modifier.height(TypeMetrics.DialogListTop))
                    SegmentedRadios(
                        options = listOf(
                            RadioOption("Keep as own properties", "Nothing is lost; the pages just no longer implement it."),
                            RadioOption("Delete them", null),
                        ),
                        selected = pageChoice,
                        onSelect = { pageChoice = it },
                    )
                    first = false
                }
                for (dependent in dialog.dependents) {
                    if (!first) Spacer(Modifier.height(TypeMetrics.DependentTop))
                    first = false
                    Text(
                        buildAnnotatedString {
                            append("It is the type of ")
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("${dependent.ownerName} › ${dependent.property.name}") }
                            append(":")
                        },
                    )
                    Spacer(Modifier.height(TypeMetrics.DialogListTop))
                    SegmentedRadios(
                        options = listOf(
                            RadioOption("Keep as a group", "The property stays; its values become untyped groups with the same fields."),
                            RadioOption("Remove the property, keep values", "Values stay on the pages as their own properties."),
                            RadioOption("Remove the property and its values", null),
                        ),
                        selected = dependentChoices[dependent.property.id] ?: 0,
                        onSelect = { dependentChoices[dependent.property.id] = it },
                    )
                }
            }
        },
        confirmButton = {
            DialogActions(onDismiss, "Delete type" to {
                val choices = dialog.dependents.associate { dependent ->
                    dependent.property.id to when (dependentChoices[dependent.property.id] ?: 0) {
                        0 -> DependentPropertyChoice.KeepAsGroup
                        1 -> DependentPropertyChoice.Remove(OrphanedValues.Keep)
                        else -> DependentPropertyChoice.Remove(OrphanedValues.Delete)
                    }
                }
                onConfirm(if (pageChoice == 0) OrphanedValues.Keep else OrphanedValues.Delete, choices)
            })
        },
    )
}
