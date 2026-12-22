package io.hiki.app.sidebar

/** The two lists in the expanded rail. */
enum class SidebarSection { Pinned, Pages }

/** Identifies a visible row: the same page can appear once as a pinned row and once in the tree. */
data class SidebarRowKey(val section: SidebarSection, val pageId: PageId)

/** One visible row of the expanded rail, in display order. */
data class SidebarRow(
    val key: SidebarRowKey,
    val title: String,
    val iconKey: String?,
    /** Indentation level; 0 for top-level pages and for every pinned row. */
    val depth: Int,
    /** True if the page has subpages and the row shows a chevron (never for pinned rows). */
    val hasChevron: Boolean,
    /** True if the subpages are shown directly below. Only meaningful when [hasChevron]. */
    val isExpanded: Boolean,
    /** The row of the parent page in the same section, `null` at the top level and for pinned rows. */
    val parentKey: SidebarRowKey?,
    /**
     * True if the row is collapsed but lies on the active page's path (the "revealed path"): only its child leading to
     * the active page is shown directly below it, the other subpages stay hidden. Never set on an expanded row.
     */
    val revealsActivePath: Boolean = false,
    /** How many subpages a [revealsActivePath] row hides (all but the one on the path); 0 for every other row. */
    val hiddenChildCount: Int = 0,
) {
    val pageId: PageId get() = key.pageId
}

/** The rows of the expanded rail: the pinned section, then the page tree. */
data class SidebarRows(val pinned: List<SidebarRow>, val pages: List<SidebarRow>) {
    /** All rows in visual order, as the keyboard moves through them. */
    val all: List<SidebarRow> = pinned + pages

    fun indexOf(key: SidebarRowKey): Int = all.indexOfFirst { it.key == key }
}

/**
 * Flattens the page tree into visible rows, honouring the per-page expansion state.
 *
 * - Pinned rows come first, flat and without chevrons, in [pinnedPageIds] order; ids that are not in
 *   the tree (e.g. trashed pages) are skipped, and duplicates are shown once.
 * - Tree rows are depth-first; a page's subpages appear only if it is in [expandedPageIds]. Expansion
 *   ids of leaf pages are ignored.
 * - The revealed path: the active page ([activePageId]) is always visible. A collapsed ancestor of it shows only the
 *   child on the direct line to the active page (row flag [SidebarRow.revealsActivePath]), not all its subpages, and
 *   stays collapsed. Nothing of this is stored: it follows the active page, so the previous page's line disappears
 *   when another page becomes active.
 */
fun flattenSidebar(
    tree: List<SidebarNode>,
    expandedPageIds: Set<PageId>,
    pinnedPageIds: List<PageId>,
    activePageId: PageId? = null,
): SidebarRows {
    val pinnedRows = pinnedPageIds.distinct().mapNotNull { pageId ->
        PageTreeEdits.find(tree, pageId)?.let { node ->
            SidebarRow(
                key = SidebarRowKey(SidebarSection.Pinned, node.id),
                title = node.title,
                iconKey = node.iconKey,
                depth = 0,
                hasChevron = false,
                isExpanded = false,
                parentKey = null,
            )
        }
    }
    // The strict ancestors of the active page: each one shows at least the child on the path.
    val activePath = activePageId?.let { PageTreeEdits.pathTo(tree, it) }.orEmpty()
    val childOnPathByAncestor: Map<PageId, PageId> = activePath.zipWithNext { ancestor, child -> ancestor.id to child.id }.toMap()
    val pageRows = mutableListOf<SidebarRow>()
    fun appendRows(nodes: List<SidebarNode>, depth: Int, parentKey: SidebarRowKey?) {
        for (node in nodes) {
            val key = SidebarRowKey(SidebarSection.Pages, node.id)
            val hasChildren = node.children.isNotEmpty()
            val isExpanded = hasChildren && node.id in expandedPageIds
            val childOnPath = if (isExpanded) null else childOnPathByAncestor[node.id]
            pageRows += SidebarRow(
                key = key,
                title = node.title,
                iconKey = node.iconKey,
                depth = depth,
                hasChevron = hasChildren,
                isExpanded = isExpanded,
                parentKey = parentKey,
                revealsActivePath = childOnPath != null,
                hiddenChildCount = if (childOnPath != null) node.children.size - 1 else 0,
            )
            when {
                isExpanded -> appendRows(node.children, depth + 1, key)
                childOnPath != null -> appendRows(node.children.filter { it.id == childOnPath }, depth + 1, key)
            }
        }
    }
    appendRows(tree, depth = 0, parentKey = null)
    return SidebarRows(pinned = pinnedRows, pages = pageRows)
}
