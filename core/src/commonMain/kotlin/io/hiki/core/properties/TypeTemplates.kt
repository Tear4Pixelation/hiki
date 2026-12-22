package io.hiki.core.properties

import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.FooterCell
import io.hiki.core.databases.GroupHeaderConfig
import io.hiki.core.databases.ROWS
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.isDatabaseBlockText
import io.hiki.core.databases.parseFieldKey
import io.hiki.core.databases.parseSavedViewConfig
import io.hiki.core.databases.planCreateSavedView
import io.hiki.core.lang.FormulaPlace
import io.hiki.core.lang.LangContext
import io.hiki.core.lang.LangSchema
import io.hiki.core.lang.LangType
import io.hiki.core.lang.SchemaRename
import io.hiki.core.lang.hikiLanguage
import io.hiki.core.lang.rewriteForRenames
import io.hiki.core.model.BlockId
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.model.embeddedTypeIds
import io.hiki.core.model.newUuidV7
import io.hiki.core.operations.Change
import io.hiki.core.operations.StateView
import kotlinx.serialization.Serializable

/*
 * Type shares as templates (docs/accounts.md A26 "Its definition as a template"): a workspace Admin shares the
 * *definition* of one or more types; anyone in the share's audience fetches a bundle (`GET /api/v1/templates/{shareId}`)
 * and copies it into a workspace where they may edit the schema, as ordinary operations with new ids. Nothing live:
 * later changes to the original don't follow, and no page or value travels. Optionally (the user, 2026-11-24) the
 * shared type's description page and its **self-contained** saved views travel too: views whose query and formulas
 * use only the template's types; the others are counted ("2 views use other types").
 */

/** The current [TemplateBundle.formatVersion]; a newer bundle is refused by [planImportTemplate]'s callers. */
const val TEMPLATE_FORMAT_VERSION: Int = 1

/**
 * A template: the shared types' definitions and their live properties. A property whose value type or default names a
 * type that is **not** in the bundle is left out (counted in [omittedProperties]), with its subproperties: a bundle
 * never carries the id of a type that wasn't shared. Formula text is kept as written (it shows names, never values,
 * A16). [description] and [savedViews] are additions with defaults, so a bundle without them reads as before (no
 * format bump).
 */
@Serializable
data class TemplateBundle(
    val formatVersion: Int = TEMPLATE_FORMAT_VERSION,
    val types: List<TemplateType>,
    /** Properties left out because they refer to types outside the share. */
    val omittedProperties: Int = 0,
    /** The shared (first) type's description page: its blocks' Markdown in order; database blocks are left out. */
    val description: List<String> = emptyList(),
    /** The shared type's saved views that use only the template's types: their canonical configs (source ids). */
    val savedViews: List<String> = emptyList(),
    /** The shared type's saved views left out because they use other types. */
    val omittedSavedViews: Int = 0,
)

/**
 * What else a template carries besides its types (`TemplateOptions`): [description] the shared type's description
 * page; [savedViews] its self-contained saved views, judged by the source workspace's whole live [schema] (null: none).
 */
class TemplateExtras(
    val description: Boolean = false,
    val schema: TypeRegistry? = null,
    val savedViews: Collection<io.hiki.core.model.SavedView> = emptyList(),
)

/** One shared type: its definition and its live properties (top-level and subproperties), by position. */
@Serializable
data class TemplateType(val type: TypeDefinition, val properties: List<PropertyDefinition>)

/**
 * The bundle of the live types among [typeIds] in [view] (the server reads its own workspace file). Deleted types and
 * properties are skipped; ids of types outside the share never appear (see [TemplateBundle]). Null if none of the types
 * is live.
 *
 * Example: sharing Book (with `author: Person` and `pages: number`) without Person → Book with `pages` only,
 * `omittedProperties = 1`.
 */
