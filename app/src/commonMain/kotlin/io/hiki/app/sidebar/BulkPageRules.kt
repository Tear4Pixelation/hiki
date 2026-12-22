package io.hiki.app.sidebar

/**
 * What the user may change in the page tree, answered from the session's access policy (docs/accounts.md A20:
 * `page.move` and `page.delete` need Edit on the page, a new parent needs Edit, the top level `CreateTopLevel`).
 * The sidebar only asks about pages it shows, so it never needs (or reveals) anything the client may not view.
 */
interface PageChangeAccess {
    /** Edit (or more) on [pageId]: it may be renamed, moved, trashed, and get subpages. */
    fun canEdit(pageId: PageId): Boolean

    /** The workspace capability to put pages at the top level. */
    val canCreateTopLevel: Boolean

    /**
     * May restore [pageId] from the trash: the server's `page.restore` footprint (Footprint.pageRestore), Edit on the
     * page, plus `CreateTopLevel` when it goes to the top level ([toTopLevel]). The Trash dialog and a broken link's
     * "Restore page" both ask this.
     */
    fun canRestore(pageId: PageId, toTopLevel: Boolean = false): Boolean = canEdit(pageId) && (!toTopLevel || canCreateTopLevel)

    companion object {
        /** Local workspaces, and sessions without an access policy: everything is allowed. */
        val Unrestricted: PageChangeAccess = object : PageChangeAccess {
            override fun canEdit(pageId: PageId): Boolean = true
            override val canCreateTopLevel: Boolean = true
        }
    }
}

/** Why a picked page is left out of a bulk action. */
enum class SkipReason {
    /** No edit access to the page itself. */
    PageReadOnly,

    /** Edit on the page, but not on every one of its (visible) subpages: it can't be trashed (decision 2026-11-18). */
    SubpageReadOnly,
}

data class SkippedPage(val pageId: PageId, val reason: SkipReason)

/** A bulk move: the pages that move (the selection's roots among the movable picks) and the picks left out. */
data class MovePlan(val roots: List<PageId>, val skipped: List<SkippedPage>, val pickedCount: Int)

/** One page with subpages in the delete dialog (variant B): its own With subpages / Flatten choice. */
data class DeleteQuestion(
    val pageId: PageId,
    val title: String,
    val iconKey: String?,
    /** Subpages at any depth (the visible ones). */
    val subpageCount: Int,
    /** Flatten moves the subpages to the page's parent, which needs edit access there (or top-level rights). */
    val flattenAllowed: Boolean,
)

/** A bulk delete: the deletable picks in tree order, the picks left out, and the questions for the dialog. */
data class DeletePlan(
    val deletable: List<PageId>,
    val skipped: List<SkippedPage>,
    val questions: List<DeleteQuestion>,
    val pickedCount: Int,
)

/**
 * The rules of the sidebar's bulk actions (docs/ui-sidebar.md "Multiselect"), pure so they can be tested.
 *
 * - **Move:** only the selection's roots move (picked pages without a picked ancestor); picked descendants keep their
 *   place under their moved parent, so the structure is preserved.
 * - **Delete:** pages are trashed top-down in tree order. A page whose picked ancestor goes "With subpages" goes along
 *   with it. A flattened page's subpages move up first; picked subpages among them are then trashed too, each with its
 *   own choice.
 * - **Access:** a pick without edit access is skipped (moving needs Edit on the page); a page can only be trashed with
 *   edit access to all of its subpages as well.
 */
object BulkPageRules {
    /** The picked pages in tree order (depth first). Picks that are not in [tree] are dropped. */
    fun inTreeOrder(tree: List<SidebarNode>, picked: Set<PageId>): List<PageId> {
        val ordered = mutableListOf<PageId>()
        fun walk(nodes: List<SidebarNode>) {
            for (node in nodes) {
                if (node.id in picked) ordered += node.id
                walk(node.children)
            }
        }
        walk(tree)
        return ordered
    }

    /** Picked pages without a picked ancestor, in tree order. */
    fun roots(tree: List<SidebarNode>, picked: Set<PageId>): List<PageId> {
        val roots = mutableListOf<PageId>()
        fun walk(nodes: List<SidebarNode>) {
            for (node in nodes) {
                if (node.id in picked) roots += node.id else walk(node.children)
            }
        }
        walk(tree)
        return roots
    }

