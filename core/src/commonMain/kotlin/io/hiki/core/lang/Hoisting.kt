package io.hiki.core.lang

/**
 * Hoisting (docs/databases.md D5.3, proposed 26): the parts of a computed formula that use neither `this` nor an
 * element of an enclosing lambda (nor `rows`) give the same value on every page, so they are evaluated once per data
 * state and shared by every evaluation of the formula: `pages(Assessment).where("school" in it.tags())` once, not once
 * per Subject. The language is pure, which makes this safe.
 *
 * A [HoistCache] belongs to one checked formula and one state of the data: the owner (`ComputedProperties`) drops it
 * whenever something the formula reads changes. Reusing a value charges the steps its evaluation took, so the step
 * limit (D3.6) fails exactly where a plain evaluation fails: hoisting never changes a result, only the time it takes.
 */
class HoistCache {
    internal val values = HashMap<Node, Pair<LangValue, Long>>()
    internal val wheres = HashMap<Node, HoistedWhere>()

    /** How many parts are cached (tests, measurements). */
    val size: Int get() = values.size + wheres.size

    fun clear() {
        values.clear()
        wheres.clear()
    }
}

/**
 * The items passing a `where`'s hoisted conditions ([survivors], in order) and the steps that took ([cost]); for a tag
 * condition after them ([WhereSplit.tagConjunct]), each page's positions among them and the survivors' tag count.
 */
internal class HoistedWhere(val survivors: List<ItemRef>, val cost: Long) {
    var byPage: Map<io.hiki.core.model.PageId, IntArray>? = null
    var tagCount: Long = -1
}

/**
 * How a `where`/`filter` on a hoistable list with the condition `c1 && c2 && …` is split (D5.3): its first [prefix]
 * conditions use neither `this` nor an outer element, so the items passing them are computed once per data state;
 * [tagConjunct]: the next condition is `x in it.tags()` with `x` the same for every element (`this.subjectTag`), so it
 * is answered from the tag index ([FormulaData.pagesTagged]) instead of element by element.
 */
internal data class WhereSplit(val prefix: Int, val tagConjunct: Boolean)

/**
 * What can be hoisted in one program. [roots]: the largest parts independent of `this` and enclosing elements (never
 * literals or plain names). [whereSplits]: `where`s split as [WhereSplit] says, with the same step accounting as the
 * plain `&&`.
 */
internal class HoistPlan(val roots: Set<Node>, val whereSplits: Map<MethodNode, WhereSplit>) {
    companion object {
        val NONE = HoistPlan(emptySet(), emptyMap())
    }
}

private class PartInfo(val minElement: Int, val usesScope: Boolean, val names: Set<String>)

internal fun hoistPlanOf(checked: CheckedProgram): HoistPlan {
    val analyzer = HoistAnalyzer(checked)
    return analyzer.plan()
}

private class HoistAnalyzer(private val checked: CheckedProgram) {
    private val syntax = checked.syntax
    private val depthOf = HashMap<Node, Int>()
    private val parentOf = HashMap<Node, Node?>()
    private val bindingValues = ArrayList<Pair<Binding, Int>>()
    private val info = HashMap<Node, PartInfo>()
    private var scopedNames: Set<String> = emptySet()

    fun plan(): HoistPlan {
        for (binding in checked.program.bindings) {
            bindingValues += binding to 0
            index(binding.value, 0, null)
        }
        index(checked.program.body, 0, null)
        // Names bound to a value that depends on the evaluation's scope make every use depend on it too (fixpoint).
        var changed = true
        while (changed) {
            info.clear()
            val before = scopedNames
            val next = HashSet(scopedNames)
            for ((binding, depth) in bindingValues) {
                val part = infoOf(binding.value)
                if (!hoistable(part, depth)) next += binding.name
            }
            scopedNames = next
            changed = next != before
        }
        info.clear()
        val roots = LinkedHashSet<Node>()
        val splits = LinkedHashMap<MethodNode, WhereSplit>()
        for ((node, depth) in depthOf) {
            val part = infoOf(node)
            if (hoistable(part, depth) && worthHoisting(node)) {
                val parent = parentOf[node]
                val parentHoistable = parent != null && hoistable(infoOf(parent), depthOf.getValue(parent))
                if (!parentHoistable) roots += node
            }
            if (node is MethodNode) whereSplit(node, depth)?.let { splits[node] = it }
        }
        return if (roots.isEmpty() && splits.isEmpty()) HoistPlan.NONE else HoistPlan(roots, splits)
    }

