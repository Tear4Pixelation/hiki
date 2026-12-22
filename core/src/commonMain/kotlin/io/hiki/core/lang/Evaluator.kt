package io.hiki.core.lang

import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId

/**
 * Evaluation limits (D3.6). Steps, not wall time, so every device gets the same result (proposed 16): one step per node
 * visit and per list element processed.
 */
data class EvaluationLimits(
    val maxSteps: Long = 2_000_000,
    val maxListSize: Int = 100_000,
    val maxTextLength: Int = 100_000,
    /** A formula reading a computed property that reads another… (D5). */
    val maxComputedNesting: Int = 16,
) {
    companion object {
        val DEFAULT: EvaluationLimits = EvaluationLimits()
    }
}

/** What `this` and the predefined names (`rows`) are for one evaluation. */
data class EvaluationScope(val thisItem: ItemRef? = null, val predefined: Map<String, LangValue> = emptyMap())

sealed interface EvaluationResult {
    data class Value(val value: LangValue) : EvaluationResult
    data class Failure(val message: String, val range: SourceRange?) : EvaluationResult
}

/** One group of a query's result: [key] (a value, a page as [LangValue.Item], or the `?:` label) and its items. */
data class QueryGroup(val key: LangValue, val items: List<ItemRef>)

/**
 * A query's result (D2/D4): the items in order and, when the query's chain has a `.group(…)`, the groups in order of
 * first appearance. An item with several keys is in each of its groups; one with none is left out (G3).
 */
data class QueryEvaluation(val items: List<ItemRef>, val groups: List<QueryGroup>?)

private class EvaluationFailure(message: String, val range: SourceRange?) : Exception(message)

/**
 * Thrown by [FormulaData.field] when a property's value can't be read: a computed property whose formula fails (D5).
 * The formula reading it fails with [message] at the place it reads the property.
 */
class FieldReadFailure(message: String) : RuntimeException(message)

/** One named value of a formula on one page (the formula popover's "Inputs", ui-databases.md; D5.4). */
data class FormulaInput(val name: String, val value: LangValue)

/** A formula's result and the values of its top-level `val`s, in order (only those computed before a failure). */
data class FormulaTrace(val result: EvaluationResult, val inputs: List<FormulaInput>)

/**
 * The evaluator (D3.5): pure and non-suspending, over [FormulaData] only. Empty semantics of D3.2: comparisons with
 * empty are false except `==`/`!=`; arithmetic with empty is empty; `x / 0` is empty; `!` of anything but `true` is
 * `true`; aggregates skip empties.
 */
class Evaluator(private val limits: EvaluationLimits = EvaluationLimits.DEFAULT) {
    /**
     * [hoist]: the cache of [program]'s `this`-independent parts for the current data (D5.3); null evaluates everything.
     * The result is the same either way.
     */
    fun evaluate(program: CheckedProgram, scope: EvaluationScope, data: FormulaData, hoist: HoistCache? = null): EvaluationResult = try {
        EvaluationResult.Value(Run(program, scope, data, limits, hoist = hoist).program())
    } catch (failure: EvaluationFailure) {
        EvaluationResult.Failure(failure.message ?: "Formula error", failure.range)
    }

    /** [evaluate], with the values of the program's top-level `val`s (the formula popover's inputs, D5.4). */
    fun trace(program: CheckedProgram, scope: EvaluationScope, data: FormulaData, hoist: HoistCache? = null): FormulaTrace {
        val run = Run(program, scope, data, limits, hoist = hoist)
        val result = try {
            EvaluationResult.Value(run.program())
        } catch (failure: EvaluationFailure) {
            EvaluationResult.Failure(failure.message ?: "Formula error", failure.range)
        }
        return FormulaTrace(result, run.topBindings.map { (name, value) -> FormulaInput(name, value) })
    }

    /**
     * Evaluates a query: its items and, if its chain groups, the groups. Null result: a failure (see [evaluate]).
     * [sourceItems], if given, replaces what the query's source call (the `pages(…)` its chain starts with,
     * [QueryShape.source]) reads, e.g. to let incomplete items through only there (D4); other `pages(…)` calls read [data].
     */
    fun evaluateQuery(
        program: CheckedProgram,
        scope: EvaluationScope,
        data: FormulaData,
        sourceItems: ((Set<TypeId>) -> List<ItemRef>)? = null,
    ): Pair<QueryEvaluation?, EvaluationResult.Failure?> = try {
        val run = Run(program, scope, data, limits, sourceItems?.let { program.queryShape().source to it })
        val value = run.program()
        val items = (value as? LangValue.Items)?.items ?: emptyList()
        val groupNode = groupOf(program.program.body, program.syntax)
        val groups = groupNode?.let { run.groups(it, items) }
        QueryEvaluation(items, groups) to null
    } catch (failure: EvaluationFailure) {
        null to EvaluationResult.Failure(failure.message ?: "Formula error", failure.range)
    }

    /**
     * Evaluates one condition of a query's `where` ([QueryShape.conjuncts]) on [item]: true only if it gives `true`
     * (D7.2 "doesn't match this view"). A failure (step limit) counts as not matching.
     */
    fun evaluateConjunct(program: CheckedProgram, conjunct: Conjunct, item: ItemRef, scope: EvaluationScope, data: FormulaData): Boolean = try {
        Run(program, scope, data, limits).conjunct(conjunct.node, item) == LangValue.Checkbox(true)
    } catch (failure: EvaluationFailure) {
        false
    }

