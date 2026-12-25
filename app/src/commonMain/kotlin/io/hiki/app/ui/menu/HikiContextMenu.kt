package io.hiki.app.ui.menu

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlin.math.roundToInt

/*
 * Hiki's context menu (docs/ui-formatting-bar.md, "Context menu"): the HikiMenu visuals at the pointer, replacing
 * Compose's own text context menu (on desktop an AWT-like white list, on the web Compose's built-in menu).
 *
 * How it replaces Compose's menu: an area catches the secondary-button press in the Initial pass (before the text
 * field below it sees the press) and consumes it, so Compose's right-click detectors, which ignore consumed presses,
 * never open their menu. Shift+F10 and the context-menu key open it at the caret.
 *
 * The popup does not take focus: the text field keeps focus and its selection (the page title commits and reformats
 * on blur, and the editor's blocks deactivate). The keys reach the field's area first, which moves the menu's
 * highlight (↑/↓), chooses (Enter/Space) and closes (Esc); the highlight is drawn with the focus state layer
 * ([HikiMenuGroupScope.item]'s `highlighted`), since "selected" marks a current choice (the block kind in "Turn into").
 * An item with a [ContextMenuItem.submenu] opens it beside itself (HikiMenu's cascading submenu): hover, click, → or
 * Enter; ← and Esc close only the submenu.
 */

/** Test tag of an open context menu's container. */
const val CONTEXT_MENU_TAG = "hiki-context-menu"

/**
 * One context-menu item. [trailingText] is the keyboard shortcut. [selected] marks the current choice (in a submenu).
 * With [submenu] the item opens those items beside it instead of running [onClick].
 */
class ContextMenuItem(
    val text: String,
    val enabled: Boolean,
    val onClick: () -> Unit,
    val leadingIcon: (@Composable () -> Unit)? = null,
    val trailingText: String? = null,
    val selected: Boolean = false,
    val submenu: List<ContextMenuItem>? = null,
    /** A destructive item (delete), drawn in `error` (HikiMenu's danger items). */
    val danger: Boolean = false,
    /** The most likely choice, its label in bold. */
    val emphasized: Boolean = false,
    /** A line of small text that can't be chosen (a grammar rule's reason); give it with [enabled] false. */
    val isNote: Boolean = false,
)

/** A context menu's groups of items; built when it opens and again on every recomposition while open. */
typealias ContextMenuGroups = List<List<ContextMenuItem>>

/**
 * The text line a context menu must not cover ([top] to [bottom], in the same coordinates as the menu's position), so
 * the clicked text stays visible: the menu opens below it, else above it.
 */
data class MenuAvoidLine(val top: Float, val bottom: Float)

/**
 * Where a context menu is open and which item the keyboard highlights.
 *
 * [isWhileTyping]: the menu is open over a text the user goes on writing (the spelling corrections, ui-spelling.md):
 * Tab and Shift+Tab move the highlight, and Space, ← and → belong to the text like every other key: they close the menu.
 */
@Stable
class HikiContextMenuState(private val isWhileTyping: Boolean = false, private val onClose: () -> Unit = {}) {
    /** The menu's top-left corner in the coordinates of the layout holding [HikiContextMenuPopup]; null: closed. */
    var position: Offset? by mutableStateOf(null)
        private set

    /** Index (over all items) of the keyboard-highlighted item, -1 for none (opened with the pointer). */
    var highlighted: Int by mutableIntStateOf(-1)
        private set

    /** Index (over all items) of the item whose submenu is open, -1 for none. */
    var openSubmenu: Int by mutableIntStateOf(-1)
        private set

    /** Index of the keyboard-highlighted item in the open submenu, -1 for none (opened by hovering). */
    var submenuHighlighted: Int by mutableIntStateOf(-1)
        private set

    /** The line the open menu keeps clear of (null: it opens at [position], like a menu over a sidebar row). */
    var avoidLine: MenuAvoidLine? by mutableStateOf(null)
        private set

    /** Where the menu was last opened (kept after it closes, for an item that opens a follow-up menu there). */
    var lastPosition: Offset? = null
        private set

    val isOpen: Boolean get() = position != null

