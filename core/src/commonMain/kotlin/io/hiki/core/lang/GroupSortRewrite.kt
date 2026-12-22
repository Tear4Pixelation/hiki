package io.hiki.core.lang

/**
 * The OPS 20 rewrite of row calls written after `.group(…)` (decided 2026-11-25, docs/databases.md D2.1, D2.8): until
 * OPS 19 `pages(T).group(it.a).sort(it.b)` sorted the rows within the groups and `pages(T).group(it.a).where(it.c > 1)`
 * filtered the rows; now everything after `.group(…)` is about the groups (a group sort, a group filter). A stored
 * query of the old meaning becomes `pages(T).where(it.c > 1).sort(it.b).group(it.a)`, which shows the same rows in the
 * same order and the same groups (grouping is stable and was always done on the chain's final rows).
 *
 * Purely syntactic (no schema), so every device and the server decide the same way:
 * - a sort or where right after a group is **old** when its keys or condition read the row (`it.b`, a bare `b`,
 *   `it.title()`, `it.Book.b`) and never the group (`it.key`, `it.count()`, `it.avg(…)`): such a call can only mean
 *   rows. It moves one call to the left at a time, so `.group(k).where(c).sort(s)` becomes `.where(c).sort(s).group(k)`
 *   in two swaps, in the order written. A group sort or group filter is never rewritten, so the rewrite is idempotent
 *   and safe to run after every push.
 * - the two calls swap with whatever is written in front of each (spaces, line breaks, a comment), only when each
 *   starts with its dot (not inside brackets), and the result must parse; anything else is left as it is.
 *
 * Returns the rewritten text, or null when there is nothing to rewrite or it can't be rewritten safely.
 */
fun rewriteOldGroupSorts(text: String, syntax: Syntax = HIKI_SYNTAX): String? {
    if (text.isBlank()) return null
    var current = text
    var changed = false
    repeat(MAX_REWRITES) {
        val program = try {
            parse(current, syntax)
        } catch (error: LangError) {
            // The original doesn't parse: nothing to do. A rewrite that broke parsing: leave the original.
            return null
        }
        val (group, sort) = OldGroupSorts(program, syntax).first() ?: return if (changed) current else null
        val receiverEnd = group.target.range.end
        val groupPart = current.substring(receiverEnd, group.range.end)
        val sortPart = current.substring(group.range.end, sort.range.end)
        val dot = syntax.operator(Operator.Dot)
        if (!code(groupPart, syntax).startsWith(dot + group.name) || !code(sortPart, syntax).startsWith(dot + sort.name)) return null
        current = current.substring(0, receiverEnd) + sortPart + groupPart + current.substring(sort.range.end)
        changed = true
    }
    return null
}

/** Whether [text] holds a row sort written after `.group(…)` that [rewriteOldGroupSorts] would rewrite. */
fun holdsOldGroupSort(text: String, syntax: Syntax = HIKI_SYNTAX): Boolean = rewriteOldGroupSorts(text, syntax) != null

/** [part] without the spaces and line comments in front of its code (a comment moves with the call it precedes). */
private fun code(part: String, syntax: Syntax): String {
    var rest = part.trimStart()
    while (rest.startsWith(syntax.lineComment)) {
        val newline = rest.indexOf('\n')
        rest = if (newline < 0) "" else rest.substring(newline + 1).trimStart()
    }
    return rest
}

/** At most this many swaps per query (each moves a call one group to the left; real queries need one or two). */
private const val MAX_REWRITES = 16

/** The calls that meant rows after `.group(…)` until OPS 19 and mean groups since (2026-11-25). */
private val ROW_CALLS = setOf(BuiltinMethod.Sort, BuiltinMethod.Where, BuiltinMethod.Filter)

/** Finds `.group(…).sort(…)` / `.group(…).where(…)` pairs whose call means rows (see [rewriteOldGroupSorts]). */
private class OldGroupSorts(private val program: Program, private val syntax: Syntax) {
    private val topNames: Set<String> = program.bindings.mapTo(HashSet()) { it.name }

