package io.hiki.core.lang

import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId
import io.hiki.core.model.isValidUuid

/** What the checker found a node to mean; the evaluator and the builder projection (D2) read it. */
internal sealed interface Resolution {
    data class BindingName(val name: String) : Resolution
    data class PredefinedName(val name: String) : Resolution

    /** `it` or a named lambda element: the element of scope [depth] (0 = outermost). */
    data class Element(val depth: Int) : Resolution

    /** A property read: of the element of scope [elementDepth] (bare-name shorthand), or of the member's target. */
    data class Field(val candidates: List<PropertyId>, val elementDepth: Int? = null) : Resolution

    /** `Book` in `it.Book.due` (or a bare `Book` inside a scope of Book): the element itself, qualified. */
    data class Qualifier(val typeId: TypeId, val elementDepth: Int? = null) : Resolution
    data class Types(val typeIds: List<TypeId>) : Resolution
    data class PageById(val pageId: PageId) : Resolution
    data class PropertyPath(val propertyIds: List<PropertyId>) : Resolution

    /** `it.key` in a group sort: the key of the group that is the element of scope [depth]. */
    data class GroupKey(val depth: Int) : Resolution
}

/** A program that type-checked: the tree, its result type, and what every name resolved to. */
class CheckedProgram internal constructor(
    val program: Program,
    val resultType: LangType,
    val context: LangContext,
    internal val syntax: Syntax,
    internal val types: Map<Node, LangType>,
    internal val resolutions: Map<Node, Resolution>,
    /** Every type, property and choice name in the code and its target, in source order (D12's reference index). */
    val references: List<CodeReference>,
    /**
     * In a query, `this.f` where the host page has no `f` (D2.3, G19): resolved by name among all types, it reads as
     * empty, so a condition comparing with it matches nothing; the names, for `ViewResult.unboundThis`.
     */
    val unboundThis: List<String> = emptyList(),
    /**
     * The group sort: the `.sort(…)` written after `.group(…)` (decided 2026-11-25: after the group everything is about
     * the groups). It orders the groups, not the rows; evaluating the chain passes the rows through it unchanged.
     */
    internal val groupSorts: Set<Node> = emptySet(),
    /**
     * The group filters: `.where(…)` / `.filter(…)` calls written after `.group(…)` (decided 2026-11-25, like SQL's
     * HAVING). They hide whole groups; evaluating the chain passes the rows through them unchanged.
     */
    internal val groupWheres: Set<Node> = emptySet(),
) {
    val source: String get() = program.source

    /** The calls after the chain's `.group(…)` (its group filters and group sort), in the order written. */
    internal val groupCalls: List<MethodNode> by lazy {
        val calls = ArrayList<MethodNode>()
        var node: Node = program.body
        while (node is MethodNode && (node in groupSorts || node in groupWheres)) {
            calls.add(0, node)
            node = node.target
        }
        calls
    }

    /** The type the checker gave [node] (Unknown for nodes it didn't type, e.g. sort wrappers). */
    fun typeOf(node: Node): LangType = types[node] ?: LangType.Unknown

    /** What can be hoisted out of per-page evaluations of this program (D5.3), built on first use. */
    internal val hoistPlan: HoistPlan by lazy { hoistPlanOf(this) }

    /** Whether the code reads `today()` (it must be re-evaluated at midnight, D4.3). */
    val readsToday: Boolean by lazy {
        var found = false
        program.body.walk { node -> if (node is CallNode && syntax.functionsByName[node.name] == BuiltinFunction.Today) found = true }
        program.bindings.forEach { binding -> binding.value.walk { node -> if (node is CallNode && syntax.functionsByName[node.name] == BuiltinFunction.Today) found = true } }
        found
    }
}

/**
 * An element scope: the element is an item of [types], or, after `.group(…)`, the [group] of such items; [filters]
 * whether that group call filters the groups (`.where`) rather than sorting them (for the messages).
 */
private class ElementScope(val types: Set<TypeId>, val name: String?, val group: LangType.Group? = null, val filters: Boolean = false) {
    val type: LangType get() = group ?: LangType.Item(types)
}

/** The static checker: the first type error (thrown as [LangError]), or the program's types and resolutions. */
internal class Checker(private val context: LangContext, private val syntax: Syntax) {
    private val schema = context.schema
    private val types = HashMap<Node, LangType>()
    private val resolutions = HashMap<Node, Resolution>()
    private val references = ArrayList<CodeReference>()

    /** The references found so far: all of them after a successful check, those before the error otherwise. */
    val referencesSoFar: List<CodeReference> get() = references.sortedBy { it.range.start }
    private val scopes = ArrayList<ElementScope>()
    private val unboundThis = LinkedHashSet<String>()
    private val groupSorts = LinkedHashSet<Node>()
    private val groupWheres = LinkedHashSet<Node>()

    private fun op(operator: Operator) = syntax.operator(operator)
    private fun kw(keyword: Keyword) = syntax.keyword(keyword)
    private fun fn(function: BuiltinFunction) = syntax.function(function)
    private fun method(method: BuiltinMethod) = syntax.method(method)
    private val dot get() = op(Operator.Dot)
    private fun LangType.text(): String = label(schema)
    private fun typeName(typeId: TypeId): String = syntax.name(schema.typeName(typeId))

    fun check(program: Program): CheckedProgram {
        val bindings = LinkedHashMap<String, LangType>()
        for (binding in program.bindings) bind(binding, bindings, bindings)
        val result = check(program.body, bindings)
        // Group filters and sorts work on the groups the query shows: only at the end of the query itself (not in a
        // `val`, nor inside another call).
        val atEnd = HashSet<Node>()
        var tail: Node = program.body
        while (tail is MethodNode && (tail in groupSorts || tail in groupWheres)) {
            atEnd += tail
            tail = tail.target
        }
        (groupWheres + groupSorts).firstOrNull { it !in atEnd }?.let { misplaced ->
            langError(
                "After $dot${method(BuiltinMethod.Group)}(…), $dot${(misplaced as MethodNode).name}(…) works on the groups a view shows, so it only works at the end of the query itself",
                misplaced.nameRange,
            )
        }
        checkPlace(result, program.body)
        return CheckedProgram(
            program, result, context, syntax, types, resolutions, references.sortedBy { it.range.start }, unboundThis.toList(), groupSorts.toSet(), groupWheres.toSet(),
        )
    }

