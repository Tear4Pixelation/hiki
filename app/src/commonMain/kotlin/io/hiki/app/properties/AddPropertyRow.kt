package io.hiki.app.properties

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.search.SearchScrollbar
import io.hiki.app.ui.focusIndicatorSemantics
import io.hiki.app.ui.focusVisible
import io.hiki.app.ui.menu.HikiMenuColors
import io.hiki.app.ui.menu.HikiMenuContent
import io.hiki.app.ui.menu.HikiMenuDefaults
import io.hiki.app.ui.menu.HikiMenuFieldDecoration
import io.hiki.app.ui.menu.HikiMenuItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** How long focus must stay outside the add row before it cancels. */
private const val FOCUS_SETTLE_MILLIS = 150L

/** The end of the own-properties segment: "+ Add property", or the add row while adding. */
@Composable
internal fun AddPropertyFoot(state: PagePropertiesState, view: PropertiesView, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(top = PropertiesMetrics.FootPaddingTop), verticalAlignment = Alignment.CenterVertically) {
        // A subproperty's draft shows inside its group (PropertyRows), not here.
        val draft = state.addDraft?.takeIf { it.parent.isRoot }
        if (draft == null) {
            PropertiesTextButton(
                "Add property",
                icon = PropertySymbols.Add,
                onClick = state::startAdding,
                modifier = Modifier.testTag(PropertiesTestTags.ADD_PROPERTY),
            )
        } else {
            AddRow(state, draft, view.typeChoices)
        }
    }
}

/**
 * `[ Property name ] [▤ Type* ▾] (Add) ✕` (spec "Adding a property"). Esc, the ✕ or focus leaving the row (not into
 * its menus or dialog) cancels. The same row adds own properties (end of the own segment, or a page's light row) and
 * subproperties (inside their group, at the children's indentation: [startPadding]).
 */