    private fun hoistable(part: PartInfo, depth: Int): Boolean = !part.usesScope && part.minElement >= depth && part.names.none { it in scopedNames }

    private fun worthHoisting(node: Node): Boolean = when (node) {
        is NumberLiteral, is TextLiteral, is BooleanLiteral, is NullLiteral, is NameNode, is LambdaNode, is ThisNode, is ItNode -> false
        else -> true
    }

    /** How a `where` can be split (its leading hoistable conditions, a tag condition after them), or null. */
    private fun whereSplit(node: MethodNode, depth: Int): WhereSplit? {
        val builtin = syntax.methodsByName[node.name]
        if (builtin != BuiltinMethod.Where && builtin != BuiltinMethod.Filter) return null
        // A group filter passes the rows through ([Evaluator.keepGroups] runs it per group).
        if (node in checked.groupWheres) return null
        if (checked.typeOf(node.target) !is LangType.Items || node.arguments.size != 1) return null
        if (!hoistable(infoOf(node.target), depth)) return null
        // The whole `where` hoisted already: nothing to split.
        if (hoistable(infoOf(node), depth)) return null
        val argument = node.arguments.single()
        val conjuncts = conjunctsOf((argument as? LambdaNode)?.body ?: argument)
        var prefix = 0
        for (conjunct in conjuncts) {
            if (!hoistable(infoOf(conjunct), depth)) break
            prefix++
        }
        if (prefix >= conjuncts.size) return null
        val tag = isTagConjunct(conjuncts[prefix], depth)
        return if (prefix >= 1 || tag) WhereSplit(prefix, tag) else null
    }

    /**
     * `x in it.tags()` (or `x in s.tags()` for the lambda's named element) where `x` doesn't read the element of scope
     * [depth]: the same `x` for every element.
     */
    private fun isTagConjunct(node: Node, depth: Int): Boolean {
        if (node !is BinaryNode || node.operator != BinaryOperator.In) return false
        val tags = node.right as? MethodNode ?: return false
        if (syntax.methodsByName[tags.name] != BuiltinMethod.Tags || tags.arguments.isNotEmpty()) return false
        val element = checked.resolutions[tags.target] as? Resolution.Element ?: return false
        if (element.depth != depth) return false
        var readsElement = false
        node.left.walk { part ->
            val reads = when (val resolution = checked.resolutions[part]) {
                is Resolution.Element -> resolution.depth == depth
                is Resolution.Field -> resolution.elementDepth == depth
                is Resolution.Qualifier -> resolution.elementDepth == depth
                else -> false
            }
            if (reads) readsElement = true
        }
        return !readsElement
    }

    private fun index(node: Node, depth: Int, parent: Node?) {
        depthOf[node] = depth
        parentOf[node] = parent
        when (node) {
            is MemberNode -> index(node.target, depth, node)
            is MethodNode -> {
                index(node.target, depth, node)
                val inner = if (opensElement(node)) depth + 1 else depth
                node.arguments.forEach { index(it, inner, node) }
            }
            is CallNode -> node.arguments.forEach { index(it, depth, node) }
            is LambdaNode -> index(node.body, depth, node)
            is UnaryNode -> index(node.operand, depth, node)
            is BinaryNode -> {
                index(node.left, depth, node)
                index(node.right, depth, node)
            }
            is IfNode -> {
                index(node.condition, depth, node)
                index(node.whenTrue, depth, node)
                index(node.whenFalse, depth, node)
            }
            is BlockNode -> {
                for (binding in node.bindings) {
                    bindingValues += binding to depth
                    index(binding.value, depth, node)
                }
                index(node.body, depth, node)
            }
            else -> Unit
        }
    }