    /** Opens at [at] (the pointer, or the caret for the keyboard), kept clear of [avoidLine] when given. */
    fun open(at: Offset, fromKeyboard: Boolean, groups: ContextMenuGroups, avoidLine: MenuAvoidLine? = null) {
        position = at
        this.avoidLine = avoidLine
        lastPosition = at
        closeSubmenu()
        highlighted = if (fromKeyboard) groups.flatten().indexOfFirst { it.enabled } else -1
    }

    fun close() {
        position = null
        highlighted = -1
        closeSubmenu()
        onClose()
    }

    /** Opens the submenu of item [index]; [fromKeyboard] highlights its selected (else first enabled) item. */
    fun openSubmenu(index: Int, items: List<ContextMenuItem>, fromKeyboard: Boolean) {
        val submenu = items.getOrNull(index)?.takeIf { it.enabled }?.submenu ?: return
        openSubmenu = index
        if (fromKeyboard) highlighted = index
        submenuHighlighted = when {
            !fromKeyboard -> -1
            submenu.any { it.selected && it.enabled } -> submenu.indexOfFirst { it.selected && it.enabled }
            else -> submenu.indexOfFirst { it.enabled }
        }
    }

    fun closeSubmenu() {
        openSubmenu = -1
        submenuHighlighted = -1
    }

    /**
     * While open: ↑/↓ move the highlight over the enabled items, Enter/Space choose, Esc and Tab close; other keys
     * close the menu and go on to the field. Returns true if the key was used.
     */
    fun handleKey(event: KeyEvent, groups: ContextMenuGroups): Boolean {
        if (!isOpen) return false
        if (event.type != KeyEventType.KeyDown) return event.key in MenuKeys
        val items = groups.flatten()
        val submenu = items.getOrNull(openSubmenu)?.submenu
        if (submenu != null && submenuHighlighted >= 0 && handleSubmenuKey(event.key, submenu)) return true
        if (isWhileTyping) {
            when (event.key) {
                Key.Tab -> {
                    highlighted = nextEnabled(items, highlighted, if (event.isShiftPressed) -1 else 1)
                    return true
                }
                Key.Spacebar, Key.DirectionLeft, Key.DirectionRight -> {
                    close()
                    return false
                }
            }
        }
        when (event.key) {
            Key.DirectionDown -> { closeSubmenu(); highlighted = nextEnabled(items, highlighted, 1) }
            Key.DirectionUp -> { closeSubmenu(); highlighted = nextEnabled(items, highlighted, -1) }
            Key.DirectionRight -> openSubmenu(highlighted, items, fromKeyboard = true)
            Key.DirectionLeft -> closeSubmenu()
            Key.Enter, Key.NumPadEnter, Key.Spacebar -> {
                val item = items.getOrNull(highlighted)?.takeIf { it.enabled }
                when {
                    item == null -> return true
                    item.submenu != null -> openSubmenu(highlighted, items, fromKeyboard = true)
                    else -> {
                        close()
                        item.onClick()
                    }
                }
            }
            Key.Escape -> if (openSubmenu >= 0) closeSubmenu() else close()
            Key.Tab -> close()
            in ModifierKeys -> return false
            else -> {
                close()
                return false
            }
        }
        return true
    }

    /** Keys while the keyboard is in the open [submenu]; false: not used here (Tab and other keys go on as usual). */
    private fun handleSubmenuKey(key: Key, submenu: List<ContextMenuItem>): Boolean {
        when (key) {
            Key.DirectionDown -> submenuHighlighted = nextEnabled(submenu, submenuHighlighted, 1)
            Key.DirectionUp -> submenuHighlighted = nextEnabled(submenu, submenuHighlighted, -1)
            Key.DirectionLeft, Key.Escape -> closeSubmenu()
            Key.DirectionRight -> Unit
            Key.Enter, Key.NumPadEnter, Key.Spacebar -> {
                val item = submenu.getOrNull(submenuHighlighted)?.takeIf { it.enabled } ?: return true
                close()
                item.onClick()
            }
            else -> return false
        }
        return true
    }

