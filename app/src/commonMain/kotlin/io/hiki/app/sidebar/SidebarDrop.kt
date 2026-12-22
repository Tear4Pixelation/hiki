package io.hiki.app.sidebar

/** Where dragged sidebar pages would land (docs/ui-sidebar.md "Drag and drop"). */
sealed interface DropTarget {
    /** Onto a page: the dragged pages become its last subpages. */
    data class Into(val pageId: PageId) : DropTarget

    /**
     * Between rows: under [parentId] (`null` = top level) before [beforePageId] (`null` = last). The insertion line is
     * drawn at [lineRow]'s bottom edge ([lineBelow]) or top edge, indented to [depth].
     */
    data class Between(
        val parentId: PageId?,
        val beforePageId: PageId?,
        val depth: Int,
        val lineRow: SidebarRowKey,
        val lineBelow: Boolean,
    ) : DropTarget

    /** Onto Trash: the dragged pages go to the trash (the delete dialog first if subpages are involved). */
    data object Trash : DropTarget

    /** Onto the Pinned section: the dragged pages are pinned (nothing moves). */
    data object Pin : DropTarget

    /** Into the open page's editor: links to the dragged pages at the drop position. */
    data object Editor : DropTarget
}

/** Whether a drop is possible, and if not, why (shown as the drag's tooltip). */
sealed interface DropVerdict {
    data object Allowed : DropVerdict

    data class Refused(val reason: String) : DropVerdict
}

/** Which part of a row the pointer is over: the middle half drops into it, the top and bottom quarters between rows. */
enum class RowZone { Above, Into, Below }

/** The drop rules, pure (docs/ui-sidebar.md "Drag and drop"). */
object SidebarDropRules {
    /** The zone for a pointer at [fractionY] (0 = the row's top edge, 1 = its bottom edge). */
    fun zoneAt(fractionY: Float): RowZone = when {
        fractionY < 0.25f -> RowZone.Above
        fractionY > 0.75f -> RowZone.Below
        else -> RowZone.Into
    }

    /**
     * The levels a drop between [above] and [below] (adjacent visible rows of the Pages section; either may be null at
     * the list's ends) can take: from [below]'s level (nothing may end up between a page and its shown subpages) to
     * [above]'s level, or one deeper when [above] shows its subpages directly below.
     */
    fun levelsBetween(above: SidebarRow?, below: SidebarRow?): IntRange {
        val minDepth = below?.depth ?: 0
        val maxDepth = when {
            above == null -> minDepth
            below != null && below.depth > above.depth -> below.depth
            else -> above.depth
        }
        return minDepth..maxDepth.coerceAtLeast(minDepth)
    }

    /**
     * The drop between rows [gapIndex] − 1 and [gapIndex] of [pageRows] (the Pages section's visible rows) at
     * [requestedDepth] (from the pointer's horizontal position), clamped to [levelsBetween].
     */
    fun between(tree: List<SidebarNode>, pageRows: List<SidebarRow>, gapIndex: Int, requestedDepth: Int): DropTarget.Between? {
        val above = pageRows.getOrNull(gapIndex - 1)
        val below = pageRows.getOrNull(gapIndex)
        if (above == null && below == null) return null
        val depth = requestedDepth.coerceIn(levelsBetween(above, below))
        val lineRow = above?.key ?: below!!.key
        val lineBelow = above != null
        if (above == null) return DropTarget.Between(parentId = null, beforePageId = below!!.pageId, depth = 0, lineRow = lineRow, lineBelow = false)
        if (depth == above.depth + 1) {
            // Above shows its subpages: the first of them follows directly.
            return DropTarget.Between(above.pageId, below?.pageId, depth, lineRow, lineBelow)
        }
        // A sibling right after the row above, or after its ancestor at that level.
        var sibling: SidebarRow = above
        val byKey = pageRows.associateBy { it.key }
        while (sibling.depth > depth) sibling = sibling.parentKey?.let(byKey::get) ?: break
        val position = PageTreeEdits.positionOf(tree, sibling.pageId) ?: return null
        val siblings = position.parentId?.let { PageTreeEdits.find(tree, it)?.children } ?: tree
        val next = siblings.getOrNull(position.index + 1)?.id
        return DropTarget.Between(position.parentId, next, depth, lineRow, lineBelow)
    }

    /** The level for a pointer [offsetX] px from the rows' start edge, with [indentPx] per level. */
    fun depthAt(offsetX: Float, indentPx: Float): Int = if (indentPx <= 0f) 0 else (offsetX / indentPx).toInt().coerceAtLeast(0)