suspend fun buildTemplateBundle(view: StateView, typeIds: Collection<TypeId>, extras: TemplateExtras = TemplateExtras()): TemplateBundle? {
    val types = typeIds.distinct().mapNotNull { view.type(it)?.takeIf { type -> !type.deleted } }
    if (types.isEmpty()) return null
    val shared = types.map { it.id }.toSet()
    var omitted = 0
    val templates = types.map { type ->
        val live = view.propertiesOfType(type.id).filter { !it.deleted }
        val kept = LinkedHashMap<PropertyId, PropertyDefinition>()
        // Parents before children: a child is kept only if its parent was.
        val ordered = live.sortedWith(compareBy({ depthOf(it, live) }, { it.position }))
        for (property in ordered) {
            val parentKept = property.parentId == null || property.parentId in kept
            val refersOutside = !shared.containsAll(property.valueType.embeddedTypeIds()) ||
                !shared.containsAll(property.defaultValue.referencedTypes())
            if (parentKept && !refersOutside) kept[property.id] = property else omitted++
        }
        TemplateType(type, kept.values.toList())
    }
    val main = templates.first().type.id
    val description = if (extras.description) descriptionTexts(view, main) else emptyList()
    var carried = emptyList<String>()
    var leftOut = 0
    val schema = extras.schema
    if (schema != null) {
        val bundleSchema = LangSchema(TypeRegistry(templates.map { it.type }, templates.flatMap { it.properties }))
        val candidates = savedViewsOfType(schema, extras.savedViews, main)
        val kept = candidates.filter { (_, config) -> isSelfContained(config, bundleSchema) }
        carried = kept.map { (row, _) -> row.config }
        leftOut = candidates.size - kept.size
    }
    return TemplateBundle(TEMPLATE_FORMAT_VERSION, templates, omitted, description, carried, leftOut)
}

/** [typeId]'s description page as block texts in page order, database blocks left out; empty if it has none. */
private suspend fun descriptionTexts(view: StateView, typeId: TypeId): List<String> {
    val pageId = descriptionPageIdOf(typeId)
    if (view.page(pageId)?.takeIf { !it.deleted } == null) return emptyList()
    return view.blocksOfPage(pageId).filter { !it.deleted && !isDatabaseBlockText(it.text) }.sortedBy { it.position }.map { it.text }
}

/**
 * The live, readable saved views whose query reads [typeId] (it is among the query's row types), judged by [schema]
 * (the workspace's live types and properties), by name. Saved views have many hosts, so `this` has no types here.
 */
fun savedViewsOfType(schema: TypeRegistry, savedViews: Collection<io.hiki.core.model.SavedView>, typeId: TypeId): List<Pair<io.hiki.core.model.SavedView, ViewConfig>> {
    val context = LangContext(LangSchema(schema), emptySet<TypeId>(), place = FormulaPlace.Query)
    return savedViews.filter { !it.deleted }.mapNotNull { row ->
        val config = row.view ?: return@mapNotNull null
        val sources = queryRowTypes(config.query.text, context) ?: return@mapNotNull null
        if (typeId in sources) row to config else null
    }.sortedWith(compareBy({ it.second.name.lowercase() }, { it.first.id.value }))
}

/**
 * Whether [config] works with only the types of [bundleSchema]: its query and its Custom… footer formulas check
 * without errors there (a name of another type or of a property left out is an error). Columns of properties outside
 * it are dropped at import ([planImportTemplate]); they never decide.
 */
fun isSelfContained(config: ViewConfig, bundleSchema: LangSchema): Boolean {
    val queryContext = LangContext(bundleSchema, emptySet<TypeId>(), place = FormulaPlace.Query)
    val analysis = templateLanguage.analyze(config.query.text, queryContext)
    if (analysis.error != null || analysis.program == null) return false
    val rows = (analysis.resultType as? LangType.Items)?.types ?: return false
    for (cell in config.footerCells.values) {
        if (cell !is FooterCell.Custom) continue
        val footerContext = LangContext(bundleSchema, emptySet<TypeId>(), predefined = mapOf(ROWS to LangType.Items(rows)), place = FormulaPlace.FooterCustom)
        if (templateLanguage.analyze(cell.formula.text, footerContext).error != null) return false
    }
    return true
}

/** A saved view of a type as the share dialog lists it: the [dependencies] it needs, or [usesOtherTypes] (never carried). */
class TemplateSavedViewNeeds(val name: String, val dependencies: List<TypeId>, val usesOtherTypes: Boolean)

/**
 * [typeId]'s saved views ([savedViewsOfType]) with what each needs to travel: those of [dependencies] (types it uses,
 * `templateDependencies`) without which it stops being self-contained, or [TemplateSavedViewNeeds.usesOtherTypes]
 * when even all of them aren't enough. The dialog shows a view as included when its dependencies are chosen.
 */
