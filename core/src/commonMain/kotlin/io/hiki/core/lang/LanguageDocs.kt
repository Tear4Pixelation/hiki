package io.hiki.core.lang

/**
 * A short plain-text reference of the query and formula language for agents (MCP `get_formula_docs`), generated from
 * [syntax]'s tables (every [BuiltinFunction], [BuiltinMethod], [Keyword] and [Operator] with its current spelling and
 * description) and [HikiLanguage.reference]'s examples, so it can't drift from the parser. The prose rules repeat
 * docs/databases.md D2.1 and D3.2.
 */
fun formulaLanguageDocs(syntax: Syntax = HIKI_SYNTAX): String = buildString {
    val language = hikiLanguage(syntax)
    val dot = syntax.operator(Operator.Dot)
    val element = syntax.keyword(Keyword.It)
    val pages = syntax.function(BuiltinFunction.Pages)
    val where = syntax.method(BuiltinMethod.Where)
    val group = syntax.method(BuiltinMethod.Group)
    val sort = syntax.method(BuiltinMethod.Sort)
    val desc = syntax.function(BuiltinFunction.Desc)
    val today = syntax.function(BuiltinFunction.Today)
    val and = syntax.keyword(Keyword.And)
    val eq = syntax.operator(Operator.Eq)
    val ne = syntax.operator(Operator.Ne)
    val nullWord = syntax.keyword(Keyword.Null)
    val inWord = syntax.keyword(Keyword.In)
    val tags = syntax.method(BuiltinMethod.Tags)
    val title = syntax.method(BuiltinMethod.Title)

    append("# Hiki's query and formula language (version $LANGUAGE_VERSION)\n\n")
    append("A database view's query is code in this language; so are computed properties and inline formulas.\n\n")
    append("## Queries\n\n")
    val count = syntax.method(BuiltinMethod.Count)
    val avg = syntax.method(BuiltinMethod.Avg)
    val key = syntax.groupKey
    val gt = syntax.operator(Operator.Gt)
    append("A query gives pages: `$pages(Task)$dot$where($element${dot}status $ne \"Done\")$dot$sort($desc($element${dot}due), $element$dot$title())$dot$group($element${dot}status)$dot$where($element$dot$count() $gt 2)$dot$sort($desc($element$dot$count()))`.\n")
    append("- `$pages(T, U)` lists the items of the types (pages of the type and embedded instances). Then, each optional: row `$where`s (several `$where`s mean `$and`), a row `$sort`, `$group`, then group `$where`s and one group `$sort` in any order.\n")
    append("- Before `$group` everything is about the rows: `$where` keeps rows, `$sort` sorts them, and they stay sorted within each group. After `$group` everything is about the groups: `$where` keeps groups (like SQL's HAVING), `$sort` sorts them.\n")
    append("- Inside a row `$where`, `$group` and a row `$sort`, `$element` is each item; a bare property name means `$element.name`. `${syntax.keyword(Keyword.This)}` is the page holding the database.\n")
    append("- After `$group`, `$element` is each group: `$element$dot$key` is its value (a select sorts by choice order, pages by title), `$element$dot$count()` its rows, `$element$dot$avg(estimate)` a total over its rows (also `${syntax.method(BuiltinMethod.Sum)}`, `${syntax.method(BuiltinMethod.Min)}`, `${syntax.method(BuiltinMethod.Max)}`; inside them `$element` is the row again, so `$element$dot$avg($element${dot}estimate)` is the same). A group has no row properties: `$element${dot}estimate` is an error.\n")
    append("- A group `$where`: `$group($element${dot}assignee)$dot$where($element$dot$avg(estimate) $gt 5)`, `$group($element${dot}status)$dot$where($element$dot$key $ne \"Done\")`. A hidden group isn't shown at all (no column, lane or header) and neither are its rows; footers and counts are of the groups shown. \"No value\" is filtered like any other group.\n")
    append("- A group `$sort`: `$desc(…)` works; ties keep the default group order; the \"No value\" group stays last.\n")
    append("- Properties are read by name: `$element${dot}due`; a name that isn't a plain word goes in ${syntax.nameQuote}backquotes${syntax.nameQuote}; a property of several types is `$element${dot}Task${dot}due`. Built-ins are methods: `$element$dot$title()`, `$element$dot$tags()`, `$element$dot${syntax.method(BuiltinMethod.Id)}()`.\n")
    append("- A select value is compared by its label: `$element${dot}status $eq \"Done\"`. Dates: `$element${dot}due < $today()`, `${syntax.function(BuiltinFunction.Date)}(\"2026-12-31\")`.\n")
    append("- Empty: `$element${dot}due $eq $nullWord`. Comparisons with an empty value are false (except `$eq`/`$ne` $nullWord); `a ${syntax.operator(Operator.Elvis)} b` gives b when a is empty.\n")
    append("- Text: `$eq` is case-sensitive; `\"x\" $inWord $element${dot}name` (contains) and `\"school\" $inWord $element$dot$tags()` ignore case.\n")
    append("- A filter for query_database is one condition on `$element`, e.g. `$element${dot}status $ne \"Done\" $and $element${dot}due < $today()`; a sort is sort keys, e.g. `$desc($element${dot}due), $element$dot$title()`.\n\n")

    append("## Functions\n\n")
    for (function in BuiltinFunction.entries) {
        val info = syntax.functions.getValue(function)
        append("- `${info.name}(${if (info.takesArguments) "…" else ""})`: ${info.detail}\n")
    }
    append("\n## Methods (written after a dot)\n\n")
    for (method in BuiltinMethod.entries) {
        val info = syntax.methods.getValue(method)
        append("- `$dot${info.name}(${if (info.takesArguments) "…" else ""})`: ${info.detail}\n")
    }
    append("\n## Keywords (synonyms separated by \" / \")\n\n")
    for (keyword in Keyword.entries) {
        append("- ${syntax.spellings(keyword).joinToString(" / ") { spelling -> "`$spelling`" }}: ${keywordMeaning(keyword)}\n")
    }
    append("\n## Operators\n\n")
    append(Operator.entries.joinToString(" ") { operator -> "`${syntax.operator(operator)}`" })
    append("\nPrecedence, loosest first: ${syntax.keyword(Keyword.Or)} < ${syntax.keyword(Keyword.And)} < ${syntax.keyword(Keyword.Not)} < comparison < `${syntax.operator(Operator.Elvis)}` < `+ -` < `* /` < unary `-` < `$dot`. ")
    append("Comments start with `${syntax.lineComment}`. Text literals use ${syntax.quote}…${syntax.quote} on one line.\n")
    append("\n## Examples\n\n")
    for (section in language.reference()) {
        append("### ${section.title}\n")
        for (entry in section.entries) append("- `${entry.code}`: ${entry.description}\n")
    }
}

private fun keywordMeaning(keyword: Keyword): String = when (keyword) {
    Keyword.Val -> "names a value for the lines below"
    Keyword.If -> "if (condition) a else b"
    Keyword.Else -> "the other branch of if"
    Keyword.And -> "both are true"
    Keyword.Or -> "either is true"
    Keyword.Not -> "the opposite"
    Keyword.In -> "a list contains a value, or a text contains a text"
    Keyword.NotIn -> "the opposite of in"
    Keyword.Null -> "no value"
    Keyword.It -> "each item inside where, group, sort and the aggregates; each group inside a where or sort after group"
    Keyword.This -> "the page the formula or database is on"
    Keyword.True -> "yes"
    Keyword.False -> "no"
}
