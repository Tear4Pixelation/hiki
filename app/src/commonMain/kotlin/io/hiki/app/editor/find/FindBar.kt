package io.hiki.app.editor.find

import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.graphics.Color
import io.hiki.app.platform.rebindLostTextInput
import io.hiki.app.platform.StaleCaretRepair
import io.hiki.app.platform.typeHeldKeys
import io.hiki.app.platform.awaitTextInput
import io.hiki.app.platform.primaryInputKind
import io.hiki.app.platform.textInputHasDomFocus
import io.hiki.app.sidebar.InputKind
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.editor.BarButton
import io.hiki.app.editor.BarIconButton
import io.hiki.app.editor.SegmentCorners
import io.hiki.app.editor.ToolbarSegment
import io.hiki.app.editor.menuIcon
import io.hiki.app.icons.FindSymbols
import io.hiki.app.ui.menu.HikiColorStyle
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuPlacement
import io.hiki.app.ui.menu.LocalHikiColorStyle
import io.hiki.core.find.FindMatcher
import io.hiki.core.find.FindResult
import io.hiki.core.find.FindScope
import io.hiki.core.find.NotReplaceableReason

/*
 * The in-page find & replace bar (docs/ui-find-replace.md §2, approved mockup mockups/find-replace.html): joined M3
 * Expressive floating toolbars built from the formatting bar's segment and button ([ToolbarSegment], [BarButton]),
 * docked bottom-centre of the content area by the page editor. Wide: search · tools · chevron, the replace row below.
 * Compact (§2.2, [FindBarLayout]): search row, tools + chevron row, replace row. All state is [FindBarState] / the core's
 * [FindReplaceState].
 */

const val FIND_BAR_TAG = "find-bar"
const val FIND_FIELD_TAG = "find-field"
const val REPLACE_FIELD_TAG = "replace-field"
const val FIND_COUNT_TAG = "find-count"

private val SegmentGap = FindBarLayout.SegmentGap
private val ButtonSize = FindBarLayout.ButtonSize

/**
 * The bar at [contentWidth] (the content area's width; the bar keeps 16 dp to both edges). [searchRowOnly]: touch while
 * a block is edited (§8): only the search row, above the formatting bar. [onReplaceAll] runs Replace all (the editor
 * shows the snackbar).
 */