@Composable
internal fun AddRow(
    state: AddPropertyController,
    draft: AddPropertyDraft,
    choices: List<TypeChoice>,
    startPadding: Dp = PropertiesMetrics.AddRowPaddingStart,
    endPadding: Dp = PropertiesMetrics.AddRowPadding,
) {
    val nameFocus = remember { FocusRequester() }
    val addFocus = remember { FocusRequester() }
    var dropdownOpen by draft::typeMenuOpen
    var dialogOpen by draft::chooseDialogOpen
    var suggestionsOpen by remember { mutableStateOf(false) }
    var rowHadFocus by remember { mutableStateOf(false) }
    var rowHasFocus by remember { mutableStateOf(false) }
    // Focus leaving the row (not into its menus or dialog) cancels, once it has settled: opening and closing the
    // dropdown hands focus around for a frame or two.
    val leftRow = rowHadFocus && !rowHasFocus && !dropdownOpen && !dialogOpen && !suggestionsOpen
    LaunchedEffect(leftRow) {
        if (!leftRow) return@LaunchedEffect
        delay(FOCUS_SETTLE_MILLIS)
        if (state.addDraft === draft) state.cancelAdding()
    }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        nameFocus.requestFocus()
    }
    fun focusAfterType() {
        if (draft.name.text.isBlank()) nameFocus.requestFocus() else addFocus.requestFocus()
    }
    fun pickType(key: TypeChoiceKey) {
        draft.choice = key
        dropdownOpen = false
        dialogOpen = false
    }
    /** Name → Enter or a suggestion: the type dropdown if no type yet, else Add (spec "Order of steps"). */
    fun nameChosen() {
        suggestionsOpen = false
        if (draft.choice == null) dropdownOpen = true else addFocus.requestFocus()
    }
    // After a type was picked (dropdown or dialog), focus goes to the name if it's empty, else to Add.
    LaunchedEffect(draft) {
        snapshotFlow { draft.choice }.collectLatest { choice ->
            if (choice != null) {
                withFrameNanos { }
                focusAfterType()
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val narrow = maxWidth < PropertiesMetrics.NameFieldBasis + PropertiesMetrics.TypeFieldWidth + 140.dp
        FlowRow(
            Modifier
                .fillMaxWidth()
                .heightIn(min = PropertiesMetrics.AddRowMinHeight)
                .padding(
                    start = startPadding,
                    end = endPadding,
                    top = PropertiesMetrics.AddRowPadding,
                    bottom = PropertiesMetrics.AddRowPadding,
                )
                .onFocusChanged { focus ->
                    rowHasFocus = focus.hasFocus
                    if (focus.hasFocus) rowHadFocus = true
                }
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.Escape && !dropdownOpen && !dialogOpen) {
                        if (suggestionsOpen) suggestionsOpen = false else state.cancelAdding()
                        true
                    } else {
                        false
                    }
                },
            horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.AddRowGap),
            verticalArrangement = Arrangement.spacedBy(PropertiesMetrics.AddRowGap),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f).widthIn(min = if (narrow) 0.dp else PropertiesMetrics.NameFieldBasis)) {
                NameField(
                    state = state,
                    draft = draft,
                    focusRequester = nameFocus,
                    suggestionsOpen = suggestionsOpen,
                    onSuggestionsOpenChange = { suggestionsOpen = it },
                    choices = choices,
                    onNameChosen = ::nameChosen,
                )
            }
            Box {
                TypeField(
                    choice = choices.firstOrNull { it.key == draft.choice },
                    open = dropdownOpen,
                    onClick = { dropdownOpen = !dropdownOpen },
                    modifier = Modifier.width(if (narrow) PropertiesMetrics.TypeFieldMinWidth else PropertiesMetrics.TypeFieldWidth),
                )
                if (dropdownOpen) {
                    TypeDropdown(
                        choices = choices,
                        selected = draft.choice,
                        onPick = ::pickType,
                        onShowAll = {
                            dropdownOpen = false
                            dialogOpen = true
                        },
                        onDismiss = { dropdownOpen = false },
                    )
                }
            }
            FilledTonalButton(
                onClick = { state.confirmAdding() },
                enabled = draft.isReady,
                contentPadding = PaddingValues(horizontal = PropertiesMetrics.TonalButtonPadding),
                modifier = Modifier.height(PropertiesMetrics.AddFieldHeight).focusRequester(addFocus).testTag(PropertiesTestTags.ADD_CONFIRM),
            ) { Text("Add") }
            SmallIconButton(
                icon = PropertySymbols.Close,
                contentDescription = "Cancel",
                onClick = state::cancelAdding,
                size = PropertiesMetrics.CancelButton,
                iconSize = PropertiesMetrics.MoreIcon,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag(PropertiesTestTags.ADD_CANCEL),
            )
        }
    }
    if (dialogOpen) {
        ChooseTypeDialog(choices = choices, selected = draft.choice, onPick = ::pickType, onDismiss = { dialogOpen = false })
    }
}

/** A compact filled field's container: `surfaceContainerHighest`, 4 dp top corners, 1 dp indicator (2 dp `primary` when active). */
@Composable
internal fun Modifier.compactFilledField(active: Boolean, hovered: Boolean = false, isError: Boolean = false): Modifier {
    val colorScheme = MaterialTheme.colorScheme
    val container = if (hovered) colorScheme.onSurface.copy(alpha = 0.08f).compositeOver(colorScheme.surfaceContainerHighest) else colorScheme.surfaceContainerHighest
    return background(container, RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp))
        .bottomIndicator(
            if (active) PropertiesMetrics.AddFieldFocusedIndicator else PropertiesMetrics.AddFieldIndicator,
            when {
                isError -> colorScheme.error
                active -> colorScheme.primary
                else -> colorScheme.onSurfaceVariant
            },
        )
}

