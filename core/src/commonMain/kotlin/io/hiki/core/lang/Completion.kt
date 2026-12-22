package io.hiki.core.lang

import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType

/** The suggestions at a caret: accepting an item replaces [range] with its insert (ui-code-field.md "complete"). */
data class Completion(val range: SourceRange, val prefix: String, val items: List<CompletionItem>)

/**
 * One suggestion. [match] is the text compared with the typed prefix when it differs from [label] (label `where(…)`,
 * match `where`). [icon] is a Material Symbols name.
 */
data class CompletionItem(
    val section: String,
    val label: String,
    val insert: String,
    val detail: String,
    val icon: String,
    val match: String = label,
)

private const val MAX_ITEMS = 40

/** An enclosing call around the caret: a function (`pages(`) or a method (`.where(`) with its receiver's text. */
private class EnclosingCall(
    val name: String,
    val isMethod: Boolean,
    val receiverStart: Int,
    val receiverEnd: Int,
    val open: Int,
    /** A named element in the argument that holds the caret (`s ->`), if any. */
    val parameter: String?,
)

/**
 * Completion (D3.5): a port of the mockup's algorithm (receiver scan back over names, dots and bracket groups; the
 * enclosing calls; `val` types of earlier lines), on the lexemes instead of raw characters.
 */
internal class Completer(private val source: String, private val caret: Int, private val context: LangContext, private val syntax: Syntax) {
    private val schema = context.schema
    private val lexemes = lex(source, syntax)
    private val significant = lexemes.filter { it.kind != LexKind.Space && it.kind != LexKind.Comment }
    private val dot = syntax.operator(Operator.Dot)
    private val open = syntax.operator(Operator.Open)
    private val close = syntax.operator(Operator.Close)
    private val it = syntax.keyword(Keyword.It)
    private val thisWord = syntax.keyword(Keyword.This)

    fun complete(manual: Boolean): Completion? {
        if (caret < 0 || caret > source.length) return null
        val atCaret = lexemes.firstOrNull { it.start < caret && caret <= it.end }
        if (atCaret != null && atCaret.kind == LexKind.Text && (caret < atCaret.end || atCaret.unclosed)) return null
        if (atCaret != null && atCaret.kind == LexKind.Comment) return null
        if (atCaret != null && atCaret.kind == LexKind.QuotedName && (caret < atCaret.end || atCaret.unclosed)) return null
        val word = atCaret?.takeIf { (it.kind == LexKind.Name || (it.kind == LexKind.Keyword && isWord(it.text))) }
        val start = word?.start ?: caret
        val prefix = source.substring(start, caret)
        if (start > 0 && source[start - 1] in '0'..'9') return null
        val previous = significant.lastOrNull { it.end <= start }
        val afterDot = previous?.isOperator(Operator.Dot) == true
        val afterOpen = previous?.isOperator(Operator.Open) == true
        val bindings = bindingTypes(start)
        val calls = enclosingCalls(start)
        val scopes = elementScopes(calls, bindings)
        val items = if (afterDot) {
            val receiverEnd = previous!!.start
            val receiverStart = receiverStart(significant.indexOf(previous))
            val receiverText = source.substring(receiverStart, receiverEnd).trim()
            val receiverType = typeOf(receiverText, bindings, scopes) ?: return null
            membersOf(receiverType, receiverText, scopes) ?: return null
        } else {
            freeItems(calls, scopes, bindings, prefix.isNotEmpty())
        }
        if (!manual && prefix.isEmpty() && !afterDot && !afterOpen) return null
        val lower = prefix.lowercase()
        fun key(item: CompletionItem) = item.match.lowercase()
        val matching = items.filter { key(it).startsWith(lower) } +
            if (lower.isEmpty()) emptyList() else items.filter { !key(it).startsWith(lower) && key(it).contains(lower) }
        if (matching.isEmpty()) return null
        if (!manual && matching.size == 1 && matching.single().match == prefix) return null
        var end = caret
        while (end < source.length && isNamePart(source[end])) end++
        return Completion(SourceRange(start, end), prefix, matching.take(MAX_ITEMS))
    }

