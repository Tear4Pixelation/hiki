package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import io.hiki.core.editing.InlineFormat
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Markdown in table cells while a cell is edited (docs/ui-tables.md "Markdown in cells"): the cell shows its Markdown
 * as the active text block does (rendered inline math unless the caret is in it), and the formatting shortcuts and the
 * formatting bar act on the cell's text.
 */
@OptIn(ExperimentalTestApi::class)
class TableCellMarkdownUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-table-markdown-test").toFile()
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
        var previous: FractionalIndex? = null
        val blocks = texts.map { text ->
            val position = FractionalIndex.between(previous, null).also { previous = it }
            Change.BlockCreate(BlockId.generate(), pageId, position, text)
        }
        openedStore.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page")) + blocks)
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
        waitForIdle()
    }

    private fun ComposeUiTest.focused(): SemanticsNodeInteraction = onNode(isFocused())

    /** "Intro" above a one-column table; ↓ twice from "Intro" edits the first body cell, caret at its start. */
    private fun ComposeUiTest.editBodyCell(cell: String): PageEditorState {
        val editor = openEditor("Intro", "| Head |\n| --- |\n| $cell |")
        showEditor(editor)
        onNodeWithText("Intro").performClick()
        waitForIdle()
        focused().performKeyInput { pressKey(Key.DirectionDown) }
        waitForIdle()
        focused().performKeyInput { pressKey(Key.DirectionDown) }
        waitForIdle()
        val cellText = assertNotNull(runOnIdle { editor.editingCell }, "a cell is being edited")
        assertEquals(cell, runOnIdle { cellText.field.text.toString() })
        return editor
    }

    private fun PageEditorState.tableText(): String = blocks[1].text

    @Test
    fun formattingShortcutsActOnTheEditedCell() = runComposeUiTest {
        val editor = editBodyCell("word")
        focused().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.A) } }
        waitForIdle()
        assertTrue(runOnIdle { editor.hasSelection }, "a selection in a cell counts as the editor's")
        focused().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.B) } }
        waitForIdle()
        assertEquals("| Head     |\n| -------- |\n| **word** |", runOnIdle { editor.tableText() })
        assertTrue(runOnIdle { editor.isFormatApplied(InlineFormat.Bold) })
        // Bold again takes it off; italic and inline code work the same way.
        focused().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.B) } }
        focused().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.E) } }
        waitForIdle()
        assertEquals("`word`", runOnIdle { editor.editingCell!!.field.text.toString() })
        assertTrue(runOnIdle { editor.tableText() }.contains("| `word` |"))
    }

    @Test
    fun theFormattingBarFormatsTheCellSelection() = runComposeUiTest {
        val editor = editBodyCell("word")
        focused().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.A) } }
        // A keyboard selection shows the bar once it has been still for a moment.
        mainClock.advanceTimeBy(500)
        waitForIdle()
        onNodeWithTag(FLOATING_FORMATTING_BAR_TAG).assertExists()
        onNodeWithContentDescription("Italic").performClick()
        waitForIdle()
        assertTrue(runOnIdle { editor.tableText() }.contains("| *word* |"), runOnIdle { editor.tableText() })
        assertNotNull(runOnIdle { editor.editingCell }, "the cell is still being edited")
        assertEquals(null, runOnIdle { editor.activeBlockId }, "no text block became active")
    }

    @Test
    fun inlineMathRendersInTheEditedCellUnlessTheCaretIsInIt() = runComposeUiTest {
        // `$x^2$ y`: the formula is [0, 5); ↓ put the caret at the cell's start (before the formula, outside it).
        val editor = editBodyCell("\$x^2\$ y")
        val cell = runOnIdle { editor.editingCell!! }
        assertEquals(TextRange(0), runOnIdle { cell.field.selection })
        assertEquals(1, runOnIdle { cell.entry.shown.maths.size }, "rendered over its placeholder")
        assertEquals(cell.entry.shown.map.outputLength, runOnIdle { cell.entry.layout?.layoutInput?.text?.length }, "the field shows the shown text")
        // → right before the formula steps into its source: the LaTeX shows (and its preview bubble).
        focused().performKeyInput { pressKey(Key.DirectionRight) }
        waitForIdle()
        assertEquals(TextRange(1), runOnIdle { cell.field.selection })
        assertEquals(0, runOnIdle { cell.entry.shown.maths.size }, "the source shows while the caret is in it")
        // Typing there edits the LaTeX; the table keeps the raw Markdown.
        focused().performTextInput("y")
        waitForIdle()
        assertEquals("\$yx^2\$ y", runOnIdle { cell.field.text.toString() })
    }
}
