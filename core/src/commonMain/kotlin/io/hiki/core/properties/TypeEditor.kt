package io.hiki.core.properties

import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.operations.Change
import io.hiki.core.operations.OperationLimits
import io.hiki.core.operations.TreeReader

/*
 * The type editor's backend (ui-types.md "Backend work required", T1–T6). Pure planners and read-only queries; the
 * storage side (`SqliteHikiStore`) wraps the reads in one transaction each.
 */

// ---- T1: the type description as blocks ----

/**
 * The changes to put **before** the first block change of [typeId]'s description (ui-types.md T1): a
 * `type.createDescription` if its hidden page ([descriptionPageIdOf]) does not exist yet or its creation was undone
 * ([existing] is the page as read, null if missing), nothing otherwise. The description's blocks then live on
 * [descriptionPageIdOf]`(typeId)` and are edited with the ordinary block changes (and undone in the editor's scope).
 */
fun planDescriptionPage(typeId: TypeId, existing: Page?): List<Change> =
    if (existing == null || existing.deleted) listOf(Change.TypeCreateDescription(typeId, descriptionPageIdOf(typeId))) else emptyList()

// ---- T4: the remove-property dry run ----

/**
 * What "Remove property → Delete values" would delete (ui-types.md T4): the pages holding a value of the property (page
 * roots and pages with an embedded instance of its type, trashed pages included, as the deletion does), sorted, and
 * the number of values (one per container: a page root or an embedded instance; a list counts once).
 */
data class RemovePropertyPreview(
    val pagesWithValues: List<PageId>,
    val valueCount: Int,
    /**
     * The live subproperties (at any depth, in tree order) that go with a Group property (docs/properties.md §1.8):
     * they stop applying with it, and their values, which live inside its values, are kept or deleted with them.
     */
    val subproperties: List<PropertyDefinition> = emptyList(),
) {
    val pageCount: Int get() = pagesWithValues.size
}

/**
 * The remove dialog's dry run (ui-types.md T4), read-only. Uses the same function as `property.deleteValues` in apply
 * ([deletableValueRoots]), so the dialog's count is what Delete deletes on the same state. Values another type of the
 * page still reads (shared) are not counted: they stay. A Group property's values include its subproperties' values
 * (one per container, as the group is one value), and [RemovePropertyPreview.subproperties] lists what goes with it.
 */
suspend fun previewRemoveProperty(reader: TreeReader, propertyId: PropertyId): RemovePropertyPreview {
    val property = reader.property(propertyId) ?: return RemovePropertyPreview(emptyList(), 0)
    val roots = deletableValueRoots(reader, property)
    val subproperties = TypeRegistry(listOfNotNull(reader.type(property.typeId)), reader.propertiesOfType(property.typeId)).descendants(propertyId)
    return RemovePropertyPreview(roots.map { it.pageId }.distinct().sortedBy { it.value }, roots.size, subproperties)
}

// ---- T5: duplicating a type ----

/** A planned "⋮ → Duplicate": the new type's id and the one operation that creates it. */
data class TypeDuplication(val typeId: TypeId, val changes: List<Change>)

/**
 * "⋮ → Duplicate" (ui-types.md T5) as **one operation**: `type.create` ([newName], [newTypeId]), its icon, every live
 * property of [typeId] in order with its settings (value type with its choices, may be empty, shareable, default,
 * position, preview) under new ids, and, if [sourceDescription] (the source's description page as read, or null)
 * exists, a description page for the copy and `page.copyBlocks` of its blocks. No memberships: no page implements the
 * copy.
 *
 * The description is copied set-based (`page.copyBlocks`, one change however long it is), so the 500-change limit only
 * bounds the number of properties: each takes one change, two with a preview flag. Null if the operation would exceed
 * [OperationLimits.MAX_CHANGES_PER_OPERATION] (a type with about 250 or more properties); the UI then says it cannot be
 * duplicated.
 *
 * A shareable property's copy has the same name and value type, so it shares values with the original on a page that
 * implements both (the rule of docs/properties.md §1.4; nothing to do here). Select choices keep their ids, which are
 * scoped to the property.
 */
