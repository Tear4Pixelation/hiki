package io.hiki.core.databases

import io.hiki.core.lang.CheckedProgram
import io.hiki.core.lang.Conjunct
import io.hiki.core.lang.LangValue
import io.hiki.core.lang.queryShape
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.ElementId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.PageValueTree
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.properties.deleteSubtreeChanges
import io.hiki.core.properties.kindMatches
import io.hiki.core.properties.planNewPageOfTypes
import io.hiki.core.properties.planSetTags
import io.hiki.core.properties.planSetValue
import io.hiki.core.query.CellValue
import io.hiki.core.query.ViewResult

// D7: edits through a database. Every edit is an existing change kind; these planners only decide which.

/**
 * The types "+ New" can create (D7.1, ui-databases.md "+ New"): a board's grouping type, else the view's live source
 * types in order. One type: the page is created at once; several: the menu "New Book", "New Task", ….
 */
fun newPageTypes(result: ViewResult, registry: TypeRegistry): List<TypeId> {
    result.boardProperty?.let { property ->
        return listOfNotNull(registry.property(property)?.typeId?.takeIf { registry.isActive(it) })
    }
    return result.sourceTypes.filter { registry.isActive(it) }
}

/** The page "+ New" creates under: the host, or none (top level) when the host is a type description page (proposed 29). */
fun newPageParent(host: Page): PageId? = if (host.isTypeDescription) null else host.id

/**
 * What "+ New" does (D7.1): [changes] create [pageId] under [parentId] as one operation (one undo step). [filled] are
 * the query's conditions it wrote a value for (an equality, a tag, an "is empty"); [unmatched] the ones it couldn't
 * satisfy by construction (`>`, `||`, a field of another type, a "this page" value the host lacks). A page can still
 * match an unmatched condition (an empty value passing `!=`), or fail a filled one (completeness): the view's
 * evaluation decides, and the UI keeps the page visible with "Doesn't match this view" (D7.2).
 */
data class NewPagePlan(
    val pageId: PageId,
    val parentId: PageId?,
    val changes: List<Change>,
    val filled: List<Conjunct>,
    val unmatched: List<Conjunct>,
)

/**
 * "+ New" in a view (D7.1, VISION §4): a subpage of [host] (top level for a type description page) implementing
 * [typeId] with its defaults, then, for each top-level condition of [query] on [typeId]'s fields:
 * - `it.f == v` (a literal, `today()`, `date(…)`, or `this.g` resolved on [hostRows]): `value.set` (numbers, dates and
 *   select labels converted to the property's kind; a Date-Time gets midnight UTC);
 * - `it.f == null`: the explicit empty where allowed (it replaces a default);
 * - `"t" in it.tags()` / `this.g in it.tags()`: the tag; `it.title() == "x"`: the title (unless [title] is given);
 * - any other condition on a field of [typeId] that may be empty and has no value yet: the explicit empty (the
 *   mockup adds the filtered property; proposed, ui-databases.md proposed 12).
 * [presets] (a board column's value; [PropertyValue.Empty] for "No value") are written last and win. Computed
 * fields don't exist yet (D5) and are skipped. Fields reached through a type-valued property (`review.due`) aren't
 * filled: the new page has no instance there (proposed).
 */
suspend fun planNewInView(
    query: CheckedProgram?,
    typeId: TypeId,
    host: Page,
    hostRows: Collection<PropertyValueRow>,
    registry: TypeRegistry,
    today: String,
    newPageId: PageId,
    position: FractionalIndex,
    presets: Map<FieldRef, PropertyValue> = emptyMap(),
    title: String = "",
    newElementId: () -> ElementId = { ElementId.generate() },
): NewPagePlan {
    val parentId = newPageParent(host)
    val planner = NewPagePlanner(typeId, host, hostRows, registry, today, newPageId)
    val filled = ArrayList<Conjunct>()
    val unmatched = ArrayList<Conjunct>()
    if (query != null) {
        val shape = query.queryShape()
        val sources = shape.sourceTypes.toSet()
        for (conjunct in shape.conjuncts) {
            val condition = conditionOf(query, conjunct, registry, sources)
            if (condition != null && planner.fill(condition)) filled += conjunct else unmatched += conjunct
        }
    }
    for ((field, value) in presets) planner.preset(field, value)
    val pageTitle = title.ifEmpty { planner.title.orEmpty() }
    val changes = planNewPageOfTypes(Change.PageCreate(newPageId, parentId, position, pageTitle), listOf(typeId), registry).toMutableList()
    planner.writeInto(changes, newElementId)
    return NewPagePlan(newPageId, parentId, changes, filled, unmatched)
}

