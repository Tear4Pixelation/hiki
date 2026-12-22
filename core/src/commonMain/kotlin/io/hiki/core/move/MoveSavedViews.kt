package io.hiki.core.move

import io.hiki.core.accounts.TypeChoices
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.isDatabaseBlockText
import io.hiki.core.databases.liveSlots
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.databases.planCreateSavedView
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.lang.FormulaPlace
import io.hiki.core.lang.LangContext
import io.hiki.core.lang.LangSchema
import io.hiki.core.lang.SchemaRename
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.SavedView
import io.hiki.core.model.TypeId
import io.hiki.core.operations.Change
import io.hiki.core.properties.TemplateBundle
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.properties.isSelfContained
import io.hiki.core.properties.queryRowTypes
import io.hiki.core.properties.remappedView
import io.hiki.core.properties.savedViewsOfType

/*
 * Saved views in a move or copy across workspaces (docs/move-across-workspaces.md §3.2, the user's decision of
 * 2026-11-25): the saved views the moved database blocks show as tabs, plus the self-contained saved views of the types
 * that come along, are **copied** into the target with their own ids (the source keeps its rows; an id the target
 * already has is reused). Without the copy (switch off, or no `EditSavedViews` there) each tab becomes a local view of
 * its block with the same config at the same position, and a type's view stays behind.
 *
 * Every view that lands in the target (copied, made local, or a local view the moved blocks already had) is carried
 * through [MoveViewMapping]: each FieldRef names the target's ids or is dropped, because the target's writer refuses an
 * operation naming a type or property it doesn't have (notFound), whole.
 */

/**
 * How a view's fields map into the target: per source type, the type and properties they become there, and select
 * choices (a board's column order).
 *
 * - "Bring a copy": the same ids (the move inserts the definitions with their own ids, or reuses the copy already there).
 * - "Use theirs": the target type; properties through the resolution's `propertyMap`, else by name and kind (top level
 *   and subproperties under mapped parents); choices through `choiceMap`, else by label.
 * - "Keep as page properties": nothing (the fields are dropped), unless the target has the same type id anyway.
 * - A type outside the move (a view reads it, no moved page uses it): the same id if the target has it, else the
 *   target's type of the same name (the query re-resolves by name there), else nothing.
 *
 * Renamed brought copies ("Book 2") are renamed in the queries and footer formulas ([renames]), so a copied view reads
 * the copy its fields name.
 */