suspend fun templateSavedViewNeeds(
    view: StateView,
    schema: TypeRegistry,
    savedViews: Collection<io.hiki.core.model.SavedView>,
    typeId: TypeId,
    dependencies: Collection<TypeId>,
): List<TemplateSavedViewNeeds> {
    val candidates = savedViewsOfType(schema, savedViews, typeId)
    if (candidates.isEmpty()) return emptyList()
    val schemas = HashMap<Set<TypeId>, LangSchema?>()
    suspend fun schemaWith(types: Set<TypeId>): LangSchema? = schemas.getOrPut(types) {
        buildTemplateBundle(view, listOf(typeId) + types)?.let { bundle -> LangSchema(TypeRegistry(bundle.types.map { it.type }, bundle.types.flatMap { it.properties })) }
    }
    val all = dependencies.toSet()
    return candidates.map { (_, config) ->
        val full = schemaWith(all)
        if (full == null || !isSelfContained(config, full)) {
            TemplateSavedViewNeeds(config.name, emptyList(), usesOtherTypes = true)
        } else {
            val needed = all.filter { dependency -> schemaWith(all - dependency)?.let { !isSelfContained(config, it) } ?: true }
            TemplateSavedViewNeeds(config.name, needed, usesOtherTypes = false)
        }
    }
}

private val templateLanguage = hikiLanguage()

/** The row types of a view's query in [context]; null if it doesn't check. */
internal fun queryRowTypes(query: String, context: LangContext): Set<TypeId>? {
    val analysis = templateLanguage.analyze(query, context)
    if (analysis.error != null || analysis.program == null) return null
    return (analysis.resultType as? LangType.Items)?.types?.toSet()
}

/**
 * The other types [typeId]'s live properties use (value types and defaults), each with the name of the first property
 * that uses it ("Used by the property Supplier"): what a template link may also include (`TemplateOptions.dependencies`).
 * Deleted types are left out. Empty if [typeId] isn't live.
 *
 * Example: Book with `author: Person` → `{Person: "author"}`.
 */
suspend fun templateDependencies(view: StateView, typeId: TypeId): Map<TypeId, String> {
    if (view.type(typeId)?.takeIf { !it.deleted } == null) return emptyMap()
    val used = LinkedHashMap<TypeId, String>()
    for (property in view.propertiesOfType(typeId).filter { !it.deleted }.sortedBy { it.position }) {
        for (other in property.valueType.embeddedTypeIds() + property.defaultValue.referencedTypes()) {
            if (other != typeId && other !in used && view.type(other)?.deleted == false) used[other] = property.name
        }
    }
    return used
}

private fun depthOf(property: PropertyDefinition, all: List<PropertyDefinition>): Int {
    var depth = 0
    var parent = property.parentId
    while (parent != null && depth < 16) {
        depth++
        parent = all.firstOrNull { it.id == parent }?.parentId
    }
    return depth
}

private fun PropertyValue?.referencedTypes(): Set<TypeId> = when (this) {
    is PropertyValue.Instance -> setOf(typeId)
    else -> emptySet()
}

/** The plan of copying a template into a workspace: the changes (one undo group) and the new types' names. */
data class TemplateImportPlan(
    val changes: List<Change>,
    /** The new types by new id, with the names they got ("Book 2" when "Book" existed). */
    val createdTypes: Map<TypeId, String>,
    /** Saved views created. */
    val savedViews: Int = 0,
    /** Whether the shared type's description page was copied. */
    val description: Boolean = false,
)

/**
 * The changes that copy [bundle] into a workspace whose live type names are [existingTypeNames] (case-insensitive):
 * every type and property gets a new id ([newId]); references between the bundle's own types are rewritten to the new
 * ids; a name that exists already gets the first free " 2", " 3" … suffix ("Book" exists: "Book 2"). Order: types,
 * then properties parents first, then preview flags, preview names and formulas. Pure; the app pushes the result as
 * one undo group (A26, proposed (50)) into a workspace where it may edit the schema.
 *
 * Example: `planImportTemplate(bundle, setOf("book"))` → `TypeCreate(new, "Book 2")`, `PropertyCreate(…)`, ….
 */
