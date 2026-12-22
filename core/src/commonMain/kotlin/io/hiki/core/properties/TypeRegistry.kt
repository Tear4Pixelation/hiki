package io.hiki.core.properties

import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.model.embeddedTypeIds

/**
 * All types and property definitions in memory (they are few), for the pure functions that interpret a page's values
 * (docs/properties.md §1.5–§1.7). Includes deleted rows; the accessors say which they return.
 */
class TypeRegistry(types: Collection<TypeDefinition>, properties: Collection<PropertyDefinition>) {
    private val typesById: Map<TypeId, TypeDefinition> = types.associateBy { it.id }
    private val propertiesById: Map<PropertyId, PropertyDefinition> = properties.associateBy { it.id }
    private val propertiesByType: Map<TypeId, List<PropertyDefinition>> =
        properties.groupBy { it.typeId }.mapValues { (_, list) -> list.sortedWith(propertyOrder) }
    private val childrenByParent: Map<PropertyId, List<PropertyDefinition>> =
        properties.filter { it.parentId != null }.groupBy { it.parentId!! }.mapValues { (_, list) -> list.sortedWith(propertyOrder) }

    val allTypes: Collection<TypeDefinition> get() = typesById.values

    val allProperties: Collection<PropertyDefinition> get() = propertiesById.values

    /** Including deleted types. */
    fun type(typeId: TypeId): TypeDefinition? = typesById[typeId]

    /** Including deleted properties. */
    fun property(propertyId: PropertyId): PropertyDefinition? = propertiesById[propertyId]

    /** A type exists and is not deleted. Memberships of inactive types count for nothing (docs/properties.md §4.3). */
    fun isActive(typeId: TypeId): Boolean = typesById[typeId]?.deleted == false

    /**
     * The non-deleted **top-level** properties of [typeId], in their order. The one place to add supertypes later
     * (§1.1). Subproperties of Group properties are not among them: see [liveChildren] and [liveDefinitions].
     */
    fun liveProperties(typeId: TypeId): List<PropertyDefinition> =
        propertiesByType[typeId].orEmpty().filter { !it.deleted && it.parentId == null }

    /**
     * The non-deleted subproperties of [propertyId] in their order (docs/properties.md §1.8), if it declares `group`;
     * empty otherwise (children of a property retyped away from Group are dormant). Does not check that [propertyId]
     * itself is live: callers walk down from live properties.
     */
    fun liveChildren(propertyId: PropertyId): List<PropertyDefinition> {
        val parent = propertiesById[propertyId] ?: return emptyList()
        if (parent.valueType != ValueType.Group) return emptyList()
        return childrenByParent[propertyId].orEmpty().filter { !it.deleted }
    }

    /**
     * Every property of [typeId] that applies: the live top-level ones and, below each live Group property, its live
     * subproperties, recursively; in **tree order** (a property, then its subproperties, then its next sibling). The
     * order of the collapsed preview and the type editor's list.
     */
    fun liveDefinitions(typeId: TypeId): List<PropertyDefinition> {
        val result = ArrayList<PropertyDefinition>()
        fun collect(properties: List<PropertyDefinition>, depth: Int) {
            if (depth > PropertyLimits.MAX_PROPERTY_NESTING) return
            for (property in properties) {
                result += property
                collect(liveChildren(property.id), depth + 1)
            }
        }
        collect(liveProperties(typeId), 1)
        return result
    }

    /** [propertyId] and its ancestors, outermost first; empty if unknown. Bounded, so corrupt data cannot loop. */
    fun propertyChain(propertyId: PropertyId): List<PropertyDefinition> {
        val chain = ArrayList<PropertyDefinition>()
        var current = propertiesById[propertyId]
        while (current != null && chain.size <= PropertyLimits.MAX_PROPERTY_NESTING) {
            chain += current
            current = current.parentId?.let { propertiesById[it] }
        }
        return chain.asReversed()
    }

    /**
     * Whether [propertyId] applies: it and every ancestor are not deleted, and every ancestor declares `group`
     * (docs/properties.md §1.8). A subproperty that does not apply is dormant: kept, but not shown or required.
     */
    fun isApplying(propertyId: PropertyId): Boolean {
        val chain = propertyChain(propertyId)
        if (chain.isEmpty() || chain.first().parentId != null) return false
        return chain.all { !it.deleted } && chain.dropLast(1).all { it.valueType == ValueType.Group }
    }

    /**
     * Where [propertyId]'s value lives inside a container of its type: its ancestors' slot segments, then its own
     * (`[p:<ka>, p:<num>]`). Null if the chain is broken (an ancestor is unknown).
     */
    fun slotPathOf(propertyId: PropertyId): ValuePath? {
        val chain = propertyChain(propertyId)
        if (chain.isEmpty() || chain.first().parentId != null) return null
        return ValuePath(chain.map { it.slotSegment })
    }

    /** The property's name with its ancestors' names: `ka.num` for `num` inside `ka`, `title` for a top-level one. */
    fun dottedName(propertyId: PropertyId): String = propertyChain(propertyId).joinToString(".") { it.name }