    // ---- scanning back ----

    /** Start of the receiver chain ending at the dot [dotIndex] (an index into [significant]). */
    private fun receiverStart(dotIndex: Int): Int {
        var index = dotIndex - 1
        var start = significant[dotIndex].start
        while (index >= 0) {
            var lexeme = significant[index]
            if (lexeme.isOperator(Operator.Close)) {
                var depth = 0
                while (index >= 0) {
                    val current = significant[index]
                    if (current.isOperator(Operator.Close)) depth++
                    if (current.isOperator(Operator.Open) && --depth == 0) break
                    index--
                }
                if (index < 0) return start
                start = significant[index].start
                index--
                if (index < 0) return start
                lexeme = significant[index]
            }
            if (lexeme.isName || (lexeme.kind == LexKind.Keyword && (lexeme.keyword == Keyword.It || lexeme.keyword == Keyword.This))) {
                start = lexeme.start
                index--
            }
            if (index >= 0 && significant[index].isOperator(Operator.Dot)) {
                index--
                continue
            }
            break
        }
        return start
    }

    /** The calls whose brackets hold [position], innermost first; plain bracket groups (`if (…)`) are skipped. */
    private fun enclosingCalls(position: Int): List<EnclosingCall> {
        val calls = ArrayList<EnclosingCall>()
        val before = significant.filter { it.end <= position }
        var depth = 0
        var argumentStart: Int? = null
        var index = before.lastIndex
        while (index >= 0) {
            val lexeme = before[index]
            when {
                lexeme.isOperator(Operator.Close) -> depth++
                lexeme.isOperator(Operator.Comma) && depth == 0 && argumentStart == null -> argumentStart = index + 1
                lexeme.isOperator(Operator.Open) && depth > 0 -> depth--
                lexeme.isOperator(Operator.Open) -> {
                    val first = argumentStart ?: (index + 1)
                    val parameter = before.getOrNull(first)
                        ?.takeIf { it.isName && before.getOrNull(first + 1)?.isOperator(Operator.Arrow) == true }?.value
                    val name = before.getOrNull(index - 1)
                    if (name != null && name.isName) {
                        val isMethod = before.getOrNull(index - 2)?.isOperator(Operator.Dot) == true
                        val receiverStart = if (isMethod) receiverStart(index - 2) else name.start
                        val receiverEnd = if (isMethod) before[index - 2].start else name.start
                        calls += EnclosingCall(name.value, isMethod, receiverStart, receiverEnd, lexeme.start, parameter)
                    }
                    argumentStart = null
                }
            }
            index--
        }
        return calls
    }

    /** The element scopes open at the caret, outermost first: one per enclosing element method on a list of pages. */
    private fun elementScopes(calls: List<EnclosingCall>, bindings: Map<String, LangType>): List<Pair<Set<TypeId>, String?>> {
        val scopes = ArrayList<Pair<Set<TypeId>, String?>>()
        for (call in calls.asReversed()) {
            val method = syntax.methodsByName[call.name]
            if (!call.isMethod || method !in ELEMENT_METHODS) continue
            val receiverText = source.substring(call.receiverStart, call.receiverEnd).trim()
            val types = when (val receiver = typeOf(receiverText, bindings, scopes)) {
                is LangType.Items -> receiver.types
                // A total on a group (in a group sort) runs over its rows.
                is LangType.Group -> receiver.types
                else -> continue
            }
            // `.sort(` or `.where(` after `.group(…)`: its element is a group (decided 2026-11-25).
            if (method in GROUP_CALLS && endsWithGroup(receiverText)) groupScopes += scopes.size
            scopes += types to call.parameter
        }
        return scopes
    }

    /** The element scopes (indices) that are group sorts. */
    private val groupScopes = HashSet<Int>()

    /** Whether the chain [text] ends with `.group(…)`, maybe followed by calls on the groups (`.where(…)`, `.sort(…)`). */
    private fun endsWithGroup(text: String): Boolean = try {
        var node = parse(text, syntax).body
        while (node is MethodNode && syntax.methodsByName[node.name] in GROUP_CALLS) node = node.target
        node is MethodNode && syntax.methodsByName[node.name] == BuiltinMethod.Group
    } catch (error: LangError) {
        false
    }

