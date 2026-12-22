package io.hiki.core.properties

import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.TreeReader
import io.hiki.core.ordering.FractionalIndex

/*
 * Planners: the user's choices (VISION.md §3, docs/properties.md §2.4) as the changes of one operation, so each is
 * one undo step. Pure functions of the state they are given; the UI submits their result.
 */

/** The dialog's answer when values lose their home (a type leaves a page, a property leaves a type). */
enum class OrphanedValues {
    /** Keep them as the page's own properties. */
    Keep,

    /** Delete them. */
    Delete,
}

/** What happens to existing instances when a property is added to a type (VISION.md §3). */
sealed interface ExistingInstances {
    /** Set [value] where the property is missing; instances that have it keep theirs. */
    data class SetValue(val value: PropertyValue) : ExistingInstances

    /** They become incomplete until fixed. */
    data object LeaveIncomplete : ExistingInstances

    /** Explicitly empty; only for properties that may be empty. */
    data object LeaveEmpty : ExistingInstances
}

/**
 * Adds [typeId] to [pageId] with its defaults (docs/properties.md §1.7, §2.4): `page.addType`, a `value.set` for every
 * default whose slot has no live value (nested instance defaults included), then `property.adoptValues` for each of
 * the type's shareable properties, so own values of the same name and kind are shared (VISION.md §3).
 *
 * Values the page kept from an earlier removal of the type sit in the type's slots and are **re-attached** by
 * `page.addType` itself (user decision 2026-11-14: automatic, with a snackbar "Re-attached N values from Book" whose
 * action **Keep separate** runs [planKeepSeparate]). [previewAddType] tells the UI which values that are. Existing
 * values are never overwritten, and slots an own value will be adopted into get no default.
 *
 * [adoptOwnValues] false leaves out the adoption (a new page has no own values). With the page's [memberships] the
 * type is placed after the page's other types (`page.moveType`), so types show in the order they were added.
 */
suspend fun planAddType(
    pageId: PageId,
    typeId: TypeId,
    registry: TypeRegistry,
    pageRows: Collection<PropertyValueRow>,
    adoptOwnValues: Boolean = true,
    memberships: Collection<TypeMembership> = emptyList(),
): List<Change> {
    val tree = PageValueTree(pageId, pageRows)
    val byPath = pageRows.filter { it.pageId == pageId }.associateBy { it.path.storageKey }
    val properties = registry.liveProperties(typeId)
    val adoptedSlots = if (adoptOwnValues) {
        properties.filter { adoptableOwnValue(tree, ValuePath.ROOT, it) != null }.map { ValuePath.of(it.slotSegment) }
    } else {
        emptyList()
    }
    val changes = ArrayList<Change>()
    changes += Change.PageAddType(pageId, typeId)
    changes += Change.PageMoveType(pageId, typeId, positionAfterTypesOf(pageId, typeId, memberships))
    val planned = HashSet<String>()
    for ((path, value) in defaultRows(typeId, ValuePath.ROOT, registry)) {
        if (tree.live(path) != null) continue
        if (adoptedSlots.any { it.isPrefixOf(path) }) continue
        val parent = path.parent!!
        if (!parent.isRoot && tree.live(parent) == null && parent.storageKey !in planned) continue
        changes += Change.ValueSet(pageId, path, value, baseVersion = byPath[path.storageKey]?.version ?: 0)
        planned += path.storageKey
    }
    // After the defaults: an own value that appears concurrently never overwrites a default, it stays the page's own.
    if (adoptOwnValues) {
        for (property in properties) if (property.shareable) changes += Change.PropertyAdoptValues(property.id, pageId)
    }
    return changes
}

/** A position after every other live type of [pageId] (proposed: positions only grow, ties break by type id). */
fun positionAfterTypesOf(pageId: PageId, typeId: TypeId, memberships: Collection<TypeMembership>): FractionalIndex {
    val last = memberships.filter { it.pageId == pageId && !it.deleted && it.typeId != typeId }.mapNotNull { it.position }.maxOrNull()
    return FractionalIndex.between(last, null)
}

