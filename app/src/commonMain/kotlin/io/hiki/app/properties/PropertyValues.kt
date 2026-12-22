package io.hiki.app.properties

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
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
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValueType

/** The value column of a row, by the row's value type (spec "Values"). */
@Composable
internal fun PropertyValueView(state: PagePropertiesState, row: PropertyRow) {
    val display = row.display
    if (display is RowDisplay.Mismatch) {
        MismatchValue(display.text)
        return
    }
    when (val valueType = row.valueType) {
        ValueType.Text, ValueType.Number -> TextValue(state, row)
        ValueType.Tag -> TagValue(state, row)
        ValueType.Checkbox -> CheckboxValue(state, row)
        ValueType.Date, ValueType.DateTime -> DateValue(state, row)
        is ValueType.Select -> SelectValue(state, row, valueType)
        is ValueType.ListOf -> ListValueView(state, row)
        ValueType.Group, is ValueType.TypeRef -> ContainerValue(state, row)
        // Read-only: the value comes from `DatabaseEngine.observeComputed`; a click shows the formula popover.
        ValueType.Computed -> ComputedValueButton(state, row)
    }
    if (state.pendingFocusPath == row.path && row.valueType != ValueType.Text && row.valueType != ValueType.Number) {
        LaunchedEffect(Unit) { state.pendingFocusPath = null }
    }
}

/** "Empty" in `outline` (italic, as in the reference; open question in the spec). */
@Composable
private fun EmptyPlaceholder() {
    Text("Empty", style = MaterialTheme.typography.bodyMedium.copy(fontStyle = FontStyle.Italic), color = MaterialTheme.colorScheme.outline)
}

/** 18 dp `warning` + "Missing" in `error`. */
@Composable
private fun MissingPlaceholder(label: String = "Missing", onSetEmpty: (() -> Unit)? = null) {
    val error = MaterialTheme.colorScheme.error
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.MissingGap)) {
        Icon(PropertySymbols.Warning, contentDescription = null, tint = error, modifier = Modifier.size(PropertiesMetrics.WarningIcon))
        Text(label, style = MaterialTheme.typography.bodyMedium, color = error, maxLines = 1)
        if (onSetEmpty != null) SetEmptyButton(onSetEmpty)
    }
}

/** "Set to empty" right after "Missing" (a value that may be empty is often meant to stay empty). */
@Composable
private fun SetEmptyButton(onClick: () -> Unit) {
    PropertiesTextButton(
        "Set to empty",
        onClick = onClick,
        height = PropertiesMetrics.SetEmptyButtonHeight,
        modifier = Modifier.testTag(PropertiesTestTags.SET_EMPTY),
    )
}

/** The Missing placeholder's "Set to empty" action, when the row offers it. */
private fun setEmptyAction(state: PagePropertiesState, row: PropertyRow): (() -> Unit)? =
    if (row.offersSetToEmpty) ({ state.setEmpty(row) }) else null