@Composable
internal fun FindBar(
    state: FindBarState,
    contentWidth: Dp,
    searchRowOnly: Boolean,
    onReplaceAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val find = state.find
    val labelStyle = MaterialTheme.typography.labelLarge
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val widths = remember(labelStyle, density) {
        fun width(text: String) = with(density) { textMeasurer.measure(text, labelStyle).size.width.toDp() }
        FindBarLayout.widths(chevronLabel = width("Replace"), replaceButtonLabel = width("Replace"), replaceAllButtonLabel = width("All"))
    }
    val mode = FindBarLayout.choose(contentWidth, widths)
    val isApple = remember { io.hiki.app.platform.isApplePlatform() }
    val focusManager = LocalFocusManager.current

    // Keys of the whole bar (§1): Esc closes (a menu first), Alt+C / W / R (⌥⌘ on Apple) toggle, Ctrl+Alt+Enter replaces all.
    fun handleBarKey(event: KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown) return false
        val optionModifier = event.isAltPressed && !event.isCtrlPressed && (event.isMetaPressed == isApple) && !event.isShiftPressed
        when {
            event.key == Key.Escape -> {
                if (state.scopeMenuOpen) state.scopeMenuOpen = false else state.close()
                return true
            }
            optionModifier && event.key == Key.C -> state.options { toggleMatchCase() }
            optionModifier && event.key == Key.W -> state.options { toggleWholeWord() }
            optionModifier && event.key == Key.R -> state.options { toggleRegex() }
            (event.key == Key.Enter || event.key == Key.NumPadEnter) && event.isAltPressed && (if (isApple) event.isMetaPressed else event.isCtrlPressed) -> {
                if (find.canReplace && find.expanded) onReplaceAll()
            }
            event.key == Key.Tab -> {
                focusManager.moveFocus(if (event.isShiftPressed) FocusDirection.Previous else FocusDirection.Next)
            }
            else -> return false
        }
        return true
    }

    val expanded = find.expanded && !searchRowOnly
    Column(
        modifier = modifier
            // Touch while editing, wide: the search segment alone (§8).
            .width(if (searchRowOnly && mode is FindBarMode.Wide) FindBarLayout.searchSegmentFixed + mode.fieldWidth else mode.barWidth)
            .testTag(FIND_BAR_TAG)
            .semantics { paneTitle = "Find in page" }
            .onFocusChanged { focus -> state.hasFocus = focus.hasFocus }
            .onPreviewKeyEvent(::handleBarKey),
    ) {
        when (mode) {
            is FindBarMode.Wide -> {
                if (searchRowOnly) {
                    SearchSegment(state, mode.fieldWidth, compact = false, corners = SegmentCorners(true, true, true, true))
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(SegmentGap)) {
                        SearchSegment(state, mode.fieldWidth, compact = false, corners = SegmentCorners(topStart = true, bottomStart = !expanded))
                        ToolsSegment(state, isApple, SegmentCorners())
                        ChevronSegment(state, isApple, SegmentCorners(topEnd = true, bottomEnd = !expanded))
                    }
                }
                ReplaceRow(state, expanded, compact = false, labels = true, isApple = isApple, onReplaceAll = onReplaceAll)
            }
            is FindBarMode.Compact -> {
                SearchSegment(state, fieldWidth = null, compact = true, corners = SegmentCorners(topStart = true, topEnd = true, bottomEnd = searchRowOnly, bottomStart = searchRowOnly))
                if (!searchRowOnly) {
                    Spacer(Modifier.height(SegmentGap))
                    Row(horizontalArrangement = Arrangement.spacedBy(SegmentGap)) {
                        ToolsSegment(state, isApple, SegmentCorners(bottomStart = !expanded))
                        CompactChevronSegment(state, isApple, showLabel = mode.chevronLabel, corners = SegmentCorners(bottomEnd = !expanded), modifier = Modifier.weight(1f))
                    }
                }
                ReplaceRow(state, expanded, compact = true, labels = mode.replaceLabels, isApple = isApple, onReplaceAll = onReplaceAll)
            }
        }
    }
}

/** Row 1's search segment: ⌕ (wide) or ← (compact, closes), the find field, the count, previous / next. */
@Composable
private fun SearchSegment(state: FindBarState, fieldWidth: Dp?, compact: Boolean, corners: SegmentCorners) {
    val find = state.find
    val errorMessage = find.errorMessage
    val hasMatches = find.matches.isNotEmpty()
    Box {
        ToolbarSegment(corners, modifier = if (fieldWidth == null) Modifier.fillMaxWidth() else Modifier) {
            if (compact) {
                BarIconButton(FindSymbols.ArrowBack, "Close", enabled = true, onClick = { state.close() })
            } else {
                Box(Modifier.size(ButtonSize), contentAlignment = Alignment.Center) {
                    Icon(FindSymbols.Search, contentDescription = null, modifier = Modifier.size(20.dp))
                }
            }
            FindTextField(
                field = state.findField,
                placeholder = "Find",
                tag = FIND_FIELD_TAG,
                invalid = errorMessage != null,
                focusField = FindField.Find,
                state = state,
                onTextChanged = state::onQueryTextChanged,
                onKey = { event -> handleFindFieldKey(state, event) },
                modifier = if (fieldWidth != null) Modifier.width(fieldWidth) else Modifier.weight(1f),
            )
            CountLabel(state, compact)
            BarIconButton(FindSymbols.KeyboardArrowUp, "Previous match", enabled = hasMatches, shortcut = "Shift+Enter", onClick = state::previous)
            BarIconButton(FindSymbols.KeyboardArrowDown, "Next match", enabled = hasMatches, shortcut = "Enter", onClick = state::next)
        }
        // Invalid regex (§2.4): a plain tooltip above the search segment while the error lasts.
        if (errorMessage != null && find.isOpen) ErrorTooltip(errorMessage)
    }
}