    private companion object {
        /** The calls that work on the groups after `.group(…)`. */
        val GROUP_CALLS = setOf(BuiltinMethod.Sort, BuiltinMethod.Where, BuiltinMethod.Filter)
    }

    private fun typeOf(text: String, bindings: Map<String, LangType>, scopes: List<Pair<Set<TypeId>, String?>>): LangType? {
        if (text.isBlank()) return null
        if (text == thisWord) return context.thisTypes?.let { LangType.PageOf(it) }
        return try {
            val program = parse(text, syntax)
            if (program.bindings.isNotEmpty()) return null
            Checker(context.copy(place = FormulaPlace.Any), syntax).typeOfExpression(program.body, bindings, scopes, groupScopes.filterTo(HashSet()) { it < scopes.size })
        } catch (error: LangError) {
            null
        }
    }

    /** `val x = …` lines that end before [position], typed in order (the mockup's `letTypes`). */
    private fun bindingTypes(position: Int): Map<String, LangType> {
        val bindings = LinkedHashMap<String, LangType>()
        var lineStart = 0
        while (lineStart < position) {
            val newline = source.indexOf('\n', lineStart)
            val lineEnd = if (newline < 0) source.length else newline
            if (lineEnd >= position) break
            val line = source.substring(lineStart, lineEnd)
            val lineLexemes = lex(line, syntax).filter { it.kind != LexKind.Space && it.kind != LexKind.Comment }
            var index = 0
            if (lineLexemes.firstOrNull()?.isKeyword(Keyword.Val) == true) index++
            val name = lineLexemes.getOrNull(index)
            val assign = lineLexemes.getOrNull(index + 1)
            if (name != null && name.isName && assign != null && assign.isOperator(Operator.Assign)) {
                val expression = line.substring(assign.end)
                typeOf(expression, bindings, emptyList())?.let { bindings[name.value] = it }
            }
            lineStart = lineEnd + 1
        }
        return bindings
    }

    // ---- items ----

    private fun membersOf(receiverType: LangType, receiverText: String, scopes: List<Pair<Set<TypeId>, String?>>): List<CompletionItem>? = when (receiverType) {
        is LangType.PageOf -> {
            val section = if (receiverText == thisWord) "This ${typeNames(receiverType.types) ?: "page"}" else typeNames(receiverType.types) ?: "Page"
            propertyItems(receiverType.types, { section }, via = null) + pageMethodItems(section)
        }
        is LangType.Item -> {
            val section: (TypeId?) -> String = { typeId -> typeId?.let { "Each ${schema.typeName(it)}" } ?: "Each ${typeNames(receiverType.types) ?: "page"}" }
            propertyItems(receiverType.types, section, via = null) + pageMethodItems(section(null))
        }
        is LangType.InstanceOf -> {
            val name = schema.typeName(receiverType.typeId)
            propertyItems(setOf(receiverType.typeId), { name }, via = null) + pageMethodItems(name)
        }
        is LangType.TypeName -> propertyItems(setOf(receiverType.typeId), { schema.typeName(receiverType.typeId) }, via = null, qualify = false)
        is LangType.GroupOf -> schema.subproperties(receiverType.propertyId).filter { it.id != context.editing }.map { property ->
            CompletionItem(schema.property(receiverType.propertyId)?.name ?: "Group", syntax.name(property.name), syntax.name(property.name), schema.typeOf(property).label(schema), iconOf(property), property.name)
        }
        is LangType.Items -> methodItems("Functions", ELEMENT_METHODS + BuiltinMethod.Count) +
            propertyItems(receiverType.types, { typeId -> typeId?.let { "Values of each ${schema.typeName(it)}" } ?: "Values of each page" }, via = null, builtins = false)
        is LangType.ListOf -> methodItems("Functions", AGGREGATE_METHODS, noArguments = true)
        // In a group sort: the group's key, its count and totals over its rows.
        is LangType.Group -> listOf(CompletionItem("Each group", syntax.groupKey, syntax.groupKey, "The group’s value", "label", syntax.groupKey)) +
            methodItems("Each group", AGGREGATE_METHODS)
        else -> null
    }

