package io.hiki.core.editing

import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.ImageMarkdown
import io.hiki.core.markdown.TableMarkdown

/**
 * Select mode's Clear formatting over whole blocks (docs/select-blocks.md §4, decided: links stay). Pure: the editor
 * writes the result as an ordinary text edit.
 */
object InlineMarks {
    /**
     * [text] without its inline marks (bold, italic, strikethrough, inline code): page links, mentions, inline math and
     * inline formulas stay, and so does the block's own syntax (heading, list, quote prefix). Blocks without inline
     * formatting come back unchanged: code and math blocks, dividers, tables, images, database and embed blocks.
     */
    fun clear(text: String): String {
        if (!hasInlineFormatting(text)) return text
        return InlineFormatting.clear(TextWithSelection(text, 0, text.length)).text
    }

    /** Whether [text] is a block whose content can carry inline marks. */
    fun hasInlineFormatting(text: String): Boolean {
        val syntax = BlockSyntax.of(text)
        if (syntax.kind.isFenced || syntax.kind == BlockKind.Divider || syntax.kind.isAtomic) return false
        if (TableMarkdown.isTable(text) || ImageMarkdown.parse(text) != null) return false
        return true
    }
}
