package io.hiki.core.markdown

import io.hiki.core.model.PageId

/** A style range in display coordinates. [brokenLink] is set for links to unknown or deleted pages. */
data class DisplaySpan(
    val style: InlineStyle,
    val range: TextRange,
    val linkTarget: PageId? = null,
    val brokenLink: Boolean = false,
)

/**
 * The text of an inactive block as shown to the user: markers, escapes and the block prefix hidden,
 * page links replaced by the current page title.
 *
 * Offsets map in both directions so a click on the display text can place the cursor in the raw text.
 */
class DisplayText internal constructor(
    val text: String,
    val kind: BlockKind,
    val spans: List<DisplaySpan>,
    private val rawPrefixEnd: Int,
    /** Raw offset just before display character `i`. */
    private val rawStartOfDisplayChar: IntArray,
    /** Raw offset just after display character `i`. */
    private val rawEndOfDisplayChar: IntArray,
) {
    /**
     * Raw offset for a cursor at [displayOffset].
     *
     * The cursor sticks to the character on its left ("inherit from the left", like word processors):
     * after the last character of a bold word it lands inside the closing marker, so typing continues bold.
     * At offset 0 it lands before the first visible character. With nothing visible (an empty block, a divider, an
     * empty code block) it lands after the prefix, where the content starts.
     */
    fun displayToRaw(displayOffset: Int): Int {
        val clamped = displayOffset.coerceIn(0, text.length)
        if (text.isEmpty()) return rawPrefixEnd
        return if (clamped == 0) rawStartOfDisplayChar[0] else rawEndOfDisplayChar[clamped - 1]
    }

    /** Raw offset where display character [displayIndex] starts (find & replace maps matches back, docs/ui-find-replace.md §6.1). */
    fun rawStartOf(displayIndex: Int): Int = rawStartOfDisplayChar[displayIndex]

    /** Raw offset just after display character [displayIndex] (a link title's last character: the link's end). */
    fun rawEndOf(displayIndex: Int): Int = rawEndOfDisplayChar[displayIndex]

    /** Display offset for a raw cursor position: the number of visible characters that start before it. */
    fun rawToDisplay(rawOffset: Int): Int = countStartingBefore(rawStartOfDisplayChar, rawOffset)
}

/** Number of entries in the ascending [rawStarts] that are below [rawOffset] (binary search). */
private fun countStartingBefore(rawStarts: IntArray, rawOffset: Int): Int {
    var low = 0
    var high = rawStarts.size
    while (low < high) {
        val middle = (low + high) / 2
        if (rawStarts[middle] < rawOffset) low = middle + 1 else high = middle
    }
    return low
}

/** Inline formulas and inline math: shown as one unit (chip, rendered formula) over their raw text, markers included. */
val InlineStyle.isAtomic: Boolean get() = this == InlineStyle.Formula || this == InlineStyle.Math || this == InlineStyle.Mention || this == InlineStyle.Date || this == InlineStyle.File

object DisplayProjection {
    /**
     * Builds the display form of [parsed]. [pageTitle] returns the current title of a page,
     * or null if the page is unknown or deleted.
     */
    fun project(parsed: ParsedBlock, pageTitle: (PageId) -> String?): DisplayText = project(parsed, keepCodeMarkers = false, pageTitle)

