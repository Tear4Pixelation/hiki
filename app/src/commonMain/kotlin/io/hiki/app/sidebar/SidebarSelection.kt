package io.hiki.app.sidebar

/**
 * The sidebar's multiselect (docs/ui-sidebar.md "Multiselect"): the picked pages, a state on top of the tree that is
 * separate from the open page. Immutable; every gesture returns the next selection.
 *
 * - Ctrl/⌘-click ([toggle]) picks or unpicks one row and makes it the anchor.
 * - Shift-click ([selectRange]) picks the visible rows from the anchor (else the open page's row) to the clicked row;
 *   with Ctrl it adds the range to the selection, without it the range replaces the selection.
 * - Shift+↑/↓ ([extend]) moves from the focused row and picks the range from the anchor to the new row.
 * - Ctrl+A ([selectAllPages]) picks every visible row of the Pages section.
 *
 * Collapsed subpages are never picked as rows: they travel with their parent anyway.
 */
data class SidebarSelection(
    /** The picked pages. A page shown twice (pinned and in the tree) is picked once. */
    val pageIds: Set<PageId> = emptySet(),
    /** Where Shift-click and Shift+↑/↓ ranges start: the last toggled row. */
    val anchor: SidebarRowKey? = null,
) {
    val isActive: Boolean get() = pageIds.isNotEmpty()

    val count: Int get() = pageIds.size

    operator fun contains(pageId: PageId): Boolean = pageId in pageIds

    /** Picks [row] if it is not picked, else unpicks it (the last unpick ends the selection). */
    fun toggle(row: SidebarRowKey): SidebarSelection {
        val picked = if (row.pageId in pageIds) pageIds - row.pageId else pageIds + row.pageId
        return if (picked.isEmpty()) SidebarSelection() else SidebarSelection(picked, anchor = row)
    }

    /** Picks [row] (or keeps it picked) and makes it the anchor: "Select" in the row's More menu. */
    fun pick(row: SidebarRowKey): SidebarSelection = SidebarSelection(pageIds + row.pageId, anchor = row)

    /**
     * The visible rows from the anchor (else [fallbackAnchor], the open page's row, else [to] itself) to [to]. [additive]
     * (Ctrl+Shift-click) adds them to the picked pages; otherwise they replace them. The anchor stays.
     */
    fun selectRange(rows: SidebarRows, to: SidebarRowKey, additive: Boolean, fallbackAnchor: SidebarRowKey? = null): SidebarSelection {
        val start = anchor?.takeIf { rows.indexOf(it) >= 0 } ?: fallbackAnchor?.takeIf { rows.indexOf(it) >= 0 } ?: to
        val range = rangeOf(rows, start, to) ?: return this
        val picked = if (additive) pageIds + range else range
        return SidebarSelection(picked, anchor = start)
    }

    /**
     * Shift+↑ ([down] false) / Shift+↓: the row next to [focused] becomes the end of the range from the anchor (else
     * [focused]). Returns the new selection and the row that gets focus, or null at the first or last row.
     */
    fun extend(rows: SidebarRows, focused: SidebarRowKey, down: Boolean): Pair<SidebarSelection, SidebarRowKey>? {
        val index = rows.indexOf(focused)
        if (index < 0) return null
        val next = rows.all.getOrNull(if (down) index + 1 else index - 1)?.key ?: return null
        val start = anchor?.takeIf { rows.indexOf(it) >= 0 } ?: focused
        val range = rangeOf(rows, start, next) ?: return null
        return SidebarSelection(range, anchor = start) to next
    }

    /** Ctrl+A: every visible row of the Pages section. */
    fun selectAllPages(rows: SidebarRows): SidebarSelection {
        if (rows.pages.isEmpty()) return SidebarSelection()
        return SidebarSelection(rows.pages.mapTo(LinkedHashSet()) { it.pageId }, anchor = anchor ?: rows.pages.first().key)
    }

    /** Drops picked pages that left the tree (trashed, or moved away by another device). */
    fun keepOnly(tree: List<SidebarNode>): SidebarSelection {
        if (pageIds.isEmpty()) return this
        val kept = pageIds.filterTo(LinkedHashSet()) { PageTreeEdits.find(tree, it) != null }
        if (kept.size == pageIds.size) return this
        return if (kept.isEmpty()) SidebarSelection() else copy(pageIds = kept)
    }

    private fun rangeOf(rows: SidebarRows, from: SidebarRowKey, to: SidebarRowKey): Set<PageId>? {
        val fromIndex = rows.indexOf(from)
        val toIndex = rows.indexOf(to)
        if (fromIndex < 0 || toIndex < 0) return null
        val range = if (fromIndex <= toIndex) fromIndex..toIndex else toIndex..fromIndex
        return range.mapTo(LinkedHashSet()) { rows.all[it].pageId }
    }
}
