package io.hiki.app.ui.menu

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalWindowInfo
import io.hiki.app.platform.onScreenKeyboardBottomInset
import io.hiki.app.ui.ClaimEditorKeys
import io.hiki.app.ui.LocalInputModality
import io.hiki.app.ui.trackInputModality
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.unit.Density
import kotlin.math.abs
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import io.hiki.app.platform.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.icons.EditorSymbols

/*
 * PROVENANCE: ported from the user's Moonlight project,
 * /home/jan/Documents/AppDev/Moonlight/moonlight-ui-templates/ui/src/commonMain/kotlin/com/moonlight/ui/components/menu/MoonlightMenu.kt
 * (Moonlight* renamed to Hiki*). Hiki additions: ↑/↓ move focus between items, [HikiMenu]'s `focusFirstItem` (menus
 * opened from the keyboard), custom group content (the formatting bar's link picker), and the colour style shared with
 * the formatting bar ([HikiColorStyle], [LocalHikiColorStyle]).
 *
 * HikiMenu: the Material 3 Expressive vertical menu, grouped layout, built from foundation + Surface (the menus of the
 * page tree and of the formatting bar all use it; docs/ui-sidebar.md, docs/ui-formatting-bar.md). It is NOT the
 * Material API; it is a small API of our own.
 *
 * SPEC: https://m3.material.io/components/menus/specs, read with the built-in browser on 2026-11-14 (page text, the
 * token table and the "Vertical menu marked with spacing and padding measurements" diagram). User decision 2026-11-14:
 * menus follow this spec; it supersedes the earlier 4 dp padding all round and the primary colours of the bar's menus.
 *
 * VALUES USED
 *  From the measurement diagram:
 *   - group padding 4 dp left/right (the diagram has 2 dp top/bottom; see the user decision below); 2 dp gap between
 *     groups (grouped style: no dividers between groups); 2 dp between items in a group
 *   - item height 48 dp; item padding 12 dp left/right; leading icon 20 dp; icon-to-label gap 8 dp; trailing text gap
 *     8 dp; group label row 32 dp
 *   - group outer corner 16 dp, corner facing another group 8 dp; item corner 4 dp; selected (and
 *     hovered/focused/pressed) item 12 dp
 *  User decision 2026-11-14: the padding around the items is the same on all sides, 4 dp (the diagram's 2 dp top/bottom
 *  looked thinner than the sides). An item's corners at its group's ends follow the group's corner minus that padding,
 *  so the gap also looks even around the corners: 12 dp at the menu's outer ends (16 - 4), 4 dp next to another group
 *  (8 - 4).
 *  The token table lists a 44 dp item and a 12 dp gap between item elements: those are the precision-pointer sizes
 *  (material3's Menu.kt uses them only with precision-pointer sizing); the diagram's touch sizes are used everywhere.
 *  From the page text:
 *   - vibrant (tertiary based): container tertiary container; text, icons and state layer on tertiary container;
 *     selected item tertiary with on tertiary
 *   - standard (surface based): container surface container low; text on surface; icons and trailing text on surface
 *     variant; state layer on surface; selected item tertiary container with on tertiary container
 *   - max width 280 dp, min width 112 dp
 *  Material3 tokens: container elevation Level2 (3 dp); label BodyLarge; trailing text LabelSmall.
 *  State layer: flat (no ripple), hover 0.08, focus 0.10, pressed 0.10; disabled content 0.38.
 *  Choices: dividers (only inside a group) use the baseline 1 dp; shapes switch instantly (no morph animation).
 *  Hiki additions (M5 phase 2, proposed — for user review): an item's supporting text (body small, icon colour, 8 dp
 *  vertical padding); a maximum height with scrolling for long menus (the slash menu).
 *  Submenus (cascading, for the context menu's "Turn into"): the item has a trailing `arrow_right` (20 dp, icon
 *  colour, after the 8 dp trailing gap) and keeps the active shape with the focus state layer while its submenu is
 *  open; the submenu opens beside it (2 dp gap past the group's padding, the group gap; on the other side when it
 *  does not fit) with its first item level with the parent item. Hover/click opens, hovering a sibling closes; → opens
 *  (the owner of a highlight-driven menu also handles ← and the keys inside the submenu).
 *  Danger items (user decision 2026-11-15): a destructive item (`danger = true`: delete, remove, move to trash) draws
 *  its label, leading icon and hover/focus/pressed state layers (same 0.08/0.10 opacities) in the theme's `error`, in
 *  both styles; its trailing and supporting text keep the icon colour. A danger item is never shown selected.
 *  Contrast of `error` on the group container (WCAG, baseline scheme; checked by HikiMenuDangerTest):
 *  vibrant light 5.04:1 / dark 5.47:1, standard light 5.93:1 / dark 10.00:1 (all >= 4.5:1, so `error` everywhere).
 *  Field segments (user request 2026-12-05): a text field in a menu (search, the page pickers, Remind me's when and
 *  time, the colour's hex) is a segment of its own ([HikiMenuScope.field]), never part of an item group: a stadium
 *  (fully rounded) container, as tall as a one-item group (56 dp), the 2 dp group gap to its neighbours, the menu's
 *  elevation, in `surfaceContainerHigh` (the M3 search bar's container) with `onSurface` text and `onSurfaceVariant`
 *  icon and placeholder in both styles; its icon and text start where the items' icons and labels start (16 / 44 dp).
 */

/** Spec numbers and theme lookups in one place so the user can restyle. See the comment block above. */
object HikiMenuDefaults {
    val ContainerElevation = 3.dp
    val MinWidth = 112.dp
    val MaxWidth = 280.dp
    val ItemHeight = 48.dp
    val GroupHorizontalPadding = 4.dp
    val GroupVerticalPadding = 4.dp
    val ItemHorizontalPadding = 12.dp
    val ItemGap = 2.dp
    val IconSize = 20.dp
    val IconLabelGap = 8.dp
    val TrailingTextGap = 8.dp
    val GroupGap = 2.dp
    val GroupLabelHeight = 32.dp
    val DividerThickness = 1.dp
    val DividerVerticalPadding = 4.dp
    val DividerHorizontalPadding = 12.dp
    val OuterCorner = 16.dp
    val InnerGroupCorner = 8.dp
    val ItemEndCorner = 12.dp
    val ItemInnerCorner = 4.dp
    val ItemActiveCorner = 12.dp
    const val HoverAlpha = 0.08f
    const val FocusAlpha = 0.10f
    const val PressedAlpha = 0.10f
    const val DisabledAlpha = 0.38f

    /** Vertical padding of a two-line item (label and supporting text); one-line items are centred in [ItemHeight]. */
    val TwoLineItemVerticalPadding = 8.dp

    /** A checkbox item's circular state layer (M3 checkbox: 18 dp box in a 40 dp state layer). */
    val CheckboxStateLayer = 40.dp

    /** Room for the groups' shadows inside a scrolling menu ([HikiMenuContent]'s maxHeight). */
    val ScrollShadowRoom = 4.dp

    /**
     * A field segment's height ([HikiMenuScope.field]): as tall as a one-item group (an item and the group's padding
     * above and below), so the segments line up whatever they hold.
     */
    val FieldSegmentHeight = ItemHeight + GroupVerticalPadding * 2

