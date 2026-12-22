package io.hiki.core.properties

import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.model.embeddedTypeIds
import io.hiki.core.operations.TreeReader
import io.hiki.core.ordering.FractionalIndex

/**
 * A place that holds property values: a page root, an `instance` row (docs/properties.md §1.5), or, for subproperties,
 * the group of their parent property (§1.8). [pageLevel] is true for the page root and for groups reached from it
 * through Group properties only (not inside an embedded instance): the places whose values a page's preview shows.
 *
 * A Group property's group is always there (§1.9, "groups are containers"), stored or not: [missingHeaders] are the
 * group header rows on the way to (and including) [path] that are not stored as a live `group` (missing, deleted, or a
 * legacy explicit empty), outermost first. Whoever writes into such a container writes them first.
 */
data class Container(
    val pageId: PageId,
    val path: ValuePath,
    val pageLevel: Boolean = path.isRoot,
    val missingHeaders: List<ValuePath> = emptyList(),
)

private val containerOrder: Comparator<Container> = compareBy<Container> { it.pageId.value }.thenBy { it.path.storageKey }

/**
 * Every container claimed by [typeId]: pages with a live membership and live `instance(typeId)` rows. Empty if the
 * type is missing or deleted (its memberships are inactive). Sorted, so bulk changes write in a stable order.
 */
suspend fun claimedContainers(reader: TreeReader, typeId: TypeId): List<Container> {
    if (reader.type(typeId)?.deleted != false) return emptyList()
    val pages = reader.activeMembershipsOfType(typeId).map { Container(it.pageId, ValuePath.ROOT) }
    val instances = reader.liveInstancesOf(typeId).map { Container(it.pageId, it.path) }
    return (pages + instances).distinct().sortedWith(containerOrder)
}

/**
 * Every container [property]'s slot lives in (docs/properties.md §1.8): for a top-level property the containers its type
 * claims ([claimedContainers]); for a subproperty, its parent's group in each of the parent's containers, recursively.
 * The group is there whether or not its header row is stored (§1.9): a missing, deleted or legacy-empty header is a
 * container too, listed in [Container.missingHeaders]; only a value of another kind at the parent's slot (kept aside
 * after a retype) is not a container. Empty while the property is dormant (an ancestor deleted or not declaring
 * `group`). Does not look at [property]'s own `deleted` flag, as [claimedContainers] does not.
 */
suspend fun propertyContainers(reader: TreeReader, property: PropertyDefinition): List<Container> =
    propertyContainers(reader, property, depth = 1)

private suspend fun propertyContainers(reader: TreeReader, property: PropertyDefinition, depth: Int): List<Container> {
    val parentId = property.parentId ?: return claimedContainers(reader, property.typeId)
    if (depth > PropertyLimits.MAX_PROPERTY_NESTING) return emptyList()
    val parent = reader.property(parentId) ?: return emptyList()
    if (parent.deleted || parent.valueType != ValueType.Group || parent.typeId != property.typeId) return emptyList()
    return propertyContainers(reader, parent, depth + 1).mapNotNull { container ->
        val slot = container.path.child(parent.slotSegment)
        if (slot.depth >= PropertyLimits.MAX_PATH_DEPTH) return@mapNotNull null
        val row = reader.value(container.pageId, slot)
        when {
            row != null && !row.deleted && row.value == PropertyValue.Group ->
                Container(container.pageId, slot, container.pageLevel, container.missingHeaders)
            isAbsentGroupHeader(row) -> Container(container.pageId, slot, container.pageLevel, container.missingHeaders + slot)
            else -> null
        }
    }
}

/**
 * True if [row], found at a Group property's slot, stands for a group that is there but not stored (§1.9): no row, a
 * tombstone, or a legacy explicit empty (written before groups became containers; the migration and apply turn them
 * into `group`, readers stay tolerant).
 */
fun isAbsentGroupHeader(row: PropertyValueRow?): Boolean = row == null || row.deleted || row.value == PropertyValue.Empty