@Composable
private fun RowScope.CountLabel(state: FindBarState, compact: Boolean) {
    val find = state.find
    val text = if (compact) compactCount(find) else find.countLabel
    val isError = find.result is FindResult.InvalidPattern || find.result == FindResult.TooSlow
    val contentColor = LocalContentColor.current
    // The count, and the current match's line (§9: matches are announced with their line, screen readers only).
    val currentLine = find.current?.let(find::lineOf)
    val announced = find.errorMessage?.let { "Invalid regular expression: $it" }
        ?: listOfNotNull(find.countLabel, currentLine).joinToString(": ")
    val label = @Composable {
        Text(
            text = text.orEmpty(),
            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
            color = if (isError) MaterialTheme.colorScheme.error else contentColor.copy(alpha = 0.8f),
            textAlign = TextAlign.End,
            maxLines = 1,
            modifier = Modifier
                .width(if (compact) FindBarLayout.CompactCountWidth else FindBarLayout.CountWidth)
                .padding(end = 4.dp)
                .testTag(FIND_COUNT_TAG)
                .semantics { liveRegion = LiveRegionMode.Polite; contentDescription = announced },
        )
    }
    if (find.scope.isDefault || text == null) {
        label()
    } else {
        PlainTooltipAbove("Search in: changed", content = label)
    }
}

/** The compact count (§2.2): "3/17", "0/0", "Invalid". */
private fun compactCount(find: FindReplaceState): String? = when (val result = find.result) {
    FindResult.Empty -> null
    is FindResult.InvalidPattern -> "Invalid"
    FindResult.TooSlow -> "Invalid"
    is FindResult.Found -> {
        val total = result.matches.size
        when {
            total == 0 -> "0/0"
            total > FindMatcher.DISPLAY_CAP || !result.complete -> "${find.currentIndex + 1}/10k+"
            else -> "${find.currentIndex + 1}/$total"
        }
    }
}

/** Enter / Shift+Enter step (§1); while "Search in" is open the field drives its highlight (↑/↓, Enter / Space toggle). */
private fun handleFindFieldKey(state: FindBarState, event: KeyEvent): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    if (state.scopeMenuOpen) {
        val count = SCOPE_ITEM_COUNT
        when (event.key) {
            Key.DirectionDown -> state.scopeMenuHighlight = (state.scopeMenuHighlight + 1).mod(count)
            Key.DirectionUp -> state.scopeMenuHighlight = (state.scopeMenuHighlight - 1).mod(count)
            Key.Enter, Key.NumPadEnter, Key.Spacebar -> if (state.scopeMenuHighlight >= 0) activateScopeItem(state, state.scopeMenuHighlight) else return false
            else -> return false
        }
        return true
    }
    val isEnter = event.key == Key.Enter || event.key == Key.NumPadEnter
    if (!isEnter || event.isAltPressed || event.isCtrlPressed || event.isMetaPressed) return false
    if (event.isShiftPressed) state.previous() else state.next()
    return true
}

/** The tools segment: Match case, Whole word, Regex and ⋮ "Search in". */
@Composable
private fun ToolsSegment(state: FindBarState, isApple: Boolean, corners: SegmentCorners) {
    val query = state.find.query
    fun optionShortcut(letter: String) = if (isApple) "⌥⌘$letter" else "Alt+$letter"
    ToolbarSegment(corners) {
        BarIconButton(FindSymbols.MatchCase, "Match case", enabled = true, selected = query.matchCase, shortcut = optionShortcut("C"), focusable = true, onClick = { state.options { toggleMatchCase() } })
        BarIconButton(FindSymbols.MatchWord, "Whole word", enabled = true, selected = query.wholeWord, shortcut = optionShortcut("W"), focusable = true, onClick = { state.options { toggleWholeWord() } })
        BarIconButton(FindSymbols.RegularExpression, "Regex", enabled = true, selected = query.regex, shortcut = optionShortcut("R"), focusable = true, onClick = { state.options { toggleRegex() } })
        ScopeButton(state)
    }
}