    /**
     * Room before a field segment's icon (and after its text): the group's padding plus an item's, so the field's icon
     * and text start where the items' icons and labels start.
     */
    val FieldHorizontalPadding = GroupHorizontalPadding + ItemHorizontalPadding

    @Composable
    fun colors(style: HikiColorStyle = LocalHikiColorStyle.current): HikiMenuColors {
        val colorScheme = MaterialTheme.colorScheme
        return when (style) {
            HikiColorStyle.Standard -> HikiMenuColors(
                groupContainer = colorScheme.surfaceContainerLow,
                itemText = colorScheme.onSurface,
                itemIcon = colorScheme.onSurfaceVariant,
                stateLayer = colorScheme.onSurface,
                selectedContainer = colorScheme.tertiaryContainer,
                selectedContent = colorScheme.onTertiaryContainer,
                divider = colorScheme.outlineVariant,
                danger = colorScheme.error,
            )
            HikiColorStyle.Vibrant -> HikiMenuColors(
                groupContainer = colorScheme.tertiaryContainer,
                itemText = colorScheme.onTertiaryContainer,
                itemIcon = colorScheme.onTertiaryContainer,
                stateLayer = colorScheme.onTertiaryContainer,
                selectedContainer = colorScheme.tertiary,
                selectedContent = colorScheme.onTertiary,
                divider = colorScheme.onTertiaryContainer.copy(alpha = 0.3f),
                danger = colorScheme.error,
            )
        }
    }

    /**
     * A field segment's colours ([HikiMenuScope.field]), in both styles: the M3 search bar's container,
     * `surfaceContainerHigh`, with `onSurface` text and cursor and `onSurfaceVariant` icon and placeholder; the menu's
     * selected colours are kept ([menuColors]) for anything selected inside the field.
     */
    @Composable
    fun fieldColors(menuColors: HikiMenuColors = colors()): HikiMenuColors {
        val colorScheme = MaterialTheme.colorScheme
        return HikiMenuColors(
            groupContainer = colorScheme.surfaceContainerHigh,
            itemText = colorScheme.onSurface,
            itemIcon = colorScheme.onSurfaceVariant,
            stateLayer = colorScheme.onSurface,
            selectedContainer = menuColors.selectedContainer,
            selectedContent = menuColors.selectedContent,
            divider = colorScheme.outlineVariant,
            danger = colorScheme.error,
        )
    }
}

/**
 * The M3 colour style of the menus and the formatting bar: [Vibrant] (tertiary based) or [Standard] (surface based).
 * The bar and its menus always share one style and one container colour (docs/ui-formatting-bar.md, "Colours").
 */
enum class HikiColorStyle { Standard, Vibrant }

/** The colour style in use; the app provides the persisted local setting (default [HikiColorStyle.Vibrant]). */
val LocalHikiColorStyle = staticCompositionLocalOf { HikiColorStyle.Vibrant }

/** Resolved colors for one [HikiColorStyle]. */
@Immutable
class HikiMenuColors(
    val groupContainer: Color,
    val itemText: Color,
    val itemIcon: Color,
    val stateLayer: Color,
    val selectedContainer: Color,
    val selectedContent: Color,
    val divider: Color,
    /** A danger (destructive) item's label, leading icon and state layer: `error` in both styles. */
    val danger: Color,
)

/** Marks the DSL so group/item calls cannot leak into the wrong scope. */
@DslMarker
annotation class HikiMenuDsl

internal sealed interface MenuEntry {
    class Item(
        val text: String,
        val onClick: () -> Unit,
        val leadingIcon: (@Composable () -> Unit)?,
        val trailingText: String?,
        val selected: Boolean,
        val enabled: Boolean,
        val supportingText: String?,
        val modifier: Modifier,
        /** Shown with the focus state layer (a keyboard highlight that is not real focus, e.g. the context menu's). */
        val highlighted: Boolean = false,
        /** Non-null: this item opens a cascading submenu (trailing arrow_right). */
        val submenu: Submenu? = null,
        /** A destructive item, drawn in [HikiMenuColors.danger]; it is never shown selected. */
        val danger: Boolean = false,
        /** A trailing icon after the trailing text, e.g. `open_in_new` for an item that opens the browser. */
        val trailingIcon: ImageVector? = null,
        /** A trailing element after everything else, e.g. the switcher's **New** pill (ui-groups.md §5.1). */
        val trailingContent: (@Composable () -> Unit)? = null,
        /** Non-null: a multi-select row with an M3 checkbox in the leading slot, checked or not ([HikiMenuGroupScope.checkboxItem]). */
        val checked: Boolean? = null,
        /** Extra room before the leading slot and label: the outline's H2 and H3 entries (docs/ui-outline.md). */
        val indent: Dp = 0.dp,
        /** The most likely choice, its label in bold: the first correction (docs/ui-spelling.md). */
        val emphasized: Boolean = false,
    ) : MenuEntry

    /** A submenu's state, owned by the caller; [content] is drawn in its own popup beside the item while [expanded]. */
    class Submenu(
        val expanded: Boolean,
        val onExpandedChange: (Boolean) -> Unit,
        val content: HikiMenuScope.() -> Unit,
    )

    object Divider : MenuEntry

    /** Free content (e.g. a search field), drawn with the menu's colours. */
    class Custom(val content: @Composable (HikiMenuColors) -> Unit) : MenuEntry
}

/** [isField]: a field segment ([HikiMenuScope.field]), a stadium of its own around its one [MenuEntry.Custom]. */
internal class MenuGroupData(val label: String?, val entries: List<MenuEntry>, val isField: Boolean = false)

/** Content of a menu: a list of groups. Groups are rendered with the expressive gap between them. */
@HikiMenuDsl
class HikiMenuScope internal constructor() {
    internal val groups = mutableListOf<MenuGroupData>()

    /** One visual group (own container, [label] is an optional 32dp header row). */
    fun group(label: String? = null, content: HikiMenuGroupScope.() -> Unit) {
        val groupScope = HikiMenuGroupScope()
        groupScope.content()
        groups += MenuGroupData(label, groupScope.entries)
    }

    /**
     * A text field as its own segment (M3 Expressive segmented menus): a stadium-shaped container in
     * [HikiMenuDefaults.fieldColors], [HikiMenuDefaults.FieldSegmentHeight] tall, the usual group gap to its neighbours,
     * never part of an item group. [content] gets the field colours and draws the field without a container of its own
     * ([HikiMenuFieldDecoration] lays out its icon, placeholder and text). Every menu and popover with a text field
     * (search, page pickers, Remind me, the colour's hex) uses it.
     */
    fun field(content: @Composable (HikiMenuColors) -> Unit) {
        groups += MenuGroupData(label = null, entries = listOf(MenuEntry.Custom(content)), isField = true)
    }
}

@HikiMenuDsl
class HikiMenuGroupScope internal constructor() {
    internal val entries = mutableListOf<MenuEntry>()

