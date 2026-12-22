package io.hiki.app.properties

import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.properties.PageValueTree
import io.hiki.core.properties.PropertyEntry
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.properties.instanceIssues
import io.hiki.core.properties.kindMatches

/*
 * The page-properties view model (hiki/docs/ui-properties.md): a pure function of the backend snapshot, so every rule
 * about what a row shows is testable without Compose.
 */

/** The leading icon of a row or a type choice (spec "Rows": primitive icons; a type instance gets the type's icon). */
sealed interface PropertyIcon {
    data object Text : PropertyIcon

    data object Number : PropertyIcon

    data object Checkbox : PropertyIcon

    data object Date : PropertyIcon

    data object DateTime : PropertyIcon

    data object Select : PropertyIcon

    data object List : PropertyIcon

    data object Group : PropertyIcon

    /** A `Tag` value (G30): `sell`, as the database header's tags (`tag` is Number's). */
    data object Tag : PropertyIcon
    /** A computed property in the type editor and its Type field (`function`; ui-types.md "Computed properties"). */
    data object Computed : PropertyIcon

    /** A type (chips, segment headers, instances): its `TypeDefinition.icon`, a Material Symbols name, or null. */
    data class Type(val symbol: String?) : PropertyIcon
}

/** What a row's value shows (spec "Values"). */
sealed interface RowDisplay {
    /** A text or number value, edited in place. */
    data class Text(val text: String) : RowDisplay

    data class Checkbox(val checked: Boolean) : RowDisplay

    /** A date or date-time, formatted ("21 Nov 2026"). */
    data class Date(val text: String) : RowDisplay

    data class Select(val label: String) : RowDisplay

    /** A `Tag` value (§1.10): `#physics`, picked with the tag picker. */
    data class Tag(val tag: String) : RowDisplay

    /** A list's elements as input chips. */
    data class Items(val items: List<ListItem>) : RowDisplay

    /** A type instance ([typeName] for its tag) or an untyped group: summary and missing count while collapsed. */
    data class Container(val typeName: String?, val summary: String, val missingCount: Int) : RowDisplay

    /** Explicitly empty: "Empty" in `outline`. */
    data object Empty : RowDisplay

    /** Required and not set (or empty where empty isn't allowed): warning + "Missing" in `error`. */
    data object Missing : RowDisplay

    /** A value of another kind than declared (e.g. after a retype it didn't survive): shown as it is, with a warning. */
    data class Mismatch(val text: String) : RowDisplay

    /**
     * A computed property's value (ui-properties.md "Computed properties on pages"): read-only, never missing or empty;
     * [text] "–" when there is nothing to compute; [error] the formula's error ("Formula error").
     */
    data class Computed(val text: String, val error: String? = null) : RowDisplay
}

/** One list element, shown as an input chip. */
data class ListItem(val path: ValuePath, val text: String)

