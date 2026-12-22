package io.hiki.app.comments

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.NativeClipboard
import androidx.compose.ui.platform.asAwtTransferable
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditor
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.editorContextMenuGroups
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.app.theme.HikiTheme
import io.hiki.core.comments.ThreadId
import io.hiki.core.editing.Caret
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A clipboard of the test's own (the system clipboard is shared and may be missing on a headless machine). */
@OptIn(ExperimentalComposeUiApi::class)
private class CutPasteTestClipboard : Clipboard {
    var entry: ClipEntry? = null

    val text: String? get() = entry?.asAwtTransferable?.getTransferData(DataFlavor.stringFlavor) as? String

    fun setText(text: String) {
        entry = ClipEntry(StringSelection(text))
    }

    override suspend fun getClipEntry(): ClipEntry? = entry

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        entry = clipEntry
    }

    override val nativeClipboard: NativeClipboard get() = this
}

/**
 * Cut and Paste from the editor's menu on a page that shows comments (docs/comments.md §4.2): the comments layer gives
 * the editor the page's threads, the system clipboard gets plain Markdown, and the cut blocks' threads follow the paste
 * until it is undone.
 */
@OptIn(ExperimentalTestApi::class)
class CutPasteCommentsUiTest {
    private val dataDirectory = File("build/test-tmp/cut-paste-comments-ui-${System.nanoTime()}").apply { mkdirs() }
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var store: SqliteHikiStore
    private val pageId = PageId.generate()
    private val clipboard = CutPasteTestClipboard()

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { runCatching { store.close() } }
        dataDirectory.deleteRecursively()
    }

    private fun openEditor(texts: List<String>): PageEditorState = runBlocking {
        store = openDesktopStore(dataDirectory) as SqliteHikiStore
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        val creates = texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), pageId, positions[index], text) }
        store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Trip")) + creates)
        val editing = PageEditing(HikiEditorStore(store), UndoManager(), sessionScope, pageTitle = { "Trip" })
        val editor = editing.open(pageId)
        withTimeout(5_000) { while (editor.blocks.size < texts.size) delay(5) }
        editor
    }

    @Test
    fun menuCutAndPasteCarryTheThreadsAndUndoTakesThemBack() = runComposeUiTest {
        val editor = openEditor(listOf("Intro", "Alpha beta", "Gamma", "Outro"))
        val repository = StoreCommentsRepository(store, CommentIdentity.LOCAL, accessPolicy = { null })
        val gammaId = editor.blocks[2].id
        val textThread = runBlocking { assertIs<CommentCall.Ok<ThreadId>>(repository.createThread(pageId, CommentTarget.Text(editor.blocks[1].id, 6, 10), "Which beta?")).value }
        val blockThread = runBlocking { assertIs<CommentCall.Ok<ThreadId>>(repository.createThread(pageId, CommentTarget.Block(gammaId), "Check")).value }

        var comments: PageComments? = null
        var uiScope: CoroutineScope? = null
        setContent {
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                HikiTheme(darkTheme = false) {
                    val scope = rememberCoroutineScope().also { uiScope = it }
                    val pageComments = remember { PageComments(pageId, repository, scope, messages = { _, _, _ -> }, copyText = {}, pageTitle = { "Trip" }).also { comments = it } }
                    LaunchedEffect(pageComments) { pageComments.collect() }
                    PageEditor(
                        editor = editor,
                        pageTitle = { null },
                        onOpenPage = {},
                        onHistoryShortcut = { false },
                        contentPadding = PaddingValues(start = 40.dp, end = 400.dp, top = 16.dp, bottom = 16.dp),
                        linkablePages = emptyList(),
                        storedTitle = "Trip",
                        modifier = Modifier.size(1_200.dp, 500.dp),
                        header = { Text("Header") },
                        listState = LazyListState(),
                        comments = pageComments,
                        commentsLayout = CommentsGeometry(40.dp, 400.dp, 720.dp, CommentsLane.Cards),
                    )
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { comments!!.loaded && comments!!.threads.size == 2 }

        fun menuItem(text: String) =
            editorContextMenuGroups(editor, clipboard, uiScope!!, pasteAvailable = true, onOpenLinkPicker = {}).flatten().single { it.text == text }

        fun placementOf(threadId: ThreadId) = comments!!.threads.single { it.id == threadId }.placement

        runOnIdle {
            editor.activate(editor.blocks[1].id, CaretPlacement.AtOffset(0))
            editor.extendSelectionTo(Caret(gammaId, 5))
        }
        waitForIdle()
        runOnIdle { menuItem("Cut").onClick() }
        waitUntil(timeoutMillis = 5_000) { clipboard.text != null }
        assertEquals("Alpha beta\n\nGamma", clipboard.text, "the system clipboard holds plain Markdown")
        assertEquals(listOf("Intro", "", "Outro"), runOnIdle { editor.blocks.map { it.text } })
        waitUntil(timeoutMillis = 5_000) { placementOf(blockThread) == ThreadPlacement.Orphaned }

        runOnIdle { editor.activate(editor.blocks[2].id, CaretPlacement.AtOffset(5)) }
        waitForIdle()
        runOnIdle { menuItem("Paste").onClick() }
        waitUntil(timeoutMillis = 5_000) { editor.blocks.size == 4 }
        assertEquals(listOf("Intro", "", "OutroAlpha beta", "Gamma"), runOnIdle { editor.blocks.map { it.text } })
        val outroId = runOnIdle { editor.blocks[2].id }
        val pastedGammaId = runOnIdle { editor.blocks[3].id }
        waitUntil(timeoutMillis = 5_000) { placementOf(blockThread) == ThreadPlacement.OnBlock(pastedGammaId) }
        waitUntil(timeoutMillis = 5_000) { placementOf(textThread) == ThreadPlacement.OnText(outroId, 11, 15) }

        // Undo of the paste: one step, the threads go back with it. On the test thread, not the composition's scope: the
        // test's effect dispatcher is unconfined, so an undo launched there resumes on the store writer's thread after
        // its flush and runs the composition's queued frame work there, beside the test thread's layout (a crash:
        // "Detected multithreaded access to SnapshotStateObserver"). The app's own UI scope is confined to its thread.
        assertIs<HistoryOutcome.Applied>(runBlocking { editor.undo() })
        waitUntil(timeoutMillis = 5_000) { editor.blocks.size == 3 }
        waitUntil(timeoutMillis = 5_000) { placementOf(blockThread) == ThreadPlacement.Orphaned }
        assertEquals(gammaId, comments!!.threads.single { it.id == blockThread }.stored.blockId)
    }
}
