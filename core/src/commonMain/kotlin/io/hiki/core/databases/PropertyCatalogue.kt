package io.hiki.core.databases

import io.hiki.core.lang.LangSchema
import io.hiki.core.lang.LangType
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.PropertyLimits
import io.hiki.core.properties.TypeRegistry

/** The fields a view can show, grouped (docs/databases.md D8.2; the mockup's "Hidden" list). */
data class PropertyCatalogue(val groups: List<CatalogueGroup>) {
    val entries: List<CatalogueEntry> get() = groups.flatMap { it.entries }
}

/** "Page" (title, tags), then one group per source type. */
data class CatalogueGroup(val label: String, val typeId: TypeId?, val icon: String?, val entries: List<CatalogueEntry>)

/**
 * One field. [kind]: its values' language type (for presets, ops and editors); [nested]: a subproperty or a field of
 * an embedded type (`ka.num`, `review.due`); [holderName]: the holding property of a per-holder entry (`only “review”`).
 */
data class CatalogueEntry(
    val field: FieldRef,
    val label: ColumnLabel,
    val kind: LangType,
    val computed: Boolean,
    val nested: Boolean,
    val holderName: String?,
)

/**
 * A column's header: [name] (`due`, `ka.num`, `review.due`) and a [typeChip] (`Book`) when the name is on several
 * source types and not shared. [removed]: the property was deleted; the column stays until removed (proposed 31).
 */
data class ColumnLabel(val name: String, val typeChip: String? = null, val removed: Boolean = false)

/**
 * The catalogue for a view over [sources] (D8.2). [holders]: per source type, the property chains (from a page root)
 * that hold instances of it, from the D4 index; each gives per-holder entries. [schema]: with the computed result
 * types (D5: `ComputedSchema.schema`), so a computed entry has its kind and is marked [CatalogueEntry.computed].
 */
fun propertyCatalogue(
    sources: List<TypeId>,
    registry: TypeRegistry,
    holders: Map<TypeId, Set<List<PropertyId>>> = emptyMap(),
    schema: LangSchema = LangSchema(registry),
): PropertyCatalogue {
    val groups = ArrayList<CatalogueGroup>()
    groups += CatalogueGroup(
        "Page", null, null,
        listOf(
            CatalogueEntry(FieldRef.Title, ColumnLabel("title"), LangType.Text, computed = false, nested = false, holderName = null),
            CatalogueEntry(FieldRef.Tags, ColumnLabel("tags"), LangType.ListOf(LangType.Text), computed = false, nested = false, holderName = null),
        ),
    )
    val liveSources = sources.distinct().filter { registry.isActive(it) }
    val sharedSeen = HashSet<FieldRef.Shared>()
    for (typeId in liveSources) {
        val type = registry.type(typeId) ?: continue
        val entries = ArrayList<CatalogueEntry>()
        for ((path, property) in fieldPaths(typeId, registry)) {
            val shared = sharedField(path, property, liveSources, registry)
            val field: FieldRef = shared ?: FieldRef.Property(typeId, path.map { it.id })
            if (shared != null && !sharedSeen.add(shared)) continue
            entries += CatalogueEntry(
                field, columnLabel(field, liveSources, registry), schema.typeOf(property),
                computed = property.isComputed, nested = path.size > 1, holderName = null,
            )
        }
        for (holder in holders[typeId].orEmpty().sortedBy { chain -> chain.joinToString(".") { it.value } }) {
            val holderName = holder.mapNotNull { registry.property(it)?.name }.joinToString(".")
            for ((path, property) in fieldPaths(typeId, registry)) {
                val field = FieldRef.Property(typeId, path.map { it.id }, holder)
                entries += CatalogueEntry(field, columnLabel(field, liveSources, registry), schema.typeOf(property), computed = property.isComputed, nested = path.size > 1, holderName = holderName)
            }
        }
        groups += CatalogueGroup(type.name, typeId, type.icon, entries)
    }
    return PropertyCatalogue(groups)
}

/**
 * The value fields of [typeId] in tree order, each with its path: top-level properties, subproperties of Groups
 * (`ka.num`; the Group itself is a container, not a column), and the fields of type-valued properties
 * (`review.due`, one level: deeper embeddings are reached by their own type as a source).
 */
