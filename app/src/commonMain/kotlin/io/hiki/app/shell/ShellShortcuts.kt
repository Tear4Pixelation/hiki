package io.hiki.app.shell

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
import androidx.compose.ui.input.pointer.isBackPressed
import androidx.compose.ui.input.pointer.isForwardPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.Modifier

/**
 * Shell-wide shortcuts: undo/redo for the page tree, global search, the TEMPORARY remote-edit simulation, Settings
 * (Ctrl+,) and Find (Ctrl+F, used only by an open overlay such as Settings' "Search settings").
 */
/**
 * The window-level shortcuts; [Share] is Ctrl+Shift+S (ui-share.md §1: opens the open page's Share dialog),
 * [CommandPalette] is Ctrl+/ (the command palette, search's look with actions), [Outline] is Ctrl+Shift+O (the open
 * page's outline, docs/ui-outline.md).
 */
enum class ShellShortcut {
    Undo, Redo, Search, SimulateRemoteEdit, Settings, Find, Share, CommandPalette, Export, NavigateBack, NavigateForward, Outline,

    /** Ctrl+Shift+, (⌘⇧,): Workspace settings (ui-settings-split.md §2.5); the app root handles it like Settings. */
    WorkspaceSettings,

    /** Ctrl+= or Ctrl++ (desktop only; the browser owns them): Settings → Appearance → Interface scale one step up. */
    InterfaceScaleUp,

    /** Ctrl+− (desktop only): Interface scale one step down. */
    InterfaceScaleDown,

    /** Ctrl+0 (desktop only): Interface scale back to 100 %. */
    InterfaceScaleReset,

    /** Ctrl+Alt+S (⌥⌘S): Save iteration… for the open page (docs/ui-iterations.md §1). */
    SaveIteration,

    /** Ctrl+Alt+H (⌥⌘H): open or close the open page's Iterations panel (docs/ui-iterations.md §1). */
    Iterations,

    /** Ctrl+H (⌘⌥F on Apple, where ⌘H is the system's): the page's find bar with its replace row (docs/ui-find-replace.md §1). */
    Replace,

    /** F3 / Ctrl+G: the find bar's next match, only while it is open (else the browser keeps Ctrl+G). */
    FindNext,

    /** Shift+F3 / Ctrl+Shift+G: the find bar's previous match, only while it is open. */
    FindPrevious,

    /** Alt+C (⌥⌘C on Apple): the find bar's Match case, only while it is open (docs/ui-find-replace.md §1). */
    FindMatchCase,

    /** Alt+W (⌥⌘W): the find bar's Whole word, only while it is open. */
    FindWholeWord,

    /** Alt+R (⌥⌘R): the find bar's Regex, only while it is open. */
    FindRegex,

    /** F7: the open page's Spelling sidebar (docs/ui-spelling.md). */
    Spelling,

    /** Ctrl+. (Ctrl on Apple too): the corrections of the word at the caret, else of the page's next mistake. */
    SpellingCorrections,
    ;

    /** One of the interface scale shortcuts, which work whatever is open (ui-settings.md §2.1). */
    val isInterfaceScale: Boolean get() = this == InterfaceScaleUp || this == InterfaceScaleDown || this == InterfaceScaleReset
}

/**
 * Back / forward through the visited pages ([NavigationHistory]): Alt+← / Alt+→ on Windows and Linux, ⌘[ / ⌘] on macOS
 * (where Alt+← moves the caret by a word). No other modifier may be held.
 */
fun navigationShortcutFor(isLeft: Boolean, isRight: Boolean, isLeftBracket: Boolean, isRightBracket: Boolean, isApple: Boolean, isCtrlPressed: Boolean, isMetaPressed: Boolean, isShiftPressed: Boolean, isAltPressed: Boolean): ShellShortcut? {
    if (isShiftPressed) return null
    return if (isApple) {
        if (!isMetaPressed || isCtrlPressed || isAltPressed) return null
        when {
            isLeftBracket -> ShellShortcut.NavigateBack
            isRightBracket -> ShellShortcut.NavigateForward
            else -> null
        }
    } else {
        if (!isAltPressed || isCtrlPressed || isMetaPressed) return null
        when {
            isLeft -> ShellShortcut.NavigateBack
            isRight -> ShellShortcut.NavigateForward
            else -> null
        }
    }
}