@Composable
private fun MismatchValue(text: String) {
    val colorScheme = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.ValueGap)) {
        Icon(PropertySymbols.Warning, contentDescription = "Doesn’t match the property’s type", tint = colorScheme.error, modifier = Modifier.size(PropertiesMetrics.WarningIcon))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * Text and Number: edited in place; focused like a filled text field (`surfaceContainerHighest`, 4 dp top corners,
 * 2 dp `primary` indicator). Enter or blur commits, Esc reverts; a non-number is rejected (snackbar) and reverted.
 */
@Composable
private fun TextValue(state: PagePropertiesState, row: PropertyRow) {
    val colorScheme = MaterialTheme.colorScheme
    val stored = (row.display as? RowDisplay.Text)?.text.orEmpty()
    val missing = row.display == RowDisplay.Missing
    val fieldState = rememberTextFieldState(stored)
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val hovered by interactionSource.collectIsHoveredAsState()
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    var hadFocus by remember { mutableStateOf(false) }
    // The stored value wins whenever the field is not being edited (remote changes, undo).
    LaunchedEffect(stored, focused) {
        if (!focused && fieldState.text.toString() != stored) fieldState.setTextAndPlaceCursorAtEnd(stored)
    }
    if (state.pendingFocusPath == row.path) {
        LaunchedEffect(Unit) {
            withFrameNanos { }
            focusRequester.requestFocus()
            state.pendingFocusPath = null
        }
    }
    fun commit() {
        if (!state.commitText(row, fieldState.text.toString())) fieldState.setTextAndPlaceCursorAtEnd(stored)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (missing) {
            Icon(PropertySymbols.Warning, contentDescription = null, tint = colorScheme.error, modifier = Modifier.size(PropertiesMetrics.WarningIcon))
            Spacer(Modifier.width(PropertiesMetrics.ValueGap))
        }
        BasicTextField(
            state = fieldState,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = colorScheme.onSurface),
            cursorBrush = SolidColor(colorScheme.primary),
            lineLimits = TextFieldLineLimits.SingleLine,
            interactionSource = interactionSource,
            keyboardOptions = if (row.valueType == ValueType.Number) KeyboardOptions(keyboardType = KeyboardType.Decimal) else KeyboardOptions.Default,
            modifier = Modifier
                .weight(1f)
                .widthIn(min = 60.dp)
                .overhang(start = PropertiesMetrics.ValueFieldPull, vertical = 2.dp)
                .focusRequester(focusRequester)
                .hoverable(interactionSource)
                .onFocusChanged { focus ->
                    if (focus.isFocused) hadFocus = true else if (hadFocus) {
                        hadFocus = false
                        commit()
                    }
                }
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.Enter, Key.NumPadEnter -> {
                            focusManager.clearFocus()
                            true
                        }
                        Key.Escape -> {
                            fieldState.setTextAndPlaceCursorAtEnd(stored)
                            hadFocus = false
                            focusManager.clearFocus()
                            true
                        }
                        else -> false
                    }
                },
            decorator = { innerTextField ->
                val shape = RoundedCornerShape(topStart = PropertiesMetrics.ValueFieldCorner, topEnd = PropertiesMetrics.ValueFieldCorner)
                Box(
                    Modifier
                        .then(
                            when {
                                focused -> Modifier
                                    .background(colorScheme.surfaceContainerHighest, shape)
                                    .bottomIndicator(PropertiesMetrics.ValueFieldIndicator, colorScheme.primary)
                                hovered -> Modifier.background(colorScheme.onSurface.copy(alpha = PropertiesMetrics.ValueHoverAlpha), shape)
                                else -> Modifier
                            },
                        )
                        .padding(horizontal = PropertiesMetrics.ValueFieldPaddingHorizontal, vertical = PropertiesMetrics.ValueFieldPaddingVertical),
                ) {
                    if (fieldState.text.isEmpty()) {
                        if (missing) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.MissingGap)) {
                                Text("Missing", style = MaterialTheme.typography.bodyMedium, color = colorScheme.error)
                                if (!focused) setEmptyAction(state, row)?.let { SetEmptyButton(it) }
                            }
                        } else {
                            EmptyPlaceholder()
                        }
                    }
                    innerTextField()
                }
            },
        )
    }
}

/**
 * M3 checkbox (18 dp box, 40 dp target), its box at the value column's start: the 40 dp target overhangs the row like
 * the reference's `margin: -10px -6px -10px -11px`.
 */