/** One property row (top level or nested). */
data class PropertyRow(
    val path: ValuePath,
    val name: String,
    /** 0 at the top level; nesting indents the label 20 dp per level. */
    val depth: Int,
    val icon: PropertyIcon,
    /** What the value should be: the declared type, or for an own property its current (or intended) kind. */
    val valueType: ValueType,
    val display: RowDisplay,
    /** The live value row, null if missing. */
    val row: PropertyValueRow?,
    /** Whether clearing makes it *Empty* (true) or *missing* (false). Own properties may always be empty. */
    val mayBeEmpty: Boolean,
    /** An own (ad-hoc) property, also a value kept after its type left the page. */
    val isOwn: Boolean,
    /** The type whose segment shows this top-level row; null for own and nested rows. */
    val ownerTypeId: TypeId?,
    /** The definition behind a typed row (Edit type "…", Preview → All pages). */
    val definition: PropertyDefinition?,
    /** Drawn with a `primary` name: the collapsed preview shows it. */
    val isPreview: Boolean,
    /** Child rows of an instance or group (shown when the row is opened). */
    val children: List<PropertyRow>,
) {
    val isTopLevel: Boolean get() = depth == 0
    val isContainer: Boolean get() = valueType is ValueType.TypeRef || valueType == ValueType.Group
    val hasValue: Boolean get() = row != null && row.value != PropertyValue.Empty

    /**
     * The row menu's "Set to empty": a value (not a group or instance) that may be empty and isn't Empty yet, missing
     * included (a never-filled number can be marked empty on purpose).
     */
    val offersSetToEmpty: Boolean get() = !isContainer && mayBeEmpty && row?.value != PropertyValue.Empty

    /** A group (typed or own): never Empty or Missing itself, only its fields are (VISION §3 "Groups are containers"). */
    val isGroup: Boolean get() = valueType == ValueType.Group

    /**
     * Whether its children can be opened: an instance or group with a value, and a typed group without one (its
     * subproperties show, missing ones included; VISION §3).
     */
    val canOpen: Boolean get() = isContainer && (row != null || (isGroup && children.isNotEmpty()))
}

/** A type's segment (expanded body); [icon] is the type's Material Symbols name. */
data class TypeSection(val typeId: TypeId, val name: String, val icon: String?, val missingCount: Int, val rows: List<PropertyRow>)

/** A type chip above the container. */
data class TypeChip(val typeId: TypeId, val name: String, val icon: String?, val isIncomplete: Boolean, val missingCount: Int)

/** A type offered by "+ Add type", with its property names as a hint. */
data class AddableType(val typeId: TypeId, val name: String, val icon: String?, val hint: String)

/** One item of a collapsed preview line (spec "Preview properties"). */
sealed interface PreviewItem {
    /** `name value`. */
    data class Value(val name: String, val text: String) : PreviewItem

    /** A checkbox: no name, the value as text (`done` / `not done`). */
    data class Checkbox(val text: String) : PreviewItem

    /** `due missing`, "missing" in `error`. */
    data class Missing(val name: String) : PreviewItem

    /** `series empty`, "empty" in `outline`. */
    data class Empty(val name: String) : PreviewItem

    /** A computed value: `grade fx 2.3` (ui-properties.md); [error]: "Formula error" in `error`. */
    data class Computed(val name: String, val text: String, val error: Boolean = false) : PreviewItem
}

/** One collapsed preview line: the type's name (or "Own") and its items. */
data class PreviewLine(val label: String, val items: List<PreviewItem>)

/** A choice of the add row's type dropdown and the "Choose a type" dialog. */
data class TypeChoice(
    val key: TypeChoiceKey,
    val label: String,
    val icon: PropertyIcon,
    val description: String,
    /** Extra search words (lowercase synonyms such as "choices" for Select); never shown. */
    val keywords: List<String> = emptyList(),
) {
    val isPrimitive: Boolean get() = key is TypeChoiceKey.Primitive

    /**
     * Whether the type search's [query] finds this choice: the label contains it, or a keyword starts with it ("cho",
     * "choices" and "option" find Select). An empty query matches everything.
     */
    fun matches(query: String): Boolean {
        val wanted = query.trim()
        if (wanted.isEmpty()) return true
        return label.contains(wanted, ignoreCase = true) || keywords.any { it.startsWith(wanted, ignoreCase = true) }
    }
}

/** The type picker's entry for [primitive], with its search keywords. */
fun typeChoiceOf(primitive: PropertyPrimitive): TypeChoice =
    TypeChoice(TypeChoiceKey.Primitive(primitive), primitive.label, primitive.icon, primitive.description, primitive.keywords)

/** A value of the remove-type dialog's list. */
data class TypeValue(val name: String, val text: String)

