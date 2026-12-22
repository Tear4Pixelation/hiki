package io.hiki.core.markdown

/*
 * Syntax highlighting for LaTeX math source (ui-math.md, "Highlighting"): math blocks and inline `$…$` while their
 * source shows, and ```latex / ```tex code blocks. A single linear pass, no library; it never fails on partial input
 * (an unclosed `{`, a trailing `\`, `\begin{` being typed) and leaves source longer than [LatexHighlighting.MAX_LENGTH]
 * plain.
 */

/** What a highlighted LaTeX range is; the editor maps each to a colour role (HikiCodeFieldColors.ofLatex). */
enum class LatexTokenKind {
    /** `\frac`, `\alpha`, and control symbols such as `\\`, `\,`, `\%`. */
    Command,

    /** `{` `}` `(` `)` `[` `]` `\{` `\}`, and `\left(` / `\right)` with their delimiter; [LatexToken.depth] says how deep. */
    Bracket,

    /** A bracket without a partner. */
    UnmatchedBracket,

    /** `^` and `_`. */
    Script,

    /** `&` (alignment). */
    Alignment,

    /** The name in `\begin{…}` / `\end{…}`. */
    Environment,
    Number,

    /** `%` to the end of the line. */
    Comment,

    /** The argument of `\text{…}`, `\mathrm{…}` and the like (its braces and commands excluded). */
    Text,

    /** `$` and `$$`. */
    MathDelimiter,
}

/** A highlighted range `[start, end)` of the source; [depth] is a [LatexTokenKind.Bracket]'s nesting depth (0: outermost). */
data class LatexToken(val kind: LatexTokenKind, val start: Int, val end: Int, val depth: Int = -1)

object LatexHighlighting {
    /** Longer source is left plain: highlighting must stay cheap while typing. */
    const val MAX_LENGTH = 50_000

    /** Code block languages (a fence's info string, any case) highlighted as LaTeX. */
    val LANGUAGES: Set<String> = setOf("latex", "tex", "katex", "math")

    /** Whether a code block in [language] is LaTeX. */
    fun isLatex(language: String): Boolean = language.trim().substringBefore(' ').lowercase() in LANGUAGES

    /** Commands whose braced argument is text, not math. */
    internal val TEXT_COMMANDS = setOf(
        "text", "textrm", "textit", "textbf", "textsf", "texttt", "textup", "textnormal", "textsc", "emph", "mbox", "hbox",
        "mathrm", "mathit", "mathbf", "mathsf", "mathtt", "operatorname",
    )

    /** The tokens of [source], in order and without overlaps. */
    fun tokens(source: String): List<LatexToken> {
        if (source.isEmpty() || source.length > MAX_LENGTH) return emptyList()
        return LatexScanner(source).scan()
    }
}

private const val GROUP_BRACE = 0
private const val GROUP_PLAIN = 1
private const val GROUP_SIZED = 2

/** Strengths ([BracketNesting.Mark.strength]): a `}` closes over stray `(` and `\left`; `\right` over a stray `(`. */
private const val STRENGTH_PLAIN = 0
private const val STRENGTH_SIZED = 1
private const val STRENGTH_BRACE = 2

private class LatexScanner(private val source: String) {
    private val tokens = ArrayList<LatexToken>()
    private val bracketTokens = ArrayList<Int>()
    private val marks = ArrayList<BracketNesting.Mark>()

    /** The open `{`s, true for a text argument; with a count of the true ones. */
    private val braceIsText = ArrayList<Boolean>()
    private var openTextBraces = 0

    /** The offset of a `{` that opens a text argument (right after `\text`), or -1. */
    private var textBraceAt = -1

    private val inText: Boolean get() = openTextBraces > 0

    fun scan(): List<LatexToken> {
        var index = 0
        while (index < source.length) {
            val next = step(index)
            // Never stand still, whatever a step returns.
            index = if (next > index) next else index + 1
        }
        val depths = BracketNesting.depths(marks)
        for ((markIndex, tokenIndex) in bracketTokens.withIndex()) {
            val token = tokens[tokenIndex]
            val depth = depths[markIndex]
            tokens[tokenIndex] = if (depth == BracketNesting.UNMATCHED) {
                token.copy(kind = LatexTokenKind.UnmatchedBracket)
            } else {
                token.copy(depth = depth)
            }
        }
        return tokens
    }

    private fun add(kind: LatexTokenKind, start: Int, end: Int) {
        if (end > start) tokens.add(LatexToken(kind, start, end))
    }

    private fun bracket(start: Int, end: Int, opening: Boolean, group: Int, strength: Int) {
        bracketTokens.add(tokens.size)
        tokens.add(LatexToken(LatexTokenKind.Bracket, start, end))
        marks.add(BracketNesting.Mark(opening, group, strength))
    }

    private fun openBrace(at: Int) {
        val isText = at == textBraceAt
        braceIsText.add(isText)
        if (isText) openTextBraces++
        bracket(at, at + 1, opening = true, GROUP_BRACE, STRENGTH_BRACE)
    }

    private fun closeBrace(at: Int) {
        if (braceIsText.isNotEmpty() && braceIsText.removeAt(braceIsText.lastIndex)) openTextBraces--
        bracket(at, at + 1, opening = false, GROUP_BRACE, STRENGTH_BRACE)
    }