    /**
     * [project], where with [keepCodeMarkers] inline code keeps its backticks in the display text and its [DisplaySpan]
     * covers them (the editor draws them as invisible padding inside the code's background, docs/editor.md §1).
     */
    fun project(parsed: ParsedBlock, keepCodeMarkers: Boolean, pageTitle: (PageId) -> String?): DisplayText {
        val raw = parsed.text
        val hidden = BooleanArray(raw.length)
        for (offset in parsed.prefix.start until parsed.prefix.end) hidden[offset] = true
        for (offset in parsed.suffix.start until parsed.suffix.end) hidden[offset] = true
        for (escape in parsed.escapes) hidden[escape] = true

        val linkSpans = parsed.spans.filter { it.style == InlineStyle.PageLink }
        for (span in parsed.spans) {
            // A link shows its title; an inline formula or math stays as written (the editor draws its chip or the
            // rendered formula over it, D9 and docs/editor.md "Math").
            if (span.style == InlineStyle.PageLink || span.style.isAtomic) continue
            if (keepCodeMarkers && span.style == InlineStyle.Code) continue
            for (offset in span.openingMarker.start until span.openingMarker.end) hidden[offset] = true
            for (offset in span.closingMarker.start until span.closingMarker.end) hidden[offset] = true
        }

        val display = StringBuilder()
        val rawStarts = IntArrayBuilder()
        val rawEnds = IntArrayBuilder()
        val linkDisplayRanges = HashMap<InlineSpan, TextRange>()
        val linkBroken = HashMap<InlineSpan, Boolean>()

        var rawIndex = 0
        var linkCursor = 0
        while (rawIndex < raw.length) {
            val link = linkSpans.getOrNull(linkCursor)
            if (link != null && link.raw.start == rawIndex) {
                val title = link.linkTarget?.let(pageTitle)
                val label = link.content
                // A custom label is shown as written (docs/links.md §1.3); a default one is the target's current title.
                val shown = title?.takeUnless { link.customLabel } ?: unescapeLabel(raw.substring(label.start, label.end))
                val displayStart = display.length
                for (titleIndex in shown.indices) {
                    display.append(shown[titleIndex])
                    rawStarts.add(label.start + minOf(titleIndex, label.length))
                    val isLast = titleIndex == shown.lastIndex
                    rawEnds.add(if (isLast) link.raw.end else label.start + minOf(titleIndex + 1, label.length))
                }
                linkDisplayRanges[link] = TextRange(displayStart, display.length)
                linkBroken[link] = title == null
                rawIndex = link.raw.end
                linkCursor++
                continue
            }
            if (!hidden[rawIndex]) {
                display.append(raw[rawIndex])
                rawStarts.add(rawIndex)
                rawEnds.add(rawIndex + 1)
            }
            rawIndex++
        }

        val rawStartArray = rawStarts.toArray()
        val displaySpans = parsed.spans.mapNotNull { span ->
            if (span.style == InlineStyle.PageLink) {
                val range = linkDisplayRanges[span] ?: return@mapNotNull null
                DisplaySpan(span.style, range, span.linkTarget, brokenLink = linkBroken[span] == true)
            } else if (span.style.isAtomic || (keepCodeMarkers && span.style == InlineStyle.Code)) {
                // The whole `{= … }` or `$…$`, markers included: the chip or rendered formula replaces all of it.
                DisplaySpan(span.style, TextRange(countStartingBefore(rawStartArray, span.raw.start), countStartingBefore(rawStartArray, span.raw.end)))
            } else {
                val start = countStartingBefore(rawStartArray, span.content.start)
                val end = countStartingBefore(rawStartArray, span.content.end)
                if (end > start) DisplaySpan(span.style, TextRange(start, end)) else null
            }
        }
        return DisplayText(
            text = display.toString(),
            kind = parsed.kind,
            spans = displaySpans,
            rawPrefixEnd = parsed.prefix.end,
            rawStartOfDisplayChar = rawStartArray,
            rawEndOfDisplayChar = rawEnds.toArray(),
        )
    }

    private fun unescapeLabel(label: String): String = buildString {
        var index = 0
        while (index < label.length) {
            if (label[index] == '\\' && index + 1 < label.length) index++
            append(label[index])
            index++
        }
    }
}

private class IntArrayBuilder {
    private var values = IntArray(16)
    private var size = 0

    fun add(value: Int) {
        if (size == values.size) values = values.copyOf(size * 2)
        values[size++] = value
    }

    fun toArray(): IntArray = values.copyOf(size)
}