/** Collects what "+ New" writes, slot by slot (later writes win), then merges it into the type's planned defaults. */
private class NewPagePlanner(
    private val typeId: TypeId,
    private val host: Page,
    hostRows: Collection<PropertyValueRow>,
    private val registry: TypeRegistry,
    private val today: String,
    private val pageId: PageId,
) {
    private val hostTree = PageValueTree(host.id, hostRows)
    private val values = LinkedHashMap<ValuePath, PropertyValue>()
    private val tags = ArrayList<String>()
    private val emptyIfUnset = LinkedHashSet<ValuePath>()
    private val cleared = LinkedHashSet<ValuePath>()
    var title: String? = null
        private set

    /** Plans [condition]; true if it wrote something that satisfies it. */
    fun fill(condition: Condition): Boolean = when (condition.field) {
        FieldRef.Title -> fillTitle(condition)
        FieldRef.Tags -> fillTags(condition)
        else -> fillField(condition)
    }

    fun preset(field: FieldRef, value: PropertyValue) {
        val (property, slot) = target(field) ?: return
        if (value == PropertyValue.Empty && !property.allowsEmpty) {
            // "No value" of a required property: no value at all (not even a default); the page is incomplete.
            values.remove(slot)
            emptyIfUnset.remove(slot)
            cleared += slot
        } else {
            values[slot] = value
            cleared.remove(slot)
        }
    }

    private fun fillTitle(condition: Condition): Boolean {
        if (condition.op != ConditionOp.Is) return false
        val text = when (val value = operandValue(condition.operand)) {
            is LangValue.Text -> value.value
            is LangValue.Choice -> value.label
            else -> null
        } ?: return false
        title = text
        return true
    }

    private fun fillTags(condition: Condition): Boolean {
        if (condition.op != ConditionOp.Has) return false
        val tag = when (val value = operandValue(condition.operand)) {
            is LangValue.Text -> value.value
            is LangValue.Choice -> value.label
            else -> null
        }?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        tags += tag
        return true
    }

    private fun fillField(condition: Condition): Boolean {
        val (property, slot) = target(condition.field) ?: return false
        when (condition.op) {
            ConditionOp.Is -> {
                val value = operandValue(condition.operand)?.let { propertyValueOf(it, property.valueType) }
                if (value != null) {
                    values[slot] = value
                    return true
                }
            }
            ConditionOp.IsEmpty -> if (property.allowsEmpty) {
                values[slot] = PropertyValue.Empty
                return true
            }
            else -> Unit
        }
        if (property.allowsEmpty) emptyIfUnset += slot
        return false
    }

    /** The property of the new page's type that [field] means, and its slot; null if the field isn't one of its own. */
    private fun target(field: FieldRef): Pair<PropertyDefinition, ValuePath>? = when (field) {
        FieldRef.Title, FieldRef.Tags -> null
        is FieldRef.Shared -> registry.liveProperties(typeId)
            .firstOrNull { it.shareable && it.name == field.name && sharedKeyOf(it) == field.shareKey }
            ?.let { it to ValuePath.of(it.slotSegment) }
        is FieldRef.Property -> {
            if (field.typeId != typeId || field.holder != null || field.path.isEmpty()) {
                null
            } else {
                val chain = field.path.map { registry.property(it) ?: return null }
                val fillable = chain.none { it.deleted } && chain.first().typeId == typeId &&
                    chain.dropLast(1).all { it.valueType == ValueType.Group } && registry.isApplying(chain.last().id) &&
                    !chain.last().isComputed // a computed property is never filled (D5)
                if (fillable) chain.last() to ValuePath(chain.map { it.slotSegment }) else null
            }
        }
    }

    /** A condition's operand as a value: a literal, today, or the host's value of a "this page" field. */
    private fun operandValue(operand: Operand): LangValue? = when (operand) {
        Operand.None -> null
        is Operand.Literal -> operand.value
        Operand.Today -> LangValue.Date(today)
        is Operand.ThisField -> hostValue(operand.field)
    }

    private fun hostValue(field: FieldRef): LangValue? {
        val property: PropertyDefinition
        val slot: ValuePath
        when (field) {
            FieldRef.Title -> return LangValue.Text(host.title)
            FieldRef.Tags -> return null
            is FieldRef.Shared -> {
                property = registry.allProperties.firstOrNull { !it.deleted && it.shareable && it.name == field.name && sharedKeyOf(it) == field.shareKey } ?: return null
                slot = ValuePath.of(property.slotSegment)
            }
            is FieldRef.Property -> {
                val chain = field.path.map { registry.property(it) ?: return null }
                if (chain.isEmpty() || chain.any { it.deleted }) return null
                property = chain.last()
                slot = ValuePath(chain.map { it.slotSegment })
            }
        }
        val row = hostTree.live(slot) ?: return null
        val value = row.value
        if (!kindMatches(value, property.valueType)) return null
        return when (value) {
            is PropertyValue.Text -> LangValue.Text(value.text)
            is PropertyValue.Number -> value.number.toDoubleOrNull()?.let { LangValue.Number(it) }
            is PropertyValue.Checkbox -> LangValue.Checkbox(value.checked)
            is PropertyValue.Date -> LangValue.Date(value.date)
            is PropertyValue.DateTime -> LangValue.DateTime(value.dateTime)
            is PropertyValue.Tag -> LangValue.Text(value.tag)
            is PropertyValue.Select -> {
                val choice = (property.valueType as? ValueType.Select)?.choices?.firstOrNull { it.id == value.choiceId } ?: return null
                LangValue.Choice(choice.id, choice.label)
            }
            else -> null
        }
    }

    /** Merges the planned values into [changes] (the page and its type's defaults, from `planNewPageOfTypes`). */
    fun writeInto(changes: MutableList<Change>, newElementId: () -> ElementId) {
        changes.removeAll { change -> change is Change.ValueSet && change.pageId == pageId && cleared.any { it.isPrefixOf(change.path) } }
        val planned = changes.filterIsInstance<Change.ValueSet>().filter { it.pageId == pageId }
        val plannedSlots = planned.mapTo(HashSet()) { it.path }
        for (slot in emptyIfUnset) if (slot !in plannedSlots && slot !in values) values[slot] = PropertyValue.Empty
        for ((slot, value) in values) {
            changes.removeAll { it is Change.ValueSet && it.pageId == pageId && it.path == slot }
            val rows = changes.filterIsInstance<Change.ValueSet>().filter { it.pageId == pageId }.map { PropertyValueRow(it.pageId, it.path, it.value) }
            changes += planSetValue(pageId, slot, value, rows)
        }
        if (tags.isNotEmpty()) {
            val rows = changes.filterIsInstance<Change.ValueSet>().filter { it.pageId == pageId }.map { PropertyValueRow(it.pageId, it.path, it.value) }
            changes += planSetTags(pageId, tags, rows, newElementId)
        }
    }
}