    fun item(
        text: String,
        onClick: () -> Unit,
        leadingIcon: (@Composable () -> Unit)? = null,
        trailingText: String? = null,
        selected: Boolean = false,
        enabled: Boolean = true,
        /** A second, smaller line under [text] (the page picker's parent path). */
        supportingText: String? = null,
        /** Applied to the item's row, e.g. to scroll a keyboard-highlighted item into view. */
        modifier: Modifier = Modifier,
        /** Draws the focus state layer, for a keyboard highlight kept outside the focus system (the context menu). */
        highlighted: Boolean = false,
        /**
         * A destructive item (delete, remove, move to trash): label, leading icon and state layer in
         * [HikiMenuColors.danger] (`error`). A danger item is never shown selected; [selected] is ignored.
         */
        danger: Boolean = false,
        /** A trailing icon (20 dp, the icon colour), e.g. `open_in_new` for "Account & security". */
        trailingIcon: ImageVector? = null,
        /** A trailing element drawn last, e.g. the **New** pill (ui-groups.md §5.1). */
        trailingContent: (@Composable () -> Unit)? = null,
        /** The most likely choice: the label in bold (the first correction, ui-spelling.md). */
        emphasized: Boolean = false,
    ) {
        entries += MenuEntry.Item(
            text, onClick, leadingIcon, trailingText, selected && !danger, enabled, supportingText, modifier, highlighted, danger = danger,
            trailingIcon = trailingIcon, trailingContent = trailingContent, emphasized = emphasized,
        )
    }

    /**
     * An item that opens a cascading submenu to its side (trailing `arrow_right`): hovering or clicking it calls
     * [onExpandedChange] with true, hovering another item of this menu with false; with focus, → opens it (← in RTL).
     * The caller owns [expanded]. The submenu's popup never takes focus, so keyboard navigation inside it belongs to
     * the owner (e.g. [HikiContextMenuState]); a click outside every menu dismisses the parent, and with it the submenu.
     */
    fun submenu(
        text: String,
        expanded: Boolean,
        onExpandedChange: (Boolean) -> Unit,
        leadingIcon: (@Composable () -> Unit)? = null,
        trailingText: String? = null,
        enabled: Boolean = true,
        highlighted: Boolean = false,
        modifier: Modifier = Modifier,
        content: HikiMenuScope.() -> Unit,
    ) {
        entries += MenuEntry.Item(
            text = text,
            onClick = { onExpandedChange(true) },
            leadingIcon = leadingIcon,
            trailingText = trailingText,
            selected = false,
            enabled = enabled,
            supportingText = null,
            modifier = modifier,
            highlighted = highlighted || (enabled && expanded),
            submenu = MenuEntry.Submenu(expanded && enabled, onExpandedChange, content),
        )
    }

    /**
     * A multi-select row (ui-share.md §1.10, the level menu's Properties panel): an M3 checkbox in the leading slot (18 dp
     * box in a 40 dp state layer; checked in the selected colours, `tertiary` / `onTertiary` in the vibrant style), the
     * label in the item style, no selected fill. The whole row toggles: [onClick] gets the new state; the menu stays
     * open (items never dismiss it). Disabled: the item's 38 % with the M3 disabled box colours (`onSurface`).
     */
    fun checkboxItem(
        text: String,
        checked: Boolean,
        onClick: (Boolean) -> Unit,
        enabled: Boolean = true,
        supportingText: String? = null,
        modifier: Modifier = Modifier,
    ) {
        entries += MenuEntry.Item(
            text, { onClick(!checked) }, leadingIcon = null, trailingText = null, selected = false, enabled = enabled,
            supportingText = supportingText, modifier = modifier, checked = checked,
        )
    }

    /** Thin divider line inside a group. */
    fun divider() {
        entries += MenuEntry.Divider
    }

    /** Free content in the group, as wide as the menu, e.g. the link picker's search field. */
    fun custom(content: @Composable (HikiMenuColors) -> Unit) {
        entries += MenuEntry.Custom(content)
    }
}

/**
 * Popup menu. Place it inside the same Box as its anchor (like DropdownMenu); it opens below the anchor,
 * start-aligned, and is kept inside the window. Clicking outside, Escape or back calls [onDismissRequest].
 * Items do NOT dismiss the menu on their own; call onDismissRequest in the item's onClick.
 *
 * Hiki: [focusFirstItem] moves keyboard focus to the first enabled item when the menu opens (use it when
 * the menu was opened from the keyboard); ↑/↓ move focus between items (unless [arrowKeysMoveFocus] is false, for a
 * menu whose own content handles them), Enter/Space activate.
 */
@Composable
fun HikiMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    style: HikiColorStyle = LocalHikiColorStyle.current,
    focusFirstItem: Boolean = false,
    arrowKeysMoveFocus: Boolean = true,
    /** Hiki: opens with its top-left here (from the anchor's top-left, e.g. at the pointer) instead of below it. */
    offset: IntOffset? = null,
    /**
     * Hiki: where it opens beside its anchor when [offset] is null (ui-app-identity.md: the switcher 4 dp below its
     * button, the account menu 4 dp above its row, both beside the collapsed rail). Default: right below.
     */
    placement: HikiMenuPlacement = HikiMenuPlacement.Below,
    /**
     * Hiki: the leading slot's width. 20 dp (the spec's icon slot) by default; the identity menus use 24 dp so 24 dp
     * workspace avatars and 20 dp icons share one label edge (ui-app-identity.md "Smaller proposals").
     */
    leadingSlotWidth: Dp = HikiMenuDefaults.IconSize,
    /** Hiki: a fixed width (a dropdown as wide as its field, the Move dialog's workspace picker) instead of the content's. */
    width: Dp = Dp.Unspecified,
    /**
     * Hiki: false keeps keyboard focus where it is (the find bar's "Search in" menu: the find field keeps it and drives
     * the menu's highlight, docs/ui-find-replace.md §3.2). A click outside still dismisses it.
     */
    focusable: Boolean = true,
    /** Hiki: over a page editor, its text selection stays while the menu is open (the formatting bar's menus). */
    keepsEditorSelection: Boolean = false,
    content: HikiMenuScope.() -> Unit,
) {
    if (!expanded) return
    // Over a page editor, the menu's keys never reach the block under it (io.hiki.app.ui.PopoverKeyGuard).
    ClaimEditorKeys(keepsSelection = keepsEditorSelection)
    val density = LocalDensity.current
    val positionProvider = remember(offset, placement, density) {
        when {
            offset != null -> AtPositionProvider(offset)
            placement == HikiMenuPlacement.Below -> BelowAnchorPositionProvider()
            else -> PlacedPositionProvider(placement, with(density) { placement.gap.roundToPx() })
        }
    }
    // The on-screen keyboard covers the window's bottom: the menu opens in what is left, scrolling if it is taller.
    val keyboardInset = onScreenKeyboardBottomInset()
    val keyboardInsetPx = with(density) { keyboardInset.roundToPx() }
    val visiblePositionProvider = remember(positionProvider, keyboardInsetPx) {
        if (keyboardInsetPx == 0) positionProvider else AboveKeyboardPositionProvider(positionProvider, keyboardInsetPx)
    }
    val windowHeight = with(density) { LocalWindowInfo.current.containerSize.height.toDp() }
    var anchorTop by remember { mutableStateOf<Dp?>(null) }
    if (keyboardInset > 0.dp) Spacer(Modifier.onGloballyPositioned { anchorTop = with(density) { it.positionInWindow().y.toDp() } })
    val maxHeight = if (keyboardInset > 0.dp) {
        menuMaxHeightAboveKeyboard(windowHeight, keyboardInset, anchorTop.takeIf { offset == null })
    } else {
        Dp.Unspecified
    }
    Popup(
        popupPositionProvider = visiblePositionProvider,
        onDismissRequest = onDismissRequest,
        properties = PopupProperties(focusable = focusable),
    ) {
        CompositionLocalProvider(LocalMenuLeadingSlotWidth provides leadingSlotWidth) {
            HikiMenuContent(
                modifier = modifier,
                style = style,
                focusFirstItem = focusFirstItem,
                arrowKeysMoveFocus = arrowKeysMoveFocus,
                maxHeight = maxHeight,
                width = width,
                content = content,
            )
        }
    }
}

