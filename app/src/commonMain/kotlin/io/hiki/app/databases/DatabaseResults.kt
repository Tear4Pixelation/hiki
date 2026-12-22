package io.hiki.app.databases

import io.hiki.app.properties.CalendarDate
import io.hiki.app.properties.formatDate
import io.hiki.app.properties.formatDateTime
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.FooterResult
import io.hiki.core.databases.newPageTypes
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.parseFieldKey
import io.hiki.core.lang.Diagnostic
import io.hiki.core.lang.LangValue
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.properties.CompletenessIssue
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.query.CellState
import io.hiki.core.query.CellValue
import io.hiki.core.query.GroupResult
import io.hiki.core.query.HiddenPage
import io.hiki.core.query.RowResult
import io.hiki.core.query.ValueRef
import io.hiki.core.query.ViewResult
import io.hiki.core.query.ViewStatus

/*
 * The engine's view result (D4.3 `ViewResult`, D6 footers) as the table and the board show it: rows with the cells
 * keyed by field, values as the editors and planners use them (`PropertyValue` at a slot), groups with their footers.
 * Converted off the main thread by the backend.
 */

/** A group of rows (D6.3 `GroupResult`): a table group, or a board column (a choice, or "No value"). */
data class RowGroup(
    /** Stable across evaluations (`GroupResult.key`): group footers and test tags. */
    val key: String,
    val label: String,
    /** "No value" / "No tags" / a `?:` fallback label: the `block` icon, last. */
    val noValue: Boolean,
    /** The group's choice (a select group, a board column). */
    val choiceId: ChoiceId?,
    /** A page group: its header opens the page; [iconKey] is its type's icon. */
    val page: PageId?,
    val iconKey: String?,
    val rows: List<DatabaseRow>,
    /** The group's footer (D6.3), when the view has the footer and group footers on. */
    val footer: FooterResult?,
)

/**
 * A board's swimlane (ui-databases.md "Board: columns and swimlanes"): its group ([value]; a select lane's [choiceId], a
 * page lane's [page]), its card count and its cards per column, aligned with [DatabaseResult.groups].
 */
data class BoardLane(
    val key: String,
    val label: String,
    val value: LangValue,
    val choiceId: ChoiceId?,
    val page: PageId?,
    val iconKey: String?,
    val noValue: Boolean,
    val count: Int,
    val cells: List<List<DatabaseRow>>,
)