    /** Evaluates [node] of [program] (a part of its tree, e.g. a group key) with [item] as `it`. */
    internal fun evaluatePart(program: CheckedProgram, node: Node, item: ItemRef?, scope: EvaluationScope, data: FormulaData): EvaluationResult = try {
        EvaluationResult.Value(Run(program, scope, data, limits).part(node, item))
    } catch (failure: EvaluationFailure) {
        EvaluationResult.Failure(failure.message ?: "Formula error", failure.range)
    }

    /**
     * The groups [items] fall into under [program]'s `.group(…)` key (the same rules as [evaluateQuery]); null if the
     * query doesn't group or the key fails. Used for rows kept visible although they no longer match (D7.2).
     */
    fun groupsOf(program: CheckedProgram, items: List<ItemRef>, scope: EvaluationScope, data: FormulaData): List<QueryGroup>? = try {
        groupOf(program.program.body, program.syntax)?.let { Run(program, scope, data, limits).groups(it, items) }
    } catch (failure: EvaluationFailure) {
        null
    }

    /**
     * The display order of [groups] under [program]'s group sort (`.group(k).sort(…)`, decided 2026-11-25), as indices
     * into [groups]; null when the query has no group sort or it fails. [groups] come in their default order, which
     * ties keep; empty sort values go last in both directions, as in row sorts. Inside the sort `it` is each group:
     * `it.key` its key, compared by [naturalOrder] when both are choices or pages (choice order, page titles: the
     * default group order), `it.count()` and `it.avg(it.f)` its rows. The caller keeps "No value" and fallback groups
     * last whatever this says.
     */
    fun orderGroups(
        program: CheckedProgram,
        groups: List<QueryGroup>,
        scope: EvaluationScope,
        data: FormulaData,
        naturalOrder: Comparator<LangValue>,
    ): List<Int>? {
        val sort = program.groupCalls.firstOrNull { it in program.groupSorts } ?: return null
        return try {
            Run(program, scope, data, limits).orderGroups(sort, groups, naturalOrder)
        } catch (failure: EvaluationFailure) {
            null
        }
    }

    /**
     * Which of [groups] [program]'s group filters keep (`.group(k).where(…)`, decided 2026-11-25, like SQL's HAVING):
     * one flag per group, true when every group filter gives `true` for it (`it` is the group, as in [orderGroups]);
     * null when the query has no group filter. A failure (step limit) hides every group, as a failing row condition
     * matches nothing.
     */
    fun keepGroups(program: CheckedProgram, groups: List<QueryGroup>, scope: EvaluationScope, data: FormulaData): List<Boolean>? {
        val filters = program.groupCalls.filter { it in program.groupWheres }
        if (filters.isEmpty()) return null
        return try {
            Run(program, scope, data, limits).keepGroups(filters, groups)
        } catch (failure: EvaluationFailure) {
            groups.map { false }
        }
    }

    private fun groupOf(body: Node, syntax: Syntax): MethodNode? {
        var node: Node? = body
        while (node is MethodNode) {
            if (syntax.methodsByName[node.name] == BuiltinMethod.Group) return node
            node = node.target
        }
        return null
    }
}

/** One element scope's element; in a group sort the element is the group's rows and [groupKey] its key. */
private class Frame(val element: LangValue, val groupKey: LangValue? = null)

