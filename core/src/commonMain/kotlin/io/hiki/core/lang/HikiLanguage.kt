package io.hiki.core.lang

/** The language version stored with code (D3.8). A later incompatible change ships `migrateCode(v, code)`. */
const val LANGUAGE_VERSION: Int = 1

/** One entry of the Functions sheet: [insert] null = not clickable; otherwise what a click inserts. */
data class ReferenceEntry(val code: String, val description: String, val insert: String?)

data class ReferenceSection(val title: String, val entries: List<ReferenceEntry>)

/**
 * Everything syntax-specific that the code field (ui-code-field.md layer 2) calls. One implementation,
 * [hikiLanguage]; a test or a syntax experiment builds another from a different [Syntax].
 */
interface HikiLanguage {
    val syntax: Syntax

    /** Colouring: every lexeme but whitespace, in order. Never throws. */
    fun tokenize(text: String, context: LangContext): List<Token>

    /** Parses and checks [text]: the first error, or the result type and the checked program. Never throws. */
    fun analyze(text: String, context: LangContext): Analysis

    /** Suggestions at [caret]; null when there are none (or none should open by themselves unless [manual]). */
    fun complete(text: String, caret: Int, context: LangContext, manual: Boolean): Completion?

    /** The Functions sheet, in the current spellings. */
    fun reference(): List<ReferenceSection>

    /** "Number", "List of Assessment pages", … */
    fun typeLabel(type: LangType, schema: LangSchema): String = type.label(schema)

    /** The display of a result value. */
    fun format(value: LangValue, titleOf: (ItemRef) -> String = { it.pageId.value }): String = formatValue(value, titleOf)
}

/** The Hiki language with [syntax] (default: [HIKI_SYNTAX]). */
fun hikiLanguage(syntax: Syntax = HIKI_SYNTAX): HikiLanguage = DefaultHikiLanguage(syntax)

private class DefaultHikiLanguage(override val syntax: Syntax) : HikiLanguage {
    override fun tokenize(text: String, context: LangContext): List<Token> = tokenize(text, context, syntax)

    override fun analyze(text: String, context: LangContext): Analysis {
        if (text.isBlank()) return Analysis(empty = true, diagnostics = emptyList(), resultType = null, program = null)
        return try {
            val checked = Checker(context, syntax).check(parse(text, syntax))
            val warnings = checked.unboundThis.map { name ->
                val range = checked.references.firstOrNull { reference -> text.substring(reference.range.start, reference.range.end).let { it == name || it == syntax.name(name) } }?.range
                Diagnostic(range ?: SourceRange(0, 0), "This page has no “$name”, so nothing matches here", Severity.Warning)
            }
            Analysis(empty = false, diagnostics = warnings, resultType = checked.resultType, program = checked)
        } catch (error: LangError) {
            val diagnostic = Diagnostic(error.range, error.message ?: "Error", Severity.Error, error.suggestion)
            Analysis(empty = false, diagnostics = listOf(diagnostic), resultType = null, program = null)
        }
    }

    override fun complete(text: String, caret: Int, context: LangContext, manual: Boolean): Completion? =
        Completer(text, caret, context, syntax).complete(manual)

