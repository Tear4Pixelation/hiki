package io.hiki.core.editing

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.ordering.FractionalIndex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BlockEditingTest {
    private val pageId = PageId("0193a5c4-7e2b-7c3d-8e4f-123456789abc")
    private var idCounter = 0

    private fun nextId(): BlockId = BlockId("block-${idCounter++}")

    private fun blocks(vararg texts: String): List<Block> {
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        return texts.mapIndexed { index, text -> Block(nextId(), pageId, positions[index], text) }
    }

    private fun texts(result: BlockEditResult): List<String> = result.blocks.map { it.text }

    private fun assertOrdered(result: BlockEditResult) {
        val positions = result.blocks.map { it.position }
        assertEquals(positions.sorted(), positions, "positions must stay ascending")
        assertEquals(positions.size, positions.toSet().size, "positions must be unique")
    }

    @Test
    fun splitInMiddle() {
        val input = blocks("hello world", "next")
        val result = BlockEditing.split(input, 0, 5, BlockId("new"))
        assertEquals(listOf("hello", " world", "next"), texts(result))
        assertEquals(Caret(BlockId("new"), 0), result.caret)
        assertOrdered(result)
    }

    @Test
    fun splitBulletContinuesList() {
        val result = BlockEditing.split(blocks("- one two"), 0, 5, BlockId("new"))
        assertEquals(listOf("- one", "-  two"), texts(result))
        assertEquals(2, result.caret.offset)
    }

    @Test
    fun enterInEmptyBulletEndsList() {
        val result = BlockEditing.split(blocks("- "), 0, 2, BlockId("new"))
        assertEquals(listOf(""), texts(result))
    }

    @Test
    fun splitHeadingAtEndGivesParagraph() {
        val result = BlockEditing.split(blocks("# Title"), 0, 7, BlockId("new"))
        assertEquals(listOf("# Title", ""), texts(result))
    }

    @Test
    fun mergeWithPrevious() {
        val input = blocks("abc", "def")
        val result = BlockEditing.mergeWithPrevious(input, 1)!!
        assertEquals(listOf("abcdef"), texts(result))
        assertEquals(Caret(input[0].id, 3), result.caret)
    }

    @Test
    fun mergeStripsPrefixOfAppendedBlock() {
        val result = BlockEditing.mergeWithPrevious(blocks("abc", "- def"), 1)!!
        assertEquals(listOf("abcdef"), texts(result))
    }

    @Test
    fun mergeIntoEmptyBlockKeepsType() {
        val input = blocks("", "# Title")
        val result = BlockEditing.mergeWithPrevious(input, 1)!!
        assertEquals(listOf("# Title"), texts(result))
        assertEquals(Caret(input[1].id, 0), result.caret)
    }

    @Test
    fun mergeAtEdgesIsNoOp() {
        assertNull(BlockEditing.mergeWithPrevious(blocks("a"), 0))
        assertNull(BlockEditing.mergeWithNext(blocks("a"), 0))
    }

    @Test
    fun mergeWithNext() {
        val result = BlockEditing.mergeWithNext(blocks("abc", "def", "ghi"), 1)!!
        assertEquals(listOf("abc", "defghi"), texts(result))
    }

    @Test
    fun copyRangeAcrossBlocks() {
        val input = blocks("first block", "**middle**", "last block")
        val copied = BlockEditing.copyRange(input, Caret(input[2].id, 4), Caret(input[0].id, 6))
        assertEquals("block\n\n**middle**\n\nlast", copied)
    }

    @Test
    fun copyRangeInsideOneBlock() {
        val input = blocks("hello world")
        assertEquals("lo w", BlockEditing.copyRange(input, Caret(input[0].id, 3), Caret(input[0].id, 7)))
    }

    @Test
    fun deleteRangeAcrossBlocks() {
        val input = blocks("first block", "middle", "last block")
        val result = BlockEditing.deleteRange(input, Caret(input[0].id, 6), Caret(input[2].id, 5))
        assertEquals(listOf("first block"), texts(result))
        assertEquals(Caret(input[0].id, 6), result.caret)
    }

    @Test
    fun pastePlainTextStaysInBlock() {
        val input = blocks("ab")
        val result = BlockEditing.insertText(input, Caret(input[0].id, 1), "X\nY", ::nextId)
        assertEquals(listOf("aX\nYb"), texts(result))
        assertEquals(Caret(input[0].id, 4), result.caret)
    }

    @Test
    fun pasteWithBlankLinesCreatesBlocks() {
        val input = blocks("ab", "z")
        val result = BlockEditing.insertText(input, Caret(input[0].id, 1), "one\n\ntwo\r\n\r\nthree", ::nextId)
        assertEquals(listOf("aone", "two", "threeb", "z"), texts(result))
        assertEquals(5, result.caret.offset)
        assertEquals(result.blocks[2].id, result.caret.blockId)
        assertOrdered(result)
    }

    @Test
    fun blockSeparatorDetectionMatchesPasteSplitting() {
        val separators = listOf("a\n\nb", "a\r\n\r\nb", "a\r\rb", "a\n \t\nb")
        for (pasted in separators) {
            assertTrue(BlockEditing.containsBlockSeparator(pasted), "separator in ${pasted.encodeToByteArray().toList()}")
            val target = blocks("")
            assertEquals(2, BlockEditing.insertText(target, Caret(target[0].id, 0), pasted, ::nextId).blocks.size)
        }
        assertTrue(!BlockEditing.containsBlockSeparator("a\nb") && !BlockEditing.containsBlockSeparator("a\r\nb"))
    }

    @Test
    fun copyThenPasteRoundTrips() {
        val input = blocks("# Head", "para *x*", "- item")
        val copied = BlockEditing.copyRange(input, Caret(input[0].id, 0), Caret(input[2].id, 6))
        val target = blocks("")
        val pasted = BlockEditing.insertText(target, Caret(target[0].id, 0), copied, ::nextId)
        assertEquals(listOf("# Head", "para *x*", "- item"), texts(pasted))
    }

    @Test
    fun manySplitsKeepPositionsOrdered() {
        var current = BlockEditResult(blocks("x"), Caret(BlockId("unused"), 0))
        repeat(200) {
            current = BlockEditing.split(current.blocks, 0, 0, nextId())
        }
        assertOrdered(current)
        assertTrue(current.blocks.all { it.position.key.length < 40 })
    }
}
