package io.hiki.core.editing

import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineSpan
import io.hiki.core.markdown.InlineStyle
import io.hiki.core.markdown.isAtomic
import io.hiki.core.model.PageId

/** Text plus selection after an edit. With no selection, [selectionStart] == [selectionEnd]. */
data class TextWithSelection(val text: String, val selectionStart: Int, val selectionEnd: Int) {
    init {
        require(selectionStart in 0..selectionEnd && selectionEnd <= text.length) {
            "Invalid selection [$selectionStart, $selectionEnd) for length ${text.length}"
        }
    }
}

enum class InlineFormat(val marker: String, val style: InlineStyle) {
    Bold("**", InlineStyle.Bold),
    Italic("*", InlineStyle.Italic),
    Strikethrough("~~", InlineStyle.Strikethrough),
    Code("`", InlineStyle.Code),
}

object InlineFormatting {
    private const val MARKER_CHARACTERS = "*_~`"

    /**
     * Ctrl+B / Ctrl+I / Ctrl+E.
     *
     * - Selection already formatted with [format] (the span's content is the selection, possibly
     *   separated from it only by other markers, or the selection is the whole span): remove the markers.
     * - Other selection: wrap it, trimming surrounding whitespace so the markers stay valid.
     * - No selection inside an empty marker pair that contains [format]: remove [format]'s markers.
     * - No selection at the end of a [format] span's text (right before its closing marker): the cursor moves past
     *   the closing marker, so what is typed next isn't formatted; at the start of its text, before the opening
     *   marker. Only the cursor moves (the text stays as it is).
     * - No selection otherwise: insert the marker pair and place the cursor between them.
     */
    fun toggle(input: TextWithSelection, format: InlineFormat): TextWithSelection {
        val text = input.text
        val start = input.selectionStart
        val end = input.selectionEnd
        val marker = format.marker

        if (start == end) {
            if (isInsideEmptyPair(text, start, format)) {
                val newText = text.removeRange(start - marker.length, start + marker.length)
                val cursor = start - marker.length
                return TextWithSelection(newText, cursor, cursor)
            }
            exitSpan(text, start, format)?.let { cursor -> return TextWithSelection(text, cursor, cursor) }
            val newText = text.substring(0, start) + marker + marker + text.substring(start)
            val cursor = start + marker.length
            return TextWithSelection(newText, cursor, cursor)
        }

        val enclosingSpan = enclosingSpan(input, format)
        if (enclosingSpan != null) {
            val opening = enclosingSpan.openingMarker
            val closing = enclosingSpan.closingMarker
            val newText = text.substring(0, opening.start) +
                text.substring(opening.end, closing.start) +
                text.substring(closing.end)
            val newStart = if (start >= opening.end) start - opening.length else opening.start
            val newEnd = if (end <= closing.start) end - opening.length else closing.start - opening.length
            return TextWithSelection(newText, newStart, newEnd)
        }

        var wrapStart = start
        var wrapEnd = end
        while (wrapStart < wrapEnd && text[wrapStart].isWhitespace()) wrapStart++
        while (wrapEnd > wrapStart && text[wrapEnd - 1].isWhitespace()) wrapEnd--
        if (wrapStart == wrapEnd) return input
        val newText = text.substring(0, wrapStart) + marker + text.substring(wrapStart, wrapEnd) + marker +
            text.substring(wrapEnd)
        return TextWithSelection(newText, wrapStart + marker.length, wrapEnd + marker.length)
    }

    /**
     * Where the cursor at [offset] goes to leave a non-empty [format] span it stands at the edge of: past the closing
     * marker from the end of the span's text, before the opening marker from its start; null elsewhere. Only other
     * spans' markers may stand between the cursor and the edge (`***both|***`: the italic span around the bold one).
     * Of several such spans of the style the innermost wins (the cursor leaves one level per press).
     */
    private fun exitSpan(text: String, offset: Int, format: InlineFormat): Int? {
        val spans = InlineParser.parse(text).spans.filter { it.style == format.style && it.content.start < it.content.end }
        fun onlyMarkers(from: Int, to: Int) = from <= to && (from until to).all { text[it] in MARKER_CHARACTERS }
        spans.filter { offset > it.content.start && onlyMarkers(offset, it.content.end) }
            .minByOrNull { it.raw.end - it.raw.start }?.let { return it.raw.end }
        spans.filter { offset < it.content.end && onlyMarkers(it.content.start, offset) }
            .minByOrNull { it.raw.end - it.raw.start }?.let { return it.raw.start }
        return null
    }

    /**
     * True if the cursor at [offset] sits in an empty marker pair that contains [format]: the same run of
     * marker characters on both sides, and that run includes [format]'s marker. `*` runs combine formats:
     * 1 = italic, 2 = bold, 3 = bold + italic. So Ctrl+I in `**|**` (empty bold) adds italic instead of
     * deleting the bold pair, and Ctrl+I in `***|***` removes only the italic marker.
     */
    private fun isInsideEmptyPair(text: String, offset: Int, format: InlineFormat): Boolean {
        val markerCharacter = format.marker[0]
        var runBefore = 0
        while (offset - runBefore > 0 && text[offset - runBefore - 1] == markerCharacter) runBefore++
        var runAfter = 0
        while (offset + runAfter < text.length && text[offset + runAfter] == markerCharacter) runAfter++
        if (runBefore != runAfter) return false
        return when (format) {
            InlineFormat.Bold -> runBefore == 2 || runBefore == 3
            InlineFormat.Italic -> runBefore == 1 || runBefore == 3
            InlineFormat.Strikethrough -> runBefore == 2
            InlineFormat.Code -> runBefore == 1
        }
    }

