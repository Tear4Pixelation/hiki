package io.hiki.core.markdown

/**
 * A quote or callout around a run of blocks (docs/callouts.md §2.2). [start] is its first block (the header, for a
 * callout), [end] is exclusive. [level] 1 is the outermost.
 */
data class Container(
    val level: Int,
    val start: Int,
    val end: Int,
    val callout: CalloutHeader?,
) {
    val isCallout: Boolean get() = callout != null
}

/** The containers of a page's flat block list, derived from the blocks' container prefixes. */
object Containers {
    /** The container prefix of [depth] levels (`> ` per level). */
    fun prefix(depth: Int): String = BlockSyntax.CONTAINER_MARKER.repeat(depth)

    /** True if [container] starts collapsed (its header's `-`). */
    fun defaultCollapsed(container: Container): Boolean = container.callout?.startsCollapsed == true

    /** [structure] of the blocks [texts]. */
    fun structure(texts: List<String>): List<List<Container>> = structureOf(texts.map { BlockSyntax.of(it) })

    /**
     * For every block, the containers it is in, outermost first (empty at depth 0). A block at depth d closes every
     * container deeper than d; a callout header at depth d also closes the one at level d and opens a callout there;
     * missing levels open as plain quotes.
     */
    fun structureOf(syntaxes: List<BlockSyntax>): List<List<Container>> {
        // Containers are mutable while open: their end is only known when they close.
        class Open(val level: Int, val start: Int, val callout: CalloutHeader?) {
            var end = start + 1
        }
        val open = ArrayList<Open>()
        val perBlock = ArrayList<List<Open>>(syntaxes.size)
        for ((index, syntax) in syntaxes.withIndex()) {
            val depth = syntax.containerDepth
            val header = syntax.callout
            val keep = if (header != null) depth - 1 else depth
            while (open.size > keep) open.removeAt(open.lastIndex)
            while (open.size < depth) {
                val level = open.size + 1
                open += Open(level, index, if (level == depth) header else null)
            }
            for (container in open) container.end = index + 1
            perBlock += open.toList()
        }
        val frozen = HashMap<Open, Container>()
        return perBlock.map { containers -> containers.map { frozen.getOrPut(it) { Container(it.level, it.start, it.end, it.callout) } } }
    }

    /**
     * Which blocks a fold hides: every block in a callout for which [isCollapsed] is true, except that callout's
     * header. A header nested in a collapsed callout is hidden too.
     */
    fun hidden(structure: List<List<Container>>, isCollapsed: (Container) -> Boolean): BooleanArray =
        BooleanArray(structure.size) { index ->
            structure[index].any { container -> container.isCallout && container.start != index && isCollapsed(container) }
        }

    /** Every distinct container of [structure], in order of their start (outer before inner). */
    fun all(structure: List<List<Container>>): List<Container> {
        val seen = LinkedHashSet<Container>()
        for (containers in structure) seen.addAll(containers)
        return seen.sortedWith(compareBy({ it.start }, { it.level }))
    }
}