fun planDuplicateType(
    registry: TypeRegistry,
    typeId: TypeId,
    newName: String,
    sourceDescription: Page?,
    newTypeId: TypeId = TypeId.generate(),
    newPropertyId: () -> PropertyId = PropertyId::generate,
): TypeDuplication? {
    val source = registry.type(typeId) ?: throw IllegalArgumentException("unknown type $typeId")
    val changes = ArrayList<Change>()
    changes += Change.TypeCreate(newTypeId, newName)
    source.icon?.let { changes += Change.TypeSetIcon(newTypeId, it) }
    // Tree order: a parent is created before its subproperties (docs/properties.md §1.8).
    val copiedIds = HashMap<PropertyId, PropertyId>()
    for (property in registry.liveDefinitions(typeId)) {
        val propertyId = newPropertyId()
        copiedIds[property.id] = propertyId
        val parentCopy = property.parentId?.let { copiedIds[it] }
        // A Group property is never "may be empty" nor empty by default (§1.9); a flag kept from before is not copied.
        val mayBeEmpty = property.allowsEmpty
        val defaultValue = property.defaultValue.takeUnless { property.isGroup && it == PropertyValue.Empty }
        changes += if (parentCopy == null) {
            Change.PropertyCreate(
                propertyId = propertyId,
                typeId = newTypeId,
                name = property.name,
                valueType = property.valueType,
                mayBeEmpty = mayBeEmpty,
                shareable = property.shareable,
                defaultValue = defaultValue,
                position = property.position,
            )
        } else {
            Change.PropertyCreateChild(
                propertyId = propertyId,
                parentId = parentCopy,
                name = property.name,
                valueType = property.valueType,
                mayBeEmpty = mayBeEmpty,
                shareable = property.shareable,
                defaultValue = defaultValue,
                position = property.position,
            )
        }
        if (property.preview) changes += Change.PropertySetPreview(propertyId, preview = true)
        property.previewName?.let { changes += Change.PropertySetPreviewName(propertyId, it) }
    }
    if (sourceDescription != null) {
        val copyPage = descriptionPageIdOf(newTypeId)
        changes += Change.TypeCreateDescription(newTypeId, copyPage)
        changes += Change.PageCopyBlocks(sourceDescription.id, copyPage)
    }
    if (changes.size > OperationLimits.MAX_CHANGES_PER_OPERATION) return null
    return TypeDuplication(newTypeId, changes)
}

// ---- T6 and naming helpers ----

/** The live types (not deleted), by name (case-insensitive), then id: the overview's order and the UI's name checks (T6). */
fun TypeRegistry.liveTypes(): List<TypeDefinition> =
    allTypes.filter { !it.deleted }.sortedWith(compareBy<TypeDefinition, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id.value })

/** The names of the live types, for the UI's "A type called … already exists" check (T6; [TypeRegistry.isTypeNameAvailable]). */
fun TypeRegistry.liveTypeNames(): List<String> = liveTypes().map { it.name }

/**
 * [base] if no live type is called that (case-insensitive), else `base 2`, `base 3`, …: the fallback name of a new type
 * ([UNTITLED_TYPE_NAME], ui-types.md "Creating a type") and of a duplicate (`"Book copy"`, T5).
 */
fun TypeRegistry.nextFreeTypeName(base: String): String {
    if (isTypeNameAvailable(base)) return base
    var number = 2
    while (!isTypeNameAvailable("$base $number")) number++
    return "$base $number"
}

/** The stored name of a type created from the sidebar or the overview until the user names it (ui-types.md). */
const val UNTITLED_TYPE_NAME: String = "Untitled type"

/** The name ⋮ → Duplicate gives the copy of a type called [name]: "Book copy", then "Book copy 2", … */
fun TypeRegistry.duplicateTypeName(name: String): String = nextFreeTypeName("$name copy")