/** Everything the properties section draws. */
data class PropertiesView(
    /** The page's tags (B4). */
    val tags: List<String>,
    val chips: List<TypeChip>,
    val types: List<TypeSection>,
    val own: List<PropertyRow>,
    val preview: List<PreviewLine>,
    /** The number of completeness issues (the badge's tooltip); 0 = complete, no badge. */
    val issueCount: Int,
    val addableTypes: List<AddableType>,
    val typeChoices: List<TypeChoice>,
) {
    /** No tags, no types, no properties: the page shows the light row of actions instead of the container (proposed). */
    val isBare: Boolean get() = tags.isEmpty() && chips.isEmpty() && types.isEmpty() && own.isEmpty()
}

/**
 * Builds the view from [snapshot]. [typeUsage] ranks the add row's type dropdown (B5; empty until the add row has
 * loaded the collection's usage).
 */
fun buildPropertiesView(snapshot: PagePropertiesSnapshot, typeUsage: Map<TypeChoiceKey, Int> = emptyMap()): PropertiesView {
    val builder = RowBuilder(snapshot)
    val properties = snapshot.properties
    val registry = snapshot.registry
    // The preview as the backend resolves it (B3): a line per type (in the page's type order), then "Own".
    val previewGroups: List<Pair<TypeId?, List<ValuePath>>> =
        snapshot.preview.typeLines.map { line -> line.typeId to line.items.map { it.path } } +
            listOf(null to snapshot.preview.ownItems.map { it.path })
    val previewed: Set<Pair<TypeId?, ValuePath>> = previewGroups.flatMap { (typeId, paths) -> paths.map { typeId to it } }.toSet()
    // What each item is called (`PreviewItem.label`): the preview name, else the name (`ka.num` for a subproperty).
    val previewLabels: Map<Pair<TypeId?, ValuePath>, String> =
        snapshot.preview.typeLines.flatMap { line -> line.items.map { (line.typeId to it.path) to it.label } }.toMap() +
            snapshot.preview.ownItems.associate { (null to it.path) to it.label }

    // In the page's order of types (the order they were added, `PageProperties.activeTypes`).
    // Nested rows are previewed too (VISION.md §3, 2026-11-15): marked through the tree, under their top-level line.
    fun marked(row: PropertyRow, typeId: TypeId?): PropertyRow =
        row.copy(isPreview = (typeId to row.path) in previewed, children = row.children.map { marked(it, typeId) })
    val types = properties.activeTypes.map { typeId ->
        val rows = registry.liveProperties(typeId).map { property ->
            marked(builder.declaredRow(property, ValuePath.ROOT, depth = 0, ownerTypeId = typeId), typeId)
        }
        val type = registry.type(typeId)
        TypeSection(typeId, type?.name.orEmpty(), type?.icon, properties.completeness[typeId]?.issues?.size ?: 0, rows)
    }
    val own = properties.entries.filter { it.isAdHoc && it.row != null }.map { entry ->
        marked(builder.ownRow(entry.row!!, entry.name, depth = 0, entry), null)
    }
    val chips = types.map { section -> TypeChip(section.typeId, section.name, section.icon, section.missingCount > 0, section.missingCount) }
    val activeTypes = properties.activeTypes.toSet()
    val addable = registry.allTypes.filter { !it.deleted && it.id !in activeTypes }
        .sortedWith(compareBy({ it.name.lowercase() }, { it.id.value }))
        .map { type -> AddableType(type.id, type.name, type.icon, registry.liveProperties(type.id).joinToString(", ") { it.name }) }

    val preview = previewGroups.mapNotNull { (typeId, paths) ->
        val rows = if (typeId == null) own else types.firstOrNull { it.typeId == typeId }?.rows.orEmpty()
        val items = paths.mapNotNull { path -> findRow(rows, path)?.let { previewItem(it, previewLabels[typeId to path] ?: it.name) } }
        if (items.isEmpty()) return@mapNotNull null
        val label = if (typeId == null) OWN_PREVIEW_LABEL else registry.type(typeId)?.name.orEmpty()
        PreviewLine(label, items)
    }
    return PropertiesView(
        tags = snapshot.tags,
        chips = chips,
        types = types,
        own = own,
        preview = preview,
        issueCount = properties.completeness.values.sumOf { it.issues.size },
        addableTypes = addable,
        typeChoices = rankedTypeChoices(snapshot, typeUsage),
    )
}

