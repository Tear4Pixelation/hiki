package io.hiki.app.outline

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.commands.commandShortcutLabel
import io.hiki.app.icons.CalloutSymbols
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.platform.isApplePlatform
import io.hiki.app.properties.DropdownSearchField
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuColors
import io.hiki.app.ui.menu.HikiMenuContent
import io.hiki.app.ui.menu.HikiMenuDefaults
import io.hiki.app.ui.menu.HikiMenuItem
import io.hiki.app.ui.menu.HikiMenuPlacement
import io.hiki.core.model.BlockId
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** A click on the Outline button this soon after a press outside dismissed its menu was that same press. */
private val DISMISS_CLICK_WINDOW = 500.milliseconds

/** Test tags of the outline's parts. */
object OutlineTestTags {
    const val MINIMAP = "outline-minimap"
    const val HOVER_PANEL = "outline-hover-panel"
    const val BUTTON = "outline-button"
    const val MENU = "outline-menu"
    const val SEARCH = "outline-search"
    const val TITLE = "outline-title"
    const val SHEET = "outline-sheet"

    fun dash(blockId: BlockId): String = "outline-dash-${blockId.value}"

    fun entry(blockId: BlockId): String = "outline-entry-${blockId.value}"
}

/** The approved mockup's measurements (docs/ui-outline.md §3). */
internal object OutlineMetrics {
    /** Minimap dash widths for H1, H2 and H3; 2 dp high with 1 dp corners, one per 12 dp. */
    val DashWidths = listOf(20.dp, 14.dp, 8.dp)
    val DashHeight = 2.dp
    val DashPitch = 12.dp

    /** With many headings the pitch shrinks down to this; beyond it, neighbouring headings share a dash. */
    val MinDashPitch = 4.dp

    /** The lane's end lies on the top bar's 16 dp end line (the last icon's glyph); 8 dp above and below the dashes. */
    val LaneEndInset = 16.dp
    val LaneVerticalPadding = 8.dp

    /** Pointer room before the dashes: hovering anywhere in it opens the panel. */
    val LaneStartPadding = 16.dp

    /** The minimap shows only with this much free space right of the page column: 16 dp end + 20 dp dash + 24 dp clear. */
    val MinimapNeeds = LaneEndInset + 20.dp + 24.dp

    /** The lane keeps 24 dp from the top and bottom of the page area (it is centred between). */
    val LaneOuterMargin = 24.dp

    /** The menus' width (HikiMenu's maximum), the top-bar menu at most 560 dp high. */
    val MenuWidth = 280.dp
    val MenuMaxHeight = 560.dp

    /** Each level deeper starts 16 dp further in (menus); the phone sheet's rows 16 dp per level too. */
    val LevelIndent = 16.dp

    /** The hover panel closes this long after the pointer left both the lane and the panel. */
    const val HOVER_CLOSE_DELAY_MILLIS = 250L

    /** Phone sheet rows: 48 dp, fully rounded, text at 16 dp from the screen edge (12 dp padding + 4 dp list inset). */
    val SheetRowHeight = 48.dp
    val SheetRowPadding = 12.dp
    val SheetListInset = 4.dp
}

/**
 * How the minimap fits its dashes into the height it has: [pitch] per dash, and for every dash the range of outline
 * entries it stands for (one each while they fit at [OutlineMetrics.MinDashPitch] or more).
 */
internal data class MinimapLayout(val pitch: Dp, val groups: List<IntRange>)

/**
 * [count] dashes in [available] height (the lane without its padding): the full 12 dp pitch when they fit, else the
 * pitch that fits, at least 4 dp; when even that is too tall, as many dashes as fit at 4 dp, each standing for an
 * equal share of neighbouring headings, so the minimap never outgrows the view.
 */
