package io.hiki.core.operations

import io.hiki.core.editing.Caret
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.InlineParser
import io.hiki.core.model.Block
import io.hiki.core.model.blockOrder
import io.hiki.core.operations.OperationFixtures.Companion.page
import io.hiki.core.operations.OperationFixtures.Companion.position
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CompoundEditsTest {
    private val fixtures = OperationFixtures()
    private val pageId = fixtures.pageId()

    private fun blocks(vararg texts: String): List<Block> {
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        return texts.mapIndexed { index, text -> Block(fixtures.blockId(), pageId, positions[index], text) }
    }

    private fun stateWith(blocks: List<Block>) = InMemoryStateView(listOf(page(pageId)), blocks)

    private fun visibleBlocks(view: InMemoryStateView): List<Block> =
        view.allBlocks.filter { it.pageId == pageId && !it.deleted }.sortedWith(blockOrder)

    /**
     * Applies [edit] (each chunk as one operation), checks the stored blocks match the editor's result, then undoes
     * everything and checks the state is back to the start.
     */
    private suspend fun assertAppliesAndUndoes(initial: List<Block>, edit: CompoundEdit): InMemoryStateView {
        val view = stateWith(initial)
        val original = view.snapshot()
        val applied = edit.operations.map { changes -> view.applyOrFail(fixtures.operation(changes)) }
        assertEquals(edit.result.blocks, visibleBlocks(view).map { it.copy(textState = null) })
        for (operation in applied.asReversed()) assertIs<UndoPlan.Ready>(view.undo(operation, fixtures))
        assertEquals(logicalState(original, original), logicalState(view.snapshot(), original))
        return view
    }

    @Test
    fun splitIsEditThenCreate() = runTest {
        val initial = blocks("hello world", "next")
        val edit = CompoundEdits.split(initial, 0, 5, fixtures.blockId())
        val changes = edit.operations.single()
        assertIs<Change.BlockEditText>(changes[0])
        assertIs<Change.BlockCreate>(changes[1])
        assertEquals(2, changes.size)
        assertAppliesAndUndoes(initial, edit)
    }

    @Test
    fun mergeIsEditThenDelete() = runTest {
        val initial = blocks("hello", " world")
        val edit = CompoundEdits.mergeWithPrevious(initial, 1)!!
        val changes = edit.operations.single()
        assertEquals(Change.BlockEditText(initial[0].id, "hello world", 0), changes[0])
        assertEquals(Change.BlockDelete(initial[1].id), changes[1])
        assertAppliesAndUndoes(initial, edit)
        assertAppliesAndUndoes(initial, CompoundEdits.mergeWithNext(initial, 0)!!)
    }

    @Test
    fun deleteRangeAcrossBlocks() = runTest {
        val initial = blocks("one", "two", "three")
        val edit = CompoundEdits.deleteRange(initial, Caret(initial[0].id, 1), Caret(initial[2].id, 2))
        assertEquals(listOf("oree"), edit.result.blocks.map { it.text })
        assertAppliesAndUndoes(initial, edit)
    }

    @Test
    fun pasteIsEditThenCreates() = runTest {
        val initial = blocks("start end", "after")
        val edit = CompoundEdits.paste(initial, Caret(initial[0].id, 6), "A\n\nB\n\nC", fixtures::blockId)
        val changes = edit.operations.single()
        assertIs<Change.BlockEditText>(changes.first())
        assertEquals(2, changes.count { it is Change.BlockCreate })
        assertAppliesAndUndoes(initial, edit)
    }

    @Test
    fun largePasteIsChunkedIntoSeveralOperations() = runTest {
        val initial = blocks("x")
        val pasted = (1..700).joinToString("\n\n") { "line $it" }
        val edit = CompoundEdits.paste(initial, Caret(initial[0].id, 1), pasted, fixtures::blockId)
        assertEquals(listOf(500, 200), edit.operations.map { it.size })
        assertAppliesAndUndoes(initial, edit)
    }

    @Test
    fun insertSubpageCreatesThePageThenLinks() = runTest {
        val initial = blocks("see ")
        val newPageId = fixtures.pageId()
        val edit = CompoundEdits.insertSubpage(initial, Caret(initial[0].id, 4), pageId, newPageId, "Child", position("a0"))
        val changes = edit.operations.single()
        assertEquals(Change.PageCreate(newPageId, pageId, position("a0"), "Child"), changes[0])
        val linkEdit = assertIs<Change.BlockEditText>(changes[1])
        assertTrue(linkEdit.text.contains("hiki:page/$newPageId"))
        assertEquals(Caret(initial[0].id, linkEdit.text.length), edit.result.caret)
        val view = assertAppliesAndUndoes(initial, edit)
        assertTrue(view.page(newPageId)!!.deleted, "undo sends the new page to the trash")
    }

    @Test
    fun subpageReplacingTheSlashQueryIsOneOperationAndOneUndo() = runTest {
        val initial = blocks("see /pag")
        val newPageId = fixtures.pageId()
        val at = Caret(initial[0].id, 4)
        val edit = CompoundEdits.insertSubpage(initial, at, pageId, newPageId, "Untitled", position("a0"), replacedEnd = 8)
        val link = InlineParser.pageLink("Untitled", newPageId)
        assertEquals(
            listOf(
                Change.PageCreate(newPageId, pageId, position("a0"), "Untitled"),
                Change.BlockEditText(initial[0].id, "see $link", 0),
            ),
            edit.operations.single(),
        )
        assertEquals(Caret(initial[0].id, 4 + link.length), edit.result.caret)
        val view = assertAppliesAndUndoes(initial, edit)
        assertTrue(view.page(newPageId)!!.deleted)
    }

    @Test
    fun pageLinkReplacesTheTypedBracketsAndQuery() = runTest {
        val initial = blocks("see [[road and more")
        val target = fixtures.pageId()
        val edit = CompoundEdits.insertPageLink(initial, Caret(initial[0].id, 4), 10, target, "Road [map]")
        val link = "[Road \\[map\\]](hiki:page/$target)"
        assertEquals(listOf(Change.BlockEditText(initial[0].id, "see $link and more", 0)), edit.operations.single())
        assertEquals(Caret(initial[0].id, 4 + link.length), edit.result.caret)
        assertAppliesAndUndoes(initial, edit)
    }

    @Test
    fun slashBlockKindRemovesTheQueryAndTurnsTheBlock() = runTest {
        val initial = blocks("Plan /h1", "next")
        val edit = CompoundEdits.applySlashBlockKind(initial, 0, 5, 8, BlockKind.Heading1, fixtures.blockId())
        assertEquals(listOf(Change.BlockEditText(initial[0].id, "# Plan ", 0)), edit.operations.single())
        assertEquals(Caret(initial[0].id, 7), edit.result.caret)
        assertAppliesAndUndoes(initial, edit)
    }

    @Test
    fun slashListKindKeepsTheIndentationAndCodeBlockGetsFences() = runTest {
        val list = blocks("  - item /num")
        val numbered = CompoundEdits.applySlashBlockKind(list, 0, 9, 13, BlockKind.NumberedItem, fixtures.blockId())
        assertEquals("  1. item ", numbered.result.blocks.single().text)
        val code = blocks("/code")
        val fenced = CompoundEdits.applySlashBlockKind(code, 0, 0, 5, BlockKind.CodeBlock, fixtures.blockId())
        assertEquals("```\n\n```", fenced.result.blocks.single().text)
        assertEquals(Caret(code[0].id, 4), fenced.result.caret, "the caret is inside the fences")
        assertAppliesAndUndoes(code, fenced)
    }

    @Test
    fun slashDividerInAnEmptyBlockBecomesTheDividerWithAParagraphBelow() = runTest {
        val initial = blocks("/div", "after")
        val newBlockId = fixtures.blockId()
        val edit = CompoundEdits.applySlashBlockKind(initial, 0, 0, 4, BlockKind.Divider, newBlockId)
        assertEquals(listOf("---", "", "after"), edit.result.blocks.map { it.text })
        assertEquals(Caret(newBlockId, 0), edit.result.caret)
        val changes = edit.operations.single()
        assertEquals(Change.BlockEditText(initial[0].id, "---", 0), changes[0])
        assertIs<Change.BlockCreate>(changes[1])
        assertAppliesAndUndoes(initial, edit)
    }

    @Test
    fun slashDividerInABlockWithTextGoesBelowIt() = runTest {
        val initial = blocks("text /div more")
        val newBlockId = fixtures.blockId()
        val edit = CompoundEdits.applySlashBlockKind(initial, 0, 5, 9, BlockKind.Divider, newBlockId)
        assertEquals(listOf("text  more", "---"), edit.result.blocks.map { it.text })
        assertEquals(Caret(initial[0].id, 5), edit.result.caret)
        assertAppliesAndUndoes(initial, edit)
    }

    @Test
    fun indentIsOneTextEditPerMovedItem() = runTest {
        val initial = blocks("- a", "- b", "  - b.1", "- c")
        val edit = CompoundEdits.indent(initial, 1..1, outdent = false, caret = Caret(initial[1].id, 3))!!
        assertEquals(
            listOf(
                Change.BlockEditText(initial[1].id, "  - b", 0),
                Change.BlockEditText(initial[2].id, "    - b.1", 0),
            ),
            edit.operations.single(),
        )
        assertEquals(Caret(initial[1].id, 5), edit.result.caret)
        assertAppliesAndUndoes(initial, edit)
        assertAppliesAndUndoes(edit.result.blocks, CompoundEdits.indent(edit.result.blocks, 1..2, outdent = true, caret = null)!!)
    }

    @Test
    fun checkboxToggleIsATextEdit() = runTest {
        val initial = blocks("- [ ] task")
        val edit = CompoundEdits.toggleCheckbox(initial, 0)!!
        assertEquals(listOf(Change.BlockEditText(initial[0].id, "- [x] task", 0)), edit.operations.single())
        assertAppliesAndUndoes(initial, edit)
    }

    @Test
    fun enterInCodeBlockIsATextEditAndExitIsACreate() = runTest {
        val initial = blocks("```\ncode\n\n```")
        val exit = CompoundEdits.enter(initial, 0, 9, 9, fixtures.blockId())
        val changes = exit.operations.single()
        assertEquals(Change.BlockEditText(initial[0].id, "```\ncode\n```", 0), changes[0])
        assertIs<Change.BlockCreate>(changes[1])
        assertAppliesAndUndoes(initial, exit)
        assertAppliesAndUndoes(initial, CompoundEdits.exitCodeBlock(initial, 0, fixtures.blockId()))
    }

    @Test
    fun mergeIntoCodeBlockChangesNothing() {
        val initial = blocks("```\ncode\n```", "text")
        val edit = CompoundEdits.mergeWithPrevious(initial, 1)!!
        assertTrue(edit.changes.isEmpty())
        assertEquals(Caret(initial[0].id, 8), edit.result.caret)
    }
}
