package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import io.hiki.app.properties.StorePageProperties
import io.hiki.app.theme.HikiTheme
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
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Two of the user's editor shortcuts (2026-11-17), in a real editor (headless desktop composition over SQLite): a
 * formatting shortcut at the edge of its run leaves the run (only the caret moves), and Ctrl+Backspace in an empty
 * block deletes the block.
 */
@OptIn(ExperimentalTestApi::class)
class EditorShortcutsUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-editor-shortcuts-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var store: SqliteHikiStore
    private var editorUnderTest: PageEditorState? = null
    private val pageId = PageId.generate()

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { runCatching { store.close() } }
        dataDirectory.deleteRecursively()
    }

    private fun openEditor(vararg texts: String): PageEditorState = runBlocking {
        store = openDesktopStore(dataDirectory) as SqliteHikiStore
        var position: FractionalIndex? = null
        val blocks = texts.map { text ->
            val next = FractionalIndex.between(position, null)
            position = next
            Change.BlockCreate(BlockId.generate(), pageId, next, text)
        }
        store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Notes")) + blocks)
        val editing = PageEditing(HikiEditorStore(store), UndoManager(), sessionScope, pageTitle = { "Notes" }, propertiesBackend = StorePageProperties(store))
        val editor = editing.open(pageId)
        withTimeout(5_000) { while (editor.blocks.size < texts.size) delay(5) }
        editorUnderTest = editor
        editor
    }

    private fun ComposeUiTest.showEditor(editor: PageEditorState, blockIndex: Int, caret: Int) {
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
        waitForIdle()
        runOnIdle { editor.activate(editor.blocks[blockIndex].id, CaretPlacement.AtOffset(caret)) }
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { onAllNodes(isFocused() and hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun ComposeUiTest.field() = onNode(isFocused() and hasSetTextAction())

    private fun ComposeUiTest.fieldText(editor: PageEditorState): String = runOnIdle { editor.blockField.text.toString() }

    private fun ComposeUiTest.caret(editor: PageEditorState): Int = runOnIdle { editor.blockField.selection.start }

    private fun ComposeUiTest.press(key: Key, modifier: Key = Key.CtrlLeft, shift: Boolean = false) {
        field().performKeyInput {
            withKeyDown(modifier) {
                if (shift) withKeyDown(Key.ShiftLeft) { pressKey(key) } else pressKey(key)
            }
        }
        waitForIdle()
        // The key's write and the reload it schedules finish before the next key (PageEditorState.settleForTest): the
        // harness's key events and the editor's scope run on different threads (a full-suite flake, 2026-12-22).
        runOnIdle { runBlocking { editorUnderTest?.settleForTest() } }
        waitForIdle()
    }

    /** At the end of each kind of run, its shortcut moves the caret past the closing marker; typing goes outside. */
    @Test
    fun theShortcutAtTheEndOfARunLeavesIt() = runComposeUiTest {
        val cases = listOf(
            Triple("a **bold**", Key.B, false),
            Triple("a *it*", Key.I, false),
            Triple("a ~~gone~~", Key.X, true),
            Triple("a `code`", Key.E, false),
        )
        val editor = openEditor(*cases.map { it.first }.toTypedArray())
        showEditor(editor, blockIndex = 0, caret = 0)
        for ((index, case) in cases.withIndex()) {
            val (text, key, shift) = case
            val closing = text.length - text.takeLastWhile { it == '*' || it == '~' || it == '`' }.length
            runOnIdle { editor.activate(editor.blocks[index].id, CaretPlacement.AtOffset(closing)) }
            waitForIdle()
            val couldUndo = runOnIdle { editor.canUndo }
            press(key, shift = shift)
            assertEquals(text, fieldText(editor), "$text: no text changes")
            assertEquals(text.length, caret(editor), "$text: the caret is past the closing marker")
            assertEquals(couldUndo, runOnIdle { editor.canUndo }, "$text: no undo step")
            field().performTextInput("x")
            waitForIdle()
            assertEquals(text + "x", fieldText(editor), "$text: typing goes after the run")
        }
    }

    @Test
    fun theShortcutAtTheStartOfARunMovesBeforeIt() = runComposeUiTest {
        val editor = openEditor("a *it* b")
        showEditor(editor, blockIndex = 0, caret = 3)
        press(Key.I)
        assertEquals("a *it* b", fieldText(editor))
        assertEquals(2, caret(editor))
    }

    /**
     * Activating a block while no block field has focus starts a typing hold (the web keeps keys pressed before the new
     * field has focus, TypingHold) and the field's focus ends it; once the field has focus nothing more is held.
     */
    @Test
    fun activatingABlockHoldsTypingUntilItsFieldHasFocus() = runComposeUiTest {
        val events = mutableListOf<String>()
        TypingHold.holder = object : TypingHold.Holder {
            override fun start() {
                events += "start"
            }

            override fun release() {
                events += "release"
            }
        }
        try {
            val editor = openEditor("first", "second")
            showEditor(editor, blockIndex = 0, caret = 0)
            assertEquals(listOf("start", "release"), runOnIdle { events.toList() })
            runOnIdle { editor.activate(editor.blocks[1].id, CaretPlacement.AtOffset(0)) }
            waitForIdle()
            assertEquals("start", runOnIdle { events.first() })
            assertEquals(1, runOnIdle { events.count { it == "start" } }, "a field had focus: the next block holds nothing: $events")
        } finally {
            TypingHold.holder = null
        }
    }

    /** Strikethrough is Ctrl+Shift+X; Ctrl+Shift+S is Share's (the window's), the editor leaves it alone (2026-11-28). */
    @Test
    fun ctrlShiftXStrikesThroughAndCtrlShiftSDoesNot() = runComposeUiTest {
        val editor = openEditor("a ")
        showEditor(editor, blockIndex = 0, caret = 2)
        press(Key.S, shift = true)
        assertEquals("a ", fieldText(editor), "Ctrl+Shift+S inserts nothing")
        press(Key.X, shift = true)
        assertEquals("a ~~~~", fieldText(editor))
        assertEquals(4, caret(editor))
    }

    @Test
    fun theShortcutInAnEmptyPairRemovesIt() = runComposeUiTest {
        val editor = openEditor("a ")
        showEditor(editor, blockIndex = 0, caret = 2)
        press(Key.B)
        assertEquals("a ****", fieldText(editor))
        assertEquals(4, caret(editor))
        press(Key.B)
        assertEquals("a ", fieldText(editor))
        assertEquals(2, caret(editor))
    }

    @Test
    fun ctrlBackspaceInAnEmptyBlockDeletesIt() = runComposeUiTest {
        val editor = openEditor("first", "")
        showEditor(editor, blockIndex = 1, caret = 0)
        press(Key.Backspace)
        runOnIdle {
            assertEquals(listOf("first"), editor.blocks.map { it.text })
            assertEquals(editor.blocks[0].id, editor.activeBlockId)
        }
        assertEquals(5, caret(editor), "the caret at the end of the block before")
    }

    @Test
    fun altBackspaceInAnEmptyBlockDeletesItToo() = runComposeUiTest {
        val editor = openEditor("first", "")
        showEditor(editor, blockIndex = 1, caret = 0)
        press(Key.Backspace, modifier = Key.AltLeft)
        runOnIdle { assertEquals(listOf("first"), editor.blocks.map { it.text }) }
    }

    @Test
    fun ctrlBackspaceWithTextDeletesThePreviousWord() = runComposeUiTest {
        val editor = openEditor("first", "one two")
        showEditor(editor, blockIndex = 1, caret = 7)
        press(Key.Backspace)
        assertEquals("one ", fieldText(editor))
        runOnIdle { assertEquals(2, editor.blocks.size) }
        assertFalse(fieldText(editor).contains("two"))
    }
}