/** The label of the own properties' preview line. */
const val OWN_PREVIEW_LABEL: String = "Own"

/** How a row reads as text: in the preview, a container's summary and the remove dialog. Null when missing. */
fun valueText(row: PropertyRow): String? = when (val display = row.display) {
    is RowDisplay.Text -> display.text
    is RowDisplay.Checkbox -> if (display.checked) row.name else "not ${row.name}"
    is RowDisplay.Date -> display.text
    is RowDisplay.Select -> display.label
    is RowDisplay.Tag -> TagPicker.label(display.tag)
    is RowDisplay.Items -> display.items.joinToString(", ") { it.text }
    is RowDisplay.Container -> display.summary.ifEmpty { "Empty" }
    RowDisplay.Empty -> "Empty"
    RowDisplay.Missing -> null
    is RowDisplay.Mismatch -> display.text
    is RowDisplay.Computed -> if (display.error != null) FORMULA_ERROR else display.text
}

/** The row at [path] among [rows] and their children (the preview names nested properties too). */
private fun findRow(rows: List<PropertyRow>, path: ValuePath): PropertyRow? =
    rows.firstNotNullOfOrNull { row -> if (row.path == path) row else findRow(row.children, path) }

/**
 * A preview item called [label] (the backend's `PreviewItem.label`: the preview name, e.g. "KA number" for `ka.num`,
 * VISION.md §3, else the name); a checkbox reads `label` / `not label` too.
 */
private fun previewItem(row: PropertyRow, label: String): PreviewItem? {
    val shown = row.copy(name = label)
    // A group shows only with something in it; its fields' states show as their own items (VISION §3).
    if (row.isGroup) return (row.display as? RowDisplay.Container)?.summary?.takeIf { it.isNotEmpty() }?.let { PreviewItem.Value(label, it) }
    return when (val display = row.display) {
        RowDisplay.Missing -> PreviewItem.Missing(label)
        RowDisplay.Empty -> PreviewItem.Empty(label)
        is RowDisplay.Checkbox -> PreviewItem.Checkbox(valueText(shown)!!)
        is RowDisplay.Container -> if (display.summary.isEmpty()) PreviewItem.Empty(label) else PreviewItem.Value(label, display.summary)
        is RowDisplay.Computed -> PreviewItem.Computed(label, if (display.error != null) FORMULA_ERROR else display.text, error = display.error != null)
        else -> PreviewItem.Value(label, valueText(shown).orEmpty())
    }
}

/**
 * The type dropdown's choices: the primitives in their fixed order, then the live types by name, ranked by
 * [typeUsage] (B5; most used first, ties keep that order).
 */
fun rankedTypeChoices(snapshot: PagePropertiesSnapshot, typeUsage: Map<TypeChoiceKey, Int>): List<TypeChoice> {
    val registry = snapshot.registry
    // A page's own property is never computed (computed properties live on types, VISION §4).
    val primitives = OwnPropertyPrimitives.map(::typeChoiceOf)
    val types = registry.allTypes.filter { !it.deleted }
        .sortedWith(compareBy({ it.name.lowercase() }, { it.id.value }))
        .map { type ->
            TypeChoice(TypeChoiceKey.Type(type.id), type.name, PropertyIcon.Type(type.icon),registry.liveProperties(type.id).joinToString(", ") { it.name })
        }
    return (primitives + types).sortedByDescending { typeUsage[it.key] ?: 0 }
}

