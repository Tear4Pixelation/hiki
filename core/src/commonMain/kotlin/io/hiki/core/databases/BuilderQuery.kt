package io.hiki.core.databases

import io.hiki.core.lang.BinaryNode
import io.hiki.core.lang.BinaryOperator
import io.hiki.core.lang.BooleanLiteral
import io.hiki.core.lang.BuiltinFunction
import io.hiki.core.lang.BuiltinMethod
import io.hiki.core.lang.CallNode
import io.hiki.core.lang.CheckedProgram
import io.hiki.core.lang.HIKI_SYNTAX
import io.hiki.core.lang.ItNode
import io.hiki.core.lang.Keyword
import io.hiki.core.lang.LambdaNode
import io.hiki.core.lang.LangType
import io.hiki.core.lang.LangValue
import io.hiki.core.lang.MemberNode
import io.hiki.core.lang.MethodNode
import io.hiki.core.lang.NameNode
import io.hiki.core.lang.Node
import io.hiki.core.lang.NullLiteral
import io.hiki.core.lang.NumberLiteral
import io.hiki.core.lang.Operator
import io.hiki.core.lang.RefTarget
import io.hiki.core.lang.Syntax
import io.hiki.core.lang.TextLiteral
import io.hiki.core.lang.ThisNode
import io.hiki.core.lang.UnaryNode
import io.hiki.core.lang.UnaryOperator
import io.hiki.core.lang.formatNumber
import io.hiki.core.lang.isWord
import io.hiki.core.lang.Resolution
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.properties.TypeRegistry
import kotlin.math.abs

/**
 * The filter builder's model (docs/databases.md D2.2): a projection of the stored query code, never stored itself.
 * [fromAst] reads a checked query when the builder can show it (null: the query is text-only); [toCode] prints it.
 */
data class BuilderQuery(
    val sources: List<TypeId>,
    /** All must match (a conjunction). */
    val conditions: List<Condition> = emptyList(),
    val group: GroupKey? = null,
    /** The row sort, written before `.group(…)`: rows stay sorted within each group (decided 2026-11-25). */
    val sorts: List<SortKey> = emptyList(),
    /** The group sort, written after `.group(…)`; null: the default group order. Only printed with a [group]. */
    val groupOrder: GroupOrder? = null,
) {
    /**
     * The query as code in [syntax]: one call per line (ui-databases.md "Generated text"): `pages(…)`, `.where`, the row
     * `.sort`, `.group`, the group `.sort`. [thisTypes]: the host
     * page's types, to qualify an ambiguous `this.f`. Null if a value can't be written (a text with a quote or a line
     * break, a field with a holder, which the language can't express).
     */
    fun toCode(registry: TypeRegistry, thisTypes: Set<TypeId> = emptySet(), syntax: Syntax = HIKI_SYNTAX): String? =
        QueryPrinter(registry, sources, thisTypes, syntax).print(this)

    companion object {
        /** The builder's model of [checked] (a query that type-checked), or null when only text can show it. */
        fun fromAst(checked: CheckedProgram, registry: TypeRegistry): BuilderQuery? = QueryReader(checked, registry).read()
    }
}

data class Condition(val field: FieldRef, val op: ConditionOp, val operand: Operand = Operand.None)

enum class ConditionOp { Is, IsNot, Greater, Less, AtLeast, AtMost, Contains, Has, HasNot, IsEmpty, IsNotEmpty }

sealed interface Operand {
    /** For [ConditionOp.IsEmpty] / [ConditionOp.IsNotEmpty]. */
    data object None : Operand

    /** Text, number, date, checkbox, or a select choice ([LangValue.Choice], stored in code by its current label). */
    data class Literal(val value: LangValue) : Operand

    /** `today()` */
    data object Today : Operand

    /** A field of the page holding the block ("this page", D2.3): `this.subjectTag`. */
    data class ThisField(val field: FieldRef) : Operand
}

data class SortKey(val field: FieldRef, val descending: Boolean = false)

/**
 * How the groups are ordered (the view editor's "Order", decided 2026-11-25): by [by], ascending or [descending].
 * "No value" and fallback groups stay last whatever the order.
 */
