package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.NativeClipboard
import androidx.compose.ui.platform.asAwtTransferable
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.menu.CONTEXT_MENU_TAG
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
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A clipboard of the test's own (the system clipboard is shared and may be missing on a headless machine). */
@OptIn(ExperimentalComposeUiApi::class)
private class TestClipboard : Clipboard {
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
 * Right-click and Shift+F10 in the editor open Hiki's context menu (HikiMenu visuals, tagged [CONTEXT_MENU_TAG]),
 * not Compose's default one; its Copy and Paste go through the clipboard, and the field keeps the focus.
 */
@OptIn(ExperimentalTestApi::class)
class ContextMenuUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-context-menu-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: HikiStore? = null
    private val clipboard = TestClipboard()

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

    private fun ComposeUiTest.showEditor(editor: PageEditorState, placement: CaretPlacement.AtOffset) {
        setContent {
            CompositionLocalProvider(LocalClipboard provides clipboard) {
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
        }
        waitForIdle()
        runOnIdle { editor.activate(editor.blocks.single().id, placement) }
        waitForIdle()
    }

    private fun ComposeUiTest.focusedField() = onNode(isFocused() and hasSetTextAction())

    @Test
    fun rightClickOpensHikisMenuAndCopyCopiesTheSelection() = runComposeUiTest {
        val editor = openEditor("Hello world")
        showEditor(editor, CaretPlacement.AtOffset(0, 11))
        // Right of the text: the caret there (the block's end) is inside the selection, which stays.
        focusedField().performMouseInput { rightClick(center) }
        waitForIdle()
        onNodeWithTag(CONTEXT_MENU_TAG).assertExists()
        // Only Hiki's menu: Compose's own text menu would add a second "Cut".
        onAllNodesWithText("Cut").assertCountEquals(1)
        onNodeWithText("Bold").assertExists()
        onNodeWithText("Copy").performClick()
        waitForIdle()
        onNodeWithTag(CONTEXT_MENU_TAG).assertDoesNotExist()
        assertEquals("Hello world", clipboard.text)
        focusedField().assertIsFocused().assertTextEquals("Hello world")
        assertEquals(listOf("Hello world"), editor.blocks.map { it.text })
    }

    @Test
    fun pasteInsertsTheClipboardAtTheCaret() = runComposeUiTest {
        val editor = openEditor("Hello")
        showEditor(editor, CaretPlacement.AtOffset(5))
        clipboard.setText(" there")
        focusedField().performMouseInput { rightClick(center) }
        waitForIdle()
        onNodeWithText("Paste").performClick()
        waitForIdle()
        onNodeWithTag(CONTEXT_MENU_TAG).assertDoesNotExist()
        focusedField().assertTextEquals("Hello there")
        assertEquals("Hello there", runOnIdle { editor.blockField.text.toString() })
    }

    @Test
    fun shiftF10OpensTheMenuAtTheCaretAndEnterChoosesTheFirstEnabledItem() = runComposeUiTest {
        val editor = openEditor("Hello")
        showEditor(editor, CaretPlacement.AtOffset(5))
        clipboard.setText("!")
        focusedField().performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.F10) } }
        waitForIdle()
        onNodeWithTag(CONTEXT_MENU_TAG).assertExists()
        // Nothing is selected, so Cut and Copy are disabled and Paste is highlighted first.
        focusedField().performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithTag(CONTEXT_MENU_TAG).assertDoesNotExist()
        focusedField().assertTextEquals("Hello!")
    }

    @Test
    fun turnIntoOpensItsSubmenuAndHeading1ChangesTheBlock() = runComposeUiTest {
        val editor = openEditor("Hello")
        showEditor(editor, CaretPlacement.AtOffset(5))
        focusedField().performMouseInput { rightClick(center) }
        waitForIdle()
        onNodeWithText("Heading 1").assertDoesNotExist()
        onNodeWithText("Turn into").performClick()
        waitForIdle()
        onNodeWithText("Heading 1").performClick()
        waitForIdle()
        onNodeWithTag(CONTEXT_MENU_TAG).assertDoesNotExist()
        onNodeWithText("Heading 1").assertDoesNotExist()
        focusedField().assertIsFocused().assertTextEquals("# Hello")
    }

    @Test
    fun turnIntoWorksFromTheKeyboard() = runComposeUiTest {
        val editor = openEditor("Hello")
        showEditor(editor, CaretPlacement.AtOffset(5))
        focusedField().performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.F10) } }
        waitForIdle()
        // ↑ wraps to the last item (Delete block), ↑ to Select, ↑ to Duplicate, ↑ to Add block above, ↑ again to
        // Turn into; → opens it on the current kind (Text), ↓ moves to Heading 1.
        focusedField().performKeyInput {
            pressKey(Key.DirectionUp)
            pressKey(Key.DirectionUp)
            pressKey(Key.DirectionUp)
            pressKey(Key.DirectionUp)
            pressKey(Key.DirectionUp)
            pressKey(Key.DirectionRight)
        }
        waitForIdle()
        onNodeWithText("Heading 1").assertExists()
        // ← closes only the submenu; → reopens it.
        focusedField().performKeyInput { pressKey(Key.DirectionLeft) }
        waitForIdle()
        onNodeWithText("Heading 1").assertDoesNotExist()
        onNodeWithTag(CONTEXT_MENU_TAG).assertExists()
        focusedField().performKeyInput {
            pressKey(Key.DirectionRight)
            pressKey(Key.DirectionDown)
            pressKey(Key.Enter)
        }
        waitForIdle()
        onNodeWithTag(CONTEXT_MENU_TAG).assertDoesNotExist()
        focusedField().assertTextEquals("# Hello")
    }

    @Test
    fun addBlockAboveInsertsAnEmptyBlockWithTheCaret() = runComposeUiTest {
        val editor = openEditor("Hello")
        showEditor(editor, CaretPlacement.AtOffset(5))
        focusedField().performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.F10) } }
        waitForIdle()
        onNodeWithText("Add block above").performClick()
        waitForIdle()
        onNodeWithTag(CONTEXT_MENU_TAG).assertDoesNotExist()
        assertEquals(listOf("", "Hello"), editor.blocks.map { it.text })
        assertEquals(editor.blocks.first().id, editor.activeBlockId)
    }

    @Test
    fun deleteBlockIsTheLastItemAndRemovesTheBlock() = runComposeUiTest {
        val editor = openEditor("Hello")
        showEditor(editor, CaretPlacement.AtOffset(5))
        focusedField().performMouseInput { rightClick(center) }
        waitForIdle()
        // A group of its own at the end of the menu.
        val groups = editorContextMenuGroups(editor, clipboard, sessionScope, pasteAvailable = false, onOpenLinkPicker = {})
        assertEquals(listOf("Delete block"), groups.last().map { it.text })
        onNodeWithText("Delete block").performClick()
        waitForIdle()
        onNodeWithTag(CONTEXT_MENU_TAG).assertDoesNotExist()
        // The page's only block: an empty one takes its place.
        assertEquals(listOf(""), editor.blocks.map { it.text })
    }

    @Test
    fun theHandleMenuEndsWithDeleteBlock() = runComposeUiTest {
        val editor = openEditor("Hello")
        showEditor(editor, CaretPlacement.AtOffset(5))
        val blockId = editor.blocks.single().id
        val groups = editorContextMenuGroups(editor, clipboard, sessionScope, pasteAvailable = false, onOpenLinkPicker = {}, handleBlock = blockId)
        assertEquals(listOf("Delete block"), groups.last().map { it.text })
        assertEquals(true, groups.last().single().danger)
    }

    @Test
    fun clearFormattingRemovesTheMarks() = runComposeUiTest {
        val editor = openEditor("**Hello** world")
        showEditor(editor, CaretPlacement.AtOffset(0, 15))
        focusedField().performMouseInput { rightClick(center) }
        waitForIdle()
        onNodeWithText("Clear formatting").performClick()
        waitForIdle()
        onNodeWithTag(CONTEXT_MENU_TAG).assertDoesNotExist()
        focusedField().assertIsFocused().assertTextEquals("Hello world")
    }

    @Test
    fun linkOpensThePagePicker() = runComposeUiTest {
        val editor = openEditor("Hello world")
        showEditor(editor, CaretPlacement.AtOffset(0, 11))
        focusedField().performMouseInput { rightClick(center) }
        waitForIdle()
        onNodeWithText("Link…").performClick()
        waitForIdle()
        onNodeWithTag(CONTEXT_MENU_TAG).assertDoesNotExist()
        // The bar's picker, its search prefilled with the selected text (no page matches it here).
        onNodeWithText("No matching page").assertExists()
        // Its search field (a second text field, in the picker's popup) is focused within that popup.
        onAllNodes(isFocused() and hasSetTextAction()).assertCountEquals(2)
        assertEquals(listOf("Hello world"), runOnIdle { editor.blocks.map { it.text } })
    }

    @Test
    fun escapeClosesTheMenuAndKeepsTheField() = runComposeUiTest {
        val editor = openEditor("Hello")
        showEditor(editor, CaretPlacement.AtOffset(2))
        focusedField().performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.F10) } }
        waitForIdle()
        onNodeWithTag(CONTEXT_MENU_TAG).assertExists()
        focusedField().performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        onNodeWithTag(CONTEXT_MENU_TAG).assertDoesNotExist()
        focusedField().assertIsFocused().assertTextEquals("Hello")
    }

    /** A selection made without the pointer shows the bar once it has been still for 150 ms. */
    private fun ComposeUiTest.showFormattingBar() {
        mainClock.advanceTimeBy(500)
        waitForIdle()
    }

    @Test
    fun rightClickInsideTheSelectionLeavesTheFormattingBarAsItIs() = runComposeUiTest {
        val editor = openEditor("Hello world")
        showEditor(editor, CaretPlacement.AtOffset(0, 5))
        showFormattingBar()
        val bar = onNodeWithTag(FLOATING_FORMATTING_BAR_TAG)
        val before = bar.assertExists().getBoundsInRoot()
        // The press alone (the flicker came from the press hiding the bar until the release).
        focusedField().performMouseInput {
            moveTo(Offset(4f, centerY))
            press(MouseButton.Secondary)
        }
        waitForIdle()
        onNodeWithTag(CONTEXT_MENU_TAG).assertExists()
        assertEquals(before, bar.assertExists().getBoundsInRoot())
        focusedField().performMouseInput { release(MouseButton.Secondary) }
        waitForIdle()
        assertEquals(before, bar.assertExists().getBoundsInRoot())
        assertEquals(TextRange(0, 5), runOnIdle { editor.blockField.selection })
    }

    @Test
    fun rightClickOutsideTheSelectionMovesTheCaretAndHidesTheBarForGood() = runComposeUiTest {
        val editor = openEditor("Hello world")
        showEditor(editor, CaretPlacement.AtOffset(0, 5))
        showFormattingBar()
        onNodeWithTag(FLOATING_FORMATTING_BAR_TAG).assertExists()
        // Right of the text: the caret goes to the block's end, outside "Hello".
        focusedField().performMouseInput {
            moveTo(centerRight - Offset(4f, 0f))
            press(MouseButton.Secondary)
        }
        waitForIdle()
        onNodeWithTag(CONTEXT_MENU_TAG).assertExists()
        onNodeWithTag(FLOATING_FORMATTING_BAR_TAG).assertDoesNotExist()
        focusedField().performMouseInput { release(MouseButton.Secondary) }
        waitForIdle()
        onNodeWithTag(FLOATING_FORMATTING_BAR_TAG).assertDoesNotExist()
        assertEquals(TextRange(11), runOnIdle { editor.blockField.selection })
    }
}
