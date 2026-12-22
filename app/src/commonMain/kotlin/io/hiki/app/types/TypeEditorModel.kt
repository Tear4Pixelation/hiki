package io.hiki.app.types

import io.hiki.app.icons.TypeSymbols
import io.hiki.app.properties.CalendarDate
import io.hiki.app.properties.PropertyIcon
import io.hiki.app.properties.PropertyPrimitive
import io.hiki.app.properties.TypeChoice
import io.hiki.app.properties.TypeChoiceKey
import io.hiki.app.properties.formatDate
import io.hiki.app.properties.formatDateTime
import io.hiki.app.properties.icon
import io.hiki.app.properties.key
import io.hiki.app.properties.typeChoiceOf
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.ConversionPreview
import io.hiki.core.properties.PropertyUsage
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.properties.UNTITLED_TYPE_NAME
import io.hiki.core.properties.liveTypes
import io.hiki.core.properties.rankTypeChoices
import io.hiki.storage.TypeSummary

/*
 * The type editor's rules as pure functions (hiki/docs/ui-types.md), so they are testable without Compose: names,
 * labels, markers, the icon picker's search, the search's strong match, counts and the wording of dialogs and snackbars.
 */

object TypeTexts {
    /**
     * The subproperty "Move them into a subproperty" proposes for a property's values when it becomes a Group
     * (proposed): its name and its old type, `ka text`; numbered if a subproperty already has that name.
     */
    fun movedValuesName(propertyName: String, oldTypeLabel: String, taken: Set<String>): String {
        val base = "$propertyName ${oldTypeLabel.lowercase()}"
        if (base.lowercase() !in taken) return base
        return generateSequence(2) { it + 1 }.map { "$base $it" }.first { it.lowercase() !in taken }
    }

    /**
     * The snackbar after converting [propertyName] with values to Group, counting what actually happened: [valueCount]
     * values handled as [choice], [keptCount] others left where they were (moving: the subproperty or the slot held a
     * value already, "kept aside"; deleting: another type's property shares them, "kept (shared)").
     */
    fun convertedToGroup(propertyName: String, choice: GroupValuesChoice, valueCount: Int, keptCount: Int = 0): String {
        val values = count(valueCount, "value", "values")
        val one = valueCount == 1
        val done = "“$propertyName” is now a Group. "
        return when (choice) {
            is GroupValuesChoice.MoveIntoSubproperty -> when {
                valueCount == 0 -> done + "Its ${count(keptCount, "value is", "values are")} kept aside; " +
                    "${count(keptCount, "page is", "pages are")} incomplete."
                keptCount == 0 -> done + "Its $values moved into “${choice.name}”."
                else -> done + "Its $values moved into “${choice.name}”, $keptCount kept aside."
            }
            GroupValuesChoice.KeepAside -> done + "Its $values ${if (one) "is" else "are"} kept aside; ${count(valueCount, "page is", "pages are")} incomplete."
            GroupValuesChoice.Delete -> when {
                valueCount == 0 -> done + "Its ${count(keptCount, "value is", "values are")} shared and kept."
                keptCount == 0 -> done + "Its $values ${if (one) "was" else "were"} deleted."
                else -> done + "Its $values ${if (one) "was" else "were"} deleted, $keptCount kept (shared)."
            }
        }
    }

    /** An explicitly empty value in a dry run (`outline`, like the page's Empty placeholder). */
    const val EMPTY_VALUE: String = "Empty"

    /**
     * Why [name] can't be the new subproperty's name in a conversion to Group, or null if it can: blank, the refused
     * subproperty's own name ([refusedName], the sync conflict: it comes back too), or a name one of the group's
     * subproperties has ([taken], lowercase).
     */
    fun subpropertyNameError(name: String, taken: Set<String>, refusedName: String? = null): String? {
        val trimmed = name.trim()
        return when {
            trimmed.isEmpty() -> "Enter a name for the subproperty."
            refusedName != null && trimmed.equals(refusedName, ignoreCase = true) -> "“$refusedName” is being added too. Choose another name."
            trimmed.lowercase() in taken -> "There’s already a subproperty called “$trimmed”."
            else -> null
        }
    }

