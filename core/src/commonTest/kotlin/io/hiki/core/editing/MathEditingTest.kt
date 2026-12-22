package io.hiki.core.editing

import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.ordering.FractionalIndex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Editing math blocks `$$` and inline math `$…$` (docs/editor.md "Math"). In these strings `\$` is a Kotlin dollar. */
class MathEditingTest {
    private val pageId = PageId("0193a5c4-7e2b-7c3d-8e4f-123456789abc")
    private var idCounter = 0

    private fun nextId(): BlockId = BlockId("block-${idCounter++}")

    private fun blocks(vararg texts: String): List<Block> {
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        return texts.mapIndexed { index, text -> Block(nextId(), pageId, positions[index], text) }
    }

    private fun texts(result: BlockEditResult): List<String> = result.blocks.map { it.text }

    @Test
    fun enterAfterTheOpeningFenceClosesIt() {
        val input = blocks("\$\$")
        val result = BlockEditing.enter(input, 0, 2, 2, BlockId("new"))
        assertEquals(listOf("\$\$\n\n\$\$"), texts(result))
        assertEquals(Caret(input[0].id, 3), result.caret)
    }

    @Test
    fun enterInsideAMathBlockInsertsALineBreak() {
        val input = blocks("\$\$\nab\n\$\$")
        val result = BlockEditing.enter(input, 0, 4, 4, BlockId("new"))
        assertEquals(listOf("\$\$\na\nb\n\$\$"), texts(result))
        assertEquals(Caret(input[0].id, 5), result.caret)
    }

    @Test
    fun enterOnTheEmptyLastLineLeavesTheMathBlock() {
        val input = blocks("\$\$\nx\n\n\$\$")
        val result = BlockEditing.enter(input, 0, 5, 5, BlockId("new"))
        assertEquals(listOf("\$\$\nx\n\$\$", ""), texts(result))
        assertEquals(Caret(BlockId("new"), 0), result.caret)
    }

    @Test
    fun enterInASingleLineMathBlockExpandsIt() {
        val input = blocks("\$\$ab\$\$")
        val result = BlockEditing.enter(input, 0, 3, 3, BlockId("new"))
        assertEquals(listOf("\$\$\na\nb\n\$\$"), texts(result))
        assertEquals(Caret(input[0].id, 5), result.caret)
        // At the end of the LaTeX: an empty last line, so a second Enter leaves the block.
        val atEnd = BlockEditing.enter(input, 0, 4, 4, BlockId("new"))
        assertEquals(listOf("\$\$\nab\n\n\$\$"), texts(atEnd))
        assertEquals(6, atEnd.caret.offset)
    }

    @Test
    fun enterAfterASingleLineMathBlockLeavesIt() {
        val input = blocks("\$\$ab\$\$")
        val result = BlockEditing.enter(input, 0, 6, 6, BlockId("new"))
        assertEquals(listOf("\$\$ab\$\$", ""), texts(result))
        assertEquals(Caret(BlockId("new"), 0), result.caret)
    }

    @Test
    fun mathBlocksAreNeverMerged() {
        val input = blocks("\$\$\nx\n\$\$", "text")
        val backspace = BlockEditing.mergeWithPrevious(input, 1)!!
        assertEquals(listOf("\$\$\nx\n\$\$", "text"), texts(backspace))
        assertEquals(Caret(input[0].id, 4), backspace.caret)
        val delete = BlockEditing.mergeWithNext(blocks("text", "\$\$x\$\$"), 0)!!
        assertEquals(listOf("text", "\$\$x\$\$"), texts(delete))
    }

    @Test
    fun backspaceInAnEmptyMathBlockTurnsItIntoAParagraph() {
        val input = blocks("a", "\$\$\n\$\$")
        val result = BlockEditing.mergeWithPrevious(input, 1)!!
        assertEquals(listOf("a", ""), texts(result))
        assertEquals(Caret(input[1].id, 0), result.caret)
    }

    @Test
    fun turnIntoMathBlockAddsBothFences() {
        assertEquals(
            TextWithSelection("\$\$\nx^2\n\$\$", 3, 6),
            BlockFormatting.withKind(TextWithSelection("# x^2", 2, 5), BlockKind.MathBlock),
        )
        assertEquals(TextWithSelection("x^2", 0, 3), BlockFormatting.withKind(TextWithSelection("\$\$\nx^2\n\$\$", 3, 6), BlockKind.Paragraph))
        assertEquals(TextWithSelection("x^2", 0, 3), BlockFormatting.withKind(TextWithSelection("\$\$x^2\$\$", 2, 5), BlockKind.Paragraph))
        assertEquals(TextWithSelection("```\nx\n```", 4, 5), BlockFormatting.withKind(TextWithSelection("\$\$\nx\n\$\$", 3, 4), BlockKind.CodeBlock))
    }

    @Test
    fun pastedMarkdownKeepsMathBlocksWhole() {
        val pasted = "Intro\n\$\$\na\n\nb\n\$\$\nafter\n\$\$x^2\$\$\nnext \$y\$\ncosts \$\$5"
        assertEquals(
            listOf("Intro", "\$\$\na\n\nb\n\$\$", "after", "\$\$x^2\$\$", "next \$y\$\ncosts \$\$5"),
            BlockEditing.pastedBlocks(pasted),
        )
    }

    @Test
    fun pasteInsideAMathBlockInsertsVerbatim() {
        val input = blocks("\$\$\nx\n\$\$")
        val result = BlockEditing.insertText(input, Caret(input[0].id, 4), "\n\ny", ::nextId)
        assertEquals(listOf("\$\$\nx\n\ny\n\$\$"), texts(result))
    }

    @Test
    fun copyThenPasteRoundTripsMath() {
        val input = blocks("# Head", "\$\$\n\\int_0^1 x\\,dx\n\$\$", "see \$a^2\$ and \\\$5", "\$\$b\$\$")
        val copied = BlockEditing.copyRange(input, Caret(input[0].id, 0), Caret(input[3].id, input[3].text.length))
        val target = blocks("")
        val pasted = BlockEditing.insertText(target, Caret(target[0].id, 0), copied, ::nextId)
        assertEquals(input.map { it.text }, texts(pasted))
        assertEquals(BlockKind.MathBlock, BlockSyntax.of(texts(pasted)[1]).kind)
    }

    @Test
    fun noMenusInMath() {
        assertNull(InlineMenus.openedBy("\$\$\na ", "\$\$\na /", 6))
        assertNull(InlineMenus.openedBy("\$a b\$", "\$a /b\$", 4))
    }

    @Test
    fun clearFormattingKeepsInlineMath() {
        val input = TextWithSelection("**b** \$x\$", 0, 9)
        assertEquals("b \$x\$", InlineFormatting.clear(input).text)
    }
}