private class Run(
    private val checked: CheckedProgram,
    private val scope: EvaluationScope,
    private val data: FormulaData,
    private val limits: EvaluationLimits,
    private val sourceOverride: Pair<CallNode?, (Set<TypeId>) -> List<ItemRef>>? = null,
    private val hoist: HoistCache? = null,
) {
    private val syntax = checked.syntax
    private val registry = checked.context.schema.registry
    private var steps = 0L
    private val frames = ArrayList<Frame>()
    private val plan: HoistPlan = if (hoist == null) HoistPlan.NONE else checked.hoistPlan

    /** The top-level `val`s computed so far, in order. */
    val topBindings = ArrayList<Pair<String, LangValue>>()

    fun program(): LangValue {
        val bindings = HashMap<String, LangValue>()
        for (binding in checked.program.bindings) {
            val value = run(binding.value, bindings)
            bindings[binding.name] = value
            topBindings += binding.name to value
        }
        return run(checked.program.body, bindings)
    }

    /** A hoisted part (D5.3): its cached value, charging the steps it took, or its evaluation, cached. */
    private fun hoisted(node: Node, bindings: Map<String, LangValue>, cache: HoistCache): LangValue {
        cache.values[node]?.let { (value, cost) ->
            step(cost)
            return value
        }
        val before = steps
        val value = evaluateNode(node, bindings)
        cache.values[node] = value to (steps - before)
        return value
    }

    fun conjunct(node: Node, item: ItemRef): LangValue = part(node, item)

    fun part(node: Node, item: ItemRef?): LangValue {
        val bindings = HashMap<String, LangValue>()
        for (binding in checked.program.bindings) bindings[binding.name] = run(binding.value, bindings)
        return if (item == null) run(node, bindings) else withElement(LangValue.Item(item)) { run(node, bindings) }
    }

    fun groups(groupNode: MethodNode, items: List<ItemRef>): List<QueryGroup> {
        val bindings = HashMap<String, LangValue>()
        for (binding in checked.program.bindings) bindings[binding.name] = run(binding.value, bindings)
        val argument = groupNode.arguments.single()
        val keyNode = (argument as? LambdaNode)?.body ?: argument
        val keyType = checked.typeOf(keyNode)
        val multiple = keyType is LangType.Items || keyType is LangType.ListOf
        val groups = LinkedHashMap<LangValue, MutableList<ItemRef>>()
        // Text keys (tags above all) group ignoring case, under the first spelling seen (tags dedupe that way, properties.md B4).
        val textKeys = HashMap<String, LangValue>()
        for (item in items) {
            val key = withElement(LangValue.Item(item)) { run(keyNode, bindings) }
            val keys: List<LangValue> = when {
                key is LangValue.Items -> key.items.map { LangValue.Item(it) }
                key is LangValue.ListValue -> key.values.filter { !it.isEmpty }.distinct()
                key.isEmpty && multiple -> emptyList()
                key.isEmpty -> listOf(LangValue.Empty)
                else -> listOf(key)
            }
            for (groupKey in keys) {
                val canonical = if (groupKey is LangValue.Text) textKeys.getOrPut(groupKey.value.lowercase()) { groupKey } else groupKey
                val members = groups.getOrPut(canonical) { ArrayList() }
                if (members.lastOrNull() != item) members.add(item)
            }
        }
        return groups.map { (key, groupItems) -> QueryGroup(key, groupItems) }
    }

    fun keepGroups(filters: List<MethodNode>, groups: List<QueryGroup>): List<Boolean> {
        val bindings = HashMap<String, LangValue>()
        for (binding in checked.program.bindings) bindings[binding.name] = run(binding.value, bindings)
        step(groups.size.toLong() * filters.size)
        return groups.map { group ->
            frames += Frame(LangValue.Items(group.items), group.key)
            try {
                filters.all { filter -> run(filter.arguments.single(), bindings) == LangValue.Checkbox(true) }
            } finally {
                frames.removeAt(frames.lastIndex)
            }
        }
    }

    fun orderGroups(sort: MethodNode, groups: List<QueryGroup>, naturalOrder: Comparator<LangValue>): List<Int> {
        val bindings = HashMap<String, LangValue>()
        for (binding in checked.program.bindings) bindings[binding.name] = run(binding.value, bindings)
        val keys = sortKeys(sort)
        step(groups.size.toLong() * keys.size)
        val values = groups.map { group ->
            frames += Frame(LangValue.Items(group.items), group.key)
            try {
                keys.map { (expression, _) -> run(expression, bindings) }
            } finally {
                frames.removeAt(frames.lastIndex)
            }
        }
        val comparator = Comparator<Int> { first, second ->
            for ((index, key) in keys.withIndex()) {
                val left = values[first][index]
                val right = values[second][index]
                if (left.isEmpty && right.isEmpty) continue
                if (left.isEmpty) return@Comparator 1
                if (right.isEmpty) return@Comparator -1
                val natural = (left is LangValue.Choice && right is LangValue.Choice) || (left is LangValue.Item && right is LangValue.Item)
                val order = if (natural) naturalOrder.compare(left, right) else compareValues(left, right)
                if (order != 0) return@Comparator if (key.second) -order else order
            }
            first.compareTo(second)
        }
        return groups.indices.sortedWith(comparator)
    }

    /** A sort's keys: each argument without its `asc`/`desc`, and whether it is descending. */
    private fun sortKeys(node: MethodNode): List<Pair<Node, Boolean>> = node.arguments.map { argument ->
        val wrapper = (argument as? CallNode)?.takeIf { syntax.functionsByName[it.name] in SORT_FUNCTIONS }
        val expression = wrapper?.arguments?.single() ?: argument
        val descending = wrapper != null && syntax.functionsByName[wrapper.name] == BuiltinFunction.Desc
        expression to descending
    }

    private fun step(count: Long = 1) {
        steps += count
        if (steps > limits.maxSteps) throw EvaluationFailure("This formula takes too long", null)
    }

    private fun <T> withElement(element: LangValue, block: () -> T): T {
        frames += Frame(element)
        try {
            return block()
        } finally {
            frames.removeAt(frames.lastIndex)
        }
    }

    private fun list(values: List<LangValue>, at: Node): LangValue.ListValue {
        if (values.size > limits.maxListSize) throw EvaluationFailure("This list is too long (more than ${limits.maxListSize} values)", at.range)
        return LangValue.ListValue(values)
    }

    private fun text(value: String, at: Node): LangValue.Text {
        if (value.length > limits.maxTextLength) throw EvaluationFailure("This text is too long (more than ${limits.maxTextLength} characters)", at.range)
        return LangValue.Text(value)
    }

    private fun run(node: Node, bindings: Map<String, LangValue>): LangValue {
        if (hoist != null && node in plan.roots) return hoisted(node, bindings, hoist)
        return evaluateNode(node, bindings)
    }

    private fun evaluateNode(node: Node, bindings: Map<String, LangValue>): LangValue {
        step()
        return when (node) {
            is NumberLiteral -> LangValue.Number(node.value)
            is TextLiteral -> LangValue.Text(node.value)
            is BooleanLiteral -> LangValue.Checkbox(node.value)
            is NullLiteral -> LangValue.Empty
            is ThisNode -> scope.thisItem?.let { LangValue.Item(it) } ?: LangValue.Empty
            is ItNode -> element(node)
            is BlockNode -> {
                val inner = HashMap(bindings)
                for (binding in node.bindings) inner[binding.name] = run(binding.value, inner)
                run(node.body, inner)
            }
            is NameNode -> name(node, bindings)
            is MemberNode -> member(node, bindings)
            is MethodNode -> method(node, bindings)
            is CallNode -> call(node, bindings)
            is LambdaNode -> run(node.body, bindings)
            is UnaryNode -> {
                val operand = run(node.operand, bindings)
                when (node.operator) {
                    UnaryOperator.Negate -> (operand as? LangValue.Number)?.let { LangValue.Number(-it.value) } ?: LangValue.Empty
                    UnaryOperator.Not -> LangValue.Checkbox(operand != LangValue.Checkbox(true))
                }
            }
            is IfNode -> if (run(node.condition, bindings) == LangValue.Checkbox(true)) run(node.whenTrue, bindings) else run(node.whenFalse, bindings)
            is BinaryNode -> binary(node, bindings)
        }
    }

    private fun element(node: Node): LangValue {
        val resolution = checked.resolutions[node] as? Resolution.Element ?: return LangValue.Empty
        return frames.getOrNull(resolution.depth)?.element ?: LangValue.Empty
    }

    private fun name(node: NameNode, bindings: Map<String, LangValue>): LangValue = when (val resolution = checked.resolutions[node]) {
        is Resolution.BindingName -> bindings[resolution.name] ?: LangValue.Empty
        is Resolution.PredefinedName -> scope.predefined[resolution.name] ?: LangValue.Empty
        is Resolution.Element -> frames.getOrNull(resolution.depth)?.element ?: LangValue.Empty
        is Resolution.Field -> field(frames.getOrNull(resolution.elementDepth ?: -1)?.element ?: LangValue.Empty, resolution.candidates, node)
        is Resolution.Qualifier -> frames.getOrNull(resolution.elementDepth ?: -1)?.element ?: LangValue.Empty
        else -> LangValue.Empty
    }

    private fun member(node: MemberNode, bindings: Map<String, LangValue>): LangValue {
        val resolution = checked.resolutions[node]
        if (resolution is Resolution.GroupKey) return frames.getOrNull(resolution.depth)?.groupKey ?: LangValue.Empty
        val target = run(node.target, bindings)
        return when (resolution) {
            is Resolution.Qualifier -> target
            is Resolution.Field -> field(target, resolution.candidates, node)
            else -> LangValue.Empty
        }
    }

    /** Reads a property on a page, instance or container; on a list of them, the flattened list of values. */
    private fun field(target: LangValue, candidates: List<PropertyId>, at: Node): LangValue = when (target) {
        is LangValue.Item -> readField(target.ref, candidates, at)
        is LangValue.Items -> list(target.items.flatMap { item -> step(); flatten(readField(item, candidates, at)) }, at)
        is LangValue.ListValue -> list(target.values.flatMap { value -> step(); if (value is LangValue.Item) flatten(readField(value.ref, candidates, at)) else emptyList() }, at)
        else -> LangValue.Empty
    }

    private fun flatten(value: LangValue): List<LangValue> = when (value) {
        is LangValue.ListValue -> value.values
        LangValue.Empty -> emptyList()
        else -> listOf(value)
    }

    private fun readField(item: ItemRef, candidates: List<PropertyId>, at: Node): LangValue {
        val propertyId = if (candidates.size == 1) {
            candidates.single()
        } else {
            candidates.firstOrNull { registry.property(it)?.typeId == item.typeId } ?: candidates.first()
        }
        return try {
            data.field(item, propertyId)
        } catch (failure: FieldReadFailure) {
            throw EvaluationFailure(failure.message ?: "Formula error", at.range)
        }
    }

    private fun method(node: MethodNode, bindings: Map<String, LangValue>): LangValue {
        val builtin = syntax.methodsByName[node.name] ?: return LangValue.Empty
        val target = run(node.target, bindings)
        if (builtin in PAGE_METHODS) return pageMethod(node, builtin, target)
        if (target is LangValue.Items) return itemsMethod(node, builtin, target.items, bindings)
        if (target is LangValue.ListValue) return aggregate(builtin, target.values, node)
        if (target.isEmpty) {
            return when (builtin) {
                BuiltinMethod.Count -> LangValue.Number(0.0)
                BuiltinMethod.Sum -> LangValue.Number(0.0)
                BuiltinMethod.Where, BuiltinMethod.Filter, BuiltinMethod.Sort, BuiltinMethod.Group -> LangValue.Items(emptyList())
                else -> LangValue.Empty
            }
        }
        return LangValue.Empty
    }

    private fun pageMethod(node: MethodNode, builtin: BuiltinMethod, target: LangValue): LangValue {
        val ref = (target as? LangValue.Item)?.ref ?: return LangValue.Empty
        return when (builtin) {
            BuiltinMethod.Id -> LangValue.Text(ref.pageId.value)
            BuiltinMethod.Title -> text(data.title(ref), node)
            BuiltinMethod.Tags -> list(data.tags(ref).map { LangValue.Text(it) }, node)
            BuiltinMethod.GetProperty -> {
                val path = (checked.resolutions[node] as? Resolution.PropertyPath)?.propertyIds ?: return LangValue.Empty
                var value: LangValue = target
                for (propertyId in path) value = field(value, listOf(propertyId), node)
                value
            }
            else -> LangValue.Empty
        }
    }

    private fun itemsMethod(node: MethodNode, builtin: BuiltinMethod, items: List<ItemRef>, bindings: Map<String, LangValue>): LangValue {
        fun perItem(argument: Node, item: ItemRef): LangValue {
            step()
            return withElement(LangValue.Item(item)) { run(argument, bindings) }
        }
        return when (builtin) {
            BuiltinMethod.Count -> LangValue.Number(items.size.toDouble())
            BuiltinMethod.Group -> LangValue.Items(items)
            BuiltinMethod.Where, BuiltinMethod.Filter -> {
                // A group filter hides groups ([Evaluator.keepGroups]); the rows pass through it unchanged.
                if (node in checked.groupWheres) return LangValue.Items(items)
                val condition = node.arguments.single()
                val split = if (hoist != null) plan.whereSplits[node] else null
                if (split != null) return LangValue.Items(splitWhere(node, condition, split, items, bindings, hoist!!))
                LangValue.Items(items.filter { perItem(condition, it) == LangValue.Checkbox(true) })
            }
            // A group sort orders the groups ([Evaluator.orderGroups]); the rows pass through it unchanged.
            BuiltinMethod.Sort -> LangValue.Items(if (node in checked.groupSorts) items else sort(node, items, bindings))
            else -> aggregate(builtin, items.map { perItem(node.arguments.single(), it) }, node)
        }
    }

    /**
     * `items.where(c1 && … && ck)` where the first [prefix] conditions are hoistable (D5.3): the items passing them are
     * computed once per data state and cached; the other conditions run per evaluation on those. Steps are charged as
     * the plain evaluation charges them (the element's step, the lambda's, one per `&&`, then each condition until one
     * isn't true), so the result, a step-limit failure included, is the same.
     */
    private fun splitWhere(
        node: MethodNode,
        condition: Node,
        split: WhereSplit,
        items: List<ItemRef>,
        bindings: Map<String, LangValue>,
        cache: HoistCache,
    ): List<ItemRef> {
        val prefix = split.prefix
        val conjuncts = conjunctsOf((condition as? LambdaNode)?.body ?: condition)
        val overhead = 1L + (if (condition is LambdaNode) 1 else 0) + (conjuncts.size - 1)
        fun passes(item: ItemRef, from: Int, until: Int): Boolean = withElement(LangValue.Item(item)) {
            (from until until).all { run(conjuncts[it], bindings) == LangValue.Checkbox(true) }
        }
        val hoisted = cache.wheres[node]?.also { step(it.cost) } ?: run {
            val before = steps
            val passing = items.filter { item ->
                step(overhead)
                passes(item, 0, prefix)
            }
            HoistedWhere(passing, steps - before).also { cache.wheres[node] = it }
        }
        val survivors = hoisted.survivors
        if (split.tagConjunct && survivors.isNotEmpty()) {
            tagFilter(conjuncts[prefix] as BinaryNode, hoisted, bindings)?.let { passing ->
                return passing.filter { passes(it, prefix + 1, conjuncts.size) }
            }
        }
        return survivors.filter { passes(it, prefix, conjuncts.size) }
    }

    /**
     * `x in it.tags()` over the hoisted survivors through the tag index ([FormulaData.pagesTagged]): `x` is evaluated
     * once (it doesn't read the element) and the steps charged are those of evaluating the condition on every survivor
     * (the condition's node, `x`, the method and its element, one per tag compared). Null when `x` isn't text or the
     * data has no tag index: then the condition runs element by element.
     */
    private fun tagFilter(conjunct: BinaryNode, hoisted: HoistedWhere, bindings: Map<String, LangValue>): List<ItemRef>? {
        val survivors = hoisted.survivors
        val before = steps
        val value = withElement(LangValue.Item(survivors.first())) { run(conjunct.left, bindings) }
        val leftCost = steps - before
        val tag = when (value) {
            is LangValue.Text -> value.value
            is LangValue.Choice -> value.label
            else -> null
        }
        val tagged = tag?.let { data.pagesTagged(it) }
        if (tagged == null) {
            steps = before
            return null
        }
        if (hoisted.tagCount < 0) hoisted.tagCount = survivors.sumOf { data.tags(it).size.toLong() }
        step(survivors.size * (TAG_CONJUNCT_STEPS + leftCost) - leftCost + hoisted.tagCount)
        if (tagged.size >= survivors.size) return survivors.filter { it.pageId in tagged }
        val byPage = hoisted.byPage ?: HashMap<io.hiki.core.model.PageId, IntArray>().also { built ->
            val positions = HashMap<io.hiki.core.model.PageId, MutableList<Int>>()
            survivors.forEachIndexed { position, item -> positions.getOrPut(item.pageId) { ArrayList(1) } += position }
            for ((pageId, list) in positions) built[pageId] = list.toIntArray()
            hoisted.byPage = built
        }
        val positions = ArrayList<Int>()
        for (pageId in tagged) byPage[pageId]?.let { for (position in it) positions += position }
        positions.sort()
        return positions.map { survivors[it] }
    }

    private fun sort(node: MethodNode, items: List<ItemRef>, bindings: Map<String, LangValue>): List<ItemRef> {
        val keys = sortKeys(node)
        step(items.size.toLong() * keys.size)
        val rows = items.map { item ->
            SortRow(item, keys.map { (expression, _) -> withElement(LangValue.Item(item)) { run(expression, bindings) } }, data.title(item))
        }
        val comparator = Comparator<SortRow> { first, second ->
            for ((index, key) in keys.withIndex()) {
                val left = first.keys[index]
                val right = second.keys[index]
                if (left.isEmpty && right.isEmpty) continue
                if (left.isEmpty) return@Comparator 1
                if (right.isEmpty) return@Comparator -1
                val firstLower = first.lowerKeys[index]
                val secondLower = second.lowerKeys[index]
                // Texts compare ignoring case, then as written (compareTitles), with the lower case computed once.
                val order = if (firstLower != null && secondLower != null) {
                    firstLower.compareTo(secondLower).takeIf { it != 0 } ?: compareValues(left, right)
                } else {
                    compareValues(left, right)
                }
                if (order != 0) return@Comparator if (key.second) -order else order
            }
            first.lowerTitle.compareTo(second.lowerTitle).takeIf { it != 0 }
                ?: first.title.compareTo(second.title).takeIf { it != 0 }
                ?: first.item.pageId.value.compareTo(second.item.pageId.value).takeIf { it != 0 }
                ?: first.item.path.storageKey.compareTo(second.item.path.storageKey)
        }
        return rows.sortedWith(comparator).map { it.item }
    }

    private class SortRow(val item: ItemRef, val keys: List<LangValue>, val title: String) {
        val lowerTitle: String = title.lowercase()
        val lowerKeys: List<String?> = keys.map { key ->
            when (key) {
                is LangValue.Text -> key.value.lowercase()
                is LangValue.Choice -> key.label.lowercase()
                else -> null
            }
        }
    }

    private fun aggregate(builtin: BuiltinMethod, values: List<LangValue>, at: Node): LangValue {
        step(values.size.toLong())
        return aggregateValues(builtin, values, at)
    }

    private fun aggregateValues(builtin: BuiltinMethod, values: List<LangValue>, at: Node): LangValue {
        val present = values.filter { !it.isEmpty }
        return when (builtin) {
            BuiltinMethod.Count -> LangValue.Number(present.size.toDouble())
            BuiltinMethod.Sum -> LangValue.Number(present.filterIsInstance<LangValue.Number>().fold(0.0) { total, value -> total + value.value })
            BuiltinMethod.Avg -> {
                val numbers = present.filterIsInstance<LangValue.Number>()
                if (numbers.isEmpty()) LangValue.Empty else finite(numbers.fold(0.0) { total, value -> total + value.value } / numbers.size)
            }
            BuiltinMethod.Min, BuiltinMethod.Max -> {
                val ordered = present.filter { it is LangValue.Number || it is LangValue.Date || it is LangValue.DateTime }
                if (ordered.isEmpty()) {
                    LangValue.Empty
                } else {
                    var best = ordered.first()
                    for (value in ordered.drop(1)) {
                        val order = compareValues(value, best)
                        if ((builtin == BuiltinMethod.Min && order < 0) || (builtin == BuiltinMethod.Max && order > 0)) best = value
                    }
                    best
                }
            }
            else -> LangValue.Empty
        }.also { if (it is LangValue.ListValue) list(it.values, at) }
    }

    private fun finite(number: Double): LangValue = if (number.isNaN() || number.isInfinite()) LangValue.Empty else LangValue.Number(number)

    private fun call(node: CallNode, bindings: Map<String, LangValue>): LangValue {
        val builtin = syntax.functionsByName[node.name] ?: return LangValue.Empty
        return when (builtin) {
            BuiltinFunction.Pages -> {
                val types = (checked.resolutions[node] as? Resolution.Types)?.typeIds ?: return LangValue.Items(emptyList())
                val override = sourceOverride?.takeIf { it.first === node }?.second
                val items = if (types.isEmpty()) data.allPages() else override?.invoke(types.toSet()) ?: data.items(types.toSet())
                if (items.size > limits.maxListSize) throw EvaluationFailure("This list is too long (more than ${limits.maxListSize} pages)", node.range)
                step(items.size.toLong())
                LangValue.Items(items)
            }
            BuiltinFunction.Children -> {
                val page = scope.thisItem?.pageId ?: return LangValue.Items(emptyList())
                val typeId = (checked.resolutions[node] as? Resolution.Types)?.typeIds?.singleOrNull()
                val items = data.children(page, typeId)
                step(items.size.toLong())
                LangValue.Items(items)
            }
            BuiltinFunction.Page -> {
                val pageId = (checked.resolutions[node] as? Resolution.PageById)?.pageId ?: return LangValue.Empty
                data.page(pageId)?.let { LangValue.Item(it) } ?: LangValue.Empty
            }
            BuiltinFunction.Avg, BuiltinFunction.Sum, BuiltinFunction.Min, BuiltinFunction.Max, BuiltinFunction.Count -> {
                val argument = run(node.arguments.single(), bindings)
                val method = when (builtin) {
                    BuiltinFunction.Avg -> BuiltinMethod.Avg
                    BuiltinFunction.Sum -> BuiltinMethod.Sum
                    BuiltinFunction.Min -> BuiltinMethod.Min
                    BuiltinFunction.Max -> BuiltinMethod.Max
                    else -> BuiltinMethod.Count
                }
                when (argument) {
                    is LangValue.Items -> if (method == BuiltinMethod.Count) LangValue.Number(argument.items.size.toDouble()) else LangValue.Empty
                    is LangValue.ListValue -> aggregate(method, argument.values, node)
                    else -> aggregate(method, emptyList(), node)
                }
            }
            BuiltinFunction.Round -> {
                val value = run(node.arguments.first(), bindings) as? LangValue.Number ?: return LangValue.Empty
                val digits = node.arguments.getOrNull(1)?.let { run(it, bindings) as? LangValue.Number }?.value ?: 0.0
                finite(roundNumber(value.value, digits.toInt()))
            }
            BuiltinFunction.Today -> LangValue.Date(data.today)
            BuiltinFunction.Date -> LangValue.Date((node.arguments.single() as TextLiteral).value)
            BuiltinFunction.Asc, BuiltinFunction.Desc -> run(node.arguments.single(), bindings)
        }
    }

    private fun binary(node: BinaryNode, bindings: Map<String, LangValue>): LangValue {
        val left = run(node.left, bindings)
        when (node.operator) {
            BinaryOperator.And -> return LangValue.Checkbox(left == TRUE && run(node.right, bindings) == TRUE)
            BinaryOperator.Or -> return LangValue.Checkbox(left == TRUE || run(node.right, bindings) == TRUE)
            BinaryOperator.Elvis -> return if (left.isEmpty) run(node.right, bindings) else left
            else -> Unit
        }
        val right = run(node.right, bindings)
        return when (node.operator) {
            BinaryOperator.In, BinaryOperator.NotIn -> LangValue.Checkbox(contains(right, left) != (node.operator == BinaryOperator.NotIn))
            BinaryOperator.Eq -> LangValue.Checkbox(same(left, right))
            BinaryOperator.Ne -> LangValue.Checkbox(!same(left, right))
            BinaryOperator.Lt, BinaryOperator.Le, BinaryOperator.Gt, BinaryOperator.Ge -> {
                if (left.isEmpty || right.isEmpty) return FALSE
                val order = compareOrdered(left, right) ?: return FALSE
                LangValue.Checkbox(
                    when (node.operator) {
                        BinaryOperator.Lt -> order < 0
                        BinaryOperator.Le -> order <= 0
                        BinaryOperator.Gt -> order > 0
                        else -> order >= 0
                    },
                )
            }
            BinaryOperator.Plus, BinaryOperator.Minus, BinaryOperator.Times, BinaryOperator.Divide -> {
                if (node.operator == BinaryOperator.Plus && checked.types[node] == LangType.Text) {
                    // Joining text (proposed 80): each side's display form, an empty side as nothing.
                    val joined = displayText(left) + displayText(right)
                    return if (joined.isEmpty()) LangValue.Empty else text(joined, node)
                }
                if (node.operator == BinaryOperator.Plus && checked.types[node] is LangType.Items) return union(left, right, node)
                if (left.isEmpty || right.isEmpty) return LangValue.Empty
                if (node.operator == BinaryOperator.Plus && left !is LangValue.Number && right !is LangValue.Number) {
                    return text(textOf(left) + textOf(right), node)
                }
                val first = (left as? LangValue.Number)?.value ?: return LangValue.Empty
                val second = (right as? LangValue.Number)?.value ?: return LangValue.Empty
                when (node.operator) {
                    BinaryOperator.Plus -> finite(first + second)
                    BinaryOperator.Minus -> finite(first - second)
                    BinaryOperator.Times -> finite(first * second)
                    else -> if (second == 0.0) LangValue.Empty else finite(first / second)
                }
            }
            else -> LangValue.Empty
        }
    }

    /**
     * `a + b` of pages: the items of both, each page (or instance) once, ordered by page id, then path (D3.2). An item
     * in both keeps the side that knows its type (`children() + pages(Note)`).
     */
    private fun union(left: LangValue, right: LangValue, node: BinaryNode): LangValue.Items {
        val byPlace = LinkedHashMap<Pair<PageId, String>, ItemRef>()
        for (item in (left as? LangValue.Items)?.items.orEmpty() + (right as? LangValue.Items)?.items.orEmpty()) {
            val place = item.pageId to item.path.storageKey
            val known = byPlace[place]
            if (known == null || (known.typeId == null && item.typeId != null)) byPlace[place] = item
        }
        if (byPlace.size > limits.maxListSize) throw EvaluationFailure("This list is too long (more than ${limits.maxListSize} pages)", node.range)
        step(byPlace.size.toLong())
        return LangValue.Items(byPlace.values.sortedWith(compareBy<ItemRef> { it.pageId.value }.thenBy { it.path.storageKey }))
    }

    private fun textOf(value: LangValue): String = when (value) {
        is LangValue.Text -> value.value
        is LangValue.Choice -> value.label
        else -> ""
    }

    /** A value as text joined to other text: numbers as shown, a page by its title, lists comma-separated, empty as "". */
    private fun displayText(value: LangValue): String = when (value) {
        LangValue.Empty -> ""
        is LangValue.Text -> value.value
        is LangValue.Item -> data.title(value.ref)
        is LangValue.ListValue -> {
            step(value.values.size.toLong())
            value.values.filter { !it.isEmpty }.joinToString(", ") { displayText(it) }
        }
        else -> formatValue(value)
    }

    /** `x in list` and text contains text; text matches ignoring case (proposed 12). */
    private fun contains(container: LangValue, value: LangValue): Boolean = when (container) {
        is LangValue.ListValue -> {
            step(container.values.size.toLong())
            container.values.any { sameIgnoringCase(it, value) }
        }
        is LangValue.Items -> {
            val ref = (value as? LangValue.Item)?.ref
            ref != null && container.items.any { it.pageId == ref.pageId && it.path == ref.path }
        }
        is LangValue.Text, is LangValue.Choice -> {
            val text = textOf(value)
            !value.isEmpty && value !is LangValue.ListValue && textOf(container).lowercase().contains(text.lowercase())
        }
        else -> false
    }

    private fun sameIgnoringCase(first: LangValue, second: LangValue): Boolean {
        val firstText = (first as? LangValue.Text)?.value ?: (first as? LangValue.Choice)?.label
        val secondText = (second as? LangValue.Text)?.value ?: (second as? LangValue.Choice)?.label
        if (firstText != null && secondText != null && (first is LangValue.Text || second is LangValue.Text)) {
            return firstText.equals(secondText, ignoreCase = true)
        }
        return same(first, second)
    }

    private companion object {
        val TRUE = LangValue.Checkbox(true)

        /** The steps of `x in it.tags()` on one element besides `x` and the tags compared: the `in`, the method, `it`. */
        const val TAG_CONJUNCT_STEPS = 3L
        val FALSE = LangValue.Checkbox(false)
    }
}

