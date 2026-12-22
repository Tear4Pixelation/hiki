package io.hiki.core.properties

import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValueKind
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.ordering.FractionalIndex

/** The live value rows of one page, indexed by path and parent (docs/properties.md §1.4). */
class PageValueTree(val pageId: PageId, rows: Collection<PropertyValueRow>) {
    private val liveByKey: Map<String, PropertyValueRow> =
        rows.filter { it.pageId == pageId && !it.deleted }.associateBy { it.path.storageKey }
    private val childrenByParentKey: Map<String, List<PropertyValueRow>> =
        liveByKey.values.groupBy { it.path.parent!!.storageKey }

    val liveRows: Collection<PropertyValueRow> get() = liveByKey.values

    /** The live row at [path], or null if missing or deleted. */
    fun live(path: ValuePath): PropertyValueRow? = liveByKey[path.storageKey]

    /** The live direct children of [path] ([ValuePath.ROOT] for top-level properties); list elements by position. */
    fun children(path: ValuePath): List<PropertyValueRow> =
        childrenByParentKey[path.storageKey].orEmpty().sortedWith(valueChildOrder)

    /**
     * Live rows that are not reachable as a well-formed tree (docs/properties.md §1.4, proposed): a parent that is
     * missing, deleted or not a container, an element outside a list, a field inside a list.
     */
    fun strays(): List<PropertyValueRow> = liveByKey.values.filter { row ->
        val parentPath = row.path.parent!!
        val segment = row.path.last!!
        val parentValue = if (parentPath.isRoot) null else (live(parentPath)?.value ?: return@filter true)
        when {
            parentPath.isRoot -> segment is PathSegment.Element
            parentValue == PropertyValue.ListValue -> segment !is PathSegment.Element
            parentValue == PropertyValue.Group || parentValue is PropertyValue.Instance -> segment is PathSegment.Element
            else -> true
        }
    }.sortedBy { it.path.storageKey }

}

/** The order of a node's children: by position (none first), then by path (list elements in display order). */
internal val valueChildOrder: Comparator<PropertyValueRow> =
    compareBy<PropertyValueRow, String?>(nullsFirst()) { it.position?.key }.thenBy { it.path.storageKey }

/** Why a container does not (yet) implement its type (docs/properties.md §1.5). [path] is the property's slot. */
sealed interface CompletenessIssue {
    val path: ValuePath
    val propertyId: PropertyId

    /** No live value: never set, or deleted. */
    data class Missing(override val path: ValuePath, override val propertyId: PropertyId) : CompletenessIssue

    /** Explicitly empty, but the property doesn't allow it. */
    data class EmptyNotAllowed(override val path: ValuePath, override val propertyId: PropertyId) : CompletenessIssue

    /** The stored value has another kind, also after a retype it didn't survive; the old value is still there. */
    data class KindMismatch(
        override val path: ValuePath,
        override val propertyId: PropertyId,
        val expected: ValueType,
        val actual: ValueKind,
    ) : CompletenessIssue
}

/**
 * The issues of the container at [containerPath] as an instance of [typeId] (empty = complete). Nested instances and
 * list elements are checked too; their issues carry their own paths. An incomplete embedded instance makes its
 * container incomplete (proposed).
 */
fun instanceIssues(tree: PageValueTree, containerPath: ValuePath, typeId: TypeId, registry: TypeRegistry): List<CompletenessIssue> {
    val issues = ArrayList<CompletenessIssue>()
    for (property in registry.liveProperties(typeId)) checkSlot(tree, containerPath, property, registry, issues)
    return issues
}

/**
 * Checks [property]'s slot in [containerPath]. A Group property (docs/properties.md §1.9, "groups are containers") is
 * never missing nor empty: whether its group row is stored, missing, deleted or a legacy explicit empty, its
 * subproperties (§1.8) are checked inside it, each required one that has no value is Missing with its full path. Only
 * a value of another kind at its slot (kept aside after a retype) is one KindMismatch, and its subproperties are then
 * not listed.
 */