internal fun minimapLayout(count: Int, available: Dp): MinimapLayout {
    if (count <= 0) return MinimapLayout(OutlineMetrics.DashPitch, emptyList())
    val pitch = (available / count).coerceIn(OutlineMetrics.MinDashPitch, OutlineMetrics.DashPitch)
    val rows = if (pitch * count <= available) count else (available / OutlineMetrics.MinDashPitch).toInt().coerceIn(1, count)
    val groups = List(rows) { row -> (row * count / rows) until ((row + 1) * count / rows) }
    return MinimapLayout(pitch, groups)
}

/**
 * The minimap (docs/ui-outline.md §3, wide windows): one dash per heading at the pane's end, H1 20 / H2 14 / H3 8 dp,
 * `outlineVariant`, the current section's in `primary`. Hovering it opens the vibrant menu panel listing the headings
 * over it; picking one jumps. [panelMaxHeight] is the page area's height less 16 dp.
 */
@Composable
internal fun OutlineMinimap(outline: OutlineState, panelMaxHeight: Dp, laneMaxHeight: Dp, modifier: Modifier = Modifier) {
    val entries = outline.entries
    val layout = minimapLayout(entries.size, laneMaxHeight - OutlineMetrics.LaneVerticalPadding * 2)
    val current = outline.current
    val laneHover = remember { MutableInteractionSource() }
    val panelHover = remember { MutableInteractionSource() }
    val laneHovered by laneHover.collectIsHoveredAsState()
    val panelHovered by panelHover.collectIsHoveredAsState()
    var panelOpen by remember { mutableStateOf(false) }
    LaunchedEffect(laneHovered, panelHovered) {
        if (laneHovered || panelHovered) {
            panelOpen = true
        } else if (panelOpen) {
            delay(OutlineMetrics.HOVER_CLOSE_DELAY_MILLIS)
            panelOpen = false
        }
    }
    Box(modifier) {
        Column(
            Modifier
                .hoverable(laneHover)
                .semantics { contentDescription = "Outline" }
                .testTag(OutlineTestTags.MINIMAP)
                .padding(start = OutlineMetrics.LaneStartPadding, top = OutlineMetrics.LaneVerticalPadding, bottom = OutlineMetrics.LaneVerticalPadding),
            horizontalAlignment = Alignment.End,
        ) {
            for (group in layout.groups) {
                // A dash standing for several headings shows the highest level among them and jumps to that heading.
                val shared = entries.subList(group.first, group.last + 1)
                val entry = shared.minBy { it.level }
                val isCurrent = shared.any { it.blockId == current }
                val color by animateColorAsState(
                    if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                    MaterialTheme.motionScheme.fastEffectsSpec(),
                )
                Box(
                    Modifier
                        .size(width = OutlineMetrics.DashWidths.first(), height = layout.pitch)
                        .clickable(interactionSource = null, indication = null, role = Role.Button) { outline.jumpTo(entry) }
                        .testTag(OutlineTestTags.dash(entry.blockId)),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    Box(
                        Modifier
                            .size(width = OutlineMetrics.DashWidths[entry.level - 1], height = OutlineMetrics.DashHeight)
                            .background(color, RoundedCornerShape(OutlineMetrics.DashHeight / 2)),
                    )
                }
            }
        }
        if (panelOpen) {
            Popup(
                popupPositionProvider = remember { OverLanePositionProvider() },
                properties = PopupProperties(focusable = false),
            ) {
                HikiMenuContent(
                    width = OutlineMetrics.MenuWidth,
                    maxHeight = panelMaxHeight,
                    modifier = Modifier.hoverable(panelHover).testTag(OutlineTestTags.HOVER_PANEL),
                ) {
                    group {
                        custom { colors ->
                            Column(verticalArrangement = Arrangement.spacedBy(HikiMenuDefaults.ItemGap)) {
                                entries.forEachIndexed { index, entry ->
                                    OutlineMenuItem(entry, index, entries.size, colors, selected = entry.blockId == current, highlighted = false) {
                                        panelOpen = false
                                        outline.jumpTo(entry)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The hover panel over the lane: its end on the lane's end, its top at the lane's top, kept 8 dp inside the window. */
private class OverLanePositionProvider : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val margin = (windowSize.height / 100).coerceAtLeast(8)
        val positionX = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.right - popupContentSize.width else anchorBounds.left
        val maxY = (windowSize.height - margin - popupContentSize.height).coerceAtLeast(margin)
        return IntOffset(positionX.coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0)), anchorBounds.top.coerceIn(margin, maxY))
    }
}

/** One heading in a menu: H2 and H3 indented, `unfold_more` when it is in a folded callout, the current one selected. */
@Composable
private fun OutlineMenuItem(
    entry: OutlineEntry,
    index: Int,
    count: Int,
    colors: HikiMenuColors,
    selected: Boolean,
    highlighted: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    HikiMenuItem(
        text = entry.text,
        onClick = onClick,
        colors = colors,
        modifier = modifier.testTag(OutlineTestTags.entry(entry.blockId)),
        selected = selected,
        highlighted = highlighted,
        topCorner = if (index == 0) HikiMenuDefaults.ItemEndCorner else HikiMenuDefaults.ItemInnerCorner,
        bottomCorner = if (index == count - 1) HikiMenuDefaults.ItemEndCorner else HikiMenuDefaults.ItemInnerCorner,
        trailingIcon = if (entry.isFolded) CalloutSymbols.UnfoldMore else null,
        indent = OutlineMetrics.LevelIndent * (entry.level - 1),
    )
}

/**
 * The top bar's Outline button (wide windows; docs/ui-outline.md §2): `toc` after Redo, tooltip "Outline (Ctrl+Shift+O)",
 * shown while the page has an outline. It opens the searchable menu, 280 dp, end-aligned with the button's 40 dp
 * visual and 4 dp below it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OutlineTopBarButton(host: PageOutlineHost) {
    val outline = host.outline?.takeIf { it.isShown } ?: return
    val isApple = remember { isApplePlatform() }
    var dismissedAt by remember { mutableStateOf<TimeMark?>(null) }
    Box {
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
            tooltip = { PlainTooltip { Text("Outline (${commandShortcutLabel("O", isApple, shift = true)})") } },
            state = rememberTooltipState(),
        ) {
            // A toggle: a press outside the open menu (on this button too) dismisses it first, so a click right after
            // such a dismissal does not open it again.
            IconButton(
                onClick = {
                    val justDismissed = dismissedAt?.elapsedNow()?.let { it < DISMISS_CLICK_WINDOW } == true
                    dismissedAt = null
                    if (host.isOpen) host.close() else if (!justDismissed) host.open()
                },
                modifier = Modifier.testTag(OutlineTestTags.BUTTON),
            ) {
                Icon(MaterialSymbols.TocSize24, contentDescription = "Outline", modifier = Modifier.size(24.dp))
            }
        }
        // The menu's anchor is the button's 40 dp visual inside its 48 dp target.
        Box(Modifier.matchParentSize().padding(4.dp)) {
            OutlineMenu(
                outline,
                expanded = host.isOpen,
                onDismissRequest = {
                    dismissedAt = TimeSource.Monotonic.markNow()
                    host.close()
                },
                onClose = host::close,
            )
        }
    }
}

/**
 * The searchable menu (vibrant HikiMenu): a "Find a heading" field and the headings, the current one selected. ↑/↓
 * move the highlight (wrapping), Home/End go to the first or last heading while the field is empty, Enter jumps, Esc
 * closes.
 */
@Composable
private fun OutlineMenu(outline: OutlineState, expanded: Boolean, onDismissRequest: () -> Unit, onClose: () -> Unit) {
    if (!expanded) return
    val searchState = rememberTextFieldState()
    val query = searchState.text.toString()
    val entries = outline.entries
    val matches = remember(entries, query) { PageOutline.matching(entries, query) }
    val current = outline.current
    var activeId by remember { mutableStateOf(current) }
    val activeIndex = matches.indexOfFirst { it.blockId == activeId }.takeIf { it >= 0 }
        ?: matches.indexOfFirst { it.blockId == current }.takeIf { it >= 0 }
        ?: 0
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = activeIndex)
    LaunchedEffect(activeIndex, matches) {
        val visible = listState.layoutInfo.visibleItemsInfo
        val fullyVisible = visible.any { it.index == activeIndex && it.offset >= 0 && it.offset + it.size <= listState.layoutInfo.viewportEndOffset }
        if (!fullyVisible && matches.isNotEmpty()) listState.scrollToItem(activeIndex)
    }
    fun pick(entry: OutlineEntry) {
        onClose()
        outline.jumpTo(entry)
    }
    val windowHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
    // The search field segment (56 dp stadium, 2 dp gap) sits above the list.
    val listMaxHeight = min(OutlineMetrics.MenuMaxHeight, windowHeight - 120.dp) - 58.dp
    HikiMenu(
        expanded = true,
        onDismissRequest = onDismissRequest,
        placement = HikiMenuPlacement.BelowEndWithGap,
        width = OutlineMetrics.MenuWidth,
        arrowKeysMoveFocus = false,
        modifier = Modifier.testTag(OutlineTestTags.MENU),
    ) {
        field { colors ->
            Box(
                Modifier.onPreviewKeyEvent { event ->
                    val jumpsToEnd = event.key == Key.MoveHome || event.key == Key.MoveEnd
                    if (event.type != KeyEventType.KeyDown || !jumpsToEnd || query.isNotEmpty() || matches.isEmpty()) return@onPreviewKeyEvent false
                    activeId = (if (event.key == Key.MoveHome) matches.first() else matches.last()).blockId
                    true
                },
            ) {
                DropdownSearchField(
                    searchState = searchState,
                    colors = colors,
                    onMove = { step ->
                        if (matches.isNotEmpty()) activeId = matches[(activeIndex + step + matches.size) % matches.size].blockId
                    },
                    onConfirm = { matches.getOrNull(activeIndex)?.let(::pick) },
                    onDismiss = onClose,
                    placeholder = "Find a heading",
                    testTag = OutlineTestTags.SEARCH,
                )
            }
        }
        group {
            custom { colors ->
                if (matches.isEmpty()) {
                    Text(
                        "No headings match",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.itemText,
                        modifier = Modifier.padding(horizontal = HikiMenuDefaults.ItemHorizontalPadding, vertical = 12.dp),
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxWidth().heightIn(max = listMaxHeight),
                        verticalArrangement = Arrangement.spacedBy(HikiMenuDefaults.ItemGap),
                    ) {
                        itemsIndexed(matches, key = { _, entry -> entry.blockId.value }) { index, entry ->
                            OutlineMenuItem(entry, index, matches.size, colors, selected = entry.blockId == current, highlighted = index == activeIndex) {
                                pick(entry)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * The phone's top-bar title (docs/ui-outline.md §6): with an outline, the page title with ▾ is a button opening the
 * outline's bottom sheet; without, plain text.
 */
@Composable
fun OutlineTitle(title: String, host: PageOutlineHost) {
    if (!host.isShown) {
        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
        return
    }
    Row(
        Modifier
            // The 8 dp padding overhangs the title's place by 4 dp (mockup `.ttl-btn`).
            .offset(x = (-4).dp)
            .height(40.dp)
            .clip(RoundedCornerShape(20.dp))
            .clickable(role = Role.Button, onClickLabel = "Outline") { host.open() }
            .semantics { contentDescription = "Outline: $title" }
            .testTag(OutlineTestTags.TITLE)
            .padding(start = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        Icon(MaterialSymbols.ArrowDropDownSize24, contentDescription = null, modifier = Modifier.size(24.dp))
    }
    OutlineSheet(host)
}

/**
 * The phone's outline: a modal bottom sheet titled "Outline" listing the headings, the current one in
 * `secondaryContainer`. Picking one closes the sheet, then jumps. ↑/↓, Home/End, Enter and Esc work with a keyboard.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OutlineSheet(host: PageOutlineHost) {
    val outline = host.outline ?: return
    if (!host.isOpen) return
    val sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))
    val coroutineScope = rememberCoroutineScope()
    val entries = outline.entries
    val current = outline.current
    val focusRequesters = remember(entries.size) { List(entries.size) { FocusRequester() } }
    var focusedIndex by remember { mutableIntStateOf(-1) }
    fun closeThenJump(entry: OutlineEntry?) {
        coroutineScope.launch { sheetState.hide() }.invokeOnCompletion {
            host.close()
            if (entry != null) outline.jumpTo(entry)
        }
    }
    fun focusRow(index: Int) {
        focusRequesters.getOrNull(index.coerceIn(0, entries.lastIndex))?.requestFocus()
    }
    ModalBottomSheet(
        onDismissRequest = host::close,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.testTag(OutlineTestTags.SHEET),
    ) {
        // The current heading's row takes focus once the sheet's content is laid out.
        LaunchedEffect(Unit) {
            withFrameNanos { }
            focusRow(entries.indexOfFirst { it.blockId == current }.coerceAtLeast(0))
        }
        Text(
            "Outline",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
        )
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(start = OutlineMetrics.SheetListInset, end = OutlineMetrics.SheetListInset, bottom = 16.dp)
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown || entries.isEmpty()) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.DirectionDown -> focusRow(focusedIndex + 1)
                        Key.DirectionUp -> focusRow(focusedIndex - 1)
                        Key.MoveHome -> focusRow(0)
                        Key.MoveEnd -> focusRow(entries.lastIndex)
                        Key.Enter, Key.NumPadEnter -> closeThenJump(entries.getOrNull(focusedIndex) ?: return@onPreviewKeyEvent false)
                        Key.Escape -> closeThenJump(null)
                        else -> return@onPreviewKeyEvent false
                    }
                    true
                },
        ) {
            entries.forEachIndexed { index, entry ->
                SheetRow(
                    entry = entry,
                    isCurrent = entry.blockId == current,
                    modifier = Modifier
                        .focusRequester(focusRequesters[index])
                        .onFocusChanged { state -> if (state.isFocused) focusedIndex = index },
                ) { closeThenJump(entry) }
            }
        }
    }
}

@Composable
private fun SheetRow(entry: OutlineEntry, isCurrent: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val contentColor = when {
        isCurrent -> colorScheme.onSecondaryContainer
        entry.level == 1 -> colorScheme.onSurface
        else -> colorScheme.onSurfaceVariant
    }
    Row(
        modifier
            .fillMaxWidth()
            .height(OutlineMetrics.SheetRowHeight)
            .clip(RoundedCornerShape(OutlineMetrics.SheetRowHeight / 2))
            .background(if (isCurrent) colorScheme.secondaryContainer else colorScheme.secondaryContainer.copy(alpha = 0f))
            .semantics { if (isCurrent) selected = true }
            .clickable(role = Role.Button, onClick = onClick)
            .testTag(OutlineTestTags.entry(entry.blockId))
            .padding(start = OutlineMetrics.SheetRowPadding + OutlineMetrics.LevelIndent * (entry.level - 1), end = OutlineMetrics.SheetRowPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            entry.text,
            style = if (entry.level == 1) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (entry.isFolded) {
            Spacer(Modifier.width(8.dp))
            Icon(CalloutSymbols.UnfoldMore, contentDescription = "In a folded callout", tint = contentColor.copy(alpha = 0.7f), modifier = Modifier.size(18.dp))
        }
    }
}