    /**
     * The type of an expression with element scopes already open (completion's receivers, `it.review.`). The scopes at
     * the indices [groupScopes] are group sorts (their element is a group).
     */
    fun typeOfExpression(node: Node, bindings: Map<String, LangType>, elementScopes: List<Pair<Set<TypeId>, String?>>, groupScopes: Set<Int> = emptySet()): LangType {
        elementScopes.forEachIndexed { index, (scopeTypes, name) ->
            scopes += ElementScope(scopeTypes, name, if (index in groupScopes) LangType.Group(LangType.Unknown, scopeTypes) else null)
        }
        return check(node, bindings)
    }

    private fun bind(binding: Binding, visible: Map<String, LangType>, into: MutableMap<String, LangType>) {
        if (binding.name in visible || binding.name in context.predefined) langError("“${binding.name}” is already defined", binding.nameRange)
        into[binding.name] = check(binding.value, visible)
    }

    private fun checkPlace(result: LangType, body: Node) {
        val text = result.text()
        when (context.place) {
            FormulaPlace.Query -> if (result !is LangType.Items && result != LangType.Unknown) {
                langError("A query must give pages, e.g. ${fn(BuiltinFunction.Pages)}(Book)$dot${method(BuiltinMethod.Where)}(…); this gives $text", body.range)
            }
            FormulaPlace.Computed, FormulaPlace.InlineFormula -> when {
                result is LangType.Items ->
                    langError("A formula can’t give a list of pages here; add $dot${method(BuiltinMethod.Count)}() for how many", body.range, "$dot${method(BuiltinMethod.Count)}()")
                result is LangType.Item || result is LangType.PageOf || result is LangType.InstanceOf || result is LangType.GroupOf || result is LangType.TypeName ->
                    langError("A formula can’t give a page or a group here; this gives $text", body.range)
                result is LangType.ListOf && result.element.let { it is LangType.ListOf || it is LangType.InstanceOf || it is LangType.GroupOf } ->
                    langError("A formula can’t give ${text.replaceFirstChar { it.lowercase() }}", body.range)
            }
            FormulaPlace.FooterCustom -> if (result is LangType.TypeName || result is LangType.GroupOf) {
                langError("A footer can’t show $text", body.range)
            }
            FormulaPlace.Any -> Unit
        }
    }

    private fun check(node: Node, bindings: Map<String, LangType>): LangType {
        val type = checkNode(node, bindings)
        types[node] = type
        return type
    }

    private fun checkNode(node: Node, bindings: Map<String, LangType>): LangType = when (node) {
        is NumberLiteral -> LangType.Number
        is TextLiteral -> LangType.Text
        is BooleanLiteral -> LangType.Checkbox
        is NullLiteral -> LangType.Empty
        is ThisNode -> {
            val thisTypes = context.thisTypes ?: langError("There is no “${kw(Keyword.This)}” page here", node.range)
            LangType.PageOf(thisTypes)
        }
        is ItNode -> {
            val depth = scopes.indexOfLast { it.name == null }
            if (depth < 0) {
                langError("“${kw(Keyword.It)}” is the element inside $dot${method(BuiltinMethod.Where)}(…), $dot${method(BuiltinMethod.Avg)}(…) and the like", node.range)
            }
            resolutions[node] = Resolution.Element(depth)
            scopes[depth].type
        }
        is BlockNode -> {
            val inner = LinkedHashMap(bindings)
            for (binding in node.bindings) bind(binding, inner, inner)
            check(node.body, inner)
        }
        is NameNode -> checkName(node, bindings)
        is MemberNode -> checkMember(node, bindings)
        is MethodNode -> checkMethod(node, bindings)
        is CallNode -> checkCall(node, bindings)
        is LambdaNode -> langError("A named element (“${node.parameter} ${op(Operator.Arrow)} …”) only works as the argument of a method like $dot${method(BuiltinMethod.Filter)}(…)", node.range)
        is UnaryNode -> {
            val operand = check(node.operand, bindings)
            when (node.operator) {
                UnaryOperator.Negate -> {
                    if (!operand.isNumberLike() && operand != LangType.Empty) langError("Can’t negate ${operand.text()}", node.operand.range)
                    LangType.Number
                }
                UnaryOperator.Not -> {
                    if (!operand.isBooleanLike()) langError("“${kw(Keyword.Not)}” needs a yes/no value; this is ${operand.text()}", node.operand.range)
                    LangType.Checkbox
                }
            }
        }
        is IfNode -> {
            val condition = check(node.condition, bindings)
            if (!condition.isBooleanLike()) langError("“${kw(Keyword.If)}” needs a yes/no condition; this is ${condition.text()}", node.condition.range)
            val whenTrue = check(node.whenTrue, bindings)
            val whenFalse = check(node.whenFalse, bindings)
            if (!compatible(whenTrue, whenFalse)) {
                langError("Both branches must give the same kind of value (${whenTrue.text()} vs ${whenFalse.text()})", node.whenFalse.range)
            }
            if (whenTrue.isOpen) whenFalse else whenTrue
        }
        is BinaryNode -> checkBinary(node, bindings)
    }

    // ---- names and properties ----

    private fun checkName(node: NameNode, bindings: Map<String, LangType>): LangType {
        val name = node.name
        val isValue = name in bindings || name in context.predefined
        val innermost = scopes.lastOrNull()
        val named = scopes.indexOfLast { it.name == name }
        if (named >= 0) {
            resolutions[node] = Resolution.Element(named)
            return scopes[named].type
        }
        // After `.group(…)` the element is a group: a bare row property gets the group's hint, nothing is shorthand.
        if (innermost?.group != null) {
            if (!isValue && isPropertyOf(innermost.types, name)) groupFieldError(innermost.types, name, node.range, "${innermost.name ?: kw(Keyword.It)}$dot", innermost.filters, bare = true)
            return checkName(node, bindings, innermost = null)
        }
        return checkName(node, bindings, innermost)
    }

