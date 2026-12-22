package io.hiki.core.databases

import io.hiki.core.lang.FormulaPlace
import io.hiki.core.lang.HIKI_SYNTAX
import io.hiki.core.lang.LangContext
import io.hiki.core.lang.LangSchema
import io.hiki.core.lang.LangType
import io.hiki.core.lang.SchemaRename
import io.hiki.core.lang.Syntax
import io.hiki.core.lang.hikiLanguage
import io.hiki.core.lang.rewriteForRenames
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.SavedView
import io.hiki.core.model.TypeId
import io.hiki.core.operations.Change
import io.hiki.core.operations.Trash
import io.hiki.core.properties.TypeRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// ---- Codec (docs/databases.md D11.1) ----

/**
 * The view of a saved view's stored [text] (canonical JSON of a [ViewConfig]); null if this build can't read it (a
 * newer Hiki's fields, proposed 51) or it breaks D1's limits.
 */
fun parseSavedViewConfig(text: String): ViewConfig? {
    if (text.length > DatabaseLimits.MAX_CONFIG_LENGTH) return null
    val view = runCatching { DatabaseJson.decodeFromString(ViewConfig.serializer(), text) }.getOrNull() ?: return null
    return view.takeIf { validateView(it) == null }
}

/** [view] as a saved view's stored text: canonical JSON, keys sorted, defaults left out (equal views, equal text). */
fun renderSavedViewConfig(view: ViewConfig): String = canonicalElement(ViewConfig.serializer(), view).toString()

/** [view] as the JSON a `savedView.create` carries. */
fun savedViewValue(view: ViewConfig): JsonElement = canonicalElement(ViewConfig.serializer(), view)

private val LenientJson = Json { ignoreUnknownKeys = true; isLenient = false }

/**
 * The name in a saved view's stored [text], also when the rest can't be read (an unreadable view still has a name for
 * the placeholder and the manage dialog); null if there is none.
 */
