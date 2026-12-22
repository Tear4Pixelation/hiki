package io.hiki.app.move

import io.hiki.app.sidebar.PageChangeAccess
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.PageTreeEdits
import io.hiki.app.sidebar.SidebarNode

// The Move dialog's pure parts (hiki/docs/move-across-workspaces.md §7, mockups/move-dialog.html): the destination list
// (tree, Tags filter, Sort, flat with paths), and the dialog's and snackbar's texts.

/** The Sort chip's options (D9: Tree order, Title A–Z, Recently opened on this device). */
enum class MoveSort(val label: String) { Tree("Tree order"), Title("Title A–Z"), Recent("Recently opened") }

/** A destination page before filtering: its place in the tree ([depth], ancestors' titles in [path]) and its tags. */
data class MoveListPage(
    val id: String,
    val title: String,
    val iconKey: String?,
    val depth: Int,
    val path: List<String>,
    val tags: List<String>,
)

/** The pages a destination list offers and whether Top level is offered. */
data class MoveDestinations(val pages: List<MoveListPage>, val topLevel: Boolean)

/** One row of the list: Top level (a destination, never filtered) or a page (tree row, or flat with its path). */
sealed interface MoveRow {
    data object TopLevel : MoveRow

    data class Page(val page: MoveListPage, val flat: Boolean) : MoveRow
}

/** The list as shown: [rows], whether it is flat, and the "3 of 12 pages" count while filtering. */
data class MoveListView(val rows: List<MoveRow>, val flat: Boolean, val filtering: Boolean, val matchCount: Int, val totalCount: Int) {
    /** Filtering left no page (Top level may still be there): "No pages here have these tags." */
    val empty: Boolean get() = filtering && matchCount == 0
    val countText: String? get() = if (filtering) "$matchCount of $totalCount ${if (totalCount == 1) "page" else "pages"}" else null
}

object MoveLists {
    /**
     * The open workspace's destinations for moving [roots] (BulkPageRules.planMove's roots): every page outside their
     * subtrees that the caller may edit; the shared current parent (and Top level, when all are there already) is left
     * out, as in today's Move dialog. Pages that aren't destinations still give their subpages depth and path.
     */
    fun source(tree: List<SidebarNode>, roots: Set<PageId>, access: PageChangeAccess, tags: Map<String, List<String>>): MoveDestinations {
        val parents = roots.map { PageTreeEdits.positionOf(tree, it)?.parentId }.distinct()
        val sharedParent = parents.singleOrNull()
        val allShareParent = parents.size == 1
        val pages = mutableListOf<MoveListPage>()
        fun collect(nodes: List<SidebarNode>, depth: Int, path: List<String>) {
            for (node in nodes) {
                if (node.id in roots) continue
                val title = node.title.ifBlank { "Untitled" }
                if (!(allShareParent && node.id == sharedParent) && access.canEdit(node.id)) {
                    pages += MoveListPage(node.id.value, title, node.iconKey, depth, path, tags[node.id.value].orEmpty())
                }
                collect(node.children, depth + 1, path + title)
            }
        }
        collect(tree, 0, emptyList())
        return MoveDestinations(pages, topLevel = !(allShareParent && sharedParent == null) && access.canCreateTopLevel)
    }

    /** Another workspace's destinations: pages the caller may add subpages to; the others still give depth and path. */
    fun destination(tree: DestinationTree): MoveDestinations {
        val visible = tree.pages.map { it.id }.toSet()
        val children = tree.pages.groupBy { page -> page.parentId?.takeIf { it in visible } }
        val pages = mutableListOf<MoveListPage>()
        fun collect(parentId: String?, depth: Int, path: List<String>) {
            for (page in children[parentId].orEmpty()) {
                val title = page.title.ifBlank { "Untitled" }
                if (page.canAddSubpages) pages += MoveListPage(page.id, title, page.iconKey, depth, path, page.tags)
                collect(page.id, depth + 1, path + title)
            }
        }
        collect(null, 0, emptyList())
        return MoveDestinations(pages, tree.canCreateTopLevel)
    }

    /** The workspace's tags among [pages], A–Z (case-insensitive, first spelling wins), for the Tags menu. */
    fun allTags(pages: List<MoveListPage>): List<String> =
        pages.flatMap { it.tags }.distinctBy { it.lowercase() }.sortedBy { it.lowercase() }

    /**
     * The list for [tags] (pages with any of them) and [sort]. Tree order without a filter keeps the tree; a filter or
     * another sort makes it flat, each page with its path (D9). Recently opened: [recents] first, newest first, then
     * the rest in tree order. Top level stays first and is never filtered.
     */
    fun view(destinations: MoveDestinations, tags: Set<String>, sort: MoveSort, recents: List<String>): MoveListView {
        val wanted = tags.map { it.lowercase() }.toSet()
        val filtering = wanted.isNotEmpty()
        val matches = destinations.pages.filter { page -> !filtering || page.tags.any { it.lowercase() in wanted } }
        val flat = filtering || sort != MoveSort.Tree
        val sorted = when (sort) {
            MoveSort.Tree -> matches
            MoveSort.Title -> matches.sortedWith(compareBy<MoveListPage> { it.title.lowercase() }.thenBy { it.title })
            MoveSort.Recent -> {
                val rank = recents.withIndex().associate { (index, id) -> id to index }
                matches.withIndex().sortedWith(compareBy({ rank[it.value.id] ?: Int.MAX_VALUE }, { it.index })).map { it.value }
            }
        }
        val rows = buildList {
            if (destinations.topLevel) add(MoveRow.TopLevel)
            sorted.forEach { add(MoveRow.Page(it, flat)) }
        }
        return MoveListView(rows, flat, filtering, matches.size, destinations.pages.size)
    }