    /** A new type's stored name (spec "Creating a type"); then "Untitled type 2", "Untitled type 3", … (T6). */
    const val UNTITLED_TYPE: String = UNTITLED_TYPE_NAME

    const val OVERVIEW_TITLE: String = "Types"

    /** "5 types. A type is a set of properties a page can implement." */
    fun overviewSubtitle(typeCount: Int): String = "${count(typeCount, "type", "types")}. A type is a set of properties a page can implement."

    fun noFilterMatch(query: String): String = "No type matches “$query”."

    /** `6 properties · used by 6 pages · <description's first line>`. */
    fun overviewSupportingLine(summary: TypeSummary): String = buildList {
        add(count(summary.propertyCount, "property", "properties"))
        add("used by ${count(summary.pageCount, "page", "pages")}")
        summary.descriptionFirstLine?.takeIf { it.isNotBlank() }?.let(::add)
    }.joinToString(" · ")

    /** Search's type row: "Type · 6 properties · 6 pages". */
    fun searchDetail(summary: TypeSummary): String =
        "Type · ${count(summary.propertyCount, "property", "properties")} · ${count(summary.pageCount, "page", "pages")}"

    fun usedBy(pageCount: Int): String = "Used by ${count(pageCount, "page", "pages")}"

    fun incomplete(count: Int): String = "$count incomplete"

    const val NO_PROPERTIES: String = "No properties yet. Add the first one."

    const val NOT_USED: String = "Not used by any page yet. Add it to a page from the page’s “+ Add type” chip."

    const val DESCRIPTION_PLACEHOLDER: String = "Describe this type: what belongs here, how to fill it in…"

    const val DEFAULT_NOTE: String = "For new pages of this type, and when the type is added to a page."

    const val STARTS_EMPTY: String = "Starts empty."

    const val NONE_MISSING: String = "None (missing)"

    /** The Functions sheet's click with no open formula field (ui-types.md "Functions reference"). */
    const val NO_FORMULA_FIELD: String = "Open a computed property to insert into its formula."

    /** The note in place of the default value (ui-types.md "Expanded settings" 4), around the language's `?:`. */
    fun computedNote(elvis: String): List<Pair<String, Boolean>> = listOf(
        "Computed and read-only on pages, so it has no default value and no “Can be empty”. When there’s nothing to compute, it’s empty; give a fallback with " to false,
        elvis to true,
        ", e.g. " to false,
        "….avg(it.grade) $elvis 0" to true,
        "." to false,
    )

    const val FORMULA_PLACEHOLDER_START: String = "e.g. "

    /** The formula preview's states (ui-types.md "Preview states"). */
    const val PREVIEW_WRITE: String = "Write a formula to see its value on a page."

    fun previewNoPages(typeName: String): String = "No $typeName pages to preview on yet."

    const val PREVIEW_BROKEN: String = "No preview until the formula works."

    const val FORMULA_ERROR_NOTE: String = "Pages keep the last working formula."

    const val FUNCTIONS_SUB: String = "The formula language, with examples from Subject’s grade."

    const val FUNCTIONS_FOOT: String = "Formulas only read: no loops, no changes to pages. Click an example to insert it."

    fun nameTaken(name: String): String = "A type called “$name” already exists."

    /** ⋮ → Duplicate on a type whose copy does not fit one operation (T5; proposed wording). */
    fun tooLargeToDuplicate(name: String): String = "“$name” has too many properties to duplicate."

    fun propertyNameTaken(typeName: String, name: String): String = "$typeName already has “$name”."

    /** "2 subproperties (num, issued)", "subproperty num" (proposed wording). */
    private fun subpropertyList(subproperties: List<PropertyDefinition>): String {
        val names = subproperties.joinToString(", ") { it.name }
        return if (subproperties.size == 1) "subproperty $names" else "${subproperties.size} subproperties ($names)"
    }

    /** The retype dialog's line for Group → anything else: "The 2 subproperties (num, issued) of “ka” will be hidden until it’s a Group again." */
    fun dormantSubproperties(parentName: String, subproperties: List<PropertyDefinition>): String =
        "The ${subpropertyList(subproperties)} of “$parentName” will be hidden until it’s a Group again. Their values are kept."

