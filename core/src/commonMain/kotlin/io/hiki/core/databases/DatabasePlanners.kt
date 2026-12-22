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
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.TypeRegistry
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonPrimitive

/** The name of a new view of [kind]: "Table", "Board" (then "Table 2", … if taken). */
fun defaultViewName(kind: ViewKind, taken: Collection<String> = emptyList()): String {
    val base = if (kind == ViewKind.Board) "Board" else "Table"
    if (base !in taken) return base
    var number = 2
    while ("$base $number" in taken) number++
    return "$base $number"
}

/**
 * A new view over [sources]: their query (`pages(…)`, empty without sources: G1, the settings dialog opens on Source)
 * and their preview columns.
 */
fun newView(sources: List<TypeId>, registry: TypeRegistry, kind: ViewKind = ViewKind.Table, name: String = defaultViewName(kind)): ViewConfig {
    val query = if (sources.isEmpty()) StoredCode.EMPTY else StoredCode(BuilderQuery(sources).toCode(registry) ?: "")
    return ViewConfig(name = name, kind = kind, query = query, columns = defaultColumns(sources, registry))
}

/**
 * `/database` (G1, decided): a `block.create` whose text is a config with one table view over [sources] (often none
 * yet). Undo deletes the block like any other.
 */
fun newDatabaseBlock(
    blockId: BlockId,
    pageId: PageId,
    position: FractionalIndex,
    sources: List<TypeId>,
    registry: TypeRegistry,
    slotId: ViewSlotId = ViewSlotId.generate(),
): Change.BlockCreate {
    val slot = ViewSlot.Local(FractionalIndex.between(null, null), view = newView(sources, registry))
    return Change.BlockCreate(blockId, pageId, position, renderDatabaseBlock(DatabaseConfig(views = mapOf(slotId to slot))))
}

/**
 * `/database` through the view editor (ui-databases.md "Creating a database block", decided V9): nothing is written
 * until Create; then one `block.create` whose config holds [firstSlot] (the editor's finished draft as a local view, or
 * a linked saved view) and [height]. One operation, one undo step.
 */
fun newDatabaseBlock(
    blockId: BlockId,
    pageId: PageId,
    position: FractionalIndex,
    firstSlot: ViewSlot,
    slotId: ViewSlotId = ViewSlotId.generate(),
    height: BlockHeight = BlockHeight.Fit,
): Change.BlockCreate {
    val slot = when (firstSlot) {
        is ViewSlot.Local -> firstSlot.copy(position = FractionalIndex.between(null, null), deleted = false)
        is ViewSlot.Saved -> firstSlot.copy(position = FractionalIndex.between(null, null), deleted = false)
    }
    return Change.BlockCreate(blockId, pageId, position, renderDatabaseBlock(DatabaseConfig(height = height, views = mapOf(slotId to slot))))
}

/**
 * Adds the view editor's finished draft (ui-databases.md "Adding a view", decided V4: `+` opens a menu, then the
 * editor; nothing is created until Add view): [view] as a new local slot after the last one, one operation. A linked
 * saved view is [planInsertSavedViewSlot].
 */
fun planAddView(blockId: BlockId, config: DatabaseConfig, view: ViewConfig, newSlotId: ViewSlotId): List<Change> =
    listOf(slotChange(blockId, newSlotId, ViewSlot.Local(positionAfterLast(config), view = view)))

/** "Insert view" of a linked saved view from the editor: a saved slot after the last one. */
fun planInsertSavedViewSlot(blockId: BlockId, config: DatabaseConfig, savedViewId: SavedViewId, newSlotId: ViewSlotId): List<Change> =
    listOf(slotChange(blockId, newSlotId, ViewSlot.Saved(positionAfterLast(config), savedViewId = savedViewId)))

/**
 * A new view for the editor's "New view" (decided V5: the active view's **source types only**, no conditions, sort or
 * group): Title plus the sources' preview properties, named after [kind] ("Board 2" when taken). A board gets its
 * options ([withKind]: the first select of the sources as columns).
 */
fun newViewDraft(sources: List<TypeId>, kind: ViewKind, registry: TypeRegistry, taken: Collection<String>, thisTypes: Set<TypeId>?): ViewConfig {
    val table = newView(sources, registry, ViewKind.Table, defaultViewName(ViewKind.Table, taken))
    return if (kind == ViewKind.Table) table else withKind(table, kind, registry, sources, thisTypes, taken)
}

