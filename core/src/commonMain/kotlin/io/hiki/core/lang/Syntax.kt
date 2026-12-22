package io.hiki.core.lang

/**
 * The query and formula language's spellings as data (docs/databases.md D3.1). The lexer, the parser, the checker's
 * messages, completion, the Functions reference and every generator of code (`BuilderQuery.toCode`) read them, so
 * trying another spelling is one edit here and nothing else.
 */
enum class Keyword { Val, If, Else, And, Or, Not, In, NotIn, Null, It, This, True, False }

enum class Operator {
    Eq, Ne, Le, Ge, Lt, Gt, Plus, Minus, Times, Divide, Elvis, Assign, Dot, Comma, Open, Close, BlockOpen, BlockClose,

    /** Names a lambda's element: `s -> s.subjectTag in it.tags()` (VISION §4, decided 2026-11-15). */
    Arrow,
}

/** The functions of the language. Their spellings are in [Syntax.functions]. */
enum class BuiltinFunction { Pages, Children, Page, Avg, Sum, Min, Max, Count, Round, Today, Date, Asc, Desc }

/** The methods of the language. Their spellings are in [Syntax.methods]. */
enum class BuiltinMethod {
    Where, Filter, Sort, Group, Avg, Sum, Min, Max, Count,

    /** Built-ins on a page are methods, so they can never clash with a property name (VISION §4, decided). */
    Id, Title, Tags, GetProperty,
}

/** How a function or method is written and described. [takesArguments] false: completion inserts `name()`. */
data class FunctionInfo(val name: String, val detail: String, val takesArguments: Boolean = true)

data class Syntax(
    /** Synonyms; the first spelling is what completion and printing write. */
    val keywords: Map<Keyword, List<String>>,
    val operators: Map<Operator, String>,
    /** Text literals: one line, no escapes. */
    val quote: Char,
    /** Quoted names, for names that aren't plain words (`it.`due date``). **Proposed** (D3.1). */
    val nameQuote: Char,
    val lineComment: String,
    val functions: Map<BuiltinFunction, FunctionInfo>,
    val methods: Map<BuiltinMethod, FunctionInfo>,
    /**
     * The group's value inside a group sort (`.group(it.priority).sort(it.key)`, decided 2026-11-25): there `it` is a
     * group, and `it.key` its key.
     */
    val groupKey: String = "key",
) {
    /** The spelling written for [keyword] (its first synonym). */
    fun keyword(keyword: Keyword): String = keywords.getValue(keyword).first()

    /** A word spelling of [keyword] if it has one (`and` for `&&`), for word completions. */
    fun keywordWord(keyword: Keyword): String = keywords.getValue(keyword).firstOrNull(::isWord) ?: keyword(keyword)

    fun operator(operator: Operator): String = operators.getValue(operator)

    fun function(function: BuiltinFunction): String = functions.getValue(function).name

    fun method(method: BuiltinMethod): String = methods.getValue(method).name

    /** All spellings of [keyword]. */
    fun spellings(keyword: Keyword): List<String> = keywords.getValue(keyword)

    internal val wordKeywords: Map<String, Keyword> by lazy {
        buildMap { for ((keyword, list) in keywords) for (spelling in list) if (isWord(spelling)) put(spelling, keyword) }
    }

    /** Symbol keywords and operators, longest first. */
    internal val symbols: List<SymbolSpelling> by lazy {
        val list = ArrayList<SymbolSpelling>()
        for ((keyword, spellings) in keywords) for (spelling in spellings) if (!isWord(spelling)) list += SymbolSpelling(spelling, keyword, null)
        for ((operator, spelling) in operators) list += SymbolSpelling(spelling, null, operator)
        list.sortedByDescending { it.text.length }
    }

    internal val functionsByName: Map<String, BuiltinFunction> by lazy { functions.entries.associate { (key, info) -> info.name to key } }
    internal val methodsByName: Map<String, BuiltinMethod> by lazy { methods.entries.associate { (key, info) -> info.name to key } }

    /** A name as written in code: plain if it is a word that isn't a keyword, else in [nameQuote]s. */
    fun name(name: String): String =
        if (isWord(name) && name !in wordKeywords) name else "$nameQuote$name$nameQuote"

    /** A text literal; null if [text] can't be written as one (it contains the quote or a line break). */
    fun textLiteral(text: String): String? =
        if (quote in text || '\n' in text || '\r' in text) null else "$quote$text$quote"
}

internal data class SymbolSpelling(val text: String, val keyword: Keyword?, val operator: Operator?)

/** A letter (any script) or `_`: may start a name. */
internal fun isNameStart(character: Char): Boolean = character == '_' || character.isLetter()

/** May continue a name. */
internal fun isNamePart(character: Char): Boolean = character == '_' || character.isLetterOrDigit()

/** A plain name: a name start, then name parts. */
fun isWord(text: String): Boolean = text.isNotEmpty() && isNameStart(text[0]) && text.all(::isNamePart)