data class GroupOrder(val by: GroupOrderBy, val descending: Boolean = false)

sealed interface GroupOrderBy {
    /** `it.key`: the group's value in its natural order (choice order, numbers, dates, text, page titles). */
    data object Key : GroupOrderBy

    /** `it.count()`: how many rows the group has. */
    data object Count : GroupOrderBy

    /** `it.avg(it.f)` and the like: a total of a number or date [field] over the group's rows. */
    data class Total(val total: GroupTotal, val field: FieldRef) : GroupOrderBy
}

/** The totals a group can be ordered by; Sum and Average need numbers, Min and Max take dates too. */
enum class GroupTotal { Average, Sum, Min, Max }

sealed interface GroupKey {
    data class Field(val field: FieldRef) : GroupKey

    /** A group per tag: `.group(it.tags())`. */
    data object Tags : GroupKey

    /**
     * "Group by ▸ Subject (whose subjectTag is in tags)" (G3, decided): one group per page of [typeId] whose
     * [propertyId] is among the item's tags; items without one are left out, or grouped as [fallback].
     */
    data class MatchingPage(val typeId: TypeId, val propertyId: PropertyId, val fallback: String? = null) : GroupKey
}

/**
 * [field] read on the element `it` of [sources] in [syntax] (`it.grade`, `it.Book.due`, `it.title()`); null if the
 * language can't write it (a holder field, a removed property).
 */
fun fieldCode(field: FieldRef, registry: TypeRegistry, sources: List<TypeId>, syntax: Syntax = HIKI_SYNTAX): String? =
    QueryPrinter(registry, sources, emptySet(), syntax).field(field, syntax.keyword(Keyword.It), sources.toSet())

/** A value as a literal compared with [field] (a choice by its current label); null if it can't be written. */
fun literalCode(value: LangValue, field: FieldRef, registry: TypeRegistry, syntax: Syntax = HIKI_SYNTAX): String? =
    QueryPrinter(registry, emptyList(), emptySet(), syntax).literalOf(value, field)

/** The ops the builder offers per field kind (the mockup's `OPS`), first = the default. */
fun operatorsFor(field: FieldRef, registry: TypeRegistry): List<ConditionOp> = when (fieldKind(field, registry)) {
    FieldKind.Title -> listOf(ConditionOp.Contains, ConditionOp.Is)
    FieldKind.Tags, FieldKind.List -> listOf(ConditionOp.Has, ConditionOp.HasNot, ConditionOp.IsEmpty, ConditionOp.IsNotEmpty)
    FieldKind.Text -> listOf(ConditionOp.Is, ConditionOp.IsNot, ConditionOp.Contains, ConditionOp.IsEmpty, ConditionOp.IsNotEmpty)
    FieldKind.Number -> listOf(ConditionOp.Is, ConditionOp.IsNot, ConditionOp.Greater, ConditionOp.Less, ConditionOp.AtLeast, ConditionOp.AtMost, ConditionOp.IsEmpty, ConditionOp.IsNotEmpty)
    FieldKind.Select, FieldKind.Checkbox -> listOf(ConditionOp.Is, ConditionOp.IsNot, ConditionOp.IsEmpty, ConditionOp.IsNotEmpty)
    FieldKind.Date -> listOf(ConditionOp.Is, ConditionOp.Greater, ConditionOp.Less, ConditionOp.AtLeast, ConditionOp.AtMost, ConditionOp.IsEmpty, ConditionOp.IsNotEmpty)
    FieldKind.Other -> listOf(ConditionOp.IsEmpty, ConditionOp.IsNotEmpty)
}

enum class FieldKind { Title, Tags, Text, Number, Select, Date, Checkbox, List, Other }

