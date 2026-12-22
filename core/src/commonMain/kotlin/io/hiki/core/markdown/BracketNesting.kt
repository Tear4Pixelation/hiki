package io.hiki.core.markdown

/**
 * Pairs brackets and gives each pair its nesting depth, for depth-coloured ("rainbow") brackets in the LaTeX source
 * (ui-math.md, "Highlighting") and the Hiki code field (ui-code-field.md). Linear in the number of brackets, never fails.
 *
 * Each bracket has a [Mark.group] (which closers fit which openers) and a [Mark.strength]: a closer may close over
 * unclosed openers weaker than itself (they stay unmatched), but never over one as strong or stronger. In LaTeX a `}`
 * closes over a stray `(` inside its group; a stray `)` cannot close over a `{`.
 */
object BracketNesting {
    /** Depth of a bracket without a partner. */
    const val UNMATCHED = -1

    /** The strengths are `0 until LEVELS`. */
    const val LEVELS = 3

    class Mark(val opening: Boolean, val group: Int, val strength: Int = 0) {
        init {
            require(strength in 0 until LEVELS) { "strength $strength outside 0 until $LEVELS" }
        }
    }

    /** The depth of each of [marks] (0 for the outermost pair), or [UNMATCHED]; a pair's two brackets share a depth. */
    fun depths(marks: List<Mark>): IntArray {
        val depths = IntArray(marks.size) { UNMATCHED }
        // The open brackets as indices into marks, and for each stack position p and strength s the nearest position
        // at or below p whose opener is at least that strong (-1: none), so a closer finds its candidate in O(1).
        val stack = IntArray(marks.size)
        val nearestAtLeast = IntArray(marks.size * LEVELS)
        var size = 0
        for ((index, mark) in marks.withIndex()) {
            if (mark.opening) {
                for (strength in 0 until LEVELS) {
                    nearestAtLeast[size * LEVELS + strength] = when {
                        mark.strength >= strength -> size
                        size == 0 -> -1
                        else -> nearestAtLeast[(size - 1) * LEVELS + strength]
                    }
                }
                stack[size++] = index
                continue
            }
            if (size == 0) continue
            val candidate = nearestAtLeast[(size - 1) * LEVELS + mark.strength]
            if (candidate < 0) continue
            val opener = marks[stack[candidate]]
            if (opener.group != mark.group || opener.strength != mark.strength) continue
            depths[stack[candidate]] = candidate
            depths[index] = candidate
            // The weaker openers above it stay unmatched.
            size = candidate
        }
        return depths
    }
}
