package io.hiki.app.sidebar

import kotlinx.coroutines.flow.StateFlow
import kotlin.jvm.JvmInline

// The sidebar's UI-side model. It is deliberately independent of `core` and `storage`: the store adapter
// (`data/StorePageTreeStore.kt`) maps the real page model onto these types; the in-memory implementation in
// InMemoryPageTreeStore.kt serves tests and previews.
//
// Mutations suspend: the real store writes through core operations and the serialized LocalOperationWriter
// (on web via a worker), and the tree flows update once the write is committed.

/** Identifies a page in the sidebar. */
@JvmInline
value class PageId(val value: String)

/** One page in the page tree, with its subpages in display order. */
data class SidebarNode(
    val id: PageId,
    val title: String,
    /** A Material Symbols name, e.g. `"description"`; `null` uses the default page icon. */
    val iconKey: String?,
    val children: List<SidebarNode> = emptyList(),
)

/** Read side of the page tree as the sidebar needs it. */
interface PageTreeSource {
    /** Top-level pages, each with its subtree. */
    val tree: StateFlow<List<SidebarNode>>

    /**
     * Pinned pages in display order. Ids of pages that are not (or no longer) in [tree] are ignored.
     * TEMPORARY: a local list per device until pinning becomes a synced operation (needs a new operation kind).
     */
    val pinnedPageIds: StateFlow<List<PageId>>
}

/** Where the caret goes in a page just created and opened. */
enum class NewPageFocus {
    /** The empty title (editor.md §11: new pages open with the caret in the title). */
    Title,

    /** The (empty) body, under a title that was given (search's "Create page", proposed — ui-search.md). */
    Body,
}

/** Where a page sits in the tree, e.g. to restore it from the trash at the same place. */
data class TreePosition(val parentId: PageId?, val index: Int)

/**
 * The top of a deleted subtree, as the trash lists it (docs/operations.md §6.6): the page with the
 * subpages that went to the trash with it.
 */
data class TrashEntry(
    val node: SidebarNode,
    /** Where the page was when it was deleted; restoring puts it back there. */
    val originalPosition: TreePosition,
    val deletedAtEpochMillis: Long,
) {
    /** All pages below [node] (not only its direct children). */
    val subpageCount: Int get() = PageTreeEdits.countDescendants(node)
}

/** What "Move to trash" does with the page's subpages (docs/operations.md §6.6). */
enum class DeleteMode {
    /** The page and its whole subtree go to the trash. */
    WithSubpages,

    /** Only the page goes to the trash; its subpages move up to its place, in their order. */
    Flatten,
}

/** The page tree plus the mutations the sidebar triggers. Implemented over the store by `StorePageTreeStore`. */
interface PageTreeStore : PageTreeSource, PageTreeHistory {
    /** Tops of deleted subtrees, most recently deleted first. */
    val trash: StateFlow<List<TrashEntry>>

    /**
     * Creates an untitled page under [parentId] (`null` = top level) at [index] (`null` = last). Returns its
     * id once it is in [tree], or `null` if the store refused it.
     */
    suspend fun createPage(parentId: PageId?, index: Int? = null, title: String = InMemoryPageTreeStore.UNTITLED, canvas: Boolean = false): PageId?

    suspend fun rename(pageId: PageId, newTitle: String)

    /** Moves [pageId] to the end of [newParentId]'s children (`null` = top level). */
    suspend fun move(pageId: PageId, newParentId: PageId?)

    /**
     * Moves [pageIds], in this order and next to each other, under [newParentId] (`null` = top level) before the
     * sibling [beforePageId] (`null` = last), as one undo group (`page.move` changes only). Pages that would land in
     * their own subtree, and pages not in the tree, are left out. Returns how many pages moved.
     */
    suspend fun moveAll(pageIds: List<PageId>, newParentId: PageId?, beforePageId: PageId?): Int

    /** TEMPORARY: local per device, not an operation (see [pinnedPageIds]); not part of the undo history. */
    fun setPinned(pageId: PageId, pinned: Boolean)

    /** Moves the page to the trash, with or without its subpages. Returns `false` if nothing changed. */
    suspend fun moveToTrash(pageId: PageId, mode: DeleteMode = DeleteMode.WithSubpages): Boolean

    /**
     * Trashes each page of [steps] in turn with its mode, as one undo group; each step sees the earlier ones (a
     * flattened page's subpages have moved up before a picked one among them is trashed). Steps whose page is no longer
     * in the tree are skipped. Returns how many pages went to the trash.
     */
    suspend fun moveAllToTrash(steps: List<Pair<PageId, DeleteMode>>): Int

    /**
     * Restores a trashed page (the top of a [TrashEntry]) with its subpages to its original position, or
     * to the end of the top level if [toTopLevel]. Returns `false` if nothing changed, e.g. because the
     * original parent is itself in the trash and [toTopLevel] is not set.
     */
    suspend fun restoreFromTrash(pageId: PageId, toTopLevel: Boolean = false): Boolean

    /**
     * Deletes a trashed page (the top of a [TrashEntry]) forever, with its subpages (`page.purge`, not undoable). It
     * leaves the trash at once; if the server refuses it (the user lacks Full access to the page or a subpage), it comes
     * back. Returns `false` if nothing was purged. Stores without purging (the in-memory preview store) return `false`.
     */
    suspend fun deleteForever(pageId: PageId): Boolean = false