/** The kind of [field]'s values, for the builder's ops and the footer presets (D6). */
fun fieldKind(field: FieldRef, registry: TypeRegistry, schema: io.hiki.core.lang.LangSchema? = null): FieldKind = when (field) {
    FieldRef.Title -> FieldKind.Title
    FieldRef.Tags -> FieldKind.Tags
    is FieldRef.Shared -> sharedKind(field, registry)
    is FieldRef.Property -> registry.property(field.path.last())?.let { property ->
        // A computed column has the kind of its formula's result type (D5, D6.1), known from the computed schema.
        if (property.isComputed) schema?.computedTypes?.get(property.id)?.let(::kindOfLangType) ?: FieldKind.Other else kindOf(property.valueType)
    } ?: FieldKind.Other
}

/** The field kind of a computed result type. */
fun kindOfLangType(type: io.hiki.core.lang.LangType): FieldKind = when (type) {
    io.hiki.core.lang.LangType.Text, is io.hiki.core.lang.LangType.Select -> FieldKind.Text
    io.hiki.core.lang.LangType.Number -> FieldKind.Number
    io.hiki.core.lang.LangType.Checkbox -> FieldKind.Checkbox
    io.hiki.core.lang.LangType.Date, io.hiki.core.lang.LangType.DateTime -> FieldKind.Date
    is io.hiki.core.lang.LangType.ListOf -> FieldKind.List
    else -> FieldKind.Other
}

private fun sharedKind(field: FieldRef.Shared, registry: TypeRegistry): FieldKind =
    registry.allProperties.firstOrNull { !it.deleted && it.shareable && it.name == field.name && sharedKeyOf(it) == field.shareKey }
        ?.let { kindOf(it.valueType) } ?: FieldKind.Other

internal fun sharedKeyOf(property: io.hiki.core.model.PropertyDefinition): String? =
    (property.slotSegment as? io.hiki.core.model.PathSegment.Shared)?.shareKey

private fun kindOf(valueType: ValueType): FieldKind = when (valueType) {
    // A Tag property is filtered like text (`it.subjectTag == "physics"`); `isTagField` tells the UI to offer tags (G21).
    ValueType.Text, ValueType.Tag -> FieldKind.Text
    ValueType.Number -> FieldKind.Number
    ValueType.Checkbox -> FieldKind.Checkbox
    ValueType.Date, ValueType.DateTime -> FieldKind.Date
    is ValueType.Select -> FieldKind.Select
    is ValueType.ListOf -> FieldKind.List
    else -> FieldKind.Other
}

// ---- printing ----