/**
 * The slot rows `property.deleteValues` deletes, each with its live subtree (docs/properties.md §2.3): per container
 * of [property] ([propertyContainers]), the property's live slot row, unless another live property still reads that
 * slot there (a shared value stays). Shared by apply and the remove dialog's dry run ([previewRemoveProperty]).
 */
suspend fun deletableValueRoots(reader: TreeReader, property: PropertyDefinition): List<PropertyValueRow> {
    val roots = ArrayList<PropertyValueRow>()
    for (container in propertyContainers(reader, property)) {
        val root = reader.value(container.pageId, container.path.child(property.slotSegment)) ?: continue
        if (root.deleted) continue
        // Only a shared slot (`s:`) can be read by another property; an id slot (`p:<id>`) only by this one.
        if (property.shareable && slotReaders(reader, container, property.slotSegment).any { it.id != property.id }) continue
        roots += root
    }
    return roots
}

/**
 * Whether giving [ownerTypeId] a property of [valueType] would close an embedding cycle (docs/properties.md §3): some
 * type [valueType] embeds reaches [ownerTypeId] through non-deleted properties (of deleted types too, so a later
 * restore cannot close one). Bounded by the number of types.
 */
suspend fun closesEmbeddingCycle(reader: TreeReader, ownerTypeId: TypeId, valueType: ValueType): Boolean {
    val visited = HashSet<TypeId>()
    val pending = ArrayDeque(valueType.embeddedTypeIds())
    while (pending.isNotEmpty()) {
        val next = pending.removeFirst()
        if (next == ownerTypeId) return true
        if (!visited.add(next)) continue
        for (property in reader.propertiesOfType(next)) {
            if (!property.deleted) pending.addAll(property.valueType.embeddedTypeIds())
        }
    }
    return false
}

/** One value a retype touches (docs/properties.md §2.3). [targetPath] is where it ends up (differs after a share-key change). */
sealed interface ConversionEntry {
    val pageId: PageId
    val path: ValuePath
    val oldValue: PropertyValue
    val targetPath: ValuePath

    data class Converts(
        override val pageId: PageId,
        override val path: ValuePath,
        override val oldValue: PropertyValue,
        val newValue: PropertyValue,
        override val targetPath: ValuePath = path,
    ) : ConversionEntry

    /**
     * Stays as it is: its page becomes incomplete, the old value is kept. After a share-key change it is also kept
     * (at [targetPath] with its old kind, or where it was if the property's new slot is already taken there).
     */
    data class Fails(
        override val pageId: PageId,
        override val path: ValuePath,
        override val oldValue: PropertyValue,
        override val targetPath: ValuePath = path,
    ) : ConversionEntry
}

/** The retype dry run: shown in the retype flow before anything is applied. */
data class ConversionPreview(val converts: List<ConversionEntry.Converts>, val fails: List<ConversionEntry.Fails>) {
    val failingPages: Set<PageId> get() = fails.mapTo(LinkedHashSet()) { it.pageId }
}

/** One row a conversion writes: the new state of the row at [path] ([deleted] for a moved-away source). */
data class PlannedValueWrite(
    val pageId: PageId,
    val path: ValuePath,
    val value: PropertyValue,
    val deleted: Boolean,
    val position: FractionalIndex?,
)

/** Everything a conversion does: [preview] for the user, [writes] for apply. Both come from one computation. */
data class ConversionPlan(val preview: ConversionPreview, val writes: List<PlannedValueWrite>)

/**
 * The live properties that read [segment] at [container]: at a page root the top-level properties of the page's active
 * types, inside an instance its type's, inside a `group` the subproperties of the Group properties reading that group
 * (docs/properties.md §1.8). More than one means the value is shared (§1.4).
 */
suspend fun slotReaders(reader: TreeReader, container: Container, segment: PathSegment): List<PropertyDefinition> =
    containerProperties(reader, container.pageId, container.path, depth = 0).filter { it.slotSegment == segment }