    /** The retype dialog's line for back to Group: "The 2 subproperties (num, issued) of “ka” come back." */
    fun revivedSubproperties(parentName: String, subproperties: List<PropertyDefinition>): String =
        "The ${subpropertyList(subproperties)} of “$parentName” ${if (subproperties.size == 1) "comes" else "come"} back."

    /** The remove dialog's line for a Group property: "Its 2 subproperties (num, issued) go with it." */
    fun removedSubproperties(subproperties: List<PropertyDefinition>): String =
        "Its ${subpropertyList(subproperties)} ${if (subproperties.size == 1) "goes" else "go"} with it."

    /** "1 page", "2 pages". */
    fun count(number: Int, singular: String, plural: String): String = "$number ${if (number == 1) singular else plural}"

    /** "1 page uses", "6 pages use". */
    fun pagesUse(number: Int): String = if (number == 1) "1 page uses" else "$number pages use"
}

/**
 * Whether [name] is a fallback name: the title field then shows it as its placeholder and starts empty, like a page's
 * "Untitled" (proposed — for user review).
 */
fun isFallbackTypeName(name: String): Boolean = FallbackName.matches(name)

private val FallbackName = Regex("${Regex.escape(TypeTexts.UNTITLED_TYPE)}( [2-9]| [1-9][0-9]+)?")

/** What the collapsed property row shows as its type (spec: "Text", "Select (4 choices)", or a type tag). */
sealed interface PropertyTypeLabel {
    data class Plain(val text: String) : PropertyTypeLabel

    /** "Select" and "(n choices)", the count lighter. */
    data class Select(val choiceCount: Int) : PropertyTypeLabel

    /** An embedded type, shown as a tag. */
    data class Embedded(val typeName: String) : PropertyTypeLabel

    /**
     * "Computed · Number" ([resultType]: the working formula's result type), or "Computed · no formula yet" (70 %
     * opacity) while there is none ([resultType] null; ui-types.md "Computed properties").
     */
    data class Computed(val resultType: String?) : PropertyTypeLabel
}

/** [computedResult]: a computed property's result type label ("Number"), null without a working formula. */
fun propertyTypeLabel(valueType: ValueType, registry: TypeRegistry, computedResult: String? = null): PropertyTypeLabel = when (valueType) {
    is ValueType.Select -> PropertyTypeLabel.Select(valueType.choices.size)
    is ValueType.TypeRef -> PropertyTypeLabel.Embedded(registry.type(valueType.typeId)?.name.orEmpty())
    ValueType.Computed -> PropertyTypeLabel.Computed(computedResult)
    else -> PropertyTypeLabel.Plain(valueTypeName(valueType, registry))
}

/** A value type's name: the primitive's label ("Date & time"), a type's name, "List" or "List of Deadline". */
fun valueTypeName(valueType: ValueType, registry: TypeRegistry): String = when (valueType) {
    ValueType.Text -> PropertyPrimitive.Text.label
    ValueType.Number -> PropertyPrimitive.Number.label
    ValueType.Checkbox -> PropertyPrimitive.Checkbox.label
    ValueType.Date -> PropertyPrimitive.Date.label
    ValueType.DateTime -> PropertyPrimitive.DateTime.label
    is ValueType.Select -> PropertyPrimitive.Select.label
    ValueType.Group -> PropertyPrimitive.Group.label
    ValueType.Computed -> PropertyPrimitive.Computed.label
    ValueType.Tag -> PropertyPrimitive.Tag.label
    is ValueType.TypeRef -> registry.type(valueType.typeId)?.name.orEmpty()
    is ValueType.ListOf -> if (valueType.element == ValueType.Text) PropertyPrimitive.List.label else "List of ${valueTypeName(valueType.element, registry)}"
}

/** The small read-only tags of a collapsed property (spec "Markers"): only the switches that are on. */
data class PropertyMarkers(val preview: Boolean, val canBeEmpty: Boolean, val shared: Boolean) {
    val isEmpty: Boolean get() = !preview && !canBeEmpty && !shared
}

/**
 * A Group property is never empty itself (VISION §3 "Groups are containers"): it has no "Can be empty" marker. A
 * computed one is never empty or shareable either: only Preview can apply (ui-types.md "Computed properties").
 */
