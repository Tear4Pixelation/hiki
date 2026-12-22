package io.hiki.core.properties

import io.hiki.core.databases.StoredCode
import io.hiki.core.lang.Analysis
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.TreeReader

/*
 * Planners of computed properties (docs/databases.md D5.2; ui-types.md "Computed properties"). Adding one is
 * `planAddProperty(create(Computed), ExistingInstances.LeaveIncomplete)`: nothing to fill, no dialog.
 */

/** The answer of "Make “grade” computed?" (ui-types.md): what happens to the values pages have for it. */
enum class ToComputed {
    /** **Keep values**: they stay on the pages as their own properties (`n:grade`, declared with the old type). */
    Keep,

    /** **Delete values**. */
    Delete,
}

/**
 * The values a property has before it becomes computed, for the dialog "4 pages have values for it" (ui-types.md): the
 * live values at its slot on every container of its type (a shared value another property still reads is not
 * counted: it stays). Ask only when [pageCount] > 0; otherwise retype at once.
 */
data class ComputedRetypeValues(val pageCount: Int, val valueCount: Int)

/** What [planRetype] to Computed would release (the dialog's numbers). */
suspend fun previewRetypeToComputed(reader: TreeReader, property: PropertyDefinition): ComputedRetypeValues {
    if (property.isComputed) return ComputedRetypeValues(0, 0)
    val roots = deletableValueRoots(reader, property)
    return ComputedRetypeValues(roots.mapTo(HashSet<PageId>()) { it.pageId }.size, roots.size)
}

/**
 * Retyping [property] to Computed (docs/databases.md D5.2), one operation: `property.releaseValues` first (while the
 * property still has its old type and slot, so released values are declared with it), then `property.setShareable(false)`
 * if it was shareable, `property.setDefault(null)` if it had a default, and `property.setValueType(computed)`. The
 * formula starts as it was (empty for a property that never was computed): the type editor focuses it. A Group
 * property's subproperties stop applying ([RetypePlan.dormantSubproperties]), their values released with the group.
 */
internal suspend fun planRetypeToComputed(reader: TreeReader, property: PropertyDefinition, toComputed: ToComputed): RetypePlan {
    val changes = buildList {
        add(Change.PropertyReleaseValues(property.id, keepValues = toComputed == ToComputed.Keep))
        if (property.shareable) add(Change.PropertySetShareable(property.id, false))
        if (property.defaultValue != null) add(Change.PropertySetDefault(property.id, null))
        add(Change.PropertySetValueType(property.id, ValueType.Computed))
    }
    val dormant = if (property.isGroup) {
        TypeRegistry(listOfNotNull(reader.type(property.typeId)), reader.propertiesOfType(property.typeId)).descendants(property.id)
    } else {
        emptyList()
    }
    return RetypePlan(ConversionPreview(emptyList(), emptyList()), changes, closesCycle = false, dormantSubproperties = dormant)
}

/**
 * Retyping a computed [property] to [newType] (docs/databases.md D5.2): `property.setValueType(newType)` and
 * `property.setFormula(null)`, then the add-property choice for the pages ([existing]: set a value, leave incomplete,
 * leave empty), as when adding a property. No dialog in the mockup (ui-types.md: "the property starts without values").
 */
internal fun planRetypeFromComputed(property: PropertyDefinition, newType: ValueType, existing: ExistingInstances): RetypePlan {
    val fill = when (existing) {
        is ExistingInstances.SetValue -> listOf(Change.PropertyFillMissing(property.id, existing.value))
        ExistingInstances.LeaveIncomplete -> emptyList()
        ExistingInstances.LeaveEmpty -> {
            require(property.mayBeEmpty && newType != ValueType.Group) { "Leave unset needs a property that may be empty" }
            listOf(Change.PropertyFillMissing(property.id, PropertyValue.Empty))
        }
    }
    val changes = listOfNotNull(
        Change.PropertySetValueType(property.id, newType),
        property.formula?.let { Change.PropertySetFormula(property.id, null) },
    ) + fill
    return RetypePlan(ConversionPreview(emptyList(), emptyList()), changes, closesCycle = false)
}

/**
 * Saving the formula field (ui-types.md "Saving while valid"; docs/databases.md D5.2): a `property.setFormula` only
 * when [analysis] (of [text], from `HikiLanguage.analyze` in the property's context, or `ComputedProperties.analyze`)
 * has no error, so pages keep the last working formula; blank text clears the formula ("no formula yet"). Null:
 * nothing to save (an error, or the text is what is stored). The type editor records it with
 * `UndoGrouping.Editing(key = "formula:<propertyId>", atMillis, untilBroken = true)` (D10.1) and breaks the group when
 * the field loses focus, so one focus session is one undo step.
 */
fun planSetFormula(property: PropertyDefinition, text: String, analysis: Analysis): Change.PropertySetFormula? {
    if (text.isBlank()) return if (property.formula == null) null else Change.PropertySetFormula(property.id, null)
    if (!analysis.isValid || analysis.error != null) return null
    if (property.formula?.text == text) return null
    return Change.PropertySetFormula(property.id, StoredCode(text))
}

/** The undo key of a formula field's saves (D10.1 `UndoGrouping.Editing`). */
fun formulaEditingKey(property: PropertyDefinition): String = "formula:${property.id.value}"
