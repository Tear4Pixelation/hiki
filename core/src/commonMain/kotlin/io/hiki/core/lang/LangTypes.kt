package io.hiki.core.lang

import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.properties.TypeRegistry

/** The checker's types (docs/databases.md D3.3). */
sealed interface LangType {
    data object Number : LangType
    data object Text : LangType
    data object Checkbox : LangType
    data object Date : LangType
    data object DateTime : LangType

    /** A select value: its label in the language; text literals compared with it are checked against [choices]. */
    data class Select(val propertyId: PropertyId, val choices: List<SelectChoice>) : LangType
    data class ListOf(val element: LangType) : LangType

    /** `pages(…)`, `children(…)`, `rows`: a list of items of [types] (empty: pages without a type). */
    data class Items(val types: Set<TypeId>) : LangType

    /** `it` and a named lambda element: one item of [types]. */
    data class Item(val types: Set<TypeId>) : LangType

    /** `this` and `page(id)`: a page of [types] (empty: no type, or unknown). */
    data class PageOf(val types: Set<TypeId>) : LangType

    /** A type-valued property's value (review: Deadline). */
    data class InstanceOf(val typeId: TypeId) : LangType

    /** A Group property's value: its subproperties are its fields (`it.ka.num`). */
    data class GroupOf(val propertyId: PropertyId) : LangType

    /** `Book` in `it.Book.due`: qualifies an ambiguous property. */
    data class TypeName(val typeId: TypeId) : LangType

    /**
     * `it` inside a group sort (`.group(k).sort(…)`, decided 2026-11-25): one group, like the list of its rows of
     * [types]. `it.key` is its key (of type [key]); `it.count()` and `it.avg(it.f)` (the row as `it` inside) work on its rows.
     */
    data class Group(val key: LangType, val types: Set<TypeId>) : LangType

    data object Empty : LangType

    /** After an error, or where anything fits (no cascading errors). */
    data object Unknown : LangType
}

internal val LangType.isOpen: Boolean get() = this == LangType.Unknown || this == LangType.Empty

internal fun LangType.isNumberLike(): Boolean = this == LangType.Number || this == LangType.Unknown

/** A value text can be joined with (`"Due: " + it.due`): a single value, a page (its title) or a list of values. */
internal fun LangType.isPrintable(): Boolean = when (this) {
    LangType.Number, LangType.Text, LangType.Checkbox, LangType.Date, LangType.DateTime, LangType.Empty, LangType.Unknown -> true
    is LangType.Select, is LangType.Item, is LangType.PageOf -> true
    is LangType.ListOf -> element !is LangType.ListOf && element.isPrintable()
    is LangType.Items, is LangType.InstanceOf, is LangType.GroupOf, is LangType.TypeName, is LangType.Group -> false
}
internal fun LangType.isBooleanLike(): Boolean = this == LangType.Checkbox || this == LangType.Unknown
internal fun LangType.isTextLike(): Boolean = this == LangType.Text || this is LangType.Select || this == LangType.Unknown
internal fun LangType.isOrdered(): Boolean =
    this == LangType.Number || this == LangType.Date || this == LangType.DateTime || this == LangType.Unknown

/** The kind compatibility of `==`, `?:` and `if` branches: selects are text, dates and date-times compare. */
internal fun compatible(first: LangType, second: LangType): Boolean {
    if (first.isOpen || second.isOpen) return true
    fun base(type: LangType): Any = when (type) {
        is LangType.Select, LangType.Text -> LangType.Text
        LangType.DateTime, LangType.Date -> LangType.Date
        is LangType.Item, is LangType.PageOf, is LangType.InstanceOf -> LangType.Item::class
        else -> type::class
    }
    if (base(first) != base(second)) return false
    if (first is LangType.ListOf && second is LangType.ListOf) return compatible(first.element, second.element)
    return true
}

/**
 * The schema the checker and completion see: live types and their live properties, from a [TypeRegistry] (built once
 * per registry epoch, D4). [pageCounts] feeds completion ("6 pages"); [computedTypes] the inferred result types of
 * computed properties (D5.1, `ComputedTypes.infer`). [computedErrors]: computed properties whose formula has an error
 * or is on a cycle, with the message (reading one is "“grade” has a formula error"); [computedReads]: for each computed
 * property, the computed properties its formula reads (the cycle check of the formula being written, D5.3).
 */