    private fun typeNames(types: Set<TypeId>): String? = if (types.isEmpty()) null else types.names(schema).joinToString(", ")

    /**
     * The properties of [types]: names on several types (not shared) as `Type.name`; [via] is the receiver inserted in
     * front (`it.` in a method's argument).
     */
    private fun propertyItems(
        types: Set<TypeId>,
        section: (TypeId?) -> String,
        via: String?,
        qualify: Boolean = true,
        builtins: Boolean = true,
    ): List<CompletionItem> {
        val sorted = types.sortedBy { schema.typeName(it) }
        val counts = HashMap<String, Int>()
        sorted.forEach { typeId -> schema.properties(typeId).map { it.name }.distinct().forEach { counts[it] = (counts[it] ?: 0) + 1 } }
        val items = ArrayList<CompletionItem>()
        val seen = HashSet<String>()
        for (typeId in sorted) {
            for (property in schema.properties(typeId)) {
                if (property.id == context.editing) continue
                val name = syntax.name(property.name)
                val ambiguous = qualify && (counts[property.name] ?: 0) > 1 && !shared(types, property.name)
                val path = if (ambiguous) syntax.name(schema.typeName(typeId)) + dot + name else name
                if (!seen.add(path)) continue
                items += CompletionItem(section(typeId), path, (via ?: "") + path, schema.typeOf(property).label(schema), iconOf(property), property.name)
            }
        }
        if (builtins && via != null) items += pageMethodItems(section(null), via)
        return items
    }

    private fun shared(types: Set<TypeId>, name: String): Boolean {
        val owners = types.mapNotNull { typeId -> schema.properties(typeId).firstOrNull { it.name == name } }
        return owners.size > 1 && owners.all { it.shareable } && owners.map { it.slotSegment }.distinct().size == 1
    }

    private fun pageMethodItems(section: String, via: String = ""): List<CompletionItem> =
        listOf(BuiltinMethod.Title, BuiltinMethod.Tags, BuiltinMethod.Id).map { method ->
            val name = syntax.method(method)
            val icon = when (method) {
                BuiltinMethod.Title -> "title"
                BuiltinMethod.Tags -> "sell"
                else -> "fingerprint"
            }
            CompletionItem(section, "$name$open$close", "$via$name$open$close", syntax.methods.getValue(method).detail, icon, name)
        }

    private fun methodItems(section: String, methods: Set<BuiltinMethod>, noArguments: Boolean = false): List<CompletionItem> =
        syntax.methods.filterKeys { it in methods }.map { (_, info) ->
            val takesArguments = info.takesArguments && !noArguments
            CompletionItem(section, info.name + if (takesArguments) "$open…$close" else "$open$close", info.name + open + if (takesArguments) "" else close, info.detail, "function", info.name)
        }

    private fun functionItems(inSort: Boolean): List<CompletionItem> = syntax.functions.filter { (function, _) -> inSort || function !in SORT_FUNCTIONS }.map { (function, info) ->
        val order = function in SORT_FUNCTIONS
        CompletionItem(
            if (order) "Order" else "Functions",
            info.name + if (info.takesArguments) "$open…$close" else "$open$close",
            info.name + open + if (info.takesArguments) "" else close,
            info.detail,
            if (order) "sort" else "function",
            info.name,
        )
    }

