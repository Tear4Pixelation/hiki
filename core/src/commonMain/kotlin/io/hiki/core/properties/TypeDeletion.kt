package io.hiki.core.properties

import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.model.embeddedTypeIds
import io.hiki.core.operations.Change
import io.hiki.core.operations.TreeReader

/*
 * Deleting a type that is in use asks (user decision 2026-11-14, docs/properties.md §2.5): what happens to the values
 * of the pages implementing it, and to the properties of other types that use it as their value type. The dry run
 * feeds the dialog; the planner turns its answers into one operation (one undo step).
 */

/** One value of the type on a page that implements it: [property]'s value at [path]. */
data class TypeValueOnPage(val path: ValuePath, val property: PropertyDefinition, val row: PropertyValueRow)

/** A page implementing the type, with the values that would become its own properties or be deleted. */
data class PageUsingType(val pageId: PageId, val values: List<TypeValueOnPage>)

/** An instance of the type embedded somewhere ([path] on [pageId]); it becomes an untyped group. */
data class EmbeddedInstance(val pageId: PageId, val path: ValuePath)

/** What deleting a type would affect, for its dialog (pure, nothing is written). */
data class TypeDeletionPreview(
    val typeId: TypeId,
    /** Pages implementing the type (an active membership), with their values in the type's slots. */
    val pages: List<PageUsingType>,
    /** Live embedded instances of the type, at any depth (in properties of other types, lists, own groups). */
    val instances: List<EmbeddedInstance>,
    /** Live properties of other live types whose value type embeds this type (directly or as a list element). */
    val dependentProperties: List<PropertyDefinition>,
) {
    /** Values on the pages, summed. */
    val valueCount: Int get() = pages.sumOf { it.values.size }

    /** True if deleting the type affects nothing: no dialog is needed. */
    val isUnused: Boolean get() = pages.isEmpty() && instances.isEmpty() && dependentProperties.isEmpty()
}

/**
 * The dry run of deleting [typeId] (read-only): the pages implementing it and their values (except shared values
 * another type of the page still reads, which stay), its embedded instances, and the dependent properties of other
 * types. [registry] holds every type and property (the store loads it in one read).
 */
suspend fun previewTypeDeletion(reader: TreeReader, registry: TypeRegistry, typeId: TypeId): TypeDeletionPreview {
    if (!registry.isActive(typeId)) return TypeDeletionPreview(typeId, emptyList(), emptyList(), emptyList())
    val properties = registry.liveProperties(typeId)
    val pages = ArrayList<PageUsingType>()
    val instances = ArrayList<EmbeddedInstance>()
    for (container in claimedContainers(reader, typeId)) {
        if (!container.path.isRoot) {
            instances += EmbeddedInstance(container.pageId, container.path)
            continue
        }
        val values = properties.mapNotNull { property ->
            val path = ValuePath.of(property.slotSegment)
            val row = reader.value(container.pageId, path)
            if (row == null || row.deleted) return@mapNotNull null
            if (slotReaders(reader, container, property.slotSegment).any { it.typeId != typeId }) return@mapNotNull null
            TypeValueOnPage(path, property, row)
        }
        pages += PageUsingType(container.pageId, values)
    }
    return TypeDeletionPreview(typeId, pages, instances, dependentProperties(registry, typeId))
}

/** The dependent properties of [typeId] in [registry] (live properties of other live types that embed it). */
fun dependentProperties(registry: TypeRegistry, typeId: TypeId): List<PropertyDefinition> =
    registry.allTypes.filter { !it.deleted && it.id != typeId }
        .flatMap { owner -> registry.liveDefinitions(owner.id).filter { typeId in it.valueType.embeddedTypeIds() } }
        .sortedWith(propertyOrder)

/** What to do with a property of another type whose value type uses the deleted type (the dialog's choice). */
sealed interface DependentPropertyChoice {
    /**
     * Keep the property, retyped with the deleted type replaced by an untyped group (`deadline: Deadline` →
     * `deadline: group`, `[Deadline]` → `[group]`); its instances become groups with the same fields. Loses nothing.
     */
    data object KeepAsGroup : DependentPropertyChoice

    /** Remove the property from its type; [values] says whether its values stay (as own) or are deleted. */
    data class Remove(val values: OrphanedValues) : DependentPropertyChoice
}

/** [valueType] with every embedded `type(typeId)` replaced by `group`. */
fun ValueType.withTypeAsGroup(typeId: TypeId): ValueType = when (this) {
    is ValueType.TypeRef -> if (this.typeId == typeId) ValueType.Group else this
    is ValueType.ListOf -> ValueType.ListOf(element.withTypeAsGroup(typeId))
    else -> this
}

/**
 * Deletes [typeId] with the dialog's answers, as one operation (docs/properties.md §2.5):
 * - [pageValues]: on pages implementing it, keep its values as own properties or delete them;
 * - [dependentChoices]: per dependent property ([TypeDeletionPreview.dependentProperties]) keep it as a group
 *   (the default for any property not in the map, since it loses nothing) or remove it;
 * - embedded instances always become untyped groups (their fields own properties), so nothing nested is lost unless
 *   a dependent property is removed with its values.
 *
 * Order: deleting the values of removed dependents, `type.releaseValues`, retyping the kept dependents (with the
 * conversion that moves shareable values to their new slot), removing dependents, `type.delete`.
 */
fun planDeleteType(
    typeId: TypeId,
    pageValues: OrphanedValues,
    dependents: List<PropertyDefinition>,
    dependentChoices: Map<PropertyId, DependentPropertyChoice> = emptyMap(),
): List<Change> {
    val changes = ArrayList<Change>()
    val choices = dependents.associate { it.id to (dependentChoices[it.id] ?: DependentPropertyChoice.KeepAsGroup) }
    for (dependent in dependents) {
        val choice = choices.getValue(dependent.id)
        if (choice is DependentPropertyChoice.Remove && choice.values == OrphanedValues.Delete) {
            changes += Change.PropertyDeleteValues(dependent.id)
        }
    }
    changes += Change.TypeReleaseValues(typeId, keepValues = pageValues == OrphanedValues.Keep)
    for (dependent in dependents) {
        if (choices.getValue(dependent.id) != DependentPropertyChoice.KeepAsGroup) continue
        val retyped = dependent.valueType.withTypeAsGroup(typeId)
        changes += Change.PropertySetValueType(dependent.id, retyped)
        changes += Change.PropertyConvertValues(dependent.id, dependent.valueType, retyped)
    }
    for (dependent in dependents) {
        if (choices.getValue(dependent.id) is DependentPropertyChoice.Remove) changes += Change.PropertyDelete(dependent.id)
    }
    changes += Change.TypeDelete(typeId)
    return changes
}
