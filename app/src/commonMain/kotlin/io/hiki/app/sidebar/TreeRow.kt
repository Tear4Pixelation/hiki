package io.hiki.app.sidebar

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.isCtrlPressed as isPointerCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed as isPointerMetaPressed
import androidx.compose.ui.input.pointer.isShiftPressed as isPointerShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.icons.PageIcons
import io.hiki.app.icons.TreeChevron
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuScope
import io.hiki.app.ui.menu.consumeSecondaryPresses

/** State-layer opacities (M3): hover 8 %, focus and press 10 %; trailing buttons press at 12 % (mockup). */
private const val HoverStateLayerAlpha = 0.08f

/** The revealed path's "+N" hidden-subpages count: secondary to the title, still readable (≥ 4.5:1 on both themes). */
private const val HiddenCountAlpha = 0.8f
private const val FocusStateLayerAlpha = 0.10f
private const val PressStateLayerAlpha = 0.10f
private const val TrailingPressStateLayerAlpha = 0.12f

/** M3 focus indicator thickness, drawn inside the segment so the 2 dp row gap does not clip it. */
private val FocusIndicatorThickness = 2.dp

/**
 * One row of the page tree, drawn as a split button (docs/ui-sidebar.md, "Tree row"): the leading
 * segment (icon + title, opens the page) and the trailing segment (extras + chevron).
 *
 * The stock M3 `SplitButtonDefaults.LeadingButton`/`TrailingButton` cannot be used: their minimum
 * sizes, padding and colours are fixed per button size, and they have no notion of the extras that
 * grow out of the trailing segment. This composable reproduces their shape morphing (outer corners
 * fully round, inner corners 4 → 8 → 12 dp) with the tree's own metrics.
 */