/**
 * [value] as a stored value of a property of [valueType] (D7.1), or null if it doesn't fit: numbers as their shortest
 * decimal, a date for a Date-Time as midnight UTC (properties.md §2.3), a Date-Time for a Date as its day, a select by
 * choice (a text by its label, exactly).
 */
fun propertyValueOf(value: LangValue, valueType: ValueType): PropertyValue? = when (valueType) {
    ValueType.Text -> when (value) {
        is LangValue.Text -> PropertyValue.Text(value.value)
        is LangValue.Choice -> PropertyValue.Text(value.label)
        else -> null
    }
    ValueType.Number -> (value as? LangValue.Number)?.value?.let(::numberLiteral)?.let { PropertyValue.Number(it) }
    ValueType.Checkbox -> (value as? LangValue.Checkbox)?.let { PropertyValue.Checkbox(it.value) }
    ValueType.Date -> when (value) {
        is LangValue.Date -> PropertyValue.Date(value.value)
        is LangValue.DateTime -> PropertyValue.Date(value.value.take(10))
        else -> null
    }
    ValueType.DateTime -> when (value) {
        is LangValue.Date -> PropertyValue.DateTime(value.value + "T00:00:00Z")
        is LangValue.DateTime -> PropertyValue.DateTime(value.value)
        else -> null
    }
    is ValueType.Select -> when (value) {
        is LangValue.Choice -> valueType.choices.firstOrNull { it.id == value.choiceId }?.let { PropertyValue.Select(it.id) }
        is LangValue.Text -> valueType.choices.firstOrNull { it.label == value.value }?.let { PropertyValue.Select(it.id) }
        else -> null
    }
    // A tag as the tags line stores it (G21: `#physics` → `physics`), from a text or a choice's label.
    ValueType.Tag -> when (value) {
        is LangValue.Text -> tagValueOf(value.value)
        is LangValue.Choice -> tagValueOf(value.label)
        else -> null
    }
    else -> null
}