/** A view's result for the screens (D4 `ViewResult`). */
data class DatabaseResult(
    val status: ViewStatus,
    /** In display order; grouped rows group by group (a page in several groups has a row in each). */
    val rows: List<DatabaseRow>,
    /** Null: not grouped. A board: one group per current choice plus "No value", empty ones included (proposed 62). */
    val groups: List<RowGroup>?,
    val footer: FooterResult?,
    /** Pages left out only because they are incomplete ("2 incomplete pages hidden (…)"). */
    val hiddenIncomplete: List<HiddenPage> = emptyList(),
    /** `this.x` fields the host page doesn't have (the "nothing matches here" note). */
    val unboundThis: List<String> = emptyList(),
    val warnings: List<Diagnostic> = emptyList(),
    val boardProperty: PropertyId? = null,
    /** A board whose query has no select group: "Choose a property for the columns". */
    val boardNeedsSelect: Boolean = false,
    /** The types "+ New" can create (D7.3 `newPageTypes`): one creates at once, several open the menu. */
    val newTypes: List<TypeId> = emptyList(),
    /** A board's swimlanes (OPS 18: the query's group), each with its cards per column ([groups]); empty without. */
    val lanes: List<BoardLane> = emptyList(),
    /** A board's layout (its columns field, lanes, card size, empty columns); null for a table. */
    val board: io.hiki.core.databases.EffectiveBoard? = null,
    /** The field a card takes the value of when it moves to another lane; null: cards can't change lanes. */
    val laneField: FieldRef.Property? = null,
) {
    /** The rows that match (kept rows that don't are left out of counts). */
    val matchingCount: Int get() = rows.count { it.matches }

    companion object {
        val Empty = DatabaseResult(ViewStatus.Loading, emptyList(), null, null)

        /**
         * [result] for the screens; [registry] names the missing properties of incomplete rows; [numbers] are the
         * stored texts of the numbers shown (a cell shows "2.0" as entered, not the index's double).
         */
        fun of(result: ViewResult, registry: TypeRegistry, numbers: Map<ValueRef, String> = emptyMap()): DatabaseResult {
            val convert = Converter(registry, numbers)
            val groups = if (result.grouped) result.groups.map { convert.groupOf(it) } else null
            val rows = groups?.flatMap { it.rows } ?: result.rows.map { convert.rowOf(it, instance = false) }
            return DatabaseResult(
                status = result.status,
                rows = rows,
                groups = groups,
                footer = result.footer,
                hiddenIncomplete = result.hiddenIncomplete,
                unboundThis = result.unboundThis,
                warnings = result.warnings,
                boardProperty = result.boardProperty,
                boardNeedsSelect = result.boardNeedsSelect,
                newTypes = newPageTypes(result, registry),
                lanes = result.lanes.map { lane ->
                    BoardLane(
                        key = lane.key,
                        label = lane.label,
                        value = lane.value,
                        choiceId = (lane.value as? LangValue.Choice)?.choiceId,
                        page = lane.page,
                        iconKey = lane.icon,
                        noValue = lane.isNoValue,
                        count = lane.count,
                        cells = lane.cells.map { cell -> cell.map { convert.rowOf(it, instance = false) } },
                    )
                },
                board = result.board,
                laneField = result.laneField,
            )
        }
    }

    private class Converter(private val registry: TypeRegistry, private val numbers: Map<ValueRef, String>) {
        fun groupOf(group: GroupResult): RowGroup = RowGroup(
            key = group.key,
            label = group.label,
            noValue = group.isNoValue,
            choiceId = (group.value as? LangValue.Choice)?.choiceId,
            page = group.page,
            iconKey = group.icon,
            rows = group.rows.map { rowOf(it, instance = false) },
            footer = group.footer,
        )

        fun rowOf(row: RowResult, instance: Boolean): DatabaseRow {
            val cells = LinkedHashMap<FieldRef, List<CellItem>>()
            for ((key, cell) in row.cells) {
                val field = parseFieldKey(key) ?: continue
                if (field == FieldRef.Title) continue
                cells[field] = cell.values.map { cellItem(it, row.pageId) }
            }
            val tagValue = (row.cells[FieldRef.Tags.fieldKey]?.values?.firstOrNull()?.state as? CellState.Present)?.value as? LangValue.ListValue
            val missing = row.issues.mapNotNull { issue ->
                if (issue is CompletenessIssue.Missing || issue is CompletenessIssue.EmptyNotAllowed) registry.property(issue.propertyId)?.let { registry.dottedName(it.id) } else null
            }.distinct()
            return DatabaseRow(
                pageId = row.pageId,
                title = row.title,
                typeIds = row.typeIds,
                tags = tagValue?.values?.mapNotNull { (it as? LangValue.Text)?.value }.orEmpty(),
                complete = row.issues.isEmpty(),
                missing = missing,
                cells = cells,
                instancePath = if (instance) row.item?.path else null,
                instanceName = if (instance) row.instanceLabel else null,
                instanceTypeId = if (instance) row.item?.typeId else null,
                instances = row.instanceRows.map { rowOf(it, instance = true) },
                matches = row.matches,
                mismatch = row.mismatch,
            )
        }

        private fun cellItem(value: CellValue, pageId: PageId): CellItem {
            val ref = value.ref
            val page = ref?.pageId ?: pageId
            return when (val state = value.state) {
                is CellState.Present -> {
                    // A number as entered when its stored text reads as the same number (else the index's value).
                    val stored = ref?.let { numbers[it] }?.takeIf { text -> text.toDoubleOrNull() == (state.value as? LangValue.Number)?.value }
                    val shown = stored?.let { PropertyValue.Number(it) } ?: propertyValueOf(state.value)
                    CellItem(value.label, page, ref?.path, shown, listTexts(state.value), cell = value)
                }
                CellState.Empty -> CellItem(value.label, page, ref?.path, PropertyValue.Empty, cell = value)
                CellState.Missing -> CellItem(value.label, page, ref?.path, null, missing = true, cell = value)
                is CellState.Invalid -> CellItem(value.label, page, ref?.path, state.value, cell = value)
                // D5: read-only; the cell shows `cell.state` (the value, or "Formula error").
                is CellState.Computed, is CellState.Error -> CellItem(value.label, page, ref?.path, null, cell = value)
            }
        }
    }
}

/** A language value as the property value the cells and editors use (a list: its marker, elements in `listTexts`). */
internal fun propertyValueOf(value: LangValue): PropertyValue = when (value) {
    LangValue.Empty -> PropertyValue.Empty
    is LangValue.Number -> PropertyValue.Number(numberText(value.value))
    is LangValue.Text -> PropertyValue.Text(value.value)
    is LangValue.Checkbox -> PropertyValue.Checkbox(value.value)
    is LangValue.Date -> PropertyValue.Date(value.value)
    is LangValue.DateTime -> PropertyValue.DateTime(value.value)
    is LangValue.Choice -> PropertyValue.Select(value.choiceId)
    is LangValue.ListValue, is LangValue.Items -> PropertyValue.ListValue
    is LangValue.Item -> value.ref.typeId?.let { PropertyValue.Instance(it) } ?: PropertyValue.Group
}

private fun listTexts(value: LangValue): List<String> = (value as? LangValue.ListValue)?.values?.map(::langText).orEmpty()

/** A language value as a cell or footer shows it: choices by label, dates as "20 Nov 2026", numbers without `.0`. */
internal fun langText(value: LangValue): String = when (value) {
    LangValue.Empty -> "–"
    is LangValue.Number -> numberText(value.value)
    is LangValue.Text -> value.value
    is LangValue.Checkbox -> if (value.value) "Yes" else "No"
    is LangValue.Date -> CalendarDate.parse(value.value)?.let(::formatDate) ?: value.value
    is LangValue.DateTime -> formatDateTime(value.value) ?: value.value
    is LangValue.Choice -> value.label
    is LangValue.ListValue -> value.values.joinToString(", ", transform = ::langText)
    else -> io.hiki.core.lang.formatValue(value)
}
