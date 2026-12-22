package io.hiki.core.markdown

/*
 * Syntax highlighting for code blocks (docs/editor.md §1, "Code block highlighting"): a small hand-written scanner per
 * language family, no library (the web bundle stays small). It finds keywords, types, strings, numbers, comments, and
 * for markup tags and attributes; everything else stays plain. It never fails: unknown languages give no tokens, and
 * unclosed strings or comments run to the end of their line (or of the code).
 */

/** What a highlighted range is; the editor maps each to a colour role. */
enum class CodeTokenKind { Keyword, Type, String, Number, Comment, Tag, Property }

/** A highlighted range `[start, end)` of the code. */
data class CodeToken(val kind: CodeTokenKind, val start: Int, val end: Int)

object CodeHighlighting {
    /** Longer code is left plain: highlighting must stay cheap while typing. */
    const val MAX_LENGTH = 50_000

    /** The tokens of [code] written in [language] (a fence's info string, any case; aliases such as `kt`, `py`). */
    fun tokens(language: String, code: String): List<CodeToken> {
        if (code.isEmpty() || code.length > MAX_LENGTH) return emptyList()
        val name = language.trim().substringBefore(' ').lowercase()
        return when (name) {
            in MARKUP -> MarkupScanner(code).scan()
            in MARKDOWN -> markdownTokens(code)
            in LATEX -> latexTokens(code)
            else -> GenericScanner(code, specFor(name) ?: return emptyList()).scan()
        }
    }

    /** Whether [language] gets highlighting. */
    fun isSupported(language: String): Boolean {
        val name = language.trim().substringBefore(' ').lowercase()
        return name in MARKUP || name in MARKDOWN || name in LATEX || specFor(name) != null
    }

    /** LaTeX ([LatexHighlighting]): the editor colours its brackets by depth itself; here they stay plain. */
    private val LATEX get() = LatexHighlighting.LANGUAGES

    private fun latexTokens(code: String): List<CodeToken> = LatexHighlighting.tokens(code).mapNotNull { token ->
        val kind = when (token.kind) {
            LatexTokenKind.Command -> CodeTokenKind.Keyword
            LatexTokenKind.Environment -> CodeTokenKind.Type
            LatexTokenKind.Number -> CodeTokenKind.Number
            LatexTokenKind.Comment -> CodeTokenKind.Comment
            LatexTokenKind.Text -> CodeTokenKind.String
            else -> null
        }
        kind?.let { CodeToken(it, token.start, token.end) }
    }

    private val MARKUP = setOf("html", "htm", "xml", "svg", "xhtml", "vue")
    private val MARKDOWN = setOf("markdown", "md")

    private fun specFor(name: String): LanguageSpec? = when (name) {
        "kotlin", "kt", "kts" -> Specs.kotlin
        "java" -> Specs.java
        "javascript", "js", "jsx", "mjs", "cjs", "typescript", "ts", "tsx" -> Specs.javascript
        "python", "py" -> Specs.python
        "json", "jsonc", "json5" -> Specs.json
        "bash", "sh", "shell", "zsh", "fish", "console" -> Specs.shell
        "css", "scss", "less" -> Specs.css
        "sql", "sqlite", "postgresql", "postgres", "mysql" -> Specs.sql
        "yaml", "yml" -> Specs.yaml
        "rust", "rs" -> Specs.rust
        "go", "golang" -> Specs.go
        "c", "h", "cpp", "c++", "cc", "cxx", "hpp", "objc" -> Specs.cFamily
        else -> null
    }
}

