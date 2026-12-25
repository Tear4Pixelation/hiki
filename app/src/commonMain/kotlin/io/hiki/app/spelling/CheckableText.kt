package io.hiki.app.spelling

import io.hiki.app.editor.EditorLinkKind
import io.hiki.app.editor.EditorLinks
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineStyle
import io.hiki.core.markdown.ParsedBlock
import io.hiki.core.markdown.TextRange

/** How the raw text of a [SpellBlock] is written. */
enum class SpellTextKind {
    /** A block's Markdown, block syntax included. */
    Block,

    /** A table cell's Markdown: each line is a text of its own. */
    Cell,

    /** A title or caption: no Markdown. */
    Plain,
}

/**
 * The plain [text] of a raw Markdown text as the engine reads it, with a map back to raw offsets. Markers, escapes and
 * link targets are gone; what isn't prose (code, math, chips, addresses, …) is a made-up noun ("Dummy0"), so the
 * sentence around it stays whole. Empty for blocks without prose.
 */
class CheckableText private constructor(
    val text: String,
    private val rawStarts: IntArray,
    private val rawEnds: IntArray,
    /** Characters of a made-up noun. */
    private val replaced: BooleanArray,
    /** Whether a link's edge (its bracket or target) lies right before the character. */
    private val linkEdgeBefore: BooleanArray,
) {
    /** [text] without the made-up nouns, which would mislead the language detection. */
    val proseText: String by lazy {
        buildString { for (i in text.indices) append(if (replaced[i]) ' ' else text[i]) }.trim()
    }

    fun rawStartOf(offset: Int): Int = rawStarts[offset]

    fun rawEndOf(offset: Int): Int = rawEnds[offset]

    /** Whether the character at [offset] stands for something that isn't checked. */
    fun isReplaced(offset: Int): Boolean = replaced[offset]

    /**
     * The raw range of `[start, end)`, or null if it has no clean one: it is empty or out of bounds, touches a replaced
     * part, runs over a link's edge, or cuts a character (a surrogate pair, a letter from its accent, a joined emoji).
     */
    fun rawRangeOf(start: Int, end: Int): TextRange? {
        if (start < 0 || end > text.length || start >= end) return null
        if (cutsCharacter(start) || cutsCharacter(end)) return null
        for (i in start until end) {
            if (replaced[i] || (i > start && linkEdgeBefore[i])) return null
        }
        if ((start > 0 && replaced[start - 1]) || (end < text.length && replaced[end])) return null
        return TextRange(rawStarts[start], rawEnds[end - 1])
    }

    /** The characters that start in the raw range `[rawStart, rawEnd)`, as a range of [text]. */
    fun plainRangeOf(rawStart: Int, rawEnd: Int): TextRange {
        var start = 0
        while (start < text.length && rawStarts[start] < rawStart) start++
        var end = start
        while (end < text.length && rawStarts[end] < rawEnd) end++
        return TextRange(start, end)
    }

    private fun cutsCharacter(offset: Int): Boolean {
        if (offset <= 0 || offset >= text.length) return false
        val after = text[offset]
        return (text[offset - 1].isHighSurrogate() && after.isLowSurrogate()) || after.isCombiningMark() ||
            after == ZERO_WIDTH_JOINER || text[offset - 1] == ZERO_WIDTH_JOINER
    }

    private class Builder(private val raw: String) {
        private val text = StringBuilder()
        private val starts = ArrayList<Int>()
        private val ends = ArrayList<Int>()
        private val replaced = ArrayList<Boolean>()
        private val edges = ArrayList<Boolean>()
        private var pendingEdge = false
        private var nounCount = 0

        fun linkEdge() {
            pendingEdge = true
        }

        fun character(offset: Int, shown: Char = raw[offset]) {
            val last = text.length - 1
            if (last >= 0 && !replaced[last] && !pendingEdge && ends[last] == offset) {
                val composed = composedLetter(text[last], shown)
                if (composed != null) {
                    text[last] = composed
                    ends[last] = offset + 1
                    return
                }
            }
            append(shown, offset, offset + 1, isReplaced = false)
        }

        fun noun(range: TextRange) {
            for (character in "Dummy${nounCount++}") append(character, range.start, range.end, isReplaced = true)
        }

        private fun append(character: Char, start: Int, end: Int, isReplaced: Boolean) {
            text.append(character)
            starts += start
            ends += end
            replaced += isReplaced
            edges += pendingEdge
            pendingEdge = false
        }

        fun build() = CheckableText(text.toString(), starts.toIntArray(), ends.toIntArray(), replaced.toBooleanArray(), edges.toBooleanArray())
    }

    companion object {
        fun of(raw: String, kind: SpellTextKind = SpellTextKind.Block): CheckableText {
            val builder = Builder(raw)
            when (kind) {
                SpellTextKind.Block -> builder.appendMarkdown(raw, base = 0)
                SpellTextKind.Plain -> for (i in raw.indices) if (!raw[i].isInvisible()) builder.character(i, raw[i].asSpaceIfBreak())
                SpellTextKind.Cell -> {
                    var lineStart = 0
                    for (line in raw.split('\n')) {
                        if (lineStart > 0) builder.character(lineStart - 1, ' ')
                        builder.appendMarkdown(line, lineStart)
                        lineStart += line.length + 1
                    }
                }
            }
            return builder.build()
        }

        private val REPLACED_STYLES = setOf(InlineStyle.Code, InlineStyle.Formula, InlineStyle.Math, InlineStyle.Mention, InlineStyle.Date, InlineStyle.File)

        private fun Builder.appendMarkdown(raw: String, base: Int) {
            val parsed = InlineParser.parse(raw)
            if (parsed.kind.isFenced || parsed.kind == BlockKind.Divider || parsed.kind.isAtomic) return
            val hidden = BooleanArray(raw.length)
            val linkEdges = BooleanArray(raw.length)
            fun hide(range: TextRange) = hidden.fill(true, range.start, range.end)
            hide(parsed.prefix)
            for (escape in parsed.escapes) hidden[escape] = true
            val nouns = ArrayList<TextRange>()

            fun hideLink(whole: TextRange, label: TextRange) {
                hide(TextRange(whole.start, label.start))
                hide(TextRange(label.end, whole.end))
                linkEdges[whole.start] = true
                linkEdges[label.end] = true
                // The parser reads no escapes inside page links.
                var offset = label.start
                while (offset < label.end - 1) {
                    if (raw[offset] == '\\' && !raw[offset + 1].isLetterOrDigit()) hidden[offset++] = true
                    offset++
                }
            }

            for (span in parsed.spans) {
                when {
                    span.style in REPLACED_STYLES -> nouns += span.raw
                    // A custom label is the user's own words, a default one the target's title.
                    span.style == InlineStyle.PageLink ->
                        if (span.customLabel && !span.content.isEmpty) hideLink(span.raw, span.content) else nouns += span.raw
                    else -> {
                        hide(span.openingMarker)
                        hide(span.closingMarker)
                    }
                }
            }
            for (link in EditorLinks.of(raw)) {
                if (nouns.overlap(link.raw)) continue
                if (link.kind == EditorLinkKind.Bare) nouns += link.raw
                if (link.kind != EditorLinkKind.Web) continue
                val labelEnd = raw.lastIndexOf("](" + link.url, link.raw.end)
                val label = if (labelEnd > link.raw.start) TextRange(link.raw.start + 1, labelEnd) else null
                if (label == null || link.label.isBlank()) nouns += link.raw else hideLink(link.raw, label)
            }
            UncheckedParts.of(raw, isTaken = { range -> nouns.overlap(range) || hidden[range.start] }).forEach { part ->
                if (part.label == null) nouns += part.whole else hideLink(part.whole, part.label)
            }
            nouns.sortBy { it.start }

            var offset = 0
            var nounIndex = 0
            while (offset < raw.length) {
                while (nounIndex < nouns.size && nouns[nounIndex].start < offset) nounIndex++
                val noun = nouns.getOrNull(nounIndex)
                if (noun != null && noun.start == offset) {
                    noun(TextRange(base + noun.start, base + noun.end))
                    offset = noun.end
                    continue
                }
                if (linkEdges[offset]) linkEdge()
                if (!hidden[offset] && !raw[offset].isInvisible()) character(base + offset, raw[offset].asSpaceIfBreak())
                offset++
            }
        }

        private fun List<TextRange>.overlap(range: TextRange): Boolean = any { it.start < range.end && range.start < it.end }

        private fun Char.asSpaceIfBreak(): Char = if (this == '\n' || this == '\r') ' ' else this
    }
}