class MoveViewMapping(
    private val types: Map<TypeId, TypeId>,
    private val properties: Map<PropertyId, PropertyId>,
    private val choices: Map<ChoiceId, ChoiceId>,
    val renames: List<SchemaRename>,
    private val sourceSchema: LangSchema?,
) {
    /** [field] in the target, or null when its type or any property of its path or holder isn't there. */
    fun field(field: FieldRef.Property): FieldRef.Property? {
        val typeId = types[field.typeId] ?: return null
        val path = field.path.map { properties[it] ?: return null }
        val holder = field.holder?.map { properties[it] ?: return null }
        return FieldRef.Property(typeId, path, holder)
    }

    fun choice(choiceId: ChoiceId): ChoiceId? = choices[choiceId]

    /** [view] carried into the target ([remappedView]). */
    fun view(view: ViewConfig): ViewConfig = remappedView(view, ::field, ::choice, sourceSchema, renames)

    companion object {
        /**
         * The mapping for a move from [source] (the source's live schema) to [target] (the target's live schema before
         * the move) under [resolutions] (by source type id); [brought] the closure's bundle (the definitions a "Bring a
         * copy" inserts), [createdTypeNames] the names the brought copies get.
         */
        fun of(
            source: TypeRegistry,
            target: TypeRegistry,
            resolutions: Map<TypeId, TypeResolution>,
            brought: TemplateBundle?,
            createdTypeNames: Map<TypeId, String>,
        ): MoveViewMapping {
            val types = HashMap<TypeId, TypeId>()
            val properties = HashMap<PropertyId, PropertyId>()
            val choices = HashMap<ChoiceId, ChoiceId>()
            val renames = ArrayList<SchemaRename>()
            val broughtProperties = brought?.types.orEmpty().flatMap { it.properties }.map { it.id }.toSet()
            fun identity(typeId: TypeId, exists: (PropertyId) -> Boolean) {
                types[typeId] = typeId
                for (property in source.liveDefinitions(typeId)) {
                    if (!exists(property.id)) continue
                    properties[property.id] = property.id
                    selectChoices(property.valueType).forEach { choices[it.id] = it.id }
                }
            }
            fun byName(typeId: TypeId, targetTypeId: TypeId, resolution: TypeResolution?) {
                types[typeId] = targetTypeId
                val theirs = target.liveDefinitions(targetTypeId)
                for (property in source.liveDefinitions(typeId)) {
                    val sourceParent = property.parentId
                    val parent = if (sourceParent == null) null else properties[sourceParent] ?: continue
                    val mapped = resolution?.propertyMap?.get(property.id)?.let { id -> theirs.firstOrNull { it.id == id } }
                        ?: theirs.firstOrNull { other -> matches(property, other, parent) }
                        ?: continue
                    properties[property.id] = mapped.id
                    val their = selectChoices(mapped.valueType)
                    for (choice in selectChoices(property.valueType)) {
                        val counterpart = resolution?.choiceMap?.get(choice.id) ?: their.firstOrNull { it.label.equals(choice.label, ignoreCase = true) }?.id
                        if (counterpart != null) choices[choice.id] = counterpart
                    }
                }
            }
            fun targetLive(propertyId: PropertyId): Boolean = target.property(propertyId)?.deleted == false
            for (type in source.allTypes.filter { !it.deleted }) {
                val resolution = resolutions[type.id]
                when {
                    resolution?.choice == TypeChoices.BRING_COPY -> {
                        identity(type.id) { targetLive(it) || (!resolution.reused && it in broughtProperties) }
                        val name = createdTypeNames[type.id]
                        if (name != null && name != type.name) renames += SchemaRename.TypeRenamed(type.id, name)
                    }
                    resolution?.choice == TypeChoices.USE_THEIRS && resolution.targetTypeId != null -> byName(type.id, resolution.targetTypeId, resolution)
                    target.isActive(type.id) -> identity(type.id, ::targetLive)
                    resolution == null -> {
                        val theirs = target.allTypes.firstOrNull { !it.deleted && it.name.equals(type.name, ignoreCase = true) }
                        if (theirs != null) byName(type.id, theirs.id, null)
                    }
                }
            }
            val schema = LangSchema(source)
            return MoveViewMapping(types, properties, choices, renames, schema)
        }

        private fun matches(mine: PropertyDefinition, other: PropertyDefinition, parent: PropertyId?): Boolean =
            other.name.equals(mine.name, ignoreCase = true) && other.parentId == parent && kindOf(other.valueType) == kindOf(mine.valueType)
    }
}

/**
 * One saved view of the move's review ([io.hiki.core.accounts.SavedViewPlan]): [tabPageIds] the moved pages (source
 * ids, in page order) whose live database blocks show it as a tab, empty for a type's view; [typeId] the type of a
 * type's view, or the single row type of a tab view's query (null when it reads several or none).
 */
data class MoveSavedViewCandidate(val id: SavedViewId, val view: ViewConfig, val tabPageIds: List<PageId>, val typeId: TypeId?) {
    val isTab: Boolean get() = tabPageIds.isNotEmpty()
}

/**
 * The saved views a move considers: first the tab views of [blocks] (the moved blocks, in page order; live slots of live
 * blocks), then for each of [typeIds] (the type closure, in order) its saved views ([savedViewsOfType]) that are
 * self-contained in [closure] ([isSelfContained]) and not tabs already. Only live, readable rows [visible] to the mover
 * count: a hidden or deleted view never appears (its slot is left as it is, see [planMoveSavedViews]).
 */
fun moveSavedViewCandidates(
    blocks: List<Block>,
    savedViews: Map<SavedViewId, SavedView>,
    visible: (SavedViewId) -> Boolean,
    source: TypeRegistry,
    closure: TemplateBundle?,
    typeIds: List<TypeId>,
): List<MoveSavedViewCandidate> {
    fun usable(id: SavedViewId): ViewConfig? = savedViews[id]?.takeIf { !it.deleted && visible(id) }?.view
    val queryContext = LangContext(LangSchema(source), emptySet<TypeId>(), place = FormulaPlace.Query)
    val tabs = LinkedHashMap<SavedViewId, MutableList<PageId>>()
    for (block in blocks) {
        if (block.deleted || !isDatabaseBlockText(block.text)) continue
        val config = parseDatabaseBlock(block.text) ?: continue
        for ((_, slot) in liveSlots(config)) {
            val id = (slot as? ViewSlot.Saved)?.savedViewId ?: continue
            if (usable(id) == null) continue
            val pages = tabs.getOrPut(id) { ArrayList() }
            if (block.pageId !in pages) pages += block.pageId
        }
    }
    val candidates = ArrayList<MoveSavedViewCandidate>()
    for ((id, pages) in tabs) {
        val view = usable(id) ?: continue
        val rowType = queryRowTypes(view.query.text, queryContext)?.singleOrNull()
        candidates += MoveSavedViewCandidate(id, view, pages, rowType)
    }
    if (closure != null && typeIds.isNotEmpty()) {
        val closureSchema = LangSchema(TypeRegistry(closure.types.map { it.type }, closure.types.flatMap { it.properties }))
        val rows = savedViews.values.filter { !it.deleted && visible(it.id) }
        val listed = candidates.map { it.id }.toMutableSet()
        for (typeId in typeIds) {
            for ((row, view) in savedViewsOfType(source, rows, typeId)) {
                if (row.id in listed || !isSelfContained(view, closureSchema)) continue
                listed += row.id
                candidates += MoveSavedViewCandidate(row.id, view, emptyList(), typeId)
            }
        }
    }
    return candidates
}