@Composable
private fun CheckboxValue(state: PagePropertiesState, row: PropertyRow) {
    val checked = (row.display as? RowDisplay.Checkbox)?.checked == true
    val missing = row.display == RowDisplay.Missing
    val colorScheme = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides PropertiesMetrics.CheckboxTarget) {
            Checkbox(
                checked = checked,
                onCheckedChange = { state.setChecked(row, it) },
                colors = if (missing) CheckboxDefaults.colors(uncheckedColor = colorScheme.error) else CheckboxDefaults.colors(),
                modifier = Modifier.layout { measurable, constraints ->
                    val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                    val start = 11.dp.roundToPx()
                    val end = 6.dp.roundToPx()
                    val vertical = 10.dp.roundToPx()
                    layout(placeable.width - start - end, placeable.height - 2 * vertical) { placeable.place(-start, -vertical) }
                },
            )
        }
        if (missing) {
            Spacer(Modifier.width(PropertiesMetrics.ValueGap))
            MissingPlaceholder(onSetEmpty = setEmptyAction(state, row))
        }
    }
}

/** A value shown as a button (`.val-btn`: 6 / 8 dp padding pulled to the column start, 8 dp corners, hover 8 %). */
@Composable
private fun ValueButton(onClick: () -> Unit, modifier: Modifier = Modifier, active: Boolean = false, content: @Composable () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(PropertiesMetrics.ValueButtonCorner)
    Row(
        modifier
            .overhang(start = PropertiesMetrics.ValueFieldPull, vertical = 2.dp)
            .hoverLayer(interactionSource, shape, forced = active)
            .focusRing(interactionSource, shape)
            .clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = PropertiesMetrics.ValueFieldPaddingHorizontal, vertical = PropertiesMetrics.ValueFieldPaddingVertical),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.ValueButtonGap),
    ) { content() }
}

/** Test tag of the alarm after a date property's value that is the user's reminder (review round 1). */
const val DATE_VALUE_REMINDER_TAG = "date-value-reminder"

/** Date: the formatted day; click → the docked date picker. */
@Composable
private fun DateValue(state: PagePropertiesState, row: PropertyRow) {
    var pickerOpen by remember { mutableStateOf(false) }
    val reminders = io.hiki.app.reminders.LocalReminders.current
    val valueId = row.row?.entityId
    val valueReminder = valueId?.let { reminders?.valueReminderOf(it) }
    Box {
        ValueButton(onClick = { pickerOpen = true }, active = pickerOpen) {
            when (val display = row.display) {
                is RowDisplay.Date -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(display.text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
                    // Review round 1: the user's own reminder on this date (others see the plain date).
                    if (valueReminder != null) {
                        Icon(
                            io.hiki.app.icons.ReminderSymbols.Alarm, "Reminder", tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 6.dp).size(16.dp).testTag(DATE_VALUE_REMINDER_TAG),
                        )
                    }
                }
                RowDisplay.Missing -> MissingPlaceholder(onSetEmpty = setEmptyAction(state, row))
                else -> EmptyPlaceholder()
            }
        }
        if (pickerOpen) {
            val current = when (val value = row.row?.value) {
                is PropertyValue.Date -> CalendarDate.parse(value.date)
                is PropertyValue.DateTime -> CalendarDate.parse(value.dateTime)
                else -> null
            }
            val remind = if (reminders != null && valueId != null) {
                DatePickerRemind(
                    on = valueReminder != null,
                    enabled = current != null,
                    hint = when {
                        current == null -> "Pick a date first"
                        row.row?.value is PropertyValue.DateTime -> "At its time, only for you"
                        else -> "At 09:00 that day, only for you"
                    },
                    onChange = { on -> reminders.setValueReminder(state.pageId.value, valueId, row.row?.value, row.name, on) },
                )
            } else {
                null
            }
            DockedDatePicker(
                selected = current,
                allowsEmpty = row.mayBeEmpty,
                onPick = { date ->
                    pickerOpen = false
                    if (date == null) state.setEmpty(row) else state.setDate(row, date)
                },
                onDismiss = { pickerOpen = false },
                remind = remind,
            )
        }
    }
}