private fun checkSlot(
    tree: PageValueTree,
    containerPath: ValuePath,
    property: PropertyDefinition,
    registry: TypeRegistry,
    issues: MutableList<CompletenessIssue>,
) {
    // A computed property is never missing nor incomplete (docs/databases.md D5.1): nothing is stored for it.
    if (property.isComputed) return
    val slot = containerPath.child(property.slotSegment)
    val row = tree.live(slot)
    if (property.isGroup) {
        if (row != null && row.value != PropertyValue.Group && row.value != PropertyValue.Empty) {
            issues += CompletenessIssue.KindMismatch(slot, property.id, property.valueType, row.value.valueKind)
        } else if (slot.depth < PropertyLimits.MAX_PATH_DEPTH) {
            for (child in registry.liveChildren(property.id)) checkSlot(tree, slot, child, registry, issues)
        }
        return
    }
    when {
        row == null -> issues += CompletenessIssue.Missing(slot, property.id)
        row.value == PropertyValue.Empty ->
            if (!property.allowsEmpty) issues += CompletenessIssue.EmptyNotAllowed(slot, property.id)
        else -> checkValue(tree, row, property.valueType, property.id, registry, issues)
    }
}

/** Adds [row]'s issues as a value of [valueType]; true if its own kind matched. */
private fun checkValue(
    tree: PageValueTree,
    row: PropertyValueRow,
    valueType: ValueType,
    propertyId: PropertyId,
    registry: TypeRegistry,
    issues: MutableList<CompletenessIssue>,
): Boolean {
    if (!kindMatches(row.value, valueType) || row.path.depth > PropertyLimits.MAX_PATH_DEPTH) {
        issues += CompletenessIssue.KindMismatch(row.path, propertyId, valueType, row.value.valueKind)
        return false
    }
    when (valueType) {
        is ValueType.TypeRef -> issues += instanceIssues(tree, row.path, valueType.typeId, registry)
        is ValueType.ListOf -> for (element in tree.children(row.path)) {
            if (element.path.last !is PathSegment.Element) continue
            checkValue(tree, element, valueType.element, propertyId, registry, issues)
        }
        else -> Unit
    }
    return true
}

/** A page's completeness per active type (docs/properties.md §1.5). */
data class TypeCompleteness(val typeId: TypeId, val issues: List<CompletenessIssue>) {
    val isComplete: Boolean get() = issues.isEmpty()
}

/** One property as a page shows it, at its top level or inside a group (docs/properties.md §1.4, §1.8). */
data class PropertyEntry(
    /** The slot: `[segment]` at the page root, the group's path + `segment` inside a group. */
    val path: ValuePath,
    val name: String,
    /** The properties this value implements; more than one only for merged shareable properties. Empty = ad-hoc. */
    val declaredBy: List<PropertyDefinition>,
    /**
     * The live value, null if missing. A Group property's group is never missing (§1.9): where its row is not stored
     * (missing, deleted, or a legacy explicit empty) this is a `group` row made up for it ([virtualGroup]), so the
     * entry reads as an existing, possibly empty container with its [children] resolved.
     */
    val row: PropertyValueRow?,
    /** Types to show as chips because another entry has the same name (`due [Book]`, `due [Task]`); else empty. */
    val chips: List<TypeId>,
    /** For a value kept after its property or type left the page: that property (shown as the page's own). */
    val detachedFrom: PropertyDefinition? = null,
    /**
     * Only where [row] is a live `group` (typed or own): its fields, resolved like the page's top level (§1.8). First
     * the subproperties the declaring Group properties define (merged where shareable, missing ones with a null row),
     * in property order, then the group's other fields: own ones (`n:`) and values of subproperties that no longer
     * apply (detached), in storage order. Empty for every other value, instances included.
     */
    val children: List<PropertyEntry> = emptyList(),
    /**
     * True if [row] is made up: a Group property's group whose header row is not stored (§1.9). Writing a value inside
     * it needs the header first: `planSetValue` adds it. [row]'s `version` is the stored row's (0 if there is none).
     */
    val virtualGroup: Boolean = false,
    /**
     * Only on a [computed] entry: a value stored at its slot anyway (an offline write ordered after the retype to
     * Computed, D5.1). Not shown and not a separate entry (G50, proposed 97 revised); kept so the retype rules can use
     * it: retyped away from Computed, the property reads it again (as any value at its slot).
     */
    val storedAtSlot: PropertyValueRow? = null,
) {
    val isAdHoc: Boolean get() = declaredBy.isEmpty()

    /**
     * A computed property (docs/databases.md D5.4): [row] is always null (nothing is stored; a value found at its slot
     * is [storedAtSlot], never a second entry with the same path, G50). Its value comes from `DatabaseEngine.observeComputed` at [path]; it is never
     * missing, empty or incomplete.
     */
    val computed: Boolean get() = declaredBy.firstOrNull()?.isComputed == true

    /**
     * The value type to show and edit this property as: the declared type of a typed property (the first, if merged),
     * else an own property's declaration (`value.declare`), else that of the property it was detached from; null if
     * none is known (an own value added without a type: use its kind).
     */
    val valueType: ValueType? get() = declaredBy.firstOrNull()?.valueType ?: row?.declaredType ?: detachedFrom?.valueType
}