fun planSetHeight(blockId: BlockId, height: BlockHeight): Change.DatabaseSet =
    Change.DatabaseSet(blockId, DatabaseField.Height, fieldValue(BlockHeight.serializer(), height))

/**
 * Adds a view after the last one (the mockup's "+"): a copy of [basedOn]'s view (its query, columns, footer) as [kind],
 * or a new view with the same sources; named "Table"/"Board" (numbered when taken).
 */
fun planAddView(
    blockId: BlockId,
    config: DatabaseConfig,
    kind: ViewKind,
    basedOn: ViewSlotId?,
    registry: TypeRegistry,
    newSlotId: ViewSlotId,
): List<Change> {
    val names = liveSlots(config).mapNotNull { (it.second as? ViewSlot.Local)?.view?.name }
    val template = basedOn?.let { (config.views[it] as? ViewSlot.Local)?.view }
    val view = template?.copy(kind = kind, name = defaultViewName(kind, names)) ?: newView(emptyList(), registry, kind, defaultViewName(kind, names))
    return listOf(slotChange(blockId, newSlotId, ViewSlot.Local(positionAfterLast(config), view = view)))
}

/** "Duplicate": the view under a new slot after the last one, named "… (copy)". A saved view is copied as a local one. */
fun planDuplicateView(blockId: BlockId, config: DatabaseConfig, slotId: ViewSlotId, newSlotId: ViewSlotId, savedView: ViewConfig? = null): List<Change> {
    val view = (config.views[slotId] as? ViewSlot.Local)?.view ?: savedView ?: return emptyList()
    val name = (view.name + " (copy)").take(DatabaseLimits.MAX_NAME_LENGTH)
    return listOf(slotChange(blockId, newSlotId, ViewSlot.Local(positionAfterLast(config), view = view.copy(name = name))))
}

/** Removes a view (a tombstone, revived by undo). */
fun planRemoveSlot(blockId: BlockId, slotId: ViewSlotId): Change.DatabaseSet =
    Change.DatabaseSet(blockId, DatabaseField.SlotDeleted(slotId), JsonPrimitive(true))

fun planMoveSlot(blockId: BlockId, slotId: ViewSlotId, position: FractionalIndex): Change.DatabaseSet =
    Change.DatabaseSet(blockId, DatabaseField.SlotPosition(slotId), fieldValue(FractionalIndex.serializer(), position))

private fun slotChange(blockId: BlockId, slotId: ViewSlotId, slot: ViewSlot): Change.DatabaseSet =
    Change.DatabaseSet(blockId, DatabaseField.Slot(slotId), fieldValue(ViewSlot.serializer(), slot))

private fun positionAfterLast(config: DatabaseConfig): FractionalIndex =
    FractionalIndex.between(config.views.values.maxOfOrNull { it.position }, null)

/**
 * The `database.set`s that turn [opened] into [edited] for a local view (D10: the settings dialog's Done, a column
 * drag, a footer cell): only the fields that differ, so another device's changes to other fields survive.
 */