    fun planMove(tree: List<SidebarNode>, picked: Set<PageId>, access: PageChangeAccess): MovePlan {
        val ordered = inTreeOrder(tree, picked)
        val (movable, readOnly) = ordered.partition(access::canEdit)
        return MovePlan(
            roots = roots(tree, movable.toSet()),
            skipped = readOnly.map { SkippedPage(it, SkipReason.PageReadOnly) },
            pickedCount = ordered.size,
        )
    }

    fun planDelete(tree: List<SidebarNode>, picked: Set<PageId>, access: PageChangeAccess): DeletePlan {
        val ordered = inTreeOrder(tree, picked)
        val deletable = mutableListOf<PageId>()
        val skipped = mutableListOf<SkippedPage>()
        val questions = mutableListOf<DeleteQuestion>()
        for (pageId in ordered) {
            val node = PageTreeEdits.find(tree, pageId) ?: continue
            when {
                !access.canEdit(pageId) -> skipped += SkippedPage(pageId, SkipReason.PageReadOnly)
                !allDescendants(node).all(access::canEdit) -> skipped += SkippedPage(pageId, SkipReason.SubpageReadOnly)
                else -> {
                    deletable += pageId
                    if (node.children.isNotEmpty()) {
                        val parentId = PageTreeEdits.positionOf(tree, pageId)?.parentId
                        questions += DeleteQuestion(
                            pageId = pageId,
                            title = node.title,
                            iconKey = node.iconKey,
                            subpageCount = PageTreeEdits.countDescendants(node),
                            flattenAllowed = if (parentId == null) access.canCreateTopLevel else access.canEdit(parentId),
                        )
                    }
                }
            }
        }
        return DeletePlan(deletable, skipped, questions, pickedCount = ordered.size)
    }

    /**
     * The deletable page whose "With subpages" takes [pageId] along (its nearest deletable ancestor that is not
     * flattened), or null if [pageId]'s own choice counts. The dialog shows such rows without a choice.
     */
    fun carriedBy(tree: List<SidebarNode>, deletable: List<PageId>, choices: Map<PageId, DeleteMode>, pageId: PageId): PageId? {
        val deletableSet = deletable.toSet()
        // Outermost first: an ancestor carried away by its own ancestor carries everything below it as well.
        return PageTreeEdits.pathTo(tree, pageId).dropLast(1).firstOrNull { ancestor ->
            ancestor.id in deletableSet && choiceOf(ancestor, choices) == DeleteMode.WithSubpages
        }?.id
    }

    /**
     * The trash steps for [deletable] with the dialog's [choices] (missing: With subpages), in tree order: a page goes
     * with its subpages or is flattened; pages carried by an ancestor's "With subpages" get no step of their own.
     */
    fun deleteSteps(tree: List<SidebarNode>, deletable: List<PageId>, choices: Map<PageId, DeleteMode>): List<Pair<PageId, DeleteMode>> {
        val deletableSet = deletable.toSet()
        val steps = mutableListOf<Pair<PageId, DeleteMode>>()
        fun walk(nodes: List<SidebarNode>) {
            for (node in nodes) {
                if (node.id in deletableSet) {
                    val mode = choiceOf(node, choices)
                    steps += node.id to mode
                    // Everything below goes along: nothing further to trash in this subtree.
                    if (mode == DeleteMode.WithSubpages) continue
                }
                walk(node.children)
            }
        }
        walk(tree)
        return steps
    }

    /**
     * "2 of 5 are skipped: you can only view them." for a bulk action's skipped picks, or null if none is skipped.
     * [total] is the number of picked pages.
     */
    fun skipNotice(skipped: List<SkippedPage>, total: Int): String? {
        if (skipped.isEmpty()) return null
        val count = skipped.size
        val subject = if (count == total) {
            if (count == 1) "This page is skipped" else "All $count are skipped"
        } else {
            "$count of $total ${if (count == 1) "is" else "are"} skipped"
        }
        val reasons = skipped.map { it.reason }.toSet()
        val them = if (count == 1) "it" else "them"
        val why = when (reasons) {
            setOf(SkipReason.PageReadOnly) -> "you don't have edit access to $them"
            setOf(SkipReason.SubpageReadOnly) -> "you don't have edit access to all of ${if (count == 1) "its" else "their"} subpages"
            else -> "you don't have edit access to $them or to all of their subpages"
        }
        return "$subject: $why."
    }

    private fun choiceOf(node: SidebarNode, choices: Map<PageId, DeleteMode>): DeleteMode =
        if (node.children.isEmpty()) DeleteMode.WithSubpages else choices[node.id] ?: DeleteMode.WithSubpages

    private fun allDescendants(node: SidebarNode): List<PageId> = node.children.flatMap { listOf(it.id) + allDescendants(it) }
}
