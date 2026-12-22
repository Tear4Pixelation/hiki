package io.hiki.core.lang

/**
 * One replacement in the code field's text: `[start, end)` becomes [replacement], the caret goes to [caret].
 */
data class TextEdit(val start: Int, val end: Int, val replacement: String, val caret: Int)

/**
 * Auto-indent while typing (ui-code-field.md "Multi-line editing"), Kotlin style with [UNIT] per level:
 * - a line break keeps the line's indent, one level more after an unclosed `(`, `{` or `[` on that line; between a
 *   bracket and its closer (`where(|)`) the closer goes on its own line at the opener's indent;
 * - `.` typed first on a line (`pages(Book)⏎.where(…)`) indents a chained call one level under the line above, or
 *   to the same indent as the line above when that one is already a chained call;
 * - `)`, `}` or `]` typed first on a line goes back to its opener's line's indent.
 * Text and quoted names (`"…("`, `` `a(b` ``) and line comments don't count as brackets.
 */
class AutoIndent(private val syntax: Syntax = HIKI_SYNTAX) {
    /** The edit after a line break typed at [newlineAt] ([text] holds it); null to keep the text as it is. */
    fun afterLineBreak(text: String, newlineAt: Int): TextEdit? {
        if (text.getOrNull(newlineAt) != '\n') return null
        val lineStart = lineStartOf(text, newlineAt)
        val base = indentOf(text, lineStart)
        val open = unclosed(text, newlineAt)
        val openOnLine = open.lastOrNull()?.takeIf { it >= lineStart }
        // The spaces after the caret move to the new line's indent; what follows is the rest of the line.
        var restStart = newlineAt + 1
        while (restStart < text.length && text[restStart] == ' ') restStart++
        val next = text.getOrNull(restStart)
        val closesOpen = next != null && open.isNotEmpty() && next == closerOf(text[open.last()])
        val indent = when {
            openOnLine != null -> base + UNIT
            closesOpen -> indentOf(text, lineStartOf(text, open.last()))
            else -> base
        }
        val replacement = if (openOnLine != null && closesOpen) "$indent\n$base" else indent
        if (replacement.isEmpty() && restStart == newlineAt + 1) return null
        return TextEdit(newlineAt + 1, restStart, replacement, newlineAt + 1 + indent.length)
    }

    /** The edit after [typed] was typed at [at] ([text] holds it); null to keep the text as it is. */
    fun afterTyped(text: String, at: Int): TextEdit? {
        val typed = text.getOrNull(at) ?: return null
        if (typed != '.' && closerOpener(typed) == null) return null
        val lineStart = lineStartOf(text, at)
        if ((lineStart until at).any { text[it] != ' ' && text[it] != '\t' }) return null
        val indent = if (typed == '.') {
            val above = previousLine(text, lineStart) ?: return null
            val aboveIndent = indentOf(text, above)
            if (text.getOrNull(above + aboveIndent.length) == '.') aboveIndent else aboveIndent + UNIT
        } else {
            val opener = unclosed(text, at).lastOrNull()?.takeIf { text[it] == closerOpener(typed) } ?: return null
            indentOf(text, lineStartOf(text, opener))
        }
        if (text.substring(lineStart, at) == indent) return null
        return TextEdit(lineStart, at, indent, lineStart + indent.length + 1)
    }

    /**
     * Backspace at [caret] in [text] (before the deletion) with only indent to its left: the indent and the line break
     * before it go, joining the line onto the one above (`pages(Book)⏎    |.where(…)` → `pages(Book)|.where(…)`). On the
     * first line only the indent goes. Null otherwise (an ordinary Backspace).
     */
    fun backspace(text: String, caret: Int): TextEdit? {
        val lineStart = lineStartOf(text, caret)
        if (caret == lineStart) return null
        if ((lineStart until caret).any { text[it] != ' ' && text[it] != '\t' }) return null
        val start = if (lineStart > 0) lineStart - 1 else 0
        return TextEdit(start, caret, "", start)
    }

    /** The positions of the brackets still open before [end], outermost first. */
    private fun unclosed(text: String, end: Int): List<Int> {
        val open = ArrayList<Int>()
        var i = 0
        while (i < end) {
            val char = text[i]
            when {
                syntax.lineComment.isNotEmpty() && text.startsWith(syntax.lineComment, i) -> {
                    while (i < end && text[i] != '\n') i++
                    continue
                }
                char == syntax.quote || char == syntax.nameQuote -> {
                    i++
                    // One line, no escapes (Syntax.quote).
                    while (i < end && text[i] != char && text[i] != '\n') i++
                }
                char == '(' || char == '{' || char == '[' -> open += i
                closerOpener(char) != null -> if (open.isNotEmpty() && text[open.last()] == closerOpener(char)) open.removeAt(open.lastIndex)
            }
            i++
        }
        return open
    }

    /** The start of the nearest line above [lineStart] that isn't blank; null if there is none. */
    private fun previousLine(text: String, lineStart: Int): Int? {
        var end = lineStart - 1
        while (end >= 0) {
            val start = lineStartOf(text, end)
            if (text.substring(start, end).isNotBlank()) return start
            end = start - 1
        }
        return null
    }

    private fun lineStartOf(text: String, at: Int): Int = text.lastIndexOf('\n', at - 1) + 1

    private fun indentOf(text: String, lineStart: Int): String {
        var end = lineStart
        while (end < text.length && (text[end] == ' ' || text[end] == '\t')) end++
        return text.substring(lineStart, end)
    }

    private fun closerOf(opener: Char): Char? = when (opener) {
        '(' -> ')'
        '{' -> '}'
        '[' -> ']'
        else -> null
    }

    private fun closerOpener(closer: Char): Char? = when (closer) {
        ')' -> '('
        '}' -> '{'
        ']' -> '['
        else -> null
    }

    companion object {
        const val UNIT: String = "    "
    }
}
