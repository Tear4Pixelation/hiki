package io.hiki.core.markdown

/**
 * Collapsible headings (docs/editor.md §16): a heading's section is every block after it up to the next heading of the
 * same or a higher level (`#` is higher than `##`) in the same quote or callout, or the end of that container (the
 * page's end outside containers). Headings in a nested quote or callout inside the section never end it.
 */
object HeadingSections {
    /** 1 for `#`, 2 for `##`, 3 for `###`; null for every other kind. */
    fun levelOf(kind: BlockKind): Int? = when (kind) {
        BlockKind.Heading1 -> 1
        BlockKind.Heading2 -> 2
        BlockKind.Heading3 -> 3
        else -> null
    }

    /** The heading level of block [syntax] (inside a quote too), or null. */
    fun levelOf(syntax: BlockSyntax): Int? = if (syntax.callout != null) null else levelOf(syntax.innerKind)

    /**
     * The blocks the heading at [index] folds, as `index + 1 until end`; null if [index] is not a heading or nothing
     * follows it in its section.
     */
    fun sectionOf(syntaxes: List<BlockSyntax>, structure: List<List<Container>>, index: Int): IntRange? {
        val syntax = syntaxes.getOrNull(index) ?: return null
        val level = levelOf(syntax) ?: return null
        val containers = structure.getOrNull(index).orEmpty()
        val bound = containers.lastOrNull()?.end ?: syntaxes.size
        var end = index + 1
        while (end < bound) {
            val other = syntaxes[end]
            val otherLevel = levelOf(other)
            if (otherLevel != null && otherLevel <= level && structure.getOrNull(end).orEmpty().size == containers.size) break
            end++
        }
        return if (end > index + 1) (index + 1) until end else null
    }

    /** Which blocks the collapsed headings hide: the sections of every heading for which [isCollapsed] is true. */
    fun hidden(syntaxes: List<BlockSyntax>, structure: List<List<Container>>, isCollapsed: (Int) -> Boolean): BooleanArray {
        val hidden = BooleanArray(syntaxes.size)
        var index = 0
        while (index < syntaxes.size) {
            val section = if (levelOf(syntaxes[index]) != null && isCollapsed(index)) sectionOf(syntaxes, structure, index) else null
            if (section == null) {
                index++
                continue
            }
            for (inside in section) hidden[inside] = true
            // Everything in there is hidden already, nested collapsed headings included.
            index = section.last + 1
        }
        return hidden
    }
}