    /** The Tags chip: "Tags", "#reading", "#reading +1". */
    fun tagChipLabel(tags: List<String>): String = when (tags.size) {
        0 -> "Tags"
        1 -> "#${tags[0]}"
        else -> "#${tags[0]} +${tags.size - 1}"
    }

    /** A flat row's second line: its path ("Engineering › Specs") or "Top level". */
    fun pathText(page: MoveListPage): String = if (page.path.isEmpty()) "Top level" else page.path.joinToString(" › ")
}

/** The dialog's and snackbar's words (§7; the verb changes for Copy, decided 2026-11-24). */
object MoveTexts {
    /** "“Reading list”" or "3 pages". */
    fun subject(singleTitle: String?, count: Int): String = if (count == 1 && singleTitle != null) "“${singleTitle.ifBlank { "Untitled" }}”" else "$count pages"

    fun verb(verb: MoveVerb): String = if (verb == MoveVerb.Move) "Move" else "Copy"

    fun pastVerb(verb: MoveVerb): String = if (verb == MoveVerb.Move) "Moved" else "Copied"

    /** "Move “Reading list” to…", "Copy 3 pages to…". */
    fun dialogTitle(verb: MoveVerb, singleTitle: String?, count: Int): String = "${verb(verb)} ${subject(singleTitle, count)} to…"

    /** "Move to Ontic Labs?". */
    fun reviewTitle(verb: MoveVerb, workspaceName: String): String = "${verb(verb)} to $workspaceName?"

    /** The picker menu's second group. */
    fun otherWorkspacesLabel(verb: MoveVerb): String = "${verb(verb)} to another workspace"

    /** The note under the other workspaces. */
    fun menuNote(verb: MoveVerb, online: Boolean): String =
        if (online) "Only workspaces where you can add pages are listed." else "${if (verb == MoveVerb.Move) "Moving" else "Copying"} to another workspace needs a connection."

    /**
     * Move to… for a member of a shared workspace (decided 2026-11-25): the other workspaces stay listed, disabled, with
     * this note, since copying has its own action.
     */
    fun adminsOnlyMoveOut(sourceName: String): String = "Only admins can move pages out of $sourceName. Use Copy to…"

    /** Copy to…'s menu when no other workspace takes pages from the caller. */
    const val NO_COPY_TARGETS: String = "No other workspace where you can add pages"

    /**
     * The field's support line. Copy to… ([verb] Copy) before a pick ([otherSelected] false) explains itself; offline,
     * Move to… still moves within this workspace while Copy to… can't do anything.
     */
    fun supportText(otherSelected: Boolean, verb: MoveVerb, online: Boolean, unavailableReason: String?): String? = when {
        !online -> if (verb == MoveVerb.Move) "Offline: you can move within this workspace only." else "Offline: copying to another workspace needs a connection."
        otherSelected -> if (verb == MoveVerb.Move) "Another workspace. You’ll see what changes before anything moves." else "Another workspace. You’ll see what the copy gets before anything is copied."
        unavailableReason != null -> unavailableReason
        verb == MoveVerb.Copy -> "The copy gets new pages there; the original stays here."
        else -> null
    }

    /** The agents pop-up's headline. */
    fun agentsTitle(conflict: AgentConflict, workspaceName: String): String =
        if (conflict.workspaceDisallows) "Agents aren’t allowed in $workspaceName" else "Agents can’t come along"

    /** The agents pop-up's lede (`**bold**` marks). */
    fun agentsLede(singleTitle: String?, count: Int, workspaceName: String, verb: MoveVerb = MoveVerb.Move): String {
        val them = if (count == 1) "it and its subpages" else "them"
        val subject = if (count == 1 && singleTitle != null) "**${singleTitle.ifBlank { "Untitled" }}**" else "**$count pages**"
        return "To ${verb(verb).lowercase()} $subject there, remove these agents from $them. Their owners can’t add them back in $workspaceName."
    }

    fun sharesTitle(workspaceName: String): String = "You can’t share pages in $workspaceName"

    fun sharesLede(workspaceName: String): String =
        "Editors can’t change who has access in $workspaceName, so these shares can’t come along. Remove them to move, or ask an admin of $workspaceName to move it for you."

    /** "Keep sharing with Family’s **3 people**?". */
    fun groupQuestion(group: WorkspaceGroupShare): String =
        "Keep sharing with ${group.group.name}’s **${group.memberCount} ${if (group.memberCount == 1) "person" else "people"}**?"