/** ⋮ "Search in" (§3.2): the open state while its menu is up, a 6 dp badge dot while the scope differs from the defaults. */
@Composable
private fun ScopeButton(state: FindBarState) {
    val changed = !state.find.scope.isDefault
    Box {
        BarIconButton(
            icon = FindSymbols.MoreVert,
            tooltip = if (changed) "Search in (changed)" else "Search in",
            enabled = true,
            selected = state.scopeMenuOpen,
            focusable = true,
            onClick = {
                state.scopeMenuHighlight = -1
                state.scopeMenuOpen = true
            },
        )
        if (changed) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 8.dp, end = 8.dp)
                    .size(6.dp)
                    .background(MaterialTheme.colorScheme.error, CircleShape),
            )
        }
        ScopeMenu(state)
    }
}

private class ScopeItem(val label: String, val icon: ImageVector, val isOn: (FindScope) -> Boolean, val toggled: (FindScope) -> FindScope)

private val scopeItems = listOf(
    ScopeItem("Math", FindSymbols.Function, { it.math }, { it.copy(math = !it.math) }),
    ScopeItem("Code blocks", FindSymbols.CodeBlocks, { it.codeBlocks }, { it.copy(codeBlocks = !it.codeBlocks) }),
    ScopeItem("Table cells", FindSymbols.Table, { it.tableCells }, { it.copy(tableCells = !it.tableCells) }),
    ScopeItem("Callouts", FindSymbols.Lightbulb, { it.callouts }, { it.copy(callouts = !it.callouts) }),
    ScopeItem("Link text", FindSymbols.Link, { it.linkText }, { it.copy(linkText = !it.linkText) }),
    ScopeItem("Image captions", FindSymbols.Image, { it.imageCaptions }, { it.copy(imageCaptions = !it.imageCaptions) }),
)
private val embeddedItem = ScopeItem("Embedded blocks", FindSymbols.SelectWindow, { it.embeddedBlocks }, { it.copy(embeddedBlocks = !it.embeddedBlocks) })

/** The page parts, Embedded blocks, Reset to defaults. */
private val SCOPE_ITEM_COUNT = scopeItems.size + 2

private fun activateScopeItem(state: FindBarState, index: Int) {
    val scope = state.find.scope
    val updated = when {
        index < scopeItems.size -> scopeItems[index].toggled(scope)
        index == scopeItems.size -> embeddedItem.toggled(scope)
        else -> FindScope.Default
    }
    state.options { updateScope(updated) }
}

/**
 * The "Search in" menu (§3.2): [HikiMenu], above ⋮ and end-aligned with it; it doesn't take focus from the find field;
 * ticking keeps it open, results update behind it.
 */
@Composable
private fun ScopeMenu(state: FindBarState) {
    val scope = state.find.scope
    HikiMenu(
        expanded = state.scopeMenuOpen,
        onDismissRequest = { state.scopeMenuOpen = false },
        placement = HikiMenuPlacement.AboveEndWithGap,
        focusable = false,
        arrowKeysMoveFocus = false,
    ) {
        group {
            scopeItems.forEachIndexed { index, item ->
                val on = item.isOn(scope)
                item(
                    text = item.label,
                    leadingIcon = menuIcon(item.icon),
                    selected = on,
                    trailingIcon = if (on) FindSymbols.Check else null,
                    highlighted = state.scopeMenuHighlight == index,
                    onClick = { activateScopeItem(state, index) },
                )
            }
        }
        group {
            val on = embeddedItem.isOn(scope)
            item(
                text = embeddedItem.label,
                leadingIcon = menuIcon(embeddedItem.icon),
                supportingText = "Replacing edits their pages",
                selected = on,
                trailingIcon = if (on) FindSymbols.Check else null,
                highlighted = state.scopeMenuHighlight == scopeItems.size,
                onClick = { activateScopeItem(state, scopeItems.size) },
            )
        }
        group {
            item(
                text = "Reset to defaults",
                leadingIcon = menuIcon(FindSymbols.RestartAlt),
                enabled = !scope.isDefault,
                highlighted = state.scopeMenuHighlight == scopeItems.size + 1,
                onClick = { activateScopeItem(state, scopeItems.size + 1) },
            )
        }
    }
}