/** `==` (D3.2): two empties are equal; a choice equals text with its label; dates compare with date-times as instants. */
internal fun same(first: LangValue, second: LangValue): Boolean {
    if (first.isEmpty || second.isEmpty) return first.isEmpty && second.isEmpty
    return when {
        first is LangValue.Choice && second is LangValue.Choice -> first.choiceId == second.choiceId
        first is LangValue.Choice && second is LangValue.Text -> first.label == second.value
        first is LangValue.Text && second is LangValue.Choice -> first.value == second.label
        (first is LangValue.Date || first is LangValue.DateTime) && (second is LangValue.Date || second is LangValue.DateTime) ->
            if (first::class == second::class) first == second else instantMillis(first) == instantMillis(second)
        first is LangValue.Item && second is LangValue.Item -> first.ref.pageId == second.ref.pageId && first.ref.path == second.ref.path
        first is LangValue.ListValue && second is LangValue.ListValue ->
            first.values.size == second.values.size && first.values.indices.all { same(first.values[it], second.values[it]) }
        else -> first == second
    }
}

/** Order of numbers, dates and date-times; null for values without an order. */
internal fun compareOrdered(first: LangValue, second: LangValue): Int? = when {
    first is LangValue.Number && second is LangValue.Number -> first.value.compareTo(second.value)
    first is LangValue.Date && second is LangValue.Date -> first.value.compareTo(second.value)
    (first is LangValue.Date || first is LangValue.DateTime) && (second is LangValue.Date || second is LangValue.DateTime) -> {
        val firstMillis = instantMillis(first)
        val secondMillis = instantMillis(second)
        if (firstMillis == null || secondMillis == null) null else firstMillis.compareTo(secondMillis)
    }
    else -> null
}

/** Sort order of any two non-empty values: ordered kinds by value, text and choices by label ignoring case, then as written. */
internal fun compareValues(first: LangValue, second: LangValue): Int {
    compareOrdered(first, second)?.let { return it }
    val firstText = sortText(first)
    val secondText = sortText(second)
    if (firstText != null && secondText != null) return compareTitles(firstText, secondText)
    if (first is LangValue.Checkbox && second is LangValue.Checkbox) return first.value.compareTo(second.value)
    return rank(first).compareTo(rank(second))
}

private fun sortText(value: LangValue): String? = when (value) {
    is LangValue.Text -> value.value
    is LangValue.Choice -> value.label
    else -> null
}

private fun rank(value: LangValue): Int = when (value) {
    is LangValue.Number -> 0
    is LangValue.Date, is LangValue.DateTime -> 1
    is LangValue.Text, is LangValue.Choice -> 2
    is LangValue.Checkbox -> 3
    else -> 4
}

/** Titles and texts: ignoring case first, then as written, so the order is total and the same everywhere. */
internal fun compareTitles(first: String, second: String): Int =
    first.lowercase().compareTo(second.lowercase()).takeIf { it != 0 } ?: first.compareTo(second)