private class QueryPrinter(
    private val registry: TypeRegistry,
    private val sources: List<TypeId>,
    private val thisTypes: Set<TypeId>,
    private val syntax: Syntax,
) {
    private val dot = syntax.operator(Operator.Dot)
    private val open = syntax.operator(Operator.Open)
    private val close = syntax.operator(Operator.Close)
    private val it = syntax.keyword(Keyword.It)
    private val thisWord = syntax.keyword(Keyword.This)

    fun print(query: BuilderQuery): String? {
        if (query.sources.isEmpty()) return null
        val lines = ArrayList<String>()
        lines += syntax.function(BuiltinFunction.Pages) + open + query.sources.joinToString(syntax.operator(Operator.Comma) + " ") { typeName(it) } + close
        if (query.conditions.isNotEmpty()) {
            val conditions = query.conditions.map { condition(it) ?: return null }
            lines += "  $dot${syntax.method(BuiltinMethod.Where)}$open${conditions.joinToString(" ${syntax.keyword(Keyword.And)} ")}$close"
        }
        // The row sort comes before the group (rows stay sorted within groups), the group sort after it (2026-11-25).
        if (query.sorts.isNotEmpty()) {
            val keys = query.sorts.map { sort ->
                val field = field(sort.field, it, sources.toSet()) ?: return null
                ordered(field, sort.descending)
            }
            lines += "  $dot${syntax.method(BuiltinMethod.Sort)}$open${keys.joinToString(syntax.operator(Operator.Comma) + " ")}$close"
        }
        query.group?.let { group ->
            lines += "  $dot${syntax.method(BuiltinMethod.Group)}$open${group(group) ?: return null}$close"
            query.groupOrder?.let { order -> lines += "  $dot${syntax.method(BuiltinMethod.Sort)}$open${groupOrder(order) ?: return null}$close" }
        }
        return lines.joinToString("\n")
    }

    private fun ordered(key: String, descending: Boolean): String = if (descending) syntax.function(BuiltinFunction.Desc) + open + key + close else key

    /** A group sort's key: `it.key`, `it.count()`, `it.avg(it.f)` (`it` the group, then the row inside the total). */
    private fun groupOrder(order: GroupOrder): String? {
        val key = when (val by = order.by) {
            GroupOrderBy.Key -> it + dot + syntax.groupKey
            GroupOrderBy.Count -> it + dot + syntax.method(BuiltinMethod.Count) + open + close
            is GroupOrderBy.Total -> {
                val method = when (by.total) {
                    GroupTotal.Average -> BuiltinMethod.Avg
                    GroupTotal.Sum -> BuiltinMethod.Sum
                    GroupTotal.Min -> BuiltinMethod.Min
                    GroupTotal.Max -> BuiltinMethod.Max
                }
                it + dot + syntax.method(method) + open + (field(by.field, it, sources.toSet()) ?: return null) + close
            }
        }
        return ordered(key, order.descending)
    }

    private fun typeName(typeId: TypeId): String = syntax.name(registry.type(typeId)?.name ?: "?")

    /** `it.f` / `this.f`, qualified (`it.Book.due`) when the first name is on several of [scopeTypes] and not shared. */
    fun field(field: FieldRef, receiver: String, scopeTypes: Set<TypeId>): String? = when (field) {
        FieldRef.Title -> receiver + dot + syntax.method(BuiltinMethod.Title) + open + close
        FieldRef.Tags -> receiver + dot + syntax.method(BuiltinMethod.Tags) + open + close
        is FieldRef.Shared -> receiver + dot + syntax.name(field.name)
        is FieldRef.Property -> {
            if (field.holder != null) {
                null
            } else {
                val names = field.path.map { registry.property(it)?.name ?: return null }
                val first = registry.property(field.path.first()) ?: return null
                val ambiguous = scopeTypes.count { typeId -> registry.liveProperties(typeId).any { it.name == first.name } } > 1
                val qualifier = if (ambiguous) typeName(field.typeId) + dot else ""
                receiver + dot + qualifier + names.joinToString(dot) { syntax.name(it) }
            }
        }
    }

    private fun condition(condition: Condition): String? {
        val field = field(condition.field, it, sources.toSet()) ?: return null
        val operand = when (val operand = condition.operand) {
            Operand.None -> syntax.keyword(Keyword.Null)
            Operand.Today -> syntax.function(BuiltinFunction.Today) + open + close
            is Operand.ThisField -> field(operand.field, thisWord, thisTypes) ?: return null
            is Operand.Literal -> literal(operand.value, condition.field) ?: return null
        }
        fun compare(operator: Operator) = "$field ${syntax.operator(operator)} $operand"
        return when (condition.op) {
            ConditionOp.Is -> compare(Operator.Eq)
            ConditionOp.IsNot -> compare(Operator.Ne)
            ConditionOp.Greater -> compare(Operator.Gt)
            ConditionOp.Less -> compare(Operator.Lt)
            ConditionOp.AtLeast -> compare(Operator.Ge)
            ConditionOp.AtMost -> compare(Operator.Le)
            ConditionOp.IsEmpty -> "$field ${syntax.operator(Operator.Eq)} ${syntax.keyword(Keyword.Null)}"
            ConditionOp.IsNotEmpty -> "$field ${syntax.operator(Operator.Ne)} ${syntax.keyword(Keyword.Null)}"
            ConditionOp.Contains, ConditionOp.Has -> "$operand ${syntax.keyword(Keyword.In)} $field"
            ConditionOp.HasNot -> "$operand ${syntax.keyword(Keyword.NotIn)} $field"
        }
    }

    fun literalOf(value: LangValue, field: FieldRef): String? = literal(value, field)

    private fun literal(value: LangValue, field: FieldRef): String? = when (value) {
        is LangValue.Text -> syntax.textLiteral(value.value)
        is LangValue.Number -> numberLiteral(value.value)
        is LangValue.Checkbox -> syntax.keyword(if (value.value) Keyword.True else Keyword.False)
        is LangValue.Date -> syntax.function(BuiltinFunction.Date) + open + (syntax.textLiteral(value.value) ?: return null) + close
        is LangValue.Choice -> {
            // The current label of the choice (it may have been relabelled since the builder read it).
            val propertyId = (field as? FieldRef.Property)?.path?.last()
            val label = (propertyId?.let { registry.property(it)?.valueType } as? ValueType.Select)?.choices?.firstOrNull { it.id == value.choiceId }?.label ?: value.label
            syntax.textLiteral(label)
        }
        else -> null
    }

    private fun group(group: GroupKey): String? = when (group) {
        GroupKey.Tags -> field(FieldRef.Tags, it, sources.toSet())
        is GroupKey.Field -> field(group.field, it, sources.toSet())
        is GroupKey.MatchingPage -> {
            val typeName = registry.type(group.typeId)?.name ?: return null
            val property = registry.property(group.propertyId) ?: return null
            val element = elementName(typeName)
            val filter = syntax.function(BuiltinFunction.Pages) + open + syntax.name(typeName) + close + dot + syntax.method(BuiltinMethod.Filter) + open +
                element + " " + syntax.operator(Operator.Arrow) + " " + element + dot + syntax.name(property.name) + " " + syntax.keyword(Keyword.In) + " " +
                it + dot + syntax.method(BuiltinMethod.Tags) + open + close + close
            if (group.fallback == null) filter else filter + " " + syntax.operator(Operator.Elvis) + " " + (syntax.textLiteral(group.fallback) ?: return null)
        }
    }

    /** The lambda element's name: the type's initial in lower case (`s` for Subject), else `x`. */
    private fun elementName(typeName: String): String {
        val initial = typeName.firstOrNull()?.lowercaseChar()?.toString() ?: "x"
        return if (isWord(initial) && syntax.name(initial) == initial && initial != it) initial else "x"
    }
}