fun planImportTemplate(bundle: TemplateBundle, existingTypeNames: Set<String>, newId: () -> String = ::newUuidV7): TemplateImportPlan {
    val taken = existingTypeNames.map { it.lowercase() }.toMutableSet()
    val typeIds = bundle.types.associate { it.type.id to TypeId(newId()) }
    val propertyIds = bundle.types.flatMap { it.properties }.associate { it.id to PropertyId(newId()) }
    val changes = ArrayList<Change>()
    val created = LinkedHashMap<TypeId, String>()
    for (template in bundle.types) {
        val newTypeId = typeIds.getValue(template.type.id)
        val name = freeName(template.type.name, taken)
        taken += name.lowercase()
        created[newTypeId] = name
        changes += Change.TypeCreate(newTypeId, name)
        template.type.icon?.let { changes += Change.TypeSetIcon(newTypeId, it) }
    }
    val later = ArrayList<Change>()
    for (template in bundle.types) {
        val newTypeId = typeIds.getValue(template.type.id)
        val kept = template.properties.filter { property ->
            property.valueType.embeddedTypeIds().all { it in typeIds } && property.defaultValue.referencedTypes().all { it in typeIds }
        }
        val keptIds = kept.map { it.id }.toSet()
        for (property in kept.sortedWith(compareBy({ depthOf(it, kept) }, { it.position }))) {
            if (property.parentId != null && property.parentId !in keptIds) continue
            val newPropertyId = propertyIds.getValue(property.id)
            val valueType = property.valueType.remapped(typeIds)
            val default = property.defaultValue.remapped(typeIds)
            changes += when (val parent = property.parentId) {
                null -> Change.PropertyCreate(newPropertyId, newTypeId, property.name, valueType, property.mayBeEmpty, property.shareable, default, property.position)
                else -> Change.PropertyCreateChild(newPropertyId, propertyIds.getValue(parent), property.name, valueType, property.mayBeEmpty, property.shareable, default, property.position)
            }
            if (property.preview) later += Change.PropertySetPreview(newPropertyId, true)
            property.previewName?.let { later += Change.PropertySetPreviewName(newPropertyId, it) }
            property.formula?.let { later += Change.PropertySetFormula(newPropertyId, it) }
        }
    }
    // The description page of the shared (first) type: the same blocks, new ids, on the new type's description page.
    val main = bundle.types.firstOrNull()
    val description = if (main != null && bundle.description.isNotEmpty()) {
        val newTypeId = typeIds.getValue(main.type.id)
        val pageId = descriptionPageIdOf(newTypeId)
        later += Change.TypeCreateDescription(newTypeId, pageId)
        var position: FractionalIndex? = null
        for (text in bundle.description) {
            position = FractionalIndex.between(position, null)
            later += Change.BlockCreate(BlockId(newId()), pageId, position, text)
        }
        true
    } else {
        false
    }
    // Self-contained saved views: ids rewritten to the new ones, renamed types rewritten in their formulas.
    val sourceSchema = LangSchema(TypeRegistry(bundle.types.map { it.type }, bundle.types.flatMap { it.properties }))
    val renames = bundle.types.mapNotNull { template ->
        val name = created.getValue(typeIds.getValue(template.type.id))
        if (name != template.type.name) SchemaRename.TypeRenamed(template.type.id, name) else null
    }
    var savedViews = 0
    for (config in bundle.savedViews) {
        val view = parseSavedViewConfig(config) ?: continue
        if (!isSelfContained(view, sourceSchema)) continue
        val copied = remappedView(view, typeIds, propertyIds, sourceSchema, renames) ?: continue
        later += planCreateSavedView(SavedViewId(newId()), copied)
        savedViews++
    }
    return TemplateImportPlan(changes + later, created, savedViews, description)
}

/** [view] with the template's ids replaced by the new ones and [renames] applied to its formulas; columns of fields outside it are dropped. */
private fun remappedView(
    view: ViewConfig,
    typeIds: Map<TypeId, TypeId>,
    propertyIds: Map<PropertyId, PropertyId>,
    sourceSchema: LangSchema,
    renames: List<SchemaRename>,
): ViewConfig? {
    val queryContext = LangContext(sourceSchema, emptySet<TypeId>(), place = FormulaPlace.Query)
    if (templateLanguage.analyze(view.query.text, queryContext).resultType !is LangType.Items) return null
    val field = { field: FieldRef.Property ->
        val path = field.path.map { propertyIds[it] }
        val holder = field.holder?.map { propertyIds[it] }
        val typeId = typeIds[field.typeId]
        if (typeId == null || path.any { it == null } || holder?.any { it == null } == true) null else FieldRef.Property(typeId, path.filterNotNull(), holder?.filterNotNull())
    }
    return remappedView(view, field, choice = { it }, sourceSchema = sourceSchema, renames = renames)
}

