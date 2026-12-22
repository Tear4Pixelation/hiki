package io.hiki.app.editor

/**
 * Offsets between a source text and what is shown for it when some ranges are replaced by other text (pure, tested):
 * the active field hides list indentation (a range replaced by nothing) and shows inline formulas as chips (each
 * `{= … }` replaced by the chip's text, docs/editor.md §13) and rendered inline math as a placeholder (InlineMath.kt);
 * an inactive block shows chips and formulas over its display text.
 * [replacements] are sorted and do not overlap.
 */
internal class OffsetMap(private val sourceLength: Int, val replacements: List<Replacement> = emptyList()) {
    /** `source[start, end)` is shown as [length] characters. */
    data class Replacement(val start: Int, val end: Int, val length: Int)

    /** The length of the shown text. */
    val outputLength: Int = sourceLength + replacements.sumOf { it.length - (it.end - it.start) }

    /** The shown offset of source offset [source]; one strictly inside a replaced range goes to its start. */
    fun toOutput(source: Int): Int {
        val clamped = source.coerceIn(0, sourceLength)
        var delta = 0
        for (replacement in replacements) {
            if (clamped <= replacement.start) break
            if (clamped < replacement.end) return replacement.start + delta
            delta += replacement.length - (replacement.end - replacement.start)
        }
        return clamped + delta
    }

    /**
     * The source offset of shown offset [output]: inside a replacement, its nearer edge (a chip is atomic); at the
     * place of a range replaced by nothing (hidden indentation), the end of that range.
     */
    fun toSource(output: Int): Int {
        val clamped = output.coerceIn(0, outputLength)
        var delta = 0
        for (replacement in replacements) {
            val outputStart = replacement.start + delta
            val outputEnd = outputStart + replacement.length
            if (clamped < outputStart) break
            if (clamped == outputEnd) return replacement.end
            if (clamped < outputEnd) {
                return if (clamped == outputStart || (clamped - outputStart) * 2 < replacement.length) replacement.start else replacement.end
            }
            delta += replacement.length - (replacement.end - replacement.start)
        }
        return (clamped - delta).coerceIn(0, sourceLength)
    }

    /** The shown range of [replacement] (one of [replacements]). */
    fun outputRangeOf(replacement: Replacement): IntRange {
        val start = toOutput(replacement.start)
        return start until start + replacement.length
    }

    companion object {
        /** Nothing replaced: offsets are the same. */
        fun identity(length: Int): OffsetMap = OffsetMap(length)
    }
}
