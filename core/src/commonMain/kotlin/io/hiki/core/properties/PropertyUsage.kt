package io.hiki.core.properties

import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeId

import io.hiki.core.model.ValueType
import io.hiki.core.operations.isConflictCopyText

/*
 * Read queries for "+ Add property" (ui-properties.md B5): own property names used on other pages, with their usual
 * value type, and how often each primitive and type is used as a value type. Storage loads the rows once (one scan),
 * these pure functions do the rest; filtering while typing runs in memory.
 */

/** The primitives the type dropdown offers, in their fixed order (ui-properties.md "Type dropdown"). */
enum class PrimitiveKind { Text, Number, Checkbox, Date, DateTime, Select, List, Group, Tag, Computed }

/** One entry of the type dropdown: a primitive or one of the collection's types. */
sealed interface TypeChoice {
    data class Primitive(val kind: PrimitiveKind) : TypeChoice

    data class Type(val typeId: TypeId) : TypeChoice
}

/** The dropdown entry a value type belongs to: lists are "List", embedded instances their type. */
val ValueType.typeChoice: TypeChoice
    get() = when (this) {
        ValueType.Text -> TypeChoice.Primitive(PrimitiveKind.Text)
        ValueType.Number -> TypeChoice.Primitive(PrimitiveKind.Number)
        ValueType.Checkbox -> TypeChoice.Primitive(PrimitiveKind.Checkbox)
        ValueType.Date -> TypeChoice.Primitive(PrimitiveKind.Date)
        ValueType.DateTime -> TypeChoice.Primitive(PrimitiveKind.DateTime)
        ValueType.Tag -> TypeChoice.Primitive(PrimitiveKind.Tag)
        is ValueType.Select -> TypeChoice.Primitive(PrimitiveKind.Select)
        is ValueType.ListOf -> TypeChoice.Primitive(PrimitiveKind.List)
        is ValueType.TypeRef -> TypeChoice.Type(typeId)
        ValueType.Group -> TypeChoice.Primitive(PrimitiveKind.Group)
        ValueType.Computed -> TypeChoice.Primitive(PrimitiveKind.Computed)
    }

/** An own property name used across the collection: on how many pages, and its most common value type there. */
data class AdHocNameUsage(val name: String, val pageCount: Int, val usualValueType: ValueType)

/** What [collectPropertyUsage] found: own names by use, and how many own values each dropdown entry has. */
data class PropertyUsage(val adHocNames: List<AdHocNameUsage>, val adHocValueCounts: Map<TypeChoice, Int>) {
    companion object {
        val EMPTY: PropertyUsage = PropertyUsage(emptyList(), emptyMap())
    }
}

/** True for own names the suggestions leave out: the built-in tags and the server's conflict copies. */
fun isSuggestibleOwnName(name: String): Boolean = name != ReservedProperties.TAGS && !isConflictCopyText(name)

/** Own values with one name and kind (and instance type), counted; a page has at most one live value per own name. */
data class OwnValueTally(val name: String, val kind: String, val typeId: TypeId?, val count: Int)

/** Elements of top-level own lists with one name and kind, counted (to tell `[Text]` from `[Number]`). */
data class OwnElementTally(val name: String, val kind: String, val count: Int)

/** A value's wire `kind` (its JSON discriminator), as stored and as the usage query reads it in SQL. */
val PropertyValue.wireKind: String
    get() = when (this) {
        is PropertyValue.Text -> "text"
        is PropertyValue.Number -> "number"
        is PropertyValue.Checkbox -> "checkbox"
        is PropertyValue.Date -> "date"
        is PropertyValue.DateTime -> "dateTime"
        is PropertyValue.Tag -> "tag"
        is PropertyValue.Select -> "select"
        PropertyValue.Empty -> "empty"
        PropertyValue.Group -> "group"
        PropertyValue.ListValue -> "list"
        is PropertyValue.Instance -> "instance"
    }

/**
 * The tallies of [rows] (any value rows; only live own `n:` rows count): the in-memory twin of the SQL the store runs,
 * for tests and in-memory views.
 */
fun tallyOwnValues(rows: Sequence<PropertyValueRow>): Pair<List<OwnValueTally>, List<OwnElementTally>> {
    val values = HashMap<Triple<String, String, TypeId?>, Int>()
    val elements = HashMap<Pair<String, String>, Int>()
    for (row in rows) {
        if (row.deleted) continue
        val name = (row.path.segments.firstOrNull() as? PathSegment.Name)?.name ?: continue
        when {
            row.path.depth == 1 -> {
                val key = Triple(name, row.value.wireKind, (row.value as? PropertyValue.Instance)?.typeId)
                values[key] = (values[key] ?: 0) + 1
            }
            row.path.depth == 2 && row.path.last is PathSegment.Element -> {
                val key = name to row.value.wireKind
                elements[key] = (elements[key] ?: 0) + 1
            }
        }
    }
    return values.map { (key, count) -> OwnValueTally(key.first, key.second, key.third, count) } to
        elements.map { (key, count) -> OwnElementTally(key.first, key.second, count) }
}