/** Room a menu leaves at the window's top while the keyboard is open: the status bar and the notch. */
private val MenuTopRoom = 64.dp

/** The least a scrolling menu shows (about two items and a half), even if it covers its anchor then. */
private val MenuLeastHeight = 128.dp

/**
 * How tall a menu may be while the on-screen keyboard covers [keyboardInset] of the window: the larger of the room
 * above its anchor and the room below it, so it covers neither the anchor nor goes under the keyboard. [anchorTop]
 * null (not known yet, or the menu opens at a point): all that the keyboard leaves.
 */
internal fun menuMaxHeightAboveKeyboard(windowHeight: Dp, keyboardInset: Dp, anchorTop: Dp?): Dp {
    val visibleBottom = windowHeight - keyboardInset
    val room = if (anchorTop == null) visibleBottom - MenuTopRoom else maxOf(anchorTop - MenuTopRoom, visibleBottom - anchorTop - 48.dp)
    return room.coerceAtLeast(MenuLeastHeight)
}

/** [positionProvider] in the window less the [keyboardInset] pixels at its bottom that the on-screen keyboard covers. */
internal class AboveKeyboardPositionProvider(
    private val positionProvider: PopupPositionProvider,
    private val keyboardInset: Int,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset = positionProvider.calculatePosition(
        anchorBounds,
        IntSize(windowSize.width, (windowSize.height - keyboardInset).coerceAtLeast(0)),
        layoutDirection,
        popupContentSize,
    )
}

/** Where a [HikiMenu] opens relative to its anchor (start-aligned or top/bottom-aligned, [gap] away). */
enum class HikiMenuPlacement(val gap: Dp) {
    /** Right below, start-aligned (above when it doesn't fit). */
    Below(0.dp),

    /** 4 dp below, start-aligned (above when it doesn't fit). */
    BelowWithGap(4.dp),

    /** 4 dp below, end-aligned (above when it doesn't fit): a control at the end of a top bar (presence's list). */
    BelowEndWithGap(4.dp),

    /** 4 dp above, start-aligned (below when it doesn't fit). */
    Above(4.dp),

    /** 4 dp above, end-aligned (below when it doesn't fit): a button near the end of a bar at the bottom (find's ⋮). */
    AboveEndWithGap(4.dp),

    /**
     * Above the docked formatting bar, start-aligned with its button and 8 dp from the window's sides (below when it
     * doesn't fit): 4 dp over the bar, whose own padding above its buttons is 4 dp.
     */
    AboveDockedBar(8.dp),

    /** Beside the anchor at its end, 4 dp away, top-aligned with it. */
    EndTopAligned(4.dp),

    /** Beside the anchor at its end, 4 dp away, bottom-aligned with it. */
    EndBottomAligned(4.dp),
}

/** The leading slot's width inside a [HikiMenu] (see its `leadingSlotWidth`). */
internal val LocalMenuLeadingSlotWidth = staticCompositionLocalOf { HikiMenuDefaults.IconSize }

/** [HikiMenuPlacement]s other than [HikiMenuPlacement.Below], clamped into the window. */
private class PlacedPositionProvider(private val placement: HikiMenuPlacement, private val gap: Int) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val maxX = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val maxY = (windowSize.height - popupContentSize.height).coerceAtLeast(0)
        val startX = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.left else anchorBounds.right - popupContentSize.width
        val belowY = anchorBounds.bottom + gap
        val aboveY = anchorBounds.top - gap - popupContentSize.height
        val (positionX, positionY) = when (placement) {
            HikiMenuPlacement.Below, HikiMenuPlacement.BelowWithGap ->
                startX to (if (belowY + popupContentSize.height <= windowSize.height || aboveY < 0) belowY else aboveY)
            HikiMenuPlacement.BelowEndWithGap -> {
                val endAlignedX = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.right - popupContentSize.width else anchorBounds.left
                endAlignedX to (if (belowY + popupContentSize.height <= windowSize.height || aboveY < 0) belowY else aboveY)
            }
            HikiMenuPlacement.Above -> startX to (if (aboveY >= 0) aboveY else belowY)
            HikiMenuPlacement.AboveDockedBar -> startX.coerceIn(gap.coerceAtMost(maxX), (maxX - gap).coerceAtLeast(gap.coerceAtMost(maxX))) to (if (aboveY >= 0) aboveY else belowY)
            HikiMenuPlacement.AboveEndWithGap -> {
                val endAlignedX = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.right - popupContentSize.width else anchorBounds.left
                endAlignedX to (if (aboveY >= 0) aboveY else belowY)
            }
            HikiMenuPlacement.EndTopAligned, HikiMenuPlacement.EndBottomAligned -> {
                val endX = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.right + gap else anchorBounds.left - gap - popupContentSize.width
                val alignedY = if (placement == HikiMenuPlacement.EndTopAligned) anchorBounds.top else anchorBounds.bottom - popupContentSize.height
                endX to alignedY
            }
        }
        return IntOffset(positionX.coerceIn(0, maxX), positionY.coerceIn(0, maxY))
    }
}

/**
 * The menu visuals without the Popup, used by [HikiMenu] and by menus that must not take focus (the editor's slash
 * menu and `[[` picker, drawn over the editor). With [maxHeight] the groups scroll when they are taller; the scrolling
 * column keeps [HikiMenuDefaults.ScrollShadowRoom] above and below for the groups' shadows.
 */