/** The parts of an inline text which aren't prose and which neither the parser nor [EditorLinks] knows. */
private object UncheckedParts {
    /** [whole] is replaced, or with [label] a link whose label is checked. */
    class Part(val whole: TextRange, val label: TextRange? = null)

    private val IMAGE = Regex("""!\[[^\]\n]*]\([^)\n]*\)""")
    private val PAGE_REFERENCE = Regex("""\[\[[^\[\]\n]*]]""")
    private val OTHER_LINK = Regex("""\[[^\[\]\n]+]\([^()\s]+\)""")

    /** Endings that make "example.com" an address; those which are also words ("at", "it", "so") are left out. */
    private val ADDRESS_ENDINGS = setOf("com", "org", "net", "de", "io", "dev", "eu", "edu", "gov", "uk", "ch", "fr", "nl", "pl", "app", "info")

    fun of(raw: String, isTaken: (TextRange) -> Boolean): List<Part> {
        val parts = ArrayList<Part>()
        fun add(part: Part) {
            if (!isTaken(part.whole) && parts.none { it.whole.start < part.whole.end && part.whole.start < it.whole.end }) parts += part
        }
        if (raw.contains('[')) {
            for (pattern in listOf(IMAGE, PAGE_REFERENCE)) {
                for (match in pattern.findAll(raw)) add(Part(TextRange(match.range.first, match.range.last + 1)))
            }
            for (match in OTHER_LINK.findAll(raw)) {
                val whole = TextRange(match.range.first, match.range.last + 1)
                add(Part(whole, TextRange(whole.start + 1, raw.indexOf("](", whole.start))))
            }
        }
        var tokenStart = 0
        while (tokenStart < raw.length) {
            if (raw[tokenStart].isWhitespace()) {
                tokenStart++
                continue
            }
            var tokenEnd = tokenStart
            while (tokenEnd < raw.length && !raw[tokenEnd].isWhitespace()) tokenEnd++
            partIn(raw, tokenStart, tokenEnd)?.let { add(Part(it)) }
            tokenStart = tokenEnd
        }
        return parts
    }