    private fun checkName(node: NameNode, bindings: Map<String, LangType>, innermost: ElementScope?): LangType {
        val name = node.name
        val isValue = name in bindings || name in context.predefined
        val shorthand = innermost != null && innermost.name == null
        if (isValue && shorthand && isPropertyOf(innermost!!.types, name)) {
            langError("“$name” is both a property of each ${scopeLabel(innermost.types)} and a ${kw(Keyword.Val)}: write ${kw(Keyword.It)}$dot$name or rename the ${kw(Keyword.Val)}", node.range)
        }
        bindings[name]?.let {
            resolutions[node] = Resolution.BindingName(name)
            return it
        }
        context.predefined[name]?.let {
            resolutions[node] = Resolution.PredefinedName(name)
            return it
        }
        val namedTypes = schema.typesNamed(name)
        if (shorthand) {
            val depth = scopes.lastIndex
            val scopeTypes = innermost!!.types
            val qualified = namedTypes.singleOrNull()?.id?.takeIf { it in scopeTypes }
            if (qualified != null) {
                resolutions[node] = Resolution.Qualifier(qualified, depth)
                references += CodeReference(node.range, RefTarget.Type(qualified))
                return LangType.TypeName(qualified)
            }
            val (candidates, type) = propertyIn(scopeTypes, name, node.range, "${kw(Keyword.It)}$dot")
            resolutions[node] = Resolution.Field(candidates, depth)
            return type
        }
        if (innermost != null) {
            val element = innermost.name!!
            if (isPropertyOf(innermost.types, name)) langError("Unknown name “$name”. Did you mean “$element$dot$name”?", node.range, "$element$dot$name")
        }
        if (namedTypes.isNotEmpty()) langError("“$name” is a type: use ${fn(BuiltinFunction.Pages)}($name)", node.range)
        val thisTypes = context.thisTypes
        if (thisTypes != null && isPropertyOf(thisTypes, name)) {
            langError("Unknown name “$name”. Did you mean “${kw(Keyword.This)}$dot$name”?", node.range, "${kw(Keyword.This)}$dot$name")
        }
        val suggestion = closest(name, bindings.keys + context.predefined.keys + scopes.mapNotNull { it.name })
        langError("Unknown name “$name”.${didYouMean(suggestion)}", node.range, suggestion)
    }

    /**
     * A row property read on a group (decided 2026-11-25): "A group has no “estimate”. Did you mean it.avg(it.estimate)?"
     * (a number: its average; a date: its earliest), else what a group has. [receiver] is how the group is written (`it.`).
     */
    private fun groupFieldError(rowTypes: Set<TypeId>, name: String, range: SourceRange, receiver: String, filters: Boolean, bare: Boolean = false): Nothing {
        val property = rowTypes.sortedBy { schema.typeName(it) }.firstNotNullOfOrNull { typeId -> schema.properties(typeId).firstOrNull { it.name == name } }
        val row = kw(Keyword.It) + dot + syntax.name(name)
        val total = when (property?.let(schema::typeOf)) {
            LangType.Number -> method(BuiltinMethod.Avg)
            LangType.Date, LangType.DateTime -> method(BuiltinMethod.Min)
            else -> null
        }
        if (total != null) {
            val suggestion = "$total($row)"
            langError("A group has no “$name”. Did you mean $receiver$suggestion?", range, if (bare) receiver + suggestion else suggestion)
        }
        langError(
            "A group has no “$name”: ${groupUse(filters)} by $receiver${syntax.groupKey}, $receiver${method(BuiltinMethod.Count)}() or a total like $receiver${method(BuiltinMethod.Avg)}(…)",
            range,
        )
    }

    /** "sort groups" / "filter groups": what the call after `.group(…)` does, for the messages. */
    private fun groupUse(filters: Boolean): String = if (filters) "filter groups" else "sort groups"

    /** Whether the group [target] reads (`it`, `g`) is the element of a group filter. */
    private fun filtersGroups(target: Node): Boolean = (resolutions[target] as? Resolution.Element)?.let { scopes.getOrNull(it.depth)?.filters } == true

    /** `.where(…)` and the like on a group (after `.group(…)`): only its key, count and totals work there. */
    private fun groupMethodError(node: MethodNode, receiver: String): Nothing = langError(
        "“$dot${node.name}(…)” doesn’t work on a group; ${groupUse(filtersGroups(node.target))} by $receiver${syntax.groupKey}, $receiver${method(BuiltinMethod.Count)}() or a total like $receiver${method(BuiltinMethod.Avg)}(…)",
        node.nameRange,
    )

    private fun scopeLabel(scopeTypes: Set<TypeId>): String = if (scopeTypes.isEmpty()) "page" else scopeTypes.names(schema).joinToString("/")

    private fun isPropertyOf(typeIds: Set<TypeId>, name: String): Boolean = typeIds.any { typeId -> schema.properties(typeId).any { it.name == name } }

    /**
     * Resolves [name] among the top-level properties of [typeIds]: one owner, or several owners whose properties are
     * shareable with one share key (one column, proposed 30); otherwise an error. [receiver] is how the user writes the
     * receiver (`it.`), for the messages.
     */
    private fun propertyIn(typeIds: Set<TypeId>, name: String, range: SourceRange, receiver: String): Pair<List<PropertyId>, LangType> {
        if (typeIds.isEmpty()) {
            pageMethodHint(name, range, receiver)
            langError("These pages have no type: only $dot${method(BuiltinMethod.Tags)}() and $dot${method(BuiltinMethod.Title)}(). Use ${fn(BuiltinFunction.Children)}(Type) for a type’s properties.", range)
        }
        val owners = typeIds.sortedBy { schema.typeName(it) }.mapNotNull { typeId -> schema.properties(typeId).firstOrNull { it.name == name } }
        if (owners.isEmpty()) {
            pageMethodHint(name, range, receiver)
            removedHint(typeIds, name, range)
            val names = typeIds.flatMap { typeId -> schema.properties(typeId).map { it.name } }.distinct()
            val suggestion = closest(name, names)
            langError("Unknown property “$name” on ${typeIds.names(schema).joinToString(", ")}.${didYouMean(suggestion)}", range, suggestion)
        }
        val shared = owners.size > 1 && owners.all { it.shareable } && owners.map { shareKeyOf(it) }.distinct().size == 1
        if (owners.size > 1 && !shared) {
            val ownerNames = owners.map { schema.typeName(it.typeId) }
            langError("“$name” is on ${ownerNames.joinToString(" and ")}: write $receiver${syntax.name(ownerNames.first())}$dot${syntax.name(name)}", range)
        }
        owners.forEach { checkNotEditing(it, range) }
        owners.forEach { references += CodeReference(range, RefTarget.Property(it.id), if (typeIds.size > 1) typeIds else emptySet()) }
        return owners.map { it.id } to schema.typeOf(owners.first())
    }

    private fun shareKeyOf(property: PropertyDefinition): String = property.slotSegment.wire

    /**
     * Every property read passes here: not the formula's own property, and for a computed one (D5.3) no cycle back to
     * the property being written, and no formula error of its own ("“grade” has a formula error").
     */
    private fun checkNotEditing(property: PropertyDefinition, range: SourceRange) {
        if (property.id == context.editing) langError("A formula can’t use its own property “${property.name}”", range)
        if (!property.isComputed) return
        val editing = context.editing
        if (editing != null) {
            val path = schema.computedPath(property.id, editing)
            if (path != null) langError(cycleMessage(listOf(editing) + path, schema), range)
        }
        schema.computedErrors[property.id]?.let { langError("“${property.name}” has a formula error", range) }
    }

