package io.hiki.app.comments

import io.hiki.app.editor.CaretPlacement
import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditorState
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.core.comments.ThreadId
import io.hiki.core.editing.Caret
import io.hiki.core.model.BlockId
import io.hiki.core.model.CommentThreadRow
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.HikiStore
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Cut and paste carries comments (docs/comments.md §4.2 "Cut and paste"): a paste of a cut in the same workspace
 * re-attaches the cut blocks' threads to the pasted blocks in the paste's own undo step; copy, Duplicate, external
 * text and another workspace never do. Real editor, real store, the real comments data layer.
 */
class CutPasteCommentsTest {
    private val dataDirectory = File("build/test-tmp/cut-paste-comments-${System.nanoTime()}").apply { mkdirs() }
    private val openStores = ArrayList<HikiStore>()

    @AfterTest
    fun cleanUp() {
        runBlocking { openStores.forEach { store -> runCatching { store.close() } } }
        dataDirectory.deleteRecursively()
    }

    private class Workspace(val store: HikiStore, val editing: PageEditing, val repository: StoreCommentsRepository)

    private inner class Fixture(val workspace: Workspace, val pageId: PageId, val editor: PageEditorState) {
        val texts: List<String> get() = editor.blocks.map { it.text }

        fun block(index: Int): BlockId = editor.blocks[index].id
    }

    private suspend fun TestScope.workspace(name: String): Workspace {
        val store = openDesktopStore(File(dataDirectory, name).apply { mkdirs() }).also(openStores::add)
        val editing = PageEditing(HikiEditorStore(store), UndoManager(), backgroundScope, pageTitle = { "Page" })
        return Workspace(store, editing, StoreCommentsRepository(store, CommentIdentity.LOCAL, accessPolicy = { null }))
    }