    /** The address, tag or `@name` in the run without spaces `[start, end)`. */
    private fun partIn(raw: String, start: Int, end: Int): TextRange? {
        val scheme = raw.indexOf("://", start)
        if (scheme in start + 1 until end) {
            var from = scheme
            while (from > start && raw[from - 1].isLetterOrDigit()) from--
            if (from < scheme) return trimmed(raw, from, end)
        }
        val at = raw.indexOf('@', start)
        if (at in start + 1 until end) {
            var from = at
            while (from > start && (raw[from - 1].isLetterOrDigit() || raw[from - 1] in "._%+-")) from--
            val domainEnd = domainEnd(raw, at + 1, end)
            if (from < at && raw.substring(at + 1, domainEnd).contains('.')) return TextRange(from, domainEnd)
        }
        var first = start
        while (first < end && raw[first] in "([{\"'“„‚‘«»*_~") first++
        if (first >= end) return null
        if ((raw[first] == '#' || raw[first] == '@') && raw.getOrNull(first + 1)?.isLetter() == true) {
            var to = first + 1
            while (to < end && (raw[to].isLetterOrDigit() || raw[to].isCombiningMark() || raw[to] in "_-/")) to++
            return TextRange(first, to)
        }
        val domainEnd = domainEnd(raw, first, end)
        val labels = raw.substring(first, domainEnd).split('.')
        if (labels.size < 2 || labels.last() !in ADDRESS_ENDINGS) return null
        return if (raw.getOrNull(domainEnd) == '/') trimmed(raw, first, end) else TextRange(first, domainEnd)
    }

    /** The end of the host name at [start]: letters, digits and hyphens joined by single dots. */
    private fun domainEnd(raw: String, start: Int, end: Int): Int {
        var to = start
        while (to < end) {
            val joins = raw[to] == '.' && to > start && to + 1 < end && raw[to + 1].isLetterOrDigit()
            if (!raw[to].isLetterOrDigit() && raw[to] != '-' && !joins) break
            to++
        }
        return to
    }

    private fun trimmed(raw: String, start: Int, end: Int): TextRange {
        var to = end
        while (to > start + 1 && raw[to - 1] in "?!.,:;*_~'\")]}»“”’") to--
        return TextRange(start, to)
    }
}
