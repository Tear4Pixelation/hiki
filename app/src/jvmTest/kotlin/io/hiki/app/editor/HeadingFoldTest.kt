package io.hiki.app.editor

import io.hiki.app.outline.PageOutline
import io.hiki.core.editing.Caret
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.HikiStore
import io.hiki.storage.SubmitResult
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Collapsible headings (docs/editor.md §16) on a real store: folding, the caret, Enter, merges, the outline's unfold. */
class HeadingFoldTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-heading-fold-test").toFile()
    private val openStores = ArrayList<HikiStore>()
    private val pageId = PageId.generate()

    @AfterTest
    fun cleanUp() {
        runBlocking { openStores.forEach { store -> runCatching { store.close() } } }
        dataDirectory.deleteRecursively()
    }

    private suspend fun TestScope.openEditor(vararg texts: String): PageEditorState {
        val store = openDesktopStore(dataDirectory).also(openStores::add)
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        val creates = texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), pageId, positions[index], text) }
        assertIs<SubmitResult.Committed>(
            store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page")) + creates),
        )
        val editing = PageEditing(HikiEditorStore(store), UndoManager(), backgroundScope, pageTitle = { "Page" }, nowMillis = { testScheduler.currentTime })
        return editing.open(pageId)
    }

    private fun PageEditorState.block(index: Int): Block = blocks[index]

    private fun PageEditorState.hiddenIndices(): List<Int> = blocks.indices.filter(::isHidden)

    @Test
    fun foldingHidesTheSectionForThisViewerAndWritesNothing() = runTest {
        val editor = openEditor("# A", "text", "## B", "more", "# C", "end")
        assertTrue(editor.isHeadingFoldable(0))
        assertFalse(editor.isHeadingFoldable(5), "a paragraph never folds")
        editor.toggleHeadingFold(editor.block(0).id)
        assertTrue(editor.isHeadingCollapsed(0))
        assertEquals(listOf(1, 2, 3), editor.hiddenIndices())
        assertEquals(listOf("# A", "text", "## B", "more", "# C", "end"), editor.blocks.map { it.text })
        editor.toggleHeadingFold(editor.block(0).id)
        assertEquals(emptyList(), editor.hiddenIndices())
    }

    @Test
    fun aHeadingWithNothingBelowItDoesNotFold() = runTest {
        val editor = openEditor("## A", "## B")
        editor.toggleHeadingFold(editor.block(0).id)
        assertFalse(editor.isHeadingCollapsed(0))
        assertEquals(emptyList(), editor.hiddenIndices())
    }

    @Test
    fun foldingMovesTheCaretOutOfTheSectionAndArrowsSkipIt() = runTest {
        val editor = openEditor("## Head", "body", "## Next")
        editor.activate(editor.block(1).id, CaretPlacement.AtOffset(2))
        editor.toggleHeadingFold(editor.block(0).id)
        assertEquals(Caret(editor.block(0).id, "## Head".length), editor.caret)
        assertTrue(editor.moveHorizontally(left = false))
        assertEquals(editor.block(2).id, editor.activeBlockId, "→ at the end of a folded heading skips its section")
    }

    @Test
    fun controlEnterInAHeadingToggles() = runTest {
        val editor = openEditor("## Head", "body")
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset(3))
        assertTrue(editor.controlEnter())
        assertTrue(editor.isHidden(1))
        assertTrue(editor.controlEnter())
        assertFalse(editor.isHidden(1))
    }

    @Test
    fun enterInACollapsedHeadingOpensItFirst() = runTest {
        val editor = openEditor("## Head", "body")
        editor.toggleHeadingFold(editor.block(0).id)
        editor.activate(editor.block(0).id, CaretPlacement.AtOffset("## Head".length))
        editor.enter()
        assertEquals(3, editor.blocks.size)
        assertEquals(emptyList(), editor.hiddenIndices(), "the new block is never folded away")
        assertEquals(editor.block(1).id, editor.activeBlockId)
    }

    @Test
    fun mergingIntoAFoldedBlockShowsItFirst() = runTest {
        val editor = openEditor("## Head", "body", "# After", "tail")
        editor.toggleHeadingFold(editor.block(0).id)
        editor.activate(editor.block(2).id, CaretPlacement.AtOffset(0))
        assertTrue(editor.backspaceAtStart())
        assertEquals(listOf("## Head", "bodyAfter", "tail"), editor.blocks.map { it.text })
        assertEquals(emptyList(), editor.hiddenIndices(), "the merged block shows")
    }

    @Test
    fun theOutlineUnfoldsTheHeadingsAroundItsTarget() = runTest {
        val editor = openEditor("# Top", "text", "## Inside", "more", "# Other")
        editor.toggleHeadingFold(editor.block(0).id)
        assertEquals(listOf(editor.block(0).id), editor.collapsedHeadingsAround(2))
        val entries = PageOutline.entries(
            ids = editor.blocks.map { it.id },
            texts = editor.blocks.map { it.text },
            structure = editor.containerStructure,
            isCollapsed = editor::isCollapsed,
            pageTitle = { null },
            collapsedHeadingsAround = editor::collapsedHeadingsAround,
        )
        val inside = entries.single { it.text == "Inside" }
        assertTrue(inside.isFolded)
        inside.foldedCallouts.forEach(editor::unfold)
        assertEquals(emptyList(), editor.hiddenIndices())
    }

    @Test
    fun foldsAreRememberedOnTheDevice() = runTest {
        val storage = io.hiki.app.data.InMemoryKeyValueStorage()
        val editor = openEditor("## Head", "body", "## Next", "more")
        editor.headingFolds = HeadingFoldMemory(storage)
        editor.toggleHeadingFold(editor.block(2).id)
        // A later session (a new memory on the same storage) opens the page with the heading still folded.
        val later = HeadingFoldMemory(storage)
        assertTrue(later.isFolded(editor.block(2).id))
        assertFalse(later.isFolded(editor.block(0).id))
        editor.headingFolds = later
        assertEquals(listOf(3), editor.hiddenIndices())
        editor.toggleHeadingFold(editor.block(2).id)
        assertFalse(HeadingFoldMemory(storage).isFolded(editor.block(2).id), "unfolding is remembered too")
    }
}
