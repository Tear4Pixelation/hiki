package io.hiki.app.commands

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import io.hiki.app.search.wrappedSelection

/** The command palette's state (Ctrl+/): like [io.hiki.app.search.SearchState], without scopes. */
class CommandPaletteState {
    val query: TextFieldState = TextFieldState()

    /** The palette's field; it stays composed while closed, so [focusField] right after [open] takes the next keys. */
    val fieldFocusRequester: FocusRequester = FocusRequester()

    var isOpen: Boolean by mutableStateOf(false)
        private set

    var items: List<PaletteListItem> by mutableStateOf(emptyList())
        private set

    /** The selected command, as an index among the commands ([commandRows]), not among all items. */
    var selectedIndex: Int by mutableIntStateOf(0)
        private set

    /** Counts openings; the entry animation is keyed by it (search's motion). */
    var openCount: Int by mutableIntStateOf(0)
        private set

    /** True from opening until the user changes anything: only rows that appear meanwhile play the entry animation. */
    var isEntering: Boolean by mutableStateOf(false)
        private set

    /** Bumped when the keyboard moves the selection, so the list scrolls the selected row into view. */
    var keyboardSelectionCount: Int by mutableIntStateOf(0)
        private set

    val commandRows: List<PaletteListItem.Command> get() = items.filterIsInstance<PaletteListItem.Command>()

    val selectedCommand: PaletteCommand? get() = commandRows.getOrNull(selectedIndex)?.command

    /** Index of the selected command among all [items] (for scrolling), or -1. */
    val selectedItemIndex: Int
        get() {
            var commandIndex = -1
            items.forEachIndexed { itemIndex, item ->
                if (item is PaletteListItem.Command && ++commandIndex == selectedIndex) return itemIndex
            }
            return -1
        }

    /**
     * Opens the palette with [initialQuery] (empty: every command; search's `>` passes what followed it), the cursor at
     * the end and the first command selected.
     */
    fun open(initialQuery: String = "") {
        if (isOpen) return
        isOpen = true
        openCount++
        isEntering = true
        selectedIndex = 0
        query.setTextAndPlaceCursorAtEnd(initialQuery)
    }

    /** Moves the focus into the field (after [open]); false if the field is not composed yet. */
    fun focusField(): Boolean = isOpen && runCatching { fieldFocusRequester.requestFocus() }.isSuccess

    fun close() {
        isOpen = false
        isEntering = false
    }

    /** New rows for the current query; the selection stays where it was if that row still exists. */
    fun showItems(newItems: List<PaletteListItem>) {
        items = newItems
        val count = commandRows.size
        if (selectedIndex >= count) selectedIndex = (count - 1).coerceAtLeast(0)
    }

    /** The query changed (typing, clearing): the selection goes back to the first command. */
    fun onQueryChanged() {
        selectedIndex = 0
        isEntering = false
    }

    /** The leading `cancel` button: empties the query (focus stays in the field). */
    fun clearQuery() {
        query.clearText()
        onQueryChanged()
    }

    /** ↑/↓: moves the selection by [delta] commands, wrapping around. */
    fun moveSelection(delta: Int) {
        val count = commandRows.size
        if (count == 0) return
        isEntering = false
        selectedIndex = wrappedSelection(selectedIndex, delta, count)
        keyboardSelectionCount++
    }

    /** The pointer moved over the command [commandIndex]. */
    fun selectByPointer(commandIndex: Int) {
        if (commandIndex in commandRows.indices) selectedIndex = commandIndex
    }

    fun onUserScroll() {
        isEntering = false
    }
}