    /**
     * What the collapsed preview calls the property (docs/properties.md §1.8): its preview name if set, else its name,
     * with its ancestors' names for a subproperty (`ka.num`, proposed).
     */
    fun previewLabel(propertyId: PropertyId): String =
        propertiesById[propertyId]?.previewName ?: dottedName(propertyId)

    /**
     * The subproperties that apply below [propertyId] (whatever its own state): its live children if it declares
     * `group`, theirs below each live Group child, and so on; in tree order. What goes with it when it is deleted.
     */
    fun descendants(propertyId: PropertyId): List<PropertyDefinition> {
        val result = ArrayList<PropertyDefinition>()
        fun collect(parentId: PropertyId, depth: Int) {
            if (depth > PropertyLimits.MAX_PROPERTY_NESTING) return
            for (child in liveChildren(parentId)) {
                result += child
                collect(child.id, depth + 1)
            }
        }
        collect(propertyId, 1)
        return result
    }

    /** The live properties (of any type, deleted types included) whose slot is [segment], in a stable order. */
    fun propertiesReading(segment: PathSegment): List<PropertyDefinition> =
        propertiesById.values.filter { !it.deleted && it.slotSegment == segment }.sortedWith(propertyOrder)

    /**
     * For each type, the types it embeds directly through non-deleted properties (lists included, links excluded),
     * subproperties included (dormant ones too, as the cycle check in apply counts them).
     */
    fun embeddingGraph(): Map<TypeId, Set<TypeId>> = typesById.keys.associateWith { typeId ->
        propertiesByType[typeId].orEmpty().filter { !it.deleted }.flatMapTo(LinkedHashSet()) { it.valueType.embeddedTypeIds() }
    }

    /** Every type an instance of [typeId] can contain at some depth ("which types contain which", §1.6). */
    fun embeddedTransitively(typeId: TypeId): Set<TypeId> {
        val graph = embeddingGraph()
        val reached = LinkedHashSet<TypeId>()
        val pending = ArrayDeque(graph[typeId].orEmpty())
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            if (reached.add(next)) pending.addAll(graph[next].orEmpty())
        }
        return reached
    }

    /** The types whose instances can (at some depth) contain an instance of [typeId]. */
    fun typesContaining(typeId: TypeId): Set<TypeId> =
        typesById.keys.filterTo(LinkedHashSet()) { typeId in embeddedTransitively(it) }

    /** Whether giving [ownerTypeId] a property of the types in [embedded] would close an embedding cycle. */
    fun wouldCloseCycle(ownerTypeId: TypeId, embedded: Set<TypeId>): Boolean =
        ownerTypeId in embedded || embedded.any { ownerTypeId in embeddedTransitively(it) }

    /**
     * Name clashes the UI should show (duplicates are allowed, docs/properties.md §3). Properties clash with their
     * siblings (same type, same parent); keyed by the dotted name (`ka.num`).
     */
    fun nameClashes(): NameClashes {
        val typeClashes = typesById.values.filter { !it.deleted }.groupBy { it.name }
            .filterValues { it.size > 1 }.mapValues { (_, clashing) -> clashing.map { it.id } }
        val propertyClashes = typesById.keys.associateWith { typeId ->
            liveDefinitions(typeId).groupBy { dottedName(it.id) }.filterValues { it.size > 1 }.mapValues { (_, clashing) -> clashing.map { it.id } }
        }.filterValues { it.isNotEmpty() }
        return NameClashes(typeClashes, propertyClashes)
    }

    /** True if no live type is called [name] (case-insensitive), for UIs that validate before emitting. */
    fun isTypeNameAvailable(name: String, exceptTypeId: TypeId? = null): Boolean =
        typesById.values.none { !it.deleted && it.id != exceptTypeId && it.name.equals(name.trim(), ignoreCase = true) }

    /**
     * True if [typeId] has no live property called [name] (case-insensitive) among the siblings: its top-level
     * properties, or with [parentId] that Group property's subproperties.
     */
    fun isPropertyNameAvailable(typeId: TypeId, name: String, exceptPropertyId: PropertyId? = null, parentId: PropertyId? = null): Boolean {
        val siblings = if (parentId == null) liveProperties(typeId) else childrenByParent[parentId].orEmpty().filter { !it.deleted }
        return siblings.none { it.id != exceptPropertyId && it.name.equals(name.trim(), ignoreCase = true) }
    }
}

/** Live types sharing a name, and per type its live properties sharing a name. */
data class NameClashes(
    val typesByName: Map<String, List<TypeId>>,
    val propertiesByType: Map<TypeId, Map<String, List<PropertyId>>>,
) {
    val isEmpty: Boolean get() = typesByName.isEmpty() && propertiesByType.isEmpty()
}

/** A type's properties in display order: by position, ties by id. */
val propertyOrder: Comparator<PropertyDefinition> = compareBy<PropertyDefinition> { it.position }.thenBy { it.id.value }
