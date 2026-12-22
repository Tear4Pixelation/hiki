package io.hiki.core.databases

import io.hiki.core.lang.FormulaPlace
import io.hiki.core.lang.LangContext
import io.hiki.core.lang.LangSchema
import io.hiki.core.lang.LangType
import io.hiki.core.lang.hikiLanguage
import io.hiki.core.lang.queryShape
import io.hiki.core.lang.rewriteOldGroupSorts
import io.hiki.core.model.PropertyId
import io.hiki.core.model.SavedView
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.properties.TypeRegistry

/**
 * How a board view lays out its cards (ui-databases.md "Board: columns and swimlanes"): the select whose choices are
 * its [columns] (null: not chosen, or not a live select: "Choose a property for the columns"), whether the query's
 * group makes [lanes], its [options], and whether it is a [legacy] board from before OPS 18 (`board == null`: its
 * query's group is its columns, no lanes).
 */
data class EffectiveBoard(
    val columns: FieldRef.Property?,
    val columnsProperty: PropertyId?,
    val lanes: Boolean,
    val options: BoardOptions,
    val legacy: Boolean,
)

/**
 * The effective board of [view] (a [ViewKind.Board]) whose query groups by a key of [groupKeyType] (null: no group).
 * `board != null`: columns from `board.columns`, lanes from the group, except **the board rule**: a group that is the
 * columns' own select makes no lanes. `board == null` (legacy): columns from a select group, no lanes.
 */
fun effectiveBoard(view: ViewConfig, groupKeyType: LangType?, registry: TypeRegistry): EffectiveBoard {
    val options = view.board
    if (options == null) {
        val select = groupKeyType as? LangType.Select
        val field = select?.let { selectField(it.propertyId, registry) }
        return EffectiveBoard(field, field?.let { select.propertyId }, lanes = false, options = BoardOptions(), legacy = true)
    }
    val field = options.columns?.let(::parseFieldKey) as? FieldRef.Property
    val propertyId = field?.path?.lastOrNull()?.takeIf { id ->
        val property = registry.property(id)
        property != null && !property.deleted && property.valueType is ValueType.Select && registry.property(id)?.typeId == field.typeId
    }
    val groupIsColumns = propertyId != null && (groupKeyType as? LangType.Select)?.propertyId == propertyId
    return EffectiveBoard(field?.takeIf { propertyId != null }, propertyId, lanes = groupKeyType != null && !groupIsColumns, options = options, legacy = false)
}

/** The field of select [propertyId] read on its own type (`it.status`, `it.review.status` through groups); null if unknown. */
fun selectField(propertyId: PropertyId, registry: TypeRegistry): FieldRef.Property? {
    val property = registry.property(propertyId) ?: return null
    if (property.valueType !is ValueType.Select) return null
    return FieldRef.Property(property.typeId, registry.propertyChain(propertyId).map { it.id })
}

/**
 * A legacy board ([ViewKind.Board], `board == null`) in the OPS 18 model, or null if [view] isn't one or can't be
 * converted exactly (ui-databases.md "Migration (production)"): no group → `board = {}`; a group by a select →
 * `board = {columns = it}` and the query without exactly its `.group(…)` call (kept only if the cut query checks with
 * the same sources and no group). A query with an error, or a group by something else, is left alone: the lenient
 * reading ([effectiveBoard]) keeps showing it as before, and the editor converts it on its next edit
 * ([normalizeBoard]). [thisTypes]: the host page's types (null: unknown, for a saved view shown nowhere).
 */
fun adoptLegacyBoard(
    view: ViewConfig,
    registry: TypeRegistry,
    thisTypes: Set<TypeId>?,
    schema: LangSchema = LangSchema(registry),
    /**
     * The query is from before OPS 20 (a legacy board's always is): a row sort written after its `.group(…)` is read as
     * one (OPS 20's [rewriteOldGroupSorts]) before the group is cut.
     */
    oldSorts: Boolean = false,
): ViewConfig? {
    if (view.kind != ViewKind.Board || view.board != null) return null
    if (view.query.text.isBlank()) return view.copy(board = BoardOptions())
    val text = (if (oldSorts) rewriteOldGroupSorts(view.query.text) else null) ?: view.query.text
    val language = hikiLanguage()
    val context = LangContext(schema, thisTypes ?: emptySet(), place = FormulaPlace.Query)
    val analysis = language.analyze(text, context)
    val program = analysis.program?.takeIf { analysis.error == null } ?: return null
    val shape = program.queryShape()
    val groupType = shape.groupKeyType ?: return view.copy(board = BoardOptions(), query = view.query.copy(text = text))
    val select = groupType as? LangType.Select ?: return null
    val field = selectField(select.propertyId, registry) ?: return null
    val cut = shape.groupCut ?: return null
    val cutText = text.substring(0, cut.start) + text.substring(cut.end)
    val check = language.analyze(cutText, context)
    val cutProgram = check.program?.takeIf { check.error == null } ?: return null
    val cutShape = cutProgram.queryShape()
    if (cutShape.groupKeyType != null || cutShape.sourceTypes != shape.sourceTypes) return null
    return view.copy(board = BoardOptions(columns = field.fieldKey), query = view.query.copy(text = cutText))
}