    override fun reference(): List<ReferenceSection> {
        val dot = syntax.operator(Operator.Dot)
        val eq = syntax.operator(Operator.Eq)
        val it = syntax.keyword(Keyword.It)
        val open = syntax.operator(Operator.Open)
        val close = syntax.operator(Operator.Close)
        fun fn(function: BuiltinFunction) = syntax.function(function)
        fun method(method: BuiltinMethod) = syntax.method(method)
        fun op(operator: Operator) = syntax.operator(operator)
        fun kw(keyword: Keyword) = syntax.keyword(keyword)
        fun entry(code: String, description: String, insert: String? = code) = ReferenceEntry(code, description, insert)
        return listOf(
            ReferenceSection(
                "Pages",
                listOf(
                    entry("${fn(BuiltinFunction.Pages)}(Assessment)", "All pages of a type"),
                    entry("${fn(BuiltinFunction.Pages)}$open$close", "Every page (only titles and tags)"),
                    entry("${fn(BuiltinFunction.Children)}(Assessment)", "This page’s subpages of a type"),
                    entry("${fn(BuiltinFunction.Children)}$open$close ${op(Operator.Plus)} ${fn(BuiltinFunction.Pages)}(Assessment)", "Both lists, each page once"),
                    entry("$dot${method(BuiltinMethod.Where)}($it${dot}kind $eq \"oral\")", "Keep the pages that match; “$it” is each page"),
                    entry("$dot${method(BuiltinMethod.Filter)}(s ${op(Operator.Arrow)} s${dot}subjectTag ${kw(Keyword.In)} $it$dot${method(BuiltinMethod.Tags)}$open$close)", "Name each page (s); “$it” is then the outer page"),
                    entry("$dot${method(BuiltinMethod.Sort)}(${fn(BuiltinFunction.Desc)}($it${dot}grade))", "Order the pages; before $dot${method(BuiltinMethod.Group)}(…) they stay in order within groups"),
                    entry(
                        "$dot${method(BuiltinMethod.Group)}($it${dot}kind)$dot${method(BuiltinMethod.Sort)}(${fn(BuiltinFunction.Desc)}($it$dot${method(BuiltinMethod.Count)}$open$close))",
                        "Order the groups; after $dot${method(BuiltinMethod.Group)}(…) “$it” is each group: $it$dot${syntax.groupKey}, $it$dot${method(BuiltinMethod.Count)}$open$close, $it$dot${method(BuiltinMethod.Avg)}(grade)",
                    ),
                    entry(
                        "$dot${method(BuiltinMethod.Group)}($it${dot}kind)$dot${method(BuiltinMethod.Where)}($it$dot${method(BuiltinMethod.Count)}$open$close ${op(Operator.Gt)} 2)",
                        "Keep the groups that match (like HAVING); the others aren’t shown, nor their pages",
                    ),
                    entry("\"school\" ${kw(Keyword.In)} $it$dot${method(BuiltinMethod.Tags)}$open$close", "A list contains a value"),
                ),
            ),
            ReferenceSection(
                "This page",
                listOf(
                    entry("${kw(Keyword.This)}${dot}writtenWeight", "A property of the page the formula is on"),
                    entry("${kw(Keyword.This)}$dot${method(BuiltinMethod.Title)}$open$close", "Its title; also $dot${method(BuiltinMethod.Tags)}$open$close and $dot${method(BuiltinMethod.Id)}$open$close"),
                ),
            ),
            ReferenceSection(
                "Totals",
                listOf(
                    entry("$dot${method(BuiltinMethod.Avg)}($it${dot}grade)", "Average"),
                    entry("$dot${method(BuiltinMethod.Sum)}($it${dot}grade)", "Sum"),
                    entry("$dot${method(BuiltinMethod.Min)}($it${dot}grade)", "Smallest"),
                    entry("$dot${method(BuiltinMethod.Max)}($it${dot}grade)", "Largest"),
                    entry("$dot${method(BuiltinMethod.Count)}$open$close", "How many pages"),
                ),
            ),
            ReferenceSection(
                "Conditions",
                listOf(
                    entry("$eq ${op(Operator.Ne)} ${op(Operator.Lt)} ${op(Operator.Le)} ${op(Operator.Gt)} ${op(Operator.Ge)}", "Compare", null),
                    entry(
                        "${syntax.spellings(Keyword.And).joinToString(" ")}   ${syntax.spellings(Keyword.Or).joinToString(" ")}   ${syntax.spellings(Keyword.Not).joinToString(" ")}",
                        "Combine yes/no values",
                        null,
                    ),
                    entry("oral $eq ${kw(Keyword.Null)}", "No value: nothing set, or no pages to average"),
                ),
            ),
            ReferenceSection(
                "Values",
                listOf(
                    entry("${kw(Keyword.Val)} tests ${op(Operator.Assign)} …", "Name a value for the lines below; the last line is the result", "${kw(Keyword.Val)} "),
                    entry("${kw(Keyword.If)} (…) … ${kw(Keyword.Else)} …", "Choose between two values", "${kw(Keyword.If)} $open$close  ${kw(Keyword.Else)} "),
                    entry("oral ${op(Operator.Elvis)} written", "A fallback when the value is empty"),
                    entry("${op(Operator.BlockOpen)} … ${op(Operator.BlockClose)}", "A block: its value is its last line", null),
                    entry("${op(Operator.Plus)} ${op(Operator.Minus)} ${op(Operator.Times)} ${op(Operator.Divide)}  $open $close", "Arithmetic", null),
                    entry("${fn(BuiltinFunction.Round)}(x, 1)", "Round to 1 decimal", "${fn(BuiltinFunction.Round)}(, 1)"),
                    entry("${fn(BuiltinFunction.Today)}$open$close   ${fn(BuiltinFunction.Date)}(\"2026-12-31\")", "Dates", null),
                ),
            ),
        )
    }
}