/** The live properties that apply directly inside the node at [path] of [pageId] (see [slotReaders]). */
private suspend fun containerProperties(reader: TreeReader, pageId: PageId, path: ValuePath, depth: Int): List<PropertyDefinition> {
    if (path.isRoot) {
        return reader.membershipsOfPage(pageId).filter { !it.deleted }.map { it.typeId }.distinct()
            .filter { reader.type(it)?.deleted == false }
            .flatMap { typeId -> reader.propertiesOfType(typeId).filter { !it.deleted && it.parentId == null } }
    }
    val row = reader.value(pageId, path)
    val value = row?.value
    return when {
        row != null && !row.deleted && value is PropertyValue.Instance ->
            reader.propertiesOfType(value.typeId).filter { !it.deleted && it.parentId == null }
        // A stored group, or a Group property's group whose header is not stored (§1.9).
        (row != null && !row.deleted && value == PropertyValue.Group) || isAbsentGroupHeader(row) -> {
            if (depth >= PropertyLimits.MAX_PATH_DEPTH) return emptyList()
            val segment = path.last!!
            containerProperties(reader, pageId, path.parent!!, depth + 1)
                .filter { it.slotSegment == segment && it.valueType == ValueType.Group }
                .flatMap { parent -> reader.propertiesOfType(parent.typeId).filter { !it.deleted && it.parentId == parent.id } }
        }
        else -> emptyList()
    }
}

/** One value a conversion to Group finds (docs/properties.md §1.9): a live value of the old type that is not a group. */
data class GroupConversionValue(
    val pageId: PageId,
    /** Where the value is now (the property's slot as its old type). */
    val path: ValuePath,
    val oldValue: PropertyValue,
    /** The group's path once converted; "Move into a subproperty" puts the value at this path + the subproperty's slot. */
    val groupPath: ValuePath,
    /**
     * False if "Move into a subproperty" cannot move it: the property's new (shared) slot already holds a value of
     * another kind, or the subproperty already has a value there. It then stays where it is, its page incomplete.
     */
    val canMove: Boolean,
    /**
     * Another property still reads it (a shareable property's old key, shared with another type): moving **copies** it
     * (the other property keeps its value), deleting leaves it to the other property.
     */
    val shared: Boolean,
)

/**
 * The dry run of converting a property to Group, for the retype dialog (VISION.md §3, "Converting a property to
 * Group"): every live value of the old type that is not a group already. Per option of [ToGroupValues]:
 * - **move into a subproperty**: each value with [GroupConversionValue.canMove] moves (or is copied, if
 *   [GroupConversionValue.shared]) into the new subproperty; the others stay where they are (incomplete);
 * - **keep aside**: every value stays unconverted; its page is incomplete (today's retype behaviour);
 * - **delete**: every value is deleted, except [GroupConversionValue.shared] ones, which stay with the other property.
 *
 * Values that are groups already (kept from an earlier Group → other retype) are not listed: they simply become the
 * group again, with their subproperties' values. Empty: nothing to decide (no dialog).
 */
data class GroupConversionPreview(val values: List<GroupConversionValue>) {
    val pages: Set<PageId> get() = values.mapTo(LinkedHashSet()) { it.pageId }
    val isEmpty: Boolean get() = values.isEmpty()
}

/** Everything a conversion to Group does: [preview] for the dialog, [writes] for apply. Both from one computation. */
data class NestingPlan(val preview: GroupConversionPreview, val writes: List<PlannedValueWrite>)

