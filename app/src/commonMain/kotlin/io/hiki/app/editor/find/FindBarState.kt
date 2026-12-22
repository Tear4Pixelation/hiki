package io.hiki.app.editor.find

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndSelectAll
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.platform.FieldKeyHold
import io.hiki.app.platform.PlatformFieldKeyHold

/** Which field a focus request is for. */
internal enum class FindField { Find, Replace }

/**
 * The bar's own UI state around the core's [FindReplaceState] (docs/ui-find-replace.md): the two text fields, focus
 * requests, whether the bar has focus, the "Search in" menu and its keyboard highlight, and when to scroll the current
 * match into view. Matching, replacing, open / close and the focus restore are [find]'s. One per page editor.
 */
@Stable
class FindBarState(val find: FindReplaceState) {
    internal val findField = TextFieldState(find.query.text)
    internal val replaceField = TextFieldState(find.replacement)

    /** Incremented for each focus request; [focusRequestField] says which field. */
    internal var focusRequest: Int by mutableIntStateOf(0)
        private set
    internal var focusRequestField: FindField by mutableStateOf(FindField.Find)
        private set

    /** Whether a field or button of the bar has focus (touch then shows the whole bar, §8). */
    internal var hasFocus: Boolean by mutableStateOf(false)

    /** The ⋮ "Search in" menu is up, and its keyboard-highlighted item (driven from the find field, §3.2); -1: none. */
    internal var scopeMenuOpen: Boolean by mutableStateOf(false)
    internal var scopeMenuHighlight: Int by mutableIntStateOf(-1)

    /** Incremented whenever the current match should be brought into view (a step, a query change, opening). */
    internal var revealRequest: Int by mutableIntStateOf(0)
        private set

    val isOpen: Boolean get() = find.isOpen

    /**
     * Ctrl+F ("Page: Find"), or Ctrl+H / ⌘⌥F with [replace] ("Page: Replace"): opens the bar seeded with [seed] (the
     * editor's one-line selection) or the window's last query; pressed again while open it focuses the find field and
     * selects its text. Focus goes to the replace field when replacing with a query already there (§1).
     */
    /** The shell row focus came from (the page tree), given back on close (§1); null: the page's own origin. */
    private var returnFocusTo: androidx.compose.ui.focus.FocusRequester? = null

    private fun rememberFocusOrigin() {
        if (!find.isOpen) returnFocusTo = FindFocusReturn.focused
    }

    fun open(replace: Boolean = false, seed: String? = null) {
        rememberFocusOrigin()
        find.open(seed = seed, expand = replace)
        findField.setTextAndSelectAll(find.query.text)
        if (replaceField.text.toString() != find.replacement) replaceField.setTextAndSelectAll(find.replacement)
        val toReplace = replace && find.expanded && find.query.text.isNotEmpty()
        if (toReplace) replaceField.setTextAndSelectAll(replaceField.text.toString())
        focus(if (toReplace) FindField.Replace else FindField.Find)
        revealRequest++
    }

    /** Opens with [query] as a literal search, the options off (a Ctrl+K "In content" hit, §7, Q9). */
    fun openWithQuery(query: String) {
        rememberFocusOrigin()
        find.open(seed = query)
        if (find.query.text != query) find.setQueryText(query)
        if (find.query.matchCase) find.toggleMatchCase()
        if (find.query.wholeWord) find.toggleWholeWord()
        if (find.query.regex) find.toggleRegex()
        findField.setTextAndSelectAll(query)
        focus(FindField.Find)
        revealRequest++
    }

    /** Esc / ✕ / ← (§1): closes in one press; [restoreFocus] puts the caret back where it was. */
    fun close(restoreFocus: Boolean = true) {
        scopeMenuOpen = false
        hasFocus = false
        val shellRow = returnFocusTo
        returnFocusTo = null
        // Opened from a tree row (FindFocusOrigin.Elsewhere for the page): the row gets the focus back, not the page.
        find.close(restoreFocus && shellRow == null)
        if (restoreFocus && shellRow != null) runCatching { shellRow.requestFocus() }
    }

    internal fun toggleExpanded() {
        if (!find.canReplace) return
        find.toggleReplace()
        focus(if (find.expanded) FindField.Replace else FindField.Find)
    }

    /**
     * Keeps the keys typed between a focus request and the field being ready to type (web: its input session starts a
     * frame or two later), so the first letters after Ctrl+F are not lost; the field types them once it is ready.
     */
    internal var keyHold: FieldKeyHold = PlatformFieldKeyHold

    internal fun focus(field: FindField) {
        keyHold.start()
        focusRequestField = field
        focusRequest++
    }

    internal fun onQueryTextChanged(text: String) {
        if (text == find.query.text) return
        find.setQueryText(text)
        revealRequest++
    }

    internal fun onReplacementChanged(text: String) {
        find.replacement = text
    }

    internal fun options(change: FindReplaceState.() -> Unit) {
        find.change()
        revealRequest++
    }

    fun next() {
        find.next()
        revealRequest++
    }

    fun previous() {
        find.previous()
        revealRequest++
    }

    internal fun replaceCurrent() {
        find.replace()
        revealRequest++
    }
}

/** The last query and replacement of the window (§1, §5.1: per window, per session); a process has one main window. */
internal val windowFindMemory = FindSessionMemory()
