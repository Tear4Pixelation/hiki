package io.hiki.app.databases

import io.hiki.app.data.storeChanges
import io.hiki.app.platform.localToday
import io.hiki.app.platform.millisUntilLocalMidnight
import io.hiki.app.properties.WorkspaceTag
import io.hiki.app.properties.collectWorkspaceTags
import io.hiki.app.properties.formatDate
import io.hiki.core.databases.FieldKind
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.NewPagePlan
import io.hiki.core.databases.PropertyCatalogue
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.SavedViewSummary
import io.hiki.core.databases.SavedViewUse
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.fieldKind
import io.hiki.core.databases.propertyCatalogue
import io.hiki.core.model.BlockId
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.EntityKind
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.SavedView
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.properties.PageValueTree
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.properties.tagsOf
import io.hiki.core.query.MatchExplanation
import io.hiki.core.query.ViewRequest
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.databases.DatabaseEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/*
 * The databases UI's backend seam (hiki/docs/databases.md §14, ui-databases.md "Backend required"): what the screens
 * read besides the block text. A block's configuration is its text (`parseDatabaseBlock`, D1) and every change to it
 * is a `database.set` planned by core (`diffViewConfig`, `planAddView`, …) and submitted through the page editor; the
 * language (D3), the builder's model (D2) and the catalogue (D8) are core calls.
 *
 * [StoreDatabaseBackend] implements it over the local store and the session's [DatabaseEngine] (D4 rows, groups and
 * kept rows; D6 footers; D7 "+ New"; D8 holders; D5 computed cells; D9 inline formulas; D11 saved views). Cell
 * edits and board drags plan with D7.3's `planCellEdit` / `planBoardMove` over `engine.pageRows`.
 */

/**
 * A field of a view's catalogue: D8's `CatalogueEntry` ([propertyCatalogue]) plus what the cells and editors need
 * (its definition, choices, preview flag).
 */
data class CatalogueField(
    val ref: FieldRef,
    /** The column name (`grade`, `ka.num`, `review.due`), "Title" / "Tags" for the built-ins. */
    val name: String,
    val kind: FieldKind,
    /** The source type it belongs to; null for Title and Tags ("Page"). */
    val typeId: TypeId? = null,
    val typeName: String? = null,
    /** The same name on another source type, not shared: shown with a type label (`due [Book]`). */
    val ambiguous: Boolean = false,
    val computed: Boolean = false,
    /** The property it reads (the last of its path; a shared field's on its first source type). */
    val definition: PropertyDefinition? = null,
    val preview: Boolean = false,
    val choices: List<SelectChoice> = emptyList(),
    /** A subproperty or a field of an embedded type (`ka.num`, `review.due`). */
    val nested: Boolean = false,
    /** The holding property of a per-holder entry (`only “review”`): a column only, never a condition (D2.7). */
    val holderName: String? = null,
) {
    val mayBeEmpty: Boolean get() = definition?.allowsEmpty ?: true

    /** A `Tag` property (G30): `FieldKind.Text` for the language, edited with the tag picker and shown as `#tag`. */
    val isTag: Boolean get() = !computed && definition?.valueType == ValueType.Tag
}

/** The properties a view can show, filter, sort and group by (D8). */
data class Catalogue(val fields: List<CatalogueField>, val types: List<TypeDefinition>) {
    private val byRef = fields.associateBy { it.ref }

    fun field(ref: FieldRef): CatalogueField? = byRef[ref]

    fun choiceLabel(ref: FieldRef, choiceId: ChoiceId): String? = field(ref)?.choices?.firstOrNull { it.id == choiceId }?.label

    /** The select properties of the source types (board columns, Split by). */
    val selects: List<CatalogueField> get() = fields.filter { it.kind == FieldKind.Select && !it.computed && it.holderName == null }

    companion object {
        val TitleField = CatalogueField(FieldRef.Title, "Title", FieldKind.Title)
        val TagsField = CatalogueField(FieldRef.Tags, "Tags", FieldKind.Tags)
        val Empty = Catalogue(listOf(TitleField, TagsField), emptyList())
    }
}

/** One value shown in a cell: [label] is the instance's name in "one row per page" with several values ("page" for the page's own). */
data class CellItem(
    val label: String?,
    val pageId: PageId,
    /** Where the value is stored (null: not editable here, e.g. a missing instance on the way to it). */
    val path: ValuePath?,
    val value: PropertyValue?,
    /** A list's elements as text. */
    val listTexts: List<String> = emptyList(),
    /** No value where one is needed (`CellState.Missing`): "Missing", the page is incomplete. */
    val missing: Boolean = false,
    /** The engine's cell value (D4.3): what `planCellEdit` edits (D7.3). Null in fixtures without an engine. */
    val cell: io.hiki.core.query.CellValue? = null,
)