/** The wide chevron segment: expand (rotates when open) and close. */
@Composable
private fun ChevronSegment(state: FindBarState, isApple: Boolean, corners: SegmentCorners) {
    val find = state.find
    val rotation by animateFloatAsState(if (find.expanded) 180f else 0f, MaterialTheme.motionScheme.fastSpatialSpec())
    ToolbarSegment(corners) {
        BarButton(
            tooltip = if (find.canReplace) "Replace" else "You can only view this page",
            shortcut = if (find.canReplace) replaceShortcut(isApple) else null,
            onClick = state::toggleExpanded,
            enabled = find.canReplace,
            focusable = true,
        ) {
            Box(Modifier.width(ButtonSize), contentAlignment = Alignment.Center) {
                Icon(FindSymbols.KeyboardArrowDown, contentDescription = "Replace", modifier = Modifier.rotate(rotation))
            }
        }
        BarIconButton(FindSymbols.Close, "Close", enabled = true, shortcut = "Esc", focusable = true, onClick = { state.close() })
    }
}

/** The compact chevron segment: fills the tools row, "Replace ˅" at its end (the label dropped when it doesn't fit). */
@Composable
private fun CompactChevronSegment(state: FindBarState, isApple: Boolean, showLabel: Boolean, corners: SegmentCorners, modifier: Modifier) {
    val find = state.find
    val rotation by animateFloatAsState(if (find.expanded) 180f else 0f, MaterialTheme.motionScheme.fastSpatialSpec())
    ToolbarSegment(corners, modifier = modifier, horizontalArrangement = Arrangement.End) {
        BarButton(
            tooltip = if (find.canReplace) "Replace" else "You can only view this page",
            shortcut = if (find.canReplace) replaceShortcut(isApple) else null,
            onClick = state::toggleExpanded,
            enabled = find.canReplace,
            focusable = true,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = if (showLabel) Modifier.padding(start = 16.dp, end = 8.dp) else Modifier.width(ButtonSize),
                horizontalArrangement = if (showLabel) Arrangement.spacedBy(4.dp) else Arrangement.Center,
            ) {
                if (showLabel) Text("Replace", style = MaterialTheme.typography.labelLarge)
                Icon(FindSymbols.KeyboardArrowDown, contentDescription = if (showLabel) null else "Replace", modifier = Modifier.rotate(rotation))
            }
        }
    }
}

private fun replaceShortcut(isApple: Boolean) = if (isApple) "⌥⌘F" else "Ctrl+H"

/**
 * Row 2 (wide) or 3 (compact): the replace segment, as wide as the bar. Expanding animates only this row (§2.3): its
 * height 0 → 50 dp (the 2 dp gap and the 48 dp segment) with fastSpatial; the segment fades in with fastEffects once
 * half the height is there. The bar is anchored at its bottom, so row 1 is carried up, not animated.
 */
@Composable
private fun ReplaceRow(state: FindBarState, expanded: Boolean, compact: Boolean, labels: Boolean, isApple: Boolean, onReplaceAll: () -> Unit) {
    val motionScheme = MaterialTheme.motionScheme
    val progress by animateFloatAsState(if (expanded) 1f else 0f, motionScheme.fastSpatialSpec())
    val segmentAlpha by animateFloatAsState(if (expanded && progress >= 0.5f) 1f else 0f, motionScheme.fastEffectsSpec())
    if (!expanded && progress <= 0f && segmentAlpha <= 0f) return
    val settled = expanded && progress >= 1f
    Layout(
        content = {
            Column(Modifier.alpha(segmentAlpha)) {
                Spacer(Modifier.height(SegmentGap))
                ReplaceSegment(state, compact, labels, isApple, onReplaceAll)
            }
        },
        // Clipped only while it grows or shrinks (the clip would cut the segment's shadow at rest).
        modifier = if (settled) Modifier else Modifier.clipToBounds(),
    ) { measurables, constraints ->
        val placeable = measurables.single().measure(constraints.copy(minHeight = 0))
        val height = (placeable.height * progress).toInt().coerceIn(0, placeable.height)
        layout(placeable.width, height) { placeable.place(0, 0) }
    }
}

