package io.hiki.app.search

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.selectAll
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import io.hiki.app.properties.WorkspaceTag
import io.hiki.app.sidebar.PageId
import io.hiki.core.search.ActiveToken
import io.hiki.core.search.QueryGrammar
import io.hiki.core.search.SearchQueries

/**
 * The state of global search while the app runs (hiki/docs/ui-search.md): open or closed, the query (kept between
 * openings, and selected as a whole when search opens again), the scope, the rows and the selected row.
 * [onScopeChanged] persists the scope (it stays for the next time search opens).
 */
@Stable
class SearchState(initialScope: SearchScope = SearchScope.All, private val onScopeChanged: (SearchScope) -> Unit = {}) {
    val query: TextFieldState = TextFieldState()

    /** The search field; it stays composed while closed, so [focusField] right after [open] takes the next keys. */
    val fieldFocusRequester: FocusRequester = FocusRequester()

    var isOpen: Boolean by mutableStateOf(false)
        private set

    var scope: SearchScope by mutableStateOf(initialScope)
        private set

    /** The rows shown; kept while closed, so reopening shows the previous results at once. */
    var items: List<SearchListItem> by mutableStateOf(emptyList())
        private set

    /** The selected row, as an index among the rows that can be opened ([pageRows]: pages and types), not among all items. */
    var selectedIndex: Int by mutableIntStateOf(0)
        private set

    /** Counts openings; the entry animation (spec "Motion") is keyed by it. */
    var openCount: Int by mutableIntStateOf(0)
        private set

    /**
     * True from opening until the user changes anything (types, changes the scope, moves the selection, scrolls):
     * only rows that appear meanwhile play the entry animation, later updates are instant.
     */
    var isEntering: Boolean by mutableStateOf(false)
        private set

    /** Bumped when the keyboard moves the selection, so the list scrolls the selected row into view. */
    var keyboardSelectionCount: Int by mutableIntStateOf(0)
        private set

    /**
     * The filter chips before the text (hiki/docs/ui-search-filters.md), in the order added. Kept when search closes
     * and reopens (like the scope); the `cancel` button clears them with the text.
     */
    var filters: List<SearchFilter> by mutableStateOf(emptyList())
        private set

    /** The chip selected by the keyboard (`Backspace` or `←` at the start of the text), or -1. */
    var selectedFilterIndex: Int by mutableIntStateOf(-1)
        private set

    /** The chip that was just added (it plays the enter animation), or null. */
    var enteringFilter: SearchFilter? by mutableStateOf(null)
        private set

    /** Counts chips added and removed: the bar squeezes for each (spec "Bar squeeze"). */
    var filterChangeCount: Int by mutableIntStateOf(0)
        private set

    /** The tags and types to suggest and to label the chips with; loaded by the overlay. */
    var vocabulary: FilterVocabulary by mutableStateOf(FilterVocabulary.Empty)

    /** The filter token at the caret (the selection collapsed), or null: while there is one, the results suggest. */
    val activeToken: ActiveToken?
        get() {
            val selection = query.selection
            if (!selection.collapsed) return null
            return SearchQueries.activeToken(query.text.toString(), selection.end, QueryGrammar.Search)
        }

    /** Whether the query counts as not empty: text or chips (the leading button clears then). */
    val hasQuery: Boolean get() = query.text.isNotEmpty() || filters.isNotEmpty()

    /** The rows that can be selected and opened: pages and types. */
    val pageRows: List<SearchListItem> get() = items.filter { it.isSelectable }

    /** The selected row (a page or a type), or null. */
    val selectedRow: SearchListItem? get() = pageRows.getOrNull(selectedIndex)

    val selectedPageId: PageId? get() = (selectedRow as? SearchListItem.Page)?.pageId

    /** Index of the selected row among all [items] (for scrolling), or -1. */
    val selectedItemIndex: Int
        get() {
            var pageIndex = -1
            items.forEachIndexed { itemIndex, item ->
                if (item.isSelectable && ++pageIndex == selectedIndex) return itemIndex
            }
            return -1
        }

    /** Opens search: the selection goes to the first row and the whole previous query is selected, so typing replaces it. */
    fun open() {
        if (isOpen) return
        isOpen = true
        openCount++
        isEntering = true
        selectedIndex = 0
        selectedFilterIndex = -1
        enteringFilter = null
        query.edit { selectAll() }
    }