@Composable
internal fun TreeRow(
    row: SidebarRow,
    isSelected: Boolean,
    inputKind: InputKind,
    isMenuOpen: Boolean,
    /** Roving tab stop: only one row of the tree takes part in Tab focus traversal. */
    isFocusTarget: Boolean,
    focusRequester: FocusRequester,
    /** Called when the leading segment (the row's focus target) gains or loses focus. */
    onFocusChanged: (isFocused: Boolean) -> Unit,
    onOpen: () -> Unit,
    onToggleExpanded: () -> Unit,
    onAddSubpage: () -> Unit,
    onOpenMenu: () -> Unit,
    onDismissMenu: () -> Unit,
    /** Focus the menu's first item when it opens (it was opened from the keyboard). */
    focusMenuFirstItem: Boolean,
    menuContent: HikiMenuScope.() -> Unit,
    modifier: Modifier = Modifier,
    /** The page is picked in the multiselect: `primaryContainer` and a filled check in place of its icon. */
    isPicked: Boolean = false,
    /** Multiselect is on: no hover extras; on touch, unpicked rows show an empty circle (a tap picks). */
    isSelecting: Boolean = false,
    /** The row is being dragged: it stays in place at 38 %. */
    isDragged: Boolean = false,
    /** The row is the drop target ("Move into …"): 2 dp `primary` outline. */
    isDropTarget: Boolean = false,
    /** "2 of 9 selected" for screen readers while selecting. */
    selectionDescription: String? = null,
    /**
     * A click or tap on the leading segment with the pointer's modifiers (Ctrl/⌘ toggles, Shift picks a range); null:
     * [onOpen].
     */
    onRowClick: ((RowClick) -> Unit)? = null,
    /** "Select" for screen readers (custom action), or null. */
    onSelect: (() -> Unit)? = null,
    /** Drag detection on the leading segment (pointer: press and move; touch: long-press and move). */
    dragModifier: Modifier = Modifier,
    /**
     * A new canvas under this page (docs/canvas.md §1, user 2026-12-05): with it, the row's "+" opens a small menu with
     * New page and New canvas (no second icon on the row: it would cover more of the title); null: "+" adds a page.
     */
    onAddSubcanvas: (() -> Unit)? = null,
) {
    val colorScheme = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val rowHeight = SidebarMetrics.rowHeight(inputKind)
    val fullRadius = rowHeight / 2

    val rowInteraction = remember { MutableInteractionSource() }
    val leadingInteraction = remember { MutableInteractionSource() }
    val trailingHoverInteraction = remember { MutableInteractionSource() }
    val addInteraction = remember { MutableInteractionSource() }
    val moreInteraction = remember { MutableInteractionSource() }
    val chevronInteraction = remember { MutableInteractionSource() }

    val isRowHovered by rowInteraction.collectIsHoveredAsState()
    val isLeadingHovered by leadingInteraction.collectIsHoveredAsState()
    val isLeadingFocused by leadingInteraction.collectIsFocusedAsState()
    val isLeadingPressed by leadingInteraction.collectIsPressedAsState()
    val isTrailingHovered by trailingHoverInteraction.collectIsHoveredAsState()
    val isAddPressed by addInteraction.collectIsPressedAsState()
    val isMorePressed by moreInteraction.collectIsPressedAsState()
    val isChevronPressed by chevronInteraction.collectIsPressedAsState()
    var hasFocusWithin by remember { mutableStateOf(false) }
    // A right-click opens the "More" menu at the pointer: an offset from a zero-size anchor in the leading segment
    // (the trailing segment, the other menu's anchor, widens while the menu is open); the button, a long press and
    // the keyboard open it below the trailing segment.
    var menuPointerOffset by remember { mutableStateOf<IntOffset?>(null) }
    var rowCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var pointerMenuAnchor by remember { mutableStateOf<LayoutCoordinates?>(null) }
    LaunchedEffect(isMenuOpen) { if (!isMenuOpen) menuPointerOffset = null }
    // The "+" menu (New page / New canvas); while open the row's extras stay revealed, like the "More" menu.
    var addMenuOpen by remember { mutableStateOf(false) }
    val currentOnOpenMenu by rememberUpdatedState(onOpenMenu)
    val openMenuBelow = {
        menuPointerOffset = null
        onOpenMenu()
    }

    val appearance = deriveTreeRowAppearance(
        TreeRowState(
            hasChevron = row.hasChevron,
            isExpanded = row.isExpanded,
            isSelected = isSelected,
            isHovered = isRowHovered,
            hasFocusWithin = hasFocusWithin,
            isMenuOpen = isMenuOpen || addMenuOpen,
            inputKind = inputKind,
            isSelecting = isSelecting,
        ),
    )
    // The keyboard modifiers of the last press on the leading segment, read when its click arrives.
    var pressModifiers by remember { mutableStateOf(RowClick.Plain) }
    val currentOnRowClick by rememberUpdatedState(onRowClick)

    // Shape and size: fast spatial spring (spec "Motion").
    val leadingInnerTarget = if (appearance.isSplit) {
        innerCornerRadiusDp(segmentInteraction(isLeadingPressed, isLeadingHovered || isLeadingFocused)).dp
    } else {
        fullRadius
    }
    val trailingInnerTarget = if (appearance.trailingFullyRound) {
        fullRadius
    } else {
        innerCornerRadiusDp(
            segmentInteraction(isAddPressed || isMorePressed || isChevronPressed, isTrailingHovered),
        ).dp
    }
    val leadingInnerRadius by animateDpAsState(leadingInnerTarget, motionScheme.fastSpatialSpec())
    val trailingInnerRadius by animateDpAsState(trailingInnerTarget, motionScheme.fastSpatialSpec())
    val extrasWidth by animateDpAsState(
        if (appearance.extrasRevealed) SidebarMetrics.ExtrasWidth else 0.dp,
        motionScheme.fastSpatialSpec(),
    )
    val segmentGap by animateDpAsState(
        if (appearance.isSplit) SidebarMetrics.SegmentGap else 0.dp,
        motionScheme.fastSpatialSpec(),
    )
    val trailingMinWidth by animateDpAsState(
        if (appearance.trailingFullyRound) rowHeight else 0.dp,
        motionScheme.fastSpatialSpec(),
    )
    val chevronRotation by animateFloatAsState(
        if (row.isExpanded) 180f else 0f,
        motionScheme.fastSpatialSpec(),
    )
    val chevronOffset by animateDpAsState(
        if (appearance.chevronOpticalOffset) SidebarMetrics.ChevronOpticalOffset else 0.dp,
        motionScheme.fastSpatialSpec(),
    )

    // Colours and state layers: fast effects (spec "Motion").
    // A picked row is `primaryContainer`; the open page keeps `secondaryContainer`, so "open" and "picked" never look
    // alike (an open page that is picked shows as picked).
    val selectedContainer = if (isPicked) colorScheme.primaryContainer else colorScheme.secondaryContainer
    val containerColor by animateColorAsState(
        if (isSelected || isPicked) selectedContainer else selectedContainer.copy(alpha = 0f),
        motionScheme.fastEffectsSpec(),
    )
    val contentColor by animateColorAsState(
        when {
            isPicked -> colorScheme.onPrimaryContainer
            isSelected -> colorScheme.onSecondaryContainer
            else -> colorScheme.onSurfaceVariant
        },
        motionScheme.fastEffectsSpec(),
    )
    val stateLayerBase = when {
        isPicked -> colorScheme.onPrimaryContainer
        isSelected -> colorScheme.onSecondaryContainer
        else -> colorScheme.onSurface
    }
    val leadingStateLayerAlpha by animateFloatAsState(
        when {
            isLeadingPressed -> PressStateLayerAlpha
            isLeadingFocused -> FocusStateLayerAlpha
            isLeadingHovered -> HoverStateLayerAlpha
            else -> 0f
        },
        motionScheme.fastEffectsSpec(),
    )

    val leadingShape = RoundedCornerShape(
        topStart = fullRadius,
        bottomStart = fullRadius,
        topEnd = leadingInnerRadius.coerceIn(0.dp, fullRadius),
        bottomEnd = leadingInnerRadius.coerceIn(0.dp, fullRadius),
    )
    val trailingShape = RoundedCornerShape(
        topStart = trailingInnerRadius.coerceIn(0.dp, fullRadius),
        bottomStart = trailingInnerRadius.coerceIn(0.dp, fullRadius),
        topEnd = fullRadius,
        bottomEnd = fullRadius,
    )

    val levelDescription = "level ${row.depth + 1}"
    val treeStateText = when {
        !row.hasChevron -> levelDescription
        row.isExpanded -> "expanded, $levelDescription"
        row.revealsActivePath && row.hiddenChildCount > 0 ->
            "collapsed, ${row.hiddenChildCount} ${if (row.hiddenChildCount == 1) "subpage" else "subpages"} hidden, $levelDescription"
        else -> "collapsed, $levelDescription"
    }
    // "Handbook, selected, 2 of 9 selected" (mockup 1.5).
    val stateText = if (selectionDescription != null) {
        "${if (isPicked) "selected" else "not selected"}, $selectionDescription, $treeStateText"
    } else {
        treeStateText
    }

    CompositionLocalProvider(LocalContentColor provides contentColor) {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .graphicsLayer { alpha = if (isDragged) 0.38f else 1f }
                .padding(
                    start = SidebarMetrics.IndentPerLevel * row.depth,
                    top = SidebarMetrics.RowVerticalMargin,
                    bottom = SidebarMetrics.RowVerticalMargin,
                )
                .height(rowHeight)
                .hoverable(rowInteraction)
                .onGloballyPositioned { rowCoordinates = it }
                .pointerInput(Unit) {
                    consumeSecondaryPresses { position ->
                        val row = rowCoordinates?.takeIf { it.isAttached }
                        val anchor = pointerMenuAnchor?.takeIf { it.isAttached }
                        menuPointerOffset = if (row != null && anchor != null) anchor.localPositionOf(row, position).round() else null
                        currentOnOpenMenu()
                    }
                }
                .onFocusChanged { hasFocusWithin = it.hasFocus },
        ) {
            // Leading segment: icon + title. Click/tap opens the page.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .dropTargetOutline(isDropTarget, leadingShape)
                    .clip(leadingShape)
                    .background(containerColor)
                    .background(stateLayerBase.copy(alpha = leadingStateLayerAlpha))
                    .then(
                        if (isLeadingFocused) {
                            Modifier.border(FocusIndicatorThickness, colorScheme.secondary, leadingShape)
                        } else {
                            Modifier
                        },
                    )
                    .focusRequester(focusRequester)
                    .focusProperties { canFocus = isFocusTarget }
                    .onFocusChanged { onFocusChanged(it.isFocused) }
                    .semantics {
                        selected = isSelected || isPicked
                        stateDescription = stateText
                        if (row.hasChevron) {
                            if (row.isExpanded) {
                                collapse { onToggleExpanded(); true }
                            } else {
                                expand { onToggleExpanded(); true }
                            }
                        }
                        customActions = listOfNotNull(
                            CustomAccessibilityAction("Add subpage") { onAddSubpage(); true },
                            CustomAccessibilityAction("More options") { openMenuBelow(); true },
                            onSelect?.let { select -> CustomAccessibilityAction(if (isPicked) "Unselect" else "Select") { select(); true } },
                        )
                    }
                    .pointerInput(Unit) {
                        // Notes Ctrl/⌘/Shift at the press, without consuming it: the click below decides with them.
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            val keys = currentEvent.keyboardModifiers
                            val toggle = keys.isPointerCtrlPressed || keys.isPointerMetaPressed
                            pressModifiers = when {
                                keys.isPointerShiftPressed && toggle -> RowClick.AddRange
                                keys.isPointerShiftPressed -> RowClick.Range
                                toggle -> RowClick.Toggle
                                else -> RowClick.Plain
                            }
                        }
                    }
                    .then(dragModifier)
                    .combinedClickable(
                        interactionSource = leadingInteraction,
                        indication = null,
                        role = Role.Button,
                        onClickLabel = if (isSelecting && inputKind == InputKind.Touch) (if (isPicked) "Unselect" else "Select") else "Open",
                        onLongClickLabel = if (inputKind == InputKind.Touch) "More options" else null,
                        onLongClick = if (inputKind == InputKind.Touch) openMenuBelow else null,
                        onClick = {
                            val click = pressModifiers
                            pressModifiers = RowClick.Plain
                            val handler = currentOnRowClick
                            if (handler != null) handler(click) else onOpen()
                        },
                    )
                    .padding(start = SidebarMetrics.LeadingPaddingStart, end = SidebarMetrics.LeadingPaddingEnd),
            ) {
                Box(Modifier.onGloballyPositioned { pointerMenuAnchor = it }) {
                    HikiMenu(
                        expanded = isMenuOpen && menuPointerOffset != null,
                        onDismissRequest = onDismissMenu,
                        offset = menuPointerOffset,
                        content = menuContent,
                    )
                }
                Icon(
                    imageVector = when {
                        isPicked -> MaterialSymbols.CheckCircleFilled
                        isSelecting && inputKind == InputKind.Touch -> MaterialSymbols.RadioButtonUnchecked
                        else -> PageIcons.forKey(row.iconKey, filled = isSelected)
                    },
                    contentDescription = null,
                    modifier = Modifier.size(SidebarMetrics.PageIconSize),
                )
                Spacer(Modifier.width(SidebarMetrics.PageIconLabelGap))
                Text(
                    text = row.title,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                // The revealed path: a collapsed ancestor of the open page shows only the child on the path; "+N" says
                // how many of its subpages stay hidden (the state description says it for screen readers).
                if (row.revealsActivePath && row.hiddenChildCount > 0) {
                    Text(
                        text = "+${row.hiddenChildCount}",
                        style = MaterialTheme.typography.labelSmall,
                        color = LocalContentColor.current.copy(alpha = HiddenCountAlpha),
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .padding(start = SidebarMetrics.PageIconLabelGap)
                            .clearAndSetSemantics { },
                    )
                }
            }

            Spacer(Modifier.width(segmentGap.coerceAtLeast(0.dp)))

            // Trailing segment: extras (revealed) + chevron. Also anchors the "More" menu.
            Box {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                    modifier = Modifier
                        .fillMaxHeight()
                        .widthIn(min = trailingMinWidth.coerceAtLeast(0.dp))
                        .clip(trailingShape)
                        .background(containerColor)
                        .hoverable(trailingHoverInteraction)
                        .padding(
                            horizontal = if (appearance.isSplit) SidebarMetrics.TrailingSegmentPadding else 0.dp,
                        ),
                ) {
                    Box(
                        modifier = Modifier
                            .width(extrasWidth.coerceAtLeast(0.dp))
                            .clipToBounds()
                            .then(
                                // Hidden extras are reachable through the row's custom actions instead.
                                if (appearance.extrasRevealed) Modifier else Modifier.clearAndSetSemantics { },
                            ),
                    ) {
                        Row(Modifier.wrapContentWidth(Alignment.Start, unbounded = true)) {
                            Box {
                                TrailingIconButton(
                                    icon = MaterialSymbols.Add,
                                    contentDescription = "Add subpage",
                                    interactionSource = addInteraction,
                                    onClick = if (onAddSubcanvas != null) ({ addMenuOpen = true }) else onAddSubpage,
                                    modifier = Modifier.testTag("tree-row-add"),
                                )
                                if (onAddSubcanvas != null) {
                                    HikiMenu(expanded = addMenuOpen, onDismissRequest = { addMenuOpen = false }, focusFirstItem = false) {
                                        group {
                                            item(
                                                text = "New page",
                                                onClick = {
                                                    addMenuOpen = false
                                                    onAddSubpage()
                                                },
                                                leadingIcon = { Icon(io.hiki.app.icons.EditorSymbols.NoteAdd, contentDescription = null, modifier = Modifier.size(io.hiki.app.ui.menu.HikiMenuDefaults.IconSize)) },
                                                modifier = Modifier.testTag("tree-row-add-page"),
                                            )
                                            item(
                                                text = "New canvas",
                                                onClick = {
                                                    addMenuOpen = false
                                                    onAddSubcanvas()
                                                },
                                                leadingIcon = { Icon(io.hiki.app.icons.CanvasSymbols.DashboardCustomize, contentDescription = null, modifier = Modifier.size(io.hiki.app.ui.menu.HikiMenuDefaults.IconSize)) },
                                                modifier = Modifier.testTag("tree-row-add-canvas"),
                                            )
                                        }
                                    }
                                }
                            }
                            TrailingIconButton(
                                icon = MaterialSymbols.MoreHoriz,
                                contentDescription = "More options",
                                interactionSource = moreInteraction,
                                onClick = openMenuBelow,
                            )
                        }
                    }
                    if (row.hasChevron) {
                        TrailingIconButton(
                            icon = TreeChevron,
                            contentDescription = if (row.isExpanded) "Collapse" else "Expand",
                            interactionSource = chevronInteraction,
                            onClick = onToggleExpanded,
                            modifier = Modifier.offset(x = chevronOffset),
                            iconModifier = Modifier.graphicsLayer { rotationZ = chevronRotation },
                        )
                    }
                }
                HikiMenu(
                    expanded = isMenuOpen && menuPointerOffset == null,
                    onDismissRequest = onDismissMenu,
                    focusFirstItem = focusMenuFirstItem,
                    content = menuContent,
                )
            }
        }
    }
}

