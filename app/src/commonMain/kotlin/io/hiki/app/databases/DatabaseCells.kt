package io.hiki.app.databases

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.selectAll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.properties.CalendarDate
import io.hiki.app.properties.DockedDatePicker
import io.hiki.app.properties.focusRing
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import io.hiki.core.databases.FieldKind
import io.hiki.core.databases.FieldRef
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.ValueType
import kotlinx.coroutines.launch

/** Test tag of a cell's in-place editor. */
const val CELL_EDITOR_TAG = "database-cell-editor"

/**
 * A cell's values (ui-databases.md "Values: every cell is editable"): one value button, or in "one row per page" with
 * several instances one labelled line per value ("Stacked lines"), each edited on its own.
 */
@Composable
internal fun ValueCell(state: DatabaseBlockState, row: DatabaseRow, field: CatalogueField) {
    val items = row.cells[field.ref] ?: return
    if (items.size == 1 && items[0].label == null) {
        ValueButton(state, row, field, items[0], 0)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        items.forEachIndexed { index, item ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    item.label.orEmpty(),
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontSize = DatabaseMetrics.InstanceLabelFontSize,
                        letterSpacing = DatabaseMetrics.InstanceLabelTracking,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    modifier = Modifier.widthIn(min = DatabaseMetrics.InstanceLabelMinWidth),
                )
                Box(Modifier.weight(1f)) { ValueButton(state, row, field, item, index) }
            }
        }
    }
}

/**
 * The borderless value button filling its cell (min 32 dp, 8 dp padding and corners, hover / focus 8 %); text and
 * numbers become an in-place field, selects a menu, dates the docked date picker; computed values open the formula
 * popover.
 */
