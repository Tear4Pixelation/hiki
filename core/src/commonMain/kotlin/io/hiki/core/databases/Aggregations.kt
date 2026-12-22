package io.hiki.core.databases

import io.hiki.core.lang.HIKI_SYNTAX
import io.hiki.core.lang.LangValue
import io.hiki.core.lang.Syntax
import io.hiki.core.lang.compareValues
import io.hiki.core.lang.isEmpty
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.query.CellState
import io.hiki.core.query.CellValue

/** The value of a formula (a custom footer, later a computed property, D5). */
sealed interface ComputedResult {
    data class Value(val value: LangValue) : ComputedResult
    data class Error(val message: String) : ComputedResult
    data object NoFormula : ComputedResult
}

/** The footer of a view or of one group (D6.3), by column key. */
data class FooterResult(val cells: Map<FieldKey, FooterValue>)

/**
 * One line of a split footer cell: the choice (null for the "no ‹property›" part) and the preset over its rows.
 * [error]: the preset reads a cell with a formula error ([aggregateError], proposed 100); [value] is then empty.
 */
data class FooterPart(val label: String, val choiceId: ChoiceId?, val value: LangValue, val error: String? = null)

sealed interface FooterValue {
    /**
     * A preset over the column's values. Nothing to aggregate is [LangValue.Empty] ("–"). [error]: the preset reads a
     * cell with a formula error ([aggregateError], proposed 100); [value] is then empty.
     */
    data class Single(val kind: AggregateKind, val value: LangValue, val error: String? = null) : FooterValue

    /** "Split by ▸ a select": one part per choice that has rows (choice order), then "no ‹name›" (D6.2). */
    data class Split(val kind: AggregateKind, val parts: List<FooterPart>) : FooterValue

    /** "Custom…": a formula over `rows` (the items of the view or the group, proposed 27). */
    data class Custom(val label: String, val result: ComputedResult) : FooterValue

    /** "Calculate": nothing chosen. */
    data object None : FooterValue
}

/** The presets a footer cell of [field] offers (the mockup's `aggPresets`, D6.1); "None" is the UI's. */
fun presetsFor(field: FieldRef, registry: TypeRegistry, schema: io.hiki.core.lang.LangSchema? = null): List<AggregateKind> = when (fieldKind(field, registry, schema)) {
    FieldKind.Title -> listOf(AggregateKind.Count)
    FieldKind.Number -> listOf(
        AggregateKind.Count, AggregateKind.CountEmpty, AggregateKind.Sum, AggregateKind.Average, AggregateKind.Min, AggregateKind.Max,
    )
    FieldKind.Date -> listOf(AggregateKind.Count, AggregateKind.CountEmpty, AggregateKind.Earliest, AggregateKind.Latest)
    else -> listOf(AggregateKind.Count, AggregateKind.CountEmpty)
}

/**
 * The starting formula of "Custom…" for a footer cell of [field] (ui-databases.md "Custom footer popover", the
 * mockup's): for a number column with a select property in the source, the average per first choice
 * (`rows.where(it.kind == "written").avg(it.grade)`); for another number column its average; else `rows.count()`.
 */
fun footerExample(view: ViewConfig, field: FieldRef, registry: TypeRegistry, sources: List<TypeId>, syntax: Syntax = HIKI_SYNTAX): String {
    val rows = ROWS
    val count = "$rows.${syntax.method(io.hiki.core.lang.BuiltinMethod.Count)}()"
    if (fieldKind(field, registry) != FieldKind.Number) return count
    val column = fieldCode(field, registry, sources, syntax) ?: return count
    val average = "${syntax.method(io.hiki.core.lang.BuiltinMethod.Avg)}($column)"
    val typeId = (field as? FieldRef.Property)?.typeId
    val select = (typeId?.let { listOf(it) } ?: sources).asSequence()
        .flatMap { registry.liveDefinitions(it).asSequence() }
        .firstOrNull { property -> (property.valueType as? ValueType.Select)?.choices?.isNotEmpty() == true && registry.isApplying(property.id) }
    if (select != null) {
        val choice = (select.valueType as ValueType.Select).choices.first()
        val selectField = FieldRef.Property(select.typeId, registry.propertyChain(select.id).map { it.id })
        val selectCode = fieldCode(selectField, registry, sources, syntax)
        val literal = syntax.textLiteral(choice.label)
        if (selectCode != null && literal != null) {
            return "$rows.${syntax.method(io.hiki.core.lang.BuiltinMethod.Where)}($selectCode ${syntax.operator(io.hiki.core.lang.Operator.Eq)} $literal).$average"
        }
    }
    return "$rows.$average"
}