    /** Moves the focus into the search field (after [open]); false if the field is not composed yet. */
    fun focusField(): Boolean = isOpen && runCatching { fieldFocusRequester.requestFocus() }.isSuccess

    fun close() {
        isOpen = false
        isEntering = false
    }

    /** New rows for the current query and scope; the selection stays where it was if that row still exists. */
    fun showItems(newItems: List<SearchListItem>) {
        items = newItems
        val pageCount = pageRows.size
        if (selectedIndex >= pageCount) selectedIndex = (pageCount - 1).coerceAtLeast(0)
    }

    /** The query changed (typing, clearing): the selection goes back to the first row. */
    fun onQueryChanged() {
        selectedIndex = 0
        isEntering = false
    }

    /** The leading `cancel` button: empties the query, chips included (focus stays in the field). */
    fun clearQuery() {
        query.clearText()
        if (filters.isNotEmpty()) {
            filters = emptyList()
            filterChangeCount++
        }
        selectedFilterIndex = -1
        onQueryChanged()
    }

    /**
     * Turns the token at the caret into a chip for [suggestion] (Enter, Tab, a click, or a space after a full name):
     * the token leaves the text, the chip goes after the others, the caret stays where the token was. A tag or type
     * already chipped is not added twice.
     */
    fun commitSuggestion(suggestion: FilterSuggestion) {
        val token = activeToken ?: return
        val (newText, caret) = SearchQueries.withoutToken(query.text.toString(), token)
        query.edit {
            replace(0, length, newText)
            selection = androidx.compose.ui.text.TextRange(caret)
        }
        val filter = suggestion.filter
        val isChipped = filters.any { existing ->
            existing == filter || (existing is SearchFilter.Tag && filter is SearchFilter.Tag && existing.name.equals(filter.name, ignoreCase = true))
        }
        if (!isChipped) filters = filters + filter
        enteringFilter = filter
        selectedFilterIndex = -1
        filterChangeCount++
        onQueryChanged()
    }

    /**
     * A space typed right after a full tag or type name ([previousText] → the current text, the caret after the space)
     * commits it: true if it did.
     */
    fun commitOnSpace(previousText: String): Boolean {
        val text = query.text.toString()
        val caret = query.selection.end
        if (!query.selection.collapsed || caret == 0 || text.length != previousText.length + 1 || text[caret - 1] != ' ') return false
        if (text.removeRange(caret - 1, caret) != previousText) return false
        val token = SearchQueries.activeToken(text, caret - 1, QueryGrammar.Search)?.takeIf { it.query.isNotEmpty() } ?: return false
        val exact = filterSuggestions(token, vocabulary.tags, vocabulary.types, filters)
            .firstOrNull { it.name.equals(token.query, ignoreCase = true) } ?: return false
        query.edit { selection = androidx.compose.ui.text.TextRange(caret - 1) }
        commitSuggestion(exact)
        return true
    }