private fun tagValueOf(text: String): PropertyValue.Tag? =
    io.hiki.core.properties.normalizeTag(text).takeIf { io.hiki.core.properties.tagProblem(it) == null }?.let(PropertyValue::Tag)

/**
 * A cell edit (D7 table): [value] into [cell]'s slot (`planSetValue`, with the headers of a virtual group); null clears
 * it: the explicit empty where the property may be empty, else the value is deleted and the page becomes incomplete
 * ("Missing", the mockup's rule). Empty for a cell that isn't stored (title, tags, computed: `page.rename`,
 * `planSetTags`, the formula popover) or when nothing changes.
 */
fun planCellEdit(cell: CellValue, value: PropertyValue?, registry: TypeRegistry, pageRows: Collection<PropertyValueRow>): List<Change> {
    val ref = cell.ref ?: return emptyList()
    val property = cell.property?.let { registry.property(it) }?.takeIf { !it.isComputed } ?: return emptyList()
    val current = pageRows.firstOrNull { it.pageId == ref.pageId && it.path == ref.path && !it.deleted }
    return when {
        value != null -> if (current?.value == value) emptyList() else planSetValue(ref.pageId, ref.path, value, pageRows)
        property.allowsEmpty -> if (current?.value == PropertyValue.Empty) emptyList() else planSetValue(ref.pageId, ref.path, PropertyValue.Empty, pageRows)
        else -> deleteSubtreeChanges(ref.pageId, ref.path, pageRows)
    }
}

/** What dropping a board card on a column does (D7 "Board drag"). */
sealed interface BoardMove {
    /** One operation: the card's value of the grouping property becomes the column's. */
    data class Move(val changes: List<Change>, val property: PropertyDefinition, val to: ChoiceId?) : BoardMove

    /** "No value" for a property that may not be empty: snackbar "‹name› can’t be empty" (proposed), nothing written. */
    data class Refused(val propertyName: String) : BoardMove

    /** Its own column (or an unknown one): nothing. */
    data object Unchanged : BoardMove

    /** Another swimlane whose value a card can't take (Tags, a matching page, a formula): "Cards can’t move between these swimlanes". */
    data object LaneNotEditable : BoardMove
}

/**
 * The swimlane a card is dropped into (ui-databases.md "Board: columns and swimlanes"): the lanes' [field]
 * ([ViewResult.laneField], null when cards can't change lanes) and the lane's [value] (a choice or a text;
 * [LangValue.Empty] for "No value").
 */
data class LaneTarget(val field: FieldRef.Property?, val value: LangValue)