/**
 * Adds an own property [name] of [valueType] to [pageId] ("+ Add property"): the row (empty, or an empty list or
 * group, or an instance of the type) and its declaration (`value.declare`), so the chosen type survives with no value
 * yet, and an own select keeps its choices. Fails for the reserved `tags` or a name the page already uses.
 */
fun planAddOwnProperty(pageId: PageId, name: String, valueType: ValueType, pageRows: Collection<PropertyValueRow>): List<Change> {
    require(!isReservedPropertyName(name)) { "\"$name\" is reserved" }
    val path = ValuePath.of(PathSegment.Name(name))
    val existing = pageRows.firstOrNull { it.pageId == pageId && it.path == path }
    require(existing == null || existing.deleted) { "the page already has an own property \"$name\"" }
    val initial = when (valueType) {
        is ValueType.ListOf -> PropertyValue.ListValue
        ValueType.Group -> PropertyValue.Group
        is ValueType.TypeRef -> PropertyValue.Instance(valueType.typeId)
        else -> PropertyValue.Empty
    }
    return listOf(
        Change.ValueSet(pageId, path, initial, baseVersion = existing?.version ?: 0),
        Change.ValueDeclare(pageId, path, valueType),
    )
}

/** A value a type takes over when it is added to a page; [slotPath] is where it lives once the type is on the page. */
data class TakenOverValue(val slotPath: ValuePath, val property: PropertyDefinition, val row: PropertyValueRow) {
    val name: String get() = property.name
}

/**
 * What adding a type to a page takes over (VISION.md §3, user decision 2026-11-14), for the snackbar after
 * [planAddType]: [reattached] are values kept from an earlier removal of the type ("Re-attached N values from Book");
 * [adopted] are own values of the same name and kind that a shareable property will share. Empty if the type is
 * already on the page.
 */
data class AddTypeReport(val reattached: List<TakenOverValue>, val adopted: List<TakenOverValue>) {
    val isEmpty: Boolean get() = reattached.isEmpty() && adopted.isEmpty()
}

/**
 * Which values adding [typeId] to [pageId] would re-attach and adopt, computed **before** submitting [planAddType]
 * (pure). A kept value is a live value in one of the type's slots that no other active type of the page reads; a
 * value another type still reads is simply shared, not re-attached.
 */
fun previewAddType(
    pageId: PageId,
    typeId: TypeId,
    registry: TypeRegistry,
    memberships: Collection<TypeMembership>,
    pageRows: Collection<PropertyValueRow>,
): AddTypeReport {
    val pageMemberships = memberships.filter { it.pageId == pageId && !it.deleted }
    if (pageMemberships.any { it.typeId == typeId } && registry.isActive(typeId)) return AddTypeReport(emptyList(), emptyList())
    val tree = PageValueTree(pageId, pageRows)
    val readByOthers = pageMemberships.filter { it.typeId != typeId && registry.isActive(it.typeId) }
        .flatMap { registry.liveProperties(it.typeId) }.mapTo(HashSet()) { it.slotSegment }
    val reattached = ArrayList<TakenOverValue>()
    val adopted = ArrayList<TakenOverValue>()
    for (property in registry.liveProperties(typeId)) {
        val slot = ValuePath.of(property.slotSegment)
        val row = tree.live(slot)
        when {
            row != null -> if (property.slotSegment !in readByOthers) reattached += TakenOverValue(slot, property, row)
            else -> adoptableOwnValue(tree, ValuePath.ROOT, property)?.let { adopted += TakenOverValue(slot, property, it) }
        }
    }
    return AddTypeReport(reattached, adopted)
}

/**
 * **Keep separate**, the snackbar action after an automatic re-attach (user decision 2026-11-14): moves [values] (from
 * [previewAddType], now in [typeId]'s slots on [pageId]) back out to own properties under their property's name (with
 * ` (2)`, ` (3)`, … if an own property already has it), and gives the vacated slots the type's defaults, as if the type
 * had been added to a page without them. [pageRows] is the page's state after the add. One operation, one undo step.
 */
