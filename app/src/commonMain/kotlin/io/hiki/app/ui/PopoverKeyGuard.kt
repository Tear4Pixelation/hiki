package io.hiki.app.ui

import androidx.compose.foundation.focusable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import kotlinx.coroutines.launch

/*
 * Keys of a popover never act on the page under it (scheduler review round 1, "Backspace deletes the block").
 *
 * The cause: an editor popover is a focusable Popup (its own focus owner), but the block being edited keeps the focus of
 * the window's main owner the whole time. Whenever the popover itself holds no focused node — after "Pick a date and
 * time…" swapped the field out, after All day disabled the hour field, after a click on a row — the window's key events
 * reach that still-focused block field, and Backspace in an empty block deletes the block.
 *
 * Two parts, both general for popovers opened from the editor: every focusable popover inside a page editor
 * [claims][ClaimEditorKeys] the editor's keys (the editor drops every key event while claimed), and a popover with text
 * fields [keeps focus inside][keepsFocusInside] (a holder takes the focus whenever nothing in it has it).
 */

/** How many focusable popovers are open over one page editor; while any is, the editor ignores keys. */
class PopoverKeyGuard {
    private var claims by mutableIntStateOf(0)

    /** Those of [claims] whose popover acts on the editor's selection, which only a focused field keeps. */
    private var selectionClaims by mutableIntStateOf(0)

    val isClaimed: Boolean get() = claims > 0

    /** The editor's field keeps its focus, and with it the selection, although its keys are claimed. */
    val keepsSelection: Boolean get() = selectionClaims > 0

    internal fun claim(keepsSelection: Boolean) {
        claims++
        if (keepsSelection) selectionClaims++
    }

    internal fun release(keepsSelection: Boolean) {
        claims = (claims - 1).coerceAtLeast(0)
        if (keepsSelection) selectionClaims = (selectionClaims - 1).coerceAtLeast(0)
    }
}

/** The page editor's guard (null outside an editor: nothing to guard). */
val LocalPopoverKeyGuard = staticCompositionLocalOf<PopoverKeyGuard?> { null }

/**
 * Claims the surrounding editor's keys while this composable is shown. [keepsSelection]: it acts on the editor's
 * selection (the formatting bar's menus), so the field keeps its focus ([PopoverKeyGuard.keepsSelection]).
 */
@Composable
fun ClaimEditorKeys(keepsSelection: Boolean = false) {
    val guard = LocalPopoverKeyGuard.current ?: return
    DisposableEffect(guard, keepsSelection) {
        guard.claim(keepsSelection)
        onDispose { guard.release(keepsSelection) }
    }
}

/**
 * A focus holder around a popover's content: whenever nothing inside has the focus (a field was removed or disabled,
 * a row was clicked), the holder takes it, so the popover keeps the keys. Children (an autofocused field) still win.
 */
@Composable
fun Modifier.keepsFocusInside(): Modifier {
    val holder = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    // [0]: still shown; [1]: something inside (or the holder) has the focus.
    val flags = remember { booleanArrayOf(true, false) }
    DisposableEffect(holder) {
        flags[0] = true
        onDispose { flags[0] = false }
    }
    return this
        .focusRequester(holder)
        .onFocusChanged { state ->
            flags[1] = state.hasFocus
            if (!state.hasFocus) {
                // Later, so an autofocused field asking in the same frame wins; only if the focus is still nowhere.
                scope.launch { if (flags[0] && !flags[1]) runCatching { holder.requestFocus() } }
            }
        }
        .focusable()
}