/** A number as the language writes it: the shortest decimal that reads back as the same double; negative with `-`. */
internal fun numberLiteral(number: Double): String? {
    if (number.isNaN() || number.isInfinite()) return null
    for (decimals in 0..12) {
        var factor = 1.0
        repeat(decimals) { factor *= 10.0 }
        if (abs(number) * factor >= 9.0e15) break
        val text = formatNumber(number, decimals)
        if (text.toDouble() == number) return text
    }
    return null
}

// ---- reading ----

/**
 * D7.1: what one top-level condition of a query ([io.hiki.core.lang.QueryShape.conjuncts]) means as a builder
 * condition over [sources], also inside a text-only query whose chain starts with `pages(…)`; null when it isn't one
 * (`||`, `!`, arithmetic, a nested query).
 */
fun conditionOf(checked: CheckedProgram, conjunct: io.hiki.core.lang.Conjunct, registry: TypeRegistry, sources: Set<TypeId>): Condition? =
    QueryReader(checked, registry).conditionOf(conjunct.node, sources)

private class QueryReader(private val checked: CheckedProgram, private val registry: TypeRegistry) {
    private val syntax = checked.syntax
    private val program = checked.program

    fun read(): BuilderQuery? {
        if (program.bindings.isNotEmpty() || program.hasComments) return null
        val calls = ArrayList<MethodNode>()
        var node: Node = program.body
        while (node is MethodNode) {
            calls.add(0, node)
            node = node.target
        }
        val base = node as? CallNode ?: return null
        // `pages()` of every page has no types to pick: code only.
        if (syntax.functionsByName[base.name] != BuiltinFunction.Pages || base.arguments.isEmpty()) return null
        val sources = base.arguments.map { argument -> typeOf(argument) ?: return null }
        val sourceSet = sources.toSet()
        val conditions = ArrayList<Condition>()
        var group: GroupKey? = null
        var sorts: List<SortKey> = emptyList()
        var groupOrder: GroupOrder? = null
        var stage = 0 // 0: where, 1: row sort, 2: group, 3: group sort
        for (call in calls) {
            when (syntax.methodsByName[call.name]) {
                BuiltinMethod.Where, BuiltinMethod.Filter -> {
                    if (stage > 0) return null
                    val argument = call.arguments.singleOrNull()?.takeIf { it !is LambdaNode } ?: return null
                    for (conjunct in conjuncts(argument)) conditions += condition(conjunct, sourceSet) ?: return null
                }
                BuiltinMethod.Sort -> if (call in checked.groupSorts) {
                    if (stage != 2) return null
                    stage = 3
                    groupOrder = groupOrder(call.arguments.singleOrNull() ?: return null, sourceSet) ?: return null
                } else {
                    if (stage > 0) return null
                    stage = 1
                    sorts = call.arguments.map { argument -> sortKey(argument, sourceSet) ?: return null }
                }
                BuiltinMethod.Group -> {
                    if (stage > 1) return null
                    stage = 2
                    group = group(call.arguments.singleOrNull() ?: return null, sourceSet) ?: return null
                }
                else -> return null
            }
        }
        return BuilderQuery(sources, conditions, group, sorts, groupOrder)
    }

