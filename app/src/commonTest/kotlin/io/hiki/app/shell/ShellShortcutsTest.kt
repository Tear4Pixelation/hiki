package io.hiki.app.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Window-level undo/redo shortcuts: key mapping and dispatch. */
class ShellShortcutsTest {
    @Test
    fun keyMapping() {
        assertEquals(ShellShortcut.Undo, shellShortcutFor('z', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = false))
        assertEquals(ShellShortcut.Redo, shellShortcutFor('z', isPrimaryModifierPressed = true, isShiftPressed = true, isAltPressed = false))
        assertEquals(ShellShortcut.Redo, shellShortcutFor('y', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = false))
        assertEquals(
            ShellShortcut.SimulateRemoteEdit,
            shellShortcutFor('d', isPrimaryModifierPressed = true, isShiftPressed = true, isAltPressed = true),
        )
        assertEquals(ShellShortcut.Search, shellShortcutFor('k', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = false))
        assertNull(shellShortcutFor('k', isPrimaryModifierPressed = false, isShiftPressed = false, isAltPressed = false))
        assertNull(shellShortcutFor('k', isPrimaryModifierPressed = true, isShiftPressed = true, isAltPressed = false))
        assertNull(shellShortcutFor('z', isPrimaryModifierPressed = false, isShiftPressed = false, isAltPressed = false))
        assertNull(shellShortcutFor('z', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = true))
        assertNull(shellShortcutFor('y', isPrimaryModifierPressed = true, isShiftPressed = true, isAltPressed = false))
    }

    @Test
    fun findAndReplaceKeys() {
        // docs/ui-find-replace.md §1: Ctrl+F, Ctrl+H (⌘⌥F on Apple), Ctrl+G / Ctrl+Shift+G.
        assertEquals(ShellShortcut.Find, shellShortcutFor('f', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = false))
        assertEquals(ShellShortcut.Replace, shellShortcutFor('h', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = false))
        assertEquals(ShellShortcut.Replace, shellShortcutFor('f', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = true))
        assertEquals(ShellShortcut.Iterations, shellShortcutFor('h', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = true))
        assertEquals(ShellShortcut.FindNext, shellShortcutFor('g', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = false))
        assertEquals(ShellShortcut.FindPrevious, shellShortcutFor('g', isPrimaryModifierPressed = true, isShiftPressed = true, isAltPressed = false))
        assertNull(shellShortcutFor('g', isPrimaryModifierPressed = false, isShiftPressed = false, isAltPressed = false))
    }

    @Test
    fun findOptionKeysAreAltLettersAndOptionCommandOnApple() {
        // docs/ui-find-replace.md §1: Alt+C / W / R; ⌥⌘ + the letter on Apple (Option alone types a character there).
        assertEquals(ShellShortcut.FindMatchCase, findOptionShortcutFor('c', isAltPressed = true, isCtrlPressed = false, isMetaPressed = false, isShiftPressed = false, isApple = false))
        assertEquals(ShellShortcut.FindWholeWord, findOptionShortcutFor('w', isAltPressed = true, isCtrlPressed = false, isMetaPressed = false, isShiftPressed = false, isApple = false))
        assertEquals(ShellShortcut.FindRegex, findOptionShortcutFor('r', isAltPressed = true, isCtrlPressed = false, isMetaPressed = false, isShiftPressed = false, isApple = false))
        assertEquals(ShellShortcut.FindRegex, findOptionShortcutFor('r', isAltPressed = true, isCtrlPressed = false, isMetaPressed = true, isShiftPressed = false, isApple = true))
        assertNull(findOptionShortcutFor('r', isAltPressed = true, isCtrlPressed = false, isMetaPressed = false, isShiftPressed = false, isApple = true), "Option+R types ® on a Mac")
        assertNull(findOptionShortcutFor('c', isAltPressed = true, isCtrlPressed = true, isMetaPressed = false, isShiftPressed = false, isApple = false), "Ctrl+Alt+C is not a toggle")
        assertNull(findOptionShortcutFor('c', isAltPressed = true, isCtrlPressed = false, isMetaPressed = false, isShiftPressed = true, isApple = false))
        assertNull(findOptionShortcutFor('x', isAltPressed = true, isCtrlPressed = false, isMetaPressed = false, isShiftPressed = false, isApple = false))
        assertNull(findOptionShortcutFor('c', isAltPressed = false, isCtrlPressed = false, isMetaPressed = false, isShiftPressed = false, isApple = false))
    }

    @Test
    fun findGoesToThePageWhenNoOverlayClaimsIt() {
        val shortcuts = ShellShortcuts()
        val seen = mutableListOf<ShellShortcut>()
        shortcuts.register { shortcut -> seen += shortcut; true }
        assertTrue(shortcuts.dispatch(ShellShortcut.Find))
        assertEquals(listOf(ShellShortcut.Find), seen)
        // An open overlay (Settings' search) takes it first.
        shortcuts.registerOverlay { shortcut -> shortcut == ShellShortcut.Find }
        assertTrue(shortcuts.dispatch(ShellShortcut.Find))
        assertEquals(listOf(ShellShortcut.Find), seen)
    }