    /** The next enabled item from [from] in direction [step], wrapping; [from] itself if none is enabled. */
    private fun nextEnabled(items: List<ContextMenuItem>, from: Int, step: Int): Int {
        if (items.none { it.enabled }) return from
        var index = from
        do {
            index = when {
                index < 0 && step > 0 -> 0
                index < 0 -> items.lastIndex
                else -> (index + step + items.size) % items.size
            }
        } while (!items[index].enabled)
        return index
    }

    private companion object {
        val MenuKeys = setOf(
            Key.DirectionDown, Key.DirectionUp, Key.DirectionLeft, Key.DirectionRight,
            Key.Enter, Key.NumPadEnter, Key.Spacebar, Key.Escape, Key.Tab,
        )
        val ModifierKeys = setOf(
            Key.ShiftLeft, Key.ShiftRight, Key.CtrlLeft, Key.CtrlRight, Key.AltLeft, Key.AltRight, Key.MetaLeft, Key.MetaRight,
        )
    }
}

/** Shift+F10 or the context-menu key (key down, no other modifier). */
fun KeyEvent.isContextMenuKey(): Boolean {
    if (type != KeyEventType.KeyDown || isCtrlPressed || isMetaPressed || isAltPressed) return false
    return (key == Key.F10 && isShiftPressed) || (key == Key.Menu && !isShiftPressed)
}

/**
 * Waits for secondary-button presses in the Initial pass and consumes them (also their moves and release), so that
 * nothing below handles them. [onPress] gets the position in this pointer input's coordinates.
 */
suspend fun PointerInputScope.consumeSecondaryPresses(
    /** Whether a press at this position is this area's (others are left to the layouts below). */
    accepts: (Offset) -> Boolean = { true },
    onPress: (Offset) -> Unit,
) {
    awaitPointerEventScope {
        var tracking = false
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change: PointerInputChange = event.changes.firstOrNull() ?: continue
            if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed && !change.isConsumed && accepts(change.position)) {
                event.changes.forEach { it.consume() }
                tracking = true
                onPress(change.position)
            } else if (tracking) {
                event.changes.forEach { it.consume() }
                if (event.changes.none { it.pressed }) tracking = false
            }
        }
    }
}

/**
 * The open menu, at [HikiContextMenuState.position] in the coordinates of the layout this is placed in (it opens
 * towards the bottom-end and flips when it does not fit the window). It never takes focus. [placement] places it another
 * way; [maxHeight] makes it scroll from there on.
 */
