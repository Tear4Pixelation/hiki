package io.hiki.core.editing

import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.TextRange

/**
 * The LaTeX body of a math block while it is edited (docs/ui-math.md, "Math blocks"): the field shows only the body, its
 * `$$` fences are hidden and stay as they are stored (`$$⏎…⏎$$`, or `$$…$$` on one line).
 */
object MathBlockBody {
    /**
     * The raw range of the body the editor shows of a math block's [text] (its container prefix and fences hidden), or
     * null when nothing is hidden: not a math block, or an opening `$$` still being typed (no line break yet).
     */
    fun rangeOf(text: String): TextRange? {
        if (!text.contains(BlockSyntax.MATH_FENCE)) return null
        val syntax = BlockSyntax.of(text)
        if (syntax.kind != BlockKind.MathBlock) return null
        if (!syntax.isSingleLineMathBlock && !syntax.marker.endsWith('\n')) return null
        return TextRange(syntax.prefixEnd, syntax.suffixStart)
    }

    /** A math block's text after [normalize], with the field's selection mapped onto it. */
    data class Normalized(val text: String, val selectionStart: Int, val selectionEnd: Int)

    /**
     * Keeps an edit of a math block's body a math block. [before] is the block's text before the edit (its body range
     * [rangeOf]), [after] the text after it, with its fences unchanged. Null when there is nothing to change:
     * - `$$` in the body is a fence, never LaTeX: it is dropped (a `$$` typed or pasted is not doubled). A `$$` alone on
     *   its line goes with that line, so a pasted `$$⏎x⏎$$` leaves just `x`.
     * - A one-line block (`$$x$$`) whose body gets a line break or becomes blank is rewritten in the fenced form, which
     *   holds both (`$$$$` or `$$a⏎b$$` would not be a math block any more).
     */
    fun normalize(before: String, after: String, selectionStart: Int, selectionEnd: Int): Normalized? {
        val bodyRange = rangeOf(before) ?: return null
        val prefix = before.substring(0, bodyRange.start)
        val suffix = before.substring(bodyRange.end)
        if (after.length < prefix.length + suffix.length || !after.startsWith(prefix) || !after.endsWith(suffix)) return null
        val body = after.substring(prefix.length, after.length - suffix.length)
        val removed = fenceRanges(body)
        val cleaned = removeRanges(body, removed)
        val singleLine = BlockSyntax.of(before).isSingleLineMathBlock
        val expand = singleLine && (cleaned.isBlank() || cleaned.contains('\n'))
        if (removed.isEmpty() && !expand) return null

        fun mapOffset(offset: Int): Int {
            val inBody = (offset - prefix.length).coerceIn(0, body.length)
            var mapped = inBody
            for (range in removed) {
                if (inBody >= range.end) mapped -= range.end - range.start
                else if (inBody > range.start) mapped -= inBody - range.start
            }
            return prefix.length + (if (expand) 1 else 0) + mapped
        }
        val text = if (expand) prefix + "\n" + cleaned + "\n" + suffix else prefix + cleaned + suffix
        return Normalized(text, mapOffset(selectionStart), mapOffset(selectionEnd))
    }

    /**
     * Typing after an opening `$$` starts the math block, as Enter does (ui-math.md, "Inserting"): [before] is exactly
     * `$$` (after its container prefix), [after] is it with the typed text behind; the result is the fenced form
     * `$$⏎<typed>⏎$$` with the caret after the typed text, so the `$$` hides at once. Null for anything else: a line
     * break (Enter opens the fences itself), a third `$`, or a blank (a paragraph may still start with `$$ `).
     */
    fun openByTyping(before: String, after: String): Normalized? {
        val syntax = BlockSyntax.of(before)
        if (syntax.kind != BlockKind.MathBlock || syntax.isSingleLineMathBlock) return null
        val opening = before.substring(0, syntax.containerPrefixLength) + BlockSyntax.MATH_FENCE
        if (before != opening || after.length <= opening.length || !after.startsWith(opening)) return null
        val typed = after.substring(opening.length)
        if (typed.contains('\n') || typed.startsWith('$') || typed.isBlank()) return null
        val caret = opening.length + 1 + typed.length
        return Normalized(opening + "\n" + typed + "\n" + BlockSyntax.MATH_FENCE, caret, caret)
    }

    /** The ranges of [body] that are `$$` fences ([normalize]), sorted and merged. */
    private fun fenceRanges(body: String): List<TextRange> {
        val ranges = mutableListOf<TextRange>()
        var searchFrom = 0
        while (true) {
            val fence = body.indexOf(BlockSyntax.MATH_FENCE, searchFrom)
            if (fence < 0) break
            searchFrom = fence + BlockSyntax.MATH_FENCE.length
            val lineStart = body.lastIndexOf('\n', fence - 1) + 1
            val lineEnd = body.indexOf('\n', fence).let { if (it < 0) body.length else it }
            val aloneOnItsLine = body.substring(lineStart, lineEnd).trim() == BlockSyntax.MATH_FENCE
            ranges += when {
                !aloneOnItsLine -> TextRange(fence, fence + BlockSyntax.MATH_FENCE.length)
                // The line with the line break after it, or for the last line the one before it.
                lineEnd < body.length -> TextRange(lineStart, lineEnd + 1)
                lineStart > 0 -> TextRange(lineStart - 1, lineEnd)
                else -> TextRange(lineStart, lineEnd)
            }
        }
        val merged = mutableListOf<TextRange>()
        for (range in ranges.sortedBy { it.start }) {
            val last = merged.lastOrNull()
            if (last != null && range.start <= last.end) merged[merged.lastIndex] = TextRange(last.start, maxOf(last.end, range.end)) else merged += range
        }
        return merged
    }

    private fun removeRanges(body: String, ranges: List<TextRange>): String {
        val kept = StringBuilder(body)
        for (range in ranges.asReversed()) kept.deleteRange(range.start, range.end)
        return kept.toString()
    }
}