suspend fun planKeepSeparate(
    pageId: PageId,
    typeId: TypeId,
    values: List<TakenOverValue>,
    registry: TypeRegistry,
    pageRows: Collection<PropertyValueRow>,
): List<Change> {
    val tree = PageValueTree(pageId, pageRows)
    val byPath = pageRows.filter { it.pageId == pageId }.associateBy { it.path.storageKey }
    val takenNames = tree.children(ValuePath.ROOT).mapNotNullTo(HashSet()) { (it.path.last as? PathSegment.Name)?.name }
    val changes = ArrayList<Change>()
    val vacated = ArrayList<ValuePath>()
    for (value in values) {
        if (tree.live(value.slotPath) == null) continue
        val ownPath = ValuePath.of(PathSegment.Name(uniqueOwnName(value.name, takenNames)))
        changes += Change.ValueRekey(pageId, value.slotPath, ownPath)
        // The own property keeps its type ("pages: Number"), also while empty.
        changes += Change.ValueDeclare(pageId, ownPath, value.property.valueType)
        vacated += value.slotPath
    }
    for ((path, default) in defaultRows(typeId, ValuePath.ROOT, registry)) {
        if (vacated.none { it.isPrefixOf(path) }) continue
        changes += Change.ValueSet(pageId, path, default, baseVersion = byPath[path.storageKey]?.version ?: 0)
    }
    return changes
}

/**
 * [base], or `base (2)`, `base (3)`, … : the first not in [takenNames] and not the reserved `tags`; added to
 * [takenNames]. Shared by every place that turns a type's values into own properties.
 */
fun uniqueOwnName(base: String, takenNames: MutableSet<String>): String {
    val trimmedBase = base.take(PropertyLimits.MAX_NAME_LENGTH - OWN_NAME_SUFFIX_ROOM).trimEnd().ifEmpty { "value" }
    var candidate = trimmedBase
    var number = 2
    while (candidate in takenNames || candidate == ReservedProperties.TAGS) {
        candidate = "$trimmedBase ($number)"
        number++
    }
    takenNames += candidate
    return candidate
}

/** Room for a ` (n)` suffix within the name limit. */
private const val OWN_NAME_SUFFIX_ROOM = 8

/** A new page that implements [typeIds] from the start, with their defaults: [pageCreate] first. */
suspend fun planNewPageOfTypes(pageCreate: Change.PageCreate, typeIds: List<TypeId>, registry: TypeRegistry): List<Change> {
    val changes = ArrayList<Change>()
    changes += pageCreate
    val planned = ArrayList<PropertyValueRow>()
    val plannedMemberships = ArrayList<TypeMembership>()
    for (typeId in typeIds) {
        val typeChanges = planAddType(pageCreate.pageId, typeId, registry, planned, adoptOwnValues = false, memberships = plannedMemberships)
        val position = typeChanges.filterIsInstance<Change.PageMoveType>().single().position
        plannedMemberships += TypeMembership(pageCreate.pageId, typeId, position = position)
        changes += typeChanges
        planned += typeChanges.filterIsInstance<Change.ValueSet>().map { PropertyValueRow(it.pageId, it.path, it.value) }
    }
    return changes
}

/**
 * Removes [typeId] from [pageId]. [OrphanedValues.Keep]: only `page.removeType` (the values stay, shown as the page's
 * own). [OrphanedValues.Delete]: also deletes every live value of the type's slots with its subtree, except shareable
 * values another active type of the page still reads.
 */
fun planRemoveType(
    pageId: PageId,
    typeId: TypeId,
    orphanedValues: OrphanedValues,
    registry: TypeRegistry,
    memberships: Collection<TypeMembership>,
    pageRows: Collection<PropertyValueRow>,
): List<Change> {
    val changes = ArrayList<Change>()
    changes += Change.PageRemoveType(pageId, typeId)
    if (orphanedValues == OrphanedValues.Keep) return changes
    val otherTypes = memberships.filter { it.pageId == pageId && !it.deleted && it.typeId != typeId && registry.isActive(it.typeId) }
    val stillRead = otherTypes.flatMap { registry.liveProperties(it.typeId) }.mapTo(HashSet()) { it.slotSegment }
    for (property in registry.liveProperties(typeId)) {
        val segment = property.slotSegment
        if (segment in stillRead) continue
        changes += deleteSubtreeChanges(pageId, ValuePath.of(segment), pageRows)
    }
    return changes
}