/**
 * Dropping the card of [pageId] on the column of [to] (null: "No value") of a board grouped by [boardProperty]
 * ([ViewResult.boardProperty]). Board cards are pages implementing the property's type, so the value lives at the
 * page's own slot. A value of another kind there (kept aside after a retype) counts as no value. [lane]: the card
 * moves to another swimlane too; its value is written in the same operation (one undo step), or the move is refused
 * ([BoardMove.LaneNotEditable]) when the lanes aren't a select or text of the card's type.
 */
fun planBoardMove(
    pageId: PageId,
    boardProperty: PropertyId,
    to: ChoiceId?,
    registry: TypeRegistry,
    pageRows: Collection<PropertyValueRow>,
    lane: LaneTarget? = null,
): BoardMove {
    val property = registry.property(boardProperty) ?: return BoardMove.Unchanged
    val select = property.valueType as? ValueType.Select ?: return BoardMove.Unchanged
    if (to != null && select.choices.none { it.id == to }) return BoardMove.Unchanged
    val slot = registry.slotPathOf(boardProperty) ?: return BoardMove.Unchanged
    val laneWrite = lane?.let { target -> laneValue(target, registry) ?: return BoardMove.LaneNotEditable }
    val current = pageRows.firstOrNull { it.pageId == pageId && it.path == slot && !it.deleted }
    val currentChoice = (current?.value as? PropertyValue.Select)?.choiceId?.takeIf { id -> select.choices.any { it.id == id } }
    val columnChanges = currentChoice != to
    val laneChanges = laneWrite != null && pageRows.firstOrNull { it.pageId == pageId && it.path == laneWrite.second && !it.deleted }?.value != laneWrite.third
    if (!columnChanges && !laneChanges) return BoardMove.Unchanged
    if (columnChanges && to == null && !property.allowsEmpty) return BoardMove.Refused(property.name)
    if (laneChanges && laneWrite.third == null) return BoardMove.Refused(laneWrite.first.name)
    val changes = ArrayList<Change>()
    if (columnChanges) changes += planSetValue(pageId, slot, to?.let { PropertyValue.Select(it) } ?: PropertyValue.Empty, pageRows)
    if (laneChanges) {
        val rows = pageRows + changes.filterIsInstance<Change.ValueSet>().map { PropertyValueRow(it.pageId, it.path, it.value) }
        changes += planSetValue(pageId, laneWrite.second, laneWrite.third!!, rows)
    }
    return BoardMove.Move(changes, property, to)
}

/**
 * The property, slot and value a card takes in [lane]: null when the lanes can't be written (no field, not a select or
 * text, computed); a null value when "No value" can't be written (the property may not be empty).
 */
private fun laneValue(lane: LaneTarget, registry: TypeRegistry): Triple<PropertyDefinition, ValuePath, PropertyValue?>? {
    val field = lane.field ?: return null
    val property = registry.property(field.path.lastOrNull() ?: return null)?.takeIf { !it.deleted && !it.isComputed } ?: return null
    if (property.valueType !is ValueType.Select && property.valueType != ValueType.Text) return null
    val slot = registry.slotPathOf(property.id) ?: return null
    val value = if (lane.value is LangValue.Empty) {
        if (property.allowsEmpty) PropertyValue.Empty else null
    } else {
        propertyValueOf(lane.value, property.valueType) ?: return null
    }
    return Triple(property, slot, value)
}

/**
 * "+ New" in a board cell (ui-databases.md: the column's and the lane's values): the presets for [planNewInView]. The
 * lane's value only when cards can take it ([ViewResult.laneField]).
 */
fun boardNewPresets(
    columnsField: FieldRef?,
    column: ChoiceId?,
    lane: LaneTarget?,
    registry: TypeRegistry,
): Map<FieldRef, PropertyValue> {
    val presets = LinkedHashMap<FieldRef, PropertyValue>()
    if (columnsField != null) presets[columnsField] = column?.let { PropertyValue.Select(it) } ?: PropertyValue.Empty
    if (lane != null) laneValue(lane, registry)?.let { (_, _, value) -> lane.field?.let { field -> presets[field] = value ?: PropertyValue.Empty } }
    return presets
}