fun diffViewConfig(blockId: BlockId, slotId: ViewSlotId, opened: ViewConfig, edited: ViewConfig): List<Change.DatabaseSet> {
    val changes = ArrayList<Change.DatabaseSet>()
    fun set(field: ViewField, value: kotlinx.serialization.json.JsonElement?) {
        changes += Change.DatabaseSet(blockId, DatabaseField.View(slotId, field), value)
    }
    if (opened.name != edited.name) set(ViewField.Name, fieldValue(String.serializer(), edited.name))
    if (opened.kind != edited.kind) set(ViewField.Kind, fieldValue(ViewKind.serializer(), edited.kind))
    if (opened.query != edited.query) set(ViewField.Query, fieldValue(StoredCode.serializer(), edited.query))
    if (opened.rowMode != edited.rowMode) set(ViewField.RowMode, fieldValue(RowMode.serializer(), edited.rowMode))
    if (opened.showIncomplete != edited.showIncomplete) set(ViewField.ShowIncomplete, JsonPrimitive(edited.showIncomplete))
    if (opened.footer != edited.footer) set(ViewField.Footer, JsonPrimitive(edited.footer))
    if (opened.groupFooter != edited.groupFooter) set(ViewField.GroupFooter, JsonPrimitive(edited.groupFooter))
    if (opened.groupHeader != edited.groupHeader) set(ViewField.GroupHeader, fieldValue(GroupHeaderConfig.serializer(), edited.groupHeader))
    if (opened.boardColumnOrder != edited.boardColumnOrder) set(ViewField.BoardColumnOrder, fieldValue(boardColumnOrderSerializer, edited.boardColumnOrder.orEmpty()))
    if (opened.board != edited.board) set(ViewField.Board, edited.board?.let { fieldValue(BoardOptions.serializer(), it) })
    for (key in (opened.columns.keys + edited.columns.keys).sorted()) {
        val after = edited.columns[key]
        if (opened.columns[key] != after) set(ViewField.Column(key), after?.let { fieldValue(ColumnConfig.serializer(), it) })
    }
    for (key in (opened.footerCells.keys + edited.footerCells.keys).sorted()) {
        val after = edited.footerCells[key]
        if (opened.footerCells[key] != after) set(ViewField.FooterCell(key), after?.let { fieldValue(FooterCell.serializer(), it) })
    }
    return changes
}

/**
 * D10: the block height part of the settings dialog's Done (Options → Height): one `database.set` if it changed, so
 * Done submits `diffViewConfig(…) + diffBlockHeight(…)` as one operation (one undo step); Cancel submits nothing.
 */
fun diffBlockHeight(blockId: BlockId, opened: BlockHeight, edited: BlockHeight): List<Change.DatabaseSet> =
    if (opened == edited) emptyList() else listOf(planSetHeight(blockId, edited))

/** A database block to look at for a rename, with its host page's active types (the `this` of its queries). */
data class DatabaseBlockSource(val blockId: BlockId, val text: String, val hostTypes: Set<TypeId>)

/** A formula a rename could not rewrite fully (it has an error, or a new label can't be written there). */
data class SkippedRewrite(val blockId: BlockId, val slotId: ViewSlotId, val field: DatabaseField, val reason: String)

/** [changes]: the `formula.rewrite`s, then the blocks' `view.renameSharedField`s (G22). */
data class FormulaRewritePlan(val changes: List<Change>, val skipped: List<SkippedRewrite>)

/**
 * D12 (G20, G23): the `formula.rewrite`s that rewrite every query and footer formula of [blocks] for [renames], to go
 * into the same operation as the renames (one undo step). [before] is the registry **before** the renames. Tombstoned
 * views are rewritten too, so undoing their removal brings back working code. Each change is a compare-and-set from
 * the text planned from: a concurrent edit that the server orders first is kept, and the follow-up re-applies the
 * rename to it ([planRenameFollowUps]). G22: the renames of shareable properties also move the blocks' shared column,
 * footer, split and group header keys ([planSharedFieldRenames], `view.renameSharedField`), after the rewrites.
 */
fun planFormulaRewrites(
    blocks: List<DatabaseBlockSource>,
    before: TypeRegistry,
    renames: List<SchemaRename>,
    syntax: Syntax = HIKI_SYNTAX,
): FormulaRewritePlan {
    val plan = planSiteRewrites(blocks.flatMap { databaseFormulaSites(it, syntax) }, before, renames, syntax)
    val skipped = plan.skipped.mapNotNull { site ->
        when (val target = site.target) {
            is BlockFormulaTarget.ViewQuery -> {
                val reason = if (site.reason.startsWith("a new name")) "a new name can’t be written in the query" else "the query has an error"
                SkippedRewrite(target.blockId, target.slotId, DatabaseField.View(target.slotId, ViewField.Query), reason)
            }
            is BlockFormulaTarget.FooterFormula -> {
                val reason = if (site.reason.startsWith("a new name")) "a new name can’t be written in the footer formula" else "the footer formula has an error"
                SkippedRewrite(target.blockId, target.slotId, DatabaseField.View(target.slotId, ViewField.FooterCell(target.key)), reason)
            }
            else -> null
        }
    }
    return FormulaRewritePlan(plan.changes + planSharedFieldRenames(blocks, emptyList(), before, renames), skipped)
}

/** The predefined name of a footer's rows (D6.2). */
const val ROWS: String = "rows"