/** `value.delete` for the live row at [path] and every live row below it, deepest first (docs/properties.md §2.2). */
fun deleteSubtreeChanges(pageId: PageId, path: ValuePath, pageRows: Collection<PropertyValueRow>): List<Change.ValueDelete> =
    pageRows.filter { it.pageId == pageId && !it.deleted && path.isPrefixOf(it.path) }
        .sortedWith(compareByDescending<PropertyValueRow> { it.path.depth }.thenBy { it.path.storageKey })
        .map { Change.ValueDelete(pageId, it.path) }

/**
 * Adds a property to a type and decides for the existing instances (VISION.md §3 "Changing a type's properties"). A
 * shareable property first adopts own values of its name and kind ([Change.PropertyAdoptValues]); the choice then
 * applies to the instances still missing it.
 */
fun planAddProperty(create: Change.PropertyCreate, existing: ExistingInstances): List<Change> {
    requireContainerChoice(create.valueType, create.mayBeEmpty, create.defaultValue, existing)
    val adopt = if (create.shareable) listOf(Change.PropertyAdoptValues(create.propertyId)) else emptyList()
    return when (existing) {
        is ExistingInstances.SetValue -> listOf(create) + adopt + Change.PropertyFillMissing(create.propertyId, existing.value)
        ExistingInstances.LeaveIncomplete -> listOf(create) + adopt
        ExistingInstances.LeaveEmpty -> {
            require(create.mayBeEmpty) { "Leave unset needs a property that may be empty" }
            listOf(create) + adopt + Change.PropertyFillMissing(create.propertyId, PropertyValue.Empty)
        }
    }
}

/**
 * A Group property is a container (docs/properties.md §1.9): never "may be empty", no empty default, and existing
 * instances get no explicit empty ("leave unset" does not apply; it always exists, its subproperties are what can be
 * missing).
 */
private fun requireContainerChoice(valueType: ValueType, mayBeEmpty: Boolean, defaultValue: PropertyValue?, existing: ExistingInstances) {
    if (valueType == ValueType.Computed) {
        // Nothing to fill and nothing stored (docs/databases.md D5.1): added at once, no dialog.
        require(!mayBeEmpty && defaultValue == null) { "a computed property has no “may be empty” and no default" }
        require(existing == ExistingInstances.LeaveIncomplete) { "a computed property has nothing to fill" }
        return
    }
    if (valueType != ValueType.Group) return
    require(!mayBeEmpty) { "a Group property is never empty, so it cannot be “may be empty”" }
    require(defaultValue != PropertyValue.Empty) { "a Group property's default cannot be empty" }
    require(existing != ExistingInstances.LeaveEmpty && existing != ExistingInstances.SetValue(PropertyValue.Empty)) {
        "a Group property is never left empty"
    }
}

/**
 * Adds a subproperty to a Group property (docs/properties.md §1.8) and decides for the existing values, as
 * [planAddProperty] does for a top-level one. "Existing instances" are the parent's groups (on pages of the type and in
 * embedded instances), which are always there (§1.9): [ExistingInstances.SetValue] / [ExistingInstances.LeaveEmpty]
 * fill the subproperty in every group that lacks it, writing the group's header row where it is not stored. Only where
 * the parent holds a value of another kind (kept aside after a retype) is there no group to fill.
 */