/** Everything a page shows about its properties. */
data class PageProperties(
    val pageId: PageId,
    /** Active types: membership live and type not deleted, by name. */
    val activeTypes: List<TypeId>,
    /** Memberships whose type is deleted (inactive, docs/properties.md §4.3). */
    val inactiveTypes: List<TypeId>,
    val entries: List<PropertyEntry>,
    val completeness: Map<TypeId, TypeCompleteness>,
    val strays: List<PropertyValueRow>,
    /** The built-in tags (ui-properties.md B4), deduplicated, in order; never among [entries]. */
    val tags: List<String> = emptyList(),
) {
    val isComplete: Boolean get() = completeness.values.all { it.isComplete }
}

/**
 * Resolves a page's memberships and value rows against the [registry] (docs/properties.md §1.4, §1.5): the entries in
 * display order (declared properties of the active types first, merged where both are shareable, then the page's own
 * properties), chips for clashing names, completeness per active type, and stray rows.
 */
fun resolvePageProperties(
    pageId: PageId,
    memberships: Collection<TypeMembership>,
    rows: Collection<PropertyValueRow>,
    registry: TypeRegistry,
): PageProperties {
    val tree = PageValueTree(pageId, rows)
    val pageMemberships = memberships.filter { it.pageId == pageId && !it.deleted }
    val declared = pageMemberships.map { it.typeId }.distinct()
    val positions = pageMemberships.associate { it.typeId to it.position }
    // In the order the types were added (their positions); memberships without one first, by name (proposed).
    val activeTypes = declared.filter(registry::isActive).sortedWith(
        compareBy<TypeId, FractionalIndex?>(nullsFirst()) { positions[it] }.thenBy { registry.type(it)!!.name }.thenBy { it.value },
    )
    val inactiveTypes = declared.filterNot(registry::isActive).sortedBy { it.value }

    val virtualGroups = HashSet<String>()
    val withChips = entriesAt(tree, ValuePath.ROOT, activeTypes.flatMap { registry.liveProperties(it) }, registry, virtualGroups)
    val completeness = activeTypes.associateWith { TypeCompleteness(it, instanceIssues(tree, ValuePath.ROOT, it, registry)) }
    // The fields of a group whose header is not stored are the group's, not strays (§1.9).
    val strays = tree.strays().filterNot { row -> row.path.last !is PathSegment.Element && row.path.parent!!.storageKey in virtualGroups }
    return PageProperties(pageId, activeTypes, inactiveTypes, withChips, completeness, strays, tagsOf(tree))
}

