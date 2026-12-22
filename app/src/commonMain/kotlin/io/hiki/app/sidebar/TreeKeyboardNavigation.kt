package io.hiki.app.sidebar

/** Keys the page tree reacts to (spec "Keyboard and accessibility"), independent of the UI toolkit. */
enum class TreeKey { Up, Down, Left, Right, Home, End, Enter, Rename, Delete, OpenMenu }

/** What a key press in the tree should do. */
sealed interface TreeKeyResult {
    /** Move keyboard focus to another row. */
    data class MoveFocus(val target: SidebarRowKey) : TreeKeyResult

    data class Expand(val pageId: PageId) : TreeKeyResult

    data class Collapse(val pageId: PageId) : TreeKeyResult

    data class Open(val pageId: PageId) : TreeKeyResult

    data class Rename(val pageId: PageId) : TreeKeyResult

    /**
     * Send the page to the trash; [focusAfterwards] is the row that should receive focus once the
     * page's rows are gone (the next row outside its subtree, else the previous row), or `null`.
     */
    data class Delete(val pageId: PageId, val focusAfterwards: SidebarRowKey?) : TreeKeyResult

    data class OpenMenu(val row: SidebarRowKey) : TreeKeyResult

    /** The key does nothing here (e.g. ↑ on the first row); the event is still consumed. */
    data object None : TreeKeyResult
}

/**
 * The tree's keyboard model (WAI-ARIA tree pattern as written in the spec):
 * - ↑/↓ move between visible rows (pinned rows first, then the tree), Home/End to the first/last row.
 * - → expands a collapsed row, or moves to the first child of an expanded one.
 * - ← collapses an expanded row, or moves to the parent row.
 * - Enter opens, F2 renames, Delete trashes, Shift+F10 / context-menu key opens "More".
 */
object TreeKeyboardNavigation {

    fun handle(key: TreeKey, rows: SidebarRows, focused: SidebarRowKey): TreeKeyResult {
        val allRows = rows.all
        val index = rows.indexOf(focused)
        if (index < 0) return allRows.firstOrNull()?.let { TreeKeyResult.MoveFocus(it.key) } ?: TreeKeyResult.None
        val row = allRows[index]
        return when (key) {
            TreeKey.Up -> allRows.getOrNull(index - 1)?.let { TreeKeyResult.MoveFocus(it.key) } ?: TreeKeyResult.None
            TreeKey.Down -> allRows.getOrNull(index + 1)?.let { TreeKeyResult.MoveFocus(it.key) } ?: TreeKeyResult.None
            TreeKey.Home -> if (index == 0) TreeKeyResult.None else TreeKeyResult.MoveFocus(allRows.first().key)
            TreeKey.End -> if (index == allRows.lastIndex) TreeKeyResult.None else TreeKeyResult.MoveFocus(allRows.last().key)
            TreeKey.Right -> when {
                !row.hasChevron -> TreeKeyResult.None
                !row.isExpanded -> TreeKeyResult.Expand(row.pageId)
                // An expanded row with children is always directly followed by its first child.
                else -> allRows.getOrNull(index + 1)
                    ?.takeIf { it.parentKey == row.key }
                    ?.let { TreeKeyResult.MoveFocus(it.key) }
                    ?: TreeKeyResult.None
            }
            TreeKey.Left -> when {
                row.hasChevron && row.isExpanded -> TreeKeyResult.Collapse(row.pageId)
                row.parentKey != null -> TreeKeyResult.MoveFocus(row.parentKey)
                else -> TreeKeyResult.None
            }
            TreeKey.Enter -> TreeKeyResult.Open(row.pageId)
            TreeKey.Rename -> TreeKeyResult.Rename(row.pageId)
            TreeKey.Delete -> TreeKeyResult.Delete(row.pageId, focusAfterDeleting(allRows, index))
            TreeKey.OpenMenu -> TreeKeyResult.OpenMenu(row.key)
        }
    }

    /**
     * Deleting a page removes every row that shows it or one of its descendants: its subtree in the
     * tree and any pinned rows of those pages. Focus goes to the next surviving row, else the previous.
     */
    private fun focusAfterDeleting(allRows: List<SidebarRow>, index: Int): SidebarRowKey? {
        val deletedRow = allRows[index]
        val deletedPageIds = mutableSetOf(deletedRow.pageId)
        // Visible descendants follow the row directly, with a greater depth (only in the tree section).
        var subtreeEnd = index + 1
        while (
            subtreeEnd < allRows.size &&
            allRows[subtreeEnd].key.section == deletedRow.key.section &&
            allRows[subtreeEnd].depth > deletedRow.depth
        ) {
            deletedPageIds += allRows[subtreeEnd].pageId
            subtreeEnd++
        }
        // Hidden descendants may be pinned; they are unknown here, so such a pinned row could still be
        // chosen. The UI falls back to the nearest existing row if the chosen key has disappeared.
        fun survives(row: SidebarRow) = row.pageId !in deletedPageIds
        return (allRows.drop(subtreeEnd).firstOrNull(::survives) ?: allRows.take(index).lastOrNull(::survives))?.key
    }
}