val PropertyDefinition.markers: PropertyMarkers
    get() = PropertyMarkers(preview = preview, canBeEmpty = allowsEmpty, shared = isShareable)

/**
 * Whether the property has the "Can be empty" setting: not a Group property, top-level or child (a group is a container,
 * only its subproperties are missing or empty; VISION §3 "Groups are containers").
 */
val PropertyDefinition.offersCanBeEmpty: Boolean get() = !isGroup && !isComputed

/** Whether the property has the "Shareable" setting: not a computed one (nothing is stored, nothing to merge). */
val PropertyDefinition.offersShareable: Boolean get() = !isComputed

/**
 * The Type field's choices for a property of [typeId] (spec: the add row's dropdown without the types that would create
 * an embedding cycle: the type itself and every type that contains it), ranked by [usage] (B5) like the page's.
 */
fun typeChoicesFor(typeId: TypeId, registry: TypeRegistry, usage: PropertyUsage?): List<TypeChoice> {
    val excluded = registry.typesContaining(typeId) + typeId
    val primitives = PropertyPrimitive.entries.map(::typeChoiceOf)
    val types = registry.liveTypes().filter { it.id !in excluded }
        .map { type ->
            val hint = registry.liveProperties(type.id).joinToString(", ") { it.name }.ifEmpty { "No properties yet" }
            TypeChoice(TypeChoiceKey.Type(type.id), type.name, PropertyIcon.Type(type.icon), hint)
        }
    val counts = if (usage == null) emptyMap() else rankTypeChoices(registry, usage).associate { it.choice.key to it.count }
    return (primitives + types).sortedByDescending { counts[it.key] ?: 0 }
}

/** The key of [valueType] in the Type field (a list is "List", an instance its type). */
fun choiceKeyOf(valueType: ValueType): TypeChoiceKey = when (valueType) {
    ValueType.Text -> TypeChoiceKey.Primitive(PropertyPrimitive.Text)
    ValueType.Number -> TypeChoiceKey.Primitive(PropertyPrimitive.Number)
    ValueType.Checkbox -> TypeChoiceKey.Primitive(PropertyPrimitive.Checkbox)
    ValueType.Date -> TypeChoiceKey.Primitive(PropertyPrimitive.Date)
    ValueType.DateTime -> TypeChoiceKey.Primitive(PropertyPrimitive.DateTime)
    is ValueType.Select -> TypeChoiceKey.Primitive(PropertyPrimitive.Select)
    is ValueType.ListOf -> TypeChoiceKey.Primitive(PropertyPrimitive.List)
    ValueType.Group -> TypeChoiceKey.Primitive(PropertyPrimitive.Group)
    ValueType.Computed -> TypeChoiceKey.Primitive(PropertyPrimitive.Computed)
    ValueType.Tag -> TypeChoiceKey.Primitive(PropertyPrimitive.Tag)
    is ValueType.TypeRef -> TypeChoiceKey.Type(valueType.typeId)
}

/** A position between the properties around [toIndex] once the property at [fromIndex] has left its place. */
fun movedPosition(properties: List<PropertyDefinition>, fromIndex: Int, toIndex: Int): FractionalIndex? {
    if (fromIndex == toIndex || fromIndex !in properties.indices) return null
    val others = properties.toMutableList().apply { removeAt(fromIndex) }
    val target = toIndex.coerceIn(0, others.size)
    val before = others.getOrNull(target - 1)?.position
    val after = others.getOrNull(target)?.position
    // Positions can tie (concurrent edits): then place after the lower one.
    if (before != null && after != null && before >= after) return FractionalIndex.between(before, null)
    return FractionalIndex.between(before, after)
}

/** A new last position among [properties]. */
fun appendPosition(properties: List<PropertyDefinition>): FractionalIndex =
    FractionalIndex.between(properties.maxOfOrNull { it.position }, null)

// region Icon picker

/** One section of the picker's grid (no title: the query's matches). */
data class IconSection(val title: String?, val icons: List<String>)

/** What the picker shows for a query: the sections (empty: nothing matches) and the footer's count. */
data class IconPickerContent(val sections: List<IconSection>, val countText: String) {
    /** Every cell in order, for the arrow keys. */
    val cells: List<String> get() = sections.flatMap { it.icons }
}