/** A row of a view (D4 `RowResult`): a page, or an instance in "one row per instance" ([instancePath] non-null). */
data class DatabaseRow(
    val pageId: PageId,
    val title: String,
    val typeIds: List<TypeId>,
    val tags: List<String>,
    val complete: Boolean,
    /** The missing properties' names when incomplete ("Incomplete: missing author, …"). */
    val missing: List<String>,
    val cells: Map<FieldRef, List<CellItem>>,
    val instancePath: ValuePath? = null,
    val instanceName: String? = null,
    val instanceTypeId: TypeId? = null,
    /** In "one row per instance": the page's instance rows, nested in its segment. */
    val instances: List<DatabaseRow> = emptyList(),
    /** False for a page kept visible after an edit that no longer matches (D7.2, "Doesn't match this view"). */
    val matches: Boolean = true,
    /** Why it doesn't match (the chip's tooltip). */
    val mismatch: MatchExplanation? = null,
) {
    val key: String get() = if (instancePath == null) pageId.value else pageId.value + "/" + instancePath.storageKey
}

/**
 * The page holding a block, for "this page" in conditions (D2.3): its title, icon, active types (the `this` of its
 * queries) and properties with values.
 */
data class HostPage(val pageId: PageId, val title: String, val iconKey: String?, val typeIds: Set<TypeId>, val fields: List<Pair<CatalogueField, String?>>)

/**
 * Everything the databases UI asks of the backend (D1–D12) besides what the block text and the core planners give:
 * a block's configuration is its text (`parseDatabaseBlock`), and its changes are `database.set` operations the block
 * submits through the page editor (one undo step each, on the host page).
 */
interface DatabaseBackend {
    /** D1: the block's active view on this device (`local_block_state`), null if none was chosen. */
    suspend fun activeSlot(blockId: BlockId): ViewSlotId?

    /** D1: remembers the block's active view on this device (not synced, not undoable). */
    suspend fun setActiveSlot(blockId: BlockId, slotId: ViewSlotId)

    /**
     * D11: the stored saved views [ids] (deleted and unreadable ones included; an unknown id is left out), for
     * `resolveSlots`. Their changes are `savedView.*` operations the block submits through the page editor.
     */
    suspend fun savedViewRows(ids: Collection<SavedViewId>): Map<SavedViewId, SavedView>

    /** D11.3: every saved view with where it is used ("Used on N pages"), by name; deleted ones only with [includeDeleted]. */
    suspend fun savedViewSummaries(includeDeleted: Boolean = false): List<SavedViewSummary>

    /** D11.3: the live blocks on visible pages showing saved view [id]. */
    suspend fun savedViewUsage(id: SavedViewId): List<SavedViewUse>

    /**
     * Emits once when subscribed (the first load: it then misses no change, see [io.hiki.app.data.storeChanges]), then
     * when a saved view changed (a commit writing one, or a rebase): blocks showing it reload it.
     */
    val savedViewChanges: Flow<Unit>

    /** Every type (live ones), for the Source chips, "+ Type" and the language's schema. */
    suspend fun registry(): TypeRegistry

    /** Live pages per type (the language's completion shows "6 pages"). */
    suspend fun pageCounts(): Map<TypeId, Int>

    /** D8: the catalogue of [sources], with the per-holder entries the index knows. */
    suspend fun catalogue(sources: List<TypeId>): Catalogue

    /**
     * D4: the live result of [request] (the stored view, or the settings dialog's draft): a first result, then one
     * whenever something it reads changes. Evaluated and converted off the main thread.
     */
    fun observeRows(request: ViewRequest): Flow<DatabaseResult>

    /** D4/D6: one evaluation of [request] now (the Custom… footer popover's live preview). */
    suspend fun evaluate(request: ViewRequest): io.hiki.core.query.ViewResult

    /** D7: the stored value rows of [pageId] (versions included), the input of the property planners. */
    suspend fun pageRows(pageId: PageId): List<PropertyValueRow>

    /** Whether [pageId] has body content: a live block with text (a title alone is none). Unknown backends: no. */
    suspend fun pageHasBodyContent(pageId: PageId): Boolean = false

    /** D2.3: the host page, for "this page" values and the `this` of its queries. */
    suspend fun hostPage(pageId: PageId): HostPage

    /** The workspace's tags (conditions on tags). */
    suspend fun workspaceTags(): List<String>

    /** The workspace's tags with their page counts (the tag picker of a Tag cell, G30). */
    suspend fun workspaceTagCounts(): List<WorkspaceTag>