    /** Scans one token at [index]; returns where to go on. */
    private fun step(index: Int): Int {
        val character = source[index]
        return when {
            character == '\\' -> backslash(index)
            character == '{' -> {
                openBrace(index)
                index + 1
            }
            character == '}' -> {
                closeBrace(index)
                index + 1
            }
            character == '%' -> {
                val end = lineEnd(index)
                add(LatexTokenKind.Comment, index, end)
                end
            }
            character == '$' -> {
                val end = if (index + 1 < source.length && source[index + 1] == '$') index + 2 else index + 1
                add(LatexTokenKind.MathDelimiter, index, end)
                end
            }
            inText -> textRun(index)
            character == '(' || character == '[' -> {
                bracket(index, index + 1, opening = true, GROUP_PLAIN, STRENGTH_PLAIN)
                index + 1
            }
            character == ')' || character == ']' -> {
                bracket(index, index + 1, opening = false, GROUP_PLAIN, STRENGTH_PLAIN)
                index + 1
            }
            character == '^' || character == '_' -> {
                add(LatexTokenKind.Script, index, index + 1)
                index + 1
            }
            character == '&' -> {
                add(LatexTokenKind.Alignment, index, index + 1)
                index + 1
            }
            character.isAsciiDigit() || (character == '.' && index + 1 < source.length && source[index + 1].isAsciiDigit()) -> {
                val end = numberEnd(index)
                add(LatexTokenKind.Number, index, end)
                end
            }
            else -> index + 1
        }
    }

    /** Text inside `\text{…}`: up to the next character that means something there. */
    private fun textRun(from: Int): Int {
        var index = from
        while (index < source.length && source[index] !in TEXT_STOPS) index++
        add(LatexTokenKind.Text, from, index)
        return index
    }

    /** A command or control symbol at the `\` at [index]. */
    private fun backslash(index: Int): Int {
        if (index + 1 >= source.length) {
            // A trailing `\` being typed.
            add(LatexTokenKind.Command, index, index + 1)
            return index + 1
        }
        val next = source[index + 1]
        if (!next.isAsciiLetter()) {
            // `\{` and `\}` are delimiters (sets, `\left\{`); `\\`, `\,`, `\%`, `\$` … are control symbols.
            if ((next == '{' || next == '}') && !inText) {
                bracket(index, index + 2, opening = next == '{', GROUP_PLAIN, STRENGTH_PLAIN)
            } else {
                add(LatexTokenKind.Command, index, index + 2)
            }
            return index + 2
        }
        val nameEnd = letterEnd(index + 1)
        val name = source.substring(index + 1, nameEnd)
        return when {
            (name == "left" || name == "right") && !inText -> sized(index, nameEnd, opening = name == "left")
            name == "begin" || name == "end" -> {
                add(LatexTokenKind.Command, index, nameEnd)
                environment(nameEnd)
            }
            else -> {
                add(LatexTokenKind.Command, index, nameEnd)
                if (name in LatexHighlighting.TEXT_COMMANDS) {
                    val brace = skipSpaces(nameEnd)
                    if (brace < source.length && source[brace] == '{') textBraceAt = brace
                }
                nameEnd
            }
        }
    }

    /** `\left` / `\right` from [start] (its name ending at [nameEnd]) with its delimiter, as one bracket. */
    private fun sized(start: Int, nameEnd: Int, opening: Boolean): Int {
        val delimiterAt = skipSpaces(nameEnd)
        val end = when {
            delimiterAt >= source.length -> nameEnd
            source[delimiterAt] in SIZED_DELIMITERS -> delimiterAt + 1
            source[delimiterAt] == '\\' && delimiterAt + 1 < source.length -> {
                val symbol = source[delimiterAt + 1]
                if (symbol.isAsciiLetter()) letterEnd(delimiterAt + 1) else delimiterAt + 2
            }
            else -> nameEnd
        }
        bracket(start, end, opening, GROUP_SIZED, STRENGTH_SIZED)
        return end
    }

    /** After `\begin` / `\end` (at [from]): `{name}`, as far as typed. */
    private fun environment(from: Int): Int {
        val brace = skipSpaces(from)
        if (brace >= source.length || source[brace] != '{') return from
        openBrace(brace)
        var index = brace + 1
        while (index < source.length && (source[index].isAsciiLetter() || source[index] == '*')) index++
        add(LatexTokenKind.Environment, brace + 1, index)
        if (index < source.length && source[index] == '}') {
            closeBrace(index)
            index++
        }
        return index
    }

    private fun skipSpaces(from: Int): Int {
        var index = from
        while (index < source.length && (source[index] == ' ' || source[index] == '\t')) index++
        return index
    }

    private fun letterEnd(from: Int): Int {
        var index = from
        while (index < source.length && source[index].isAsciiLetter()) index++
        return index
    }

    private fun lineEnd(from: Int): Int = source.indexOf('\n', from).let { if (it < 0) source.length else it }

    /** Digits with at most one decimal point followed by a digit (`3.14`, `.5`). */
    private fun numberEnd(from: Int): Int {
        var index = from
        var seenPoint = false
        while (index < source.length) {
            val character = source[index]
            if (character.isAsciiDigit()) {
                index++
            } else if (character == '.' && !seenPoint && index + 1 < source.length && source[index + 1].isAsciiDigit()) {
                seenPoint = true
                index++
            } else {
                break
            }
        }
        return index
    }

    private companion object {
        const val TEXT_STOPS = "\\{}%$"
        const val SIZED_DELIMITERS = "()[]|./<>"
    }
}

private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'
private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'