/**
 * A preset over cell values, flattened (D6.2): Count = present values, Count empty = empty and missing ones; Sum,
 * Average, Min, Max over numbers; Earliest, Latest over dates and date-times. Empties are skipped; Average, Min, Max,
 * Earliest and Latest of nothing are empty, Sum of nothing is 0 (the language's rules, D3.2).
 */
fun aggregate(kind: AggregateKind, values: List<CellValue>): LangValue {
    val present = values.mapNotNull { (it.state as? CellState.Present)?.value ?: (it.state as? CellState.Computed)?.value }.filter { !it.isEmpty }
    return when (kind) {
        AggregateKind.Count -> LangValue.Number(present.size.toDouble())
        AggregateKind.CountEmpty -> LangValue.Number(values.count { cell -> isEmptyCell(cell) }.toDouble())
        AggregateKind.Sum -> LangValue.Number(present.filterIsInstance<LangValue.Number>().fold(0.0) { total, value -> total + value.value })
        AggregateKind.Average -> {
            val numbers = present.filterIsInstance<LangValue.Number>()
            if (numbers.isEmpty()) LangValue.Empty else LangValue.Number(numbers.fold(0.0) { total, value -> total + value.value } / numbers.size)
        }
        AggregateKind.Min -> extreme(present.filterIsInstance<LangValue.Number>(), smallest = true)
        AggregateKind.Max -> extreme(present.filterIsInstance<LangValue.Number>(), smallest = false)
        AggregateKind.Earliest -> extreme(present.filter { it is LangValue.Date || it is LangValue.DateTime }, smallest = true)
        AggregateKind.Latest -> extreme(present.filter { it is LangValue.Date || it is LangValue.DateTime }, smallest = false)
    }
}

/**
 * How a preset treats cells with a formula error (G48, **proposed** 100): Sum, Average, Min, Max, Earliest and Latest
 * over a column with an error cell are an error themselves (like a formula's aggregate, D5.7), named after the first
 * failing property: "“grade” has a formula error"; Count and Count empty count only present and empty cells, so an
 * error cell is in neither and they stay numbers. Null: no error to show. [nameOf] names a cell's property.
 */
fun aggregateError(kind: AggregateKind, values: List<CellValue>, nameOf: (io.hiki.core.model.PropertyId) -> String?): String? {
    if (kind == AggregateKind.Count || kind == AggregateKind.CountEmpty) return null
    val failing = values.firstOrNull { it.state is CellState.Error } ?: return null
    val name = failing.property?.let(nameOf) ?: return (failing.state as CellState.Error).message
    return "“$name” has a formula error"
}

private fun isEmptyCell(cell: CellValue): Boolean = when (val state = cell.state) {
    CellState.Empty, CellState.Missing -> true
    is CellState.Present -> state.value.isEmpty
    // A computed value that is empty ("–") counts as empty, like a stored one (G48).
    is CellState.Computed -> state.value.isEmpty
    else -> false
}

private fun extreme(values: List<LangValue>, smallest: Boolean): LangValue {
    if (values.isEmpty()) return LangValue.Empty
    var best = values.first()
    for (value in values.drop(1)) {
        val order = compareValues(value, best)
        if ((smallest && order < 0) || (!smallest && order > 0)) best = value
    }
    return best
}