/** Select: the choice + `arrow_drop_down`; click → the choices (selected = tertiary), plus "Empty" if allowed. */
@Composable
private fun SelectValue(state: PagePropertiesState, row: PropertyRow, valueType: ValueType.Select) {
    var menuOpen by remember { mutableStateOf(false) }
    val colorScheme = MaterialTheme.colorScheme
    val selectedId = (row.row?.value as? PropertyValue.Select)?.choiceId
    Box {
        ValueButton(onClick = { menuOpen = true }, active = menuOpen) {
            when (val display = row.display) {
                // ui-select.md "Values": the choice as its 28 dp tonal chip.
                is RowDisplay.Select -> valueType.choices.firstOrNull { it.id == selectedId }?.let { io.hiki.app.select.ValueChip(it, large = true) }
                    ?: Text(display.label, style = MaterialTheme.typography.bodyMedium, color = colorScheme.onSurface, maxLines = 1)
                RowDisplay.Missing -> MissingPlaceholder(onSetEmpty = setEmptyAction(state, row))
                else -> EmptyPlaceholder()
            }
            Icon(
                PropertySymbols.ArrowDropDown,
                contentDescription = null,
                tint = colorScheme.onSurfaceVariant,
                modifier = Modifier.size(PropertiesMetrics.DropIcon).overhang(start = 0.dp, end = 4.dp),
            )
        }
        // An own select keeps its choices in its declaration: its menu can search them and create one (proposed).
        val searchState = remember(menuOpen) { TextFieldState() }
        val query = searchState.text.toString().trim()
        val shown = if (row.isOwn) valueType.choices.filter { it.label.contains(query, ignoreCase = true) } else valueType.choices
        val canCreate = row.isOwn && query.isNotEmpty() && valueType.choices.none { it.label.equals(query, ignoreCase = true) }
        fun create() {
            menuOpen = false
            state.createChoice(row, query)
        }
        HikiMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
            arrowKeysMoveFocus = !row.isOwn,
            leadingSlotWidth = io.hiki.app.select.SelectMetrics.MenuLeadingWidth,
        ) {
            if (row.isOwn) {
                field { colors ->
                    DropdownSearchField(
                        searchState = searchState,
                        colors = colors,
                        onMove = {},
                        onConfirm = {
                            val first = shown.firstOrNull()
                            when {
                                canCreate -> create()
                                first != null -> {
                                    menuOpen = false
                                    state.setChoice(row, first.id)
                                }
                            }
                        },
                        onDismiss = { menuOpen = false },
                        placeholder = "Find or create a choice",
                        testTag = PropertiesTestTags.CHOICE_SEARCH,
                    )
                }
            }
            group {
                if (canCreate) item("Create “$query”", leadingIcon = { io.hiki.app.select.SelectMenuIconLeading(PropertySymbols.Add) }, onClick = ::create)
                if (shown.isEmpty() && !canCreate) item("No choices", onClick = {}, enabled = false)
                for (choice in shown) {
                    // ui-select.md "Select menus": dot + label + trailing icon.
                    item(choice.label, selected = choice.id == selectedId, leadingIcon = { io.hiki.app.select.ChoiceMenuLeading(choice) }, trailingContent = io.hiki.app.select.choiceMenuTrailing(choice), onClick = {
                        menuOpen = false
                        state.setChoice(row, choice.id)
                    })
                }
            }
            if (row.mayBeEmpty) {
                group {
                    item(
                        "Empty",
                        leadingIcon = { io.hiki.app.select.SelectMenuIconLeading(PropertySymbols.Block) },
                        selected = row.row?.value == PropertyValue.Empty,
                        onClick = {
                            menuOpen = false
                            state.setEmpty(row)
                        },
                    )
                }
            }
        }
    }
}

/**
 * Tag (G30, **proposed**): `#physics` + `arrow_drop_down`, like a select; click → the tag picker (the workspace's
 * tags, `Create “#…”`, and "Empty" when the property may be empty).
 */
