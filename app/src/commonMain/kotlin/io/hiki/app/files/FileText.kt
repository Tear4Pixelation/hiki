package io.hiki.app.files

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import io.hiki.core.markdown.CodeHighlighting
import io.hiki.core.markdown.CodeToken
import io.hiki.core.markdown.CodeTokenKind
import io.hiki.core.markdown.LatexHighlighting
import kotlinx.coroutines.yield

/**
 * A text file cut into the rows the preview draws ([FileViewer]'s lazy list): [text] with its tabs as spaces, one row
 * per line, a very long line over several rows (only the first carries the line's number).
 */
internal class FileText private constructor(
    val text: String,
    private val rowStarts: IntArray,
    private val rowEnds: IntArray,
    private val rowNumbers: IntArray,
    val lineCount: Int,
    /** The columns of the widest row (wide characters count twice): the width of the text when it doesn't wrap. */
    val widestRow: Int,
) {
    val rowCount: Int get() = rowStarts.size

    /** The line's number in the first row of a line, null in the rows that go on. */
    fun numberOf(row: Int): Int? = rowNumbers[row].takeIf { it > 0 }

    /** Row [row] coloured by [tokens] ([highlight]'s, sorted; empty: plain). */
    fun row(row: Int, tokens: List<CodeToken>, colors: Map<CodeTokenKind, Color>): AnnotatedString {
        val start = rowStarts[row]
        val end = rowEnds[row]
        if (tokens.isEmpty()) return AnnotatedString(text.substring(start, end))
        return buildAnnotatedString {
            append(text.substring(start, end))
            var index = firstTokenEndingAfter(tokens, start)
            while (index < tokens.size && tokens[index].start < end) {
                val token = tokens[index]
                colors[token.kind]?.let { color -> addStyle(SpanStyle(color = color), maxOf(token.start, start) - start, minOf(token.end, end) - start) }
                index++
            }
        }
    }

    private fun firstTokenEndingAfter(tokens: List<CodeToken>, offset: Int): Int {
        var low = 0
        var high = tokens.size
        while (low < high) {
            val middle = (low + high) / 2
            if (tokens[middle].end <= offset) low = middle + 1 else high = middle
        }
        return low
    }

    companion object {
        /** A line longer than this goes on in another row: one text layout stays small. */
        const val MAX_ROW: Int = 2_000

        private const val TAB = "    "

        fun of(source: String): FileText {
            val text = source.replace("\t", TAB)
            val starts = IntList()
            val ends = IntList()
            val numbers = IntList()
            var lineStart = 0
            var number = 0
            var widest = 0
            while (lineStart <= text.length) {
                val lineEnd = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
                // The line break that ends a file isn't a line of its own.
                if (lineStart == text.length && number > 0) break
                number++
                var rowStart = lineStart
                do {
                    var rowEnd = minOf(rowStart + MAX_ROW, lineEnd)
                    if (rowEnd < lineEnd && text[rowEnd - 1].isHighSurrogate()) rowEnd--
                    starts.add(rowStart)
                    ends.add(rowEnd)
                    numbers.add(if (rowStart == lineStart) number else 0)
                    widest = maxOf(widest, columnsIn(text, rowStart, rowEnd))
                    rowStart = rowEnd
                } while (rowStart < lineEnd)
                lineStart = lineEnd + 1
            }
            return FileText(text, starts.toArray(), ends.toArray(), numbers.toArray(), number, widest)
        }

        private fun columnsIn(text: String, start: Int, end: Int): Int {
            var columns = 0
            for (index in start until end) columns += if (text[index] >= '\u1100' && !text[index].isLowSurrogate()) 2 else 1
            return columns
        }

        /**
         * [text]'s tokens in [language], also when it is longer than [CodeHighlighting.MAX_LENGTH]: a long text goes
         * through the highlighter in windows that are cut at a line start no token reaches over (in markup: also not
         * inside a tag), so each window starts where a whole-file scan would be between tokens too. Languages whose
         * colours depend on more than that (CSS: the braces around; LaTeX), and a text without such a line start, stay
         * plain: null.
         */
        suspend fun highlight(text: String, language: String): List<CodeToken>? {
            if (text.length <= CodeHighlighting.MAX_LENGTH) return CodeHighlighting.tokens(language, text)
            val name = language.lowercase()
            if (name in setOf("css", "scss", "less") || LatexHighlighting.isLatex(name)) return null
            val isMarkup = name in setOf("html", "htm", "xml", "svg", "xhtml", "vue")
            val tokens = ArrayList<CodeToken>()
            var base = 0
            while (base < text.length) {
                yield()
                val windowEnd = minOf(base + CodeHighlighting.MAX_LENGTH, text.length)
                val found = CodeHighlighting.tokens(name, text.substring(base, windowEnd))
                val cut = if (windowEnd == text.length) windowEnd else safeCut(text, base, windowEnd, found, isMarkup) ?: return null
                for (token in found) {
                    if (token.start + base >= cut) break
                    tokens += CodeToken(token.kind, token.start + base, token.end + base)
                }
                base = cut
            }
            return tokens
        }

        /** The last line start in `(base, windowEnd)` where the next window can begin, or null. */
        private fun safeCut(text: String, base: Int, windowEnd: Int, tokens: List<CodeToken>, isMarkup: Boolean): Int? {
            var tokenIndex = tokens.lastIndex
            var lineBreak = text.lastIndexOf('\n', windowEnd - 1)
            while (lineBreak >= base) {
                val lineStart = lineBreak + 1
                while (tokenIndex >= 0 && tokens[tokenIndex].start + base >= lineStart) tokenIndex--
                val insideToken = tokenIndex >= 0 && tokens[tokenIndex].end + base > lineStart
                if (!insideToken && lineStart < windowEnd && (!isMarkup || endsTag(text, base, lineBreak))) return lineStart
                lineBreak = text.lastIndexOf('\n', lineBreak - 1)
                if (lineBreak < base) break
            }
            return null
        }

        private fun endsTag(text: String, base: Int, lineBreak: Int): Boolean {
            var index = lineBreak
            while (index >= base && text[index].isWhitespace()) index--
            return index >= base && text[index] == '>'
        }
    }
}

/** A growing `IntArray`: a large file has many lines. */
private class IntList {
    private var values = IntArray(64)
    private var size = 0

    fun add(value: Int) {
        if (size == values.size) values = values.copyOf(size * 2)
        values[size++] = value
    }

    fun toArray(): IntArray = values.copyOf(size)
}