    private fun freeItems(calls: List<EnclosingCall>, scopes: List<Pair<Set<TypeId>, String?>>, bindings: Map<String, LangType>, hasPrefix: Boolean): List<CompletionItem> {
        val call = calls.firstOrNull()
        val function = call?.takeIf { !it.isMethod }?.let { syntax.functionsByName[it.name] }
        if (function == BuiltinFunction.Pages || function == BuiltinFunction.Children) {
            val closeNext = source.substring(caret).trimStart().startsWith(close)
            return schema.liveTypes.map { type ->
                val count = schema.pageCounts[type.id]
                CompletionItem("Types", syntax.name(type.name), syntax.name(type.name) + if (closeNext) "" else close, count?.let { "$it pages" } ?: "", type.icon ?: "category", type.name)
            }
        }
        val items = ArrayList<CompletionItem>()
        val inSort = calls.firstOrNull { it.isMethod || syntax.functionsByName[it.name] !in SORT_FUNCTIONS }
            ?.let { it.isMethod && syntax.methodsByName[it.name] == BuiltinMethod.Sort } == true
        val scope = scopes.lastOrNull()
        val innermostCall = calls.firstOrNull { it.isMethod || syntax.functionsByName[it.name] !in SORT_FUNCTIONS }
        if (scope != null && innermostCall?.isMethod == true && syntax.methodsByName[innermostCall.name] in ELEMENT_METHODS) {
            val (types, parameter) = scope
            val element = parameter ?: it
            if (scopes.lastIndex in groupScopes) {
                // A group sort: the group's key, count and totals (row properties need a total).
                val section = "Each group"
                items += CompletionItem(section, element, element + dot, "The group", "subdirectory_arrow_right")
                items += CompletionItem(section, element + dot + syntax.groupKey, element + dot + syntax.groupKey, "The group’s value", "label", syntax.groupKey)
                items += syntax.methods.filterKeys { it in AGGREGATE_METHODS }.map { (method, info) ->
                    val insert = element + dot + info.name + open + if (method == BuiltinMethod.Count) close else ""
                    CompletionItem(section, element + dot + info.name + open + (if (method == BuiltinMethod.Count) "" else "…") + close, insert, info.detail, "function", info.name)
                }
            } else {
                val section = if (types.isEmpty()) "Each page" else "Each ${types.names(schema).joinToString(", ")}"
                items += CompletionItem(section, element, element + dot, "The element", "subdirectory_arrow_right")
                items += propertyItems(types, { typeId -> typeId?.let { "Each ${schema.typeName(it)}" } ?: section }, via = element + dot)
            }
            if (parameter != null) {
                val outer = scopes.dropLast(1).lastOrNull { it.second == null }
                if (outer != null) items += CompletionItem("Each ${typeNames(outer.first) ?: "page"}", it, it + dot, "The outer element", "subdirectory_arrow_right")
            }
        }
        items += bindings.map { (name, type) -> CompletionItem("Values", name, name, type.label(schema), "label") }
        items += context.predefined.map { (name, type) -> CompletionItem("Values", name, name, type.label(schema), "table_rows") }
        val thisTypes = context.thisTypes
        if (thisTypes != null) {
            items += CompletionItem("This page", thisWord, thisWord + dot, typeNames(thisTypes)?.let { "The $it page" } ?: "The page", "description")
        }
        val functions = functionItems(inSort)
        if (inSort) items.addAll(0, functions.filter { it.section == "Order" })
        items += functions.filter { it.section != "Order" && (thisTypes != null || it.match != syntax.function(BuiltinFunction.Children)) }
        if (hasPrefix) {
            fun keyword(keyword: Keyword, insert: String = syntax.keywordWord(keyword) + " ") =
                CompletionItem("Keywords", syntax.keywordWord(keyword), insert, "", "code")
            items += keyword(Keyword.Val)
            items += keyword(Keyword.If, "${syntax.keyword(Keyword.If)} $open")
            items += keyword(Keyword.Else)
            items += keyword(Keyword.In)
            items += keyword(Keyword.Null, syntax.keyword(Keyword.Null))
            items += keyword(Keyword.And)
            items += keyword(Keyword.Or)
            items += keyword(Keyword.Not)
        }
        return items
    }
}

/** A Material Symbols icon per value type. */
internal fun iconOf(property: PropertyDefinition): String = when (property.valueType) {
    ValueType.Text -> "notes"
    ValueType.Number -> "numbers"
    ValueType.Checkbox -> "check_box"
    ValueType.Date -> "calendar_today"
    ValueType.DateTime -> "schedule"
    is ValueType.Select -> "list"
    ValueType.Tag -> "sell"
    is ValueType.ListOf -> "format_list_bulleted"
    is ValueType.TypeRef -> "category"
    ValueType.Group -> "folder"
    ValueType.Computed -> "function"
}