    /**
     * Whether [roots] (the dragged pages without a dragged ancestor) may be dropped on [target]: never into one of them
     * or their subpages, only under a parent the user may edit (top level: `CreateTopLevel`), and only if at least one
     * root may move (the others are skipped and named). Only moves are judged here; Trash, Pin and Editor are judged
     * by their own plans (skips, editor read-only).
     */
    fun verdict(tree: List<SidebarNode>, roots: List<PageId>, target: DropTarget, access: PageChangeAccess): DropVerdict {
        val parentId = when (target) {
            is DropTarget.Into -> target.pageId
            is DropTarget.Between -> target.parentId
            DropTarget.Trash, DropTarget.Pin, DropTarget.Editor -> return DropVerdict.Allowed
        }
        if (roots.isEmpty()) return DropVerdict.Refused("Nothing to move")
        val titleOf = { pageId: PageId -> PageTreeEdits.find(tree, pageId)?.title.orEmpty() }
        if (parentId != null) {
            roots.firstOrNull { it == parentId }?.let { return DropVerdict.Refused("Can’t move “${titleOf(it)}” into itself") }
            roots.firstOrNull { PageTreeEdits.isSelfOrDescendant(tree, it, parentId) }?.let {
                return DropVerdict.Refused("Can’t move “${titleOf(it)}” into its own subpage")
            }
            if (!access.canEdit(parentId)) return DropVerdict.Refused("Can’t add subpages to “${titleOf(parentId)}”: view only")
        } else if (!access.canCreateTopLevel) {
            return DropVerdict.Refused("You can’t add pages at the top level")
        }
        // Mixed access: the drop moves the pages the user may change and says which were skipped (decision 4).
        if (roots.none(access::canEdit)) {
            return DropVerdict.Refused(if (roots.size == 1) "Needs edit access to move “${titleOf(roots.single())}”" else "Needs edit access to move these pages")
        }
        return DropVerdict.Allowed
    }

    /**
     * The sibling the moved pages go before, skipping siblings that are themselves being moved (`null` = last). Moving
     * pages "before" one of themselves would otherwise have nothing to anchor to.
     */
    fun resolveBefore(tree: List<SidebarNode>, parentId: PageId?, beforePageId: PageId?, moving: Set<PageId>): PageId? {
        if (beforePageId == null) return null
        val siblings = parentId?.let { PageTreeEdits.find(tree, it)?.children } ?: tree
        val start = siblings.indexOfFirst { it.id == beforePageId }
        if (start < 0) return null
        return siblings.drop(start).firstOrNull { it.id !in moving }?.id
    }

    /**
     * The keyboard's Alt+Shift+arrows on [roots] (all under one parent, in tree order): reorder among siblings (↑/↓),
     * indent into the previous sibling as its last subpage (→), or outdent to right after the parent (←). Null when
     * the step isn't possible (first/last already, no previous sibling, top level, or different parents).
     */
    fun keyboardStep(tree: List<SidebarNode>, roots: List<PageId>, step: KeyboardMoveStep): MoveDestination? {
        if (roots.isEmpty()) return null
        val positions = roots.map { PageTreeEdits.positionOf(tree, it) ?: return null }
        val parentId = positions.first().parentId
        if (positions.any { it.parentId != parentId }) return null
        val siblings = parentId?.let { PageTreeEdits.find(tree, it)?.children } ?: tree
        val rootSet = roots.toSet()
        val firstIndex = positions.minOf { it.index }
        val lastIndex = positions.maxOf { it.index }
        return when (step) {
            KeyboardMoveStep.Up -> {
                val previous = siblings.subList(0, firstIndex).lastOrNull { it.id !in rootSet } ?: return null
                MoveDestination(parentId, previous.id)
            }
            KeyboardMoveStep.Down -> {
                val next = siblings.drop(lastIndex + 1).firstOrNull { it.id !in rootSet } ?: return null
                val afterNext = siblings.drop(siblings.indexOf(next) + 1).firstOrNull { it.id !in rootSet }
                MoveDestination(parentId, afterNext?.id)
            }
            KeyboardMoveStep.Indent -> {
                val previous = siblings.subList(0, firstIndex).lastOrNull { it.id !in rootSet } ?: return null
                MoveDestination(previous.id, null)
            }
            KeyboardMoveStep.Outdent -> {
                parentId ?: return null
                val parentPosition = PageTreeEdits.positionOf(tree, parentId) ?: return null
                val grandSiblings = parentPosition.parentId?.let { PageTreeEdits.find(tree, it)?.children } ?: tree
                MoveDestination(parentPosition.parentId, grandSiblings.getOrNull(parentPosition.index + 1)?.id)
            }
        }
    }
}

/** Where moved pages go: under [parentId] (`null` = top level), before [beforePageId] (`null` = last). */
data class MoveDestination(val parentId: PageId?, val beforePageId: PageId?)

/** Alt+Shift+↑/↓/→/← in the tree. */
enum class KeyboardMoveStep { Up, Down, Indent, Outdent }
