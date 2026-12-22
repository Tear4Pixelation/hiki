package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.HikiStore
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The slash menu in a real (headless desktop) composition: typing `/` opens it while the field keeps focus, typing
 * filters, Enter or a click chooses, and the block turns into the chosen kind.
 */
@OptIn(ExperimentalTestApi::class)
class SlashMenuUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-slash-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: HikiStore? = null

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    private fun openEditor(text: String): PageEditorState = runBlocking {
        val openedStore = openDesktopStore(dataDirectory).also { store = it }
        val pageId = PageId.generate()
        val block = Change.BlockCreate(BlockId.generate(), pageId, FractionalIndex.between(null, null), text)
        openedStore.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page"), block))
        val editing = PageEditing(HikiEditorStore(openedStore), UndoManager(), sessionScope, pageTitle = { "Page" })
        editing.open(pageId)
    }

    private fun ComposeUiTest.showEditor(editor: PageEditorState) {
        setContent {
            HikiTheme(darkTheme = false) {
                PageEditor(
                    editor = editor,
                    pageTitle = { "Page" },
                    onOpenPage = {},
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = emptyList(),
                    storedTitle = "Page",
                    modifier = Modifier.size(700.dp, 600.dp),
                    header = { Text("Header") },
                )
            }
        }
        onNodeWithText("Plan").performClick()
        waitForIdle()
        runOnIdle { editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(4)) }
        waitForIdle()
    }

    @Test
    fun typingSlashOpensTheMenuAndEnterChoosesHeading1() = runComposeUiTest {
        val editor = openEditor("Plan")
        showEditor(editor)
        val field = onNode(isFocused() and hasSetTextAction())
        field.performTextInput(" /")
        waitForIdle()
        onNodeWithTag(INLINE_MENU_TAG).assertExists()
        onNodeWithText("Basic blocks").assertExists()
        field.performTextInput("head")
        waitForIdle()
        onNodeWithText("Heading 1").assertExists()
        onNodeWithText("Quote").assertDoesNotExist()
        // The field keeps the focus (and its caret) while the menu is open: typing went on filtering above.
        onNode(isFocused() and hasSetTextAction()).assertTextEquals("Plan /head")
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithTag(INLINE_MENU_TAG).assertDoesNotExist()
        onNode(isFocused() and hasSetTextAction()).assertTextEquals("# Plan ")
        assertEquals(listOf("# Plan "), editor.blocks.map { it.text })
    }

    @Test
    fun arrowDownAndASlowClickChooseToo() = runComposeUiTest {
        val editor = openEditor("Plan")
        showEditor(editor)
        onNode(isFocused() and hasSetTextAction()).performTextInput(" /")
        waitForIdle()
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionDown) }
        waitForIdle()
        assertEquals(1, editor.inlineMenu?.highlighted)
        // A slow mouse click: the press must not take the focus from the field (its blur would close the menu after
        // PageEditorState's 100 ms grace, before the release). Checked by its cause rather than by sleeping past the
        // grace in real time: while the button is down the field keeps focus (no blur, so nothing is scheduled to
        // close the menu) and the menu stays open.
        onNodeWithText("Quote").performMouseInput {
            moveTo(center)
            press()
        }
        waitForIdle()
        onNode(isFocused() and hasSetTextAction()).assertIsFocused().assertTextEquals("Plan /")
        onNodeWithTag(INLINE_MENU_TAG).assertExists()
        assertTrue(runOnIdle { editor.hasFocus }, "the editor saw no blur")
        onNodeWithText("Quote").performMouseInput { release() }
        waitForIdle()
        onNodeWithTag(INLINE_MENU_TAG).assertDoesNotExist()
        assertEquals(listOf("> Plan "), editor.blocks.map { it.text })
        // The field hides the container prefix (callouts.md): it shows the content, the block keeps "> ".
        onNode(isFocused() and hasSetTextAction()).assertTextEquals("Plan ", includeEditableText = true)
    }

    @Test
    fun escapeClosesTheMenuAndKeepsTheText() = runComposeUiTest {
        val editor = openEditor("Plan")
        showEditor(editor)
        onNode(isFocused() and hasSetTextAction()).performTextInput(" /co")
        waitForIdle()
        onNodeWithTag(INLINE_MENU_TAG).assertExists()
        onNode(isFocused()).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        onNodeWithTag(INLINE_MENU_TAG).assertDoesNotExist()
        onNode(isFocused() and hasSetTextAction()).assertTextEquals("Plan /co")
    }
}