/** What the generic scanner needs to know about a language. */
private class LanguageSpec(
    val keywords: Set<String>,
    val types: Set<String> = emptySet(),
    val lineComments: List<String> = listOf("//"),
    val blockComment: Pair<String, String>? = "/*" to "*/",
    /** Quote characters; a backtick string may span lines. */
    val quotes: String = "\"'",
    /** `"""` strings (Kotlin, Python). */
    val tripleQuotes: Boolean = false,
    /** A word starting with a capital letter is a type (Kotlin, Java, …). */
    val capitalizedTypes: Boolean = false,
    /** `@Name` annotations or decorators are types. */
    val annotations: Boolean = false,
    /** Keywords in any case (SQL). */
    val caseInsensitive: Boolean = false,
    /** A `#` comment starts only at a line start or after whitespace (`$#` in shell is not one). */
    val hashCommentAfterSpace: Boolean = false,
    /** `$name` / `${…}` are variables, shown as types (shell). */
    val dollarVariables: Boolean = false,
    /** A string or word right before `:` is a key (JSON, YAML, CSS properties inside braces). */
    val keys: KeyRule = KeyRule.None,
)

private enum class KeyRule { None, BeforeColon, CssProperty, YamlKey }

private object Specs {
    private fun words(text: String): Set<String> = text.split(' ').filter { it.isNotEmpty() }.toSet()

    val kotlin = LanguageSpec(
        keywords = words(
            "as break class continue do else false for fun if in interface is null object package return super this " +
                "throw true try typealias typeof val var when while by catch constructor delegate dynamic field file " +
                "finally get import init param property receiver set setparam where actual abstract annotation " +
                "companion const crossinline data enum expect external final infix inline inner internal lateinit " +
                "noinline open operator out override private protected public reified sealed suspend tailrec vararg value",
        ),
        tripleQuotes = true, capitalizedTypes = true, annotations = true, quotes = "\"'",
    )
    val java = LanguageSpec(
        keywords = words(
            "abstract assert break case catch class const continue default do else enum extends final finally for goto " +
                "if implements import instanceof interface native new package private protected public return static " +
                "strictfp super switch synchronized this throw throws transient try volatile while var record sealed " +
                "permits yield true false null",
        ),
        types = words("boolean byte char double float int long short void"),
        capitalizedTypes = true, annotations = true,
    )
    val javascript = LanguageSpec(
        keywords = words(
            "async await break case catch class const continue debugger default delete do else export extends finally " +
                "for from function get if import in instanceof let new of return set static super switch this throw try " +
                "typeof var void while with yield true false null undefined as implements interface package private " +
                "protected public readonly type enum declare namespace abstract keyof satisfies",
        ),
        types = words("string number boolean any unknown never object symbol bigint"),
        quotes = "\"'`", capitalizedTypes = true, annotations = true,
    )
    val python = LanguageSpec(
        keywords = words(
            "and as assert async await break class continue def del elif else except finally for from global if import " +
                "in is lambda nonlocal not or pass raise return try while with yield match case True False None self",
        ),
        types = words("int float str bool list dict set tuple bytes object type"),
        lineComments = listOf("#"), blockComment = null, tripleQuotes = true, capitalizedTypes = true, annotations = true,
    )
    val json = LanguageSpec(
        keywords = words("true false null"),
        lineComments = listOf("//"), quotes = "\"'", keys = KeyRule.BeforeColon,
    )
    val shell = LanguageSpec(
        keywords = words(
            "if then else elif fi case esac for while until do done in function return break continue local export " +
                "readonly declare unset shift source alias echo exit set cd true false end not and or switch",
        ),
        lineComments = listOf("#"), blockComment = null, hashCommentAfterSpace = true, dollarVariables = true,
    )
    val css = LanguageSpec(
        keywords = words("important inherit initial unset auto none"),
        lineComments = emptyList(), keys = KeyRule.CssProperty,
    )
    val sql = LanguageSpec(
        keywords = words(
            "select from where and or not insert into values update set delete create table index view drop alter add " +
                "column primary key foreign references join left right inner outer full cross on as group by order " +
                "having limit offset union all distinct case when then else end null is in like between exists with " +
                "returning default unique check constraint asc desc true false begin commit rollback transaction if",
        ),
        types = words("int integer bigint smallint text varchar char boolean real float double numeric decimal date timestamp blob uuid json"),
        lineComments = listOf("--"), quotes = "'\"", caseInsensitive = true,
    )
    val yaml = LanguageSpec(
        keywords = words("true false null yes no on off"),
        lineComments = listOf("#"), blockComment = null, hashCommentAfterSpace = true, keys = KeyRule.YamlKey,
    )
    val rust = LanguageSpec(
        keywords = words(
            "as async await break const continue crate dyn else enum extern false fn for if impl in let loop match mod " +
                "move mut pub ref return self Self static struct super trait true type unsafe use where while",
        ),
        types = words("i8 i16 i32 i64 i128 isize u8 u16 u32 u64 u128 usize f32 f64 bool char str"),
        // Not `'`: lifetimes (`'a`) would open a string.
        quotes = "\"", capitalizedTypes = true,
    )
    val go = LanguageSpec(
        keywords = words(
            "break case chan const continue default defer else fallthrough for func go goto if import interface map " +
                "package range return select struct switch type var true false nil iota",
        ),
        types = words("bool byte complex64 complex128 error float32 float64 int int8 int16 int32 int64 rune string uint uint8 uint16 uint32 uint64 uintptr any"),
        quotes = "\"'`",
    )
    val cFamily = LanguageSpec(
        keywords = words(
            "auto break case catch class const constexpr continue default delete do else enum explicit extern false " +
                "for friend goto if inline namespace new noexcept nullptr operator private protected public register " +
                "return sizeof static struct switch template this throw true try typedef typename union using virtual " +
                "volatile while NULL #include #define #ifdef #ifndef #endif #if #else #pragma",
        ),
        types = words("bool char double float int long short signed unsigned void size_t int8_t int16_t int32_t int64_t uint8_t uint16_t uint32_t uint64_t"),
    )
}