/**
 * [view] carried into another schema: every `FieldRef.Property` through [field] (null: the field doesn't exist there
 * and is dropped), so that **every** id the writer checks names the other schema (columns, footer cells and their
 * splits, group header fields, the board's columns; a lesson of 2026-11-25: one stale id and the target refuses the
 * whole operation as notFound). A footer cell whose key or split is dropped goes; group header fields that all go
 * fall back to the preview; a board whose columns go has none. The board's own column order maps through [choice]
 * (null: dropped). [renames] (types and properties by their [sourceSchema] ids) are applied to the query and the
 * Custom… footer formulas; a query that doesn't check there is kept as written.
 *
 * Example: a board grouped by Book's `status` carried to "use theirs" → `board.columns` names their `status`, its
 * column order their choice ids.
 */
fun remappedView(
    view: ViewConfig,
    field: (FieldRef.Property) -> FieldRef.Property?,
    choice: (io.hiki.core.model.ChoiceId) -> io.hiki.core.model.ChoiceId? = { it },
    sourceSchema: LangSchema? = null,
    renames: List<SchemaRename> = emptyList(),
): ViewConfig {
    fun remapped(ref: FieldRef): FieldRef? = if (ref is FieldRef.Property) field(ref) else ref
    fun remappedKey(key: String): String? = parseFieldKey(key)?.let(::remapped)?.fieldKey
    var query = view.query
    var footerContext: LangContext? = null
    if (sourceSchema != null && renames.isNotEmpty()) {
        val queryContext = LangContext(sourceSchema, emptySet<TypeId>(), place = FormulaPlace.Query)
        val rows = (templateLanguage.analyze(view.query.text, queryContext).resultType as? LangType.Items)?.types
        if (rows != null) {
            query = StoredCode(rewriteForRenames(view.query.text, queryContext, renames).text)
            footerContext = LangContext(sourceSchema, emptySet<TypeId>(), predefined = mapOf(ROWS to LangType.Items(rows)), place = FormulaPlace.FooterCustom)
        }
    }
    val footerCells = LinkedHashMap<String, FooterCell>()
    for ((key, cell) in view.footerCells) {
        val newKey = remappedKey(key) ?: continue
        footerCells[newKey] = when (cell) {
            is FooterCell.Custom -> footerContext?.let { context -> cell.copy(formula = StoredCode(rewriteForRenames(cell.formula.text, context, renames).text)) } ?: cell
            is FooterCell.Preset -> {
                val split = cell.splitBy
                if (split == null) cell else cell.copy(splitBy = remapped(split) ?: continue)
            }
        }
    }
    val columns = view.columns.entries.mapNotNull { (key, column) -> remappedKey(key)?.let { it to column } }.toMap()
    // A board's columns and the group header name fields too (the writer checks them): the carried ones, or none.
    val board = view.board?.let { options -> options.copy(columns = options.columns?.let(::remappedKey)) }
    val groupHeader = when (val header = view.groupHeader) {
        is GroupHeaderConfig.Fields -> header.fields.mapNotNull(::remapped).takeIf { it.isNotEmpty() }?.let(GroupHeaderConfig::Fields) ?: GroupHeaderConfig.Preview
        else -> header
    }
    val columnOrder = view.boardColumnOrder?.mapNotNull(choice)
    return view.copy(query = query, columns = columns, footerCells = footerCells, board = board, groupHeader = groupHeader, boardColumnOrder = columnOrder)
}

private fun freeName(name: String, taken: Set<String>): String {
    if (name.lowercase() !in taken) return name
    var suffix = 2
    while ("$name $suffix".lowercase() in taken) suffix++
    return "$name $suffix"
}

private fun ValueType.remapped(typeIds: Map<TypeId, TypeId>): ValueType = when (this) {
    is ValueType.TypeRef -> ValueType.TypeRef(typeIds[typeId] ?: typeId)
    is ValueType.ListOf -> ValueType.ListOf(element.remapped(typeIds))
    else -> this
}

private fun PropertyValue?.remapped(typeIds: Map<TypeId, TypeId>): PropertyValue? = when (this) {
    is PropertyValue.Instance -> PropertyValue.Instance(typeIds[typeId] ?: typeId)
    else -> this
}