    /** A group sort the builder shows: one key, `it.key`, `it.count()` or a total of a row field, maybe in asc/desc. */
    private fun groupOrder(argument: Node, sources: Set<TypeId>): GroupOrder? {
        val wrapper = (argument as? CallNode)?.takeIf { it.arguments.size == 1 && syntax.functionsByName[it.name] in setOf(BuiltinFunction.Asc, BuiltinFunction.Desc) }
        val descending = wrapper != null && syntax.functionsByName[wrapper.name] == BuiltinFunction.Desc
        val key = wrapper?.arguments?.single() ?: argument
        if (key is MemberNode && checked.resolutions[key] is Resolution.GroupKey && rootIs(key.target, onThis = false)) return GroupOrder(GroupOrderBy.Key, descending)
        val call = key as? MethodNode ?: return null
        if (!rootIs(call.target, onThis = false)) return null
        val by = when (syntax.methodsByName[call.name]) {
            BuiltinMethod.Count -> if (call.arguments.isEmpty()) GroupOrderBy.Count else return null
            BuiltinMethod.Avg -> total(GroupTotal.Average, call, sources) ?: return null
            BuiltinMethod.Sum -> total(GroupTotal.Sum, call, sources) ?: return null
            BuiltinMethod.Min -> total(GroupTotal.Min, call, sources) ?: return null
            BuiltinMethod.Max -> total(GroupTotal.Max, call, sources) ?: return null
            else -> return null
        }
        return GroupOrder(by, descending)
    }

    /** `it.avg(it.f)`: the row field `f`, read on the row (the element one scope in). */
    private fun total(total: GroupTotal, call: MethodNode, sources: Set<TypeId>): GroupOrderBy.Total? {
        val argument = call.arguments.singleOrNull()?.takeIf { it !is LambdaNode } ?: return null
        return GroupOrderBy.Total(total, fieldOf(argument, sources, onThis = false, depth = 1) ?: return null)
    }

    /** One conjunct of the query read as a builder condition over [sources], or null (D7.1). */
    fun conditionOf(node: Node, sources: Set<TypeId>): Condition? = condition(node, sources)

    private fun typeOf(argument: Node): TypeId? {
        if (argument !is NameNode) return null
        return checked.references.firstOrNull { it.range == argument.range && it.target is RefTarget.Type }?.let { (it.target as RefTarget.Type).typeId }
    }

    private fun conjuncts(node: Node): List<Node> =
        if (node is BinaryNode && node.operator == BinaryOperator.And) conjuncts(node.left) + conjuncts(node.right) else listOf(node)