/** [view] as the editor opens it: a legacy board converted ([adoptLegacyBoard]), anything else as it is. */
fun normalizeBoard(view: ViewConfig, registry: TypeRegistry, thisTypes: Set<TypeId>?): ViewConfig {
    if (view.kind != ViewKind.Board || view.board != null) return view
    // A board the conversion leaves alone (a query error, a group by something else) still gets options: its group
    // then means swimlanes and the Columns chip asks for a select.
    return adoptLegacyBoard(view, registry, thisTypes, oldSorts = true) ?: view.copy(board = BoardOptions())
}

/**
 * [view] shown as [kind] (ui-databases.md "Changing the kind"): the query, columns and name are kept (a default name
 * like "Table 2" follows the kind: "Board 2"). Table → Board: a table grouped by a select becomes a board with that
 * select as its columns and no swimlanes; otherwise the board's own options come back if it was a board before, or
 * the columns are the first select of [sources]. Board → Table: the swimlanes (the query's group) are the table's
 * grouping; the board's options stay, so switching back restores them. [taken]: the other views' names.
 */
fun withKind(
    view: ViewConfig,
    kind: ViewKind,
    registry: TypeRegistry,
    sources: List<TypeId>,
    thisTypes: Set<TypeId>?,
    taken: Collection<String> = emptyList(),
): ViewConfig {
    if (view.kind == kind) return view
    val name = renamedForKind(view.name, view.kind, kind, taken)
    if (kind == ViewKind.Table) return view.copy(kind = kind, name = name)
    val asBoard = view.copy(kind = ViewKind.Board, name = name)
    // A table grouped by a select: that select becomes the columns (the conversion's own rule).
    adoptLegacyBoard(asBoard.copy(board = null), registry, thisTypes)?.takeIf { it.board?.columns != null }?.let { converted ->
        return converted.copy(board = (view.board ?: BoardOptions()).copy(columns = converted.board?.columns))
    }
    view.board?.let { return asBoard }
    val firstSelect = sources.firstNotNullOfOrNull { typeId ->
        registry.liveDefinitions(typeId).firstOrNull { it.valueType is ValueType.Select && !it.isComputed }
    }
    return asBoard.copy(board = BoardOptions(columns = firstSelect?.let { selectField(it.id, registry)?.fieldKey }))
}

/** "Table" → "Board", "Table 2" → "Board 2" (numbered on when taken); any other name stays. */
private fun renamedForKind(name: String, from: ViewKind, to: ViewKind, taken: Collection<String>): String {
    val fromBase = if (from == ViewKind.Board) "Board" else "Table"
    val isDefault = name == fromBase || (name.startsWith("$fromBase ") && name.removePrefix("$fromBase ").toIntOrNull() != null)
    return if (isDefault) defaultViewName(to, taken - name) else name
}

/**
 * The server's conversion of every legacy board (ui-databases.md "Migration (production)", decided 2026-11-24: all at
 * once): for each local view of [blocks] (tombstoned ones too) and each saved view (deleted ones too) that
 * [adoptLegacyBoard] converts, a `database.set` / `savedView.set` of `View(Board)` and, when the group was cut,
 * `View(Query)`. Pure; the caller applies the changes right away in the same transaction (the server's writer), so
 * nothing can come between this plan and its write. A saved view is checked with the types of the pages showing it.
 */