    /**
     * "Empty trash": deletes every [TrashEntry] forever, one purge each, so the server keeps only those the user may not
     * purge. Returns how many entries were purged on the device. Also the hook for the storage-full notice's "Free up
     * space" (ui-storage.md): a purge is accepted by a full workspace and lowers its usage.
     */
    suspend fun emptyTrash(): Int = 0

    /**
     * TEMPORARY: debug helper, kept until two-device testing has fully replaced it (docs/ui-sidebar.md). Renames
     * [pageId] to "<title> (remote)" as another device would (never recorded in the undo history, never anything but
     * a rename), so the undo-conflict dialog can be tried. Returns `false` if nothing was changed (unknown page, or
     * the other device could not reach the server).
     */
    suspend fun simulateRemoteEdit(pageId: PageId): Boolean
}

/**
 * Local, per-device UI settings of the sidebar (spec "State"): not synced. Persisted per device by
 * `PersistedSidebarLocalSettings`; [InMemorySidebarLocalSettings] for tests and previews.
 */
interface SidebarLocalSettings {
    /** Pages whose subpages are shown. */
    val expandedPageIds: StateFlow<Set<PageId>>

    fun setPageExpanded(pageId: PageId, expanded: Boolean)

    /** Whether the rail shows the page tree (expanded) or the narrow rail (collapsed). */
    val railExpanded: StateFlow<Boolean>

    fun setRailExpanded(expanded: Boolean)

    /** Width of the expanded rail in dp, within [SidebarMetrics.MinRailWidthDp]..[SidebarMetrics.MaxRailWidthDp]. */
    val railWidthDp: StateFlow<Float>

    fun setRailWidthDp(widthDp: Float)
}

/**
 * Everything the user can do in the sidebar. The UI calls only these. Creating, renaming and moving run in
 * the background (the tree updates when the write is committed); the calls whose result the UI needs suspend.
 */
interface SidebarActions {
    /** The page shown in the content area, or `null`. */
    val currentPageId: StateFlow<PageId?>

    fun open(pageId: PageId)

    fun toggleExpanded(pageId: PageId)

    /**
     * Creates a subpage of [parentId] and opens the new page. The parent's expansion is left alone: a collapsed parent
     * shows only the new page, its other subpages stay hidden (the revealed path, [flattenSidebar]).
     */
    fun addSubpage(parentId: PageId)

    /** Creates a page at the end of the top level and opens it. */
    fun newTopLevelPage()

    /**
     * Creates a canvas (docs/canvas.md §1): a subpage of [parentId] (null: at the end of the top level), and opens it.
     */
    fun newCanvas(parentId: PageId?) {}

    /**
     * Search's "Create page “query”": creates a page titled [title] at the end of the top level and opens it, with the
     * caret in its body ([NewPageFocus.Body]).
     */
    fun newTopLevelPage(title: String)

    /** The FAB's action: see "Implementation notes" in docs/ui-sidebar.md. */
    fun newPageNextToCurrent()

    fun rename(pageId: PageId, newTitle: String)

    fun moveTo(pageId: PageId, newParentId: PageId?)

    /**
     * Bulk move (multiselect, drag and drop): see [PageTreeStore.moveAll]. The new parent is expanded so the pages stay
     * visible. Returns how many pages moved.
     */
    suspend fun moveAll(pageIds: List<PageId>, newParentId: PageId?, beforePageId: PageId?): Int

    /**
     * Bulk "Move to trash": see [PageTreeStore.moveAllToTrash]. If the open page goes, its nearest remaining ancestor
     * opens. Returns how many pages went to the trash.
     */
    suspend fun deleteAll(steps: List<Pair<PageId, DeleteMode>>): Int

    fun pin(pageId: PageId)

    fun unpin(pageId: PageId)

    /** Sends the page to the trash (see [DeleteMode]). Returns `false` if nothing was deleted. */
    suspend fun delete(pageId: PageId, mode: DeleteMode = DeleteMode.WithSubpages): Boolean

    /** See [PageTreeStore.restoreFromTrash]. */
    suspend fun restoreFromTrash(pageId: PageId, toTopLevel: Boolean = false): Boolean

    /** See [PageTreeStore.deleteForever]. */
    suspend fun deleteForever(pageId: PageId): Boolean = false

    /** See [PageTreeStore.emptyTrash] (also the storage-full notice's "Free up space" hook). */
    suspend fun emptyTrash(): Int = 0

    /** Whether [undo] / [redo] have anything to do (drives the Undo and Redo buttons). */
    val canUndo: StateFlow<Boolean>
    val canRedo: StateFlow<Boolean>

    /** Undoes the last change (Ctrl+Z). A [HistoryOutcome.Conflict] changes nothing; see [applyAnyway]. */
    suspend fun undo(): HistoryOutcome

    /** Redoes the last undone change (Ctrl+Shift+Z). */
    suspend fun redo(): HistoryOutcome

    /** "Undo anyway" / "Redo anyway" after a conflict. */
    suspend fun applyAnyway(conflict: HistoryConflict): HistoryOutcome

    /**
     * TEMPORARY: see [PageTreeStore.simulateRemoteEdit]. [pageId] `null` targets the open page. Returns `false` if
     * nothing was changed.
     */
    suspend fun simulateRemoteEdit(pageId: PageId? = null): Boolean
}