    /** Whether the method's arguments run with an element (`it`) of their own: a method on pages (D3.2). */
    private fun opensElement(node: MethodNode): Boolean {
        val builtin = syntax.methodsByName[node.name] ?: return false
        val target = checked.typeOf(node.target)
        // A total on a group (in a group sort) runs over its rows.
        return builtin in ELEMENT_METHODS && (target is LangType.Items || target is LangType.Group)
    }

    private fun infoOf(node: Node): PartInfo = info[node] ?: computeInfo(node).also { info[node] = it }

    private fun computeInfo(node: Node): PartInfo {
        var minElement = Int.MAX_VALUE
        var usesScope = false
        val names = HashSet<String>()
        fun merge(child: Node) {
            val part = infoOf(child)
            minElement = minOf(minElement, part.minElement)
            usesScope = usesScope || part.usesScope
            names += part.names
        }
        when (val resolution = checked.resolutions[node]) {
            is Resolution.Element -> minElement = minOf(minElement, resolution.depth)
            is Resolution.GroupKey -> minElement = minOf(minElement, resolution.depth)
            is Resolution.Field -> resolution.elementDepth?.let { minElement = minOf(minElement, it) }
            is Resolution.Qualifier -> resolution.elementDepth?.let { minElement = minOf(minElement, it) }
            is Resolution.PredefinedName -> usesScope = true
            is Resolution.BindingName -> names += resolution.name
            else -> Unit
        }
        when (node) {
            is ThisNode -> usesScope = true
            is CallNode -> {
                if (syntax.functionsByName[node.name] == BuiltinFunction.Children) usesScope = true
                node.arguments.forEach(::merge)
            }
            is MemberNode -> merge(node.target)
            is MethodNode -> {
                merge(node.target)
                node.arguments.forEach(::merge)
            }
            is LambdaNode -> merge(node.body)
            is UnaryNode -> merge(node.operand)
            is BinaryNode -> {
                merge(node.left)
                merge(node.right)
            }
            is IfNode -> {
                merge(node.condition)
                merge(node.whenTrue)
                merge(node.whenFalse)
            }
            is BlockNode -> {
                node.bindings.forEach { merge(it.value) }
                merge(node.body)
            }
            else -> Unit
        }
        return PartInfo(minElement, usesScope, names)
    }

    private companion object {
        val ELEMENT_METHODS = setOf(
            BuiltinMethod.Where, BuiltinMethod.Filter, BuiltinMethod.Sort, BuiltinMethod.Group,
            BuiltinMethod.Avg, BuiltinMethod.Sum, BuiltinMethod.Min, BuiltinMethod.Max,
        )
    }
}

/**
 * The references of [text] in [context] (D12's index): all of them if it checks, those before the first error
 * otherwise (empty for a syntax error). What a computed formula reads, also while it is broken (D5.3).
 */
fun referencesOf(text: String, context: LangContext, syntax: Syntax = HIKI_SYNTAX): List<CodeReference> {
    if (text.isBlank()) return emptyList()
    val checker = Checker(context, syntax)
    return try {
        checker.check(parse(text, syntax)).references
    } catch (error: LangError) {
        checker.referencesSoFar
    }
}

/** `a && b && c` (left-associated, as parsed) as `[a, b, c]`; anything else as itself. */
internal fun conjunctsOf(node: Node): List<Node> =
    if (node is BinaryNode && node.operator == BinaryOperator.And) conjunctsOf(node.left) + node.right else listOf(node)
