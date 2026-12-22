package io.hiki.app.outline

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * The shell's link to the open page's outline (docs/ui-outline.md): the page registers its [OutlineState] while shown;
 * the top bar's button (wide windows), the phone's title, Ctrl+Shift+O and "Page: Outline" open the list through [open].
 */
@Stable
class PageOutlineHost {
    /** The open page's outline, or null (no page, the types' screens, the editor still loading). */
    var outline: OutlineState? by mutableStateOf(null)
        private set

    /** The list is open: the top bar's menu in wide windows, the bottom sheet on phones. */
    var isOpen: Boolean by mutableStateOf(false)
        private set

    /** True when the open page has an outline to show ([PageOutline.MIN_HEADINGS] headings or more). */
    val isShown: Boolean get() = outline?.isShown == true

    /** The outline [state] of the page now shown. */
    fun attach(state: OutlineState) {
        if (outline !== state) isOpen = false
        outline = state
    }

    fun detach(state: OutlineState) {
        if (outline !== state) return
        outline = null
        isOpen = false
    }

    /** Opens the list; false (nothing opens) when the page has no outline. */
    fun open(): Boolean {
        if (!isShown) return false
        isOpen = true
        return true
    }

    /** Ctrl+Shift+O: opens the list, or closes it when open; false when the page has no outline. */
    fun toggle(): Boolean {
        if (!isShown) return false
        isOpen = !isOpen
        return true
    }

    fun close() {
        isOpen = false
    }
}
