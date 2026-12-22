package io.hiki.core.find

/**
 * Maps offsets of [before] to [after] when one range changed between them (the common prefix and suffix stay): a
 * caret before the change keeps its offset, one after it moves with the text, one inside it goes to the change's end.
 * Find uses it for the caret it restores on close (docs/ui-find-replace.md §1, Esc) and for the active field after a
 * replace.
 */
class TextOffsetMapping(before: String, after: String) {
    private val prefix: Int
    private val beforeChangeEnd: Int
    private val afterChangeEnd: Int

    init {
        val shorter = minOf(before.length, after.length)
        var common = 0
        while (common < shorter && before[common] == after[common]) common++
        var suffix = 0
        while (suffix < shorter - common && before[before.length - 1 - suffix] == after[after.length - 1 - suffix]) suffix++
        prefix = common
        beforeChangeEnd = before.length - suffix
        afterChangeEnd = after.length - suffix
    }

    fun map(offset: Int): Int = when {
        offset <= prefix -> offset
        offset >= beforeChangeEnd -> offset + (afterChangeEnd - beforeChangeEnd)
        else -> afterChangeEnd
    }
}