@Composable
private fun ReplaceSegment(state: FindBarState, compact: Boolean, labels: Boolean, isApple: Boolean, onReplaceAll: () -> Unit) {
    val find = state.find
    val invalid = find.errorMessage != null
    val reason = find.currentNotReplaceable
    val canReplaceOne = find.canReplace && !invalid && find.current != null && reason == null
    val canReplaceAll = find.canReplace && !invalid && find.matches.any { it.replaceable }
    ToolbarSegment(SegmentCorners(bottomStart = true, bottomEnd = true), modifier = Modifier.fillMaxWidth()) {
        Box(Modifier.size(ButtonSize), contentAlignment = Alignment.Center) {
            Icon(FindSymbols.FindReplace, contentDescription = null, modifier = Modifier.size(20.dp))
        }
        FindTextField(
            field = state.replaceField,
            placeholder = "Replace",
            tag = REPLACE_FIELD_TAG,
            invalid = false,
            focusField = FindField.Replace,
            state = state,
            onTextChanged = state::onReplacementChanged,
            onKey = { event ->
                val isEnter = event.type == KeyEventType.KeyDown && (event.key == Key.Enter || event.key == Key.NumPadEnter)
                if (isEnter && !event.isAltPressed && !event.isCtrlPressed && !event.isMetaPressed && !event.isShiftPressed) {
                    if (canReplaceOne) state.replaceCurrent()
                    true
                } else {
                    false
                }
            },
            modifier = Modifier.weight(1f),
        )
        val replaceTooltip = when {
            reason != null && find.current != null -> notReplaceableText(reason)
            else -> "Replace"
        }
        val allShortcut = if (isApple) "⌥⌘Enter" else "Ctrl+Alt+Enter"
        if (labels) {
            val padding = if (compact) 12.dp else 16.dp
            BarButton(replaceTooltip, onClick = state::replaceCurrent, enabled = canReplaceOne, shortcut = "Enter".takeIf { canReplaceOne }, horizontalPadding = padding, focusable = true) {
                Text("Replace", style = MaterialTheme.typography.labelLarge)
            }
            BarButton("Replace all", onClick = onReplaceAll, enabled = canReplaceAll, shortcut = allShortcut, horizontalPadding = padding, focusable = true) {
                Text(if (compact) "All" else "Replace all", style = MaterialTheme.typography.labelLarge)
            }
        } else {
            BarIconButton(FindSymbols.FindReplace, replaceTooltip, enabled = canReplaceOne, shortcut = "Enter".takeIf { canReplaceOne }, focusable = true, onClick = state::replaceCurrent)
            BarIconButton(FindSymbols.DoneAll, "Replace all", enabled = canReplaceAll, shortcut = allShortcut, focusable = true, onClick = onReplaceAll)
        }
    }
}

/** Replace's disabled tooltip (§2.4). */
internal fun notReplaceableText(reason: NotReplaceableReason): String = when (reason) {
    NotReplaceableReason.PageLink -> "Page links show the page's title"
    NotReplaceableReason.Chip -> "Formulas, mentions and dates show computed text"
    NotReplaceableReason.LinkAddress -> "A bare link shows its address: edit the link"
    NotReplaceableReason.LinkEdge -> "The match runs over the edge of a link"
    NotReplaceableReason.Embedded -> "Embedded from another page: edit it there"
    NotReplaceableReason.ReadOnly -> "You can only view this page"
}

/**
 * A field of the bar: no container (the segment is it, M3 search bar), Body Large in the content colour, placeholder at
 * 72 %, the caret `tertiary` (vibrant) or `primary` (standard); [invalid] draws a 2 dp `error` underline (§2.4).
 */
