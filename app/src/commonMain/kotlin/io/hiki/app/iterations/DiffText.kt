package io.hiki.app.iterations

import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax

/**
 * A block's text as the comparison shows it (docs/ui-iterations.md §5): the block syntax (heading marks, list markers,
 * fences, quote and callout prefixes) off and inline marks off, so word changes read as prose; the block's kind gives the
 * typography role.
 */
object DiffText {
    private val PairedMarks = Regex("""\*\*|__|~~|`""")
    private val OpeningMark = Regex("""(^|\s)\*(\S)""")
    private val ClosingMark = Regex("""(\S)\*(\s|$)""")
    private val Link = Regex("""\[([^\]]*)]\(([^)]*)\)""")
    private val PageLink = Regex("""\[\[([^\]|]*)(?:\|([^\]]*))?]]""")

    fun shown(markdown: String): String {
        val syntax = BlockSyntax.of(markdown)
        val content = if (syntax.prefixEnd <= syntax.suffixStart && syntax.suffixStart <= markdown.length) {
            markdown.substring(syntax.prefixEnd, syntax.suffixStart)
        } else {
            markdown
        }
        if (syntax.kind.isFenced || syntax.kind == BlockKind.Table) return content.trim('\n')
        return inline(content)
    }

    /** Inline marks and link syntax off ([shown] without the block syntax step: word diffs come pre-split). */
    fun inline(text: String): String = text
        .replace(PageLink) { match -> match.groupValues[2].ifEmpty { match.groupValues[1] } }
        .replace(Link) { match -> match.groupValues[1] }
        .replace(PairedMarks, "")
        .replace(OpeningMark) { match -> match.groupValues[1] + match.groupValues[2] }
        .replace(ClosingMark) { match -> match.groupValues[1] + match.groupValues[2] }

    /**
     * A block's word diff (over its Markdown) as shown: characters of the block syntax of either side dropped (a "## "
     * kept or added shows as the kind label instead), inline marks off per span; empty spans left out.
     */
    fun shownSpans(spans: List<io.hiki.core.iterations.WordSpan>, oldText: String, newText: String): List<io.hiki.core.iterations.WordSpan> {
        val oldSyntax = BlockSyntax.of(oldText)
        val newSyntax = BlockSyntax.of(newText)
        val oldRange = oldSyntax.prefixEnd until minOf(oldSyntax.suffixStart, oldText.length).coerceAtLeast(oldSyntax.prefixEnd)
        val newRange = newSyntax.prefixEnd until minOf(newSyntax.suffixStart, newText.length).coerceAtLeast(newSyntax.prefixEnd)
        var oldPosition = 0
        var newPosition = 0
        val shown = ArrayList<io.hiki.core.iterations.WordSpan>()
        for (span in spans) {
            val kept = StringBuilder()
            for (character in span.text) {
                val keep = when (span.kind) {
                    io.hiki.core.iterations.WordSpan.Kind.Same -> oldPosition in oldRange || newPosition in newRange
                    io.hiki.core.iterations.WordSpan.Kind.Deleted -> oldPosition in oldRange
                    io.hiki.core.iterations.WordSpan.Kind.Inserted -> newPosition in newRange
                }
                if (keep) kept.append(character)
                if (span.kind != io.hiki.core.iterations.WordSpan.Kind.Inserted) oldPosition++
                if (span.kind != io.hiki.core.iterations.WordSpan.Kind.Deleted) newPosition++
            }
            val text = inline(kept.toString())
            if (text.isNotEmpty()) shown.add(io.hiki.core.iterations.WordSpan(text, span.kind))
        }
        return shown
    }

    fun kindOf(markdown: String): BlockKind = BlockSyntax.of(markdown).kind

    /** A `BlockKind` name from the diff ("Heading2") as the label reads it ("Heading 2"). */
    fun kindName(name: String): String = BlockKind.entries.firstOrNull { it.name == name }?.let(::kindName) ?: name

    /** "Paragraph", "Heading 2", … for the "Paragraph → Heading 2" label. */
    fun kindName(kind: BlockKind): String = when (kind) {
        BlockKind.Paragraph -> "Paragraph"
        BlockKind.Heading1 -> "Heading 1"
        BlockKind.Heading2 -> "Heading 2"
        BlockKind.Heading3 -> "Heading 3"
        BlockKind.BulletItem -> "Bulleted list"
        BlockKind.NumberedItem -> "Numbered list"
        BlockKind.Checkbox -> "To-do"
        BlockKind.Quote -> "Quote"
        BlockKind.CodeBlock -> "Code"
        BlockKind.MathBlock -> "Math"
        BlockKind.Divider -> "Divider"
        BlockKind.Table -> "Table"
        BlockKind.Image -> "Image"
    }
}
