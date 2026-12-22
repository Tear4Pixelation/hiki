package io.hiki.core.editing

import io.hiki.core.markdown.BlockKind
import kotlin.test.Test
import kotlin.test.assertEquals

class BlockFormattingTest {
    // Ported from Protiki (formatting bar, commit a32bce9).
    @Test
    fun paragraphToHeadingShiftsSelection() {
        assertEquals(TextWithSelection("## Hello", 3, 8), BlockFormatting.withKind(TextWithSelection("Hello", 0, 5), BlockKind.Heading2))
    }

    @Test
    fun headingToParagraphRemovesPrefix() {
        assertEquals(TextWithSelection("Hello", 0, 5), BlockFormatting.withKind(TextWithSelection("# Hello", 2, 7), BlockKind.Paragraph))
    }

    @Test
    fun selectionInsideOldPrefixLandsAtNewPrefixEnd() {
        assertEquals(TextWithSelection("- Hi", 2, 4), BlockFormatting.withKind(TextWithSelection("### Hi", 0, 6), BlockKind.BulletItem))
    }

    // M5 block kinds.
    @Test
    fun listKindsKeepTheirIndentation() {
        assertEquals(TextWithSelection("  1. item", 5, 5), BlockFormatting.withKind(TextWithSelection("  - item", 4, 4), BlockKind.NumberedItem))
        assertEquals(TextWithSelection("item", 0, 0), BlockFormatting.withKind(TextWithSelection("  - [x] item", 8, 8), BlockKind.Paragraph))
    }

    @Test
    fun codeBlockGetsBothFencesAndLosesThemAgain() {
        val code = BlockFormatting.withKind(TextWithSelection("val x", 0, 5), BlockKind.CodeBlock)
        assertEquals(TextWithSelection("```\nval x\n```", 4, 9), code)
        assertEquals(TextWithSelection("val x", 0, 5), BlockFormatting.withKind(code, BlockKind.Paragraph))
    }

    @Test
    fun dividerReplacesTheText() {
        assertEquals(TextWithSelection("---", 3, 3), BlockFormatting.withKind(TextWithSelection("anything", 0, 0), BlockKind.Divider))
    }
}