@Composable
@OptIn(ExperimentalFoundationApi::class)
fun HikiMenuContent(
    modifier: Modifier = Modifier,
    style: HikiColorStyle = LocalHikiColorStyle.current,
    focusFirstItem: Boolean = false,
    arrowKeysMoveFocus: Boolean = true,
    maxHeight: Dp = Dp.Unspecified,
    /**
     * Hiki: a fixed width instead of the content's (112–280 dp), for a dropdown as wide as its field (the share
     * dialog's people picker, ui-share.md §1.3).
     */
    width: Dp = Dp.Unspecified,
    content: HikiMenuScope.() -> Unit,
) {
    val colors = HikiMenuDefaults.colors(style)
    val groups = HikiMenuScope().apply(content).groups
    // Hiki: arrow-key navigation between items and optional initial focus.
    val focusManager = LocalFocusManager.current
    val firstItemFocusRequester = remember { FocusRequester() }
    val firstEnabledItem = groups.asSequence()
        .flatMap { it.entries.asSequence() }
        .filterIsInstance<MenuEntry.Item>()
        .firstOrNull { it.enabled }
    val submenuItems = groups.flatMap { group -> group.entries.filterIsInstance<MenuEntry.Item>().filter { it.submenu != null } }
    // Hovering an item closes the other items' submenus (and a submenu item opens its own).
    val onItemHovered: (MenuEntry.Item) -> Unit = { hoveredItem ->
        submenuItems.forEach { item -> if (item !== hoveredItem && item.submenu?.expanded == true) item.submenu.onExpandedChange(false) }
        if (hoveredItem.submenu != null && !hoveredItem.submenu.expanded) hoveredItem.submenu.onExpandedChange(true)
    }
    if (focusFirstItem && firstEnabledItem != null) {
        LaunchedEffect(Unit) { firstItemFocusRequester.requestFocus() }
    }
    val density = LocalDensity.current
    val scrollState = rememberScrollState()
    val scrollBand = if (maxHeight != Dp.Unspecified) {
        remember(scrollState, density) { MenuScrollBand(scrollState, with(density) { HikiMenuDefaults.ScrollShadowRoom.toPx() }) }
    } else {
        null
    }
    val scrolling = if (scrollBand != null) {
        Modifier
            .heightIn(max = maxHeight)
            .verticalScroll(scrollState)
            .padding(vertical = HikiMenuDefaults.ScrollShadowRoom)
    } else {
        Modifier
    }
    // A scrolling menu brings an item into view with its group's padding and the shadow room past it, so the item at
    // the menu's end (↑ on the first item wraps to the last) shows the menu's finished end, not a cut. The groups'
    // own content (a nested scrolling list) gets the default back.
    val outerBringIntoViewSpec = LocalBringIntoViewSpec.current
    val menuBringIntoViewSpec = remember(density) {
        MenuBringIntoViewSpec(with(density) { (HikiMenuDefaults.ScrollShadowRoom + HikiMenuDefaults.GroupVerticalPadding).toPx() })
    }
    CompositionLocalProvider(
        LocalBringIntoViewSpec provides if (scrollBand != null) menuBringIntoViewSpec else outerBringIntoViewSpec,
    ) {
        MenuGroupsColumn(
            modifier = modifier
                .then(
                    if (width != Dp.Unspecified) {
                        Modifier.width(width)
                    } else {
                        Modifier.width(IntrinsicSize.Max).widthIn(min = HikiMenuDefaults.MinWidth, max = HikiMenuDefaults.MaxWidth)
                    },
                )
                .then(scrolling)
                // A popup gets its input apart from the window: its presses and keys decide focus-visible too.
                .trackInputModality(LocalInputModality.current)
                .onPreviewKeyEvent { event ->
                    if (!arrowKeysMoveFocus || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.DirectionDown -> focusManager.moveFocus(FocusDirection.Next)
                        Key.DirectionUp -> focusManager.moveFocus(FocusDirection.Previous)
                        else -> false
                    }
                },
        ) {
            CompositionLocalProvider(
                LocalBringIntoViewSpec provides outerBringIntoViewSpec,
                LocalMenuScrollBand provides scrollBand,
            ) {
                groups.forEachIndexed { groupIndex, group ->
                    MenuGroupSurface(
                        group = group,
                        corners = GroupCorners.of(isFirst = groupIndex == 0, isLast = groupIndex == groups.lastIndex),
                        colors = colors,
                        firstEnabledItem = firstEnabledItem,
                        firstItemFocusRequester = firstItemFocusRequester,
                        onItemHovered = onItemHovered,
                    )
                }
            }
        }
    }
}

/** The menu's column of groups, [HikiMenuDefaults.GroupGap] apart. */
@Composable
private fun MenuGroupsColumn(modifier: Modifier, content: @Composable () -> Unit) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(HikiMenuDefaults.GroupGap)) { content() }
}

/**
 * The part of a scrolling [HikiMenuContent] where groups show: its viewport less [roomPx]
 * ([HikiMenuDefaults.ScrollShadowRoom]) at both ends, so a group cut by the scroll keeps room for its shadow. A group
 * reaching past it is drawn as if the menu ended there, as search's results are: its container's corners at the cut
 * are the menu's outer corner and its items are clipped inside the group's padding, concentric with that corner
 * (roadmap bug "Scrolling Context Menus Corners": the cut used to be a straight edge through the group and its items).
 */
@Stable
internal class MenuScrollBand(private val scrollState: ScrollState, private val roomPx: Float) {
    /**
     * Where a group at [groupTop] (in the groups' column) of [groupHeight] is cut, in its own coordinates; null when
     * it is not cut.
     */
    fun cutOf(groupTop: Float, groupHeight: Float): MenuGroupCut? {
        val viewportHeight = scrollState.viewportSize
        if (viewportHeight <= 0 || groupHeight <= 0f) return null
        val scroll = scrollState.value.toFloat()
        // The column starts `roomPx` into the scrolled content; the band is the viewport less `roomPx` at each end.
        val bandTop = scroll - groupTop
        val bandBottom = scroll + viewportHeight - 2 * roomPx - groupTop
        val cutTop = bandTop.takeIf { it > 0.5f }
        val cutBottom = bandBottom.takeIf { it < groupHeight - 0.5f }
        return if (cutTop == null && cutBottom == null) null else MenuGroupCut(cutTop, cutBottom)
    }
}

/** A group's visible part when the menu's scroll cuts it: [top] / [bottom] in its coordinates, null where not cut. */
@Immutable
internal data class MenuGroupCut(val top: Float?, val bottom: Float?)

/** The scrolling menu's band (null in a menu that doesn't scroll, and in submenus). */
internal val LocalMenuScrollBand = compositionLocalOf<MenuScrollBand?> { null }

/** Bring-into-view that keeps [insetPx] between the item and the viewport's ends ("nearest", like the default). */
@Stable
@OptIn(ExperimentalFoundationApi::class)
private class MenuBringIntoViewSpec(private val insetPx: Float) : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val leadingEdge = offset - insetPx
        val trailingEdge = offset + size + insetPx
        return when {
            leadingEdge >= 0f && trailingEdge <= containerSize -> 0f
            leadingEdge < 0f && trailingEdge > containerSize -> 0f
            abs(leadingEdge) < abs(trailingEdge - containerSize) -> leadingEdge
            else -> trailingEdge - containerSize
        }
    }
}

/** A cut group's container: its visible part, the menu's outer corner at a cut, the group's own corners elsewhere. */
@Immutable
private data class CutGroupShape(val corners: GroupCorners, val cut: MenuGroupCut) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline = with(density) {
        val top = (cut.top ?: 0f).coerceIn(0f, size.height)
        val bottom = (cut.bottom ?: size.height).coerceIn(top, size.height)
        if (bottom <= top) return Outline.Rectangle(Rect.Zero)
        val outer = HikiMenuDefaults.OuterCorner.toPx()
        val ltr = layoutDirection == LayoutDirection.Ltr
        val topStart = if (cut.top != null) outer else corners.topStart.toPx()
        val topEnd = if (cut.top != null) outer else corners.topEnd.toPx()
        val bottomStart = if (cut.bottom != null) outer else corners.bottomStart.toPx()
        val bottomEnd = if (cut.bottom != null) outer else corners.bottomEnd.toPx()
        Outline.Rounded(
            RoundRect(
                left = 0f,
                top = top,
                right = size.width,
                bottom = bottom,
                topLeftCornerRadius = CornerRadius(if (ltr) topStart else topEnd),
                topRightCornerRadius = CornerRadius(if (ltr) topEnd else topStart),
                bottomRightCornerRadius = CornerRadius(if (ltr) bottomEnd else bottomStart),
                bottomLeftCornerRadius = CornerRadius(if (ltr) bottomStart else bottomEnd),
            ),
        )
    }
}