@Composable
private fun FindTextField(
    field: TextFieldState,
    placeholder: String,
    tag: String,
    invalid: Boolean,
    focusField: FindField,
    state: FindBarState,
    onTextChanged: (String) -> Unit,
    onKey: (KeyEvent) -> Boolean,
    modifier: Modifier,
) {
    val contentColor = LocalContentColor.current
    val colorScheme = MaterialTheme.colorScheme
    val caretColor = if (LocalHikiColorStyle.current == HikiColorStyle.Vibrant) colorScheme.tertiary else colorScheme.primary
    val errorColor = colorScheme.error
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val fieldFocused = remember { booleanArrayOf(false) }
    LaunchedEffect(state.focusRequest) {
        if (state.focusRequest > 0 && state.focusRequestField == focusField) {
            // Taking the focus (again, on the web) can move the caret: the kept keys type at the opening selection
            // (the last query selected, so typing replaces it).
            val textAtRequest = field.text.toString()
            val selectionAtRequest = field.selection
            try {
                runCatching { focusRequester.requestFocus() }
                // Web: the session starts a frame or two after the focus, and the field can even hold the focus
                // without one (find review: Ctrl+F after a click in the sidebar); then it is started again.
                awaitTextInput({ fieldFocused[0] }, focusRequester, focusManager)
            } finally {
                // The keys typed meanwhile (held since the request, FindBarState.keyHold), in order: "tues", Ctrl+A,
                // "ship" right after Ctrl+F gives "ship".
                val held = state.keyHold.take()
                if (held.isNotEmpty() && field.text.toString() == textAtRequest) field.edit { selection = selectionAtRequest }
                typeHeldKeys(field, state.keyHold, held)
            }
        }
    }
    // A programmatic select-all (the bar opening with the last query) shows no selection handles with a mouse and a
    // keyboard: they are for touch (find review).
    val selectionColors = LocalTextSelectionColors.current
    val fieldSelectionColors = remember(selectionColors) {
        if (primaryInputKind() == InputKind.Touch) selectionColors else TextSelectionColors(Color.Transparent, selectionColors.backgroundColor)
    }
    LaunchedEffect(field) { snapshotFlow { field.text.toString() }.collect(onTextChanged) }
    val textStyle: TextStyle = MaterialTheme.typography.bodyLarge.copy(color = contentColor)
    CompositionLocalProvider(LocalTextSelectionColors provides fieldSelectionColors) {
    BasicTextField(
        state = field,
        // Fast typing on the web can land a key at an older caret (StaleWebCaret): put back at the field's caret.
        inputTransformation = StaleCaretRepair(field),
        lineLimits = TextFieldLineLimits.SingleLine,
        textStyle = textStyle,
        cursorBrush = SolidColor(caretColor),
        decorator = { innerTextField ->
            Box(Modifier.height(ButtonSize), contentAlignment = Alignment.CenterStart) {
                if (field.text.isEmpty()) {
                    Text(placeholder, style = textStyle.copy(color = contentColor.copy(alpha = 0.72f)), maxLines = 1)
                }
                innerTextField()
            }
        },
        // A lost hidden input (a Compose web selection sync failed) is started again on the next key press.
        modifier = modifier
            .rebindLostTextInput(field)
            .focusRequester(focusRequester)
            .onFocusChanged { focusState -> fieldFocused[0] = focusState.isFocused }
            .testTag(tag)
            .semantics { contentDescription = placeholder }
            .drawBehind {
                if (invalid) {
                    val thickness = 2.dp.toPx()
                    drawLine(errorColor, Offset(0f, size.height - thickness / 2), Offset(size.width, size.height - thickness / 2), strokeWidth = thickness)
                }
            }
            .onPreviewKeyEvent(onKey),
    )
    }
}

/** An M3 plain tooltip above [content] (inverse surface), shown on hover. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlainTooltipAbove(text: String, content: @Composable () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(text) } },
        state = rememberTooltipState(),
    ) { content() }
}

/**
 * The invalid-regex message (§2.4): the M3 plain tooltip's look (inverse surface, Body Small, 4 dp corners), above the
 * search segment and start-aligned with it, shown while the error lasts; never takes focus or input.
 */
@Composable
private fun ErrorTooltip(message: String) {
    val gap = with(LocalDensity.current) { 4.dp.roundToPx() }
    val provider = remember(gap) {
        object : PopupPositionProvider {
            override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
                val x = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.left else anchorBounds.right - popupContentSize.width
                val y = anchorBounds.top - gap - popupContentSize.height
                return IntOffset(x.coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0)), y.coerceAtLeast(0))
            }
        }
    }
    Popup(popupPositionProvider = provider, properties = PopupProperties(focusable = false)) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.inverseOnSurface,
            modifier = Modifier
                .background(MaterialTheme.colorScheme.inverseSurface, RoundedCornerShape(4.dp))
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .widthIn(max = 320.dp),
        )
    }
}