    /** A page with blocks [texts] in [workspace], opened, its editor re-anchoring the page's threads (as CommentsLayer sets it). */
    private suspend fun open(workspace: Workspace, vararg texts: String): Fixture {
        val pageId = PageId.generate()
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        val creates = texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), pageId, positions[index], text) }
        workspace.store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page")) + creates)
        val editor = workspace.editing.open(pageId)
        // What CommentsLayer gives the editor: the page's synced thread rows, read fresh each time.
        editor.commentThreads = { runBlocking { storedThreads(workspace, pageId) } }
        return Fixture(workspace, pageId, editor)
    }

    private suspend fun storedThreads(workspace: Workspace, pageId: PageId): List<CommentThreadRow> =
        workspace.repository.threads(pageId).first().map { it.stored }

    private suspend fun thread(workspace: Workspace, pageId: PageId, threadId: ThreadId): CommentThread =
        workspace.repository.threads(pageId).first().single { it.id == threadId }

    private suspend fun comment(fixture: Fixture, target: CommentTarget): ThreadId =
        assertIs<CommentCall.Ok<ThreadId>>(fixture.workspace.repository.createThread(fixture.pageId, target, "Look")).value

    /** Selects from the start of block [from] to the end of block [to], as Shift+click or a drag would. */
    private fun PageEditorState.selectBlocks(from: Int, to: Int) {
        activate(blocks[from].id, CaretPlacement.AtOffset(0))
        extendSelectionTo(Caret(blocks[to].id, blocks[to].text.length))
    }

    /** Cut, as the menus do it (Markdown to the system clipboard, then delete): returns what the clipboard got. */
    private fun PageEditorState.cut(): String {
        val markdown = selectionMarkdown()!!
        deleteSelection()
        return markdown
    }

    /** "Alpha beta" with a text thread on "beta", "Gamma" with a block thread, between "Intro" and "Outro". */
    private suspend fun TestScope.commentedPage(): Triple<Fixture, ThreadId, ThreadId> {
        val fixture = open(workspace("main"), "Intro", "Alpha beta", "Gamma", "Outro")
        val textThread = comment(fixture, CommentTarget.Text(fixture.block(1), 6, 10))
        val blockThread = comment(fixture, CommentTarget.Block(fixture.block(2)))
        return Triple(fixture, textThread, blockThread)
    }

    @Test
    fun aPasteOfACutReattachesItsThreadsAndUndoOfThePasteTakesThemBack() = runTest {
        val (fixture, textThread, blockThread) = commentedPage()
        val editor = fixture.editor
        val gammaId = fixture.block(2)
        editor.selectBlocks(1, 2)
        val markdown = editor.cut()
        assertEquals("Alpha beta\n\nGamma", markdown, "the system clipboard gets plain Markdown")
        assertEquals(listOf("Intro", "", "Outro"), fixture.texts)
        editor.flush()
        assertEquals(ThreadPlacement.Orphaned, thread(fixture.workspace, fixture.pageId, blockThread).placement)

        editor.activate(fixture.block(2), CaretPlacement.AtOffset(5))
        editor.paste(markdown)
        assertEquals(listOf("Intro", "", "OutroAlpha beta", "Gamma"), fixture.texts)
        editor.flush()
        val outroId = fixture.block(2)
        val pastedGammaId = fixture.block(3)
        assertNotEquals(gammaId, pastedGammaId)
        assertEquals(ThreadPlacement.OnText(outroId, 11, 15), thread(fixture.workspace, fixture.pageId, textThread).placement)
        assertEquals(ThreadPlacement.OnBlock(pastedGammaId), thread(fixture.workspace, fixture.pageId, blockThread).placement)

        // One undo step takes the paste and the re-anchoring back.
        assertIs<HistoryOutcome.Applied>(editor.undo())
        editor.flush()
        assertEquals(listOf("Intro", "", "Outro"), fixture.texts)
        assertEquals(ThreadPlacement.Orphaned, thread(fixture.workspace, fixture.pageId, blockThread).placement)
        assertEquals(gammaId, thread(fixture.workspace, fixture.pageId, blockThread).stored.blockId)
        // Undo of the cut too: the threads are where they started.
        assertIs<HistoryOutcome.Applied>(editor.undo())
        editor.flush()
        assertEquals(listOf("Intro", "Alpha beta", "Gamma", "Outro"), fixture.texts)
        assertEquals(ThreadPlacement.OnText(fixture.block(1), 6, 10), thread(fixture.workspace, fixture.pageId, textThread).placement)
        assertEquals(ThreadPlacement.OnBlock(gammaId), thread(fixture.workspace, fixture.pageId, blockThread).placement)
    }

    @Test
    fun aPasteOfACutOnAnotherPageOfTheWorkspaceTakesTheThreadsAlong() = runTest {
        val (fixture, textThread, blockThread) = commentedPage()
        fixture.editor.selectBlocks(1, 2)
        val markdown = fixture.editor.cut()
        fixture.editor.flush()
        val other = open(fixture.workspace, "Elsewhere")
        other.editor.activate(other.block(0), CaretPlacement.AtOffset(9))
        other.editor.paste(markdown)
        other.editor.flush()
        assertEquals(listOf("ElsewhereAlpha beta", "Gamma"), other.texts)
        assertEquals(ThreadPlacement.OnText(other.block(0), 15, 19), thread(fixture.workspace, other.pageId, textThread).placement)
        assertEquals(ThreadPlacement.OnBlock(other.block(1)), thread(fixture.workspace, other.pageId, blockThread).placement)
        assertTrue(storedThreads(fixture.workspace, fixture.pageId).isEmpty(), "the threads left the cut's page")
    }

    @Test
    fun copyAndPasteNeverCopiesComments() = runTest {
        val (fixture, textThread, blockThread) = commentedPage()
        val editor = fixture.editor
        editor.selectBlocks(1, 2)
        val markdown = editor.selectionMarkdown()!!
        editor.activate(fixture.block(3), CaretPlacement.AtOffset(5))
        editor.paste(markdown)
        editor.flush()
        assertEquals(listOf("Intro", "Alpha beta", "Gamma", "OutroAlpha beta", "Gamma"), fixture.texts)
        assertEquals(ThreadPlacement.OnText(fixture.block(1), 6, 10), thread(fixture.workspace, fixture.pageId, textThread).placement)
        assertEquals(ThreadPlacement.OnBlock(fixture.block(2)), thread(fixture.workspace, fixture.pageId, blockThread).placement)
    }

    @Test
    fun duplicateNeverCopiesComments() = runTest {
        val (fixture, _, blockThread) = commentedPage()
        val gammaId = fixture.block(2)
        assertTrue(fixture.editor.duplicateBlock(gammaId))
        fixture.editor.flush()
        assertEquals(listOf("Intro", "Alpha beta", "Gamma", "Gamma", "Outro"), fixture.texts)
        assertEquals(ThreadPlacement.OnBlock(gammaId), thread(fixture.workspace, fixture.pageId, blockThread).placement)
        assertEquals(2, storedThreads(fixture.workspace, fixture.pageId).size)
    }

    @Test
    fun externalTextAndASecondPasteDoNotReattach() = runTest {
        val (fixture, textThread, blockThread) = commentedPage()
        val editor = fixture.editor
        val gammaId = fixture.block(2)
        editor.selectBlocks(1, 2)
        val markdown = editor.cut()
        // Text from elsewhere (or copied since) is not the cut.
        editor.activate(fixture.block(2), CaretPlacement.AtOffset(5))
        editor.paste("Alpha beta\n\nGamma!")
        editor.flush()
        assertEquals(gammaId, thread(fixture.workspace, fixture.pageId, blockThread).stored.blockId)
        assertEquals(ThreadPlacement.Orphaned, thread(fixture.workspace, fixture.pageId, blockThread).placement)
        // The cut itself still carries them; a second paste of it is a copy.
        editor.activate(fixture.block(0), CaretPlacement.AtOffset(5))
        editor.paste(markdown)
        editor.flush()
        val firstPaste = editor.blocks.single { it.text == "Gamma" }.id
        assertEquals(ThreadPlacement.OnBlock(firstPaste), thread(fixture.workspace, fixture.pageId, blockThread).placement)
        assertEquals(ThreadPlacement.OnText(fixture.block(0), 11, 15), thread(fixture.workspace, fixture.pageId, textThread).placement)
        // Pasted again (with Windows line breaks, as some platforms give it): a copy, the threads stay.
        val last = editor.blocks.last()
        editor.activate(last.id, CaretPlacement.AtOffset(last.text.length))
        editor.paste(markdown.replace("\n", "\r\n"))
        editor.flush()
        assertEquals(ThreadPlacement.OnBlock(firstPaste), thread(fixture.workspace, fixture.pageId, blockThread).placement)
        assertEquals(ThreadPlacement.OnText(fixture.block(0), 11, 15), thread(fixture.workspace, fixture.pageId, textThread).placement)
    }

    @Test
    fun aPasteIntoAnotherWorkspaceLeavesTheThreads() = runTest {
        val (fixture, _, blockThread) = commentedPage()
        val gammaId = fixture.block(2)
        fixture.editor.selectBlocks(1, 2)
        val markdown = fixture.editor.cut()
        fixture.editor.flush()
        val elsewhere = open(workspace("other"), "Elsewhere")
        elsewhere.editor.activate(elsewhere.block(0), CaretPlacement.AtOffset(9))
        elsewhere.editor.paste(markdown)
        elsewhere.editor.flush()
        assertEquals(listOf("ElsewhereAlpha beta", "Gamma"), elsewhere.texts)
        assertTrue(storedThreads(elsewhere.workspace, elsewhere.pageId).isEmpty())
        assertEquals(gammaId, thread(fixture.workspace, fixture.pageId, blockThread).stored.blockId)
    }

    @Test
    fun undoOfTheCutBeforeThePasteMakesItACopy() = runTest {
        val (fixture, _, blockThread) = commentedPage()
        val editor = fixture.editor
        val gammaId = fixture.block(2)
        editor.selectBlocks(1, 2)
        val markdown = editor.cut()
        editor.flush()
        assertIs<HistoryOutcome.Applied>(editor.undo())
        editor.flush()
        editor.activate(fixture.block(3), CaretPlacement.AtOffset(5))
        editor.paste(markdown)
        editor.flush()
        assertEquals(ThreadPlacement.OnBlock(gammaId), thread(fixture.workspace, fixture.pageId, blockThread).placement)
    }
}