/**
 * A cut group's items: clipped inside the group's padding at a cut, with the item end corner (the outer corner less
 * the padding, concentric with the container's), as search clips its scrolled results.
 */
@Immutable
private data class CutGroupContentShape(val cut: MenuGroupCut) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline = with(density) {
        val horizontalPadding = HikiMenuDefaults.GroupHorizontalPadding.toPx()
        val verticalPadding = HikiMenuDefaults.GroupVerticalPadding.toPx()
        val top = (cut.top?.let { it + verticalPadding } ?: 0f).coerceIn(0f, size.height)
        val bottom = (cut.bottom?.let { it - verticalPadding } ?: size.height).coerceIn(top, size.height)
        if (bottom <= top) return Outline.Rectangle(Rect.Zero)
        val itemCorner = CornerRadius(itemCornerInside(HikiMenuDefaults.OuterCorner).toPx())
        val topCorner = if (cut.top != null) itemCorner else CornerRadius.Zero
        val bottomCorner = if (cut.bottom != null) itemCorner else CornerRadius.Zero
        Outline.Rounded(
            RoundRect(
                left = horizontalPadding,
                top = top,
                right = size.width - horizontalPadding,
                bottom = bottom,
                topLeftCornerRadius = topCorner,
                topRightCornerRadius = topCorner,
                bottomRightCornerRadius = bottomCorner,
                bottomLeftCornerRadius = bottomCorner,
            ),
        )
    }
}

/**
 * A group's four corners: [HikiMenuDefaults.OuterCorner] where the menu ends, [HikiMenuDefaults.InnerGroupCorner]
 * where it faces another group. One column of groups uses [of]; the two panels of [HikiPanelMenu] set each corner.
 */
@Immutable
internal data class GroupCorners(val topStart: Dp, val topEnd: Dp, val bottomEnd: Dp, val bottomStart: Dp) {
    val shape: Shape get() = RoundedCornerShape(topStart = topStart, topEnd = topEnd, bottomEnd = bottomEnd, bottomStart = bottomStart)

    companion object {
        /** A group of one column: the outer corner on the menu's first group's top and its last group's bottom. */
        fun of(isFirst: Boolean, isLast: Boolean): GroupCorners {
            val outer = HikiMenuDefaults.OuterCorner
            val inner = HikiMenuDefaults.InnerGroupCorner
            val top = if (isFirst) outer else inner
            val bottom = if (isLast) outer else inner
            return GroupCorners(top, top, bottom, bottom)
        }
    }
}

/** One group: its container with the elevation, and its items. */
@Composable
internal fun MenuGroupSurface(
    group: MenuGroupData,
    corners: GroupCorners,
    colors: HikiMenuColors,
    firstEnabledItem: MenuEntry.Item?,
    firstItemFocusRequester: FocusRequester,
    onItemHovered: (MenuEntry.Item) -> Unit,
) {
    if (group.isField) {
        MenuFieldSegment(group, HikiMenuDefaults.fieldColors(colors))
        return
    }
    // In a scrolling menu: where the group sits in the column, so the scroll band can tell where it is cut.
    val scrollBand = LocalMenuScrollBand.current
    var groupTop by remember { mutableFloatStateOf(0f) }
    var groupHeight by remember { mutableFloatStateOf(0f) }
    val cut by remember(scrollBand) { derivedStateOf { scrollBand?.cutOf(groupTop, groupHeight) } }
    val placement = if (scrollBand != null) {
        Modifier.onPlaced { coordinates ->
            groupTop = coordinates.positionInParent().y
            groupHeight = coordinates.size.height.toFloat()
        }
    } else {
        Modifier
    }
    val currentCut = cut
    Surface(
        shape = if (currentCut == null) corners.shape else CutGroupShape(corners, currentCut),
        color = colors.groupContainer,
        shadowElevation = HikiMenuDefaults.ContainerElevation,
        modifier = Modifier.fillMaxWidth().then(placement),
    ) {
        Box(if (currentCut == null) Modifier else Modifier.clip(CutGroupContentShape(currentCut))) {
            MenuGroupContent(
                group = group,
                corners = corners,
                colors = colors,
                firstEnabledItem = firstEnabledItem,
                firstItemFocusRequester = firstItemFocusRequester,
                onItemHovered = onItemHovered,
            )
        }
    }
}

/** A field segment: its stadium container with the menu's elevation, the field inside, vertically centred. */
@Composable
private fun MenuFieldSegment(group: MenuGroupData, fieldColors: HikiMenuColors) {
    Surface(
        shape = CircleShape,
        color = fieldColors.groupContainer,
        shadowElevation = HikiMenuDefaults.ContainerElevation,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().heightIn(min = HikiMenuDefaults.FieldSegmentHeight),
            contentAlignment = Alignment.CenterStart,
        ) {
            group.entries.forEach { entry -> if (entry is MenuEntry.Custom) entry.content(fieldColors) }
        }
    }
}

/**
 * The inside of a field segment's text field (pass it as a BasicTextField's decorator): [leadingIcon] (20 dp, the icon
 * colour) where the items' icons are, then the text where their labels start, with [placeholder] (body large,
 * `onSurfaceVariant`) while [isEmpty]; [trailing] at the end. No container, border or indicator: the segment is the
 * container (an M3 search bar's look).
 */
@Composable
fun HikiMenuFieldDecoration(
    colors: HikiMenuColors,
    isEmpty: Boolean,
    placeholder: String,
    leadingIcon: ImageVector?,
    innerTextField: @Composable () -> Unit,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = HikiMenuDefaults.FieldSegmentHeight)
            .padding(horizontal = HikiMenuDefaults.FieldHorizontalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingIcon != null) {
            Icon(leadingIcon, contentDescription = null, tint = colors.itemIcon, modifier = Modifier.size(HikiMenuDefaults.IconSize))
            Box(Modifier.width(HikiMenuDefaults.IconLabelGap))
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (isEmpty) {
                Text(placeholder, style = MaterialTheme.typography.bodyLarge, color = colors.itemIcon, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            innerTextField()
        }
        if (trailing != null) {
            Box(Modifier.width(HikiMenuDefaults.TrailingTextGap))
            trailing()
        }
    }
}

/** An item corner concentric with a group corner of [groupCorner] (the padding is the same on all sides). */
private fun itemCornerInside(groupCorner: Dp): Dp =
    (groupCorner - HikiMenuDefaults.GroupVerticalPadding).coerceAtLeast(HikiMenuDefaults.ItemInnerCorner)