/**
 * [PropertyUsage] from the tallies of live own values on live pages. Names are ranked by the number of pages using
 * them, then by name; a name's usual type is its most common one (an explicit empty or an own select counts for the
 * name but has no type; a name with only those gets Text). A list's element type is the name's most common element
 * kind across all pages (Text if none). The tags and conflict copies are left out.
 */
fun collectPropertyUsage(values: List<OwnValueTally>, elements: List<OwnElementTally>): PropertyUsage {
    val elementTypeByName = elements
        .mapNotNull { tally -> scalarTypeOfKind(tally.kind)?.let { Triple(tally.name, it, tally.count) } }
        .groupBy { it.first }
        .mapValues { (_, votes) -> votes.groupBy { it.second }.mapValues { (_, same) -> same.sumOf { it.third } }.maxByOrNull { it.value }!!.key }
    val pagesByName = LinkedHashMap<String, Int>()
    val votesByName = HashMap<String, MutableMap<ValueType, Int>>()
    val valueCounts = HashMap<TypeChoice, Int>()
    for (tally in values.sortedWith(compareBy({ it.name }, { it.kind }, { it.typeId?.value }))) {
        if (!isSuggestibleOwnName(tally.name)) continue
        pagesByName[tally.name] = (pagesByName[tally.name] ?: 0) + tally.count
        val valueType = when (tally.kind) {
            "list" -> ValueType.ListOf(elementTypeByName[tally.name] ?: ValueType.Text)
            "instance" -> tally.typeId?.let(ValueType::TypeRef)
            "group" -> ValueType.Group
            else -> scalarTypeOfKind(tally.kind)
        } ?: continue
        val votes = votesByName.getOrPut(tally.name) { LinkedHashMap() }
        votes[valueType] = (votes[valueType] ?: 0) + tally.count
        valueCounts[valueType.typeChoice] = (valueCounts[valueType.typeChoice] ?: 0) + tally.count
    }
    val names = pagesByName.map { (name, pageCount) ->
        AdHocNameUsage(name, pageCount, votesByName[name]?.maxByOrNull { it.value }?.key ?: ValueType.Text)
    }.sortedWith(compareByDescending<AdHocNameUsage> { it.pageCount }.thenBy { it.name })
    return PropertyUsage(names, valueCounts)
}

/** The value type of a scalar kind; null for empties, containers and selects (an own select has no choices). */
private fun scalarTypeOfKind(kind: String): ValueType? = when (kind) {
    "text" -> ValueType.Text
    "number" -> ValueType.Number
    "checkbox" -> ValueType.Checkbox
    "date" -> ValueType.Date
    "dateTime" -> ValueType.DateTime
    "tag" -> ValueType.Tag
    else -> null
}

/**
 * The name suggestions under "+ Add property" (ui-properties.md "Name suggestions"): names used on other pages that
 * contain [query] (case-insensitive), names starting with it first, then by use; [namesOnThisPage] are left out. At most
 * [limit]. Pure and in memory: run it on every keystroke over a [PropertyUsage] loaded once.
 */
fun suggestPropertyNames(
    usage: PropertyUsage,
    query: String,
    namesOnThisPage: Set<String> = emptySet(),
    limit: Int = 5,
): List<AdHocNameUsage> {
    val needle = query.trim().lowercase()
    val matches = usage.adHocNames.filter { it.name !in namesOnThisPage && it.name.lowercase().contains(needle) }
    val (prefixed, inside) = matches.partition { it.name.lowercase().startsWith(needle) }
    return (prefixed + inside).take(limit)
}

/** One entry of the type dropdown with how often it is used as a value type ([count]: definitions + own values). */
data class TypeUsage(val choice: TypeChoice, val count: Int)

/**
 * Every primitive and every live type, ranked by use for the type dropdown (ui-properties.md B5): how many live
 * property definitions (of live types) declare it, plus how many own values on live pages have it. A list counts for
 * "List", and a list of a type also for that type. Ties: primitives in their fixed order, then types by name.
 */
fun rankTypeChoices(registry: TypeRegistry, usage: PropertyUsage): List<TypeUsage> {
    val counts = HashMap<TypeChoice, Int>(usage.adHocValueCounts)
    fun count(choice: TypeChoice) {
        counts[choice] = (counts[choice] ?: 0) + 1
    }
    val liveTypes = registry.allTypes.filter { !it.deleted }
    for (type in liveTypes) {
        for (property in registry.liveDefinitions(type.id)) {
            count(property.valueType.typeChoice)
            var element = property.valueType
            while (element is ValueType.ListOf) element = element.element
            if (element is ValueType.TypeRef && property.valueType is ValueType.ListOf) count(element.typeChoice)
        }
    }
    val choices: List<TypeChoice> = PrimitiveKind.entries.map { TypeChoice.Primitive(it) } +
        liveTypes.sortedWith(compareBy({ it.name.lowercase() }, { it.id.value })).map { TypeChoice.Type(it.id) }
    val fixedOrder = choices.withIndex().associate { (index, choice) -> choice to index }
    return choices.map { TypeUsage(it, counts[it] ?: 0) }
        .sortedWith(compareByDescending<TypeUsage> { it.count }.thenBy { fixedOrder.getValue(it.choice) })
}

