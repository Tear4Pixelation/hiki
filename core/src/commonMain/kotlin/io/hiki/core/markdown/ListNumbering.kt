package io.hiki.core.markdown

/**
 * Display numbers of numbered list items, by run and level: a run is a sequence of numbered items at the same
 * indentation level; deeper list items in between belong to the run's items and do not interrupt it. A run starts at
 * the number written in its first item (Markdown's start number) and counts up by one, whatever the later items say.
 *
 * Interrupted by: a non-list block (ends every run), a bulleted or checkbox item at the same level (ends that level's
 * run), any list item at a shallower level (ends the deeper runs), and a block at another container depth.
 */
object ListNumbering {
    private const val NO_RUN = -1

    /** The number to show for each block (0 for blocks that are not numbered items, or a list starting at 0). */
    fun displayNumbers(syntaxes: List<BlockSyntax>): List<Int> {
        val numbers = ArrayList<Int>(syntaxes.size)
        // The last number shown at each level of the current list, or NO_RUN if that level has no numbered run going.
        val runningNumbers = ArrayList<Int>()
        var runDepth = 0
        for (syntax in syntaxes) {
            // A list lives in one container (docs/callouts.md §5.3): another container depth ends every run.
            if (syntax.containerDepth != runDepth) {
                runningNumbers.clear()
                runDepth = syntax.containerDepth
            }
            if (!syntax.kind.isListItem) {
                runningNumbers.clear()
                numbers.add(0)
                continue
            }
            val level = syntax.indentLevel
            while (runningNumbers.size > level + 1) runningNumbers.removeAt(runningNumbers.lastIndex)
            while (runningNumbers.size < level + 1) runningNumbers.add(NO_RUN)
            if (syntax.kind == BlockKind.NumberedItem) {
                val previous = runningNumbers[level]
                val number = if (previous != NO_RUN) previous + 1 else syntax.writtenNumber
                runningNumbers[level] = number
                numbers.add(number)
            } else {
                runningNumbers[level] = NO_RUN
                numbers.add(0)
            }
        }
        return numbers
    }
}
