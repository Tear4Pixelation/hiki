package io.hiki.core.editing

import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.Containers

/**
 * Changing a block's kind ("Turn into"): swaps the Markdown prefix, keeping the selection on the same text. Ported
 * from Protiki (formatting bar, commit a32bce9) and extended to the M5 block kinds: a list item turned into another
 * list kind keeps its indentation, a code or math block gets both fences, a divider becomes exactly `---`.
 *
 * Inside a quote or callout (docs/callouts.md §3) the container prefix stays: "Quote" adds a level (a quote stays as
 * it is), "Text" on a quote leaves one level, and "Text" on a callout header drops its marker (the title becomes the
 * quote's first paragraph).
 */
object BlockFormatting {
    fun withKind(input: TextWithSelection, kind: BlockKind): TextWithSelection {
        // A table is inserted (slash menu), never turned into: its text is rows of cells.
        // An image likewise (paste, drop, /image): its text is one image.
        if (kind.isAtomic) return input
        val syntax = BlockSyntax.of(input.text)
        val container = input.text.substring(0, syntax.containerPrefixLength)
        if (kind == BlockKind.Divider) {
            val divider = container + kind.prefix
            return TextWithSelection(divider, divider.length, divider.length)
        }
        if (kind == BlockKind.Quote && syntax.kind == BlockKind.Quote && syntax.callout == null) return input
        val content = input.text.substring(syntax.prefixEnd, syntax.suffixStart)
        val newPrefix = when {
            kind == BlockKind.Paragraph && syntax.kind == BlockKind.Quote ->
                if (syntax.callout != null) container else Containers.prefix(syntax.containerDepth - 1)
            kind == BlockKind.Quote -> container + BlockSyntax.CONTAINER_MARKER
            else -> {
                val indentation = if (syntax.kind.isListItem && kind.isListItem) input.text.substring(syntax.containerPrefixLength, syntax.indentationLength) else ""
                container + indentation + if (kind.isFenced) kind.fence + "\n" else kind.prefix
            }
        }
        val newSuffix = if (kind.isFenced) "\n" + kind.fence else ""
        val newText = newPrefix + content + newSuffix
        fun mapped(offset: Int): Int = (offset - syntax.prefixEnd + newPrefix.length).coerceIn(newPrefix.length, newPrefix.length + content.length)
        return TextWithSelection(newText, mapped(input.selectionStart), mapped(input.selectionEnd))
    }
}