fun planAddSubproperty(create: Change.PropertyCreateChild, existing: ExistingInstances): List<Change> {
    requireContainerChoice(create.valueType, create.mayBeEmpty, create.defaultValue, existing)
    val adopt = if (create.shareable) listOf(Change.PropertyAdoptValues(create.propertyId)) else emptyList()
    return when (existing) {
        is ExistingInstances.SetValue -> listOf(create) + adopt + Change.PropertyFillMissing(create.propertyId, existing.value)
        ExistingInstances.LeaveIncomplete -> listOf(create) + adopt
        ExistingInstances.LeaveEmpty -> {
            require(create.mayBeEmpty) { "Leave unset needs a property that may be empty" }
            listOf(create) + adopt + Change.PropertyFillMissing(create.propertyId, PropertyValue.Empty)
        }
    }
}

/**
 * Removes a property from its type; [OrphanedValues.Delete] also deletes its values everywhere. A Group property's
 * subproperties go with it (docs/properties.md §1.8): they stop applying while it is deleted (no change of their own,
 * so undo and a later restore bring them back), and their values, which live inside its values, are kept or deleted
 * with them. `previewRemoveProperty` lists them.
 */
fun planRemoveProperty(propertyId: PropertyId, orphanedValues: OrphanedValues): List<Change> = when (orphanedValues) {
    OrphanedValues.Keep -> listOf(Change.PropertyDelete(propertyId))
    OrphanedValues.Delete -> listOf(Change.PropertyDeleteValues(propertyId), Change.PropertyDelete(propertyId))
}

/**
 * What converting a property to Group does with its existing values (VISION.md §3, "Converting a property to Group";
 * docs/properties.md §1.9). The dialog shows [RetypePlan.toGroup] to choose.
 */
sealed interface ToGroupValues {
    /**
     * Move each value into a new subproperty [name] (id [childId], a fresh UUID) of the old value type: `ka: "A-1"` →
     * `ka.num: "A-1"`. The subproperty takes over the property's "may be empty", default and preview flag.
     */
    data class MoveIntoSubproperty(val childId: PropertyId, val name: String) : ToGroupValues

    /** Keep them aside unconverted: they stay as they are and their pages are incomplete (the retype behaviour). */
    data object KeepAside : ToGroupValues

    /** Delete them (a value another type's property shares stays with that property). */
    data object Delete : ToGroupValues
}

/** A retype: the dry run to show, and the operation that does exactly what it shows. */
data class RetypePlan(
    val preview: ConversionPreview,
    /** Empty if the new type would close an embedding cycle ([closesCycle]); apply would reject it. */
    val changes: List<Change>,
    val closesCycle: Boolean,
    /**
     * Retyping a Group property to anything else (docs/properties.md §1.8): its live subproperties (any depth, tree
     * order), which stop applying. Their definitions are kept (dormant) and their values stay inside the old group
     * values, which don't convert (listed in [preview]'s `fails`, so those pages become incomplete and keep them).
     * Retyping back to Group brings them back. Empty otherwise.
     */
    val dormantSubproperties: List<PropertyDefinition> = emptyList(),
    /** Retyping a property back to Group: its subproperties that apply again (they were dormant). Empty otherwise. */
    val revivedSubproperties: List<PropertyDefinition> = emptyList(),
    /**
     * Converting a property **to** Group (from anything else): the values the dialog asks about, the same for every
     * [ToGroupValues] option (what each option does with them is documented on [GroupConversionPreview]). Empty:
     * nothing to ask. Null for every other retype. [changes] follow the option passed to [planRetype].
     */
    val toGroup: GroupConversionPreview? = null,
)

/**
 * Plans retyping [propertyId] to [newType] (user decision 2026-11-14): [RetypePlan.preview] lists which values convert
 * and which don't (with their old values), computed by the same function `property.convertValues` applies. For a Group
 * property, also which subproperties stop (or start again) applying.
 *
 * **To Group** (docs/properties.md §1.9) [toGroup] decides what happens to the existing values, as one operation:
 * - [ToGroupValues.MoveIntoSubproperty]: `property.setValueType(group)`, `property.createChild` (the old value type,
 *   first among the group's subproperties), `property.setPreview` of the child if the property was previewed, then
 *   `property.setNestedInto(childId)` (later writes of the old kind go there too) and `property.nestValues(childId)`;
 * - [ToGroupValues.KeepAside] (the default, the retype behaviour): `property.setValueType` + `property.convertValues`;
 * - [ToGroupValues.Delete]: `property.setValueType` + `property.nestValues` without a child.
 * The last two clear an earlier conversion's `nestedInto` (`property.setNestedInto(null)`).
 * [RetypePlan.toGroup] is the dry run for the dialog (computed with the subproperty's id when moving). Throws if the
 * property is nested so deep that it cannot get a subproperty and the values should move.
 */