val PropertyPrimitive.icon: PropertyIcon
    get() = when (this) {
        PropertyPrimitive.Text -> PropertyIcon.Text
        PropertyPrimitive.Number -> PropertyIcon.Number
        PropertyPrimitive.Checkbox -> PropertyIcon.Checkbox
        PropertyPrimitive.Date -> PropertyIcon.Date
        PropertyPrimitive.DateTime -> PropertyIcon.DateTime
        PropertyPrimitive.Select -> PropertyIcon.Select
        PropertyPrimitive.Tag -> PropertyIcon.Tag
        PropertyPrimitive.List -> PropertyIcon.List
        PropertyPrimitive.Group -> PropertyIcon.Group
        PropertyPrimitive.Computed -> PropertyIcon.Computed
    }

/** The value type an own property of [key] gets. */
fun TypeChoiceKey.valueType(): ValueType = when (this) {
    is TypeChoiceKey.Type -> ValueType.TypeRef(typeId)
    is TypeChoiceKey.Primitive -> when (primitive) {
        PropertyPrimitive.Text -> ValueType.Text
        PropertyPrimitive.Number -> ValueType.Number
        PropertyPrimitive.Checkbox -> ValueType.Checkbox
        PropertyPrimitive.Date -> ValueType.Date
        PropertyPrimitive.DateTime -> ValueType.DateTime
        // An own select starts without choices; "Create “…”" in its menu adds them (they live in its declaration).
        PropertyPrimitive.Select -> ValueType.Select(emptyList())
        PropertyPrimitive.Tag -> ValueType.Tag
        PropertyPrimitive.List -> ValueType.ListOf(ValueType.Text)
        PropertyPrimitive.Group -> ValueType.Group
        PropertyPrimitive.Computed -> ValueType.Computed
    }
}

/** The icon of a value of this type; an instance gets its type's icon from [registry]. */
fun ValueType.icon(registry: TypeRegistry? = null): PropertyIcon = when (this) {
    ValueType.Text -> PropertyIcon.Text
    ValueType.Number -> PropertyIcon.Number
    ValueType.Checkbox -> PropertyIcon.Checkbox
    ValueType.Date -> PropertyIcon.Date
    ValueType.DateTime -> PropertyIcon.DateTime
    is ValueType.Select -> PropertyIcon.Select
    is ValueType.ListOf -> PropertyIcon.List
    ValueType.Group -> PropertyIcon.Group
    // The type editor's `function`; a page's row shows the result type's icon instead (ui-properties.md).
    ValueType.Computed -> PropertyIcon.Computed
    ValueType.Tag -> PropertyIcon.Tag
    is ValueType.TypeRef -> PropertyIcon.Type(registry?.type(typeId)?.icon)
}

/**
 * The values the remove-type dialog lists for [typeId]: the type's slots with a live value, except shareable slots
 * another active type of the page still reads (they stay either way, as in `planRemoveType`).
 */
fun valuesOfType(view: PropertiesView, snapshot: PagePropertiesSnapshot, typeId: TypeId): List<TypeValue> {
    val section = view.types.firstOrNull { it.typeId == typeId } ?: return emptyList()
    val stillRead = snapshot.properties.activeTypes.filter { it != typeId }
        .flatMap { snapshot.registry.liveProperties(it) }.mapTo(HashSet()) { it.slotSegment }
    return section.rows.filter { it.row != null && it.path.last !in stillRead }
        .map { TypeValue(it.name, valueText(it).orEmpty()) }
}

/** Builds rows from one snapshot. */
private class RowBuilder(private val snapshot: PagePropertiesSnapshot) {
    private val tree = PageValueTree(snapshot.pageId, snapshot.rows)
    private val registry = snapshot.registry

    /** The page's entries at every depth by path: a live group's fields come from its entry (§1.8). */
    private val entriesByPath: Map<String, PropertyEntry> = buildMap {
        fun index(entries: List<PropertyEntry>) {
            for (entry in entries) {
                put(entry.path.storageKey, entry)
                index(entry.children)
            }
        }
        index(snapshot.properties.entries)
    }

