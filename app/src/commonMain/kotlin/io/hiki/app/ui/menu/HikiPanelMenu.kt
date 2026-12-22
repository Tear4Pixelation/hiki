package io.hiki.app.ui.menu

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.snap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.ui.ClaimEditorKeys
import io.hiki.app.ui.LocalInputModality
import io.hiki.app.ui.trackInputModality

/*
 * HikiPanelMenu: a [HikiMenu] of two connected panels (ui-share.md §1.10, approved 2026-11-21, Protiki/property-access/):
 * the main panel (the levels) and a side panel that belongs to the main panel's choice (the properties of that level).
 * Same groups, items, colours and keyboard as HikiMenu; only the layout and the group corners are its own.
 *
 *  - Side by side (main 280 dp | side 264 dp, top-aligned, the 2 dp group gap between them); stacked below 600 dp
 *    windows (side under main, both min(320 dp, window − 16 dp) wide).
 *  - Corners, measured from the panels' real heights, never guessed: every corner along the shared edge is the 8 dp
 *    inner corner, the shorter panel's bottom corner on that side included; 16 dp only on free outer corners: the
 *    menu's outer corners, and the taller panel's bottom corner on the shared side (below the shorter panel's end).
 *    Either panel may be the taller one. Stacked: 16 dp on the main panel's top and the side panel's bottom.
 *  - The side panel's content may change while the menu stays open (a level picked): only its height animates (fast
 *    spatial), the menu doesn't enter again. With [side] null only the main panel shows.
 */

/** Sizes of [HikiPanelMenu] (the reference's `.menu.duo`). */
object HikiPanelMenuDefaults {
    val MainWidth = 280.dp
    val SideWidth = 264.dp
    val StackedMaxWidth = 320.dp

    /** Below this window width the panels stack (the 546 dp side-by-side menu can't fit with 8 dp margins). */
    val StackBelowWindowWidth = 600.dp

    /** Kept free at each side of a stacked menu. */
    val StackedWindowMargin = 8.dp
}

/**
 * The groups' corners of both panels: `first` the main panel's groups, `second` the side panel's, from the panels'
 * measured heights in px ([tolerance] px of difference count as level). See the comment at the top of this file.
 */
internal fun panelGroupCorners(
    stacked: Boolean,
    mainGroups: Int,
    sideGroups: Int,
    mainHeight: Int,
    sideHeight: Int,
    tolerance: Int = 1,
): Pair<List<GroupCorners>, List<GroupCorners>> {
    val outer = HikiMenuDefaults.OuterCorner
    val inner = HikiMenuDefaults.InnerGroupCorner
    val main = MutableList(mainGroups) { GroupCorners(inner, inner, inner, inner) }
    val side = MutableList(sideGroups) { GroupCorners(inner, inner, inner, inner) }
    if (sideGroups == 0) {
        // The main panel alone: an ordinary column of groups.
        return List(mainGroups) { index -> GroupCorners.of(isFirst = index == 0, isLast = index == mainGroups - 1) } to side
    }
    if (mainGroups == 0) return main to List(sideGroups) { index -> GroupCorners.of(isFirst = index == 0, isLast = index == sideGroups - 1) }
    if (stacked) {
        main[0] = main[0].copy(topStart = outer, topEnd = outer)
        side[sideGroups - 1] = side[sideGroups - 1].copy(bottomStart = outer, bottomEnd = outer)
        return main to side
    }
    // Side by side: the main panel at the start, the shared edge is its end and the side panel's start.
    main[0] = main[0].copy(topStart = outer)
    main[mainGroups - 1] = main[mainGroups - 1].copy(bottomStart = outer)
    side[0] = side[0].copy(topEnd = outer)
    side[sideGroups - 1] = side[sideGroups - 1].copy(bottomEnd = outer)
    val difference = mainHeight - sideHeight
    if (difference > tolerance) {
        main[mainGroups - 1] = main[mainGroups - 1].copy(bottomEnd = outer)
    } else if (difference < -tolerance) {
        side[sideGroups - 1] = side[sideGroups - 1].copy(bottomStart = outer)
    }
    return main to side
}

/**
 * A popup menu of two connected panels, placed like [HikiMenu] (below its anchor, start-aligned, kept in the window;
 * place it in the anchor's Box). Clicking outside, Escape or back calls [onDismissRequest]; items never dismiss it on
 * their own, so a level pick can keep it open while [side] follows the pick.
 */
