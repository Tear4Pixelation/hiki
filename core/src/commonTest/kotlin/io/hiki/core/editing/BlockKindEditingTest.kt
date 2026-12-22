package io.hiki.core.editing

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.ordering.FractionalIndex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Enter, merge, indent and checkboxes for the block kinds of docs/editor.md. */
class BlockKindEditingTest {
    private val pageId = PageId("0193a5c4-7e2b-7c3d-8e4f-123456789abc")
    private var idCounter = 0
    private val newId = BlockId("new")

    private fun nextId(): BlockId = BlockId("block-${idCounter++}")

    private fun blocks(vararg texts: String): List<Block> {
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        return texts.mapIndexed { index, text -> Block(nextId(), pageId, positions[index], text) }
    }

    private fun texts(result: BlockEditResult): List<String> = result.blocks.map { it.text }

    private fun enterAt(text: String, offset: Int): BlockEditResult = BlockEditing.enter(blocks(text), 0, offset, offset, newId)

    @Test
    fun listItemsContinueWithTheirMarker() {
        assertEquals(listOf("- a", "- "), texts(enterAt("- a", 3)))
        assertEquals(listOf("* a", "* "), texts(enterAt("* a", 3)))
        assertEquals(listOf("  - a", "  - "), texts(enterAt("  - a", 5)))
        assertEquals(listOf("3. a", "4. "), texts(enterAt("3. a", 4)))
        assertEquals(listOf("- [x] done", "- [ ] "), texts(enterAt("- [x] done", 10)))
        assertEquals(Caret(newId, 6), enterAt("- [x] done", 10).caret)
    }

    @Test
    fun otherKindsContinueAsParagraphs() {
        // A quote is a container (docs/callouts.md §3): Enter stays in it, Enter on the empty line leaves it.
        assertEquals(listOf("> quote", "> "), texts(enterAt("> quote", 7)))
        assertEquals(listOf(""), texts(enterAt("> ", 2)))
        assertEquals(listOf("## h", ""), texts(enterAt("## h", 4)))
        assertEquals(listOf("---", ""), texts(enterAt("---", 3)))
    }

    @Test
    fun enterInsideThePrefixSplitsAfterIt() {
        assertEquals(listOf("- ", "- text"), texts(enterAt("- text", 1)))
        assertEquals(listOf("", "- text"), texts(enterAt("- text", 0)))
    }

    @Test
    fun enterInEmptyListItemEndsTheList() {
        val topLevel = enterAt("1. ", 3)
        assertEquals(listOf(""), texts(topLevel))
        assertEquals(0, topLevel.caret.offset)
        val nested = enterAt("    - [ ] ", 10)
        assertEquals(listOf("  - [ ] "), texts(nested))
        assertEquals(8, nested.caret.offset)
    }

    @Test
    fun enterReplacesTheSelection() {
        val result = BlockEditing.enter(blocks("hello world"), 0, 2, 8, newId)
        assertEquals(listOf("he", "rld"), texts(result))
    }

    @Test
    fun enterInCodeBlockInsertsALineBreak() {
        val result = enterAt("```\nab\n```", 5)
        assertEquals(listOf("```\na\nb\n```"), texts(result))
        assertEquals(6, result.caret.offset)
    }

    @Test
    fun enterAfterAnOpeningFenceClosesIt() {
        val result = enterAt("```kotlin", 9)
        assertEquals(listOf("```kotlin\n\n```"), texts(result))
        assertEquals(10, result.caret.offset)
    }

    @Test
    fun secondEnterOnTheEmptyLastLineLeavesTheCodeBlock() {
        val afterFirstEnter = enterAt("```\ncode\n```", 8)
        assertEquals(listOf("```\ncode\n\n```"), texts(afterFirstEnter))
        val second = BlockEditing.enter(afterFirstEnter.blocks, 0, 9, 9, BlockId("paragraph"))
        assertEquals(listOf("```\ncode\n```", ""), texts(second))
        assertEquals(Caret(BlockId("paragraph"), 0), second.caret)
    }