/** The name field; while typing, a menu offers `Create “…”` and names used on other pages (B5). */
@Composable
private fun NameField(
    state: AddPropertyController,
    draft: AddPropertyDraft,
    focusRequester: FocusRequester,
    suggestionsOpen: Boolean,
    onSuggestionsOpenChange: (Boolean) -> Unit,
    choices: List<TypeChoice>,
    onNameChosen: () -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    var suggestions by remember { mutableStateOf(emptyList<NameSuggestion>()) }
    var highlighted by remember { mutableIntStateOf(0) }
    LaunchedEffect(draft) {
        var first = true
        snapshotFlow { draft.name.text.toString() }.collectLatest { text ->
            suggestions = state.nameSuggestions(text.trim())
            highlighted = 0
            if (!first) onSuggestionsOpenChange(text.isNotBlank() || suggestions.isNotEmpty())
            first = false
        }
    }
    val query = draft.name.text.toString().trim()
    val showCreate = query.isNotEmpty() && suggestions.none { it.name == query }
    val entryCount = (if (showCreate) 1 else 0) + suggestions.size
    fun pick(index: Int) {
        val suggestion = suggestions.getOrNull(index - if (showCreate) 1 else 0)
        if (suggestion != null) {
            draft.name.setTextAndPlaceCursorAtEnd(suggestion.name)
            // A used name preselects its usual type (still changeable).
            if (draft.choice == null) {
                draft.choice = suggestion.usualType
                draft.suggestedType = suggestion.usualValueType
            }
        }
        onNameChosen()
    }
    Box {
        BasicTextField(
            state = draft.name,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = colorScheme.onSurface),
            cursorBrush = SolidColor(colorScheme.primary),
            lineLimits = TextFieldLineLimits.SingleLine,
            interactionSource = interactionSource,
            modifier = Modifier
                .fillMaxWidth()
                .height(PropertiesMetrics.AddFieldHeight)
                .focusRequester(focusRequester)
                .testTag(PropertiesTestTags.ADD_NAME)
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.DirectionDown -> if (suggestionsOpen && entryCount > 0) {
                            highlighted = (highlighted + 1).coerceAtMost(entryCount - 1)
                            true
                        } else false
                        Key.DirectionUp -> if (suggestionsOpen && entryCount > 0) {
                            highlighted = (highlighted - 1).coerceAtLeast(0)
                            true
                        } else false
                        Key.Enter, Key.NumPadEnter -> {
                            when {
                                suggestionsOpen && entryCount > 0 && !(highlighted == 0 && showCreate && draft.isReady) -> pick(highlighted)
                                draft.isReady -> state.confirmAdding()
                                else -> onNameChosen()
                            }
                            true
                        }
                        else -> false
                    }
                },
            decorator = { innerTextField ->
                Box(
                    Modifier.fillMaxWidth().compactFilledField(active = focused).padding(horizontal = PropertiesMetrics.AddFieldPadding),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (draft.name.text.isEmpty()) Text("Property name", style = MaterialTheme.typography.bodyMedium, color = colorScheme.onSurfaceVariant)
                    innerTextField()
                }
            },
        )
        if (suggestionsOpen && focused && entryCount > 0) {
            val gap = with(LocalDensity.current) { PropertiesMetrics.PopupGap.roundToPx() }
            Popup(
                popupPositionProvider = remember(gap) { BelowAnchorWithGap(gap) },
                onDismissRequest = { onSuggestionsOpenChange(false) },
                properties = PopupProperties(focusable = false),
            ) {
                HikiMenuContent(arrowKeysMoveFocus = false) {
                    if (showCreate) {
                        group {
                            item(
                                "Create “$query”",
                                leadingIcon = { Icon(PropertySymbols.Add, null) },
                                highlighted = highlighted == 0,
                                onClick = { pick(0) },
                            )
                        }
                    }
                    if (suggestions.isNotEmpty()) {
                        group(label = "Used elsewhere") {
                            suggestions.forEachIndexed { index, suggestion ->
                                val entryIndex = index + if (showCreate) 1 else 0
                                item(
                                    suggestion.name,
                                    leadingIcon = { Icon(PropertySymbols.History, null) },
                                    trailingText = choices.firstOrNull { it.key == suggestion.usualType }?.label,
                                    highlighted = highlighted == entryIndex,
                                    onClick = { pick(entryIndex) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * The required type field: a filled dropdown field, 40 dp, at least 140 dp; empty shows "Type*" with `category`,
 * filled the chosen type's icon and name; `arrow_drop_down` turns 180° while open (fast spatial).
 */
@Composable
internal fun TypeField(
    choice: TypeChoice?,
    open: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    testTag: String = PropertiesTestTags.ADD_TYPE_FIELD,
) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    // A click focuses the field too; only keyboard focus (or the open menu) shows the active indicator.
    val focused = focusVisible(interactionSource)
    val rotation by animateFloatAsState(
        if (open) 180f else 0f,
        if (LocalReducedMotion.current) snap() else MaterialTheme.motionScheme.fastSpatialSpec(),
    )
    Row(
        modifier
            .height(PropertiesMetrics.AddFieldHeight)
            .compactFilledField(active = open || focused, hovered = hovered)
            .focusIndicatorSemantics(focused)
            .hoverable(interactionSource)
            .clickable(interactionSource, indication = null, role = Role.DropdownList, onClickLabel = "Choose a type", onClick = onClick)
            .padding(start = PropertiesMetrics.AddFieldPadding, end = PropertiesMetrics.TypeFieldPaddingEnd)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PropertiesMetrics.AddRowGap),
    ) {
        Icon(choice?.icon?.vector() ?: PropertySymbols.Category, null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(PropertiesMetrics.TypeFieldIcon))
        Text(
            choice?.label ?: "Type*",
            style = MaterialTheme.typography.bodyMedium,
            color = if (choice == null) colorScheme.onSurfaceVariant else colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Icon(
            PropertySymbols.ArrowDropDown,
            null,
            tint = colorScheme.onSurfaceVariant,
            modifier = Modifier.size(PropertiesMetrics.TypeFieldIcon).graphicsLayer { rotationZ = rotation },
        )
    }
}

/**
 * The type dropdown (spec "Type dropdown"): three menu groups, the search field, the ranked list (five rows visible,
 * scrolling with the search overlay's scrollbar) and "Show all types". ↑/↓ move (onto "Show all types" too), Enter
 * picks, Esc closes. Menu values are the app's menu component's (48 dp items, 280 dp at most; user decision).
 */
@Composable
internal fun TypeDropdown(
    choices: List<TypeChoice>,
    selected: TypeChoiceKey?,
    onPick: (TypeChoiceKey) -> Unit,
    onShowAll: () -> Unit,
    onDismiss: () -> Unit,
    inPopup: Boolean = true,
) {
    val content = @Composable { TypeDropdownContent(choices, selected, onPick, onShowAll, onDismiss) }
    if (!inPopup) {
        content()
        return
    }
    val gap = with(LocalDensity.current) { PropertiesMetrics.PopupGap.roundToPx() }
    Popup(
        popupPositionProvider = remember(gap) { BelowAnchorWithGap(gap) },
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) { content() }
}

@Composable
private fun TypeDropdownContent(
    choices: List<TypeChoice>,
    selected: TypeChoiceKey?,
    onPick: (TypeChoiceKey) -> Unit,
    onShowAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    val searchState = rememberTextFieldState()
    val query = searchState.text.toString().trim()
    val matches = remember(choices, query) { choices.filter { it.matches(query) } }
    // The active entry: an index into [matches], or matches.size for "Show all types". The first match is active.
    var active by remember(query) { mutableIntStateOf(0) }
    val listState = rememberLazyListState()
    LaunchedEffect(active, matches) {
        if (active < matches.size) {
            val visible = listState.layoutInfo.visibleItemsInfo
            val fullyVisible = visible.any { it.index == active && it.offset >= 0 && it.offset + it.size <= listState.layoutInfo.viewportEndOffset }
            if (!fullyVisible) listState.animateScrollToItem((active - PropertiesMetrics.DropdownVisibleRows + 1).coerceAtLeast(0).coerceAtMost(active))
        }
    }
    fun confirm() {
        if (active < matches.size) onPick(matches[active].key) else onShowAll()
    }
    HikiMenuContent(
        arrowKeysMoveFocus = false,
        modifier = Modifier.width(PropertiesMetrics.DropdownWidth).testTag(PropertiesTestTags.TYPE_DROPDOWN),
    ) {
        field { colors ->
            DropdownSearchField(
                searchState = searchState,
                colors = colors,
                onMove = { step -> active = (active + step).coerceIn(0, matches.size) },
                onConfirm = ::confirm,
                onDismiss = onDismiss,
            )
        }
        group {
            custom { colors ->
                val rowHeight = HikiMenuDefaults.ItemHeight
                val visibleRows = matches.size.coerceAtMost(PropertiesMetrics.DropdownVisibleRows)
                if (matches.isEmpty()) {
                    Text(
                        "No type matches “$query”",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.itemText,
                        modifier = Modifier.alpha(0.75f).padding(horizontal = HikiMenuDefaults.ItemHorizontalPadding, vertical = 12.dp),
                    )
                } else {
                    Box(Modifier.fillMaxWidth()) {
                        LazyColumn(
                            state = listState,
                            // A row scrolled to the list's edge is cut with the items' inner corner, inside the group's
                            // padding (as a scrolling HikiMenu's groups and search's results), not a straight edge.
                            modifier = Modifier.fillMaxWidth().height(rowHeight * visibleRows + HikiMenuDefaults.ItemGap * (visibleRows - 1))
                                .clip(RoundedCornerShape(HikiMenuDefaults.ItemInnerCorner)),
                            verticalArrangement = Arrangement.spacedBy(HikiMenuDefaults.ItemGap),
                        ) {
                            itemsIndexed(matches, key = { _, choice -> choice.key.toString() }) { index, choice ->
                                DropdownItem(choice, colors, isSelected = choice.key == selected, isActive = index == active) { onPick(choice.key) }
                            }
                        }
                        // Over the rows only, its thumb 6 dp from the group's edge (the group's 4 dp padding to the right).
                        SearchScrollbar(
                            listState = listState,
                            thumbColor = colors.itemText,
                            trackTopInset = PropertiesMetrics.DropdownScrollbarInset,
                            trackBottomInset = PropertiesMetrics.DropdownScrollbarInset,
                            modifier = Modifier.matchParentSize().offset(x = HikiMenuDefaults.GroupHorizontalPadding),
                        )
                    }
                }
            }
        }
        group {
            item(
                "Show all types",
                leadingIcon = { Icon(PropertySymbols.OpenInFull, null) },
                trailingText = choices.size.toString(),
                highlighted = active == matches.size,
                onClick = onShowAll,
            )
        }
    }
}

@Composable
private fun DropdownItem(choice: TypeChoice, colors: HikiMenuColors, isSelected: Boolean, isActive: Boolean, onClick: () -> Unit) {
    HikiMenuItem(
        text = choice.label,
        onClick = onClick,
        colors = colors,
        leadingIcon = { Icon(choice.icon.vector(), null) },
        trailingText = if (choice.isPrimitive) "Primitive" else "Type",
        selected = isSelected,
        highlighted = isActive,
    )
}

/**
 * A dropdown's search, for a [io.hiki.app.ui.menu.HikiMenuScope.field] segment (no container of its own: the stadium
 * segment is it, [colors] its field colours); focused when it opens.
 */
@Composable
internal fun DropdownSearchField(
    searchState: androidx.compose.foundation.text.input.TextFieldState,
    colors: HikiMenuColors,
    onMove: (Int) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    placeholder: String = "Search types",
    testTag: String = PropertiesTestTags.TYPE_SEARCH,
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        focusRequester.requestFocus()
    }
    BasicTextField(
        state = searchState,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.itemText),
        cursorBrush = SolidColor(colors.itemText),
        lineLimits = TextFieldLineLimits.SingleLine,
        modifier = Modifier
            .fillMaxWidth()
            .height(HikiMenuDefaults.FieldSegmentHeight)
            .focusRequester(focusRequester)
            .testTag(testTag)
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.DirectionDown -> { onMove(1); true }
                    Key.DirectionUp -> { onMove(-1); true }
                    Key.Enter, Key.NumPadEnter -> { onConfirm(); true }
                    Key.Escape -> { onDismiss(); true }
                    else -> false
                }
            },
        decorator = { innerTextField ->
            HikiMenuFieldDecoration(
                colors = colors,
                isEmpty = searchState.text.isEmpty(),
                placeholder = placeholder,
                leadingIcon = PropertySymbols.Search,
                innerTextField = innerTextField,
            )
        },
    )
}