@Composable
fun HikiPanelMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    main: HikiMenuScope.() -> Unit,
    side: (HikiMenuScope.() -> Unit)?,
    modifier: Modifier = Modifier,
    style: HikiColorStyle = LocalHikiColorStyle.current,
    focusFirstItem: Boolean = false,
) {
    if (!expanded) return
    ClaimEditorKeys()
    val density = LocalDensity.current
    val windowWidth = with(density) { LocalWindowInfo.current.containerSize.width.toDp() }
    val stacked = windowWidth < HikiPanelMenuDefaults.StackBelowWindowWidth
    val positionProvider = remember { BelowAnchorPositionProvider() }
    Popup(
        popupPositionProvider = positionProvider,
        onDismissRequest = onDismissRequest,
        properties = PopupProperties(focusable = true),
    ) {
        PanelMenuContent(
            main = main,
            side = side,
            stacked = stacked,
            stackedWidth = min(HikiPanelMenuDefaults.StackedMaxWidth, windowWidth - HikiPanelMenuDefaults.StackedWindowMargin * 2),
            style = style,
            focusFirstItem = focusFirstItem,
            modifier = modifier,
        )
    }
}

/** The panels without the popup (tests draw it in place). */
@Composable
internal fun PanelMenuContent(
    main: HikiMenuScope.() -> Unit,
    side: (HikiMenuScope.() -> Unit)?,
    stacked: Boolean,
    stackedWidth: Dp,
    style: HikiColorStyle = LocalHikiColorStyle.current,
    focusFirstItem: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = HikiMenuDefaults.colors(style)
    val mainGroups = HikiMenuScope().apply(main).groups
    val sideGroups = side?.let { HikiMenuScope().apply(it).groups }.orEmpty()
    val focusManager = LocalFocusManager.current
    val firstItemFocusRequester = remember { FocusRequester() }
    val firstEnabledItem = (mainGroups + sideGroups).asSequence()
        .flatMap { it.entries.asSequence() }
        .filterIsInstance<MenuEntry.Item>()
        .firstOrNull { it.enabled }
    if (focusFirstItem && firstEnabledItem != null) {
        LaunchedEffect(Unit) { firstItemFocusRequester.requestFocus() }
    }
    var mainHeight by remember { mutableIntStateOf(0) }
    var sideHeight by remember { mutableIntStateOf(0) }
    val (mainCorners, sideCorners) = panelGroupCorners(stacked, mainGroups.size, sideGroups.size, mainHeight, sideHeight)
    val sizeSpec = if (LocalReducedMotion.current) snap() else MaterialTheme.motionScheme.fastSpatialSpec<androidx.compose.ui.unit.IntSize>()

    @Composable
    fun Panel(groups: List<MenuGroupData>, corners: List<GroupCorners>, panelModifier: Modifier) {
        Column(panelModifier, verticalArrangement = Arrangement.spacedBy(HikiMenuDefaults.GroupGap)) {
            groups.forEachIndexed { index, group ->
                MenuGroupSurface(
                    group = group,
                    corners = corners[index],
                    colors = colors,
                    firstEnabledItem = firstEnabledItem,
                    firstItemFocusRequester = firstItemFocusRequester,
                    onItemHovered = {},
                )
            }
        }
    }

    val keys = Modifier
        // A popup gets its input apart from the window: its presses and keys decide focus-visible too.
        .trackInputModality(LocalInputModality.current)
        .onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            when (event.key) {
                Key.DirectionDown -> focusManager.moveFocus(FocusDirection.Next)
                Key.DirectionUp -> focusManager.moveFocus(FocusDirection.Previous)
                else -> false
            }
        }
    val mainModifier = Modifier
        .width(if (stacked) stackedWidth else HikiPanelMenuDefaults.MainWidth)
        .onSizeChanged { mainHeight = it.height }
        .testTag(PANEL_MENU_MAIN_TAG)
    val sideModifier = Modifier
        .width(if (stacked) stackedWidth else HikiPanelMenuDefaults.SideWidth)
        .animateContentSize(sizeSpec)
        .onSizeChanged { sideHeight = it.height }
        .testTag(PANEL_MENU_SIDE_TAG)
    if (stacked) {
        Column(modifier.then(keys), verticalArrangement = Arrangement.spacedBy(HikiMenuDefaults.GroupGap)) {
            Panel(mainGroups, mainCorners, mainModifier)
            if (sideGroups.isNotEmpty()) Panel(sideGroups, sideCorners, sideModifier)
        }
    } else {
        Row(modifier.then(keys), horizontalArrangement = Arrangement.spacedBy(HikiMenuDefaults.GroupGap), verticalAlignment = Alignment.Top) {
            Panel(mainGroups, mainCorners, mainModifier)
            if (sideGroups.isNotEmpty()) Panel(sideGroups, sideCorners, sideModifier)
        }
    }
}

/** Test tags of the two panels. */
const val PANEL_MENU_MAIN_TAG = "panel-menu-main"
const val PANEL_MENU_SIDE_TAG = "panel-menu-side"