@Composable
internal fun ValueButton(state: DatabaseBlockState, row: DatabaseRow, field: CatalogueField, item: CellItem, index: Int) {
    val editing = state.cellEditor == CellEditor(row.key, field.ref, index)
    if (editing && field.kind in InPlaceKinds) {
        val initial = when (val value = item.value) {
            is PropertyValue.Text -> value.text
            is PropertyValue.Number -> value.number
            else -> ""
        }
        CellTextEditor(initial, numeric = field.kind == FieldKind.Number, onCommit = { text -> commitText(state, row, field, item, text) }, onClose = { state.cellEditor = null })
        return
    }
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val focused by interactionSource.collectIsFocusedAsState()
    val shape = RoundedCornerShape(DatabaseMetrics.ValueCorner)
    val numeric = field.kind == FieldKind.Number
    val value = item.value
    val missing = item.missing || (value == null && !field.mayBeEmpty)
    val empty = value == null || value == PropertyValue.Empty || (value == PropertyValue.ListValue && item.listTexts.isEmpty())
    val textStyle = MaterialTheme.typography.bodyMedium
    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = DatabaseMetrics.ValueMinHeight)
                .background(if (hovered || focused) colors.onSurface.copy(alpha = 0.08f) else androidx.compose.ui.graphics.Color.Transparent, shape)
                .hoverable(interactionSource)
                .focusRing(interactionSource, shape)
                .clickable(interactionSource, indication = null, role = Role.Button) { startEditing(state, row, field, item, index) }
                .padding(horizontal = DatabaseMetrics.ValuePadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (numeric) Arrangement.End else Arrangement.Start,
        ) {
            when {
                field.computed -> ComputedCellValue(item, textStyle)
                missing -> {
                    Icon(DatabaseSymbols.Warning, null, tint = colors.error, modifier = Modifier.size(DatabaseMetrics.MissingIcon))
                    Spacer(Modifier.width(4.dp))
                    Text("Missing", style = textStyle, color = colors.error)
                }
                empty && field.kind != FieldKind.Checkbox -> if (hovered || focused) Text("Empty", style = textStyle, color = colors.outline)
                field.kind == FieldKind.Checkbox -> CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                    val checked = (value as? PropertyValue.Checkbox)?.checked == true
                    Checkbox(checked = checked, onCheckedChange = { state.setValue(row, field, item, PropertyValue.Checkbox(it)) }, modifier = Modifier.size(20.dp))
                }
                // ui-select.md "Values": a select's choice as its 24 dp tonal chip.
                value is PropertyValue.Select && field.choices.any { it.id == value.choiceId } -> {
                    io.hiki.app.select.ValueChip(field.choices.first { it.id == value.choiceId }, modifier = Modifier.weight(1f, fill = false))
                    if (hovered) {
                        Spacer(Modifier.weight(1f))
                        Icon(DatabaseSymbols.ArrowDropDown, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    }
                }
                // A List of Select: its choices as tonal chips, clipped to one line like the other multi-value cells.
                value == PropertyValue.ListValue && listSelectChoices(field.definition?.valueType, item.cell?.state).isNotEmpty() -> {
                    Row(
                        Modifier.weight(1f, fill = false).clipToBounds(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        for (choice in listSelectChoices(field.definition?.valueType, item.cell?.state)) io.hiki.app.select.ValueChip(choice)
                    }
                }
                else -> {
                    val shown = if (value == PropertyValue.ListValue) item.listTexts.joinToString(", ") else displayValue(value!!, field.definition?.valueType)
                    // A Tag column (G30) shows `#physics`, like the tags line; its value arrives as the language's text.
                    val text = if (field.isTag) io.hiki.app.properties.TagPicker.label(shown) else shown
                    Text(
                        text,
                        style = textStyle,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = if (numeric) TextAlign.End else TextAlign.Start,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if ((field.kind == FieldKind.Select || field.isTag) && hovered) {
                        Spacer(Modifier.weight(1f))
                        Icon(DatabaseSymbols.ArrowDropDown, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
        val overlay = state.overlay
        if (field.computed && overlay == DatabaseOverlay.Formula(field.ref, row.pageId, item.cell?.item)) FormulaPopover(state, field, row.title, item.cell?.item, row.pageId)
        if (overlay == DatabaseOverlay.SelectCell(row.key, field.ref, index)) SelectCellMenu(state, row, field, item)
        if (field.isTag) {
            val current = (value as? PropertyValue.Text)?.text ?: (value as? PropertyValue.Tag)?.tag
            io.hiki.app.properties.TagPickerMenu(
                expanded = overlay == DatabaseOverlay.TagCell(row.key, field.ref, index),
                onDismiss = { state.overlay = null },
                loadTags = state.backend::workspaceTagCounts,
                onPick = { tag ->
                    // The same tag writes nothing (a cell holds the tag as the language reads it: text).
                    if (tag != current) state.setValue(row, field, item, PropertyValue.Tag(tag))
                },
                selected = current,
                emptySelected = value == PropertyValue.Empty,
                onEmpty = if (field.mayBeEmpty) ({ state.setValue(row, field, item, null) }) else null,
            )
        }
        if (overlay == DatabaseOverlay.DateCell(row.key, field.ref, index)) {
            DockedDatePicker(
                selected = (value as? PropertyValue.Date)?.date?.let(CalendarDate::parse),
                allowsEmpty = field.mayBeEmpty,
                onPick = { date ->
                    state.overlay = null
                    state.setValue(row, field, item, date?.let { PropertyValue.Date(it.iso) })
                },
                onDismiss = { state.overlay = null },
            )
        }
    }
}

/**
 * The choices of a List of Select cell, in list order (ui-select.md "Values"), or empty when the property is not a list
 * of select or a value is not one of its choices (the cell then shows the plain text).
 */
internal fun listSelectChoices(valueType: ValueType?, state: io.hiki.core.query.CellState?): List<SelectChoice> {
    val select = (valueType as? ValueType.ListOf)?.element as? ValueType.Select ?: return emptyList()
    val values = ((state as? io.hiki.core.query.CellState.Present)?.value as? io.hiki.core.lang.LangValue.ListValue)?.values ?: return emptyList()
    val chosen = values.mapNotNull { element ->
        (element as? io.hiki.core.lang.LangValue.Choice)?.let { choice -> select.choices.firstOrNull { it.id == choice.choiceId } }
    }
    return if (chosen.size == values.size) chosen else emptyList()
}

private val InPlaceKinds =setOf(FieldKind.Text, FieldKind.Number)

/**
 * A computed cell (ui-databases.md "Cells": `fx` + value, "–" when empty; D5 `CellState.Computed` / `Error`): read-only,
 * a broken formula shows "Formula error" with its message as the tooltip.
 */
@Composable
private fun ComputedCellValue(item: CellItem, textStyle: androidx.compose.ui.text.TextStyle) {
    val colors = MaterialTheme.colorScheme
    FxMarker()
    Spacer(Modifier.width(6.dp))
    when (val cell = item.cell?.state) {
        is io.hiki.core.query.CellState.Error -> DatabaseTooltip(cell.message) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(DatabaseSymbols.Error, null, tint = colors.error, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(io.hiki.app.properties.FORMULA_ERROR, style = textStyle, color = colors.error, maxLines = 1)
            }
        }
        is io.hiki.core.query.CellState.Computed -> Text(
            io.hiki.app.properties.computedValueText(cell.value),
            style = textStyle,
            color = colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        else -> Text("–", style = textStyle, color = colors.onSurface)
    }
}

private fun startEditing(state: DatabaseBlockState, row: DatabaseRow, field: CatalogueField, item: CellItem, index: Int) {
    when {
        field.computed -> state.overlay = DatabaseOverlay.Formula(field.ref, row.pageId, item.cell?.item)
        field.isTag -> state.overlay = DatabaseOverlay.TagCell(row.key, field.ref, index)
        field.kind in InPlaceKinds -> state.cellEditor = CellEditor(row.key, field.ref, index)
        field.kind == FieldKind.Select -> state.overlay = DatabaseOverlay.SelectCell(row.key, field.ref, index)
        field.kind == FieldKind.Date -> state.overlay = DatabaseOverlay.DateCell(row.key, field.ref, index)
        field.kind == FieldKind.Checkbox -> {
            val checked = (item.value as? PropertyValue.Checkbox)?.checked == true
            state.setValue(row, field, item, PropertyValue.Checkbox(!checked))
        }
        else -> Unit
    }
}

/** Enter or blur commits, Esc reverts. Numbers accept a comma; a non-number is refused with a snackbar. */
private fun commitText(state: DatabaseBlockState, row: DatabaseRow, field: CatalogueField, item: CellItem, text: String): String? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) {
        if (item.value != null && item.value != PropertyValue.Empty) state.setValue(row, field, item, null)
        return null
    }
    val value = if (field.kind == FieldKind.Number) {
        val normalized = trimmed.replace(',', '.')
        if (normalized.toDoubleOrNull() == null) return "“$trimmed” isn’t a number"
        PropertyValue.Number(normalized)
    } else {
        PropertyValue.Text(trimmed)
    }
    if (value != item.value) state.setValue(row, field, item, value)
    return null
}

/**
 * The in-place field (32 dp, `surfaceContainerHighest`, 4 dp top corners, 2 dp `primary` indicator, text selected).
 * [onCommit] returns an error message to show (the value is then reverted).
 */
@Composable
internal fun CellTextEditor(
    initial: String,
    numeric: Boolean = false,
    placeholder: String? = null,
    onCommit: (String) -> String?,
    onClose: () -> Unit,
) {
    val field = remember { TextFieldState(initial) }
    val focus = remember { FocusRequester() }
    var done by remember { mutableStateOf(false) }
    var hadFocus by remember { mutableStateOf(false) }
    val snackbars = LocalHikiSnackbars.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        field.edit { selectAll() }
        focus.requestFocus()
    }
    fun finish(commit: Boolean) {
        if (done) return
        done = true
        if (commit) {
            val error = onCommit(field.text.toString())
            if (error != null) scope.launch { snackbars?.show(error, null, SnackbarDuration.Short) }
        }
        onClose()
    }
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .fillMaxWidth()
            .height(DatabaseMetrics.EditorHeight)
            .background(colors.surfaceContainerHighest, RoundedCornerShape(topStart = DatabaseMetrics.EditorCorner, topEnd = DatabaseMetrics.EditorCorner))
            .bottomLine(DatabaseMetrics.EditorIndicator, colors.primary)
            .padding(horizontal = DatabaseMetrics.ValuePadding),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (field.text.isEmpty() && placeholder != null) Text(placeholder, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        BasicTextField(
            state = field,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface, textAlign = if (numeric) TextAlign.End else TextAlign.Start),
            cursorBrush = SolidColor(colors.primary),
            lineLimits = TextFieldLineLimits.SingleLine,
            onKeyboardAction = { finish(commit = true) },
            modifier = Modifier
                .fillMaxWidth()
                .testTag(CELL_EDITOR_TAG)
                .focusRequester(focus)
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.Escape -> { finish(commit = false); true }
                        Key.Enter, Key.NumPadEnter -> { finish(commit = true); true }
                        else -> false
                    }
                }
                .onFocusChanged { state -> if (state.isFocused) hadFocus = true else if (hadFocus) finish(commit = true) },
        )
    }
}

