package io.hiki.app.editor

import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineStyle

/**
 * Settings → Editing → Smart quotes: a straight `"` or `'` typed at [offset] of [text] (the block's text after the
 * keystroke, the quote at [offset]) becomes “ ” or ‘ ’. Opening after the start of the text, whitespace or an opening
 * bracket or dash; closing (and the apostrophe, as in “don’t”) after anything else. Null where Markdown or code needs
 * the straight quote: inside a code span, an inline formula or a page link (also while their markers are still
 * unclosed), and after a backslash.
 */
object SmartQuotes {
    private const val OPENING_CONTEXT = "([{<—–-/"

    fun replacementFor(text: String, offset: Int): Char? {
        if (offset !in text.indices) return null
        val quote = text[offset]
        if (quote != '"' && quote != '\'') return null
        val before = text.substring(0, offset)
        if (before.endsWith('\\')) return null
        if (isInsideOpaqueSyntax(text, offset)) return null
        val previous = before.lastOrNull()
        val opening = previous == null || previous.isWhitespace() || previous in OPENING_CONTEXT || previous == '“' || previous == '‘'
        return when (quote) {
            '"' -> if (opening) '“' else '”'
            else -> if (opening) '‘' else '’'
        }
    }

    /**
     * "and dashes": the `-` typed at [offset] after another `-` makes the pair an en dash (–). Never at the start of a
     * line, where `- ` is a list item and `---` a divider, nor in code, formulas or links.
     */
    fun isDash(text: String, offset: Int): Boolean {
        if (offset !in text.indices || offset < 1 || text[offset] != '-' || text[offset - 1] != '-') return false
        val lineStart = text.lastIndexOf('\n', offset - 1) + 1
        if (text.substring(lineStart, offset - 1).isBlank()) return false
        if (offset >= 2 && text[offset - 2] == '\\') return false
        return !isInsideOpaqueSyntax(text, offset - 1)
    }

    /** True inside a closed code span, formula or page link, or after an unclosed `` ` `` or `{=` or `](`. */
    internal fun isInsideOpaqueSyntax(text: String, offset: Int): Boolean {
        val parsed = InlineParser.parse(text)
        val opaque = parsed.spans.filter { it.style == InlineStyle.Code || it.style == InlineStyle.Formula || it.style == InlineStyle.PageLink }
        if (opaque.any { offset in it.raw }) return true
        // Unclosed markers before the quote, outside every closed opaque span: still being typed.
        val outside = StringBuilder()
        var index = 0
        for (span in opaque.sortedBy { it.raw.start }) {
            if (span.raw.start >= offset) break
            if (span.raw.start > index) outside.append(text, index, span.raw.start)
            index = maxOf(index, span.raw.end)
        }
        if (index < offset) outside.append(text, index, offset)
        val visible = outside.toString()
        if (visible.count { it == '`' } % 2 == 1) return true
        val formulaOpen = visible.lastIndexOf(InlineParser.FORMULA_OPEN)
        if (formulaOpen >= 0 && visible.indexOf('}', formulaOpen) < 0) return true
        val linkTarget = visible.lastIndexOf("](")
        return linkTarget >= 0 && visible.indexOf(')', linkTarget) < 0
    }
}
