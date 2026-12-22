package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.select.BLOCK_SELECT_TOOLBAR_TAG
import io.hiki.app.properties.StorePageProperties
import io.hiki.app.theme.HikiTheme
import io.hiki.core.markdown.BlockKind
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
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Select mode (docs/select-blocks.md): entering, clicks, keys, and the toolbar's actions as one undo step each. */
@OptIn(ExperimentalTestApi::class)
class SelectModeUiTest {
    private val dataDirectory = File("build/test-tmp/select-mode-${System.nanoTime()}").apply { mkdirs() }
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var store: SqliteHikiStore
    private val pageId = PageId.generate()
    private val otherPageId = PageId.generate()
    private val original = listOf("**Bold** start", "## *Heading*", "Third with [a link](hiki:page/${PageId.generate().value})", "Fourth")

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { runCatching { store.close() } }
        dataDirectory.deleteRecursively()
    }

    private fun openEditor(texts: List<String> = original): PageEditorState = runBlocking {
        store = openDesktopStore(dataDirectory) as SqliteHikiStore
        var position: FractionalIndex? = null
        val blocks = texts.map { blockText ->
            val next = FractionalIndex.between(position, null)
            position = next
            Change.BlockCreate(BlockId.generate(), pageId, next, blockText)
        }
        val other = Change.PageCreate(otherPageId, null, FractionalIndex.between(FractionalIndex.between(null, null), null), "Archive")
        store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Trip"), other) + blocks +
            Change.BlockCreate(BlockId.generate(), otherPageId, FractionalIndex.between(null, null), "Already there"))
        val editing = PageEditing(HikiEditorStore(store), UndoManager(), sessionScope, pageTitle = { "Trip" }, propertiesBackend = StorePageProperties(store))
        val editor = editing.open(pageId)
        withTimeout(5_000) { while (editor.blocks.size < texts.size) delay(5) }
        editor
    }

    private fun ComposeUiTest.show(editor: PageEditorState, readOnly: Boolean = false) {
        runOnIdle { editor.readOnly = readOnly }
        setContent {
            HikiTheme(darkTheme = false) {
                PageEditor(
                    editor = editor,
                    pageTitle = { null },
                    onOpenPage = {},
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(start = 80.dp, top = 16.dp, end = 16.dp, bottom = 16.dp),
                    linkablePages = listOf(LinkablePage(otherPageId, "Archive")),
                    storedTitle = "Trip",
                    modifier = Modifier.size(1000.dp, 700.dp),
                    header = { Text("Header") },
                )
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.texts(editor: PageEditorState): List<String> = runOnIdle { editor.blocks.map { it.text } }

    private fun storedTexts(page: PageId = pageId): List<String> = runBlocking {
        delay(200)
        store.loadBlocks(page).filter { !it.deleted }.sortedWith(io.hiki.core.model.blockOrder).map { it.text }
    }

    private fun ComposeUiTest.press(key: Key, modifier: Key? = null) {
        onNode(isFocused()).performKeyInput { if (modifier != null) withKeyDown(modifier) { pressKey(key) } else pressKey(key) }
        waitForIdle()
    }

    private fun ComposeUiTest.enterWithEsc(editor: PageEditorState, index: Int) {
        runOnIdle { editor.activate(editor.blocks[index].id, CaretPlacement.AtOffset(0)) }
        waitUntil(timeoutMillis = 5_000) { runOnIdle { editor.activeBlockId == editor.blocks[index].id } }
        press(Key.Escape)
        waitUntil(timeoutMillis = 5_000) { runOnIdle { editor.blockSelect != null } }
    }

    private fun ComposeUiTest.ids(editor: PageEditorState): List<BlockId> = runOnIdle { editor.blocks.map { it.id } }

    @Test
    fun escInABlockEntersWithThatBlockAndASecondEscLeaves() = runComposeUiTest {
        val editor = openEditor()
        show(editor)
        enterWithEsc(editor, 1)
        val state = assertNotNull(runOnIdle { editor.blockSelect })
        assertEquals(listOf(ids(editor)[1]), runOnIdle { state.orderedSelection })
        assertNull(runOnIdle { editor.activeBlockId })
        onNodeWithTag(BLOCK_SELECT_TOOLBAR_TAG).assertExists()
        press(Key.Escape)
        assertNull(runOnIdle { editor.blockSelect })
        onNodeWithTag(BLOCK_SELECT_TOOLBAR_TAG).assertDoesNotExist()
        assertEquals(original, texts(editor))
    }

    @Test
    fun clicksOnBlocksAndCheckboxesToggleWithoutACaret() = runComposeUiTest {
        val editor = openEditor()
        show(editor)
        runOnIdle { editor.enterSelectMode(listOf(editor.blocks[0].id)) }
        waitForIdle()
        val blockIds = ids(editor)
        onNodeWithTag(selectRowTag(blockIds[2])).performClick()
        onNodeWithTag(selectCheckboxTag(blockIds[3])).performClick()
        onNodeWithTag(selectRowTag(blockIds[0])).performClick()
        waitForIdle()
        assertEquals(listOf(blockIds[2], blockIds[3]), runOnIdle { editor.blockSelect?.orderedSelection })
        assertNull(runOnIdle { editor.activeBlockId })
    }

    @Test
    fun deleteRemovesTheBlocksInOneUndoStep() = runComposeUiTest {
        val editor = openEditor()
        show(editor)
        runOnIdle { editor.enterSelectMode(editor.blocks.subList(1, 3).map { it.id }) }
        waitForIdle()
        onNodeWithTag("select-delete").performClick()
        waitForIdle()
        assertEquals(listOf(original[0], original[3]), texts(editor))
        assertEquals(listOf(original[0], original[3]), storedTexts())
        assertNull(runOnIdle { editor.blockSelect })
        runBlocking { editor.undo() }
        waitUntil(timeoutMillis = 5_000) { texts(editor) == original }
        assertEquals(original, storedTexts())
    }

    @Test
    fun keysDeleteAndDuplicate() = runComposeUiTest {
        val editor = openEditor()
        show(editor)
        enterWithEsc(editor, 3)
        press(Key.D, Key.CtrlLeft)
        assertEquals(original + original[3], texts(editor))
        // The copy is the selection; Delete removes it again.
        assertEquals(listOf(ids(editor)[4]), runOnIdle { editor.blockSelect?.orderedSelection })
        press(Key.Delete)
        assertEquals(original, texts(editor))
        assertEquals(original, storedTexts())
    }

    @Test
    fun clearFormattingKeepsLinksAndBlockKinds() = runComposeUiTest {
        val editor = openEditor()
        show(editor)
        runOnIdle { editor.enterSelectMode(editor.blocks.map { it.id }) }
        waitForIdle()
        onNodeWithTag("select-clear-formatting").performClick()
        waitForIdle()
        val expected = listOf("Bold start", "## Heading", original[2], "Fourth")
        assertEquals(expected, texts(editor))
        assertEquals(expected, storedTexts())
        // Clear formatting keeps the mode on.
        assertNotNull(runOnIdle { editor.blockSelect })
        runBlocking { editor.undo() }
        waitUntil(timeoutMillis = 5_000) { texts(editor) == original }
    }

    @Test
    fun turnIntoChangesEveryBlockAndLeaves() = runComposeUiTest {
        val editor = openEditor()
        show(editor)
        val changed = runOnIdle {
            editor.enterSelectMode(editor.blocks.subList(2, 4).map { it.id })
            editor.setBlocksKind(editor.blockSelect!!.orderedSelection, BlockKind.BulletItem)
        }
        assertEquals(2, changed)
        assertEquals(listOf(original[0], original[1], "- ${original[2]}", "- Fourth"), storedTexts())
    }

    @Test
    fun moveToSendsTheBlocksToTheEndOfAnotherPage() = runComposeUiTest {
        val editor = openEditor()
        show(editor)
        val moving = runOnIdle { editor.blocks.subList(0, 2).map { it.id } }
        val (deferred, moved) = runBlocking { editor.moveBlocksToPage(moving, otherPageId) }
        runBlocking { deferred?.await() }
        assertEquals(2, moved)
        assertEquals(original.drop(2), storedTexts())
        assertEquals(listOf("Already there") + original.take(2), storedTexts(otherPageId))
        runBlocking { editor.undo() }
        waitUntil(timeoutMillis = 5_000) { storedTexts() == original }
    }

    @Test
    fun aReaderSeesOnlyCommentAndCopy() = runComposeUiTest {
        val editor = openEditor()
        show(editor, readOnly = true)
        runOnIdle { editor.enterSelectMode(listOf(editor.blocks[0].id)) }
        waitForIdle()
        onNodeWithTag("select-copy").assertExists()
        onNodeWithTag("select-delete").assertDoesNotExist()
        onNodeWithTag("select-clear-formatting").assertDoesNotExist()
        onNodeWithTag("select-turn-into").assertDoesNotExist()
        press(Key.Delete)
        assertEquals(original, texts(editor))
        assertTrue(runOnIdle { editor.blockSelect != null })
    }
}