@Composable
private fun MenuGroupContent(
    group: MenuGroupData,
    corners: GroupCorners,
    colors: HikiMenuColors,
    firstEnabledItem: MenuEntry.Item?,
    firstItemFocusRequester: FocusRequester,
    onItemHovered: (MenuEntry.Item) -> Unit,
) {
    Column(
        modifier = Modifier.padding(
            horizontal = HikiMenuDefaults.GroupHorizontalPadding,
            vertical = HikiMenuDefaults.GroupVerticalPadding,
        ),
        verticalArrangement = Arrangement.spacedBy(HikiMenuDefaults.ItemGap),
    ) {
        if (group.label != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = HikiMenuDefaults.GroupLabelHeight)
                    .padding(horizontal = HikiMenuDefaults.ItemHorizontalPadding),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = group.label,
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.itemIcon,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        // Items at the group's ends follow its corners, inset by the padding (concentric, so the gap looks even).
        val firstItemCorners = ItemCorners(
            topStart = itemCornerInside(corners.topStart),
            topEnd = itemCornerInside(corners.topEnd),
            bottomEnd = HikiMenuDefaults.ItemInnerCorner,
            bottomStart = HikiMenuDefaults.ItemInnerCorner,
        )
        val items = group.entries
        items.forEachIndexed { entryIndex, entry ->
            when (entry) {
                is MenuEntry.Divider -> Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            horizontal = HikiMenuDefaults.DividerHorizontalPadding,
                            vertical = HikiMenuDefaults.DividerVerticalPadding,
                        )
                        .heightIn(min = HikiMenuDefaults.DividerThickness)
                        .background(colors.divider),
                )
                is MenuEntry.Custom -> Box(Modifier.fillMaxWidth()) { entry.content(colors) }
                is MenuEntry.Item -> {
                    val isFirstItem = group.label == null && entryIndex == 0
                    val isLastItem = entryIndex == items.lastIndex
                    val focusModifier = if (entry === firstEnabledItem) Modifier.focusRequester(firstItemFocusRequester) else Modifier
                    val inner = HikiMenuDefaults.ItemInnerCorner
                    val row = @Composable {
                        MenuItemRow(
                            item = entry,
                            colors = colors,
                            corners = ItemCorners(
                                topStart = if (isFirstItem) firstItemCorners.topStart else inner,
                                topEnd = if (isFirstItem) firstItemCorners.topEnd else inner,
                                bottomEnd = if (isLastItem) itemCornerInside(corners.bottomEnd) else inner,
                                bottomStart = if (isLastItem) itemCornerInside(corners.bottomStart) else inner,
                            ),
                            onHovered = { onItemHovered(entry) },
                            modifier = focusModifier,
                        )
                    }
                    val submenu = entry.submenu
                    if (submenu == null) {
                        row()
                    } else {
                        // The Box is the submenu popup's anchor: the item's own bounds.
                        Box(Modifier.fillMaxWidth()) {
                            row()
                            if (submenu.expanded) SubmenuPopup(submenu)
                        }
                    }
                }
            }
        }
    }
}

/**
 * One menu item drawn outside the [HikiMenuScope] DSL, with the menu's look: for a scrolling list inside one group
 * (the page properties' type dropdown) placed in a group's [HikiMenuGroupScope.custom] content. [topCorner] and
 * [bottomCorner] are the item's resting corners at its position in the group.
 */
@Composable
fun HikiMenuItem(
    text: String,
    onClick: () -> Unit,
    colors: HikiMenuColors,
    modifier: Modifier = Modifier,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingText: String? = null,
    selected: Boolean = false,
    highlighted: Boolean = false,
    topCorner: Dp = HikiMenuDefaults.ItemInnerCorner,
    bottomCorner: Dp = HikiMenuDefaults.ItemInnerCorner,
    onHovered: () -> Unit = {},
    /** See [HikiMenuGroupScope.item]'s `danger`; [selected] is ignored for a danger item. */
    danger: Boolean = false,
    /** See [HikiMenuGroupScope.item]'s `trailingIcon`. */
    trailingIcon: ImageVector? = null,
    /** Extra room before the label (a nested entry, as the outline's H2 and H3). */
    indent: Dp = 0.dp,
) {
    val item = MenuEntry.Item(
        text, onClick, leadingIcon, trailingText, selected && !danger, enabled = true, supportingText = null, modifier = Modifier,
        highlighted = highlighted, danger = danger, trailingIcon = trailingIcon, indent = indent,
    )
    MenuItemRow(item, colors, ItemCorners(topCorner, topCorner, bottomCorner, bottomCorner), onHovered, modifier)
}

/** An item's resting corners at its position in its group. */
private data class ItemCorners(val topStart: Dp, val topEnd: Dp, val bottomEnd: Dp, val bottomStart: Dp)