@Composable
private fun TagValue(state: PagePropertiesState, row: PropertyRow) {
    var menuOpen by remember { mutableStateOf(false) }
    val colorScheme = MaterialTheme.colorScheme
    val current = (row.row?.value as? PropertyValue.Tag)?.tag
    Box {
        ValueButton(onClick = { menuOpen = true }, active = menuOpen, modifier = Modifier.testTag(PropertiesTestTags.TAG_VALUE)) {
            when (val display = row.display) {
                is RowDisplay.Tag -> Text(TagPicker.label(display.tag), style = MaterialTheme.typography.bodyMedium, color = colorScheme.onSurface, maxLines = 1)
                RowDisplay.Missing -> MissingPlaceholder(onSetEmpty = setEmptyAction(state, row))
                else -> EmptyPlaceholder()
            }
            Icon(
                PropertySymbols.ArrowDropDown,
                contentDescription = null,
                tint = colorScheme.onSurfaceVariant,
                modifier = Modifier.size(PropertiesMetrics.DropIcon).overhang(start = 0.dp, end = 4.dp),
            )
        }
        TagPickerMenu(
            expanded = menuOpen,
            onDismiss = { menuOpen = false },
            loadTags = state::workspaceTags,
            onPick = { tag -> state.setTag(row, tag) },
            selected = current,
            emptySelected = row.row?.value == PropertyValue.Empty,
            onEmpty = if (row.mayBeEmpty) ({ state.setEmpty(row) }) else null,
        )
    }
}

/**
 * List: outlined input chips with ✕, then a 32 dp `add` button → an inline field; Enter adds and stays open. A list of
 * tags (`[Tag]`, G30, proposed) shows `#name` chips and its `add` opens the tag picker (without the list's own tags).
 */
@Composable
private fun ListValueView(state: PagePropertiesState, row: PropertyRow) {
    val colorScheme = MaterialTheme.colorScheme
    val items = (row.display as? RowDisplay.Items)?.items.orEmpty()
    val tags = (row.valueType as? ValueType.ListOf)?.element == ValueType.Tag
    var tagPickerOpen by remember { mutableStateOf(false) }
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.ValueGap),
        verticalArrangement = Arrangement.spacedBy(PropertiesMetrics.ValueGap),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        if (row.display == RowDisplay.Missing && state.listAddingPath != row.path) MissingPlaceholder(onSetEmpty = setEmptyAction(state, row))
        for (item in items) {
            Row(
                Modifier
                    .height(PropertiesMetrics.ChipHeight)
                    .border(1.dp, colorScheme.outlineVariant, RoundedCornerShape(PropertiesMetrics.ChipCorner))
                    .padding(start = PropertiesMetrics.InputChipPaddingStart, end = PropertiesMetrics.InputChipPaddingEnd),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.InputChipGap),
            ) {
                Text(if (tags) TagPicker.label(item.text) else item.text, style = MaterialTheme.typography.labelLarge, color = colorScheme.onSurfaceVariant, maxLines = 1)
                SmallIconButton(
                    icon = PropertySymbols.Close,
                    contentDescription = "Remove ${item.text}",
                    onClick = { state.removeListItem(item) },
                    size = PropertiesMetrics.ChipCloseTarget,
                    iconSize = PropertiesMetrics.ChipIcon,
                    tint = colorScheme.onSurfaceVariant,
                    hoverColor = colorScheme.onSurfaceVariant,
                    hoverAlpha = PropertiesMetrics.ChipCloseHoverAlpha,
                )
            }
        }
        if (tags) {
            Box {
                SmallIconButton(
                    icon = PropertySymbols.Add,
                    contentDescription = "Add tag",
                    onClick = { tagPickerOpen = true },
                    size = PropertiesMetrics.ListAddButton,
                    iconSize = PropertiesMetrics.MoreIcon,
                    tint = colorScheme.onSurfaceVariant,
                )
                TagPickerMenu(
                    expanded = tagPickerOpen,
                    onDismiss = { tagPickerOpen = false },
                    loadTags = state::workspaceTags,
                    onPick = { tag -> state.addListItem(row, tag) },
                    exclude = items.map { it.text },
                )
            }
        } else if (state.listAddingPath == row.path) {
            ListAddField(state, row)
        } else {
            SmallIconButton(
                icon = PropertySymbols.Add,
                contentDescription = "Add item",
                onClick = { state.listAddingPath = row.path },
                size = PropertiesMetrics.ListAddButton,
                iconSize = PropertiesMetrics.MoreIcon,
                tint = colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ListAddField(state: PagePropertiesState, row: PropertyRow) {
    val colorScheme = MaterialTheme.colorScheme
    val fieldState = rememberTextFieldState()
    val focusRequester = remember { FocusRequester() }
    var hadFocus by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        focusRequester.requestFocus()
    }
    val shape = RoundedCornerShape(PropertiesMetrics.ChipCorner)
    BasicTextField(
        state = fieldState,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colorScheme.onSurface),
        cursorBrush = SolidColor(colorScheme.primary),
        lineLimits = TextFieldLineLimits.SingleLine,
        modifier = Modifier
            .width(PropertiesMetrics.ListFieldWidth)
            .height(PropertiesMetrics.ChipHeight)
            .focusRequester(focusRequester)
            .onFocusChanged { focus ->
                if (focus.isFocused) {
                    hadFocus = true
                } else if (hadFocus && state.listAddingPath == row.path) {
                    state.addListItem(row, fieldState.text.toString())
                    state.listAddingPath = null
                }
            }
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.Enter, Key.NumPadEnter -> {
                        val text = fieldState.text.toString()
                        if (text.isBlank()) {
                            state.listAddingPath = null
                        } else {
                            state.addListItem(row, text)
                            fieldState.setTextAndPlaceCursorAtEnd("")
                        }
                        true
                    }
                    Key.Escape -> {
                        hadFocus = false
                        state.listAddingPath = null
                        true
                    }
                    else -> false
                }
            },
        decorator = { innerTextField ->
            Box(
                Modifier
                    .background(colorScheme.surfaceContainerHighest, shape)
                    .border(2.dp, colorScheme.primary, shape)
                    .padding(horizontal = PropertiesMetrics.ListFieldPadding),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (fieldState.text.isEmpty()) Text("Add…", style = MaterialTheme.typography.bodyMedium, color = colorScheme.outline)
                innerTextField()
            }
        },
    )
}