    @Test
    fun ctrlAltSAndHAreTheIterationsShortcuts() {
        assertEquals(ShellShortcut.SaveIteration, shellShortcutFor('s', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = true))
        assertEquals(ShellShortcut.Iterations, shellShortcutFor('h', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = true))
        // Ctrl+Shift+S stays Share; with Shift as well, nothing; without Alt, H is find's Replace (ui-find-replace.md §1).
        assertEquals(ShellShortcut.Share, shellShortcutFor('s', isPrimaryModifierPressed = true, isShiftPressed = true, isAltPressed = false))
        assertNull(shellShortcutFor('s', isPrimaryModifierPressed = true, isShiftPressed = true, isAltPressed = true))
        assertEquals(ShellShortcut.Replace, shellShortcutFor('h', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = false))
        assertNull(shellShortcutFor('h', isPrimaryModifierPressed = false, isShiftPressed = false, isAltPressed = true))
    }

    @Test
    fun ctrlSlashOpensTheCommandPaletteWithOrWithoutShift() {
        assertEquals(ShellShortcut.CommandPalette, shellShortcutFor('/', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = false))
        // Layouts such as German type `/` with Shift.
        assertEquals(ShellShortcut.CommandPalette, shellShortcutFor('/', isPrimaryModifierPressed = true, isShiftPressed = true, isAltPressed = false))
        assertNull(shellShortcutFor('/', isPrimaryModifierPressed = false, isShiftPressed = false, isAltPressed = false))
        assertNull(shellShortcutFor('/', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = true))
    }

    @Test
    fun ctrlShiftEOpensExportAndCtrlEStaysTheEditors() {
        assertEquals(ShellShortcut.Export, shellShortcutFor('e', isPrimaryModifierPressed = true, isShiftPressed = true, isAltPressed = false))
        // Ctrl+E alone is inline code in the editor.
        assertNull(shellShortcutFor('e', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = false))
        assertNull(shellShortcutFor('e', isPrimaryModifierPressed = true, isShiftPressed = true, isAltPressed = true))
    }

    @Test
    fun ctrlShiftOOpensTheOutline() {
        assertEquals(ShellShortcut.Outline, shellShortcutFor('o', isPrimaryModifierPressed = true, isShiftPressed = true, isAltPressed = false))
        assertNull(shellShortcutFor('o', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = false))
        assertNull(shellShortcutFor('o', isPrimaryModifierPressed = true, isShiftPressed = true, isAltPressed = true))
        assertNull(shellShortcutFor('o', isPrimaryModifierPressed = false, isShiftPressed = true, isAltPressed = false))
    }

    @Test
    fun interfaceScaleKeysMapAndReachTheRootEvenUnderAnOverlay() {
        assertEquals(ShellShortcut.InterfaceScaleUp, shellShortcutFor('=', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = false))
        // Ctrl++ is Ctrl+Shift+= on US layouts.
        assertEquals(ShellShortcut.InterfaceScaleUp, shellShortcutFor('=', isPrimaryModifierPressed = true, isShiftPressed = true, isAltPressed = false))
        assertEquals(ShellShortcut.InterfaceScaleDown, shellShortcutFor('-', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = false))
        assertEquals(ShellShortcut.InterfaceScaleReset, shellShortcutFor('0', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = false))
        assertNull(shellShortcutFor('0', isPrimaryModifierPressed = false, isShiftPressed = false, isAltPressed = false))
        assertNull(shellShortcutFor('0', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = true))

        val shortcuts = ShellShortcuts()
        assertFalse(shortcuts.dispatch(ShellShortcut.InterfaceScaleReset))
        val received = ArrayList<ShellShortcut>()
        val scale: (ShellShortcut) -> Boolean = { received.add(it) }
        shortcuts.registerInterfaceScale(scale)
        // An open overlay (Settings) swallows every other shortcut, but not these: Ctrl+0 is the way back.
        val overlay: (ShellShortcut) -> Boolean = { true }
        shortcuts.registerOverlay(overlay)
        assertTrue(shortcuts.dispatch(ShellShortcut.InterfaceScaleUp))
        assertTrue(shortcuts.dispatch(ShellShortcut.InterfaceScaleReset))
        assertEquals(listOf(ShellShortcut.InterfaceScaleUp, ShellShortcut.InterfaceScaleReset), received)
        shortcuts.unregisterInterfaceScale(scale)
        assertFalse(shortcuts.dispatch(ShellShortcut.InterfaceScaleDown))
    }

    @Test
    fun dispatchGoesToTheRegisteredHandlerUnlessATextFieldClaimedUndo() {
        val shortcuts = ShellShortcuts()
        assertFalse(shortcuts.dispatch(ShellShortcut.Undo))
        val received = ArrayList<ShellShortcut>()
        val handler: (ShellShortcut) -> Boolean = { received.add(it) }
        shortcuts.register(handler)
        assertTrue(shortcuts.dispatch(ShellShortcut.Undo))

        val editor = Any()
        shortcuts.claimTextUndo(editor)
        assertFalse(shortcuts.dispatch(ShellShortcut.Redo))
        // Ctrl+K is not an undo key: it reaches the shell even while the editor holds the undo keys.
        assertTrue(shortcuts.dispatch(ShellShortcut.Search))
        shortcuts.releaseTextUndo(editor)
        assertTrue(shortcuts.dispatch(ShellShortcut.Redo))
        assertEquals(listOf(ShellShortcut.Undo, ShellShortcut.Search, ShellShortcut.Redo), received)

        shortcuts.unregister(handler)
        assertFalse(shortcuts.dispatch(ShellShortcut.Undo))
    }

    @Test
    fun tooltipShortcutLabels() {
        assertEquals("Ctrl+Z", undoShortcutLabel(isApple = false))
        assertEquals("Ctrl+Shift+Z", redoShortcutLabel(isApple = false))
        assertEquals("⌘Z", undoShortcutLabel(isApple = true))
        assertEquals("⇧⌘Z", redoShortcutLabel(isApple = true))
    }
}