    /** `it.title` written as a field: built-ins are methods. */
    private fun pageMethodHint(name: String, range: SourceRange, receiver: String) {
        val builtin = syntax.methodsByName[name]
        if (builtin == BuiltinMethod.Title || builtin == BuiltinMethod.Tags || builtin == BuiltinMethod.Id) {
            langError("“$name” is a method: write $receiver$name()", range, "$name()")
        }
    }

    private fun removedHint(typeIds: Set<TypeId>, name: String, range: SourceRange) {
        val removed = schema.registry.allProperties.firstOrNull { it.deleted && it.parentId == null && it.typeId in typeIds && it.name == name } ?: return
        langError("“$name” was removed from ${schema.typeName(removed.typeId)}", range)
    }

    private fun subpropertyOf(group: PropertyId, name: String, range: SourceRange): Pair<List<PropertyId>, LangType> {
        val children = schema.subproperties(group)
        val child = children.firstOrNull { it.name == name }
        if (child == null) {
            val parentName = schema.property(group)?.name ?: "?"
            val suggestion = closest(name, children.map { it.name })
            langError("Unknown property “$name” in $parentName.${didYouMean(suggestion)}", range, suggestion)
        }
        checkNotEditing(child, range)
        references += CodeReference(range, RefTarget.Property(child.id))
        return listOf(child.id) to schema.typeOf(child)
    }

    private fun checkMember(node: MemberNode, bindings: Map<String, LangType>): LangType {
        val target = check(node.target, bindings)
        val name = node.name
        fun field(result: Pair<List<PropertyId>, LangType>): LangType {
            resolutions[node] = Resolution.Field(result.first)
            return result.second
        }
        fun qualifierOr(typeIds: Set<TypeId>, receiver: String): LangType {
            val qualified = schema.typesNamed(name).singleOrNull()?.id?.takeIf { it in typeIds }
            if (qualified != null && typeIds.size > 1) {
                resolutions[node] = Resolution.Qualifier(qualified)
                references += CodeReference(node.nameRange, RefTarget.Type(qualified))
                return LangType.TypeName(qualified)
            }
            return field(propertyIn(typeIds, name, node.nameRange, receiver))
        }
        return when (target) {
            is LangType.TypeName -> field(propertyIn(setOf(target.typeId), name, node.nameRange, "${kw(Keyword.It)}$dot"))
            is LangType.Item -> qualifierOr(target.types, receiverText(node.target))
            is LangType.PageOf -> if (node.target is ThisNode && context.place == FormulaPlace.Query && !isPropertyOf(target.types, name) &&
                schema.typesNamed(name).none { it.id in target.types }
            ) {
                unboundThisField(node) ?: qualifierOr(target.types, receiverText(node.target))
            } else {
                qualifierOr(target.types, receiverText(node.target))
            }
            is LangType.InstanceOf -> field(propertyIn(setOf(target.typeId), name, node.nameRange, receiverText(node.target)))
            is LangType.GroupOf -> field(subpropertyOf(target.propertyId, name, node.nameRange))
            is LangType.Group -> {
                val element = checked(node.target) as? Resolution.Element
                if (name != syntax.groupKey || element == null) {
                    if (name == syntax.groupKey) langError("Write ${kw(Keyword.It)}$dot${syntax.groupKey} for the group’s value", node.range)
                    groupFieldError(target.types, name, node.nameRange, receiverText(node.target), filtersGroups(node.target))
                }
                resolutions[node] = Resolution.GroupKey(element.depth)
                target.key
            }
            is LangType.Items -> {
                val (candidates, type) = propertyIn(target.types, name, node.nameRange, "${kw(Keyword.It)}$dot")
                resolutions[node] = Resolution.Field(candidates)
                LangType.ListOf(if (type is LangType.ListOf) type.element else type)
            }
            is LangType.ListOf -> when (val element = target.element) {
                is LangType.InstanceOf -> {
                    val (candidates, type) = propertyIn(setOf(element.typeId), name, node.nameRange, "${kw(Keyword.It)}$dot")
                    resolutions[node] = Resolution.Field(candidates)
                    LangType.ListOf(if (type is LangType.ListOf) type.element else type)
                }
                LangType.Unknown -> LangType.Unknown
                else -> langError("${target.text()} has no properties", node.nameRange)
            }
            LangType.Unknown -> LangType.Unknown
            else -> {
                pageMethodHint(name, node.nameRange, receiverText(node.target))
                langError("${target.text()} has no properties", node.nameRange)
            }
        }
    }

    private fun checked(node: Node): Resolution? = resolutions[node]

    /** `this.f` on a host without `f`, in a query: `f` resolved among all live types, if it means one kind of value. */
    private fun unboundThisField(node: MemberNode): LangType? {
        val candidates = schema.liveTypes.flatMap { type -> schema.properties(type.id).filter { it.name == node.name } }
        if (candidates.isEmpty()) return null
        val kinds = candidates.map { schema.typeOf(it) }
        if (kinds.any { !compatible(it, kinds.first()) }) return null
        candidates.forEach { references += CodeReference(node.nameRange, RefTarget.Property(it.id)) }
        resolutions[node] = Resolution.Field(candidates.map { it.id })
        unboundThis += node.name
        return kinds.first()
    }

    private fun receiverText(target: Node): String = when (target) {
        is ItNode -> "${kw(Keyword.It)}$dot"
        is ThisNode -> "${kw(Keyword.This)}$dot"
        is NameNode -> "${syntax.name(target.name)}$dot"
        else -> "${kw(Keyword.It)}$dot"
    }

    // ---- methods ----