    @Test
    fun emptyLineInTheMiddleOfCodeDoesNotExit() {
        assertEquals(listOf("```\na\n\n\nb\n```"), texts(enterAt("```\na\n\nb\n```", 6)))
    }

    @Test
    fun unclosedCodeBlockExitsOnTrailingEmptyLine() {
        assertEquals(listOf("```\ncode", ""), texts(enterAt("```\ncode\n", 9)))
    }

    @Test
    fun ctrlEnterExitsCodeBlockWithoutChangingIt() {
        val result = BlockEditing.exitCodeBlock(blocks("```\ncode\n```", "after"), 0, newId)
        assertEquals(listOf("```\ncode\n```", "", "after"), texts(result))
        assertEquals(Caret(newId, 0), result.caret)
    }

    @Test
    fun backspaceAfterDividerRemovesIt() {
        val input = blocks("a", "---", "text")
        val result = BlockEditing.mergeWithPrevious(input, 2)!!
        assertEquals(listOf("a", "text"), texts(result))
        assertEquals(Caret(input[2].id, 0), result.caret)
    }

    @Test
    fun deleteBeforeDividerRemovesIt() {
        val input = blocks("text", "---", "b")
        val result = BlockEditing.mergeWithNext(input, 0)!!
        assertEquals(listOf("text", "b"), texts(result))
        assertEquals(Caret(input[0].id, 4), result.caret)
    }

    @Test
    fun codeBlocksAreNeverJoinedButTheCaretMoves() {
        val input = blocks("```\ncode\n```", "text")
        val backspace = BlockEditing.mergeWithPrevious(input, 1)!!
        assertEquals(texts(BlockEditResult(input, backspace.caret)), texts(backspace))
        assertEquals(Caret(input[0].id, 8), backspace.caret)
        val delete = BlockEditing.mergeWithNext(blocks("text", "```js\nx\n```"), 0)!!
        assertEquals(listOf("text", "```js\nx\n```"), texts(delete))
        assertEquals(6, delete.caret.offset)
    }

    @Test
    fun backspaceInAnEmptyCodeBlockTurnsItIntoAParagraph() {
        for (text in listOf("```\n```", "```kotlin\n```", "```\n")) {
            val input = blocks("before", text, "after")
            val result = BlockEditing.mergeWithPrevious(input, 1)!!
            assertEquals(listOf("before", "", "after"), texts(result))
            assertEquals(Caret(input[1].id, 0), result.caret)
        }
        val first = BlockEditing.mergeWithPrevious(blocks("```\n```"), 0)!!
        assertEquals(listOf(""), texts(first))
        // Then Backspace acts as on an empty paragraph: removed, the caret at the end of the block above.
        val input = blocks("before", "")
        assertEquals(listOf("before"), texts(BlockEditing.mergeWithPrevious(input, 1)!!))
        // A code block with content is still never joined.
        assertEquals(listOf("```\nx\n```"), texts(BlockEditing.mergeWithPrevious(blocks("```\nx\n```"), 0) ?: BlockEditResult(blocks("```\nx\n```"), Caret(BlockId("a"), 0))))
    }

    @Test
    fun mergeStripsIndentedListPrefixes() {
        assertEquals(listOf("- ab"), texts(BlockEditing.mergeWithPrevious(blocks("- a", "    - [x] b"), 1)!!))
    }

    @Test
    fun tabIndentsOneLevelBelowTheItemAbove() {
        val input = blocks("- a", "- b")
        val once = BlockEditing.indent(input, 1..1, outdent = false, caret = Caret(input[1].id, 3))!!
        assertEquals(listOf("- a", "  - b"), texts(once))
        assertEquals(5, once.caret.offset)
        assertNull(BlockEditing.indent(once.blocks, 1..1, outdent = false, caret = null), "two levels below is not allowed")
        assertNull(BlockEditing.indent(input, 0..0, outdent = false, caret = null), "the first item cannot be indented")
    }

