package io.hiki.core.editing

import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.CalloutFold
import io.hiki.core.markdown.CalloutType
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.ordering.FractionalIndex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Editing inside quotes and callouts (docs/callouts.md §3). */
class ContainerEditingTest {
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
        assertEquals(positions.sorted(), positions)
        assertEquals(positions.size, positions.toSet().size)
    }

    @Test
    fun enterKeepsTheContainer() {
        val result = BlockEditing.split(blocks("> hello world"), 0, 7, BlockId("new"))
        assertEquals(listOf("> hello", ">  world"), texts(result))
        assertEquals(Caret(BlockId("new"), 2), result.caret)
        val inNested = BlockEditing.split(blocks("> > ab"), 0, 6, BlockId("new"))
        assertEquals(listOf("> > ab", "> > "), texts(inNested))
        val heading = BlockEditing.split(blocks("> # Title"), 0, 9, BlockId("new"))
        assertEquals(listOf("> # Title", "> "), texts(heading))
    }

    @Test
    fun enterAtTheEndOfAHeaderStartsTheBody() {
        val result = BlockEditing.split(blocks("> [!NOTE]- Title", "after"), 0, 16, BlockId("new"))
        assertEquals(listOf("> [!NOTE]- Title", "> ", "after"), texts(result))
        assertEquals(Caret(BlockId("new"), 2), result.caret)
        assertOrdered(result)
    }

    @Test
    fun enterContinuesAListInsideAContainer() {
        val result = BlockEditing.split(blocks("> 3. three"), 0, 10, BlockId("new"))
        assertEquals(listOf("> 3. three", "> 4. "), texts(result))
        val checkbox = BlockEditing.split(blocks("> > - [x] done"), 0, 14, BlockId("new"))
        assertEquals(listOf("> > - [x] done", "> > - [ ] "), texts(checkbox))
    }

    @Test
    fun enterOnAnEmptyItemOrLineLeavesOneLevel() {
        val endsList = BlockEditing.split(blocks("> - "), 0, 4, BlockId("new"))
        assertEquals(listOf("> "), texts(endsList))
        val outdents = BlockEditing.split(blocks(">   - "), 0, 6, BlockId("new"))
        assertEquals(listOf("> - "), texts(outdents))
        val leaves = BlockEditing.split(blocks("> > "), 0, 4, BlockId("new"))
        assertEquals(listOf("> "), texts(leaves))
        val leavesAll = BlockEditing.split(blocks("> "), 0, 2, BlockId("new"))
        assertEquals(listOf(""), texts(leavesAll))
        assertEquals(Caret(leavesAll.blocks[0].id, 0), leavesAll.caret)
    }

    @Test
    fun codeBlocksInsideKeepTheContainer() {
        val closes = BlockEditing.enter(blocks("> ```kotlin"), 0, 11, 11, BlockId("new"))
        assertEquals(listOf("> ```kotlin\n\n```"), texts(closes))
        val exits = BlockEditing.exitCodeBlock(blocks("> ```\nx\n```"), 0, BlockId("new"))
        assertEquals(listOf("> ```\nx\n```", "> "), texts(exits))
        assertEquals(Caret(BlockId("new"), 2), exits.caret)
        val math = BlockEditing.enterInCodeBlock(blocks("> $\$ab$$"), 0, 5, BlockId("new"))
        assertEquals(listOf("> $$\na\nb\n$$"), texts(math))
    }

    @Test
    fun backspaceInContainers() {
        // First block of its container: leaves one level.
        val first = BlockEditing.mergeWithPrevious(blocks("before", "> quoted"), 1)
        assertEquals(listOf("before", "quoted"), texts(assertNotNull(first)))
        val firstBody = BlockEditing.mergeWithPrevious(blocks("> [!NOTE]", "> body"), 1)
        assertEquals(listOf("> [!NOTE]", "body"), texts(assertNotNull(firstBody)))
        val atTop = BlockEditing.mergeWithPrevious(blocks("> only"), 0)
        assertEquals(listOf("only"), texts(assertNotNull(atTop)))
        // Inside the container: an ordinary merge.
        val merged = BlockEditing.mergeWithPrevious(blocks("> a", "> b"), 1)
        assertEquals(listOf("> ab"), texts(assertNotNull(merged)))
        // A header becomes a quote line of its title.
        val header = BlockEditing.mergeWithPrevious(blocks("x", "> [!TIP]- Title", "> body"), 1)
        assertEquals(listOf("x", "> Title", "> body"), texts(assertNotNull(header)))
    }

    @Test
    fun tabIndentsAfterTheContainerPrefix() {
        val input = blocks("> - a", "> - b", ">   - c")
        val indented = assertNotNull(BlockEditing.indent(input, 1..1, outdent = false, caret = Caret(input[1].id, 5)))
        assertEquals(listOf("> - a", ">   - b", ">     - c"), texts(indented))
        assertEquals(Caret(input[1].id, 7), indented.caret)
        val outdented = assertNotNull(BlockEditing.indent(indented.blocks, 1..1, outdent = true, caret = null))
        assertEquals(listOf("> - a", "> - b", ">   - c"), texts(outdented))
        // Not below an item of another container.
        assertNull(BlockEditing.indent(blocks("- a", "> - b"), 1..1, outdent = false, caret = null))
        val numbered = assertNotNull(BlockEditing.indent(blocks("> 1. a", "> 2. b"), 1..1, outdent = false, caret = null))
        assertEquals(listOf("> 1. a", ">   1. b"), texts(numbered))
    }

    @Test
    fun checkboxToggleInsideAContainer() {
        assertEquals(listOf("> > - [x] task"), assertNotNull(BlockEditing.toggleCheckbox(blocks("> > - [ ] task"), 0)).map { it.text })
    }

    @Test
    fun turnIntoKeepsTheContainer() {
        fun turn(text: String, kind: BlockKind) = BlockFormatting.withKind(TextWithSelection(text, text.length, text.length), kind).text
        assertEquals("> # x", turn("> x", BlockKind.Heading1))
        assertEquals("> - x", turn("> # x", BlockKind.BulletItem))
        assertEquals("> x", turn("> - x", BlockKind.Paragraph))
        assertEquals("x", turn("> x", BlockKind.Paragraph))
        assertEquals("> x", turn("> > x", BlockKind.Paragraph))
        assertEquals("> x", turn("> x", BlockKind.Quote))
        assertEquals("> > x", turn("> - x", BlockKind.Quote))
        assertEquals("> x", turn("x", BlockKind.Quote))
        assertEquals("> Title", turn("> [!NOTE] Title", BlockKind.Paragraph))
        assertEquals("> ```\nx\n```", turn("> x", BlockKind.CodeBlock))
        assertEquals("> ---", turn("> x", BlockKind.Divider))
        assertEquals(">   1. x", turn(">   - x", BlockKind.NumberedItem))
    }

    @Test
    fun leave() {
        val input = blocks("> > x")
        val result = assertNotNull(ContainerEditing.leave(input, 0, Caret(input[0].id, 5)))
        assertEquals(listOf("> x"), texts(result))
        assertEquals(Caret(input[0].id, 3), result.caret)
        assertNull(ContainerEditing.leave(blocks("x"), 0))
    }

    @Test
    fun wrapInAQuoteOrCallout() {
        val quote = ContainerEditing.wrap(blocks("a", "- b", "> c"), 0..2)
        assertEquals(listOf("> a", "> - b", "> > c"), texts(quote))
        val input = blocks("before", "a", "b")
        val callout = ContainerEditing.wrap(input, 1..2, CalloutType.Warning, BlockId("header"))
        assertEquals(listOf("before", "> [!WARNING]", "> a", "> b"), texts(callout))
        assertEquals(Caret(BlockId("header"), 12), callout.caret)
        assertOrdered(callout)
        // Inside an existing container, the new level goes inside it.
        val nested = ContainerEditing.wrap(blocks("> [!NOTE]", "> x"), 1..1, CalloutType.Tip, BlockId("inner"))
        assertEquals(listOf("> [!NOTE]", "> > [!TIP]", "> > x"), texts(nested))
    }

    @Test
    fun unwrap() {
        val callout = assertNotNull(ContainerEditing.unwrap(blocks("> [!NOTE] Title", "> body", "> > deep", "after"), 0))
        assertEquals(listOf("Title", "body", "> deep", "after"), texts(callout))
        val untitled = assertNotNull(ContainerEditing.unwrap(blocks("> [!NOTE]", "> body"), 0))
        assertEquals(listOf("body"), texts(untitled))
        val inner = assertNotNull(ContainerEditing.unwrap(blocks("> [!NOTE]", "> > [!TIP] t", "> > x", "> y"), 1))
        assertEquals(listOf("> [!NOTE]", "> t", "> x", "> y"), texts(inner))
        val plain = assertNotNull(ContainerEditing.unwrap(blocks("> a", "> b"), 0))
        assertEquals(listOf("a", "b"), texts(plain))
        assertNull(ContainerEditing.unwrap(blocks("a"), 0))
    }

    @Test
    fun typeAndFoldMenus() {
        val input = blocks("> [!NOTE]- Title", "> body")
        assertEquals("> [!CAUTION] Title", ContainerEditing.setCalloutType(input, 0, CalloutType.Caution)?.get(0)?.text)
        assertEquals("> [!NOTE]+ Title", ContainerEditing.setCalloutFold(input, 0, CalloutFold.Expanded)?.get(0)?.text)
        assertNull(ContainerEditing.setCalloutType(input, 1, CalloutType.Tip))
    }

    @Test
    fun insertCallout() {
        val input = blocks("a", "b")
        val result = ContainerEditing.insertCallout(input, 0, CalloutType.Important, BlockId("h"), BlockId("body"))
        assertEquals(listOf("a", "> [!IMPORTANT]", "> ", "b"), texts(result))
        assertEquals(Caret(BlockId("body"), 2), result.caret)
        assertOrdered(result)
        val nested = ContainerEditing.insertCallout(blocks("> x"), 0, CalloutType.Note, BlockId("h"), BlockId("body"))
        assertEquals(listOf("> x", "> > [!NOTE]", "> > "), texts(nested))
    }

    @Test
    fun copyAndPasteKeepContainers() {
        val source = blocks("> [!NOTE] Title", "> - item", "> ```\ncode\n```", "after")
        val copied = BlockEditing.copyRange(source, Caret(source[0].id, 0), Caret(source[3].id, 5))
        assertEquals("> [!NOTE] Title\n> - item\n>\n> ```\n> code\n> ```\n\nafter", copied)
        val target = blocks("")
        val pasted = BlockEditing.insertText(target, Caret(target[0].id, 0), copied) { nextId() }
        assertEquals(source.map { it.text }, texts(pasted))
    }

    @Test
    fun pastedQuotesBecomeContainerBlocks() {
        assertEquals(listOf("> [!TIP] t", "> a", "> > b"), BlockEditing.pastedBlocks("> [!tip] t\n> a\n>\n> > b"))
    }

    @Test
    fun backspaceInAnEmptyCodeBlockInAContainerLeavesAnEmptyContainerLine() {
        val input = blocks("> [!NOTE]", "> text", "> ```\n```")
        val result = BlockEditing.mergeWithPrevious(input, 2)!!
        assertEquals(listOf("> [!NOTE]", "> text", "> "), result.blocks.map { it.text })
        assertEquals(Caret(input[2].id, 2), result.caret)
        val first = blocks("> ```js\n```")
        assertEquals(listOf("> "), BlockEditing.mergeWithPrevious(first, 0)!!.blocks.map { it.text })
        val nested = blocks("> > \$\$\n\$\$")
        assertEquals(listOf("> > "), BlockEditing.mergeWithPrevious(nested, 0)!!.blocks.map { it.text })
    }

    private fun moved(blocks: List<Block>, blockIndex: Int, slot: Int): List<String>? {
        val result = ContainerEditing.move(blocks, blockIndex, slot) ?: return null
        val positions = result.map { it.position }
        assertEquals(positions.sorted(), positions, "positions follow the new order")
        return result.map { it.text }
    }

    @Test
    fun aCalloutMovesWithItsBodyAndNestedContainers() {
        val page = blocks("top", "> [!NOTE] Title", "> body", "> > [!TIP] inner", "> > tip body", "> - item", "middle", "end")
        assertEquals(1..5, ContainerEditing.movedUnit(page.map { it.text }, 1))
        assertEquals(
            listOf("top", "middle", "> [!NOTE] Title", "> body", "> > [!TIP] inner", "> > tip body", "> - item", "end"),
            moved(page, 1, 7),
        )
        assertEquals(
            listOf("> [!NOTE] Title", "> body", "> > [!TIP] inner", "> > tip body", "> - item", "top", "middle", "end"),
            moved(page, 1, 0),
        )
        assertNull(moved(page, 1, 1), "next to itself")
        assertNull(moved(page, 1, 6), "right after itself")
        assertNull(moved(page, 1, 3), "inside itself snaps back to its own place")
    }

    @Test
    fun aNestedCalloutMovesAloneWithinItsParent() {
        val page = blocks("> [!NOTE] Outer", "> > [!TIP] inner", "> > tip body", "> outer body", "> more")
        assertEquals(1..2, ContainerEditing.movedUnit(page.map { it.text }, 1))
        assertEquals(listOf("> [!NOTE] Outer", "> outer body", "> > [!TIP] inner", "> > tip body", "> more"), moved(page, 1, 4))
    }

    @Test
    fun aBodyBlockMovesAlone() {
        val page = blocks("> [!NOTE] Title", "> one", "> two", "after")
        assertEquals(2..2, ContainerEditing.movedUnit(page.map { it.text }, 2))
        assertEquals(listOf("> [!NOTE] Title", "> two", "> one", "after"), moved(page, 2, 1))
    }

    @Test
    fun aCalloutNeverLandsInsideAnotherWhereItWouldSwallowItsBody() {
        val page = blocks("> [!NOTE] Moved", "> moved body", "x", "> [!TIP] Target", "> one", "> two", "> three", "y")
        val texts = page.map { it.text }
        val unit = ContainerEditing.movedUnit(texts, 0)
        // Between "> one" and "> two": the nearest slot that fits is before the next block at a lower depth or a header.
        assertEquals(3, ContainerEditing.dropSlot(texts, unit, 4), "before the target's header is nearer")
        assertEquals(7, ContainerEditing.dropSlot(texts, unit, 6), "after the target's body is nearer")
        assertEquals(
            listOf("x", "> [!TIP] Target", "> one", "> two", "> three", "> [!NOTE] Moved", "> moved body", "y"),
            moved(page, 0, 6),
        )
        // Right before another header at its level is fine: the header closes the moved callout.
        assertEquals(3, ContainerEditing.dropSlot(texts, unit, 3))
    }

    @Test
    fun aPlainQuoteMovesAsOneAndDoesNotJoinAnotherQuote() {
        val page = blocks("> quoted", "> > nested", "> second", "a", "> other", "b")
        val texts = page.map { it.text }
        assertEquals(0..2, ContainerEditing.movedUnit(texts, 0))
        assertEquals(1..1, ContainerEditing.movedUnit(texts, 1), "a nested quote's first block takes its own quote")
        assertEquals(listOf("a", "> other", "b", "> quoted", "> > nested", "> second"), moved(page, 0, 6))
        // Right after "> other" it would join that quote, and right before it swallow it: the nearest slot outside.
        assertEquals(6, ContainerEditing.dropSlot(texts, 0..2, 5))
    }

    @Test
    fun duplicateCopiesABlockOrACalloutWithItsBodyBelowIt() {
        val page = blocks("top", "> [!NOTE]- Title", "> body", "> > [!TIP] inner", "> > tip body", "end")
        val callout = ContainerEditing.duplicate(page, 1, ::nextId)
        assertEquals(
            listOf("top", "> [!NOTE]- Title", "> body", "> > [!TIP] inner", "> > tip body", "> [!NOTE]- Title", "> body", "> > [!TIP] inner", "> > tip body", "end"),
            texts(callout),
        )
        assertOrdered(callout)
        assertEquals(callout.blocks.size, callout.blocks.map { it.id }.toSet().size, "new ids")
        assertEquals(Caret(callout.blocks[5].id, "> [!NOTE]- Title".length), callout.caret)
        val plain = ContainerEditing.duplicate(page, 5, ::nextId)
        assertEquals(listOf("top", "> [!NOTE]- Title", "> body", "> > [!TIP] inner", "> > tip body", "end", "end"), texts(plain))
        assertOrdered(plain)
        val body = ContainerEditing.duplicate(page, 2, ::nextId)
        assertEquals(listOf("> body", "> body"), texts(body).subList(2, 4), "a body block is copied alone")
    }
}