    fun declaredRow(property: PropertyDefinition, containerPath: ValuePath, depth: Int, ownerTypeId: TypeId?): PropertyRow {
        val path = containerPath.child(property.slotSegment)
        if (property.isComputed) return computedRow(property, path, depth, ownerTypeId)
        val row = tree.live(path)
        val valueType = property.valueType
        if (valueType == ValueType.Group && (row == null || row.value == PropertyValue.Empty)) return absentGroupRow(property, path, row, depth, ownerTypeId)
        val display = when {
            row == null -> RowDisplay.Missing
            row.value == PropertyValue.Empty -> if (property.allowsEmpty) RowDisplay.Empty else RowDisplay.Missing
            !kindMatches(row.value, valueType) -> RowDisplay.Mismatch(plainText(row, property.name))
            else -> display(row, valueType, property.name)
        }
        return PropertyRow(
            path = path,
            name = property.name,
            depth = depth,
            icon = valueType.icon(registry),
            valueType = valueType,
            display = display,
            row = row,
            mayBeEmpty = property.allowsEmpty,
            isOwn = false,
            ownerTypeId = ownerTypeId,
            definition = property,
            isPreview = false,
            children = if (row != null && kindMatches(row.value, valueType)) children(row, depth, property) else emptyList(),
        ).withGroupMissingCount()
    }

    /**
     * A computed property (ui-properties.md "Computed properties on pages"): nothing stored (a value found at its slot is
     * a separate detached entry); its value from `engine.observeComputed` at [path]; the result type's icon.
     */
    private fun computedRow(property: PropertyDefinition, path: ValuePath, depth: Int, ownerTypeId: TypeId?): PropertyRow {
        val result = snapshot.computedValues[path]?.result
        val display = when (result) {
            is io.hiki.core.databases.ComputedResult.Error -> RowDisplay.Computed("–", result.message)
            else -> RowDisplay.Computed(computedResultText(result) ?: "–")
        }
        return PropertyRow(
            path = path,
            name = property.name,
            depth = depth,
            icon = computedIcon(snapshot.computedSchema?.resultType(property.id)),
            valueType = ValueType.Computed,
            display = display,
            row = null,
            mayBeEmpty = false,
            isOwn = false,
            ownerTypeId = ownerTypeId,
            definition = property,
            isPreview = false,
            children = emptyList(),
        )
    }

    /**
     * A typed Group property without a group on the page (no row, or an empty one): it is simply there (VISION §3), so
     * it shows its subproperties, missing ones included, and how many are missing; never "Missing" itself.
     */
    private fun absentGroupRow(property: PropertyDefinition, path: ValuePath, row: PropertyValueRow?, depth: Int, ownerTypeId: TypeId?): PropertyRow {
        val children = declaredThenOwn(registry.liveChildren(property.id), path, depth)
        val summary = children.mapNotNull(::valueText).filter { it != "Empty" }.take(SUMMARY_VALUES).joinToString(" · ")
        return PropertyRow(
            path = path,
            name = property.name,
            depth = depth,
            icon = ValueType.Group.icon(registry),
            valueType = ValueType.Group,
            display = RowDisplay.Container(null, summary, missingAmong(children)),
            row = row,
            mayBeEmpty = false,
            isOwn = false,
            ownerTypeId = ownerTypeId,
            definition = property,
            isPreview = false,
            children = children,
        )
    }

    /** A group's missing count from its rows (missing fields, and what is missing inside nested containers). */
    private fun PropertyRow.withGroupMissingCount(): PropertyRow {
        val container = display as? RowDisplay.Container ?: return this
        if (!isGroup || children.isEmpty()) return this
        return copy(display = container.copy(missingCount = maxOf(container.missingCount, missingAmong(children))))
    }