private fun Char.isWordStart(): Boolean = isLetter() || this == '_'
private fun Char.isWordPart(): Boolean = isLetterOrDigit() || this == '_'

/** The scanner for C-like, script and data languages. */
private class GenericScanner(private val code: String, private val spec: LanguageSpec) {
    private val tokens = ArrayList<CodeToken>()
    private var braceDepth = 0

    fun scan(): List<CodeToken> {
        var index = 0
        while (index < code.length) index = step(index)
        return tokens
    }

    private fun add(kind: CodeTokenKind, start: Int, end: Int) {
        if (end > start) tokens.add(CodeToken(kind, start, end))
    }

    /** Scans one token or character at [index]; returns where to go on. */
    private fun step(index: Int): Int {
        val character = code[index]
        spec.blockComment?.let { (open, close) ->
            if (code.startsWith(open, index)) {
                val closeAt = code.indexOf(close, index + open.length)
                val end = if (closeAt < 0) code.length else closeAt + close.length
                add(CodeTokenKind.Comment, index, end)
                return end
            }
        }
        for (marker in spec.lineComments) {
            if (!code.startsWith(marker, index)) continue
            if (marker == "#" && spec.hashCommentAfterSpace && index > 0 && !code[index - 1].isWhitespace()) continue
            val end = lineEnd(index)
            add(CodeTokenKind.Comment, index, end)
            return end
        }
        if (spec.tripleQuotes && (code.startsWith("\"\"\"", index) || code.startsWith("'''", index))) {
            val quote = code.substring(index, index + 3)
            val closeAt = code.indexOf(quote, index + 3)
            val end = if (closeAt < 0) code.length else closeAt + 3
            add(CodeTokenKind.String, index, end)
            return end
        }
        if (character in spec.quotes) {
            val end = stringEnd(index, character)
            add(if (isKey(end)) CodeTokenKind.Property else CodeTokenKind.String, index, end)
            return end
        }
        if (spec.dollarVariables && character == '$' && index + 1 < code.length) {
            val next = code[index + 1]
            val end = when {
                next == '{' -> code.indexOf('}', index).let { if (it < 0) lineEnd(index) else it + 1 }
                next.isWordPart() -> wordEnd(index + 1)
                next in "@#?$!*-" -> index + 2
                else -> index + 1
            }
            add(CodeTokenKind.Type, index, end)
            return end
        }
        if (character == '#' && spec.keys == KeyRule.CssProperty && index + 1 < code.length && code[index + 1].isLetterOrDigit() && braceDepth > 0) {
            // A colour such as #fff inside a rule.
            val end = wordEnd(index + 1)
            add(CodeTokenKind.Number, index, end)
            return end
        }
        if (character.isDigit() && (index == 0 || !code[index - 1].isWordPart())) {
            val end = numberEnd(index)
            add(CodeTokenKind.Number, index, end)
            return end
        }
        if (spec.annotations && character == '@' && index + 1 < code.length && code[index + 1].isWordStart()) {
            val end = wordEnd(index + 1)
            add(CodeTokenKind.Type, index, end)
            return end
        }
        // `#include` style keywords (C) and `@media` (CSS) are words with their sign.
        val signedWord = (character == '#' || character == '@') && index + 1 < code.length && code[index + 1].isWordStart()
        if (character.isWordStart() || (signedWord && spec.keys == KeyRule.CssProperty && character == '@')) {
            val end = wordEnd(if (signedWord) index + 1 else index)
            classifyWord(index, end)
            return end
        }
        if (signedWord && character == '#') {
            val end = wordEnd(index + 1)
            if (code.substring(index, end) in spec.keywords) {
                add(CodeTokenKind.Keyword, index, end)
                return end
            }
        }
        when (character) {
            '{' -> braceDepth++
            '}' -> braceDepth = (braceDepth - 1).coerceAtLeast(0)
        }
        return index + 1
    }