fun planBoardAdoptions(blocks: List<DatabaseBlockSource>, savedViews: List<SavedView>, registry: TypeRegistry): List<Change> {
    val schema = LangSchema(registry)
    val changes = ArrayList<Change>()
    val savedHosts = HashMap<SavedViewId, MutableSet<TypeId>>()
    for (block in blocks) {
        val config = parseDatabaseBlock(block.text) ?: continue
        for ((slotId, slot) in config.views.entries.sortedBy { it.key.value }) {
            when (slot) {
                is ViewSlot.Saved -> savedHosts.getOrPut(slot.savedViewId) { LinkedHashSet() } += block.hostTypes
                is ViewSlot.Local -> {
                    val adopted = adoptLegacyBoard(slot.view, registry, block.hostTypes, schema, oldSorts = true) ?: continue
                    changes += Change.DatabaseSet(block.blockId, DatabaseField.View(slotId, ViewField.Board), adopted.board?.let { fieldValue(BoardOptions.serializer(), it) })
                    if (adopted.query != slot.view.query) {
                        changes += Change.DatabaseSet(block.blockId, DatabaseField.View(slotId, ViewField.Query), fieldValue(StoredCode.serializer(), adopted.query))
                    }
                }
            }
        }
    }
    for (savedView in savedViews.sortedBy { it.id.value }) {
        val view = savedView.view ?: continue
        val adopted = adoptLegacyBoard(view, registry, savedHosts[savedView.id], schema, oldSorts = true) ?: continue
        changes += Change.SavedViewSet(savedView.id, ViewField.Board, adopted.board?.let { fieldValue(BoardOptions.serializer(), it) })
        if (adopted.query != view.query) changes += Change.SavedViewSet(savedView.id, ViewField.Query, fieldValue(StoredCode.serializer(), adopted.query))
    }
    return changes
}

/**
 * "Copy query from" (ui-databases.md, decided V3/V8: a one-time copy of the **query only**): [view] with [from]'s query
 * (sources, conditions, sort, group; or its text). Columns, footer, options, kind settings and name stay; source types
 * the copy adds bring their preview properties as columns, removed ones take their columns away. On a board, a copied
 * group by the board's own columns select is dropped (no swimlanes by the columns' own property).
 */
fun withCopiedQuery(view: ViewConfig, from: ViewConfig, registry: TypeRegistry, thisTypes: Set<TypeId>?): ViewConfig {
    val schema = LangSchema(registry)
    val language = hikiLanguage()
    val context = LangContext(schema, thisTypes ?: emptySet(), place = FormulaPlace.Query)
    fun sourcesOf(text: String): List<TypeId> =
        if (text.isBlank()) emptyList() else language.analyze(text, context).program?.queryShape()?.sourceTypes.orEmpty()
    var query = from.query
    if (view.kind == ViewKind.Board) {
        val columns = (view.board?.columns?.let(::parseFieldKey) as? FieldRef.Property)?.path?.lastOrNull()
        val analysis = language.analyze(query.text, context)
        val shape = analysis.program?.takeIf { analysis.error == null }?.queryShape()
        val cut = shape?.groupCut
        if (columns != null && cut != null && (shape.groupKeyType as? LangType.Select)?.propertyId == columns) {
            query = query.copy(text = query.text.substring(0, cut.start) + query.text.substring(cut.end))
        }
    }
    val before = sourcesOf(view.query.text)
    val after = sourcesOf(query.text)
    val removed = before.toSet() - after.toSet()
    val added = after.filter { it !in before }
    val kept = view.columns.filterKeys { key -> (parseFieldKey(key) as? FieldRef.Property)?.typeId !in removed }
    val fresh = defaultColumns(added, registry).filterKeys { it !in kept }
    val last = kept.values.maxOfOrNull { it.position }
    val positions = if (fresh.isEmpty()) emptyList() else io.hiki.core.ordering.FractionalIndex.nBetween(last, null, fresh.size)
    val appended = fresh.entries.sortedBy { it.value.position }.mapIndexed { index, (key, column) -> key to column.copy(position = positions[index]) }
    return view.copy(query = query, columns = kept + appended)
}

/** Whether [text] (a block's) holds a legacy board, cheaply: the follow-up only plans when one of its rows does. */
fun holdsLegacyBoard(text: String): Boolean {
    if (!isDatabaseBlockText(text)) return false
    val config = parseDatabaseBlock(text) ?: return false
    return config.views.values.any { it is ViewSlot.Local && it.view.kind == ViewKind.Board && it.view.board == null }
}

/** Whether a saved view's [config] is a legacy board. */
fun isLegacyBoardConfig(config: String): Boolean = parseSavedViewConfig(config)?.let { it.kind == ViewKind.Board && it.board == null } == true