@Composable
fun HikiContextMenuPopup(state: HikiContextMenuState, groups: ContextMenuGroups, placement: PopupPositionProvider? = null, maxHeight: Dp = Dp.Unspecified) {
    val position = state.position ?: return
    val avoidLine = state.avoidLine
    val gap = with(LocalDensity.current) { ContextMenuLineGap.roundToPx() }
    val positionProvider = remember(position, avoidLine, gap) {
        if (avoidLine == null) {
            AtPositionProvider(position.round())
        } else {
            ClearOfLinePositionProvider(position.round(), avoidLine.top.roundToInt(), avoidLine.bottom.roundToInt(), gap)
        }
    }
    Popup(
        popupPositionProvider = placement ?: positionProvider,
        onDismissRequest = state::close,
        properties = PopupProperties(focusable = false, dismissOnClickOutside = true),
    ) {
        Box(Modifier.testTag(CONTEXT_MENU_TAG)) {
            HikiMenuContent(arrowKeysMoveFocus = false, maxHeight = maxHeight) {
                var itemIndex = 0
                groups.filter { it.isNotEmpty() }.forEach { items ->
                    group {
                        items.forEach { contextItem ->
                            val index = itemIndex++
                            val submenuItems = contextItem.submenu
                            if (contextItem.isNote) {
                                note(contextItem.text)
                            } else if (submenuItems == null) {
                                contextMenuItem(contextItem, highlighted = index == state.highlighted) { state.close() }
                            } else {
                                submenu(
                                    text = contextItem.text,
                                    expanded = index == state.openSubmenu,
                                    onExpandedChange = { expand ->
                                        if (expand) state.openSubmenu(index, groups.flatten(), fromKeyboard = false) else state.closeSubmenu()
                                    },
                                    leadingIcon = contextItem.leadingIcon,
                                    trailingText = contextItem.trailingText,
                                    enabled = contextItem.enabled,
                                    highlighted = index == state.highlighted,
                                ) {
                                    group {
                                        submenuItems.forEachIndexed { submenuIndex, submenuItem ->
                                            contextMenuItem(submenuItem, highlighted = submenuIndex == state.submenuHighlighted) { state.close() }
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
}

private fun HikiMenuGroupScope.note(text: String) = custom { colors ->
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = colors.itemText,
        modifier = Modifier.padding(horizontal = HikiMenuDefaults.ItemHorizontalPadding, vertical = 8.dp),
    )
}

private fun HikiMenuGroupScope.contextMenuItem(contextItem: ContextMenuItem, highlighted: Boolean, closeMenu: () -> Unit) {
    item(
        text = contextItem.text,
        leadingIcon = contextItem.leadingIcon,
        trailingText = contextItem.trailingText,
        enabled = contextItem.enabled,
        selected = contextItem.selected,
        highlighted = highlighted,
        danger = contextItem.danger,
        emphasized = contextItem.emphasized,
        onClick = {
            closeMenu()
            contextItem.onClick()
        },
    )
}

/** The space between a context menu and the line it keeps clear of (proposed — for user review). */
internal val ContextMenuLineGap = 4.dp

/** Top-left at [offset] from the anchor's top-left; flipped to the left / above when it would leave the window, else kept inside it. */
internal class AtPositionProvider(private val offset: IntOffset) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset = contextMenuPosition(anchorBounds, windowSize, layoutDirection, popupContentSize, offset, offset.y, offset.y, gap = 0)
}

/** Starting at [offset]'s x, [gap] below the line [lineTop]..[lineBottom] (from the anchor's top), else above it. */
internal class ClearOfLinePositionProvider(
    private val offset: IntOffset,
    private val lineTop: Int,
    private val lineBottom: Int,
    private val gap: Int,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset = contextMenuPosition(anchorBounds, windowSize, layoutDirection, popupContentSize, offset, lineTop, lineBottom, gap)
}

/**
 * A context menu's top-left in the window. Horizontally it starts at the pointer ([offset]'s x, from the anchor's
 * left) towards the end, flipped to the other side when it does not fit, kept inside the window. Vertically it keeps
 * clear of the line [lineTop]..[lineBottom] (from the anchor's top): [gap] below it, else [gap] above it; only when
 * neither fits it goes to the side with more room, as far from the line as the window allows (and may then cover it).
 * A line of zero height at the pointer with no gap is a menu at the pointer.
 */
internal fun contextMenuPosition(
    anchorBounds: IntRect,
    windowSize: IntSize,
    layoutDirection: LayoutDirection,
    popupContentSize: IntSize,
    offset: IntOffset,
    lineTop: Int,
    lineBottom: Int,
    gap: Int,
): IntOffset {
    val pointerX = anchorBounds.left + offset.x
    val rightwardX = if (layoutDirection == LayoutDirection.Ltr) pointerX else pointerX - popupContentSize.width
    val leftwardX = if (layoutDirection == LayoutDirection.Ltr) pointerX - popupContentSize.width else pointerX
    val positionX = when {
        rightwardX >= 0 && rightwardX + popupContentSize.width <= windowSize.width -> rightwardX
        leftwardX >= 0 && leftwardX + popupContentSize.width <= windowSize.width -> leftwardX
        else -> rightwardX
    }
    val below = anchorBounds.top + lineBottom + gap
    val aboveBottom = anchorBounds.top + lineTop - gap
    val positionY = when {
        below + popupContentSize.height <= windowSize.height -> below
        aboveBottom - popupContentSize.height >= 0 -> aboveBottom - popupContentSize.height
        windowSize.height - below >= aboveBottom -> windowSize.height - popupContentSize.height
        else -> 0
    }
    val maxX = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
    val maxY = (windowSize.height - popupContentSize.height).coerceAtLeast(0)
    return IntOffset(positionX.coerceIn(0, maxX), positionY.coerceIn(0, maxY))
}
