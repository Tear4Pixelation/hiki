package io.hiki.core.lang

/** A range of source text: [start] inclusive, [end] exclusive. */
data class SourceRange(val start: Int, val end: Int) {
    val length: Int get() = end - start

    fun contains(offset: Int): Boolean = offset in start until end
}

internal enum class LexKind { Space, Comment, Number, Text, Name, QuotedName, Keyword, Operator, Bad }

/**
 * One lexeme. [value] is the number's or text literal's content, or a quoted name without its quotes. [unclosed]: a
 * text literal or quoted name without its closing quote on the same line.
 */
internal class Lexeme(
    val kind: LexKind,
    val start: Int,
    val end: Int,
    val text: String,
    val keyword: Keyword? = null,
    val operator: Operator? = null,
    val value: String = text,
    val unclosed: Boolean = false,
) {
    val range: SourceRange get() = SourceRange(start, end)
    val isName: Boolean get() = kind == LexKind.Name || kind == LexKind.QuotedName
    fun isOperator(operator: Operator): Boolean = kind == LexKind.Operator && this.operator == operator
    fun isKeyword(keyword: Keyword): Boolean = kind == LexKind.Keyword && this.keyword == keyword
    override fun toString(): String = "$kind($text)@$start"
}

/**
 * The lexer: tolerant (never throws; bad characters become [LexKind.Bad]), linear, no regular expressions (no
 * backtracking, D3.6). Symbols are matched longest first; a symbol ending in a letter (`!in`) never runs into a name
 * (`!inside` is `!` + `inside`).
 */
internal fun lex(source: String, syntax: Syntax, from: Int = 0, stop: ((Lexeme) -> Boolean)? = null): List<Lexeme> {
    val lexemes = ArrayList<Lexeme>()
    var index = from
    val length = source.length
    while (index < length) {
        // Each pass adds one lexeme: [stop] sees each once, and ends the scan early (D9's inline formulas).
        if (stop != null && lexemes.isNotEmpty() && stop(lexemes.last())) return lexemes
        val character = source[index]
        val start = index
        when {
            character == ' ' || character == '\t' || character == '\n' || character == '\r' -> {
                while (index < length && source[index].let { it == ' ' || it == '\t' || it == '\n' || it == '\r' }) index++
                lexemes += Lexeme(LexKind.Space, start, index, source.substring(start, index))
            }
            syntax.lineComment.isNotEmpty() && source.startsWith(syntax.lineComment, index) -> {
                val newline = source.indexOf('\n', index)
                index = if (newline < 0) length else newline
                lexemes += Lexeme(LexKind.Comment, start, index, source.substring(start, index))
            }
            character in '0'..'9' -> {
                while (index < length && source[index] in '0'..'9') index++
                if (index + 1 < length && source[index] == '.' && source[index + 1] in '0'..'9') {
                    index++
                    while (index < length && source[index] in '0'..'9') index++
                }
                lexemes += Lexeme(LexKind.Number, start, index, source.substring(start, index))
            }
            character == syntax.quote || character == syntax.nameQuote -> {
                var close = index + 1
                while (close < length && source[close] != character && source[close] != '\n') close++
                val unclosed = close >= length || source[close] != character
                index = if (unclosed) close else close + 1
                val content = source.substring(start + 1, if (unclosed) index else index - 1)
                val kind = if (character == syntax.quote) LexKind.Text else LexKind.QuotedName
                lexemes += Lexeme(kind, start, index, source.substring(start, index), value = content, unclosed = unclosed)
            }
            else -> {
                val symbol = syntax.symbols.firstOrNull { candidate ->
                    source.startsWith(candidate.text, index) &&
                        !(isNamePart(candidate.text.last()) && index + candidate.text.length < length && isNamePart(source[index + candidate.text.length]))
                }
                if (symbol != null) {
                    index += symbol.text.length
                    lexemes += if (symbol.keyword != null) {
                        Lexeme(LexKind.Keyword, start, index, symbol.text, keyword = symbol.keyword)
                    } else {
                        Lexeme(LexKind.Operator, start, index, symbol.text, operator = symbol.operator)
                    }
                } else if (isNameStart(character)) {
                    while (index < length && isNamePart(source[index])) index++
                    val word = source.substring(start, index)
                    val keyword = syntax.wordKeywords[word]
                    lexemes += if (keyword != null) Lexeme(LexKind.Keyword, start, index, word, keyword = keyword) else Lexeme(LexKind.Name, start, index, word)
                } else {
                    // A lone surrogate pair counts as one bad character.
                    index += if (character.isHighSurrogate() && index + 1 < length && source[index + 1].isLowSurrogate()) 2 else 1
                    lexemes += Lexeme(LexKind.Bad, start, index, source.substring(start, index))
                }
            }
        }
    }
    if (stop != null && lexemes.isNotEmpty()) stop(lexemes.last())
    return lexemes
}