@Composable
private fun MenuItemRow(
    item: MenuEntry.Item,
    colors: HikiMenuColors,
    corners: ItemCorners,
    onHovered: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val isHovered by interactionSource.collectIsHoveredAsState()
    val isFocused by interactionSource.collectIsFocusedAsState()
    val isActive = item.enabled && (isPressed || isHovered || isFocused || item.highlighted)
    val currentOnHovered by rememberUpdatedState(onHovered)
    LaunchedEffect(isHovered) { if (isHovered && item.enabled) currentOnHovered() }
    val layoutDirection = LocalLayoutDirection.current

    val shape: Shape = when {
        isActive || item.selected -> RoundedCornerShape(HikiMenuDefaults.ItemActiveCorner)
        else -> RoundedCornerShape(
            topStart = CornerSize(corners.topStart),
            topEnd = CornerSize(corners.topEnd),
            bottomEnd = CornerSize(corners.bottomEnd),
            bottomStart = CornerSize(corners.bottomStart),
        )
    }

    val containerColor = if (item.selected) colors.selectedContainer else Color.Transparent
    val textColor = when {
        item.danger -> colors.danger
        item.selected -> colors.selectedContent
        else -> colors.itemText
    }
    // The leading icon follows a danger item's label; its trailing text and supporting text keep the icon colour.
    val iconColor = if (item.selected) colors.selectedContent else colors.itemIcon
    val leadingIconColor = if (item.danger) colors.danger else iconColor
    val stateLayerAlpha = when {
        !item.enabled -> 0f
        isPressed -> HikiMenuDefaults.PressedAlpha
        isFocused || item.highlighted -> HikiMenuDefaults.FocusAlpha
        isHovered -> HikiMenuDefaults.HoverAlpha
        else -> 0f
    }
    val stateLayerColor = when {
        item.danger -> colors.danger
        item.selected -> colors.selectedContent
        else -> colors.stateLayer
    }

    Row(
        modifier = modifier
            .then(item.modifier)
            .fillMaxWidth()
            .heightIn(min = HikiMenuDefaults.ItemHeight)
            .onPreviewKeyEvent { event ->
                val submenu = item.submenu ?: return@onPreviewKeyEvent false
                val opensSubmenu = if (layoutDirection == LayoutDirection.Ltr) Key.DirectionRight else Key.DirectionLeft
                if (event.type == KeyEventType.KeyDown && event.key == opensSubmenu && item.enabled) {
                    submenu.onExpandedChange(true)
                    true
                } else {
                    false
                }
            }
            .background(containerColor, shape)
            .background(stateLayerColor.copy(alpha = stateLayerAlpha), shape)
            .hoverable(interactionSource, enabled = item.enabled)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = item.enabled,
                role = if (item.checked != null) Role.Checkbox else Role.Button,
                onClick = item.onClick,
            )
            // A selected item (the current workspace, the chosen option) is announced as selected.
            .then(if (item.selected) Modifier.semantics { selected = true } else Modifier)
            .then(if (item.checked != null) Modifier.semantics { toggleableState = ToggleableState(item.checked) } else Modifier)
            .padding(horizontal = HikiMenuDefaults.ItemHorizontalPadding)
            .padding(vertical = if (item.supportingText != null) HikiMenuDefaults.TwoLineItemVerticalPadding else 0.dp)
            .then(if (item.enabled) Modifier else Modifier.alpha(HikiMenuDefaults.DisabledAlpha)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (item.indent > 0.dp) Box(modifier = Modifier.width(item.indent))
        if (item.checked != null) {
            MenuCheckbox(item.checked, item.enabled, colors, rowPressed = isPressed)
            Box(modifier = Modifier.width(HikiMenuDefaults.IconLabelGap))
        } else if (item.leadingIcon != null) {
            Box(
                modifier = Modifier.size(width = LocalMenuLeadingSlotWidth.current, height = HikiMenuDefaults.IconSize.coerceAtLeast(LocalMenuLeadingSlotWidth.current)),
                contentAlignment = Alignment.Center,
            ) {
                CompositionLocalProvider(LocalContentColor provides leadingIconColor) { item.leadingIcon.invoke() }
            }
            Box(modifier = Modifier.width(HikiMenuDefaults.IconLabelGap))
        }
        Column(Modifier.weight(1f)) {
            Text(
                text = item.text,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (item.emphasized) FontWeight.Bold else null,
                color = textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.supportingText != null) {
                Text(
                    text = item.supportingText,
                    style = MaterialTheme.typography.bodySmall,
                    color = iconColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (item.trailingText != null) {
            Box(modifier = Modifier.width(HikiMenuDefaults.TrailingTextGap))
            Text(
                text = item.trailingText,
                style = MaterialTheme.typography.labelSmall,
                color = iconColor,
                maxLines = 1,
            )
        }
        if (item.trailingIcon != null) {
            Box(modifier = Modifier.width(HikiMenuDefaults.TrailingTextGap))
            Icon(item.trailingIcon, contentDescription = null, tint = iconColor, modifier = Modifier.size(HikiMenuDefaults.IconSize))
        }
        if (item.trailingContent != null) {
            Box(modifier = Modifier.width(HikiMenuDefaults.TrailingTextGap))
            item.trailingContent.invoke()
        }
        if (item.submenu != null) {
            Box(modifier = Modifier.width(HikiMenuDefaults.TrailingTextGap))
            Icon(
                imageVector = EditorSymbols.ArrowRight,
                contentDescription = null,
                tint = iconColor,
                modifier = Modifier.size(HikiMenuDefaults.IconSize).then(
                    if (layoutDirection == LayoutDirection.Rtl) Modifier.scale(scaleX = -1f, scaleY = 1f) else Modifier,
                ),
            )
        }
    }
}

/**
 * The leading checkbox of a [HikiMenuGroupScope.checkboxItem]: the M3 checkbox (18 dp box) centred in the 20 dp icon
 * slot, so its label starts where the labels of items with an icon start; its 40 dp circular state layer overhangs the
 * slot (hover over it 0.08, the row pressed 0.10). Checked: the menu's selected colours; disabled: `onSurface` (the
 * row's 38 % applies on top, as M3's disabled 38 %), the check mark in `surface`.
 */
@Composable
private fun MenuCheckbox(checked: Boolean, enabled: Boolean, colors: HikiMenuColors, rowPressed: Boolean) {
    val colorScheme = MaterialTheme.colorScheme
    val circleInteraction = remember { MutableInteractionSource() }
    val circleHovered by circleInteraction.collectIsHoveredAsState()
    val circleAlpha = when {
        !enabled -> 0f
        rowPressed -> HikiMenuDefaults.PressedAlpha
        circleHovered -> HikiMenuDefaults.HoverAlpha
        else -> 0f
    }
    val boxColors = CheckboxDefaults.colors().copy(
        checkedCheckmarkColor = if (enabled) colors.selectedContent else colorScheme.surface,
        uncheckedCheckmarkColor = Color.Transparent,
        checkedBoxColor = colors.selectedContainer,
        uncheckedBoxColor = Color.Transparent,
        disabledCheckedBoxColor = colorScheme.onSurface,
        disabledUncheckedBoxColor = Color.Transparent,
        disabledIndeterminateBoxColor = colorScheme.onSurface,
        checkedBorderColor = colors.selectedContainer,
        uncheckedBorderColor = colors.itemText,
        disabledBorderColor = colorScheme.onSurface,
        disabledUncheckedBorderColor = colorScheme.onSurface,
        disabledIndeterminateBorderColor = colorScheme.onSurface,
    )
    Box(Modifier.size(HikiMenuDefaults.IconSize).wrapContentSize(unbounded = true), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .size(HikiMenuDefaults.CheckboxStateLayer)
                .clip(CircleShape)
                .background(colors.stateLayer.copy(alpha = circleAlpha))
                .hoverable(circleInteraction, enabled = enabled),
            contentAlignment = Alignment.Center,
        ) {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                Checkbox(checked = checked, onCheckedChange = null, enabled = enabled, colors = boxColors)
            }
        }
    }
}

/** A submenu's own popup beside its item; it never takes focus (the owner drives the keyboard). */
@Composable
private fun SubmenuPopup(submenu: MenuEntry.Submenu) {
    val density = LocalDensity.current
    val positionProvider = remember(density) {
        with(density) {
            BesideAnchorPositionProvider(
                horizontalGap = (HikiMenuDefaults.GroupHorizontalPadding + HikiMenuDefaults.GroupGap).roundToPx(),
                verticalShift = HikiMenuDefaults.GroupVerticalPadding.roundToPx(),
            )
        }
    }
    Popup(
        popupPositionProvider = positionProvider,
        properties = PopupProperties(focusable = false, dismissOnClickOutside = false),
    ) {
        HikiMenuContent(arrowKeysMoveFocus = false, content = submenu.content)
    }
}

/**
 * A submenu's position: beside its item (the anchor), past the parent group's padding and the 2 dp group gap, its
 * first item level with the parent item; on the other side when it does not fit, kept inside the window.
 */
private class BesideAnchorPositionProvider(private val horizontalGap: Int, private val verticalShift: Int) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val afterX = anchorBounds.right + horizontalGap
        val beforeX = anchorBounds.left - horizontalGap - popupContentSize.width
        val fitsAfter = afterX + popupContentSize.width <= windowSize.width
        val fitsBefore = beforeX >= 0
        val positionX = if (layoutDirection == LayoutDirection.Ltr) {
            if (fitsAfter || !fitsBefore) afterX else beforeX
        } else {
            if (fitsBefore || !fitsAfter) beforeX else afterX
        }
        val maxX = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val maxY = (windowSize.height - popupContentSize.height).coerceAtLeast(0)
        return IntOffset(positionX.coerceIn(0, maxX), (anchorBounds.top - verticalShift).coerceIn(0, maxY))
    }
}

/** Opens below the anchor, start-aligned, clamped into the window. */
internal class BelowAnchorPositionProvider : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val startX = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.left else anchorBounds.right - popupContentSize.width
        val maxX = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val belowY = anchorBounds.bottom
        val aboveY = anchorBounds.top - popupContentSize.height
        val positionY = when {
            belowY + popupContentSize.height <= windowSize.height -> belowY
            aboveY >= 0 -> aboveY
            else -> (windowSize.height - popupContentSize.height).coerceAtLeast(0)
        }
        return IntOffset(startX.coerceIn(0, maxX), positionY)
    }
}