/**
 * The conversion of [property]'s values to Group (`property.nestValues`, docs/properties.md §1.9), read-only. Per
 * container of the property, the live value at the slot it read as [fromType]:
 * - a `group` already: stays the group (moved to the new key if the property is shareable and the key changes);
 * - otherwise, with [childSegment] (move into the subproperty with that slot): the value and its own rows (a list's
 *   elements, an instance's fields) move to `<group>/<childSegment>`, and a `group` header is written at the
 *   property's slot (over the old value where the slot does not change). Copied instead of moved where another property
 *   still reads the old key. Nothing moves where the subproperty already has a value or the new key holds another kind;
 * - without [childSegment] (delete): the value and its own rows are deleted, unless another property still reads them.
 *
 * Group children kept below a scalar from an earlier group (stray rows) are not the value's own rows; they stay and
 * belong to the group again. `property.nestValues` in apply writes exactly [NestingPlan.writes].
 */
suspend fun planNesting(
    reader: TreeReader,
    property: PropertyDefinition,
    fromType: ValueType,
    childSegment: PathSegment?,
): NestingPlan {
    val values = ArrayList<GroupConversionValue>()
    val writes = ArrayList<PlannedValueWrite>()
    val sourceSegment = property.slotSegmentFor(fromType)
    val headerSegment = property.slotSegmentFor(ValueType.Group)
    for (container in propertyContainers(reader, property)) {
        val source = container.path.child(sourceSegment)
        if (source.depth >= PropertyLimits.MAX_PATH_DEPTH) continue
        val row = reader.value(container.pageId, source) ?: continue
        if (row.deleted) continue
        val header = container.path.child(headerSegment)
        val headerRow = if (header == source) row else reader.value(container.pageId, header)
        val headerFree = header == source || isAbsentGroupHeader(headerRow)
        val shared = header != source && slotReaders(reader, container, sourceSegment).any { it.id != property.id }
        if (row.value == PropertyValue.Group) {
            // Already a group: it is the group again. A shareable property's group moves to the new key if free.
            if (header != source && headerFree) {
                val subtree = liveSubtreeOf(reader, row.pageId, source)
                moveRows(subtree, source, header, copy = shared, writes)
            }
            continue
        }
        val ownRows = ownRowsOf(reader, row)
        if (childSegment == null) {
            values += GroupConversionValue(row.pageId, source, row.value, header, canMove = true, shared = shared)
            if (!shared) for (own in ownRows) writes += PlannedValueWrite(own.pageId, own.path, own.value, deleted = true, own.position)
            continue
        }
        val target = header.child(childSegment)
        val targetTaken = target.depth > PropertyLimits.MAX_PATH_DEPTH ||
            reader.value(container.pageId, target)?.deleted == false ||
            (headerRow != null && !headerRow.deleted && header != source && headerRow.value != PropertyValue.Group && headerRow.value != PropertyValue.Empty)
        values += GroupConversionValue(row.pageId, source, row.value, header, canMove = !targetTaken, shared = shared)
        if (targetTaken) continue
        for (own in ownRows) {
            writes += PlannedValueWrite(own.pageId, source.replacePrefixOf(own.path, target), own.value, deleted = false, own.position)
        }
        if (header == source) {
            // The old value's row becomes the group header; its own rows below it moved into the subproperty.
            writes += PlannedValueWrite(row.pageId, header, PropertyValue.Group, deleted = false, position = null)
            for (own in ownRows) if (own.path != source) writes += PlannedValueWrite(own.pageId, own.path, own.value, deleted = true, own.position)
        } else {
            if (headerRow == null || headerRow.deleted || headerRow.value != PropertyValue.Group) {
                writes += PlannedValueWrite(row.pageId, header, PropertyValue.Group, deleted = false, position = null)
            }
            if (!shared) for (own in ownRows) writes += PlannedValueWrite(own.pageId, own.path, own.value, deleted = true, own.position)
        }
    }
    return NestingPlan(GroupConversionPreview(values), writes)
}

/**
 * The rows that make up [root]'s value (not stray children below it): an instance's whole live subtree (its fields), a
 * list and its elements (with what is inside them), or just [root] for a scalar or an explicit empty.
 */