    private fun missingAmong(rows: List<PropertyRow>): Int = rows.sumOf { child ->
        when (val display = child.display) {
            RowDisplay.Missing -> 1
            is RowDisplay.Container -> display.missingCount
            else -> 0
        }
    }

    fun ownRow(row: PropertyValueRow, name: String, depth: Int, entry: PropertyEntry? = null): PropertyRow {
        // Its declaration (`value.declare`, "+ Add property"), else that of the property it was detached from.
        val valueType = ownValueType(row, entry?.valueType ?: row.declaredType)
        val display = when {
            // An own group is never Empty itself (VISION §3): an empty one is a group with nothing in it.
            row.value == PropertyValue.Empty && valueType == ValueType.Group -> RowDisplay.Container(null, "", 0)
            row.value == PropertyValue.Empty -> RowDisplay.Empty
            else -> display(row, valueType, name)
        }
        return PropertyRow(
            path = row.path,
            name = name,
            depth = depth,
            icon = valueType.icon(registry),
            valueType = valueType,
            display = display,
            row = row,
            mayBeEmpty = valueType != ValueType.Group,
            isOwn = true,
            ownerTypeId = null,
            definition = null,
            isPreview = false,
            children = children(row, depth),
        )
    }

    /** An own value's type: its own kind (a select's choices and a list's element from [declared]); an empty one its declared type, else text. */
    private fun ownValueType(row: PropertyValueRow, declared: ValueType?): ValueType = when (val value = row.value) {
        is PropertyValue.Text -> ValueType.Text
        is PropertyValue.Number -> ValueType.Number
        is PropertyValue.Checkbox -> ValueType.Checkbox
        is PropertyValue.Date -> ValueType.Date
        is PropertyValue.DateTime -> ValueType.DateTime
        is PropertyValue.Tag -> ValueType.Tag
        is PropertyValue.Select -> declared as? ValueType.Select ?: ValueType.Select(emptyList())
        PropertyValue.ListValue -> declared as? ValueType.ListOf ?: ValueType.ListOf(elementTypeOf(row.path))
        PropertyValue.Group -> ValueType.Group
        is PropertyValue.Instance -> ValueType.TypeRef(value.typeId)
        PropertyValue.Empty -> declared ?: ValueType.Text
    }

    private fun elementTypeOf(listPath: ValuePath): ValueType =
        tree.children(listPath).firstOrNull()?.let { ownValueType(it, null) } ?: ValueType.Text

    private fun display(row: PropertyValueRow, valueType: ValueType, name: String): RowDisplay = when (val value = row.value) {
        is PropertyValue.Text -> RowDisplay.Text(value.text)
        is PropertyValue.Number -> RowDisplay.Text(value.number)
        is PropertyValue.Checkbox -> RowDisplay.Checkbox(value.checked)
        is PropertyValue.Date -> RowDisplay.Date(CalendarDate.parse(value.date)?.let(::formatDate) ?: value.date)
        is PropertyValue.DateTime -> RowDisplay.Date(formatDateTime(value.dateTime) ?: value.dateTime)
        is PropertyValue.Select -> RowDisplay.Select(choiceLabel(valueType, value) ?: value.choiceId.value)
        is PropertyValue.Tag -> RowDisplay.Tag(value.tag)
        PropertyValue.ListValue -> RowDisplay.Items(
            tree.children(row.path).filter { it.path.last is PathSegment.Element }
                .map { element -> ListItem(element.path, plainText(element, name)) },
        )
        PropertyValue.Group, is PropertyValue.Instance -> {
            val children = children(row, depth = 0)
            val summary = children.mapNotNull(::valueText).filter { it != "Empty" }.take(SUMMARY_VALUES).joinToString(" · ")
            val typeName = (value as? PropertyValue.Instance)?.let { registry.type(it.typeId)?.name.orEmpty() }
            RowDisplay.Container(typeName, summary, missingInside(row))
        }
        PropertyValue.Empty -> RowDisplay.Empty
    }