    fun first(): Pair<MethodNode, MethodNode>? {
        var found: Pair<MethodNode, MethodNode>? = null
        fun inspect(node: Node) {
            if (found != null || node !is MethodNode || syntax.methodsByName[node.name] !in ROW_CALLS) return
            val group = node.target as? MethodNode ?: return
            if (syntax.methodsByName[group.name] != BuiltinMethod.Group || group.arguments.size != 1) return
            if (meansRows(node)) found = group to node
        }
        program.bindings.forEach { binding -> binding.value.walk(::inspect) }
        program.body.walk(::inspect)
        return found
    }

    private var rowUses = 0
    private var groupUses = 0

    /** Whether [sort]'s keys (or a where's condition) read the row and never the group. */
    private fun meansRows(sort: MethodNode): Boolean {
        rowUses = 0
        groupUses = 0
        for (argument in sort.arguments) {
            val wrapper = (argument as? CallNode)?.takeIf { it.arguments.size == 1 && syntax.functionsByName[it.name] in SORT_FUNCTIONS }
            val key = wrapper?.arguments?.single() ?: argument
            if (key is LambdaNode) visit(key.body, itIsElement = false, named = setOf(key.parameter), shorthand = false, bound = topNames)
            else visit(key, itIsElement = true, named = emptySet(), shorthand = true, bound = topNames)
        }
        return rowUses > 0 && groupUses == 0
    }

    /**
     * Counts the uses of the sort's element in [node]: [itIsElement] whether `it` is still it (no unnamed element
     * opened since), [named] the names it goes by, [shorthand] whether a bare name means a property of it.
     */
    private fun visit(node: Node, itIsElement: Boolean, named: Set<String>, shorthand: Boolean, bound: Set<String>) {
        fun isElement(target: Node) = (target is ItNode && itIsElement) || (target is NameNode && target.name in named)
        fun inner(argument: Node, opens: Boolean) {
            if (argument is LambdaNode) visit(argument.body, itIsElement, named - argument.parameter, shorthand = false, bound = bound)
            else visit(argument, itIsElement && !opens, named, shorthand = false, bound = bound)
        }
        when (node) {
            is ItNode -> if (itIsElement) rowUses++
            is NameNode -> when {
                node.name in named -> rowUses++
                shorthand && itIsElement && node.name !in bound -> rowUses++
            }
            is MemberNode -> if (isElement(node.target)) {
                if (node.name == syntax.groupKey) groupUses++ else rowUses++
            } else {
                visit(node.target, itIsElement, named, shorthand, bound)
            }
            is MethodNode -> {
                val method = syntax.methodsByName[node.name]
                if (isElement(node.target)) {
                    if (method in AGGREGATE_METHODS) groupUses++ else rowUses++
                    node.arguments.forEach { inner(it, opens = true) }
                } else {
                    visit(node.target, itIsElement, named, shorthand, bound)
                    node.arguments.forEach { inner(it, opens = method in ELEMENT_METHODS) }
                }
            }
            is CallNode -> node.arguments.forEach { visit(it, itIsElement, named, shorthand, bound) }
            is LambdaNode -> visit(node.body, itIsElement, named - node.parameter, shorthand = false, bound = bound)
            is UnaryNode -> visit(node.operand, itIsElement, named, shorthand, bound)
            is BinaryNode -> {
                visit(node.left, itIsElement, named, shorthand, bound)
                visit(node.right, itIsElement, named, shorthand, bound)
            }
            is IfNode -> {
                visit(node.condition, itIsElement, named, shorthand, bound)
                visit(node.whenTrue, itIsElement, named, shorthand, bound)
                visit(node.whenFalse, itIsElement, named, shorthand, bound)
            }
            is BlockNode -> {
                val inner = bound + node.bindings.map { it.name }
                node.bindings.forEach { visit(it.value, itIsElement, named, shorthand, inner) }
                visit(node.body, itIsElement, named, shorthand, inner)
            }
            is NumberLiteral, is TextLiteral, is BooleanLiteral, is NullLiteral, is ThisNode -> Unit
        }
    }
}