/** The syntax of the Hiki language (VISION §4 "Syntax: Kotlin-like method chains"). */
val HIKI_SYNTAX: Syntax = Syntax(
    keywords = mapOf(
        Keyword.Val to listOf("val", "let"),
        Keyword.If to listOf("if"),
        Keyword.Else to listOf("else"),
        Keyword.And to listOf("&&", "and"),
        Keyword.Or to listOf("||", "or"),
        Keyword.Not to listOf("!", "not"),
        Keyword.In to listOf("in"),
        Keyword.NotIn to listOf("!in"),
        Keyword.Null to listOf("null", "empty"),
        Keyword.It to listOf("it"),
        Keyword.This to listOf("this"),
        Keyword.True to listOf("true"),
        Keyword.False to listOf("false"),
    ),
    operators = mapOf(
        Operator.Eq to "==", Operator.Ne to "!=", Operator.Le to "<=", Operator.Ge to ">=", Operator.Lt to "<", Operator.Gt to ">",
        Operator.Plus to "+", Operator.Minus to "-", Operator.Times to "*", Operator.Divide to "/",
        Operator.Elvis to "?:", Operator.Assign to "=", Operator.Dot to ".", Operator.Comma to ",",
        Operator.Open to "(", Operator.Close to ")", Operator.BlockOpen to "{", Operator.BlockClose to "}",
        Operator.Arrow to "->",
    ),
    quote = '"',
    nameQuote = '`',
    lineComment = "//",
    functions = mapOf(
        BuiltinFunction.Pages to FunctionInfo("pages", "Every page, or the pages of one or more types"),
        BuiltinFunction.Children to FunctionInfo("children", "This page’s subpages of a type"),
        BuiltinFunction.Page to FunctionInfo("page", "One page, by id"),
        BuiltinFunction.Avg to FunctionInfo("avg", "Average of a list"),
        BuiltinFunction.Sum to FunctionInfo("sum", "Sum of a list"),
        BuiltinFunction.Min to FunctionInfo("min", "Smallest"),
        BuiltinFunction.Max to FunctionInfo("max", "Largest"),
        BuiltinFunction.Count to FunctionInfo("count", "Number of items"),
        BuiltinFunction.Round to FunctionInfo("round", "round(x, digits)"),
        BuiltinFunction.Today to FunctionInfo("today", "Today’s date", takesArguments = false),
        BuiltinFunction.Date to FunctionInfo("date", "date(\"2026-12-31\")"),
        BuiltinFunction.Asc to FunctionInfo("asc", "Ascending, in .sort(…)"),
        BuiltinFunction.Desc to FunctionInfo("desc", "Descending, in .sort(…)"),
    ),
    methods = mapOf(
        BuiltinMethod.Where to FunctionInfo("where", "Keep the pages that match"),
        BuiltinMethod.Filter to FunctionInfo("filter", "Keep the pages that match (same as where)"),
        BuiltinMethod.Sort to FunctionInfo("sort", "Order, e.g. sort(desc(it.grade))"),
        BuiltinMethod.Group to FunctionInfo("group", "Group by a property"),
        BuiltinMethod.Avg to FunctionInfo("avg", "Average of a property"),
        BuiltinMethod.Sum to FunctionInfo("sum", "Sum of a property"),
        BuiltinMethod.Min to FunctionInfo("min", "Smallest value"),
        BuiltinMethod.Max to FunctionInfo("max", "Largest value"),
        BuiltinMethod.Count to FunctionInfo("count", "How many pages", takesArguments = false),
        BuiltinMethod.Id to FunctionInfo("id", "The page’s stable id", takesArguments = false),
        BuiltinMethod.Title to FunctionInfo("title", "The page’s title", takesArguments = false),
        BuiltinMethod.Tags to FunctionInfo("tags", "The page’s tags", takesArguments = false),
        BuiltinMethod.GetProperty to FunctionInfo("getProperty", "A property’s value by id"),
    ),
)

/** Sort wrappers, allowed only directly inside `.sort(…)`. */
internal val SORT_FUNCTIONS: Set<BuiltinFunction> = setOf(BuiltinFunction.Asc, BuiltinFunction.Desc)

internal val AGGREGATE_FUNCTIONS: Set<BuiltinFunction> =
    setOf(BuiltinFunction.Avg, BuiltinFunction.Sum, BuiltinFunction.Min, BuiltinFunction.Max, BuiltinFunction.Count)

internal val AGGREGATE_METHODS: Set<BuiltinMethod> =
    setOf(BuiltinMethod.Avg, BuiltinMethod.Sum, BuiltinMethod.Min, BuiltinMethod.Max, BuiltinMethod.Count)

/** Methods on a list of pages whose argument is evaluated per element (`it`). */
internal val ELEMENT_METHODS: Set<BuiltinMethod> = setOf(
    BuiltinMethod.Where, BuiltinMethod.Filter, BuiltinMethod.Sort, BuiltinMethod.Group,
    BuiltinMethod.Avg, BuiltinMethod.Sum, BuiltinMethod.Min, BuiltinMethod.Max,
)

/** Methods of a single page (or element, or instance). */
internal val PAGE_METHODS: Set<BuiltinMethod> = setOf(BuiltinMethod.Id, BuiltinMethod.Title, BuiltinMethod.Tags, BuiltinMethod.GetProperty)