/** The label of back's ([back]) or forward's key: "Alt+←" / "Alt+→", on Apple "⌘[" / "⌘]". */
fun navigationShortcutLabel(back: Boolean, isApple: Boolean): String = when {
    isApple -> if (back) "⌘[" else "⌘]"
    else -> if (back) "Alt+←" else "Alt+→"
}

/** [navigationShortcutFor] for a Compose key event (key down only). */
fun navigationShortcutFor(event: KeyEvent, isApple: Boolean = io.hiki.app.platform.isApplePlatform()): ShellShortcut? {
    if (event.type != KeyEventType.KeyDown) return null
    return navigationShortcutFor(
        isLeft = event.key == Key.DirectionLeft,
        isRight = event.key == Key.DirectionRight,
        isLeftBracket = event.key == Key.LeftBracket,
        isRightBracket = event.key == Key.RightBracket,
        isApple = isApple,
        isCtrlPressed = event.isCtrlPressed,
        isMetaPressed = event.isMetaPressed,
        isShiftPressed = event.isShiftPressed,
        isAltPressed = event.isAltPressed,
    )
}

/**
 * The mouse's Back and Forward buttons (desktop) as [ShellShortcut.NavigateBack] / [ShellShortcut.NavigateForward]. Seen
 * in the initial pass, so they work over the editor and every other child; a used press is consumed.
 */
fun Modifier.navigationMouseButtons(shortcuts: ShellShortcuts): Modifier = pointerInput(shortcuts) {
    awaitPointerEventScope {
        var wasBackPressed = false
        var wasForwardPressed = false
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val isBackPressed = event.buttons.isBackPressed
            val isForwardPressed = event.buttons.isForwardPressed
            if (event.type == PointerEventType.Press) {
                val shortcut = when {
                    isBackPressed && !wasBackPressed -> ShellShortcut.NavigateBack
                    isForwardPressed && !wasForwardPressed -> ShellShortcut.NavigateForward
                    else -> null
                }
                if (shortcut != null && shortcuts.dispatch(shortcut)) event.changes.forEach { change -> change.consume() }
            }
            wasBackPressed = isBackPressed
            wasForwardPressed = isForwardPressed
        }
    }
}

/**
 * Which [ShellShortcut] a key combination is: Ctrl (or Cmd) + Z undoes, + Shift + Z or + Y redoes, + K opens or closes
 * search (docs/ui-search.md), + / opens or closes the command palette (with or without Shift: layouts such as German
 * type `/` with Shift), + Shift + S opens Share, + Shift + E opens Export for the open page (docs/export.md);
 * + Shift + O opens the page's outline (docs/ui-outline.md);
 * + = (or +, with or without Shift) / + - / + 0 make the interface scale larger, smaller or 100 % (ui-settings.md §2.1;
 * only the desktop window hook sends these keys, the browser keeps its zoom);
 * + Alt + S saves an iteration of the open page, + Alt + H opens or closes its Iterations (docs/ui-iterations.md §1);
 * TEMPORARY: Ctrl+Shift+Alt+D simulates a remote rename of the open page (PageTreeStore.simulateRemoteEdit). [key] is a
 * lower-case letter or the key's character.
 */
fun shellShortcutFor(key: Char, isPrimaryModifierPressed: Boolean, isShiftPressed: Boolean, isAltPressed: Boolean): ShellShortcut? {
    if (!isPrimaryModifierPressed) return null
    return when {
        key == 'd' && isShiftPressed && isAltPressed -> ShellShortcut.SimulateRemoteEdit
        key == 's' && isAltPressed && !isShiftPressed -> ShellShortcut.SaveIteration
        key == 'h' && isAltPressed && !isShiftPressed -> ShellShortcut.Iterations
        // ⌘⌥F on Apple (Ctrl+Alt+F elsewhere does the same: harmless, and one rule for every keyboard).
        key == 'f' && isAltPressed && !isShiftPressed -> ShellShortcut.Replace
        isAltPressed -> null
        key == 'h' && !isShiftPressed -> ShellShortcut.Replace
        key == 'g' -> if (isShiftPressed) ShellShortcut.FindPrevious else ShellShortcut.FindNext
        key == 's' && isShiftPressed -> ShellShortcut.Share
        key == 'e' && isShiftPressed -> ShellShortcut.Export
        key == 'o' && isShiftPressed -> ShellShortcut.Outline
        key == 'z' && isShiftPressed -> ShellShortcut.Redo
        key == 'z' -> ShellShortcut.Undo
        key == 'y' && !isShiftPressed -> ShellShortcut.Redo
        key == 'k' && !isShiftPressed -> ShellShortcut.Search
        key == ',' && !isShiftPressed -> ShellShortcut.Settings
        key == ',' -> ShellShortcut.WorkspaceSettings
        key == 'f' && !isShiftPressed -> ShellShortcut.Find
        key == '/' -> ShellShortcut.CommandPalette
        key == '=' || key == '+' -> ShellShortcut.InterfaceScaleUp
        key == '-' && !isShiftPressed -> ShellShortcut.InterfaceScaleDown
        key == '0' && !isShiftPressed -> ShellShortcut.InterfaceScaleReset
        else -> null
    }
}