/**
 * The entries of the node at [containerPath] (the page root or a group): first one per slot of the [declared]
 * properties applying there (merged where they read the same slot), then the node's other live fields (own, detached),
 * with chips for clashing names; a group's entry gets its own fields as [PropertyEntry.children] (§1.8). A Group
 * property's group whose header is not stored is made up ([PropertyEntry.virtualGroup], §1.9); its storage key goes
 * into [virtualGroups].
 */
private fun entriesAt(
    tree: PageValueTree,
    containerPath: ValuePath,
    declared: List<PropertyDefinition>,
    registry: TypeRegistry,
    virtualGroups: MutableSet<String>,
): List<PropertyEntry> {
    val claimed = LinkedHashMap<PathSegment, MutableList<PropertyDefinition>>()
    for (property in declared) claimed.getOrPut(property.slotSegment) { ArrayList() } += property
    val entries = ArrayList<PropertyEntry>()
    // A computed property's entry has no row (D5.4); a value stored at its slot (an offline write ordered after the
    // retype) is kept on the entry as storedAtSlot, not shown as a second entry with the same path (G50).
    for ((segment, properties) in claimed) {
        val path = containerPath.child(segment)
        if (properties.first().isComputed) {
            entries += PropertyEntry(path, properties.first().name, properties, row = null, chips = emptyList(), storedAtSlot = tree.live(path))
            continue
        }
        val stored = tree.live(path)
        val virtual = properties.any { it.isGroup } && (stored == null || stored.value == PropertyValue.Empty)
        val row = if (virtual) stored?.copy(value = PropertyValue.Group) ?: PropertyValueRow(tree.pageId, path, PropertyValue.Group) else stored
        if (virtual) virtualGroups += path.storageKey
        entries += PropertyEntry(path, properties.first().name, properties, row, chips = emptyList(), virtualGroup = virtual)
    }
    for (row in tree.children(containerPath)) {
        val segment = row.path.last!!
        if (segment in claimed || row.path == ReservedProperties.TAGS_PATH) continue
        entries += when (segment) {
            is PathSegment.Name -> PropertyEntry(row.path, segment.name, emptyList(), row, chips = emptyList())
            is PathSegment.Property -> {
                val property = registry.property(segment.propertyId)
                PropertyEntry(row.path, property?.name ?: segment.propertyId.value, emptyList(), row, emptyList(), detachedFrom = property)
            }
            is PathSegment.Shared ->
                PropertyEntry(row.path, segment.name, emptyList(), row, emptyList(), detachedFrom = registry.propertiesReading(segment).firstOrNull())
            is PathSegment.Element -> continue // a stray, reported by the caller
        }
    }
    val clashingNames = entries.groupBy { it.name }.filterValues { it.size > 1 }.keys
    return entries.map { entry ->
        val withChips = if (entry.name in clashingNames) entry.copy(chips = entry.declaredBy.map { it.typeId }.distinct()) else entry
        val row = entry.row
        if (row == null || row.value != PropertyValue.Group || row.path.depth >= PropertyLimits.MAX_PATH_DEPTH) return@map withChips
        val subproperties = entry.declaredBy.flatMap { registry.liveChildren(it.id) }
        withChips.copy(children = entriesAt(tree, row.path, subproperties, registry, virtualGroups))
    }
}

/**
 * The own (ad-hoc) value at [containerPath] that the shareable [property] would adopt (docs/properties.md §1.4): the
 * property's slot is empty and an own property of the same name holds a value of the declared kind (for a list, every
 * element too). Null if there is none. The pure twin of `property.adoptValues` in apply.
 */
fun adoptableOwnValue(tree: PageValueTree, containerPath: ValuePath, property: PropertyDefinition): PropertyValueRow? {
    if (property.deleted || !property.shareable) return null
    if (tree.live(containerPath.child(property.slotSegment)) != null) return null
    val own = tree.live(containerPath.child(PathSegment.Name(property.name))) ?: return null
    if (!ownValueFits(own, property.valueType)) return null
    val valueType = property.valueType
    if (valueType is ValueType.ListOf) {
        val fits = tree.children(own.path).all { it.path.last is PathSegment.Element && kindMatches(it.value, valueType.element) }
        if (!fits) return null
    }
    return own
}