/** A select cell's menu: its choices (as wide as the cell, min 180 dp), then "Empty" when the property may be empty. */
@Composable
private fun SelectCellMenu(state: DatabaseBlockState, row: DatabaseRow, field: CatalogueField, item: CellItem) {
    val current = (item.value as? PropertyValue.Select)?.choiceId
    AnchoredMenu(
        expanded = true,
        onDismiss = { state.overlay = null },
        minWidth = DatabaseMetrics.SelectMenuMinWidth,
        leadingSlotWidth = io.hiki.app.select.SelectMetrics.MenuLeadingWidth,
    ) {
        group {
            for (choice in field.choices) {
                // ui-select.md "Select menus": dot + label + trailing icon.
                item(choice.label, leadingIcon = { io.hiki.app.select.ChoiceMenuLeading(choice) }, trailingContent = io.hiki.app.select.choiceMenuTrailing(choice), onClick = {
                    state.overlay = null
                    state.setValue(row, field, item, PropertyValue.Select(choice.id))
                }, selected = choice.id == current)
            }
        }
        if (field.mayBeEmpty) {
            group {
                item("Empty", onClick = {
                    state.overlay = null
                    state.setValue(row, field, item, null)
                }, leadingIcon = { io.hiki.app.select.SelectMenuIconLeading(DatabaseSymbols.Block) }, selected = item.value == PropertyValue.Empty)
            }
        }
    }
}