/**
 * The names (plain and quoted, without quotes) and text literals of [code]: what G20's reference index keys a formula
 * by. Lexical only, so it doesn't depend on the schema.
 */
fun textAndNamesOf(code: String, syntax: Syntax = HIKI_SYNTAX): Set<String> =
    lex(code, syntax).filter { (it.isName || it.kind == LexKind.Text) && !it.unclosed }.mapTo(HashSet()) { it.value }

/**
 * D9: the offset of the `}` that closes an inline formula whose code starts at [codeStart] in [text] (just after
 * `{=`), or null if it is never closed. The code is lexed by the language, so a `}` inside a text literal, a quoted
 * name, a comment or a `{ … }` block doesn't close it. Stops at the closing brace (linear in the formula's length).
 */
fun inlineFormulaClose(text: String, codeStart: Int, syntax: Syntax = HIKI_SYNTAX): Int? {
    var depth = 0
    var close: Int? = null
    lex(text, syntax, from = codeStart) { lexeme ->
        when {
            close != null -> true
            lexeme.isOperator(Operator.BlockOpen) -> {
                depth++
                false
            }
            lexeme.isOperator(Operator.BlockClose) && depth == 0 -> {
                close = lexeme.start
                true
            }
            lexeme.isOperator(Operator.BlockClose) -> {
                depth--
                false
            }
            else -> false
        }
    }
    return close
}

/** Colouring classes of the code field (ui-code-field.md "tokenize"). */
enum class TokenKind { Keyword, Operator, Punctuation, Identifier, Property, Type, Function, Variable, String, Number, Comment, Invalid }

data class Token(val range: SourceRange, val kind: TokenKind)

private val PUNCTUATION = setOf(Operator.Open, Operator.Close, Operator.Comma, Operator.Dot, Operator.BlockOpen, Operator.BlockClose)

/** The colouring of [source]: every lexeme but whitespace, classified with the help of [context]. */
internal fun tokenize(source: String, context: LangContext, syntax: Syntax): List<Token> {
    val lexemes = lex(source, syntax).filter { it.kind != LexKind.Space }
    val significant = lexemes.filter { it.kind != LexKind.Comment }
    val positions = HashMap<Lexeme, Int>().apply { significant.forEachIndexed { position, lexeme -> put(lexeme, position) } }
    return lexemes.map { lexeme ->
        val kind = when (lexeme.kind) {
            LexKind.Keyword -> TokenKind.Keyword
            LexKind.Text -> if (lexeme.unclosed) TokenKind.Invalid else TokenKind.String
            LexKind.Number -> TokenKind.Number
            LexKind.Comment -> TokenKind.Comment
            LexKind.Bad -> TokenKind.Invalid
            LexKind.Operator -> if (lexeme.operator in PUNCTUATION) TokenKind.Punctuation else TokenKind.Operator
            LexKind.Space -> TokenKind.Invalid
            LexKind.Name, LexKind.QuotedName -> {
                if (lexeme.unclosed) {
                    TokenKind.Invalid
                } else {
                    val position = positions.getValue(lexeme)
                    val previous = significant.getOrNull(position - 1)
                    val next = significant.getOrNull(position + 1)
                    when {
                        previous?.isOperator(Operator.Dot) == true && next?.isOperator(Operator.Open) == true -> TokenKind.Function
                        previous?.isOperator(Operator.Dot) != true && context.schema.typesNamed(lexeme.value).isNotEmpty() -> TokenKind.Type
                        next?.isOperator(Operator.Open) == true -> TokenKind.Function
                        previous?.isOperator(Operator.Dot) == true -> TokenKind.Property
                        lexeme.value in context.predefined -> TokenKind.Variable
                        else -> TokenKind.Identifier
                    }
                }
            }
        }
        Token(lexeme.range, kind)
    }
}