    private fun checkMethod(node: MethodNode, bindings: Map<String, LangType>): LangType {
        val target = check(node.target, bindings)
        val builtin = syntax.methodsByName[node.name]
        if (builtin == null) {
            val suggestion = closest(node.name, syntax.methods.values.map { it.name })
            langError("Unknown function “$dot${node.name}(…)”.${didYouMean(suggestion)}", node.nameRange, suggestion)
        }
        if (builtin != BuiltinMethod.Sort) noSortWrapper(node.arguments)
        if (target is LangType.Group) return checkGroupMethod(node, builtin, target, bindings)
        if (builtin in PAGE_METHODS) return checkPageMethod(node, builtin, target)
        if (target == LangType.Unknown) {
            node.arguments.forEach { if (it !is LambdaNode) check(it, bindings) }
            return when (builtin) {
                BuiltinMethod.Where, BuiltinMethod.Filter, BuiltinMethod.Sort, BuiltinMethod.Group -> LangType.Unknown
                else -> LangType.Number
            }
        }
        if (target is LangType.Items) return checkItemsMethod(node, builtin, target, bindings)
        if (target is LangType.ListOf && builtin in AGGREGATE_METHODS && node.arguments.isEmpty()) {
            if (builtin == BuiltinMethod.Count) return LangType.Number
            val element = target.element
            if (builtin == BuiltinMethod.Min || builtin == BuiltinMethod.Max) {
                if (!element.isOrdered()) langError("“$dot${node.name}()” needs numbers or dates; this is ${target.text()}", node.nameRange)
                return if (element == LangType.Unknown) LangType.Number else element
            }
            if (!element.isNumberLike()) langError("“$dot${node.name}()” needs numbers; this is ${target.text()}", node.nameRange)
            return LangType.Number
        }
        val example = "${fn(BuiltinFunction.Pages)}(Assessment)$dot${node.name}(…)"
        langError("“$dot${node.name}(…)” works on a list of pages, e.g. $example", node.nameRange)
    }

    /** A method on a group (in a group sort): its count, or a total over its rows (`it` is then the row). */
    private fun checkGroupMethod(node: MethodNode, builtin: BuiltinMethod, target: LangType.Group, bindings: Map<String, LangType>): LangType {
        if (builtin !in AGGREGATE_METHODS) groupMethodError(node, receiverText(node.target))
        return checkItemsMethod(node, builtin, LangType.Items(target.types), bindings)
    }

    private fun checkPageMethod(node: MethodNode, builtin: BuiltinMethod, target: LangType): LangType {
        val pageLike = target is LangType.Item || target is LangType.PageOf || target is LangType.InstanceOf || target == LangType.Unknown
        if (!pageLike) langError("“$dot${node.name}()” works on a page; this is ${target.text()}", node.nameRange)
        if (builtin != BuiltinMethod.GetProperty) {
            if (node.arguments.isNotEmpty()) langError("“$dot${node.name}()” takes nothing", node.arguments.first().range.let { SourceRange(it.start, node.arguments.last().range.end) })
            return if (builtin == BuiltinMethod.Tags) LangType.ListOf(LangType.Text) else LangType.Text
        }
        if (node.arguments.isEmpty()) langError("“$dot${node.name}(…)” needs a property id", node.nameRange)
        val ids = node.arguments.map { argument ->
            if (argument !is TextLiteral) langError("“$dot${node.name}(…)” needs property ids in quotes", argument.range)
            argument
        }
        var current: LangType? = null
        val path = ArrayList<PropertyId>()
        for ((index, literal) in ids.withIndex()) {
            val property = schema.property(PropertyId(literal.value))
                ?: langError("No property has the id “${literal.value}”", literal.range)
            if (property.deleted || !schema.registry.isApplying(property.id)) langError("“${property.name}” was removed", literal.range)
            if (index > 0) {
                val parent = current
                val fits = when (parent) {
                    is LangType.GroupOf -> property.parentId == parent.propertyId
                    is LangType.InstanceOf -> property.parentId == null && property.typeId == parent.typeId
                    is LangType.ListOf -> (parent.element as? LangType.InstanceOf)?.let { property.parentId == null && property.typeId == it.typeId } == true
                    else -> false
                }
                if (!fits) langError("“${property.name}” isn’t inside the property before it", literal.range)
            } else if (property.parentId != null) {
                langError("“${property.name}” is a subproperty: start with its group’s id", literal.range)
            }
            checkNotEditing(property, literal.range)
            path += property.id
            current = schema.typeOf(property)
        }
        resolutions[node] = Resolution.PropertyPath(path)
        return current!!
    }

    private fun checkItemsMethod(node: MethodNode, builtin: BuiltinMethod, target: LangType.Items, bindings: Map<String, LangType>): LangType {
        // After `.group(…)` everything is about the groups (decided 2026-11-25).
        groupCallBefore(node)?.let { groupCall -> return checkAfterGroup(node, builtin, target, groupCall, bindings) }
        if (builtin == BuiltinMethod.Count) {
            if (node.arguments.isNotEmpty()) {
                langError("“$dot${node.name}()” takes nothing", SourceRange(node.arguments.first().range.start, node.arguments.last().range.end))
            }
            return LangType.Number
        }
        if (builtin == BuiltinMethod.Sort) {
            if (node.arguments.isEmpty()) {
                langError("“$dot${node.name}(…)” needs a property, e.g. $dot${node.name}(${fn(BuiltinFunction.Desc)}(${kw(Keyword.It)}${dot}grade))", node.nameRange)
            }
            for (argument in node.arguments) {
                val key = sortWrapper(argument)?.arguments?.single() ?: argument
                val type = element(target, key, bindings)
                if (type is LangType.Items || type is LangType.ListOf) langError("Sort by a single value; this is ${type.text()}", key.range)
            }
            return target
        }
        if (node.arguments.size != 1) {
            val message = if (builtin == BuiltinMethod.Where || builtin == BuiltinMethod.Filter) {
                "“$dot${node.name}(…)” needs a condition, e.g. ${kw(Keyword.It)}${dot}kind ${op(Operator.Eq)} \"oral\""
            } else {
                "“$dot${node.name}(…)” needs a property, e.g. $dot${node.name}(${kw(Keyword.It)}${dot}grade)"
            }
            langError(message, SourceRange(node.nameRange.start, node.range.end))
        }
        val argument = node.arguments.single()
        if (builtin == BuiltinMethod.Group) {
            checkGroupKey(target, argument, bindings)
            return target
        }
        val type = element(target, argument, bindings)
        return when (builtin) {
            BuiltinMethod.Where, BuiltinMethod.Filter -> {
                if (!type.isBooleanLike()) {
                    langError("“$dot${node.name}(…)” needs a yes/no condition, not ${type.text()}, e.g. ${kw(Keyword.It)}${dot}kind ${op(Operator.Eq)} \"oral\"", lambdaBody(argument).range)
                }
                target
            }
            BuiltinMethod.Min, BuiltinMethod.Max -> {
                if (!type.isOrdered() && type != LangType.Empty) langError("“$dot${node.name}(…)” needs numbers or dates; this is ${type.text()}", lambdaBody(argument).range)
                if (type == LangType.Date || type == LangType.DateTime) type else LangType.Number
            }
            else -> {
                if (!type.isNumberLike() && type != LangType.Empty) langError("“$dot${node.name}(…)” needs numbers; this is ${type.text()}", lambdaBody(argument).range)
                LangType.Number
            }
        }
    }