class LangSchema(
    val registry: TypeRegistry,
    val pageCounts: Map<TypeId, Int> = emptyMap(),
    val computedTypes: Map<PropertyId, LangType> = emptyMap(),
    val computedErrors: Map<PropertyId, String> = emptyMap(),
    val computedReads: Map<PropertyId, Set<PropertyId>> = emptyMap(),
) {
    /**
     * The chain of computed properties from [from] that reads [to] (`[from, …, to]`), following [computedReads] but never
     * out of [to] itself; null if [from]'s formula doesn't (transitively) read [to].
     */
    fun computedPath(from: PropertyId, to: PropertyId): List<PropertyId>? {
        if (from == to) return listOf(from)
        val previous = HashMap<PropertyId, PropertyId>()
        val pending = ArrayDeque<PropertyId>()
        pending += from
        previous[from] = from
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            for (read in computedReads[next].orEmpty().sortedBy { it.value }) {
                if (read in previous) continue
                previous[read] = next
                if (read == to) {
                    val path = ArrayList<PropertyId>()
                    var step = to
                    while (step != from) {
                        path += step
                        step = previous.getValue(step)
                    }
                    path += from
                    return path.asReversed()
                }
                pending += read
            }
        }
        return null
    }

    private val liveTypesByName: Map<String, List<TypeDefinition>> =
        registry.allTypes.filter { !it.deleted }.sortedBy { it.id.value }.groupBy { it.name }

    /** Live types called [name] (exactly). Two means a clash only sync can produce (G12). */
    fun typesNamed(name: String): List<TypeDefinition> = liveTypesByName[name].orEmpty()

    /** Live types, by name. */
    val liveTypes: List<TypeDefinition> = registry.allTypes.filter { !it.deleted }.sortedWith(compareBy({ it.name }, { it.id.value }))

    fun typeName(typeId: TypeId): String = registry.type(typeId)?.name ?: "?"

    /** The live top-level properties of [typeId]: what `it.name` can read. */
    fun properties(typeId: TypeId): List<PropertyDefinition> = registry.liveProperties(typeId)

    /** The live subproperties of a Group property: what `it.group.name` can read. */
    fun subproperties(propertyId: PropertyId): List<PropertyDefinition> = registry.liveChildren(propertyId)

    fun property(propertyId: PropertyId): PropertyDefinition? = registry.property(propertyId)

    /** The language type of [property]'s values. */
    fun typeOf(property: PropertyDefinition): LangType =
        computedTypes[property.id] ?: typeOf(property.valueType, property.id)

    private fun typeOf(valueType: ValueType, propertyId: PropertyId): LangType = when (valueType) {
        ValueType.Text -> LangType.Text
        ValueType.Number -> LangType.Number
        ValueType.Checkbox -> LangType.Checkbox
        ValueType.Date -> LangType.Date
        ValueType.DateTime -> LangType.DateTime
        // A tag reads as its text, so `this.subjectTag in it.tags()` works (G21; `in` on tags ignores case).
        ValueType.Tag -> LangType.Text
        is ValueType.Select -> LangType.Select(propertyId, valueType.choices)
        is ValueType.ListOf -> LangType.ListOf(typeOf(valueType.element, propertyId))
        is ValueType.TypeRef -> LangType.InstanceOf(valueType.typeId)
        ValueType.Group -> LangType.GroupOf(propertyId)
        // Its formula's inferred result type is in computedTypes (D5.1); without one (no formula yet, an error) it is open.
        ValueType.Computed -> LangType.Unknown
    }
}

/** "Number", "Text", "List of Assessment pages", … (ui-code-field.md `typeLabel`). */
fun LangType.label(schema: LangSchema): String = when (this) {
    LangType.Number -> "Number"
    LangType.Text, is LangType.Select -> "Text"
    LangType.Checkbox -> "Checkbox"
    LangType.Date -> "Date"
    LangType.DateTime -> "Date and time"
    is LangType.ListOf -> "List of " + element.label(schema)
    is LangType.Items -> if (types.isEmpty()) "List of pages" else "List of ${types.names(schema).joinToString(", ")} pages"
    is LangType.Item -> if (types.isEmpty()) "Page" else "${types.names(schema).joinToString(" or ")} page"
    is LangType.PageOf -> if (types.isEmpty()) "Page" else "${types.names(schema).joinToString(" and ")} page"
    is LangType.InstanceOf -> schema.typeName(typeId)
    is LangType.GroupOf -> "Group"
    is LangType.TypeName -> "Type"
    is LangType.Group -> if (types.isEmpty()) "Group of pages" else "Group of ${types.names(schema).joinToString(", ")} pages"
    LangType.Empty -> "Empty"
    LangType.Unknown -> "Value"
}

internal fun Set<TypeId>.names(schema: LangSchema): List<String> = map(schema::typeName).sorted()