/** How many icons "Suggested for “…”" shows at most. */
const val MAX_SUGGESTED_ICONS: Int = 16

/** Whether [icon]'s name (underscores as spaces) or keywords contain [word] (lowercase). */
fun iconMatches(icon: String, word: String): Boolean =
    (icon.replace('_', ' ') + " " + TypeSymbols.keywords[icon].orEmpty()).contains(word)

/**
 * The picker's content (spec "Icon picker"): without a query, "Suggested for “Book”" (icons matching a word of the
 * type's name of 3+ letters, up to 16) then "All icons"; with a query, the matches only.
 */
fun iconPickerContent(query: String, typeName: String, icons: List<String> = TypeSymbols.pickerNames): IconPickerContent {
    val needle = query.trim().lowercase()
    if (needle.isEmpty()) {
        val words = typeName.lowercase().split(Regex("[^a-z]+")).filter { it.length > 2 }
        val suggested = icons.filter { icon -> words.any { iconMatches(icon, it) } }.take(MAX_SUGGESTED_ICONS)
        val sections = buildList {
            if (suggested.isNotEmpty()) add(IconSection("Suggested for “$typeName”", suggested))
            add(IconSection("All icons", icons))
        }
        return IconPickerContent(sections, "${icons.size} icons")
    }
    val hits = icons.filter { iconMatches(it, needle) }
    return IconPickerContent(if (hits.isEmpty()) emptyList() else listOf(IconSection(null, hits)), if (hits.size == 1) "1 match" else "${hits.size} matches")
}

fun noIconMatch(query: String): String = "No icon matches “$query”."

// endregion

// region Search (Ctrl+K)

/** How many types the All scope lists at most, on a strong match. */
const val MAX_STRONG_TYPE_MATCHES: Int = 3

/** The All scope's rule: the name equals the query, or starts with it and the query has at least 3 characters. */
fun isStrongTypeMatch(name: String, query: String): Boolean {
    val needle = query.trim()
    if (needle.isEmpty()) return false
    return name.equals(needle, ignoreCase = true) || (needle.length >= 3 && name.startsWith(needle, ignoreCase = true))
}

// endregion

// region Values (dialogs, defaults)

/** A value as the dialogs show it; a select's label from [valueType]. */
fun valueText(value: PropertyValue, valueType: ValueType?): String = when (value) {
    is PropertyValue.Text -> value.text
    is PropertyValue.Number -> value.number
    is PropertyValue.Checkbox -> if (value.checked) "Checked" else "Unchecked"
    is PropertyValue.Date -> CalendarDate.parse(value.date)?.let(::formatDate) ?: value.date
    is PropertyValue.DateTime -> formatDateTime(value.dateTime) ?: value.dateTime
    is PropertyValue.Select -> (valueType as? ValueType.Select)?.choices?.firstOrNull { it.id == value.choiceId }?.label ?: value.choiceId.value
    is PropertyValue.Tag -> value.tag
    PropertyValue.Empty -> "Empty"
    PropertyValue.ListValue -> "List"
    PropertyValue.Group -> "Group"
    is PropertyValue.Instance -> "Instance"
}

/** The retype dialog's body (spec "Retype"). */
fun retypeSummary(preview: ConversionPreview): RetypeSummary {
    val pages = (preview.converts.map { it.pageId } + preview.fails.map { it.pageId }).distinct().size
    return RetypeSummary(pageCount = pages, converting = preview.converts.size, failing = preview.fails.size)
}

/** The counts the retype dialog states: "4 pages have a value. 2 convert, 2 don’t: …". */
data class RetypeSummary(val pageCount: Int, val converting: Int, val failing: Int) {
    val lead: String get() = (if (pageCount == 1) "1 page has a value. " else "$pageCount pages have a value. ") + "$converting convert"

    /** "2 don’t" (in `error`), or null when everything converts. */
    val failingText: String? get() = if (failing == 0) null else "$failing ${if (failing == 1) "doesn’t" else "don’t"}"

    val tail: String
        get() = if (failing == 0) {
            "."
        } else {
            ": ${if (failing == 1) "that page becomes incomplete and keeps" else "those pages become incomplete and keep"} the old value beside the new one, so nothing is lost."
        }
}

// endregion