    private fun lambdaBody(argument: Node): Node = (argument as? LambdaNode)?.body ?: argument

    /**
     * The `.group(…)` call [call] comes after, through group filters and the group sort written since (`.group(k)`,
     * `.group(k).where(…)`, `.group(k).sort(…).where(…)`), if any: [call] is then about the groups.
     */
    private fun groupCallBefore(call: MethodNode): MethodNode? {
        var node = call.target
        while (node is MethodNode && (node in groupSorts || node in groupWheres)) node = node.target
        return (node as? MethodNode)?.takeIf { syntax.methodsByName[it.name] == BuiltinMethod.Group && it.arguments.size == 1 }
    }

    /**
     * A call after `.group(…)` (decided 2026-11-25): `.where(…)` / `.filter(…)` keeps the groups whose condition holds
     * (like SQL's HAVING), `.sort(…)` orders the groups (once), `it` being each group; nothing else works there.
     */
    private fun checkAfterGroup(node: MethodNode, builtin: BuiltinMethod, target: LangType.Items, groupCall: MethodNode, bindings: Map<String, LangType>): LangType {
        val group = LangType.Group(groupKeyElement(groupCall), target.types)
        val groupName = "$dot${method(BuiltinMethod.Group)}(…)"
        when (builtin) {
            BuiltinMethod.Sort -> {
                if (node.arguments.isEmpty()) {
                    langError("“$dot${node.name}(…)” needs a value, e.g. $dot${node.name}(${fn(BuiltinFunction.Desc)}(${kw(Keyword.It)}$dot${method(BuiltinMethod.Count)}()))", node.nameRange)
                }
                var earlier: Node = node.target
                while (earlier is MethodNode && earlier !== groupCall) {
                    if (earlier in groupSorts) langError("Sort the groups once: put all keys into one $dot${node.name}(…), e.g. $dot${node.name}(${kw(Keyword.It)}$dot${syntax.groupKey}, ${kw(Keyword.It)}$dot${method(BuiltinMethod.Count)}())", node.nameRange)
                    earlier = earlier.target
                }
                groupSorts += node
                for (argument in node.arguments) {
                    val key = sortWrapper(argument)?.arguments?.single() ?: argument
                    val type = element(target, key, bindings, group)
                    if (type is LangType.Items || type is LangType.ListOf || type is LangType.Group) {
                        val hint = if (type is LangType.Group) ": use ${kw(Keyword.It)}$dot${syntax.groupKey}" else ""
                        langError("Sort by a single value; this is ${type.text()}$hint", key.range)
                    }
                }
            }
            BuiltinMethod.Where, BuiltinMethod.Filter -> {
                if (node.arguments.size != 1) {
                    langError("“$dot${node.name}(…)” needs a condition on each group, e.g. ${kw(Keyword.It)}$dot${method(BuiltinMethod.Count)}() ${op(Operator.Gt)} 2", SourceRange(node.nameRange.start, node.range.end))
                }
                groupWheres += node
                val argument = node.arguments.single()
                val type = element(target, argument, bindings, group, filters = true)
                if (!type.isBooleanLike()) {
                    langError(
                        "“$dot${node.name}(…)” after $groupName needs a yes/no condition on each group, not ${type.text()}, e.g. ${kw(Keyword.It)}$dot${method(BuiltinMethod.Count)}() ${op(Operator.Gt)} 2",
                        lambdaBody(argument).range,
                    )
                }
            }
            else -> {
                val total = builtin in AGGREGATE_METHODS
                val hint = if (total) "; for a total over the rows write it before $groupName" else ""
                langError("After $groupName only $dot${method(BuiltinMethod.Where)}(…) and $dot${method(BuiltinMethod.Sort)}(…) work, on the groups$hint", node.nameRange)
            }
        }
        return target
    }

    /** The type of one group's key under [groupCall]: a list key's element, a page for page groups, else the key's type. */
    private fun groupKeyElement(groupCall: MethodNode): LangType = when (val key = types[lambdaBody(groupCall.arguments.single())] ?: LangType.Unknown) {
        is LangType.ListOf -> key.element
        is LangType.Items -> LangType.Item(key.types)
        else -> key
    }

    /**
     * Checks [argument] with the element of [target] in scope (as `it`, or named by a lambda); in a group sort, with
     * [group] (one group of those items) as the element.
     */
    private fun element(target: LangType.Items, argument: Node, bindings: Map<String, LangType>, group: LangType.Group? = null, filters: Boolean = false): LangType {
        val lambda = argument as? LambdaNode
        if (lambda != null) {
            if (lambda.parameter in bindings || lambda.parameter in context.predefined || scopes.any { it.name == lambda.parameter }) {
                langError("“${lambda.parameter}” is already defined", lambda.parameterRange)
            }
            if (schema.typesNamed(lambda.parameter).isNotEmpty()) langError("“${lambda.parameter}” is a type; name the element differently", lambda.parameterRange)
        }
        scopes += ElementScope(target.types, lambda?.parameter, group, filters)
        try {
            val type = check(lambda?.body ?: argument, bindings)
            if (lambda != null) types[lambda] = type
            return type
        } finally {
            scopes.removeAt(scopes.lastIndex)
        }
    }

    /**
     * A group key: a value, a list (an item in each of its groups), pages (each matching page a group; G3), or one of
     * those `?: "label"` (the group of items without a key).
     */
    private fun checkGroupKey(target: LangType.Items, argument: Node, bindings: Map<String, LangType>) {
        val keyNode = lambdaBody(argument)
        if (keyNode is BinaryNode && keyNode.operator == BinaryOperator.Elvis && argument !is LambdaNode) {
            val key = element(target, keyNode.left, bindings)
            val fallback = element(target, keyNode.right, bindings)
            if (!fallback.isTextLike() && !compatible(key.groupElement(), fallback)) {
                langError("The label after “${op(Operator.Elvis)}” must be text; this is ${fallback.text()}", keyNode.right.range)
            }
            types[keyNode] = key
            return
        }
        val key = element(target, argument, bindings)
        if (key is LangType.TypeName || key is LangType.GroupOf) langError("Group by a value; this is ${key.text()}", keyNode.range)
    }

    private fun LangType.groupElement(): LangType = when (this) {
        is LangType.ListOf -> element
        else -> this
    }

    private fun sortWrapper(node: Node): CallNode? =
        (node as? CallNode)?.takeIf { syntax.functionsByName[it.name] in SORT_FUNCTIONS && it.arguments.size == 1 }

    private fun noSortWrapper(arguments: List<Node>) {
        for (argument in arguments) {
            val wrapper = sortWrapper(argument) ?: continue
            langError("${wrapper.name}(…) only works in $dot${method(BuiltinMethod.Sort)}(…)", wrapper.range)
        }
    }

