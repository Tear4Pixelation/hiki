package io.hiki.app.ui.menu

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.IntSize
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.platform.clipboardHasText
import io.hiki.app.platform.isApplePlatform
import io.hiki.app.platform.readClipboardText
import io.hiki.app.platform.writeClipboardText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/*
 * The context menu of a plain text field (the page title, the dialogs' fields, the link picker's search field):
 * Cut, Copy, Paste, Select all, each disabled when it does not apply (M3: shown, at 38 %), the shortcut as trailing
 * text. The edits go to the TextFieldState directly, so [TextFieldContextMenuArea]'s `afterEdit` does what the field's
 * InputTransformation does for typed text (e.g. the title's one-line clean-up).
 */

/** "Ctrl+X", or "⌘X" on Apple platforms. */
internal fun shortcutLabel(key: String, shift: Boolean = false): String =
    if (isApplePlatform()) (if (shift) "⇧⌘" else "⌘") + key else "Ctrl+" + (if (shift) "Shift+" else "") + key

/** A menu item's leading icon at the menu's icon size (20 dp). */
internal fun contextMenuIcon(icon: ImageVector): @Composable () -> Unit = {
    Icon(icon, contentDescription = null, modifier = Modifier.size(HikiMenuDefaults.IconSize))
}

/** Cut / Copy / Paste / Select all with the shared labels, icons and shortcuts. */
internal fun clipboardMenuGroup(
    canCut: Boolean,
    canCopy: Boolean,
    canPaste: Boolean,
    canSelectAll: Boolean,
    onCut: () -> Unit,
    onCopy: () -> Unit,
    onPaste: () -> Unit,
    onSelectAll: () -> Unit,
): List<ContextMenuItem> = listOf(
    ContextMenuItem("Cut", canCut, onCut, contextMenuIcon(EditorSymbols.ContentCut), shortcutLabel("X")),
    ContextMenuItem("Copy", canCopy, onCopy, contextMenuIcon(EditorSymbols.ContentCopy), shortcutLabel("C")),
    ContextMenuItem("Paste", canPaste, onPaste, contextMenuIcon(EditorSymbols.ContentPaste), shortcutLabel("V")),
    ContextMenuItem("Select all", canSelectAll, onSelectAll, contextMenuIcon(EditorSymbols.SelectAll), shortcutLabel("A")),
)

/**
 * Tracks whether Paste applies: read when a menu opens ([refresh]); unknown (the web) counts as available. Reading
 * starts undispatched, so on desktop the answer is there before the menu's first frame.
 */
internal class PasteAvailability(private val clipboard: Clipboard, private val scope: CoroutineScope) {
    var available: Boolean by mutableStateOf(true)
        private set

    fun refresh() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { available = clipboardHasText(clipboard) ?: true }
    }
}

@Composable
internal fun rememberPasteAvailability(): PasteAvailability {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    return remember(clipboard, scope) { PasteAvailability(clipboard, scope) }
}

/**
 * Hiki's context menu for a field showing [state]: right-click in [content] or Shift+F10 / the context-menu key while
 * it has focus. [focusRequester] focuses the field on a right-click. The menu keeps clear of the text line (below it,
 * else above it): [lineAt] gives the line at a y of this area (null: the whole area, right for a one-line field),
 * [caretRect] the caret in this area's coordinates for the keyboard (null: the area's left edge and whole height).
 * [afterEdit] cleans the text after a cut or paste and returns it with the caret.
 */
@Composable
fun TextFieldContextMenuArea(
    state: TextFieldState,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    lineAt: (y: Float) -> MenuAvoidLine? = { null },
    caretRect: () -> Rect? = { null },
    afterEdit: (text: String, caret: Int) -> Pair<String, Int> = { text, caret -> text to caret },
    content: @Composable () -> Unit,
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val menuState = remember { HikiContextMenuState() }
    val paste = rememberPasteAvailability()
    var areaSize by remember { mutableStateOf(IntSize.Zero) }
    // The pointer handler below lives as long as the field; it reads the latest parameters.
    val currentFocusRequester by rememberUpdatedState(focusRequester)
    val currentAfterEdit by rememberUpdatedState(afterEdit)
    val currentLineAt by rememberUpdatedState(lineAt)

    fun replaceSelection(replacement: String) {
        val selection = state.selection
        val edited = state.text.toString().replaceRange(selection.min, selection.max, replacement)
        val (cleaned, caret) = currentAfterEdit(edited, selection.min + replacement.length)
        state.edit {
            replace(0, length, cleaned)
            this.selection = TextRange(caret)
        }
    }

    fun selectedText(): String {
        val selection = state.selection
        return state.text.substring(selection.min, selection.max)
    }

    fun groups(): ContextMenuGroups {
        val hasSelection = !state.selection.collapsed
        return listOf(
            clipboardMenuGroup(
                canCut = hasSelection,
                canCopy = hasSelection,
                canPaste = paste.available,
                canSelectAll = state.selection.length != state.text.length,
                onCut = {
                    val text = selectedText()
                    scope.launch { writeClipboardText(clipboard, text) }
                    replaceSelection("")
                },
                onCopy = {
                    val text = selectedText()
                    scope.launch { writeClipboardText(clipboard, text) }
                },
                onPaste = {
                    scope.launch {
                        val text = readClipboardText(clipboard) ?: return@launch
                        replaceSelection(text)
                    }
                },
                onSelectAll = { state.edit { selection = TextRange(0, length) } },
            ),
        )
    }

    fun wholeArea() = MenuAvoidLine(0f, areaSize.height.toFloat())

    fun open(at: Offset, fromKeyboard: Boolean, avoidLine: MenuAvoidLine) {
        paste.refresh()
        menuState.open(at, fromKeyboard, groups(), avoidLine)
    }

    Box(
        modifier
            .onSizeChanged { areaSize = it }
            .pointerInput(state) {
                consumeSecondaryPresses { position ->
                    currentFocusRequester?.let { requester -> runCatching { requester.requestFocus() } }
                    open(position, fromKeyboard = false, currentLineAt(position.y) ?: wholeArea())
                }
            }
            .onPreviewKeyEvent { event ->
                when {
                    menuState.handleKey(event, groups()) -> true
                    event.isContextMenuKey() -> {
                        val caret = caretRect()
                        if (caret != null) {
                            open(caret.bottomLeft, fromKeyboard = true, MenuAvoidLine(caret.top, caret.bottom))
                        } else {
                            open(Offset(0f, areaSize.height.toFloat()), fromKeyboard = true, wholeArea())
                        }
                        true
                    }
                    else -> false
                }
            },
        propagateMinConstraints = true,
    ) {
        content()
        HikiContextMenuPopup(menuState, if (menuState.isOpen) groups() else emptyList())
    }
}
