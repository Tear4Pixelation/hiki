package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.properties.StorePageProperties
import io.hiki.app.theme.HikiTheme
import io.hiki.core.model.BlockId
import io.hiki.core.model.ElementId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.planSetTags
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
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Typing `#tag` in the page text (docs/editor.md §12) in a real (headless desktop) composition over a SQLite store:
 * the tag menu, the tag moving to the page's tags line in one undo step, and the cases that stay text.
 */
@OptIn(ExperimentalTestApi::class)
class TagTypingUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-tags-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var store: SqliteHikiStore
    private val pageId = PageId.generate()

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { runCatching { store.close() } }
        dataDirectory.deleteRecursively()
    }

    /** A page "Notes" with one block [text], and a page "Other" tagged fantasy and travel. */
    private fun openEditor(text: String): PageEditorState = runBlocking {
        store = openDesktopStore(dataDirectory) as SqliteHikiStore
        val otherPageId = PageId.generate()
        val first = FractionalIndex.between(null, null)
        store.writer.submit(
            listOf(
                Change.PageCreate(pageId, null, first, "Notes"),
                Change.BlockCreate(BlockId.generate(), pageId, FractionalIndex.between(null, null), text),
                Change.PageCreate(otherPageId, null, FractionalIndex.between(first, null), "Other"),
            ),
        )
        store.writer.submit(planSetTags(otherPageId, listOf("fantasy", "travel"), emptyList()) { ElementId.generate() })
        val editing = PageEditing(
            HikiEditorStore(store), UndoManager(), sessionScope, pageTitle = { "Notes" }, propertiesBackend = StorePageProperties(store),
        )
        val editor = editing.open(pageId)
        withTimeout(5_000) { while (editor.properties?.snapshot == null) delay(5) }
        editor
    }

    private fun ComposeUiTest.showEditor(editor: PageEditorState, caret: Int) {
        setContent {
            HikiTheme(darkTheme = false) {
                PageEditor(
                    editor = editor,
                    pageTitle = { "Notes" },
                    onOpenPage = {},
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = emptyList(),
                    storedTitle = "Notes",
                    modifier = Modifier.size(700.dp, 600.dp),
                    header = { Text("Header") },
                )
            }
        }
        onNodeWithText(editor.blocks.single().text).performClick()
        waitForIdle()
        runOnIdle { editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(caret)) }
        waitForIdle()
    }

    private fun ComposeUiTest.type(text: String) {
        onNode(isFocused() and hasSetTextAction()).performTextInput(text)
        waitForIdle()
    }

    private fun ComposeUiTest.press(key: Key) {
        onNode(isFocused()).performKeyInput { pressKey(key) }
        waitForIdle()
    }

    /** The page's tags once every write is in. */
    private fun ComposeUiTest.storedTags(editor: PageEditorState): List<String> {
        runBlocking { editor.flush() }
        waitForIdle()
        return runBlocking { store.loadPageProperties(pageId).tags }
    }

    private fun ComposeUiTest.awaitMenuEntry(text: String) {
        waitUntil(timeoutMillis = 5_000) { onAllNodes(androidx.compose.ui.test.hasText(text)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun aTagMidSentenceEndedBySpaceMovesToTheTagsLine() = runComposeUiTest {
        val editor = openEditor("I like dogs")
        showEditor(editor, caret = 7)
        type("#cats")
        onNodeWithTag(INLINE_MENU_TAG).assertExists()
        awaitMenuEntry("Create “#cats”")
        type(" ")
        onNodeWithTag(INLINE_MENU_TAG).assertDoesNotExist()
        onNode(isFocused() and hasSetTextAction()).assertTextEquals("I like dogs")
        assertEquals(7, runOnIdle { editor.blockField.selection.start })
        assertEquals(listOf("cats"), storedTags(editor))
        assertEquals(listOf("I like dogs"), runBlocking { store.loadBlocks(pageId) }.map { it.text })

        // Typing goes on where the tag was.
        type("big ")
        onNode(isFocused() and hasSetTextAction()).assertTextEquals("I like big dogs")
    }

    @Test
    fun undoBringsTheTextBackAndRemovesTheTag() = runComposeUiTest {
        val editor = openEditor("I like dogs")
        showEditor(editor, caret = 7)
        type("#cats")
        type(" ")
        assertEquals(listOf("cats"), storedTags(editor))
        runBlocking { editor.undo() }
        waitForIdle()
        assertEquals(listOf("I like #cats dogs"), editor.blocks.map { it.text })
        assertEquals(emptyList(), storedTags(editor))
        onNodeWithTag(INLINE_MENU_TAG).assertDoesNotExist()
    }

    @Test
    fun theMenuOffersExistingTagsAndEnterPicksOne() = runComposeUiTest {
        val editor = openEditor("Plan")
        showEditor(editor, caret = 4)
        type(" #FAN")
        awaitMenuEntry("fantasy")
        onNodeWithText("travel").assertDoesNotExist()
        onNodeWithText("Create “#FAN”").assertExists()
        press(Key.Enter)
        onNodeWithTag(INLINE_MENU_TAG).assertDoesNotExist()
        assertEquals(listOf("Plan "), editor.blocks.map { it.text }, "Enter picked the tag, it did not split the block")
        assertEquals(listOf("fantasy"), storedTags(editor))
    }

    @Test
    fun aSecondTagIsAppendedAndAKnownSpellingWins() = runComposeUiTest {
        val editor = openEditor("Plan")
        showEditor(editor, caret = 4)
        type(" #zeta")
        type(" ")
        assertEquals(listOf("zeta"), storedTags(editor))
        runBlocking { editor.properties!!.reload() }
        type("#Travel")
        awaitMenuEntry("travel")
        type(" ")
        assertEquals(listOf("zeta", "travel"), storedTags(editor))
        assertEquals(listOf("Plan "), editor.blocks.map { it.text })
    }

    @Test
    fun escLeavesTheWordAsText() = runComposeUiTest {
        val editor = openEditor("Plan")
        showEditor(editor, caret = 4)
        type(" #cats")
        onNodeWithTag(INLINE_MENU_TAG).assertExists()
        press(Key.Escape)
        onNodeWithTag(INLINE_MENU_TAG).assertDoesNotExist()
        type(" ")
        onNode(isFocused() and hasSetTextAction()).assertTextEquals("Plan #cats ")
        assertEquals(emptyList(), storedTags(editor))
    }

    @Test
    fun hashSpaceStillMakesAHeading() = runComposeUiTest {
        val editor = openEditor("Plan")
        showEditor(editor, caret = 0)
        type("# ")
        onNodeWithTag(INLINE_MENU_TAG).assertDoesNotExist()
        assertEquals(listOf("# Plan"), editor.blocks.map { it.text })
        assertEquals(emptyList(), storedTags(editor))
    }

    @Test
    fun aHashAfterAWordCharacterIsText() = runComposeUiTest {
        val editor = openEditor("Plan")
        showEditor(editor, caret = 4)
        type(" C#")
        type("x")
        onNodeWithTag(INLINE_MENU_TAG).assertDoesNotExist()
        type(" issue #4 ")
        onNodeWithTag(INLINE_MENU_TAG).assertDoesNotExist()
        onNode(isFocused() and hasSetTextAction()).assertTextEquals("Plan C#x issue #4 ")
        assertNull(runOnIdle { editor.inlineMenu })
        assertEquals(emptyList(), storedTags(editor))
    }
}