private fun fieldPaths(typeId: TypeId, registry: TypeRegistry): List<Pair<List<PropertyDefinition>, PropertyDefinition>> {
    val result = ArrayList<Pair<List<PropertyDefinition>, PropertyDefinition>>()
    fun collect(properties: List<PropertyDefinition>, prefix: List<PropertyDefinition>, embedded: Boolean) {
        if (prefix.size > PropertyLimits.MAX_PROPERTY_NESTING) return
        for (property in properties) {
            val path = prefix + property
            when (val valueType = property.valueType) {
                ValueType.Group -> collect(registry.liveChildren(property.id), path, embedded)
                is ValueType.TypeRef -> if (!embedded) collect(registry.liveProperties(valueType.typeId), path, embedded = true) else result += path to property
                is ValueType.ListOf -> {
                    val element = valueType.element
                    if (element is ValueType.TypeRef && !embedded) collect(registry.liveProperties(element.typeId), path, embedded = true) else result += path to property
                }
                else -> result += path to property
            }
        }
    }
    collect(registry.liveProperties(typeId), emptyList(), embedded = false)
    return result
}

/** A top-level shareable property with the same name and share key on another source: one column (proposed 30). */
private fun sharedField(path: List<PropertyDefinition>, property: PropertyDefinition, sources: List<TypeId>, registry: TypeRegistry): FieldRef.Shared? {
    if (path.size != 1 || !property.shareable) return null
    val key = sharedKeyOf(property) ?: return null
    val others = sources.filter { it != property.typeId }.mapNotNull { other -> registry.liveProperties(other).firstOrNull { it.name == property.name } }
    if (others.isEmpty() || others.any { !it.shareable || sharedKeyOf(it) != key }) return null
    return FieldRef.Shared(key, property.name)
}

/** The header of [field] over [sources]: dotted name, a type chip when ambiguous, "removed" for a deleted property. */
fun columnLabel(field: FieldRef, sources: List<TypeId>, registry: TypeRegistry): ColumnLabel = when (field) {
    FieldRef.Title -> ColumnLabel("title")
    FieldRef.Tags -> ColumnLabel("tags")
    is FieldRef.Shared -> ColumnLabel(field.name)
    is FieldRef.Property -> {
        val properties = field.path.map { registry.property(it) }
        val name = properties.joinToString(".") { it?.name ?: "?" }
        val removed = properties.any { it == null || it.deleted } || !registry.isActive(field.typeId)
        val first = properties.firstOrNull()
        val ambiguous = first != null && sources.distinct().count { typeId -> registry.liveProperties(typeId).any { it.name == first.name } } > 1
        val typeName = registry.type(field.typeId)?.name
        ColumnLabel(name, if (ambiguous || field.holder != null) typeName else null, removed)
    }
}

/** A new view's columns: the sources' preview properties (nested ones included), widths by kind (the mockup's `previewColumns`). */
fun defaultColumns(sources: List<TypeId>, registry: TypeRegistry): Map<FieldKey, ColumnConfig> {
    val fields = ArrayList<Pair<FieldRef, PropertyDefinition>>()
    val seen = HashSet<FieldKey>()
    val liveSources = sources.distinct().filter { registry.isActive(it) }
    for (typeId in liveSources) {
        for ((path, property) in fieldPaths(typeId, registry)) {
            if (!property.preview) continue
            val field = sharedField(path, property, liveSources, registry) ?: FieldRef.Property(typeId, path.map { it.id })
            if (seen.add(field.fieldKey)) fields += field to property
        }
    }
    val positions = if (fields.isEmpty()) emptyList() else FractionalIndex.nBetween(null, null, fields.size)
    return fields.mapIndexed { index, (field, property) -> field.fieldKey to ColumnConfig(positions[index], widthFor(property.valueType)) }.toMap()
}

/** Default column width by kind: numbers 110, everything else 140 (the title, 260, is implicit). */
fun widthFor(valueType: ValueType): Int = if (valueType == ValueType.Number) 110 else 140

/** The width of the implicit title column. */
const val TITLE_COLUMN_WIDTH: Int = 260