suspend fun planRetype(
    reader: TreeReader,
    propertyId: PropertyId,
    newType: ValueType,
    toGroup: ToGroupValues = ToGroupValues.KeepAside,
    toComputed: ToComputed = ToComputed.Keep,
    fromComputed: ExistingInstances = ExistingInstances.LeaveIncomplete,
): RetypePlan {
    val property: PropertyDefinition = reader.property(propertyId) ?: throw IllegalArgumentException("unknown property $propertyId")
    // Computed properties (docs/databases.md D5.2): their own plans.
    if (newType == ValueType.Computed && !property.isComputed) return planRetypeToComputed(reader, property, toComputed)
    if (property.isComputed && newType != ValueType.Computed) return planRetypeFromComputed(property, newType, fromComputed)
    val preview = previewConversion(reader, propertyId, property.valueType, newType)
    val wasGroup = property.valueType == ValueType.Group
    val isGroup = newType == ValueType.Group
    val subproperties = if (wasGroup == isGroup) {
        emptyList()
    } else {
        // The subproperties that apply below it while it is a group.
        val asGroup = reader.propertiesOfType(property.typeId).map { if (it.id == propertyId) it.copy(valueType = ValueType.Group) else it }
        TypeRegistry(listOfNotNull(reader.type(property.typeId)), asGroup).descendants(propertyId)
    }
    val dormant = if (wasGroup) subproperties else emptyList()
    val revived = if (isGroup) subproperties else emptyList()
    val toGroupPreview = if (isGroup && !wasGroup) {
        val childSegment = (toGroup as? ToGroupValues.MoveIntoSubproperty)?.let { PathSegment.Property(it.childId) }
            ?: PathSegment.Property(PLACEHOLDER_CHILD)
        planNesting(reader, property, property.valueType, childSegment).preview
    } else {
        null
    }
    if (closesEmbeddingCycle(reader, property.typeId, newType)) {
        return RetypePlan(preview, emptyList(), closesCycle = true, dormant, revived, toGroupPreview)
    }
    val retype = Change.PropertySetValueType(propertyId, newType)
    // Only "move into a subproperty" sends late writes of the old kind into a subproperty (§1.9); another conversion
    // to Group forgets an earlier one's.
    val forgetNestedInto = listOfNotNull(
        Change.PropertySetNestedInto(propertyId, childId = null).takeIf { isGroup && !wasGroup && property.nestedInto != null },
    )
    val changes = if (!isGroup || wasGroup || toGroup == ToGroupValues.KeepAside) {
        listOf(retype, Change.PropertyConvertValues(propertyId, property.valueType, newType)) + forgetNestedInto
    } else if (toGroup is ToGroupValues.MoveIntoSubproperty) {
        require(nestingLevel(reader, property) < PropertyLimits.MAX_PROPERTY_NESTING) {
            "“${property.name}” is nested too deeply to get a subproperty"
        }
        val firstChild = reader.propertiesOfType(property.typeId).filter { it.parentId == propertyId }.minOfOrNull { it.position }
        buildList {
            add(retype)
            add(
                Change.PropertyCreateChild(
                    propertyId = toGroup.childId,
                    parentId = propertyId,
                    name = toGroup.name,
                    valueType = property.valueType,
                    mayBeEmpty = property.mayBeEmpty,
                    shareable = false,
                    defaultValue = property.defaultValue,
                    position = FractionalIndex.between(null, firstChild),
                ),
            )
            if (property.preview) add(Change.PropertySetPreview(toGroup.childId, preview = true))
            add(Change.PropertySetNestedInto(propertyId, toGroup.childId))
            add(Change.PropertyNestValues(propertyId, property.valueType, toGroup.childId))
        }
    } else {
        listOf(retype, Change.PropertyNestValues(propertyId, property.valueType, childId = null)) + forgetNestedInto
    }
    return RetypePlan(preview, changes, closesCycle = false, dormant, revived, toGroupPreview)
}