    @Test
    fun tabDoesNothingOutsideLists() {
        assertNull(BlockEditing.indent(blocks("- a", "text"), 1..1, outdent = false, caret = null))
        assertNull(BlockEditing.indent(blocks("text"), 0..0, outdent = true, caret = null))
    }

    @Test
    fun indentMovesNestedItemsAlong() {
        val input = blocks("- a", "- b", "  - b.1", "    - b.1.1", "- c")
        val result = BlockEditing.indent(input, 1..1, outdent = false, caret = null)!!
        assertEquals(listOf("- a", "  - b", "    - b.1", "      - b.1.1", "- c"), texts(result))
        val back = BlockEditing.indent(result.blocks, 1..1, outdent = true, caret = null)!!
        assertEquals(texts(BlockEditResult(input, back.caret)), texts(back))
    }

    @Test
    fun indentedNumberedItemStartsANestedListAtOne() {
        val result = BlockEditing.indent(blocks("1. a", "2. b"), 1..1, outdent = false, caret = null)!!
        assertEquals(listOf("1. a", "  1. b"), texts(result))
    }

    @Test
    fun shiftTabOnTopLevelItemDoesNothing() {
        assertNull(BlockEditing.indent(blocks("- a"), 0..0, outdent = true, caret = null))
    }

    @Test
    fun outdentKeepsTheCaretInsideTheText() {
        val input = blocks("- a", "  1. b")
        val result = BlockEditing.indent(input, 1..1, outdent = true, caret = Caret(input[1].id, 1))!!
        assertEquals("1. b", result.blocks[1].text)
        assertEquals(0, result.caret.offset)
    }

    @Test
    fun checkboxToggles() {
        val ticked = BlockEditing.toggleCheckbox(blocks("  - [ ] task"), 0)!!
        assertEquals("  - [x] task", ticked.single().text)
        assertEquals("  - [ ] task", BlockEditing.toggleCheckbox(ticked, 0)!!.single().text)
        assertNull(BlockEditing.toggleCheckbox(blocks("- task"), 0))
    }

    @Test
    fun pastedMarkdownSplitsIntoBlocks() {
        assertEquals(listOf("# Title", "- a", "- b\nlazy"), BlockEditing.pastedBlocks("# Title\n- a\n- b\nlazy"))
        assertEquals(listOf("# Title", "text\nmore", "---", "after"), BlockEditing.pastedBlocks("# Title\ntext\nmore\n---\nafter"))
        assertEquals(listOf("one", "two"), BlockEditing.pastedBlocks("\n\none\n\n\ntwo\n"))
    }

    @Test
    fun pastedCodeFenceStaysOneBlock() {
        val pasted = "before\n```\nline 1\n\n- not a list\n```\nafter"
        assertEquals(listOf("before", "```\nline 1\n\n- not a list\n```", "after"), BlockEditing.pastedBlocks(pasted))
        assertFalse(BlockEditing.containsBlockSeparator("a\nb"))
        assertTrue(BlockEditing.containsBlockSeparator("a\n- b"))
    }

    @Test
    fun pasteInsideCodeBlockIsLiteral() {
        val input = blocks("```\n\n```")
        val result = BlockEditing.insertText(input, Caret(input[0].id, 4), "a\n\n# b", ::nextId)
        assertEquals(listOf("```\na\n\n# b\n```"), texts(result))
    }

    @Test
    fun copiedBlocksPasteBackIncludingCode() {
        val input = blocks("# Head", "```\nx\n\ny\n```", "1. item", "---")
        val copied = BlockEditing.copyRange(input, Caret(input[0].id, 0), Caret(input[3].id, 3))
        val target = blocks("")
        val pasted = BlockEditing.insertText(target, Caret(target[0].id, 0), copied, ::nextId)
        assertEquals(input.map { it.text }, texts(pasted))
    }
}