    private fun classifyWord(start: Int, end: Int) {
        val word = code.substring(start, end)
        if (code[start] == '@') {
            add(CodeTokenKind.Keyword, start, end)
            return
        }
        if (isKey(end)) {
            add(CodeTokenKind.Property, start, end)
            return
        }
        val lookup = if (spec.caseInsensitive) word.lowercase() else word
        when {
            lookup in spec.keywords -> add(CodeTokenKind.Keyword, start, end)
            lookup in spec.types -> add(CodeTokenKind.Type, start, end)
            spec.capitalizedTypes && word[0].isUpperCase() && word.any { it.isLowerCase() } -> add(CodeTokenKind.Type, start, end)
        }
    }

    /** Whether what ends at [end] is a key: followed by `:` per [LanguageSpec.keys]. */
    private fun isKey(end: Int): Boolean {
        if (spec.keys == KeyRule.None) return false
        var index = end
        while (index < code.length && (code[index] == ' ' || code[index] == '\t')) index++
        if (index >= code.length || code[index] != ':') return false
        return when (spec.keys) {
            KeyRule.None -> false
            KeyRule.BeforeColon -> true
            KeyRule.CssProperty -> braceDepth > 0
            // A YAML key is followed by a space or the line end (not `a:b` in a value).
            KeyRule.YamlKey -> index + 1 >= code.length || code[index + 1].isWhitespace()
        }
    }

    private fun lineEnd(from: Int): Int = code.indexOf('\n', from).let { if (it < 0) code.length else it }

    private fun wordEnd(from: Int): Int {
        var index = from
        while (index < code.length && (code[index].isWordPart() || (spec.keys == KeyRule.CssProperty && code[index] == '-'))) index++
        return index
    }

    /** A number: digits, letters (hex, exponents, suffixes such as `L`, `px`), `_` and a `.` followed by a digit. */
    private fun numberEnd(from: Int): Int {
        var index = from
        while (index < code.length) {
            val character = code[index]
            val decimalPoint = character == '.' && index + 1 < code.length && code[index + 1].isDigit()
            if (!(character.isLetterOrDigit() || character == '_' || decimalPoint || character == '%')) break
            index++
        }
        return index
    }