/**
 * Whether an own value's kind matches [valueType] for sharing: its value has that kind, or it is explicitly empty and
 * was declared with exactly that type (an empty own `pages: Number`). List elements are checked by the callers.
 */
fun ownValueFits(own: PropertyValueRow, valueType: ValueType): Boolean =
    if (own.value == PropertyValue.Empty) own.declaredType == valueType else kindMatches(own.value, valueType)

/**
 * The rows a fresh instance of [typeId] at [containerPath] gets from the defaults (docs/properties.md §1.7): each
 * property with a default; an `instance(U)` default also gets `U`'s defaults, recursively. A Group property's group is
 * always there (§1.9), so its subproperties' defaults fill in whatever its own default: its `group` header row is
 * written when one of them has a default (or its default is `group`), never an explicit empty. [propertiesOf] returns
 * a type's live properties; subproperties among them are used below their parents (pass only top-level ones to leave
 * them out).
 */
suspend fun defaultRows(
    typeId: TypeId,
    containerPath: ValuePath,
    propertiesOf: suspend (TypeId) -> List<PropertyDefinition>,
): List<Pair<ValuePath, PropertyValue>> {
    val result = ArrayList<Pair<ValuePath, PropertyValue>>()
    collectDefaults(propertiesOf(typeId), parentId = null, containerPath, propertiesOf, result)
    return result
}

/** [defaultRows] for a registry: every property that applies, subproperties included. */
suspend fun defaultRows(typeId: TypeId, containerPath: ValuePath, registry: TypeRegistry): List<Pair<ValuePath, PropertyValue>> =
    defaultRows(typeId, containerPath) { registry.liveDefinitions(it) }

/**
 * The rows that come with writing [value] into [property]'s slot at [slot] (not the slot itself): an instance's
 * type's defaults, or a group's subproperties' defaults (docs/properties.md §1.7, §1.8). [propertiesOf] as in
 * [defaultRows].
 */
suspend fun nestedDefaultRows(
    property: PropertyDefinition,
    value: PropertyValue,
    slot: ValuePath,
    propertiesOf: suspend (TypeId) -> List<PropertyDefinition>,
): List<Pair<ValuePath, PropertyValue>> {
    val result = ArrayList<Pair<ValuePath, PropertyValue>>()
    when {
        slot.depth >= PropertyLimits.MAX_PATH_DEPTH -> Unit
        value is PropertyValue.Instance -> collectDefaults(propertiesOf(value.typeId), parentId = null, slot, propertiesOf, result)
        value == PropertyValue.Group && property.valueType == ValueType.Group ->
            collectDefaults(propertiesOf(property.typeId), parentId = property.id, slot, propertiesOf, result)
    }
    return result
}

/** The defaults of the properties in [properties] whose parent is [parentId], at [path], and what comes with them. */
private suspend fun collectDefaults(
    properties: List<PropertyDefinition>,
    parentId: PropertyId?,
    path: ValuePath,
    propertiesOf: suspend (TypeId) -> List<PropertyDefinition>,
    result: MutableList<Pair<ValuePath, PropertyValue>>,
) {
    if (path.depth >= PropertyLimits.MAX_PATH_DEPTH) return
    for (property in properties.filter { it.parentId == parentId }.sortedWith(propertyOrder)) {
        // A computed property has no default (D5.1; a default reaching it by a race is ignored).
        if (property.isComputed) continue
        val slot = path.child(property.slotSegment)
        if (property.isGroup) {
            val nested = ArrayList<Pair<ValuePath, PropertyValue>>()
            collectDefaults(properties, property.id, slot, propertiesOf, nested)
            if (nested.isNotEmpty() || property.defaultValue == PropertyValue.Group) {
                result += slot to PropertyValue.Group
                result += nested
            }
            continue
        }
        val default = property.defaultValue ?: continue
        result += slot to default
        if (default is PropertyValue.Instance) collectDefaults(propertiesOf(default.typeId), null, slot, propertiesOf, result)
    }
}