    /**
     * Text inserted all at once ([previousText] → the current text grew by more than one character: a paste, or a
     * keyboard committing a word) turns its filter tokens into chips: each `#name`, `tag:name`, `type:name` or
     * `@name` inside the inserted text whose name is an existing tag or type (ignoring case) leaves the text, as
     * [commitSuggestion] does, and its chip goes after the others in text order. Names that match nothing stay as text.
     * One squeeze for the whole paste. True if any chip was added.
     */
    fun commitPastedFilters(previousText: String): Boolean {
        val text = query.text.toString()
        if (text.length <= previousText.length + 1) return false
        val sharedPrefix = text.commonPrefixWith(previousText).length
        val sharedSuffix = text.commonSuffixWith(previousText).length.coerceAtMost(minOf(text.length, previousText.length) - sharedPrefix)
        val insertedStart = sharedPrefix
        val insertedEnd = text.length - sharedSuffix
        val pasted = SearchQueries.parse(text, QueryGrammar.Search).filterTokens
            .filter { it.range.start < insertedEnd && it.range.end > insertedStart }
            .mapNotNull { token ->
                val asActive = ActiveToken(token.kind, token.prefix, token.name, token.range)
                filterSuggestions(asActive, vocabulary.tags, vocabulary.types, emptyList())
                    .firstOrNull { it.name.equals(token.name, ignoreCase = true) }
                    ?.let { suggestion -> token to suggestion.filter }
            }
        if (pasted.isEmpty()) return false
        // Take the tokens out from the end, so the earlier ranges stay valid; the caret moves back by what left before it.
        var newText = text
        var caret = query.selection.end
        for ((token, _) in pasted.asReversed()) {
            var removeEnd = token.range.end
            if (removeEnd < newText.length && newText[removeEnd] == ' ') removeEnd++
            val removeStart = if (removeEnd == token.range.end && token.range.start > 0 && newText[token.range.start - 1] == ' ') token.range.start - 1 else token.range.start
            newText = newText.removeRange(removeStart, removeEnd)
            if (caret >= removeEnd) caret -= removeEnd - removeStart else if (caret > removeStart) caret = removeStart
        }
        query.edit {
            replace(0, length, newText)
            selection = androidx.compose.ui.text.TextRange(caret.coerceIn(0, newText.length))
        }
        var added = filters
        for ((_, filter) in pasted) {
            val isChipped = added.any { existing ->
                existing == filter || (existing is SearchFilter.Tag && filter is SearchFilter.Tag && existing.name.equals(filter.name, ignoreCase = true))
            }
            if (!isChipped) added = added + filter
        }
        filters = added
        enteringFilter = pasted.last().second
        selectedFilterIndex = -1
        filterChangeCount++
        onQueryChanged()
        return true
    }

    /** `Backspace` or `←` at the start of the text: selects the last chip; false without chips. */
    fun selectLastFilter(): Boolean {
        if (filters.isEmpty()) return false
        selectedFilterIndex = filters.lastIndex
        return true
    }

    /** `←` / `→` with a chip selected: moves along the chips; `→` past the last one returns to the text (-1). */
    fun moveFilterSelection(forward: Boolean) {
        if (selectedFilterIndex < 0) return
        selectedFilterIndex = if (forward) {
            if (selectedFilterIndex + 1 < filters.size) selectedFilterIndex + 1 else -1
        } else {
            (selectedFilterIndex - 1).coerceAtLeast(0)
        }
    }

    /** A click on a chip's body selects it. */
    fun selectFilter(filterIndex: Int) {
        if (filterIndex in filters.indices) selectedFilterIndex = filterIndex
    }

    /** Typing with a chip selected: deselects it. */
    fun deselectFilter() {
        selectedFilterIndex = -1
    }

    /** `Backspace` / `Delete` on the selected chip, or its `close` button: removes it. */
    fun removeFilter(filterIndex: Int) {
        if (filterIndex !in filters.indices) return
        filters = filters.filterIndexed { index, _ -> index != filterIndex }
        selectedFilterIndex = -1
        enteringFilter = null
        filterChangeCount++
        onQueryChanged()
    }

    fun clickScope(clicked: SearchScope) = changeScope(SearchScope.toggled(scope, clicked))

    fun cycleScope(forward: Boolean) = changeScope(SearchScope.cycled(scope, forward))

    private fun changeScope(newScope: SearchScope) {
        isEntering = false
        selectedIndex = 0
        if (newScope == scope) return
        scope = newScope
        onScopeChanged(newScope)
    }

    /** ↑/↓: moves the selection by [delta] rows, wrapping around. */
    fun moveSelection(delta: Int) {
        val count = pageRows.size
        if (count == 0) return
        isEntering = false
        selectedIndex = wrappedSelection(selectedIndex, delta, count)
        keyboardSelectionCount++
    }

    /** The pointer moved over the page row [pageRowIndex]. */
    fun selectByPointer(pageRowIndex: Int) {
        if (pageRowIndex in pageRows.indices) selectedIndex = pageRowIndex
    }

    /** The user scrolled the results: later rows appear without the entry animation. */
    fun onUserScroll() {
        isEntering = false
    }
}

/** The tags (with page counts) and the live types that filter tokens complete to. */
data class FilterVocabulary(val tags: List<WorkspaceTag>, val types: List<TypeSearchEntry>) {
    companion object {
        val Empty: FilterVocabulary = FilterVocabulary(emptyList(), emptyList())
    }
}
