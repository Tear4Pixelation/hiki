package io.hiki.app.databases

import io.hiki.core.databases.AggregateKind
import io.hiki.core.databases.BuilderQuery
import io.hiki.core.databases.ColumnConfig
import io.hiki.core.databases.ConditionOp
import io.hiki.core.databases.FieldKey
import io.hiki.core.databases.FieldKind
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.FooterCell
import io.hiki.core.databases.GroupKey
import io.hiki.core.databases.TITLE_COLUMN_WIDTH
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewKind
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.parseFieldKey
import io.hiki.core.lang.Analysis
import io.hiki.core.lang.Diagnostic
import io.hiki.core.lang.LangType
import io.hiki.core.model.TypeId
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.TypeRegistry

/*
 * The databases UI's reading of the core model (hiki/docs/databases.md D1, D2, D6, D8): a block's configuration is
 * `io.hiki.core.databases.DatabaseConfig`, parsed from the block's text; its views are `ViewConfig`s whose query is
 * code (`StoredCode`). This file holds what the screens add on top: the builder's view of a query ([ViewQuery]),
 * ordered columns, the words of operators and footer presets, and default sizes.
 */

val ViewKind.label: String get() = if (this == ViewKind.Board) "Board" else "Table"

// region Query

/**
 * A view's query as the UI reads it (D2.1: the code is the one source of truth): the analysis of its text and, when
 * the builder can show it, the builder's model ([BuilderQuery.fromAst]). Without a builder model (and with text) the
 * query is text-only: the builder shows its text-only state and Edit as text is locked on.
 */
class ViewQuery(
    val text: String,
    val analysis: Analysis,
    /** The builder's model; an empty query has one without sources. Null: text-only (or still loading). */
    val builder: BuilderQuery?,
    /** The source types: the builder's, or for a text-only query the types of the pages it gives. */
    val sources: List<TypeId>,
    /** The registry wasn't read yet: nothing is known about the query. */
    val loading: Boolean = false,
) {
    val isTextOnly: Boolean get() = !loading && builder == null && text.isNotBlank()
    val conditions get() = builder?.conditions.orEmpty()
    val sorts get() = builder?.sorts.orEmpty()
    val group: GroupKey? get() = builder?.group

    /** The groups' order (the group `.sort(…)` after `.group(…)`); null: the default order. */
    val groupOrder: io.hiki.core.databases.GroupOrder? get() = builder?.groupOrder

    /** The query's first error ("Formula error" in the block), null when it checks. */
    val error: Diagnostic? get() = analysis.error

    companion object {
        /** [text] read with [analysis] against [registry]. */
        fun of(text: String, analysis: Analysis, registry: TypeRegistry): ViewQuery {
            if (text.isBlank()) return ViewQuery(text, analysis, BuilderQuery(emptyList()), emptyList())
            val program = analysis.program
            val builder = program?.let { BuilderQuery.fromAst(it, registry) }
            val sources = builder?.sources
                ?: (analysis.resultType as? LangType.Items)?.types?.sortedWith(compareBy({ registry.type(it)?.name.orEmpty() }, { it.value }))
                ?: emptyList()
            return ViewQuery(text, analysis, builder, sources)
        }

        fun loading(text: String, analysis: Analysis): ViewQuery =
            ViewQuery(text, analysis, if (text.isBlank()) BuilderQuery(emptyList()) else null, emptyList(), loading = true)
    }
}

/**
 * A condition as the builder shows it: a condition of the query (`index` in its `.where`) or one being written whose
 * value isn't there yet (a condition that can't be written as code until it has one, ui-databases.md "Query column").
 */
data class ShownCondition(val condition: io.hiki.core.databases.Condition, val pending: Boolean)

// endregion

// region Operators

/** The operator's builder symbol (ui-databases.md "Query column"). */
val ConditionOp.symbol: String
    get() = when (this) {
        ConditionOp.Is -> "="
        ConditionOp.IsNot -> "≠"
        ConditionOp.Contains -> "contains"
        ConditionOp.Greater -> ">"
        ConditionOp.Less -> "<"
        ConditionOp.AtLeast -> "≥"
        ConditionOp.AtMost -> "≤"
        ConditionOp.Has -> "has"
        ConditionOp.HasNot -> "has not"
        ConditionOp.IsEmpty -> "empty"
        ConditionOp.IsNotEmpty -> "not empty"
    }

/** The words for this operator on a field of [kind] (dates: after / before / on or after / on or before). */
fun ConditionOp.words(kind: FieldKind): String {
    val date = kind == FieldKind.Date
    return when (this) {
        ConditionOp.Is -> "is"
        ConditionOp.IsNot -> "is not"
        ConditionOp.Contains -> "contains"
        ConditionOp.Greater -> if (date) "after" else "greater than"
        ConditionOp.Less -> if (date) "before" else "less than"
        ConditionOp.AtLeast -> if (date) "on or after" else "at least"
        ConditionOp.AtMost -> if (date) "on or before" else "at most"
        ConditionOp.Has -> "has"
        ConditionOp.HasNot -> "doesn’t have"
        ConditionOp.IsEmpty -> "is empty"
        ConditionOp.IsNotEmpty -> "is not empty"
    }
}

val ConditionOp.takesValue: Boolean get() = this != ConditionOp.IsEmpty && this != ConditionOp.IsNotEmpty

// endregion

/** A number as a property value stores it: whole numbers without `.0`. */
fun numberText(value: Double): String =
    if (value % 1.0 == 0.0 && kotlin.math.abs(value) < 1e15) value.toLong().toString() else value.toString()

// region Footer