/**
 * The find bar's option toggles (docs/ui-find-replace.md §1): Alt + C / W / R, ⌥⌘ + the letter on Apple (Option alone
 * types a character there). Window-level, so they work wherever the focus is while the bar is open; the shell claims
 * them only then. On the web they must be: Compose's hidden text input takes Alt + a letter for typed text.
 */
fun findOptionShortcutFor(key: Char, isAltPressed: Boolean, isCtrlPressed: Boolean, isMetaPressed: Boolean, isShiftPressed: Boolean, isApple: Boolean): ShellShortcut? {
    if (!isAltPressed || isCtrlPressed || isShiftPressed || isMetaPressed != isApple) return null
    return when (key) {
        'c' -> ShellShortcut.FindMatchCase
        'w' -> ShellShortcut.FindWholeWord
        'r' -> ShellShortcut.FindRegex
        else -> null
    }
}

/** [shellShortcutFor] for a Compose key event (key down only). Ctrl on Linux/Windows, Cmd on macOS. */
fun shellShortcutFor(event: KeyEvent): ShellShortcut? {
    if (event.type != KeyEventType.KeyDown) return null
    navigationShortcutFor(event)?.let { return it }
    val optionLetter = when (event.key) {
        Key.C -> 'c'
        Key.W -> 'w'
        Key.R -> 'r'
        else -> null
    }
    if (optionLetter != null) {
        findOptionShortcutFor(optionLetter, event.isAltPressed, event.isCtrlPressed, event.isMetaPressed, event.isShiftPressed, io.hiki.app.platform.isApplePlatform())?.let { return it }
    }
    // F3 / Shift+F3: the find bar's next / previous match (docs/ui-find-replace.md §1).
    if (event.key == Key.F3 && !event.isCtrlPressed && !event.isMetaPressed && !event.isAltPressed) {
        return if (event.isShiftPressed) ShellShortcut.FindPrevious else ShellShortcut.FindNext
    }
    // F7: the Spelling sidebar. Ctrl+. (⌘. is the system's on Apple): the corrections (docs/ui-spelling.md).
    if (event.key == Key.F7 && !event.isCtrlPressed && !event.isMetaPressed && !event.isAltPressed && !event.isShiftPressed) return ShellShortcut.Spelling
    if (event.key == Key.Period && event.isCtrlPressed && !event.isMetaPressed && !event.isAltPressed && !event.isShiftPressed) return ShellShortcut.SpellingCorrections
    val letter = when (event.key) {
        Key.Z -> 'z'
        Key.Y -> 'y'
        Key.D -> 'd'
        Key.K -> 'k'
        Key.Comma -> ','
        Key.F -> 'f'
        Key.S -> 's'
        Key.E -> 'e'
        Key.O -> 'o'
        Key.H -> 'h'
        Key.G -> 'g'
        Key.Slash -> '/'
        Key.Equals, Key.Plus, Key.NumPadAdd -> '='
        Key.Minus, Key.NumPadSubtract -> '-'
        Key.Zero, Key.NumPad0 -> '0'
        else -> return null
    }
    return shellShortcutFor(letter, event.isCtrlPressed || event.isMetaPressed, event.isShiftPressed, event.isAltPressed)
}