    // Ported from Protiki (formatting bar, commit a32bce9).

    /**
     * Whether [format] is applied to the whole selection: what the formatting bar shows as "on".
     * With no selection: whether the cursor is inside such a span.
     */
    fun isApplied(input: TextWithSelection, format: InlineFormat): Boolean {
        if (input.selectionStart == input.selectionEnd) {
            val cursor = input.selectionStart
            return InlineParser.parse(input.text).spans.any { span ->
                span.style == format.style && span.content.start <= cursor && cursor <= span.content.end
            }
        }
        // Same rule as [toggle], so pressing a button that shows "on" removes the format.
        return enclosingSpan(input, format) != null
    }

    /** The page link the selection (or cursor) is inside, if any. */
    fun enclosingLink(input: TextWithSelection): InlineSpan? =
        InlineParser.parse(input.text).spans.lastOrNull { span ->
            span.style == InlineStyle.PageLink && span.raw.start <= input.selectionStart && input.selectionEnd <= span.raw.end
        }

    /**
     * Links the selection to [pageId]: the selected text becomes the link label. Surrounding
     * whitespace stays outside the link (as in [toggle]); with nothing but whitespace selected,
     * [fallbackLabel] is used.
     * If the selection is inside an existing link, that link is retargeted and keeps its label.
     * The resulting link is selected.
     */
    fun link(input: TextWithSelection, pageId: PageId, fallbackLabel: String): TextWithSelection {
        val existing = enclosingLink(input)
        val (replaceStart, replaceEnd, label) = if (existing != null) {
            Triple(existing.raw.start, existing.raw.end, unescapeLabel(input.text.substring(existing.content.start, existing.content.end)))
        } else {
            var trimmedStart = input.selectionStart
            var trimmedEnd = input.selectionEnd
            while (trimmedStart < trimmedEnd && input.text[trimmedStart].isWhitespace()) trimmedStart++
            while (trimmedEnd > trimmedStart && input.text[trimmedEnd - 1].isWhitespace()) trimmedEnd--
            if (trimmedStart == trimmedEnd) {
                Triple(input.selectionStart, input.selectionEnd, fallbackLabel)
            } else {
                Triple(trimmedStart, trimmedEnd, input.text.substring(trimmedStart, trimmedEnd))
            }
        }
        val markdown = InlineParser.pageLink(label, pageId)
        val newText = input.text.substring(0, replaceStart) + markdown + input.text.substring(replaceEnd)
        return TextWithSelection(newText, replaceStart, replaceStart + markdown.length)
    }

    /** Replaces the link around the selection with its label, which is then selected. */
    fun unlink(input: TextWithSelection): TextWithSelection {
        val existing = enclosingLink(input) ?: return input
        val label = unescapeLabel(input.text.substring(existing.content.start, existing.content.end))
        val newText = input.text.substring(0, existing.raw.start) + label + input.text.substring(existing.raw.end)
        return TextWithSelection(newText, existing.raw.start, existing.raw.start + label.length)
    }

    /**
     * Clear formatting: removes the markers of every bold, italic, strikethrough and code span that
     * overlaps the selection (the whole span, also the part outside the selection). Page links, inline formulas and
     * inline math stay.
     */
    fun clear(input: TextWithSelection): TextWithSelection {
        val start = input.selectionStart
        val end = input.selectionEnd
        val markers = InlineParser.parse(input.text).spans
            .filter { span -> span.style != InlineStyle.PageLink && !span.style.isAtomic && span.content.start < end && start < span.content.end }
            .flatMap { span -> listOf(span.openingMarker, span.closingMarker) }
            .sortedBy { it.start }
        if (markers.isEmpty()) return input
        val newText = StringBuilder()
        var copiedUpTo = 0
        for (marker in markers) {
            newText.append(input.text, copiedUpTo, marker.start)
            copiedUpTo = marker.end
        }
        newText.append(input.text, copiedUpTo, input.text.length)
        fun mapped(offset: Int): Int = offset - markers.sumOf { marker ->
            when {
                marker.end <= offset -> marker.length
                marker.start < offset -> offset - marker.start
                else -> 0
            }
        }
        return TextWithSelection(newText.toString(), mapped(start), mapped(end))
    }

    private fun enclosingSpan(input: TextWithSelection, format: InlineFormat): InlineSpan? {
        val text = input.text
        val start = input.selectionStart
        val end = input.selectionEnd
        return InlineParser.parse(text).spans
            .filter { it.style == format.style }
            .lastOrNull { span ->
                val selectsWholeSpan = span.raw.start == start && span.raw.end == end
                val wrapsSelection = span.content.start <= start && end <= span.content.end &&
                    text.substring(span.content.start, start).all { it in MARKER_CHARACTERS } &&
                    text.substring(end, span.content.end).all { it in MARKER_CHARACTERS }
                selectsWholeSpan || wrapsSelection
            }
    }

    private fun unescapeLabel(raw: String): String = buildString {
        var index = 0
        while (index < raw.length) {
            if (raw[index] == '\\' && index + 1 < raw.length) index++
            append(raw[index])
            index++
        }
    }
}
