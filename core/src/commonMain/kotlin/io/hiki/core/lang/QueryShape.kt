package io.hiki.core.lang

import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId

/**
 * One condition of a query: a top-level `&&` part of the `where`/`filter` calls of its chain (D7.2: "doesn't match
 * this view" names the parts that fail). [text] is the part as written.
 */
class Conjunct internal constructor(val range: SourceRange, val text: String, internal val node: Node)

/**
 * What the engine (D4) needs to know about a checked query or formula besides its value: where its items come from,
 * its conditions, its group key, and what it reads (for loading and for the dependency set of D4.3).
 */
class QueryShape internal constructor(
    /**
     * The `pages(…)` call of one or more types the chain starts with; null when the code starts elsewhere (a `val`, an
     * `if`, `pages()` of every page, `a + b`).
     */
    internal val source: CallNode?,
    /** The types of that source call (empty without one). */
    val sourceTypes: List<TypeId>,
    /**
     * The row conditions of the chain's `where`/`filter` calls (not the group filters after `.group(…)`), split at
     * top-level `&&`; empty without a source.
     */
    val conjuncts: List<Conjunct>,
    /** The type of the chain's `.group(…)` key, null when it doesn't group. */
    val groupKeyType: LangType?,
    /** Every type the code reads items of or names (`pages(T)`, `children(T)`, `it.T.f`). */
    val readTypes: Set<TypeId>,
    /** Every property the code reads. */
    val readProperties: Set<PropertyId>,
    /** Pages read by id (`page("<id>")`, embeds). */
    val pageIds: Set<PageId>,
    /** `children(…)`: reads the subpages of `this`. */
    val readsChildren: Boolean,
    /** `pages()`: reads every page (their titles, tags and placement). */
    val readsAllPages: Boolean,
    /** `.title()` / `.tags()` anywhere. */
    val readsTitles: Boolean,
    val readsTags: Boolean,
    val readsToday: Boolean,
    /**
     * Where the chain's `.group(…)` call is written, from the end of its receiver to its closing parenthesis (with the
     * line break and dot before it), and the group filters and group sort after it: cutting this range out leaves the
     * same query without the group (a group call left behind would have no group to work on). Null without a group in
     * a chain that starts with `pages(…)`.
     */
    val groupCut: SourceRange? = null,
    /** Whether the chain's groups are sorted (`.group(k).sort(…)`, decided 2026-11-25). */
    val groupSorted: Boolean = false,
    /** Whether the chain's groups are filtered (`.group(k).where(…)`, decided 2026-11-25): hidden groups aren't shown. */
    val groupFiltered: Boolean = false,
)

/** The [QueryShape] of a checked program (cheap: one walk over the tree). */
fun CheckedProgram.queryShape(): QueryShape {
    val body = program.body
    var node: Node = body
    val methods = ArrayList<MethodNode>()
    while (node is MethodNode) {
        methods += node
        node = node.target
    }
    val source = (node as? CallNode)?.takeIf { call ->
        syntax.functionsByName[call.name] == BuiltinFunction.Pages && (resolutions[call] as? Resolution.Types)?.typeIds?.isNotEmpty() == true
    }
    val sourceTypes = source?.let { (resolutions[it] as? Resolution.Types)?.typeIds }.orEmpty()
    val conjuncts = ArrayList<Conjunct>()
    var groupKeyType: LangType? = null
    var groupCut: SourceRange? = null
    if (source != null) {
        for (method in methods.asReversed()) {
            when (syntax.methodsByName[method.name]) {
                BuiltinMethod.Where, BuiltinMethod.Filter -> if (method in groupWheres) {
                    groupCut = groupCut?.let { SourceRange(it.start, method.range.end) }
                } else {
                    method.arguments.singleOrNull()?.let { argument ->
                        val condition = (argument as? LambdaNode)?.body ?: argument
                        splitAnd(condition, conjuncts)
                    }
                }
                BuiltinMethod.Group -> method.arguments.singleOrNull()?.let { argument ->
                    groupKeyType = typeOf((argument as? LambdaNode)?.body ?: argument)
                    groupCut = SourceRange(method.target.range.end, method.range.end)
                }
                BuiltinMethod.Sort -> if (method in groupSorts) groupCut = groupCut?.let { SourceRange(it.start, method.range.end) }
                else -> Unit
            }
        }
    } else {
        // A group key further up a text-only chain still decides how groups are ordered.
        methods.firstOrNull { syntax.methodsByName[it.name] == BuiltinMethod.Group }?.arguments?.singleOrNull()?.let { argument ->
            groupKeyType = typeOf((argument as? LambdaNode)?.body ?: argument)
        }
    }
    val readTypes = LinkedHashSet<TypeId>()
    val readProperties = LinkedHashSet<PropertyId>()
    val pageIds = LinkedHashSet<PageId>()
    var readsChildren = false
    var readsAllPages = false
    var readsTitles = false
    var readsTags = false
    for (reference in references) {
        when (val target = reference.target) {
            is RefTarget.Type -> readTypes += target.typeId
            is RefTarget.Property -> readProperties += target.propertyId
            is RefTarget.Choice -> readProperties += target.propertyId
        }
    }
    fun visit(visited: Node) {
        when (val resolution = resolutions[visited]) {
            is Resolution.Types -> readTypes += resolution.typeIds
            is Resolution.PageById -> pageIds += resolution.pageId
            is Resolution.Field -> readProperties += resolution.candidates
            is Resolution.PropertyPath -> readProperties += resolution.propertyIds
            else -> Unit
        }
        when (visited) {
            is CallNode -> when (syntax.functionsByName[visited.name]) {
                BuiltinFunction.Children -> readsChildren = true
                BuiltinFunction.Pages -> if ((resolutions[visited] as? Resolution.Types)?.typeIds?.isEmpty() == true) readsAllPages = true
                else -> Unit
            }
            is MethodNode -> when (syntax.methodsByName[visited.name]) {
                BuiltinMethod.Title -> readsTitles = true
                BuiltinMethod.Tags -> readsTags = true
                else -> Unit
            }
            else -> Unit
        }
    }
    program.bindings.forEach { binding -> binding.value.walk(::visit) }
    body.walk(::visit)
    (resultType as? LangType.Items)?.types?.let(readTypes::addAll)
    return QueryShape(
        source, sourceTypes, conjuncts, groupKeyType, readTypes, readProperties, pageIds,
        readsChildren, readsAllPages, readsTitles, readsTags, readsToday, groupCut,
        groupSorted = groupCalls.any { it in groupSorts }, groupFiltered = groupCalls.any { it in groupWheres },
    )
}

private fun CheckedProgram.splitAnd(node: Node, into: MutableList<Conjunct>) {
    if (node is BinaryNode && node.operator == BinaryOperator.And) {
        splitAnd(node.left, into)
        splitAnd(node.right, into)
        return
    }
    into += Conjunct(node.range, source.substring(node.range.start, node.range.end), node)
}