private suspend fun ownRowsOf(reader: TreeReader, root: PropertyValueRow): List<PropertyValueRow> = when (root.value) {
    is PropertyValue.Instance -> liveSubtreeOf(reader, root.pageId, root.path)
    PropertyValue.ListValue -> liveSubtreeOf(reader, root.pageId, root.path).filter { row ->
        row.path == root.path || row.path.segments[root.path.depth] is PathSegment.Element
    }
    else -> listOf(root)
}

/** The live rows at [path] and below, parents first. */
private suspend fun liveSubtreeOf(reader: TreeReader, pageId: PageId, path: ValuePath): List<PropertyValueRow> =
    reader.valuesOfPage(pageId).filter { !it.deleted && path.isPrefixOf(it.path) }.sortedBy { it.path.storageKey }

/** Writes [rows] (a subtree under [from]) at the same places under [to]; tombstones the originals unless [copy]. */
private fun moveRows(rows: List<PropertyValueRow>, from: ValuePath, to: ValuePath, copy: Boolean, writes: MutableList<PlannedValueWrite>) {
    for (row in rows) writes += PlannedValueWrite(row.pageId, from.replacePrefixOf(row.path, to), row.value, deleted = false, row.position)
    if (!copy) for (row in rows) writes += PlannedValueWrite(row.pageId, row.path, row.value, deleted = true, row.position)
}

/**
 * What converting [propertyId]'s values from [fromType] to [toType] would do, without writing anything (user decision
 * 2026-11-14). `property.convertValues` in apply calls this same function and writes exactly its result, so preview
 * and result cannot diverge on the same state. Values that already fit, and explicit empties, are not listed.
 */
suspend fun previewConversion(reader: TreeReader, propertyId: PropertyId, fromType: ValueType, toType: ValueType): ConversionPreview =
    planConversion(reader, propertyId, fromType, toType).preview

/**
 * The conversion of a retype (docs/properties.md §2.3). A non-shareable property, or a shareable one whose share key
 * does not change, is converted in place. A shareable property whose share key changes (`due: Text` → `due: Date`)
 * also moves to its new slot: it stops sharing with properties that keep the old type. Where another property still
 * reads the old slot the value is **copied** (converted) so that property keeps its own; otherwise it is **moved**.
 * Where the new slot already holds a value (the property now shares with another one), nothing moves and the old
 * value stays where it is (reported as [ConversionEntry.Fails]); nothing is lost and nothing is attached to the wrong
 * property.
 */
suspend fun planConversion(reader: TreeReader, propertyId: PropertyId, fromType: ValueType, toType: ValueType): ConversionPlan {
    val property = reader.property(propertyId) ?: return ConversionPlan(ConversionPreview(emptyList(), emptyList()), emptyList())
    val converts = ArrayList<ConversionEntry.Converts>()
    val fails = ArrayList<ConversionEntry.Fails>()
    val writes = ArrayList<PlannedValueWrite>()
    val sourceSegment = property.slotSegmentFor(fromType)
    val targetSegment = property.slotSegmentFor(toType)
    for (container in propertyContainers(reader, property)) {
        val source = container.path.child(sourceSegment)
        val row = reader.value(container.pageId, source) ?: continue
        if (row.deleted) continue
        if (sourceSegment == targetSegment) {
            for ((element, conversion) in convertedRows(reader, row, fromType, toType)) {
                when (conversion) {
                    is Conversion.Converted -> {
                        converts += ConversionEntry.Converts(element.pageId, element.path, element.value, conversion.value)
                        writes += PlannedValueWrite(element.pageId, element.path, conversion.value, deleted = false, element.position)
                    }
                    Conversion.NotConvertible -> fails += ConversionEntry.Fails(element.pageId, element.path, element.value)
                    Conversion.Unchanged -> Unit
                }
            }
            continue
        }
        val target = container.path.child(targetSegment)
        if (reader.value(container.pageId, target)?.deleted == false) {
            fails += ConversionEntry.Fails(row.pageId, row.path, row.value)
            continue
        }
        val copy = slotReaders(reader, container, sourceSegment).any { it.id != property.id }
        val conversions = convertedRows(reader, row, fromType, toType).associate { (converted, conversion) -> converted.path to conversion }
        val subtree = reader.valuesOfPage(container.pageId).filter { !it.deleted && source.isPrefixOf(it.path) }.sortedBy { it.path.storageKey }
        for (moving in subtree) {
            val targetPath = source.replacePrefixOf(moving.path, target)
            val newValue = when (val conversion = conversions[moving.path]) {
                is Conversion.Converted -> {
                    converts += ConversionEntry.Converts(moving.pageId, moving.path, moving.value, conversion.value, targetPath)
                    conversion.value
                }
                Conversion.NotConvertible -> {
                    fails += ConversionEntry.Fails(moving.pageId, moving.path, moving.value, targetPath)
                    moving.value
                }
                Conversion.Unchanged, null -> moving.value
            }
            writes += PlannedValueWrite(moving.pageId, targetPath, newValue, deleted = false, moving.position)
            if (!copy) writes += PlannedValueWrite(moving.pageId, moving.path, moving.value, deleted = true, moving.position)
        }
    }
    return ConversionPlan(ConversionPreview(converts, fails), writes)
}