/** Stands in for the subproperty's id in a dry run made before the user named it (no value can be there). */
private val PLACEHOLDER_CHILD = PropertyId("00000000-0000-4000-8000-000000000000")

/** 1 for a top-level property, 2 for its subproperty, …; bounded by the nesting limit. */
private suspend fun nestingLevel(reader: TreeReader, property: PropertyDefinition): Int {
    var level = 1
    var current = property
    while (level <= PropertyLimits.MAX_PROPERTY_NESTING) {
        current = current.parentId?.let { reader.property(it) } ?: return level
        level++
    }
    return level
}

/**
 * Writes [value] at [path] of [pageId] as one operation, with the `group` header rows a typed group may lack (docs/
 * properties.md §1.9: a Group property's group is always there, but its row may not be stored, see
 * [PropertyEntry.virtualGroup]): every ancestor of [path] with no live row (or a legacy explicit empty) gets a
 * `group` header first, outermost first. Ancestors holding another value are left alone. Use it for values inside
 * groups (`ka.num`); at the top level it is a plain `value.set`. [position] as for `value.set` (list elements).
 */
fun planSetValue(
    pageId: PageId,
    path: ValuePath,
    value: PropertyValue,
    pageRows: Collection<PropertyValueRow>,
    position: FractionalIndex? = null,
): List<Change> {
    val rows = pageRows.filter { it.pageId == pageId }.associateBy { it.path.storageKey }
    val changes = ArrayList<Change>()
    var ancestor = path.parent
    val headers = ArrayList<ValuePath>()
    while (ancestor != null && !ancestor.isRoot) {
        val row = rows[ancestor.storageKey]
        if (row == null || row.deleted || row.value == PropertyValue.Empty) headers += ancestor
        ancestor = ancestor.parent
    }
    for (header in headers.asReversed()) {
        if (header.last is PathSegment.Element) continue
        changes += Change.ValueSet(pageId, header, PropertyValue.Group, baseVersion = rows[header.storageKey]?.version ?: 0)
    }
    changes += Change.ValueSet(pageId, path, value, position, baseVersion = rows[path.storageKey]?.version ?: 0)
    return changes
}

/**
 * Flips a property's shareable flag and moves its values to the slot it now reads (docs/properties.md §2.3). Becoming
 * shareable, it also adopts own values of its name and kind where it has no value.
 */
fun planSetShareable(propertyId: PropertyId, shareable: Boolean): List<Change> {
    val flip = listOf(Change.PropertySetShareable(propertyId, shareable), Change.PropertyRelocateValues(propertyId, toShareable = shareable))
    return if (shareable) flip + Change.PropertyAdoptValues(propertyId) else flip
}

/**
 * Renames a type's property (docs/properties.md §2.3, proposal 30): one set-based change that renames it and, if it is
 * shareable, moves its values from `s:<key>:<old name>` to `s:<key>:<newName>` on every container of its type (copied
 * where another property still reads the old key, left where the new key is taken), with the preview overrides on
 * those paths. A non-shareable property's values are keyed by id: the change is then a plain rename. Planned the same
 * way either way, so a concurrent shareable flip ordered before it is still handled.
 */
fun planRenameProperty(propertyId: PropertyId, newName: String): List<Change> =
    listOf(Change.PropertyRenameWithValues(propertyId, newName))

/** Renames an ad-hoc property of a page (its whole subtree moves). */
fun planRenameAdHocProperty(pageId: PageId, oldName: String, newName: String): List<Change> =
    listOf(Change.ValueRekey(pageId, ValuePath.of(PathSegment.Name(oldName)), ValuePath.of(PathSegment.Name(newName))))
