package io.hiki.app.editor.find

import androidx.compose.ui.text.TextRange as FieldRange
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditorState
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.core.editing.Caret
import io.hiki.core.find.FindContext
import io.hiki.core.find.FindResult
import io.hiki.core.find.NotReplaceableReason
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.operations.UndoScope
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.HikiStore
import io.hiki.storage.SubmitResult
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Find & replace on a real editor and store (docs/ui-find-replace.md §6): Replace all is one operation and one undo
 * step, each Replace its own, typing is written first, read-only pages refuse, Esc restores the caret.
 */
class FindReplaceEditorTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-find-test").toFile()
    private val openStores = ArrayList<HikiStore>()
    private val pageId = PageId.generate()
    private val operations = ArrayList<List<Change>>()

    @AfterTest
    fun cleanUp() {
        runBlocking { openStores.forEach { store -> runCatching { store.close() } } }
        dataDirectory.deleteRecursively()
    }

    private class Fixture(val store: HikiStore, val editor: PageEditorState, val undoManager: UndoManager, val find: FindReplaceState) {
        val texts: List<String> get() = editor.blocks.map { it.text }
    }

    private suspend fun TestScope.open(vararg texts: String): Fixture {
        val store = openDesktopStore(dataDirectory).also(openStores::add)
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        val creates = texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), pageId, positions[index], text) }
        assertIs<SubmitResult.Committed>(store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page")) + creates))
        val delegate = HikiEditorStore(store)
        val recording = object : io.hiki.app.editor.EditorStore by delegate {
            override fun enqueue(changes: List<Change>): Deferred<SubmitResult> = enqueue(changes, null)
            override fun enqueue(changes: List<Change>, staleTextFallback: List<Change>?): Deferred<SubmitResult> {
                operations.add(changes)
                return delegate.enqueue(changes, staleTextFallback)
            }
        }
        val undoManager = UndoManager()
        val editing = PageEditing(recording, undoManager, backgroundScope, pageTitle = { "Page" }, nowMillis = { testScheduler.currentTime })
        val editor = editing.open(pageId)
        editor.reloadFromStore()
        val find = FindReplaceState(PageEditorFindTarget(editor), FindContext(pageTitle = { null }))
        return Fixture(store, editor, undoManager, find)
    }

    private suspend fun TestScope.settle(fixture: Fixture) {
        testScheduler.runCurrent()
        fixture.editor.flush()
        testScheduler.runCurrent()
    }

    private fun PageEditorState.type(text: String) {
        val selection = blockField.selection
        blockField.edit {
            replace(selection.min, selection.max, text)
            this.selection = FieldRange(selection.min + text.length)
        }
        syncFromField()
    }

    @Test
    fun replaceAllIsOneOperationAndOneUndoStep() = runTest {
        val fixture = open("old **old** one", "nothing", "```\nold()\n```")
        settle(fixture)
        val find = fixture.find
        find.open()
        find.setQueryText("old")
        assertEquals(3, find.matches.size)
        assertEquals("1 of 3", find.countLabel)
        find.replacement = "new"
        val outcome = assertNotNull(find.replaceAll())
        assertEquals(3, outcome.replaced)
        assertEquals(listOf("new **new** one", "nothing", "```\nnew()\n```"), fixture.texts)
        settle(fixture)
        val replaceOperations = operations.filter { changes -> changes.all { it is Change.BlockEditText } }
        assertEquals(1, replaceOperations.size, "one operation")
        assertEquals(2, replaceOperations.single().size, "one block.editText per changed block")
        assertEquals("No results", find.countLabel)
        val groups = fixture.undoManager.undoGroups(UndoScope.OnPage(pageId))
        assertEquals(1, groups.size)
        assertIs<HistoryOutcome.Applied>(fixture.editor.undo())
        assertEquals(listOf("old **old** one", "nothing", "```\nold()\n```"), fixture.texts)
    }

    @Test
    fun eachReplaceIsItsOwnUndoStepAndMovesToTheNextMatch() = runTest {
        val fixture = open("a x b x c x")
        settle(fixture)
        val find = fixture.find
        find.open()
        find.setQueryText("x")
        find.replacement = "yy"
        assertEquals(0, find.currentIndex)
        assertNotNull(find.replace())
        assertEquals("a yy b x c x", fixture.texts.single())
        assertEquals("1 of 2", find.countLabel, "the next match (the second x) is current")
        assertNotNull(find.replace())
        assertEquals("a yy b yy c x", fixture.texts.single())
        settle(fixture)
        assertEquals(2, fixture.undoManager.undoGroups(UndoScope.OnPage(pageId)).size)
        assertIs<HistoryOutcome.Applied>(fixture.editor.undo())
        assertEquals("a yy b x c x", fixture.texts.single())
    }

    @Test
    fun typingIsWrittenBeforeTheReplaceAndTheFieldFollows() = runTest {
        val fixture = open("hello")
        settle(fixture)
        val editor = fixture.editor
        val block = editor.blocks.single().id
        editor.activate(block, CaretPlacement.AtOffset(5))
        editor.type(" world")
        val find = fixture.find
        find.open()
        find.setQueryText("world")
        assertEquals(1, find.matches.size, "the search sees the text being typed")
        find.replacement = "there"
        find.replaceAll()
        assertEquals("hello there", editor.blockField.text.toString())
        settle(fixture)
        assertEquals(2, fixture.undoManager.undoGroups(UndoScope.OnPage(pageId)).size, "typing, then the replace")
    }

    @Test
    fun readOnlyPagesFindButRefuseReplacing() = runTest {
        val fixture = open("x")
        settle(fixture)
        fixture.editor.readOnly = true
        val find = fixture.find
        find.open(expand = true)
        assertTrue(!find.expanded, "the replace row can't open")
        find.setQueryText("x")
        assertEquals(1, find.matches.size)
        assertEquals(NotReplaceableReason.ReadOnly, find.currentNotReplaceable)
        assertNull(find.replace())
        assertNull(find.replaceAll())
        assertEquals("x", fixture.texts.single())
    }

    @Test
    fun invalidRegexShowsInTheCountSlot() = runTest {
        val fixture = open("text")
        val find = fixture.find
        find.open()
        find.toggleRegex()
        find.setQueryText("(unclosed")
        assertIs<FindResult.InvalidPattern>(find.result)
        assertEquals("Invalid", find.countLabel)
        assertNotNull(find.errorMessage)
    }

    @Test
    fun closeRestoresTheCaretMappedThroughReplacements() = runTest {
        val fixture = open("one two three")
        settle(fixture)
        val editor = fixture.editor
        val block = editor.blocks.single().id
        editor.activate(block, CaretPlacement.AtOffset(9))
        val find = fixture.find
        find.open()
        find.setQueryText("one")
        find.replacement = "1"
        find.replaceAll()
        editor.deactivate()
        find.close()
        assertEquals(Caret(block, 7), editor.caret, "the caret after \"two \" moved with the text")
        assertIs<FindResult.Empty>(find.result)
    }

    @Test
    fun replaceInAnEmbeddedBlockEditsItsSourcePageInTheSameUndoStep() = runTest {
        val sourcePage = PageId.generate()
        val sourceBlock = BlockId.generate()
        val embedText = io.hiki.core.embeds.EmbedConfigCodec.render(
            io.hiki.core.embeds.EmbedConfig(io.hiki.core.embeds.EmbedSource.WholePage(sourcePage)),
        )
        val fixture = open("here x", embedText)
        val store = fixture.store
        assertIs<SubmitResult.Committed>(
            store.writer.submit(
                listOf(
                    Change.PageCreate(sourcePage, null, FractionalIndex.between(null, null), "Deploy guide"),
                    Change.BlockCreate(sourceBlock, sourcePage, FractionalIndex.between(null, null), "there x"),
                ),
            ),
        )
        settle(fixture)
        val sourceBlocks = store.loadBlocks(sourcePage)
        val context = FindContext(pageTitle = { null }, embedded = { io.hiki.core.find.FindEmbeddedBlocks(sourcePage, sourceBlocks, editable = true) })
        val find = FindReplaceState(PageEditorFindTarget(fixture.editor), context, InMemoryFindScopeStore(io.hiki.core.find.FindScope(embeddedBlocks = true)))
        find.open()
        find.setQueryText("x")
        assertEquals(2, find.matches.size)
        find.replacement = "y"
        val outcome = assertNotNull(find.replaceAll())
        assertEquals(2, outcome.replaced)
        assertEquals(mapOf(sourcePage to 1), outcome.replacedInOtherPages)
        settle(fixture)
        assertEquals("there y", store.loadBlocks(sourcePage).single().text)
        assertEquals("here y", fixture.texts.first())
        assertEquals(1, fixture.undoManager.undoGroups(UndoScope.OnPage(pageId)).size)
        assertIs<HistoryOutcome.Applied>(fixture.editor.undo())
        settle(fixture)
        assertEquals("there x", store.loadBlocks(sourcePage).single().text)
        assertEquals("here x", fixture.texts.first())
    }
}