/** The Tags cell: `#a #b` in `onSurfaceVariant`; editing is the same field, space separated. */
@Composable
internal fun TagsCell(state: DatabaseBlockState, row: DatabaseRow) {
    val editing = state.cellEditor == CellEditor(row.key, FieldRef.Tags, 0)
    if (editing) {
        CellTextEditor(
            initial = row.tags.joinToString(" "),
            placeholder = "tags, space separated",
            onCommit = { text ->
                val tags = text.split(' ', ',').map { it.trim().trimStart('#').lowercase() }.filter { it.isNotEmpty() }
                if (tags != row.tags) state.setTags(row, tags)
                null
            },
            onClose = { state.cellEditor = null },
        )
        return
    }
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val focused by interactionSource.collectIsFocusedAsState()
    val shape = RoundedCornerShape(DatabaseMetrics.ValueCorner)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = DatabaseMetrics.ValueMinHeight)
            .background(if (hovered || focused) colors.onSurface.copy(alpha = 0.08f) else androidx.compose.ui.graphics.Color.Transparent, shape)
            .hoverable(interactionSource)
            .focusRing(interactionSource, shape)
            .clickable(interactionSource, indication = null, role = Role.Button) { state.cellEditor = CellEditor(row.key, FieldRef.Tags, 0) }
            .padding(horizontal = DatabaseMetrics.ValuePadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (row.tags.isEmpty()) {
            if (hovered || focused) Text("No tags", style = MaterialTheme.typography.bodyMedium, color = colors.outline)
        } else {
            Text(row.tags.joinToString(" ") { "#$it" }, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** The title's value button (medium weight; "Untitled" in `outline` when empty); editing renames the page. */
@Composable
internal fun TitleValue(state: DatabaseBlockState, row: DatabaseRow, modifier: Modifier = Modifier) {
    val editing = state.cellEditor == CellEditor(row.key, FieldRef.Title, 0)
    if (editing) {
        Box(modifier) {
            CellTextEditor(row.title, onCommit = { text -> state.setTitle(row, text.trim()); null }, onClose = { state.cellEditor = null; state.editTitleOf = null })
        }
        return
    }
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val focused by interactionSource.collectIsFocusedAsState()
    val shape = RoundedCornerShape(DatabaseMetrics.ValueCorner)
    Box(
        modifier
            .heightIn(min = DatabaseMetrics.ValueMinHeight)
            .background(if (hovered || focused) colors.onSurface.copy(alpha = 0.08f) else androidx.compose.ui.graphics.Color.Transparent, shape)
            .hoverable(interactionSource)
            .focusRing(interactionSource, shape)
            .clickable(interactionSource, indication = null, role = Role.Button) { state.cellEditor = CellEditor(row.key, FieldRef.Title, 0) }
            .padding(horizontal = DatabaseMetrics.ValuePadding),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            row.title.ifEmpty { "Untitled" },
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            color = if (row.title.isEmpty()) colors.outline else colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