    /**
     * D7.1 "+ New" in [request]'s view (`engine.planNewInView`): a page implementing [typeId] under the host with the
     * values the query asks for and [presets] (a board column's value). Submit its changes as one operation, then keep
     * its page visible.
     */
    suspend fun planNewInView(request: ViewRequest, typeId: TypeId, presets: Map<FieldRef, PropertyValue> = emptyMap()): NewPagePlan

    /** D5: every computed formula of the schema (the formula popover's highlighting and errors); null: unknown. */
    suspend fun computedSchema(): io.hiki.core.query.ComputedSchema? = null

    /** D5: the formula popover's value and inputs of [propertyId] on [item] (`engine.traceComputed`); null: unknown. */
    suspend fun traceComputed(item: io.hiki.core.lang.ItemRef, propertyId: io.hiki.core.model.PropertyId): io.hiki.core.query.ComputedTrace? = null

    /** D9: the live value of an inline formula (a chip in page text): one flow per chip (databases.md D9.3). */
    fun observeInlineFormula(request: io.hiki.core.query.InlineFormulaRequest): Flow<io.hiki.core.query.InlineFormulaResult>

    /**
     * Publishing (docs/publish.md §2.1): queries over [pages] only, where every other page doesn't exist (a snapshot read
     * now, for one publish); null where there is no query engine (computed values then read "Not published").
     */
    suspend fun closedWorld(pages: Set<PageId>): io.hiki.core.query.ClosedWorldQueries? = null

    /**
     * Emits once when subscribed (the first load: it then misses no change, see [io.hiki.app.data.storeChanges]), then
     * when the schema, the host page or page counts may have changed (a commit touching them, or a rebase).
     */
    val invalidations: Flow<Unit>
}

/**
 * The session's query engine (D4.7): one per store, on a background dispatcher under [scope], with the device's local
 * date as `today()`, refreshed at each local midnight (the engine also checks every minute). It follows renames after
 * a rebase (D12.3). Close it with the session.
 */
fun startDatabaseEngine(store: SqliteHikiStore, scope: CoroutineScope): DatabaseEngine {
    val engineScope = CoroutineScope(scope.coroutineContext + Dispatchers.Default)
    val engine = DatabaseEngine(store, engineScope, today = { localToday().iso }, followRenames = true)
    engineScope.launch {
        while (isActive) {
            delay(millisUntilLocalMidnight() + MIDNIGHT_MARGIN_MILLIS)
            engine.refreshToday()
        }
    }
    return engine
}

/** A second after midnight: the date has surely changed. */
private const val MIDNIGHT_MARGIN_MILLIS = 1_000L

/** [DatabaseBackend] over the local store and [engine]. */
class StoreDatabaseBackend(private val store: SqliteHikiStore, private val engine: DatabaseEngine) : DatabaseBackend {
    override suspend fun activeSlot(blockId: BlockId): ViewSlotId? = store.activeSlot(blockId)

    override suspend fun setActiveSlot(blockId: BlockId, slotId: ViewSlotId) = store.setActiveSlot(blockId, slotId)

    // D11 (databases.md D11.6): the store's saved views; their writes are `savedView.*` changes in the page's operation.
    override suspend fun savedViewRows(ids: Collection<SavedViewId>): Map<SavedViewId, SavedView> =
        if (ids.isEmpty()) emptyMap() else store.loadSavedViews(ids)

    override suspend fun savedViewSummaries(includeDeleted: Boolean): List<SavedViewSummary> = store.loadSavedViews(includeDeleted)

    override suspend fun savedViewUsage(id: SavedViewId): List<SavedViewUse> = store.savedViewUsage(id)

    override val savedViewChanges: Flow<Unit> =
        storeChanges(store.writer.events) { event -> event.rowWrites.any { it.entityKind == EntityKind.SavedView } }

    override suspend fun registry(): TypeRegistry = store.loadTypeRegistry()

    override suspend fun pageCounts(): Map<TypeId, Int> {
        val pages = store.loadAllPages().filter { !it.deleted }.map { it.id }.toSet()
        return store.loadAllMemberships().filter { !it.deleted && it.pageId in pages }.groupingBy { it.typeId }.eachCount()
    }

    // D8 with D4's holders (`only “review”` entries).
    override suspend fun catalogue(sources: List<TypeId>): Catalogue {
        val registry = engine.registry()
        return buildCatalogue(registry, sources, engine.catalogue(sources))
    }

