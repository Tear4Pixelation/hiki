package io.hiki.app.editor.find

import androidx.compose.ui.focus.FocusRequester

/**
 * Where focus goes back to when the find bar closes and it wasn't in the page (docs/ui-find-replace.md §1, "Esc gives
 * focus back to where it was"): the shell's focusable rows (the page tree) report themselves here while they hold focus.
 * The bar reads it as it opens ([FindBarState.open]), before its field takes the focus.
 */
object FindFocusReturn {
    /** The focused shell row's requester, or null while focus is elsewhere (the page, a dialog, nothing). */
    var focused: FocusRequester? = null
        private set

    fun gained(requester: FocusRequester) {
        focused = requester
    }

    fun lost(requester: FocusRequester) {
        if (focused === requester) focused = null
    }
}