    /** What one type choice did, for the snackbar. */
    fun outcomeText(choice: TypeChoice): String = when (choice) {
        TypeChoice.UseTheirs -> "used theirs"
        TypeChoice.BringCopy -> "brought a copy"
        TypeChoice.KeepAsProperties -> "kept as page properties"
    }

    /**
     * The snackbar after a move or copy (decided 2026-11-24: it says what happened to the types): "Moved “Reading list”
     * to Ontic Labs. Book: brought a copy"; two types: "Book: used theirs, Film: brought a copy"; more: by choice
     * ("4 types: 3 used theirs, 1 brought a copy").
     */
    fun doneText(result: MoveResult, singleTitle: String?, count: Int): String {
        val head = "${pastVerb(result.verb)} ${subject(singleTitle, count)} to ${result.targetWorkspaceName}"
        val outcomes = result.typeOutcomes
        return when {
            outcomes.isEmpty() -> head
            outcomes.size <= 2 -> "$head. " + outcomes.joinToString(", ") { "${it.name}: ${outcomeText(it.choice)}" }
            else -> {
                val byChoice = outcomes.groupBy { it.choice }
                "$head. ${outcomes.size} types: " + TypeChoice.entries.mapNotNull { choice -> byChoice[choice]?.let { "${it.size} ${outcomeText(choice)}" } }.joinToString(", ")
            }
        }
    }

    /** The snackbar after Undo. */
    fun undoneText(result: MoveResult, singleTitle: String?, count: Int): String =
        if (result.verb == MoveVerb.Move) "Moved ${subject(singleTitle, count)} back" else "Deleted the copy in ${result.targetWorkspaceName}"

    /**
     * "Board · a tab on “Reading list”", "Table · a tab on “Reading list” and 2 other pages", "Table · a view of Book";
     * a tab on more moved pages: "Board · a tab on “Reading list” and 1 more" (staying pages: "… and 1 more, and 2 other pages").
     */
    fun savedViewSupporting(view: MoveSavedView): String {
        val kind = if (view.kind == SavedViewKind.Board) "Board" else "Table"
        if (view.isTypeView) return "$kind · a view of ${view.typeName ?: "its type"}"
        val more = if (view.tabPages > 1) " and ${view.tabPages - 1} more" else ""
        val others = when (view.otherPages) {
            0 -> ""
            1 -> "${if (more.isEmpty()) "" else ","} and 1 other page"
            else -> "${if (more.isEmpty()) "" else ","} and ${view.otherPages} other pages"
        }
        return "$kind · a tab on “${view.tabPageTitle?.ifBlank { null } ?: "Untitled"}”$more$others"
    }

    /**
     * A saved view's trailing text: a tab is "Copied" or "This table only"; a type's view is "Copied" only when copying
     * and its type comes along ([typeComes]), else "Stays here" (the row is struck through).
     */
    fun savedViewTrailing(view: MoveSavedView, copying: Boolean, typeComes: Boolean): String = when {
        !view.isTypeView -> if (copying) "Copied" else "This table only"
        copying && typeComes -> "Copied"
        else -> "Stays here"
    }

    /** A type's saved view with its type's current choice (null: not a type of the preview) and a brought copy's name. */
    data class TypeView(val view: MoveSavedView, val choice: TypeChoice?, val copyName: String?, val targetTypeName: String? = null)

    /**
     * The supporting text of "Bring copies of saved views" (move-across-workspaces.md §3.2): not allowed, off, or on
     * (one sentence more per type view, following its type's choice).
     */
    fun savedViewsText(verb: MoveVerb, sourceName: String, targetName: String, allowed: Boolean, copying: Boolean, typeViews: List<TypeView>): String {
        val source = sourceName.ifBlank { "This workspace" }
        if (!allowed) return "Only admins and editors of $targetName add saved views. The tabs keep their setup as views of their table only."
        if (!copying) return "The tabs keep their setup as views of their table only. $source keeps every saved view."
        val tables = if (verb == MoveVerb.Copy) "the copied tables use them" else "and the moved tables use them"
        val head = "Copies go to $targetName, $tables. $source keeps its own, so other pages still show them."
        return head + typeViews.joinToString("") { typeView ->
            val name = typeView.view.name
            val typeName = typeView.view.typeName ?: "its type"
            when (typeView.choice) {
                TypeChoice.KeepAsProperties -> " “$name” stays: $typeName doesn’t come along."
                TypeChoice.UseTheirs -> " “$name” comes along as a view of their ${typeView.targetTypeName ?: typeName}."
                TypeChoice.BringCopy, null -> " “$name” comes along with ${typeView.copyName ?: typeName}."
            }
        }
    }

    /** A failed call's line in the review (§7 "Errors"). */
    fun failureText(call: MoveCall<*>, workspaceName: String): String? = when (call) {
        is MoveCall.Done -> null
        MoveCall.Changed -> "Something changed: check again"
        is MoveCall.QuotaExceeded -> "Not enough storage in $workspaceName" + (call.needed?.let { " (needs $it)" } ?: "")
        MoveCall.Offline -> "You’re offline: nothing was moved"
        is MoveCall.Refused -> call.message
    }
}