fun savedViewName(text: String): String? = runCatching {
    ((LenientJson.parseToJsonElement(text) as? JsonObject)?.get("name") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
}.getOrNull()?.takeIf { validateName(it) == null }

// ---- What a block's saved slot shows (D11.4) ----

/** What a `ViewSlot.Saved` shows. */
sealed interface SavedViewState {
    /** The shared view, shown with `this` bound to the block's page. */
    data class Live(val view: ViewConfig) : SavedViewState

    /**
     * Deleted everywhere ("Saved view “Class tests” was deleted", with **Restore** = [planRestoreSavedView] and
     * **Remove from this page** = [planRemoveSlot]). [name] null when it can't be read.
     */
    data class Deleted(val name: String?) : SavedViewState

    /** Written by a newer Hiki ("Update Hiki"); [name] if it can be read. Nothing can be changed. */
    data class Unreadable(val name: String?) : SavedViewState

    /**
     * No such saved view on this device: the block came from elsewhere (a paste from another workspace) or its saved
     * view hasn't arrived yet. **Proposed**: the same placeholder without Restore ("This saved view isn't available").
     */
    data object Missing : SavedViewState
}

/** The state of a saved view [row] (null: none with that id). */
fun savedViewState(row: SavedView?): SavedViewState {
    if (row == null) return SavedViewState.Missing
    val view = row.view
    return when {
        row.deleted -> SavedViewState.Deleted(view?.name ?: savedViewName(row.config))
        view == null -> SavedViewState.Unreadable(savedViewName(row.config))
        else -> SavedViewState.Live(view)
    }
}

/**
 * One live slot of a block with its view resolved: a local slot's own view, or a saved slot's [saved] state ([view]
 * set only when it is [SavedViewState.Live]).
 */
data class ResolvedSlot(val slotId: ViewSlotId, val slot: ViewSlot, val view: ViewConfig?, val saved: SavedViewState?) {
    val isSaved: Boolean get() = slot is ViewSlot.Saved
}

/** The live slots of [config] in display order, saved ones resolved against [savedViews] (by id, deleted ones included). */
fun resolveSlots(config: DatabaseConfig, savedViews: Map<SavedViewId, SavedView>): List<ResolvedSlot> =
    liveSlots(config).map { (slotId, slot) ->
        when (slot) {
            is ViewSlot.Local -> ResolvedSlot(slotId, slot, slot.view, null)
            is ViewSlot.Saved -> {
                val state = savedViewState(savedViews[slot.savedViewId])
                ResolvedSlot(slotId, slot, (state as? SavedViewState.Live)?.view, state)
            }
        }
    }

/** The saved views [config]'s live slots show. */
fun savedViewRefs(config: DatabaseConfig): Set<SavedViewId> =
    liveSlots(config).mapNotNullTo(LinkedHashSet()) { (it.second as? ViewSlot.Saved)?.savedViewId }

/** "Insert saved view ▸": whether [savedViewId] is already one of [config]'s live views ("already here", disabled). */
fun isSavedViewInBlock(config: DatabaseConfig, savedViewId: SavedViewId): Boolean = savedViewId in savedViewRefs(config)

// ---- Where a saved view is used (D11.3) ----

/**
 * One database block showing a saved view. [descriptionOf] is set when the page is a type's hidden description page
 * (ui-types.md T1; it opens the type editor, not a page).
 */
data class SavedViewUse(val blockId: BlockId, val pageId: PageId, val pageTitle: String, val descriptionOf: TypeId? = null)

/**
 * Which saved views the live database blocks of visible pages show (D11.3): a live `ViewSlot.Saved` in a block that
 * isn't deleted, on a page that is neither deleted nor under a deleted page. Uses per view ordered by page title
 * (ignoring case), then page id, then block id. [blocks] may hold any blocks; non-database ones are skipped.
 */
fun collectSavedViewUses(blocks: Collection<Block>, pages: Map<PageId, Page>): Map<SavedViewId, List<SavedViewUse>> {
    val visible = Trash.visiblePageIds(pages)
    val uses = HashMap<SavedViewId, MutableList<SavedViewUse>>()
    for (block in blocks) {
        if (block.deleted || block.pageId !in visible || !isDatabaseBlockText(block.text)) continue
        val config = parseDatabaseBlock(block.text) ?: continue
        val page = pages.getValue(block.pageId)
        for (savedViewId in savedViewRefs(config)) {
            uses.getOrPut(savedViewId) { ArrayList() } += SavedViewUse(block.id, page.id, page.title, page.descriptionOf)
        }
    }
    return uses.mapValues { (_, list) -> list.sortedWith(savedViewUseOrder) }
}

private val savedViewUseOrder: Comparator<SavedViewUse> =
    compareBy<SavedViewUse>({ it.pageTitle.lowercase() }, { it.pageId.value }, { it.blockId.value })

/**
 * A saved view for the "Manage saved views…" dialog, the "Insert saved view ▸" submenu and Ctrl+K: its [name] (the
 * stored name even when unreadable; "Saved view" if there is none), [kind] (null when unreadable), and where it is used.
 * [pageCount] is "Used on N pages" (distinct pages: a page with two blocks showing it counts once).
 */
data class SavedViewSummary(
    val id: SavedViewId,
    val name: String,
    val kind: ViewKind?,
    val deleted: Boolean,
    val readable: Boolean,
    val uses: List<SavedViewUse>,
) {
    val pageCount: Int get() = uses.mapTo(HashSet()) { it.pageId }.size

    /** The distinct pages using it, in [uses]' order (for "Used on N pages ▸" and the delete confirmation). */
    val pages: List<SavedViewUse> get() = uses.distinctBy { it.pageId }
}

/** What a saved view without a readable name is called. **Proposed.** */
const val UNNAMED_SAVED_VIEW: String = "Saved view"

/**
 * [rows] as summaries, by name (ignoring case), then id; deleted ones only with [includeDeleted]. [uses] from
 * [collectSavedViewUses].
 */
fun summarizeSavedViews(
    rows: Collection<SavedView>,
    uses: Map<SavedViewId, List<SavedViewUse>>,
    includeDeleted: Boolean = false,
): List<SavedViewSummary> = rows
    .filter { includeDeleted || !it.deleted }
    .map { row ->
        val view = row.view
        SavedViewSummary(
            id = row.id,
            name = view?.name ?: savedViewName(row.config) ?: UNNAMED_SAVED_VIEW,
            kind = view?.kind,
            deleted = row.deleted,
            readable = view != null,
            uses = uses[row.id].orEmpty(),
        )
    }
    .sortedWith(compareBy<SavedViewSummary>({ it.name.lowercase() }, { it.id.value }))

/**
 * Ctrl+K (G2): the live saved views whose name contains [query] (ignoring case, trimmed), names starting with it
 * first, then by name; at most [limit]. A blank query finds nothing.
 */
fun searchSavedViews(summaries: Collection<SavedViewSummary>, query: String, limit: Int = 20): List<SavedViewSummary> {
    val needle = query.trim().lowercase()
    if (needle.isEmpty()) return emptyList()
    return summaries
        .filter { !it.deleted && needle in it.name.lowercase() }
        .sortedWith(compareBy<SavedViewSummary>({ !it.name.lowercase().startsWith(needle) }, { it.name.lowercase() }, { it.id.value }))
        .take(limit)
}

// ---- Planners (D11.2): each list is one operation, one undo step ----

/** A new saved view with [view] (as it is, name included). */
fun planCreateSavedView(savedViewId: SavedViewId, view: ViewConfig): Change.SavedViewCreate =
    Change.SavedViewCreate(savedViewId, savedViewValue(view))

/**
 * "Save as reusable view…": the local view in [slotId] becomes the saved view [savedViewId] called [name], and the
 * slot shows it from now on (same slot id and position, so the block's active view stays). Empty when [slotId] isn't
 * a local view of [config] or [name] isn't a valid view name (the dialog refuses an empty name).
 */
fun planSaveAsReusableView(
    blockId: BlockId,
    config: DatabaseConfig,
    slotId: ViewSlotId,
    savedViewId: SavedViewId,
    name: String,
): List<Change> {
    val slot = config.views[slotId] as? ViewSlot.Local ?: return emptyList()
    val trimmed = name.trim()
    if (validateName(trimmed) != null) return emptyList()
    val saved = ViewSlot.Saved(slot.position, slot.deleted, savedViewId)
    return listOf(
        planCreateSavedView(savedViewId, slot.view.copy(name = trimmed)),
        Change.DatabaseSet(blockId, DatabaseField.Slot(slotId), fieldValue(ViewSlot.serializer(), saved)),
    )
}

/** "Insert saved view ▸": a new slot after the last one showing [savedViewId]. */
fun planInsertSavedView(blockId: BlockId, config: DatabaseConfig, savedViewId: SavedViewId, newSlotId: ViewSlotId): Change.DatabaseSet {
    val position = io.hiki.core.ordering.FractionalIndex.between(config.views.values.maxOfOrNull { it.position }, null)
    return Change.DatabaseSet(blockId, DatabaseField.Slot(newSlotId), fieldValue(ViewSlot.serializer(), ViewSlot.Saved(position, savedViewId = savedViewId)))
}

/**
 * Edits of a saved view (D10: the settings dialog's Done, rename, columns, footer cells): the `savedView.set`s of the
 * fields that differ between [opened] and [edited], so another device's changes to other fields survive.
 */
fun planEditSavedView(savedViewId: SavedViewId, opened: ViewConfig, edited: ViewConfig): List<Change.SavedViewSet> =
    diffViewConfig(DIFF_BLOCK, DIFF_SLOT, opened, edited).map { set ->
        Change.SavedViewSet(savedViewId, (set.field as DatabaseField.View).field, set.value)
    }

/** Where a view's edits go (D10, G27): a block's local slot, or a saved view (every page showing it, D11). */
sealed interface ViewTarget {
    data class Block(val blockId: BlockId, val slotId: ViewSlotId) : ViewTarget

    data class Saved(val savedViewId: SavedViewId) : ViewTarget
}

/** The target of the view in [slotId] of [blockId]: the saved view a saved slot shows, else the slot itself. */
fun viewTarget(blockId: BlockId, slotId: ViewSlotId, slot: ViewSlot): ViewTarget = when (slot) {
    is ViewSlot.Local -> ViewTarget.Block(blockId, slotId)
    is ViewSlot.Saved -> ViewTarget.Saved(slot.savedViewId)
}

/**
 * D10's settings diff for either target: `database.set`s for a local slot ([diffViewConfig]), `savedView.set`s for a
 * saved view ([planEditSavedView]). Only the fields that differ, so another device's changes to other fields survive.
 */
fun diffViewConfig(opened: ViewConfig, edited: ViewConfig, target: ViewTarget): List<Change> = when (target) {
    is ViewTarget.Block -> diffViewConfig(target.blockId, target.slotId, opened, edited)
    is ViewTarget.Saved -> planEditSavedView(target.savedViewId, opened, edited)
}

// diffViewConfig's block and slot are only carried through; any well-formed ids do.
private val DIFF_BLOCK = BlockId("00000000-0000-7000-8000-000000000000")
private val DIFF_SLOT = ViewSlotId("00000000-0000-7000-8000-000000000000")

/** "Rename view" on a saved view ("on every page"). */
fun planRenameSavedView(savedViewId: SavedViewId, name: String): Change.SavedViewSet =
    Change.SavedViewSet(savedViewId, ViewField.Name, JsonPrimitive(name.trim()))

/** "Delete everywhere": a tombstone; every block showing it gets the placeholder (D11.4). */
fun planDeleteSavedView(savedViewId: SavedViewId): Change.SavedViewDelete = Change.SavedViewDelete(savedViewId)

/** The placeholder's (and the manage dialog's) **Restore**. */
fun planRestoreSavedView(savedViewId: SavedViewId): Change.SavedViewRestore = Change.SavedViewRestore(savedViewId)

// ---- Renames rewrite saved views' formulas too (D12, G20) ----

/** A saved view's formula a rename could not rewrite fully. */
/**
 * D12 (G20) with G23 for saved views: the `formula.rewrite`s ([SavedViewFormulaTarget]) that rewrite the query and
 * Custom… footer formulas of every saved view in [savedViews] (deleted ones too, so a restore brings back working
 * code) for [renames], to go into the same operation as the renames. [before] is the registry **before** the renames.
 * Each is a compare-and-set, so a concurrent edit that lands first is never overwritten; the rename follow-up
 * ([planRenameFollowUps]) then re-applies the rename to it. Sites: [savedViewFormulaSites]. Unreadable configs are
 * left alone.
 */
fun planSavedViewFormulaRewrites(
    savedViews: Collection<SavedView>,
    before: TypeRegistry,
    renames: List<SchemaRename>,
    syntax: Syntax = HIKI_SYNTAX,
): SiteRewritePlan = planSiteRewrites(savedViewFormulaSites(savedViews, syntax), before, renames, syntax)