/** A footer preset as the menus show it (ui-databases.md "Footer"); [kind] null: none ("Calculate"). */
enum class FooterPreset(val kind: AggregateKind?, val label: String, val sign: String?) {
    Count(AggregateKind.Count, "Count", null),
    CountEmpty(AggregateKind.CountEmpty, "Empty", "empty"),
    Sum(AggregateKind.Sum, "Sum", "Σ"),
    Average(AggregateKind.Average, "Average", "⌀"),
    Min(AggregateKind.Min, "Min", "min"),
    Max(AggregateKind.Max, "Max", "max"),
    Earliest(AggregateKind.Earliest, "Earliest", "earliest"),
    Latest(AggregateKind.Latest, "Latest", "latest"),
    None(null, "None", null),
    ;

    /** The menu's name for it. */
    val menuLabel: String get() = if (this == CountEmpty) "Count empty" else label

    companion object {
        fun forKind(kind: FieldKind): List<FooterPreset> = when (kind) {
            FieldKind.Title -> listOf(Count, None)
            FieldKind.Number -> listOf(Count, CountEmpty, Sum, Average, Min, Max, None)
            FieldKind.Date -> listOf(Count, CountEmpty, Earliest, Latest, None)
            else -> listOf(Count, CountEmpty, None)
        }

        fun of(cell: FooterCell?): FooterPreset = when (cell) {
            is FooterCell.Preset -> entries.firstOrNull { it.kind == cell.kind } ?: None
            else -> None
        }
    }
}

/** The cell of [preset] (null for [FooterPreset.None]), keeping [splitBy]. */
fun footerCellOf(preset: FooterPreset, splitBy: FieldRef? = null): FooterCell? = preset.kind?.let { FooterCell.Preset(it, splitBy) }

// endregion

// region Columns

/** A shown column after Title, in order. */
data class ShownColumn(val key: FieldKey, val field: FieldRef, val width: Int)

/** The view's columns after Title, by position (the `title` entry only holds Title's width). */
fun ViewConfig.shownColumns(): List<ShownColumn> = columns.entries
    .filter { it.key != FieldRef.Title.fieldKey }
    .sortedWith(compareBy({ it.value.position }, { it.key }))
    .mapNotNull { (key, column) -> parseFieldKey(key)?.let { ShownColumn(key, it, column.width) } }

/** Title's width: the `title` column entry's, else the default 260 (**proposed**: the title's width is stored there). */
val ViewConfig.titleWidth: Int get() = columns[FieldRef.Title.fieldKey]?.width ?: TITLE_COLUMN_WIDTH

fun ViewConfig.isShown(field: FieldRef): Boolean = field == FieldRef.Title || columns.containsKey(field.fieldKey)

/** [fields] added after the last column, with [widthOf] (already shown ones stay). */
fun ViewConfig.withColumns(fields: List<FieldRef>, widthOf: (FieldRef) -> Int): ViewConfig {
    val added = fields.filter { !isShown(it) }.distinct()
    if (added.isEmpty()) return this
    val last = shownColumns().lastOrNull()?.let { columns[it.key]?.position }
    val positions = FractionalIndex.nBetween(last, null, added.size)
    return copy(columns = columns + added.mapIndexed { index, field -> field.fieldKey to ColumnConfig(positions[index], widthOf(field)) })
}

fun ViewConfig.withoutColumns(fields: Collection<FieldRef>): ViewConfig {
    val keys = fields.filter { it != FieldRef.Title }.map { it.fieldKey }.toSet()
    return copy(columns = columns - keys)
}

/** [field]'s width set to [width] (Title's goes into its `title` entry). */
fun ViewConfig.withColumnWidth(field: FieldRef, width: Int): ViewConfig {
    val key = field.fieldKey
    val current = columns[key]
    return when {
        current != null -> copy(columns = columns + (key to current.copy(width = width)))
        field == FieldRef.Title -> copy(columns = columns + (key to ColumnConfig(FractionalIndex.between(null, null), width)))
        else -> this
    }
}

/** Moves the shown column [field] to [index] among the columns after Title (one position written, D1 per-field LWW). */
fun ViewConfig.withColumnMoved(field: FieldRef, index: Int): ViewConfig {
    val shown = shownColumns()
    val moving = shown.firstOrNull { it.field == field } ?: return this
    val others = shown.filter { it.field != field }
    val at = index.coerceIn(0, others.size)
    val before = others.getOrNull(at - 1)?.let { columns[it.key]?.position }
    val after = others.getOrNull(at)?.let { columns[it.key]?.position }
    val position = FractionalIndex.between(before, after)
    return copy(columns = columns + (moving.key to columns.getValue(moving.key).copy(position = position)))
}

fun ViewConfig.footerCell(field: FieldRef): FooterCell? = footerCells[field.fieldKey]

fun ViewConfig.withFooterCell(field: FieldRef, cell: FooterCell?): ViewConfig =
    copy(footer = true, footerCells = if (cell == null) footerCells - field.fieldKey else footerCells + (field.fieldKey to cell))

// endregion

/** Default widths (ui-databases.md "Columns", proposed 16) and bounds. */
object DatabaseDefaults {
    const val TitleWidth = TITLE_COLUMN_WIDTH
    const val NumberWidth = 110
    const val TagsWidth = 180
    const val OtherWidth = 140
    const val MinWidth = 72
    const val MaxWidth = 560
    const val MinHeight = 120
    const val MaxHeight = 2400
    const val HeightKeyStep = 40
    const val FixedHeightDefault = 480

    fun width(kind: FieldKind): Int = when (kind) {
        FieldKind.Title -> TitleWidth
        FieldKind.Number -> NumberWidth
        FieldKind.Tags -> TagsWidth
        else -> OtherWidth
    }
}