/**
 * Delivers the shell shortcuts from the window level, independent of which composable has focus
 * (desktop: `Window(onPreviewKeyEvent)`; web: a capture-phase `keydown` listener on `window`). The app shell
 * registers the handler while it is shown.
 *
 * Text fields that have their own undo (the editor, M5) take the undo keys over with [claimTextUndo] while
 * they are focused; dialogs do the same implicitly (the shell does not handle shortcuts while one is open).
 */
class ShellShortcuts {
    private var handler: ((ShellShortcut) -> Boolean)? = null
    private var settingsHandler: (() -> Boolean)? = null
    private var workspaceSettingsHandler: (() -> Boolean)? = null
    private var interfaceScaleHandler: ((ShellShortcut) -> Boolean)? = null
    private var overlayHandler: ((ShellShortcut) -> Boolean)? = null
    private val textUndoOwners = LinkedHashSet<Any>()

    /**
     * The platform's history that page navigation mirrors (web: the browser's; set by the web root before the shell
     * shows); null: the shell's [NavigationHistory] alone (desktop, Android).
     */
    var platformHistory: PlatformNavigationHistory? = null

    /**
     * Handles [shortcut]; true if it was used (the platform then stops the key event). An open overlay (Settings) gets
     * every shortcut first and decides alone: nothing reaches the shell underneath it.
     */
    fun dispatch(shortcut: ShellShortcut): Boolean {
        // The interface scale keys work whatever is open, Settings included: Ctrl+0 is the way back from a scale too large
        // to reach the setting.
        if (shortcut.isInterfaceScale) return interfaceScaleHandler?.invoke(shortcut) ?: false
        overlayHandler?.let { overlay -> return overlay(shortcut) }
        if (shortcut == ShellShortcut.Settings) return settingsHandler?.invoke() ?: false
        if (shortcut == ShellShortcut.WorkspaceSettings) return workspaceSettingsHandler?.invoke() ?: false
        val isUndoKey = shortcut == ShellShortcut.Undo || shortcut == ShellShortcut.Redo
        if (isUndoKey && textUndoOwners.isNotEmpty()) return false
        return handler?.invoke(shortcut) ?: false
    }

    /** [dispatch] for a Compose key event. */
    fun dispatch(event: KeyEvent): Boolean = shellShortcutFor(event)?.let(::dispatch) ?: false

    /** While [owner] holds a claim, Ctrl+Z / Ctrl+Shift+Z / Ctrl+Y go to the focused text field instead. */
    fun claimTextUndo(owner: Any) {
        textUndoOwners.add(owner)
    }

    fun releaseTextUndo(owner: Any) {
        textUndoOwners.remove(owner)
    }

    internal fun register(newHandler: (ShellShortcut) -> Boolean) {
        handler = newHandler
    }

    internal fun unregister(oldHandler: (ShellShortcut) -> Boolean) {
        if (handler === oldHandler) handler = null
    }

    /** Ctrl+, (Cmd+,): opens Settings, whatever is shown (the app root registers it). */
    fun registerSettings(open: () -> Boolean) {
        settingsHandler = open
    }

    fun unregisterSettings(open: () -> Boolean) {
        if (settingsHandler === open) settingsHandler = null
    }

    /** Ctrl+Shift+, (⌘⇧,): opens Workspace settings, whatever is shown (the app root registers it). */
    fun registerWorkspaceSettings(open: () -> Boolean) {
        workspaceSettingsHandler = open
    }

    fun unregisterWorkspaceSettings(open: () -> Boolean) {
        if (workspaceSettingsHandler === open) workspaceSettingsHandler = null
    }

    /** Ctrl+= / Ctrl+− / Ctrl+0: the interface scale (the app root registers it), whatever is open. */
    fun registerInterfaceScale(handler: (ShellShortcut) -> Boolean) {
        interfaceScaleHandler = handler
    }

    fun unregisterInterfaceScale(handler: (ShellShortcut) -> Boolean) {
        if (interfaceScaleHandler === handler) interfaceScaleHandler = null
    }

    /** While an overlay is open it takes every shortcut ([dispatch]). */
    fun registerOverlay(overlay: (ShellShortcut) -> Boolean) {
        overlayHandler = overlay
    }

    fun unregisterOverlay(overlay: (ShellShortcut) -> Boolean) {
        if (overlayHandler === overlay) overlayHandler = null
    }
}
