package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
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

/**
 * Callouts in the editor (docs/callouts.md; approved mockup Protiki/callouts/callouts.html): the chevron folds, the
 * leading icon opens the type menu (and closes it again), Shift+Tab and Backspace on the keys.
 */
@OptIn(ExperimentalTestApi::class)
class CalloutUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-callout-ui-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: HikiStore? = null

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    private fun openEditor(vararg texts: String): PageEditorState = runBlocking {
        val openedStore = openDesktopStore(dataDirectory).also { store = it }
        val pageId = PageId.generate()
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        val creates = texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), pageId, positions[index], text) }
        openedStore.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page")) + creates)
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
                    header = {},
                )
            }
        }
        waitForIdle()
    }

    private val PageEditorState.texts: List<String> get() = blocks.map { it.text }

    @Test
    fun theChevronFoldsAndUnfoldsTheBody() = runComposeUiTest {
        val editor = openEditor("> [!NOTE]+ Title", "> Hidden body", "After")
        showEditor(editor)
        onNodeWithText("Title").assertExists()
        onNodeWithText("Hidden body").assertExists()
        onAllNodesWithTag(CALLOUT_CHEVRON_TAG)[0].performClick()
        waitForIdle()
        onNodeWithText("Hidden body").assertDoesNotExist()
        onNodeWithText("After").assertExists()
        assertEquals("> [!NOTE]+ Title", editor.texts[0], "folding writes nothing")
        onAllNodesWithTag(CALLOUT_CHEVRON_TAG)[0].performClick()
        waitForIdle()
        onNodeWithText("Hidden body").assertExists()
    }

    @Test
    fun warningsHaveNoChevronAndAnEmptyTitleShowsTheTypeName() = runComposeUiTest {
        val editor = openEditor("> [!WARNING]-", "> body")
        showEditor(editor)
        onAllNodesWithTag(CALLOUT_CHEVRON_TAG).assertCountEquals(0)
        onNodeWithText("Warning").assertExists()
        onNodeWithText("body").assertExists()
    }

    @Test
    fun anObsidianAliasShowsItsWordAndFollowsTheMappedTypesFoldRules() = runComposeUiTest {
        val editor = openEditor("> [!bug]-", "> broken", "> [!info]+ Read me", "> > ```kotlin\nval quoted = 1\n```", "After")
        showEditor(editor)
        // `bug` is a CAUTION: no chevron, its word as the title; `info` is a NOTE and folds.
        onNodeWithText("Bug").assertExists()
        onAllNodesWithTag(CALLOUT_CHEVRON_TAG).assertCountEquals(1)
        onNodeWithText("val quoted = 1").assertExists()
        assertEquals("> [!bug]-", editor.texts[0], "showing writes nothing")
    }

    @Test
    fun theIconOpensTheTypeMenuAndASecondClickClosesIt() = runComposeUiTest {
        val editor = openEditor("> [!NOTE] Title", "> body")
        showEditor(editor)
        onAllNodesWithTag(CALLOUT_ICON_TAG)[0].performClick()
        waitForIdle()
        onNodeWithText("Remove callout").assertExists()
        onNodeWithText("Foldable, collapsed").assertExists()
        onAllNodesWithTag(CALLOUT_ICON_TAG)[0].performClick()
        waitForIdle()
        onNodeWithText("Remove callout").assertDoesNotExist()
        // Open again and pick a type.
        // The guard against the dismissing click reopening the menu is in real time.
        Thread.sleep(500)
        onAllNodesWithTag(CALLOUT_ICON_TAG)[0].performClick()
        waitForIdle()
        onNodeWithText("Caution").performClick()
        waitForIdle()
        assertEquals("> [!CAUTION] Title", editor.texts[0])
        onNodeWithText("Remove callout").assertDoesNotExist()
    }

    @Test
    fun shiftTabAndBackspaceOnTheKeys() = runComposeUiTest {
        val editor = openEditor("> [!TIP] Title", "> one", "> two")
        showEditor(editor)
        runOnIdle { editor.activate(editor.blocks[1].id, CaretPlacement.AtOffset(2)) }
        waitForIdle()
        onNode(isFocused() and hasSetTextAction()).performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) } }
        waitForIdle()
        assertEquals(listOf("> [!TIP] Title", "one", "two"), editor.texts)
        runOnIdle { editor.activate(editor.blocks[0].id, CaretPlacement.AtOffset(0)) }
        waitForIdle()
        onNode(isFocused() and hasSetTextAction()).performKeyInput { pressKey(Key.Backspace) }
        waitForIdle()
        assertEquals(listOf("Title", "one", "two"), editor.texts)
    }

    @Test
    fun typingIntoAnEmptyTitleKeepsTheCallout() = runComposeUiTest {
        val editor = openEditor("> [!NOTE]-", "> body")
        showEditor(editor)
        runOnIdle { editor.activate(editor.blocks[0].id, CaretPlacement.AtOffset(0)) }
        waitForIdle()
        assertEquals("> [!NOTE]-".length, editor.blockField.selection.start, "the caret starts after the hidden marker")
        val field = onNode(isFocused() and hasSetTextAction())
        field.performTextInput("H")
        waitForIdle()
        assertEquals("> [!NOTE]- H", editor.blockField.text.toString(), "the separator goes in, the fold marker stays")
        field.performTextInput("i")
        waitForIdle()
        runOnIdle { editor.syncFromField() }
        assertEquals("> [!NOTE]- Hi", editor.texts[0])
        assertEquals("> [!NOTE]- Hi".length, editor.blockField.selection.start)
        // Emptying the title leaves no trailing space, and typing again brings the separator back.
        field.performKeyInput { pressKey(Key.Backspace) }
        field.performKeyInput { pressKey(Key.Backspace) }
        waitForIdle()
        assertEquals("> [!NOTE]-", editor.blockField.text.toString())
        field.performTextInput("x")
        waitForIdle()
        runOnIdle { editor.syncFromField() }
        assertEquals(listOf("> [!NOTE]- x", "> body"), editor.texts)
    }
}
