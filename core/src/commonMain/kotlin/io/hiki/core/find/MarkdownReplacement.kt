package io.hiki.core.find

import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineStyle
import io.hiki.core.markdown.TextRange

/**
 * Writes one replacement into a unit's source (docs/ui-find-replace.md §6.1, §3.1, §5.4): the match's raw range is
 * replaced so the formatting around it survives; across runs the replacement takes the formatting of the match's first
 * character. The replacement reads as typed: Markdown markers in it are escaped, a `$` in inline math becomes `\$`, and
 * a line break stays one only where the unit has lines (code and math blocks, quotes' soft breaks), else a space.
 */
object MarkdownReplacement {
    /** [unit]'s source with the unit range [range] replaced by [replacement] (already expanded). */
    fun apply(unit: FindUnit, range: TextRange, replacement: String): String {
        val raw = unit.rawRangeOf(range)
        val source = unit.source
        val normalized = replacement.replace("\r\n", "\n").replace('\r', '\n')
        return when (unit.kind) {
            FindUnitKind.PlainText -> source.replaceRange(raw.start, raw.end, normalized.map { if (it.isISOControl()) ' ' else it }.joinToString(""))
            FindUnitKind.CodeBlock, FindUnitKind.MathBlock -> source.replaceRange(raw.start, raw.end, normalized)
            FindUnitKind.Markdown -> {
                val isMath = unit.segmentOf(range)?.isMath == true
                // A table cell's lines render one by one: the match is in one line, written as a text of its own.
                val isCell = unit.key is FindUnitKey.TableCell
                val lineStart = if (isCell && raw.start > 0) source.lastIndexOf('\n', raw.start - 1) + 1 else 0
                val lineEnd = if (isCell) source.indexOf('\n', raw.end).let { if (it < 0) source.length else it } else source.length
                val line = source.substring(lineStart, lineEnd)
                val written = replaceInline(line, raw.start - lineStart, raw.end - lineStart, normalized, unit.multiline, isMath)
                source.substring(0, lineStart) + written + source.substring(lineEnd)
            }
        }
    }

    private val FORMATTING = setOf(InlineStyle.Bold, InlineStyle.Italic, InlineStyle.Strikethrough, InlineStyle.Code)

    /** Replaces `[start, end)` of the inline text [line] (one block's text or one cell line). */
    internal fun replaceInline(line: String, start: Int, end: Int, replacement: String, multiline: Boolean, inMath: Boolean): String {
        val parsed = InlineParser.parse(line)
        if (inMath) {
            // Inside the LaTeX: literal, except that a `$` must not end the formula and it has no lines (§3.1).
            val latex = replacement.replace('\n', ' ').replace("$", "\\$")
            return line.substring(0, start) + latex + line.substring(end)
        }
        // A backslash escaping the first character goes with it (else it would escape the replacement).
        val from = if (start - 1 in parsed.escapes) start - 1 else start
        val inCode = parsed.spans.any { span ->
            span.style == InlineStyle.Code && start >= span.content.start && (start < span.content.end || (start == end && start == span.content.end))
        }
        val withBreaks = if (multiline) replacement else replacement.replace('\n', ' ')
        val text = if (inCode) withBreaks.replace('\n', ' ') else escape(withBreaks, atLineStart = from == parsed.prefix.end || (from > 0 && line[from - 1] == '\n'))
        if (start == end) return line.substring(0, from) + text + line.substring(from)

        val deleted = BooleanArray(line.length)
        for (offset in from until end) deleted[offset] = true
        val movedClosings = ArrayList<TextRange>()
        val movedOpenings = ArrayList<TextRange>()
        fun delete(range: TextRange) {
            for (offset in range.start until range.end) deleted[offset] = true
        }
        for (span in parsed.spans) {
            if (span.style !in FORMATTING) continue
            val contentStart = span.content.start
            val contentEnd = span.content.end
            val coversFirst = contentStart <= start && start < contentEnd
            val startsInside = start < contentStart && contentStart < end
            when {
                coversFirst && contentEnd <= end -> {
                    if (text.isEmpty() && contentStart == start) {
                        // Nothing would be left inside the run: it goes.
                        delete(span.openingMarker)
                        delete(span.closingMarker)
                    } else {
                        // The run the first character is in now ends after the replacement.
                        delete(span.closingMarker)
                        movedClosings.add(span.closingMarker)
                    }
                }
                startsInside && contentEnd <= end -> {
                    // Wholly inside the match: it disappears.
                    delete(span.openingMarker)
                    delete(span.closingMarker)
                }
                startsInside -> {
                    // Started inside and goes on: it now starts after the replacement.
                    delete(span.openingMarker)
                    movedOpenings.add(span.openingMarker)
                }
            }
        }
        val result = StringBuilder(line.length + text.length)
        for (offset in 0..line.length) {
            if (offset == from) {
                result.append(text)
                movedClosings.sortedBy { it.start }.forEach { result.append(line, it.start, it.end) }
                movedOpenings.sortedBy { it.start }.forEach { result.append(line, it.start, it.end) }
            }
            if (offset < line.length && !deleted[offset]) result.append(line[offset])
        }
        return result.toString()
    }

    /** Characters that would start inline syntax (InlineParser): escaped so the replacement reads as typed. */
    private const val INLINE_SPECIAL = "\\*_~`[]$"

    /**
     * [text] escaped for inline Markdown: inline markers always, `{=` (a formula), and at the start of a line what would
     * make it another kind of block (`#`, `>`, `-`, `+`, `1.`).
     */
    internal fun escape(text: String, atLineStart: Boolean): String {
        val result = StringBuilder(text.length + 8)
        var lineStart = atLineStart
        for (index in text.indices) {
            val character = text[index]
            if (lineStart) {
                if (character == '#' || character == '>' || character == '-' || character == '+') {
                    result.append('\\')
                } else if (character.isDigit()) {
                    var digitsEnd = index
                    while (digitsEnd < text.length && text[digitsEnd].isDigit()) digitsEnd++
                    if (text.getOrNull(digitsEnd) == '.') {
                        result.append(text, index, digitsEnd).append("\\.")
                        appendRest(text, digitsEnd + 1, result)
                        return result.toString()
                    }
                }
            }
            lineStart = character == '\n'
            if (character in INLINE_SPECIAL || (character == '{' && text.getOrNull(index + 1) == '=')) result.append('\\')
            result.append(character)
        }
        return result.toString()
    }

    private fun appendRest(text: String, from: Int, into: StringBuilder) {
        if (from < text.length) into.append(escape(text.substring(from), atLineStart = false))
    }
}