    private fun condition(node: Node, sources: Set<TypeId>): Condition? {
        if (node !is BinaryNode) return null
        val comparisons = mapOf(
            BinaryOperator.Eq to ConditionOp.Is, BinaryOperator.Ne to ConditionOp.IsNot, BinaryOperator.Gt to ConditionOp.Greater,
            BinaryOperator.Lt to ConditionOp.Less, BinaryOperator.Ge to ConditionOp.AtLeast, BinaryOperator.Le to ConditionOp.AtMost,
        )
        val flipped = mapOf(
            ConditionOp.Is to ConditionOp.Is, ConditionOp.IsNot to ConditionOp.IsNot, ConditionOp.Greater to ConditionOp.Less,
            ConditionOp.Less to ConditionOp.Greater, ConditionOp.AtLeast to ConditionOp.AtMost, ConditionOp.AtMost to ConditionOp.AtLeast,
        )
        comparisons[node.operator]?.let { op ->
            val leftField = itField(node.left, sources)
            val (field, operandNode, effectiveOp) = when {
                leftField != null -> Triple(leftField, node.right, op)
                else -> Triple(itField(node.right, sources) ?: return null, node.left, flipped.getValue(op))
            }
            if (operandNode is NullLiteral) {
                return when (effectiveOp) {
                    ConditionOp.Is -> Condition(field, ConditionOp.IsEmpty)
                    ConditionOp.IsNot -> Condition(field, ConditionOp.IsNotEmpty)
                    else -> null
                }
            }
            return Condition(field, effectiveOp, operand(operandNode) ?: return null)
        }
        if (node.operator == BinaryOperator.In || node.operator == BinaryOperator.NotIn) {
            val field = itField(node.right, sources) ?: return null
            val operand = operand(node.left) ?: return null
            val listLike = checked.typeOf(node.right) is LangType.ListOf
            return when {
                listLike -> Condition(field, if (node.operator == BinaryOperator.In) ConditionOp.Has else ConditionOp.HasNot, operand)
                node.operator == BinaryOperator.In -> Condition(field, ConditionOp.Contains, operand)
                else -> null
            }
        }
        return null
    }

    /** A field of the element (`it.f`, a bare `f`, `it.Type.f`, `it.title()`, `it.tags()`), outermost scope only. */
    private fun itField(node: Node, sources: Set<TypeId>): FieldRef? = fieldOf(node, sources, onThis = false)

    private fun fieldOf(node: Node, sources: Set<TypeId>, onThis: Boolean, depth: Int = 0): FieldRef? {
        if (node is MethodNode && node.arguments.isEmpty() && rootIs(node.target, onThis, depth)) {
            return when (syntax.methodsByName[node.name]) {
                BuiltinMethod.Title -> FieldRef.Title
                BuiltinMethod.Tags -> FieldRef.Tags
                else -> null
            }
        }
        val path = ArrayList<PropertyId>()
        var current = node
        var candidates: List<PropertyId>? = null
        while (true) {
            val resolution = checked.resolutions[current]
            when {
                current is MemberNode && resolution is Resolution.Field -> {
                    path.add(0, resolution.candidates.first())
                    candidates = resolution.candidates
                    current = current.target
                }
                current is MemberNode && resolution is Resolution.Qualifier -> current = current.target
                current is NameNode && resolution is Resolution.Field && !onThis && resolution.elementDepth == depth -> {
                    path.add(0, resolution.candidates.first())
                    candidates = resolution.candidates
                    break
                }
                current is NameNode && resolution is Resolution.Qualifier && !onThis && resolution.elementDepth == depth -> break
                rootIs(current, onThis, depth) -> break
                else -> return null
            }
        }
        if (path.isEmpty()) return null
        val firstCandidates = firstCandidatesOf(node) ?: candidates ?: return null
        if (firstCandidates.size > 1) {
            if (path.size != 1) return null
            val property = registry.property(firstCandidates.first()) ?: return null
            return FieldRef.Shared(sharedKeyOf(property) ?: return null, property.name)
        }
        val owner = registry.property(path.first())?.typeId ?: return null
        if (!onThis && owner !in sources) return null
        return FieldRef.Property(owner, path)
    }

    /** The candidates of the outermost property name of a chain (a shared field is one name with several). */
    private fun firstCandidatesOf(node: Node): List<PropertyId>? {
        var current = node
        var first: List<PropertyId>? = null
        while (true) {
            val resolution = checked.resolutions[current]
            if (resolution is Resolution.Field) first = resolution.candidates
            current = when (current) {
                is MemberNode -> current.target
                else -> return first
            }
        }
    }