/** A saved view id in the target, as the mover sees it there. */
enum class TargetSavedView {
    /** No row with that id. */
    Absent,

    /** A live row the mover can see: reused (an earlier move copied it). */
    Live,

    /** A deleted row, or one the mover can't see: never written over; its tab becomes local. */
    Unusable,
}

/**
 * What [planMoveSavedViews] does: [blockTexts] the new text of each moved block it changed (by source block id),
 * [changes] the `savedView.create`s (before the blocks), [copied] views created, [reused] tab or type views the target
 * already had, [madeLocal] tab views that became local views of their blocks, [droppedSlots] slots of hidden views the
 * mover couldn't keep (the target wouldn't let them name it).
 */
data class MoveSavedViewsPlan(
    val blockTexts: Map<BlockId, String>,
    val changes: List<Change>,
    val copied: Int,
    val reused: Int,
    val madeLocal: Int,
    val droppedSlots: Int,
)

/**
 * The saved-view part of a move (see the file comment). [copy]: "Bring copies of saved views", already false without
 * the right to add saved views in the target. A tab view is copied (or reused when [target] has it [TargetSavedView.Live]),
 * else made local in every moved block (also its deleted slots, so no tombstone names a view the target lacks). A
 * type's view is copied only when [copy] and [typeComes] its type (its choice isn't "Keep as page properties") and the
 * target lacks it. A slot of a view that isn't a candidate (hidden or deleted in the source) is left as it is when
 * [targetMayShow] it, else removed. Local views of the moved blocks are carried through [mapping] too.
 */
fun planMoveSavedViews(
    blocks: List<Block>,
    candidates: List<MoveSavedViewCandidate>,
    mapping: MoveViewMapping,
    copy: Boolean,
    typeComes: (TypeId) -> Boolean,
    target: (SavedViewId) -> TargetSavedView,
    targetMayShow: (SavedViewId) -> Boolean,
): MoveSavedViewsPlan {
    val changes = ArrayList<Change>()
    val local = HashMap<SavedViewId, ViewConfig>()
    var reused = 0
    for (candidate in candidates) {
        val state = target(candidate.id)
        val comes = copy && (candidate.isTab || (candidate.typeId != null && typeComes(candidate.typeId)))
        when {
            comes && state == TargetSavedView.Live -> reused++
            comes && state == TargetSavedView.Absent -> changes += planCreateSavedView(candidate.id, mapping.view(candidate.view))
            candidate.isTab -> local[candidate.id] = mapping.view(candidate.view)
        }
    }
    val kept = candidates.map { it.id }.toSet() - local.keys
    val texts = LinkedHashMap<BlockId, String>()
    val madeLocal = HashSet<SavedViewId>()
    var dropped = 0
    for (block in blocks) {
        if (block.deleted || !isDatabaseBlockText(block.text)) continue
        val config = parseDatabaseBlock(block.text) ?: continue
        val slots = LinkedHashMap<ViewSlotId, ViewSlot>()
        for ((slotId, slot) in config.views) {
            slots[slotId] = when (slot) {
                is ViewSlot.Local -> slot.copy(view = mapping.view(slot.view))
                is ViewSlot.Saved -> {
                    val view = local[slot.savedViewId]
                    when {
                        view != null -> {
                            if (!slot.deleted) madeLocal += slot.savedViewId
                            ViewSlot.Local(slot.position, slot.deleted, view)
                        }
                        slot.savedViewId in kept || targetMayShow(slot.savedViewId) -> slot
                        else -> {
                            dropped++
                            continue
                        }
                    }
                }
            }
        }
        val carried = DatabaseConfig(config.version, config.height, slots)
        if (carried != config) texts[block.id] = renderDatabaseBlock(carried)
    }
    return MoveSavedViewsPlan(texts, changes, changes.size, reused, madeLocal.size, dropped)
}