    // ---- functions ----

    private fun checkCall(node: CallNode, bindings: Map<String, LangType>): LangType {
        val builtin = syntax.functionsByName[node.name]
        if (builtin == null) {
            val suggestion = closest(node.name, syntax.functions.values.map { it.name })
            if (schema.typesNamed(node.name).isNotEmpty()) langError("“${node.name}” is a type: use ${fn(BuiltinFunction.Pages)}(${node.name})", node.nameRange)
            langError("Unknown function “${node.name}(…)”.${didYouMean(suggestion)}", node.nameRange, suggestion)
        }
        noSortWrapper(node.arguments)
        val example = fn(BuiltinFunction.Pages)
        return when (builtin) {
            BuiltinFunction.Asc, BuiltinFunction.Desc -> langError("${node.name}(…) only works in $dot${method(BuiltinMethod.Sort)}(…)", node.range)
            BuiltinFunction.Pages, BuiltinFunction.Children -> {
                if (builtin == BuiltinFunction.Children) {
                    if (context.thisTypes == null) langError("There is no “${kw(Keyword.This)}” page here", node.range)
                    if (node.arguments.size > 1) langError("${node.name}(…) takes one type", node.range)
                }
                // `children()`: every subpage; `pages()`: every page. Both without a type (only titles and tags).
                if (node.arguments.isEmpty()) {
                    resolutions[node] = Resolution.Types(emptyList())
                    return LangType.Items(emptySet())
                }
                if (node.arguments.any { it !is NameNode }) {
                    langError("${node.name}(…) needs a type, e.g. ${node.name}(Assessment)", node.range)
                }
                val typeIds = node.arguments.map { argument -> resolveType(argument as NameNode) }
                resolutions[node] = Resolution.Types(typeIds)
                LangType.Items(typeIds.toSet())
            }
            BuiltinFunction.Page -> {
                val argument = node.arguments.singleOrNull() as? TextLiteral
                if (argument == null || !isValidUuid(argument.value)) langError("${node.name}(…) needs a page id in quotes", node.range)
                resolutions[node] = Resolution.PageById(PageId(argument.value))
                LangType.PageOf(emptySet())
            }
            BuiltinFunction.Avg, BuiltinFunction.Sum, BuiltinFunction.Min, BuiltinFunction.Max, BuiltinFunction.Count -> {
                if (node.arguments.size != 1) langError("${node.name}(…) needs one list, e.g. ${node.name}($example(Subject)${dot}grade)", node.range)
                val argument = check(node.arguments.single(), bindings)
                if (argument is LangType.Items && builtin == BuiltinFunction.Count) return LangType.Number
                if (argument == LangType.Unknown) return LangType.Number
                if (argument !is LangType.ListOf) langError("${node.name}(…) needs a list; this is ${argument.text()}", node.arguments.single().range)
                when (builtin) {
                    BuiltinFunction.Count -> LangType.Number
                    BuiltinFunction.Min, BuiltinFunction.Max -> {
                        if (!argument.element.isOrdered()) langError("${node.name}(…) needs numbers or dates; this is ${argument.text()}", node.arguments.single().range)
                        if (argument.element == LangType.Unknown) LangType.Number else argument.element
                    }
                    else -> {
                        if (!argument.element.isNumberLike()) langError("${node.name}(…) needs numbers; this is ${argument.text()}", node.arguments.single().range)
                        LangType.Number
                    }
                }
            }
            BuiltinFunction.Round -> {
                for (argument in node.arguments) {
                    val type = check(argument, bindings)
                    if (!type.isNumberLike() && type != LangType.Empty) langError("${node.name}(…) needs a number; this is ${type.text()}", argument.range)
                }
                if (node.arguments.isEmpty() || node.arguments.size > 2) langError("${node.name}(x, digits) needs a number", node.range)
                LangType.Number
            }
            BuiltinFunction.Today -> {
                if (node.arguments.isNotEmpty()) langError("${node.name}() takes nothing", node.range)
                LangType.Date
            }
            BuiltinFunction.Date -> {
                val argument = node.arguments.singleOrNull() as? TextLiteral
                if (argument == null || !isIsoDate(argument.value)) langError("${node.name}(…) needs a date like \"2026-12-31\"", node.range)
                LangType.Date
            }
        }
    }

    private fun resolveType(name: NameNode): TypeId {
        val candidates = schema.typesNamed(name.name)
        if (candidates.size > 1) langError("Two types are called ${name.name}: rename one of them", name.range)
        val type = candidates.singleOrNull()
        if (type == null) {
            val suggestion = closest(name.name, schema.liveTypes.map { it.name })
            langError("Unknown type “${name.name}”.${didYouMean(suggestion)}", name.range, suggestion)
        }
        references += CodeReference(name.range, RefTarget.Type(type.id))
        return type.id
    }

    // ---- operators ----