/**
 * Type instance / group: collapsed shows the type tag and a summary of up to three values (and "N missing"); click
 * opens it. A missing one is created on click (with its type's defaults).
 */
@Composable
private fun ContainerValue(state: PagePropertiesState, row: PropertyRow) {
    val colorScheme = MaterialTheme.colorScheme
    val display = row.display
    // A missing instance is created on click; a group is never missing itself (VISION §3): without a row it opens too.
    if (display == RowDisplay.Missing || (row.row == null && !row.isGroup)) {
        ValueButton(onClick = { state.createContainer(row) }) { MissingPlaceholder() }
        return
    }
    val container = display as? RowDisplay.Container
    val open = state.openPaths[row.path] == true
    ValueButton(onClick = { state.toggleOpen(row.path) }) {
        if (container?.typeName != null) {
            Box(
                Modifier
                    .height(PropertiesMetrics.TypeTagHeight)
                    .background(colorScheme.surfaceContainerHighest, RoundedCornerShape(PropertiesMetrics.TypeTagCorner))
                    .padding(horizontal = PropertiesMetrics.TypeTagPadding),
                contentAlignment = Alignment.Center,
            ) {
                Text(container.typeName, style = MaterialTheme.typography.labelSmall, color = colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
        if (!open) {
            val summary = container?.summary.orEmpty()
            if (summary.isEmpty()) {
                // A group with nothing in it shows no "Empty" (proposed: only its missing count, if any).
                if (!row.isGroup) EmptyPlaceholder()
            } else {
                Text(summary, style = MaterialTheme.typography.bodyMedium, color = colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        val missing = container?.missingCount ?: 0
        if (missing > 0) MissingPlaceholder("$missing missing")
    }
}