    /** The end of the string opening at [open] with [quote]; a backslash escapes, only backticks span lines. */
    private fun stringEnd(open: Int, quote: Char): Int {
        var index = open + 1
        while (index < code.length) {
            val character = code[index]
            when {
                character == '\\' -> index += 2
                character == quote -> return index + 1
                character == '\n' && quote != '`' -> return index
                else -> index++
            }
        }
        return code.length
    }
}

/** HTML and XML: comments, tag names, attribute names and their quoted values. */
private class MarkupScanner(private val code: String) {
    private val tokens = ArrayList<CodeToken>()

    fun scan(): List<CodeToken> {
        var index = 0
        while (index < code.length) {
            index = when {
                code.startsWith("<!--", index) -> {
                    val closeAt = code.indexOf("-->", index + 4)
                    val end = if (closeAt < 0) code.length else closeAt + 3
                    tokens.add(CodeToken(CodeTokenKind.Comment, index, end))
                    end
                }
                code[index] == '<' && index + 1 < code.length && (code[index + 1].isLetter() || code[index + 1] in "/!?") -> tag(index)
                else -> index + 1
            }
        }
        return tokens
    }

    /** A tag from its `<`: the name, then attributes up to `>`. */
    private fun tag(open: Int): Int {
        var index = open + 1
        if (index < code.length && code[index] in "/!?") index++
        val nameStart = index
        while (index < code.length && (code[index].isLetterOrDigit() || code[index] in "-_:.")) index++
        if (index > nameStart) tokens.add(CodeToken(CodeTokenKind.Tag, nameStart, index))
        while (index < code.length && code[index] != '>' && code[index] != '<') {
            val character = code[index]
            when {
                character == '"' || character == '\'' -> {
                    val closeAt = code.indexOf(character, index + 1)
                    val end = if (closeAt < 0) code.length else closeAt + 1
                    tokens.add(CodeToken(CodeTokenKind.String, index, end))
                    index = end
                }
                character.isLetter() -> {
                    val start = index
                    while (index < code.length && (code[index].isLetterOrDigit() || code[index] in "-_:.@")) index++
                    tokens.add(CodeToken(CodeTokenKind.Property, start, index))
                }
                else -> index++
            }
        }
        return if (index < code.length && code[index] == '>') index + 1 else index
    }
}

/** Markdown in a code block: headings and list markers as keywords, code spans and fences as strings. */
private fun markdownTokens(code: String): List<CodeToken> {
    val tokens = ArrayList<CodeToken>()
    var lineStart = 0
    while (lineStart <= code.length) {
        val lineEnd = code.indexOf('\n', lineStart).let { if (it < 0) code.length else it }
        val line = code.substring(lineStart, lineEnd)
        val trimmed = line.trimStart()
        val indent = line.length - trimmed.length
        when {
            trimmed.startsWith("#") -> tokens.add(CodeToken(CodeTokenKind.Keyword, lineStart, lineEnd))
            trimmed.startsWith("```") || trimmed.startsWith("~~~") -> tokens.add(CodeToken(CodeTokenKind.String, lineStart, lineEnd))
            trimmed.startsWith("> ") -> tokens.add(CodeToken(CodeTokenKind.Comment, lineStart + indent, lineStart + indent + 1))
            else -> {
                val marker = Regex("^([-*+]|\\d+[.)])\\s").find(trimmed)
                if (marker != null) tokens.add(CodeToken(CodeTokenKind.Keyword, lineStart + indent, lineStart + indent + marker.groupValues[1].length))
                var index = 0
                while (index < line.length) {
                    if (line[index] == '`') {
                        val closeAt = line.indexOf('`', index + 1)
                        if (closeAt < 0) break
                        tokens.add(CodeToken(CodeTokenKind.String, lineStart + index, lineStart + closeAt + 1))
                        index = closeAt + 1
                    } else {
                        index++
                    }
                }
            }
        }
        lineStart = lineEnd + 1
    }
    return tokens.sortedBy { it.start }
}
