package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.text.BlockText
import io.hiki.core.text.TextCodec
import io.hiki.storage.SqliteHikiStore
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
import androidx.compose.ui.text.TextRange as FieldRange

/**
 * Real key input (desktop key events through the field's key handler) into the active block while another person's
 * edits are patched into it (docs/rtc.md §4.3): the caret stays on its characters and the next keystrokes land there,
 * and Home, End and the arrows work from the patched selection. The web's whole-text input path is covered by
 * PageEditorStateTest (platform input) and MinimalFieldChangesTest.
 */
@OptIn(ExperimentalTestApi::class)
class RemotePatchKeyInputUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-remote-keys-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var store: SqliteHikiStore
    private val pageId = PageId.generate()

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { runCatching { store.close() } }
        dataDirectory.deleteRecursively()
    }

    /** A page with one block [text] confirmed by the server (a feed row), and its editor. */
    private fun openEditor(text: String): Pair<PageEditorState, Block> = runBlocking {
        store = openDesktopStore(dataDirectory) as SqliteHikiStore
        val block = Block(BlockId.generate(), pageId, FractionalIndex.between(null, null), text, textVersion = 1)
        store.writer.rebase { applyFeedRows(listOf(Page(pageId, null, FractionalIndex.between(null, null), "Notes"), block)) }
        val editing = PageEditing(HikiEditorStore(store), UndoManager(), sessionScope, pageTitle = { "Notes" })
        editing.open(pageId) to store.loadBlocks(pageId).single()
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
                    // Wide enough that the block is one line: Home and End go to the block's start and end.
                    modifier = Modifier.size(1400.dp, 600.dp),
                    header = { Text("Header") },
                )
            }
        }
        onNodeWithText(editor.blocks.single().text).performClick()
        waitForIdle()
        runOnIdle { editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(caret)) }
        waitForIdle()
    }

    private fun ComposeUiTest.keys(keys: List<Key>) {
        onNode(isFocused()).performKeyInput { keys.forEach { key -> pressKey(key) } }
        waitForIdle()
    }

    /** A component for the AWT events' source (no window: the test is headless). */
    private val awtSource = object : java.awt.Component() {}

    /**
     * Types [text] as desktop delivers characters: one AWT `KEY_TYPED` event each, wrapped as Compose does it, through
     * the focused field's own key handler (`isTypedEvent` → `replaceSelectedText`). `performKeyInput` only sends key
     * downs and ups, which type nothing on desktop.
     */
    @OptIn(InternalComposeUiApi::class)
    private fun ComposeUiTest.typeKeys(text: String) {
        for (character in text) {
            val typed = java.awt.event.KeyEvent(awtSource, java.awt.event.KeyEvent.KEY_TYPED, 0L, 0, java.awt.event.KeyEvent.VK_UNDEFINED, character)
            onNode(isFocused()).performKeyPress(KeyEvent(Key.Unknown, KeyEventType.Unknown, codePoint = character.code, nativeEvent = typed))
            waitForIdle()
        }
    }

    /**
     * Another device's edit of the block as the server had it ([base]), arriving through sync; returns once the field
     * shows [expectedField] (text and selection are patched in one edit, so the selection is final then too).
     */
    private fun ComposeUiTest.remoteEdit(editor: PageEditorState, base: Block, expectedField: String, edit: (BlockText, DeviceId) -> Unit) {
        val otherDevice = DeviceId.generate()
        val state = BlockTexts.stateOf(base)!!
        edit(state, otherDevice)
        val row = base.copy(text = state.text, textState = TextCodec.encodeBase64(state), textVersion = base.textVersion + 1, textDeviceId = otherDevice)
        runBlocking {
            store.writer.rebase { applyFeedRows(listOf(row)) }
        }
        // The editor reloads by itself on the rebase (as in the app). Calling reloadFromStore here as well raced that
        // reload: this test's session scope runs on Dispatchers.Default, so both edited the field at once ("does not
        // support concurrent or nested editing") or the later one mapped the caret from the already patched field.
        waitUntil(timeoutMillis = 10_000) { fieldText(editor) == expectedField }
        waitForIdle()
    }

    private fun ComposeUiTest.fieldText(editor: PageEditorState) = runOnIdle { editor.blockField.text.toString() }

    private fun ComposeUiTest.fieldSelection(editor: PageEditorState) = runOnIdle { editor.blockField.selection }

    @Test
    fun keystrokesAfterARemoteInsertBeforeTheCaretLandAtTheCaret() = runComposeUiTest {
        val (editor, confirmed) = openEditor("Ben writes the first line")
        showEditor(editor, caret = confirmed.text.length)
        typeKeys("q")
        assertEquals("Ben writes the first lineq", fieldText(editor), "key events type into the field")
        // Anna types "XY" at the start of the same block.
        remoteEdit(editor, confirmed, "XYBen writes the first lineq") { state, otherDevice -> state.insert(otherDevice, 0, "XY") }
        assertEquals("XYBen writes the first lineq", fieldText(editor))
        assertEquals(FieldRange("XYBen writes the first lineq".length), fieldSelection(editor), "the caret stays at the end")
        typeKeys("w")
        assertEquals("XYBen writes the first lineqw", fieldText(editor), "the next keystroke lands at the caret")
        // Arrows, Home and End work from the patched selection.
        keys(listOf(Key.DirectionLeft, Key.DirectionLeft))
        typeKeys("e")
        assertEquals("XYBen writes the first lineeqw", fieldText(editor))
        keys(listOf(Key.MoveHome))
        typeKeys("r")
        assertEquals("rXYBen writes the first lineeqw", fieldText(editor))
        keys(listOf(Key.MoveEnd))
        typeKeys("t")
        assertEquals("rXYBen writes the first lineeqwt", fieldText(editor))
        runBlocking { editor.flush() }
        waitForIdle()
        assertEquals("rXYBen writes the first lineeqwt", runBlocking { store.loadBlocks(pageId) }.single().text)
    }

    @Test
    fun aRemoteDeleteBeforeTheCaretAndASelectionDuringARemoteInsert() = runComposeUiTest {
        val (editor, confirmed) = openEditor("alpha beta gamma")
        showEditor(editor, caret = 10) // after "beta", nothing typed yet
        remoteEdit(editor, confirmed, "beta gamma") { state, _ -> state.delete(0, 6) }
        assertEquals("beta gamma", fieldText(editor))
        assertEquals(FieldRange(4), fieldSelection(editor), "still after \"beta\", not at its old offset")
        typeKeys("s")
        assertEquals("betas gamma", fieldText(editor))
        // Shift-select "gamma" from the end, then someone types inside it.
        keys(listOf(Key.MoveEnd))
        onNode(isFocused()).performKeyInput { withKeyDown(Key.ShiftLeft) { repeat(5) { pressKey(Key.DirectionLeft) } } }
        waitForIdle()
        assertEquals(FieldRange(11, 6), fieldSelection(editor))
        val stored = runBlocking { editor.flush(); store.loadBlocks(pageId).single() }
        remoteEdit(editor, stored, "betas gamMMma") { state, otherDevice -> state.insert(otherDevice, state.length - 2, "MM") }
        assertEquals("betas gamMMma", fieldText(editor))
        assertEquals(FieldRange(13, 6), fieldSelection(editor), "the selection keeps its characters and direction")
        typeKeys("g")
        assertEquals("betas g", fieldText(editor))
        assertTrue(runOnIdle { editor.blockField.selection.collapsed })
    }
}