    override fun observeRows(request: ViewRequest): Flow<DatabaseResult> =
        engine.observeView(request)
            .map { result -> DatabaseResult.of(result, engine.registry(), storedNumbers(result)) }
            .flowOn(Dispatchers.Default)

    /**
     * The stored text of every number shown in [result] (the index keeps doubles, D4.7): a cell shows a number as it
     * was entered ("2.0"), like the page's properties (proposed, ui-databases.md note 30).
     */
    private suspend fun storedNumbers(result: io.hiki.core.query.ViewResult): Map<io.hiki.core.query.ValueRef, String> {
        val refs = HashSet<io.hiki.core.query.ValueRef>()
        fun collect(row: io.hiki.core.query.RowResult) {
            for (cell in row.cells.values) for (value in cell.values) {
                val ref = value.ref ?: continue
                if ((value.state as? io.hiki.core.query.CellState.Present)?.value is io.hiki.core.lang.LangValue.Number) refs += ref
            }
            row.instanceRows.forEach(::collect)
        }
        result.rows.forEach(::collect)
        for (group in result.groups) group.rows.forEach(::collect)
        if (refs.isEmpty()) return emptyMap()
        val texts = HashMap<io.hiki.core.query.ValueRef, String>()
        try {
            for ((pageId, pageRefs) in refs.groupBy { it.pageId }) {
                val stored = engine.pageRows(pageId).filter { !it.deleted }.associateBy { it.path }
                for (ref in pageRefs) (stored[ref.path]?.value as? PropertyValue.Number)?.let { texts[ref] = it.number }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failed: Exception) {
            // The store closed under us (the session ending): the index's numbers are shown as they are.
            return emptyMap()
        }
        return texts
    }

    override suspend fun evaluate(request: ViewRequest): io.hiki.core.query.ViewResult = engine.evaluate(request)

    override suspend fun pageHasBodyContent(pageId: PageId): Boolean =
        store.loadBlocks(pageId).any { block -> !block.deleted && block.text.isNotBlank() }

    override suspend fun pageRows(pageId: PageId): List<PropertyValueRow> = engine.pageRows(pageId)

    override suspend fun hostPage(pageId: PageId): HostPage {
        val page = store.stateView.page(pageId)
        val registry = store.loadTypeRegistry()
        val tree = PageValueTree(pageId, store.stateView.valuesOfPage(pageId))
        val memberships = store.stateView.membershipsOfPage(pageId).filter { !it.deleted && registry.isActive(it.typeId) }.map { it.typeId }
        val icon = memberships.firstNotNullOfOrNull { registry.type(it)?.icon }
        val fields = ArrayList<Pair<CatalogueField, String?>>()
        fields += Catalogue.TitleField to page?.title
        fields += Catalogue.TagsField to tagsOf(tree).joinToString(" ").ifEmpty { null }
        val catalogue = buildCatalogue(registry, memberships)
        for (field in catalogue.fields) {
            val typeId = field.typeId ?: continue
            if (field.holderName != null) continue
            val slot = slotOf(field.ref, typeId, registry) ?: continue
            val value = tree.live(slot)?.value
            fields += field to value?.let { displayValue(it, field.definition?.valueType) }
        }
        return HostPage(pageId, page?.title.orEmpty(), icon, memberships.toSet(), fields)
    }

    override suspend fun workspaceTags(): List<String> = workspaceTagCounts().map { it.name }.sortedBy { it.lowercase() }

    override suspend fun workspaceTagCounts(): List<WorkspaceTag> = collectWorkspaceTags(store.loadAllPages(), store.loadAllValues())

    override suspend fun planNewInView(request: ViewRequest, typeId: TypeId, presets: Map<FieldRef, PropertyValue>): NewPagePlan =
        engine.planNewInView(request, typeId, presets)

    override suspend fun computedSchema(): io.hiki.core.query.ComputedSchema = engine.computedSchema()

    override suspend fun traceComputed(item: io.hiki.core.lang.ItemRef, propertyId: io.hiki.core.model.PropertyId): io.hiki.core.query.ComputedTrace =
        engine.traceComputed(item, propertyId)

    override fun observeInlineFormula(request: io.hiki.core.query.InlineFormulaRequest): Flow<io.hiki.core.query.InlineFormulaResult> =
        engine.observeInlineFormula(request)

    override suspend fun closedWorld(pages: Set<PageId>): io.hiki.core.query.ClosedWorldQueries = engine.closedWorld(pages)

    override val invalidations: Flow<Unit> =
        storeChanges(store.writer.events) { event -> event.rowWrites.any { it.entityKind in RowKinds } }

    private companion object {
        val RowKinds = setOf(EntityKind.Page, EntityKind.Type, EntityKind.Property, EntityKind.Membership, EntityKind.Value)
    }
}

/**
 * The catalogue of [sources] from [registry]: D8's [PropertyCatalogue] ([catalogue]; without holders unless given),
 * with the definitions the cells need.
 */
fun buildCatalogue(registry: TypeRegistry, sources: List<TypeId>, catalogue: PropertyCatalogue = propertyCatalogue(sources, registry)): Catalogue {
    val fields = ArrayList<CatalogueField>()
    for (group in catalogue.groups) {
        for (entry in group.entries) {
            fields += when (val ref = entry.field) {
                FieldRef.Title -> Catalogue.TitleField
                FieldRef.Tags -> Catalogue.TagsField
                else -> {
                    val definition = definitionOf(ref, group.typeId, registry)
                    CatalogueField(
                        ref = ref,
                        name = entry.label.name,
                        kind = fieldKind(ref, registry),
                        typeId = group.typeId,
                        typeName = group.label,
                        ambiguous = entry.label.typeChip != null && entry.holderName == null,
                        computed = entry.computed,
                        definition = definition,
                        preview = definition?.preview == true,
                        choices = (definition?.valueType as? ValueType.Select)?.choices.orEmpty(),
                        nested = entry.nested,
                        holderName = entry.holderName,
                    )
                }
            }
        }
    }
    return Catalogue(fields, sources.distinct().mapNotNull { registry.type(it)?.takeIf { type -> !type.deleted } })
}

/** The property [field] reads on [typeId]: the last of its path, or the shared property of that type. */
private fun definitionOf(field: FieldRef, typeId: TypeId?, registry: TypeRegistry): PropertyDefinition? = when (field) {
    is FieldRef.Property -> registry.property(field.path.last())
    is FieldRef.Shared -> typeId?.let { sharedProperty(field, it, registry) }
    else -> null
}

private fun sharedProperty(field: FieldRef.Shared, typeId: TypeId, registry: TypeRegistry): PropertyDefinition? =
    registry.liveProperties(typeId).firstOrNull { it.name == field.name && it.shareable && (it.slotSegment as? PathSegment.Shared)?.shareKey == field.shareKey }

/**
 * Where [field]'s value lives in an item of [typeId] (relative to the item): its property chain's slot segments,
 * through Group subproperties and one embedded instance (`review.due`). Null when [field] isn't on [typeId] (or reads
 * through a list).
 */
fun slotOf(field: FieldRef, typeId: TypeId, registry: TypeRegistry): ValuePath? = when (field) {
    is FieldRef.Shared -> sharedProperty(field, typeId, registry)?.let { registry.slotPathOf(it.id) }
    is FieldRef.Property -> if (field.typeId != typeId || field.holder != null) {
        null
    } else {
        val segments = ArrayList<PathSegment>()
        var broken = false
        for ((index, propertyId) in field.path.withIndex()) {
            val property = registry.property(propertyId)
            if (property == null) {
                broken = true
                break
            }
            val last = index == field.path.lastIndex
            if (!last && property.valueType is ValueType.ListOf) {
                broken = true
                break
            }
            if (last || property.valueType is ValueType.TypeRef) {
                val slot = registry.slotPathOf(propertyId)
                if (slot == null) {
                    broken = true
                    break
                }
                segments += slot.segments
            }
        }
        if (broken) null else ValuePath(segments)
    }
    else -> null
}

/** A [FieldRef] of the host page's own property [propertyId] (on its type [typeId]): `this.f` in a condition. */
fun propertyField(typeId: TypeId, propertyId: PropertyId): FieldRef = FieldRef.Property(typeId, listOf(propertyId))

/** A value as text (cells, "this page" hints). */
fun displayValue(value: PropertyValue, type: ValueType?): String = when (value) {
    is PropertyValue.Text -> value.text
    is PropertyValue.Number -> value.number
    is PropertyValue.Checkbox -> if (value.checked) "Yes" else "No"
    is PropertyValue.Date -> io.hiki.app.properties.CalendarDate.parse(value.date)?.let(::formatDate) ?: value.date
    is PropertyValue.DateTime -> io.hiki.app.properties.formatDateTime(value.dateTime) ?: value.dateTime
    is PropertyValue.Select -> (type as? ValueType.Select)?.choices?.firstOrNull { it.id == value.choiceId }?.label ?: "?"
    // A tag as its text ("= physics" in a "this page" chip); a Tag cell adds the `#` (G30).
    is PropertyValue.Tag -> value.tag
    PropertyValue.Empty -> ""
    PropertyValue.Group -> ""
    PropertyValue.ListValue -> ""
    is PropertyValue.Instance -> ""
}