    private fun choiceLabel(valueType: ValueType, value: PropertyValue.Select): String? =
        (valueType as? ValueType.Select)?.choices?.firstOrNull { it.id == value.choiceId }?.label

    /** The value as plain text whatever its kind (mismatches, list elements). */
    private fun plainText(row: PropertyValueRow, name: String): String = when (val value = row.value) {
        is PropertyValue.Text -> value.text
        is PropertyValue.Number -> value.number
        is PropertyValue.Checkbox -> if (value.checked) name else "not $name"
        is PropertyValue.Date -> CalendarDate.parse(value.date)?.let(::formatDate) ?: value.date
        is PropertyValue.DateTime -> formatDateTime(value.dateTime) ?: value.dateTime
        is PropertyValue.Select -> value.choiceId.value
        is PropertyValue.Tag -> value.tag
        PropertyValue.Empty -> "Empty"
        PropertyValue.Group, PropertyValue.ListValue, is PropertyValue.Instance -> ""
    }

    /**
     * The child rows of an instance (its type's properties, then extra own values) or a group: a typed Group property
     * ([definition]) shows the subproperties its type defines, missing ones included, then any extra own values. A
     * group the page resolves ([PropertyEntry.children]: merged shareable parents, detached fields) is read from there;
     * one inside an instance from [definition]'s live subproperties.
     */
    private fun children(row: PropertyValueRow, depth: Int, definition: PropertyDefinition? = null): List<PropertyRow> = when (val value = row.value) {
        is PropertyValue.Instance -> declaredThenOwn(registry.liveProperties(value.typeId), row.path, depth)
        PropertyValue.Group -> entriesByPath[row.path.storageKey]?.takeIf { it.row?.value == PropertyValue.Group }
            ?.let { entry -> entryRows(entry.children, depth) }
            ?: declaredThenOwn(definition?.let { registry.liveChildren(it.id) }.orEmpty(), row.path, depth)
        else -> emptyList()
    }

    /** Rows for a group's resolved fields: declared ones (missing included) as typed rows, the others as own rows. */
    private fun entryRows(entries: List<PropertyEntry>, depth: Int): List<PropertyRow> = entries.mapNotNull { entry ->
        val declared = entry.declaredBy.firstOrNull()
        when {
            declared != null -> declaredRow(declared, entry.path.parent!!, depth + 1, ownerTypeId = null)
            else -> entry.row?.let { ownRow(it, entry.name, depth + 1, entry) }
        }
    }

    private fun declaredThenOwn(definitions: List<PropertyDefinition>, path: ValuePath, depth: Int): List<PropertyRow> {
        val declared = definitions.map { declaredRow(it, path, depth + 1, ownerTypeId = null) }
        val claimed = declared.mapTo(HashSet()) { it.path }
        return declared + ownChildren(path, depth, exclude = claimed)
    }

    private fun ownChildren(path: ValuePath, depth: Int, exclude: Set<ValuePath>): List<PropertyRow> =
        tree.children(path).filter { it.path !in exclude && it.path.last !is PathSegment.Element }.map { child ->
            val name = when (val segment = child.path.last) {
                is PathSegment.Name -> segment.name
                is PathSegment.Property -> registry.property(segment.propertyId)?.name ?: segment.propertyId.value
                else -> ""
            }
            ownRow(child, name, depth + 1)
        }

    private fun missingInside(row: PropertyValueRow): Int = when (val value = row.value) {
        is PropertyValue.Instance -> instanceIssues(tree, row.path, value.typeId, registry).size
        PropertyValue.Group -> tree.children(row.path).sumOf { child -> if (child.value.let { it is PropertyValue.Instance || it == PropertyValue.Group }) missingInside(child) else 0 }
        else -> 0
    }

    private companion object {
        /** A collapsed instance or group summarizes up to three values (spec "Values"). */
        const val SUMMARY_VALUES = 3
    }
}