    private fun rootIs(node: Node, onThis: Boolean, depth: Int = 0): Boolean = if (onThis) {
        node is ThisNode
    } else {
        node is ItNode && (checked.resolutions[node] as? Resolution.Element)?.depth == depth
    }

    private fun operand(node: Node): Operand? = when (node) {
        is NumberLiteral -> Operand.Literal(LangValue.Number(node.value))
        is UnaryNode -> if (node.operator == UnaryOperator.Negate && node.operand is NumberLiteral) Operand.Literal(LangValue.Number(-(node.operand as NumberLiteral).value)) else null
        is BooleanLiteral -> Operand.Literal(LangValue.Checkbox(node.value))
        is TextLiteral -> {
            val choice = checked.references.firstOrNull { it.range == node.range && it.target is RefTarget.Choice }?.target as RefTarget.Choice?
            if (choice != null) Operand.Literal(LangValue.Choice(choice.choiceId, node.value)) else Operand.Literal(LangValue.Text(node.value))
        }
        is CallNode -> when (syntax.functionsByName[node.name]) {
            BuiltinFunction.Today -> Operand.Today
            BuiltinFunction.Date -> Operand.Literal(LangValue.Date((node.arguments.single() as TextLiteral).value))
            else -> null
        }
        else -> fieldOf(node, emptySet(), onThis = true)?.let { Operand.ThisField(it) }
    }

    private fun group(argument: Node, sources: Set<TypeId>): GroupKey? {
        if (argument is LambdaNode) return null
        var key = argument
        var fallback: String? = null
        if (key is BinaryNode && key.operator == BinaryOperator.Elvis) {
            fallback = (key.right as? TextLiteral)?.value ?: return null
            key = key.left
        }
        val matching = matchingPage(key)
        if (matching != null) return matching.copy(fallback = fallback)
        if (fallback != null) return null
        val field = itField(key, sources) ?: return null
        return if (field == FieldRef.Tags) GroupKey.Tags else GroupKey.Field(field)
    }

    /** `pages(T).filter(s -> s.p in it.tags())` (or `.where`). */
    private fun matchingPage(node: Node): GroupKey.MatchingPage? {
        val filter = node as? MethodNode ?: return null
        val method = syntax.methodsByName[filter.name]
        if (method != BuiltinMethod.Filter && method != BuiltinMethod.Where) return null
        val pages = filter.target as? CallNode ?: return null
        if (syntax.functionsByName[pages.name] != BuiltinFunction.Pages) return null
        val typeId = typeOf(pages.arguments.singleOrNull() ?: return null) ?: return null
        val lambda = filter.arguments.singleOrNull() as? LambdaNode ?: return null
        val body = lambda.body as? BinaryNode ?: return null
        if (body.operator != BinaryOperator.In) return null
        val member = body.left as? MemberNode ?: return null
        val element = member.target as? NameNode ?: return null
        if (element.name != lambda.parameter) return null
        val propertyId = (checked.resolutions[member] as? Resolution.Field)?.candidates?.singleOrNull() ?: return null
        val tags = body.right as? MethodNode ?: return null
        if (syntax.methodsByName[tags.name] != BuiltinMethod.Tags || tags.arguments.isNotEmpty()) return null
        if ((checked.resolutions[tags.target] as? Resolution.Element)?.depth != 0) return null
        return GroupKey.MatchingPage(typeId, propertyId)
    }

    private fun sortKey(argument: Node, sources: Set<TypeId>): SortKey? {
        val wrapper = (argument as? CallNode)?.takeIf { it.arguments.size == 1 }
        val function = wrapper?.let { syntax.functionsByName[it.name] }
        return when (function) {
            BuiltinFunction.Desc -> SortKey(itField(wrapper.arguments.single(), sources) ?: return null, descending = true)
            BuiltinFunction.Asc -> SortKey(itField(wrapper.arguments.single(), sources) ?: return null, descending = false)
            else -> SortKey(itField(argument, sources) ?: return null, descending = false)
        }
    }
}