    private fun checkBinary(node: BinaryNode, bindings: Map<String, LangType>): LangType {
        val left = check(node.left, bindings)
        val right = check(node.right, bindings)
        return when (node.operator) {
            BinaryOperator.Plus, BinaryOperator.Minus, BinaryOperator.Times, BinaryOperator.Divide -> {
                val written = op(arithmetic.getValue(node.operator))
                // Pages plus pages: both lists, each item once (`children() + pages(Note)`); its items have the types of either.
                if (node.operator == BinaryOperator.Plus && (left is LangType.Items || right is LangType.Items)) {
                    if (left is LangType.Items && right is LangType.Items) return LangType.Items(left.types + right.types)
                    val other = if (left is LangType.Items) node.right to right else node.left to left
                    if (other.second == LangType.Unknown) return LangType.Items((left as? LangType.Items ?: right as LangType.Items).types)
                    langError("“$written” joins pages with pages; this is ${other.second.text()}", other.first.range)
                }
                if (node.operator == BinaryOperator.Plus && left.isTextLike() && right.isTextLike() && (left != LangType.Unknown || right != LangType.Unknown)) {
                    return LangType.Text
                }
                // Text joined with any single value or list of values (D9 `/link-property`: `"Physics grade: " + page(…)
                // .getProperty(…)`): the value's display form, empty as nothing (proposed 80).
                if (node.operator == BinaryOperator.Plus && (left == LangType.Text || right == LangType.Text) && left.isPrintable() && right.isPrintable()) {
                    return LangType.Text
                }
                if (!left.isNumberLike() && left != LangType.Empty) langError("Can’t use “$written” with ${left.text()}", node.left.range)
                if (!right.isNumberLike() && right != LangType.Empty) langError("Can’t use “$written” with ${right.text()}", node.right.range)
                LangType.Number
            }
            BinaryOperator.And, BinaryOperator.Or -> {
                val word = kw(if (node.operator == BinaryOperator.And) Keyword.And else Keyword.Or)
                if (!left.isBooleanLike()) {
                    langError("“$word” needs yes/no values; this is ${left.text()}. For a fallback when a value is empty, use “${op(Operator.Elvis)}”", node.left.range)
                }
                if (!right.isBooleanLike()) langError("“$word” needs yes/no values; this is ${right.text()}", node.right.range)
                LangType.Checkbox
            }
            BinaryOperator.Elvis -> {
                if (!compatible(left, right)) {
                    langError("The default after “${op(Operator.Elvis)}” must be the same kind of value (${left.text()} vs ${right.text()})", node.right.range)
                }
                if (left.isOpen) right else left
            }
            BinaryOperator.In, BinaryOperator.NotIn -> {
                val word = kw(if (node.operator == BinaryOperator.In) Keyword.In else Keyword.NotIn)
                when {
                    right is LangType.ListOf -> {
                        if (!compatible(right.element, left)) langError("${right.text()} can’t contain ${left.text()}", node.left.range)
                        checkChoiceLiteral(right.element, node.left)
                    }
                    right is LangType.Items -> {
                        if (left !is LangType.Item && left !is LangType.PageOf && !left.isOpen) langError("${right.text()} can’t contain ${left.text()}", node.left.range)
                    }
                    right.isTextLike() && (left.isTextLike() || left == LangType.Empty) -> Unit
                    right == LangType.Empty -> Unit
                    else -> langError("“$word” needs a list or text on the right, e.g. \"school\" $word ${kw(Keyword.It)}$dot${method(BuiltinMethod.Tags)}()", node.right.range)
                }
                LangType.Checkbox
            }
            BinaryOperator.Eq, BinaryOperator.Ne -> {
                if (!compatible(left, right)) langError("Can’t compare ${left.text()} with ${right.text()}", node.range)
                checkChoiceLiteral(left, node.right)
                checkChoiceLiteral(right, node.left)
                LangType.Checkbox
            }
            BinaryOperator.Lt, BinaryOperator.Le, BinaryOperator.Gt, BinaryOperator.Ge -> {
                if (!left.isOrdered() || !right.isOrdered() || !compatible(left, right)) {
                    langError("“${op(comparison.getValue(node.operator))}” compares numbers or dates", node.range)
                }
                LangType.Checkbox
            }
        }
    }

    /** A text literal compared with a select must be one of its choices; records the choice for renames (D12). */
    private fun checkChoiceLiteral(selectType: LangType, literal: Node) {
        if (selectType !is LangType.Select || literal !is TextLiteral) return
        val choice = selectType.choices.firstOrNull { it.label == literal.value }
        if (choice == null) {
            val propertyName = schema.property(selectType.propertyId)?.name ?: "?"
            val suggestion = closest(literal.value, selectType.choices.map { it.label })
            langError(
                "“${literal.value}” isn’t a choice of $propertyName (${selectType.choices.joinToString(", ") { it.label }})",
                literal.range,
                suggestion?.let { syntax.textLiteral(it) },
            )
        }
        references += CodeReference(literal.range, RefTarget.Choice(selectType.propertyId, choice.id))
    }

    private companion object {
        val arithmetic = mapOf(
            BinaryOperator.Plus to Operator.Plus, BinaryOperator.Minus to Operator.Minus,
            BinaryOperator.Times to Operator.Times, BinaryOperator.Divide to Operator.Divide,
        )
        val comparison = mapOf(
            BinaryOperator.Lt to Operator.Lt, BinaryOperator.Le to Operator.Le,
            BinaryOperator.Gt to Operator.Gt, BinaryOperator.Ge to Operator.Ge,
        )
    }
}

private fun didYouMean(suggestion: String?): String = if (suggestion == null) "" else " Did you mean “$suggestion”?"

/**
 * The message of a cycle of computed properties [cycle] (first = last): two use each other, "“grade” and “average”
 * use each other" (ui-types.md, proposed); longer, "Formula cycle: grade → total → average → grade" (D5.3).
 */
fun cycleMessage(cycle: List<io.hiki.core.model.PropertyId>, schema: LangSchema): String {
    val names = cycle.map { schema.property(it)?.name ?: "?" }
    return if (cycle.size == 3) "“${names[0]}” and “${names[1]}” use each other" else "Formula cycle: " + names.joinToString(" → ")
}

/** The closest candidate within two edits, case-insensitive (Levenshtein, as the mockup); null if none is that close. */
internal fun closest(word: String, candidates: Collection<String>): String? {
    var best: String? = null
    var bestDistance = Int.MAX_VALUE
    for (candidate in candidates.distinct()) {
        if (candidate == word) continue
        val distance = editDistance(word.lowercase(), candidate.lowercase(), bestDistance)
        if (distance < bestDistance) {
            best = candidate
            bestDistance = distance
        }
    }
    return if (bestDistance <= 2) best else null
}

private fun editDistance(first: String, second: String, cutoff: Int): Int {
    if (first.length > 100 || second.length > 100) return Int.MAX_VALUE
    var previous = IntArray(second.length + 1) { it }
    var current = IntArray(second.length + 1)
    for (i in 1..first.length) {
        current[0] = i
        var rowMinimum = current[0]
        for (column in 1..second.length) {
            val cost = if (first[i - 1] == second[column - 1]) 0 else 1
            current[column] = minOf(previous[column] + 1, current[column - 1] + 1, previous[column - 1] + cost)
            rowMinimum = minOf(rowMinimum, current[column])
        }
        if (rowMinimum > cutoff) return Int.MAX_VALUE
        val swap = previous
        previous = current
        current = swap
    }
    return previous[second.length]
}

/** `YYYY-MM-DD` with a real month and day. */
internal fun isIsoDate(text: String): Boolean {
    if (text.length != 10 || text[4] != '-' || text[7] != '-') return false
    val digits = text.filterIndexed { index, _ -> index != 4 && index != 7 }
    if (!digits.all { it in '0'..'9' }) return false
    val year = text.substring(0, 4).toInt()
    val month = text.substring(5, 7).toInt()
    val day = text.substring(8, 10).toInt()
    if (month !in 1..12 || day < 1) return false
    val leap = (year % 4 == 0 && year % 100 != 0) || year % 400 == 0
    val days = intArrayOf(31, if (leap) 29 else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)[month - 1]
    return day <= days
}