/** What a click on a row's leading segment asks for (the pointer's modifiers at the press). */
enum class RowClick {
    /** Open the page (on touch while selecting: pick or unpick it). */
    Plain,

    /** Ctrl/⌘-click: pick or unpick the row. */
    Toggle,

    /** Shift-click: the visible rows from the anchor replace the selection. */
    Range,

    /** Ctrl/⌘+Shift-click: the range is added. */
    AddRange,
}

/**
 * A 32 dp button in the trailing segment with a circular 28 dp state layer (inset, so it has padding).
 * Not a keyboard focus stop: the tree's keyboard model covers these actions (→/←, Shift+F10).
 */
@Composable
private fun TrailingIconButton(
    icon: ImageVector,
    contentDescription: String,
    interactionSource: MutableInteractionSource,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    iconModifier: Modifier = Modifier,
) {
    val motionScheme = MaterialTheme.motionScheme
    val isHovered by interactionSource.collectIsHoveredAsState()
    val isPressed by interactionSource.collectIsPressedAsState()
    val contentColor = LocalContentColor.current
    val hoverColor = MaterialTheme.colorScheme.onSurface
    val stateLayerColor by animateColorAsState(
        when {
            isPressed -> contentColor.copy(alpha = TrailingPressStateLayerAlpha)
            isHovered -> hoverColor.copy(alpha = HoverStateLayerAlpha)
            else -> hoverColor.copy(alpha = 0f)
        },
        motionScheme.fastEffectsSpec(),
    )
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(SidebarMetrics.TrailingButtonSize)
            .focusProperties { canFocus = false }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { this.contentDescription = contentDescription },
    ) {
        Box(
            Modifier
                .size(SidebarMetrics.TrailingStateLayerSize)
                .background(stateLayerColor, CircleShape),
        )
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = iconModifier.size(SidebarMetrics.TrailingIconSize),
        )
    }
}