/** The slot value, or for list → list the live elements, each with its conversion. */
private suspend fun convertedRows(
    reader: TreeReader,
    row: PropertyValueRow,
    fromType: ValueType,
    toType: ValueType,
): List<Pair<PropertyValueRow, Conversion>> {
    if (row.value == PropertyValue.ListValue && fromType is ValueType.ListOf && toType is ValueType.ListOf) {
        return reader.valuesOfPage(row.pageId)
            .filter { !it.deleted && it.path.parent == row.path && it.path.last is PathSegment.Element }
            .sortedBy { it.path.storageKey }
            .map { element -> element to convertValue(element.value, fromType.element, toType.element) }
    }
    return listOf(row to convertValue(row.value, fromType, toType))
}

/** One instance of a type found by a type query (docs/properties.md §1.6). */
data class TypeInstance(val pageId: PageId, val path: ValuePath, val complete: Boolean) {
    /** True for a page implementing the type directly, false for an embedded instance. */
    val isPage: Boolean get() = path.isRoot
}

/**
 * Every instance of [typeId]: pages with a live membership and embedded instances at any depth (also list elements),
 * each with its completeness. Callers of a type-based query keep only the complete ones (incomplete pages are
 * excluded, VISION.md §3); the incomplete ones are there for "show incomplete" toggles. Computed from two indexes and
 * the pure completeness check (docs/properties.md §5.3).
 */
suspend fun findInstances(reader: TreeReader, typeId: TypeId): List<TypeInstance> {
    val containers = claimedContainers(reader, typeId)
    if (containers.isEmpty()) return emptyList()
    val registry = loadRegistryFor(reader, typeId)
    val result = ArrayList<TypeInstance>(containers.size)
    for ((pageId, pageContainers) in containers.groupBy { it.pageId }) {
        val tree = PageValueTree(pageId, reader.valuesOfPage(pageId))
        for (container in pageContainers) {
            val complete = instanceIssues(tree, container.path, typeId, registry).isEmpty()
            result += TypeInstance(pageId, container.path, complete)
        }
    }
    return result
}

/** The registry part reachable from [typeId] (its properties' embedded types, transitively). */
suspend fun loadRegistryFor(reader: TreeReader, typeId: TypeId): TypeRegistry {
    val types = ArrayList<TypeDefinition>()
    val properties = ArrayList<PropertyDefinition>()
    val visited = HashSet<TypeId>()
    val pending = ArrayDeque(listOf(typeId))
    while (pending.isNotEmpty()) {
        val next = pending.removeFirst()
        if (!visited.add(next)) continue
        reader.type(next)?.let(types::add)
        for (property in reader.propertiesOfType(next)) {
            properties += property
            if (!property.deleted) pending.addAll(property.valueType.embeddedTypeIds())
        }
    }
    return TypeRegistry(types, properties)
}
